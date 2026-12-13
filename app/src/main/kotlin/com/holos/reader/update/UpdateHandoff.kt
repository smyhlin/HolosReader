package com.holos.reader.update

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ActivityNotFoundException
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ProgressBar
import android.widget.Toast
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.VerifiedHttpDownloader
import com.holos.reader.tts.VerifiedHttpDownloader.DownloadProgress
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.LibraryActivity
import com.holos.reader.ui.UiTheme
import com.holos.reader.update.GitHubUpdater.ReleaseInfo
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

internal class VerifiedApk(private val release: ReleaseInfo, private val file: File, private val sha256: String) {
    fun validFor(request: ReleaseInfo): Boolean =
        release == request && matchesFile(file, request.apkSizeBytes, sha256)

    companion object {
        fun matchesFile(file: File, expectedBytes: Long, sha256: String): Boolean = try {
            val size = file.length()
            size > 0 && (expectedBytes <= 0 || size == expectedBytes) && file.isFile &&
                VerifiedHttpDownloader.sha256Hex(file) == sha256
        } catch (_: IOException) {
            false // The OS may evict a cached APK at any point.
        }
    }
}

/** One update request. Only the resumed host owns windows; the transfer and its receipt outlive it. */
internal class UpdateHandoff(
    private val release: ReleaseInfo,
    private val worker: Executor,
    private val prepare: ((DownloadProgress) -> Unit) -> VerifiedApk,
    private val launch: (Activity) -> Boolean,
    private val onClose: () -> Unit,
) : Application.ActivityLifecycleCallbacks {
    private sealed interface State {
        class Downloading(val progress: DownloadProgress? = null) : State
        object Checking : State
        class Ready(val apk: VerifiedApk) : State
        class Failed(val error: String?) : State
    }

    private val main = Handler(Looper.getMainLooper())
    private var state: State = State.Downloading()
    private lateinit var application: Application
    private lateinit var origin: Class<out Activity>
    private var owner: Activity? = null
    private var dialog: AlertDialog? = null
    private var bar: ProgressBar? = null
    private var en = false
    private var installRequested = false
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) showWhenFocused()
    }

    fun start(activity: Activity) {
        if (!isNewer(activity)) return onClose()
        application = activity.application
        origin = activity.javaClass
        application.registerActivityLifecycleCallbacks(this)
        onActivityResumed(activity)
        download()
    }

    override fun onActivityResumed(activity: Activity) {
        // About is available from both Reader and Library. Don't interrupt unrelated screens.
        if (activity.javaClass != origin && activity !is LibraryActivity) return
        detach()
        owner = activity
        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        showWhenFocused()
    }

    override fun onActivityPaused(activity: Activity) { if (activity === owner) detach() }
    override fun onActivityDestroyed(activity: Activity) { if (activity === owner) detach() }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    private fun detach() {
        installRequested = false
        owner?.window?.decorView?.viewTreeObserver?.removeOnWindowFocusChangeListener(focus)
        owner = null
        dialog?.dismiss()
        dialog = null
        bar = null
    }

    fun close() {
        application.unregisterActivityLifecycleCallbacks(this)
        detach()
        onClose()
    }

    private fun showWhenFocused() {
        val activity = owner ?: return
        if (dialog != null || activity.isFinishing || activity.isDestroyed || !activity.hasWindowFocus()) return
        if (!isNewer(activity)) return close()
        val theme = ReaderPreferences(activity).theme
        en = AppStrings.isEnglish(activity)
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            setPadding(pad, 0, pad, pad)
        }
        bar = progress
        val window = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, theme)
                .setTitle(if (en) "Update ${release.tagName}" else "Оновлення ${release.tagName}")
                .setMessage(if (en) "Downloading update…" else "Завантаження оновлення…")
                .setView(progress)
                .setPositiveButton(if (en) "Install" else "Встановити", null)
                .setNegativeButton(if (en) "Later" else "Пізніше", null),
            theme,
        )
        dialog = window
        window.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener {
            if (!it && dialog === window) installRequested = false
        }
        window.setOnCancelListener { if (dialog === window) close() }
        window.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { if (dialog === window) close() }
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (dialog !== window || !focused(activity)) return@setOnClickListener
            if (!isNewer(activity)) return@setOnClickListener close()
            when (val current = state) {
                is State.Ready -> verify(current.apk, install = true)
                is State.Failed -> download()
                else -> Unit
            }
        }
        // A retained success is not a standing authorization, nor proof that cache bytes survived.
        val ready = state as? State.Ready
        if (ready != null) verify(ready.apk, install = false) else render()
    }

    private fun isNewer(activity: Activity) =
        GitHubUpdater.compareVersions(release.version, GitHubUpdater.installedVersionName(activity)) > 0

    private fun focused(activity: Activity) = activity === owner && !activity.isFinishing && !activity.isDestroyed &&
        dialog?.window?.decorView?.hasWindowFocus() == true

    private fun download() {
        state = State.Downloading()
        render()
        worker.execute {
            val result = try {
                State.Ready(prepare { progress ->
                    main.post {
                        if (state is State.Downloading) {
                            state = State.Downloading(progress)
                            renderProgress(progress)
                        }
                    }
                })
            } catch (e: Exception) {
                State.Failed(e.message ?: e.javaClass.simpleName)
            }
            main.post {
                state = result
                render()
            }
        }
    }

    private fun verify(apk: VerifiedApk, install: Boolean) {
        installRequested = install
        state = State.Checking
        render()
        worker.execute {
            val valid = apk.validFor(release)
            main.post {
                state = if (valid) State.Ready(apk) else State.Failed(null)
                val activity = owner
                val authorized = installRequested
                installRequested = false
                if (valid && authorized && activity != null && focused(activity)) {
                    if (!isNewer(activity)) return@post close()
                    try {
                        if (launch(activity)) return@post close()
                    } catch (_: ActivityNotFoundException) {
                        installerUnavailable(activity)
                    } catch (_: SecurityException) {
                        installerUnavailable(activity)
                    }
                }
                render()
            }
        }
    }

    private fun installerUnavailable(activity: Activity) {
        Toast.makeText(activity, AppStrings.t(activity, "Не вдалося відкрити інсталятор", "Could not open the installer"), Toast.LENGTH_LONG).show()
    }

    private fun renderProgress(progress: DownloadProgress) {
        val window = dialog ?: return
        bar?.isIndeterminate = progress.totalBytes <= 0
        if (progress.totalBytes > 0) bar?.progress = (progress.downloadedBytes * 100 / progress.totalBytes).toInt()
        window.setMessage(VerifiedHttpDownloader.formatProgressSummary(release.tagName, progress, en))
    }

    private fun render() {
        val window = dialog ?: return
        val current = state
        val actionable = current is State.Ready || current is State.Failed
        window.setCancelable(actionable)
        val positive = window.getButton(AlertDialog.BUTTON_POSITIVE)
        positive.visibility = if (actionable) View.VISIBLE else View.GONE
        window.getButton(AlertDialog.BUTTON_NEGATIVE).visibility = positive.visibility
        bar?.visibility = if (actionable) View.GONE else View.VISIBLE
        window.setMessage(when (current) {
            is State.Downloading -> {
                if (current.progress != null) return renderProgress(current.progress)
                bar?.isIndeterminate = true
                if (en) "Downloading update…" else "Завантаження оновлення…"
            }
            State.Checking -> {
                bar?.isIndeterminate = true
                if (en) "Verifying update…" else "Перевірка оновлення…"
            }
            is State.Ready -> {
                positive.text = if (en) "Install" else "Встановити"
                if (en) "Update verified and ready to install." else "Оновлення перевірено й готове до встановлення."
            }
            is State.Failed -> {
                positive.text = if (en) "Retry" else "Повторити"
                if (current.error == null) {
                    if (en) "The update was removed or changed. Download it again." else "Оновлення видалено або змінено. Завантажте його знову."
                } else if (en) "Download failed: ${current.error}" else "Помилка завантаження: ${current.error}"
            }
        })
    }
}
