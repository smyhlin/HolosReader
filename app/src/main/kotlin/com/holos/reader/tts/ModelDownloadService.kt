package com.holos.reader.tts

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderSettingsActivity
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/** A user-started transfer that outlives the library or settings screen. */
class ModelDownloadService : Service() {
    internal data class Status(
        val title: String,
        val message: String,
        val percent: Int?,
        val running: Boolean,
        val failed: Boolean = false,
        val isModel: Boolean,
        val cancelling: Boolean = false,
        val cancelled: Boolean = false,
        val requestKey: String? = null,
    )

    internal data class QueuedDownload(val key: String, val title: String)

    private class Task(
        val title: String,
        val model: TtsModelId?,
        val addon: OnnxAddonId?,
        val preferFp16: Boolean,
    ) {
        val key = when {
            model != null -> "model/${model.name}"
            addon == OnnxAddonId.CONTEXTUAL_STRESS -> "addon/${addon.name}/$preferFp16"
            else -> "addon/${checkNotNull(addon).name}"
        }
        val requestKey = "$key/${requestIds.incrementAndGet()}"
        val queueEntry = QueuedDownload(
            requestKey,
            if (addon == OnnxAddonId.CONTEXTUAL_STRESS) "$title · ${if (preferFp16) "FP16" else "INT8"}" else title,
        )
        val cancellation = DownloadCancellation()
        val cancelled get() = cancellation.token
        var cancelledByUser = false
    }

    private var foregroundReady = false
    private var lastStartId = 0
    private var ownedTask: Task? = null
    private var downloadThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        service = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            intent.getStringExtra(EXTRA_DOWNLOAD_KEY)?.let(::cancelActive)
            if (ownedTask == null && activeTask == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (ownedTask != null) return START_NOT_STICKY
        val task = activeTask
        val initial = status
        if (task == null || initial == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, notification(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (error: RuntimeException) {
            finishTask(task, error.message ?: text("Не вдалося почати завантаження", "Could not start download"))
            return START_NOT_STICKY
        }
        notifications.cancel(RESULT_NOTIFICATION_ID)
        foregroundReady = true
        launchTransfer(task)
        return START_NOT_STICKY
    }

    private fun launchTransfer(task: Task) {
        ownedTask = task
        downloadThread = Thread({ download(task) }, "HolosModelDownload").apply { start() }
    }

    private fun download(task: Task) {
        var lastUpdate = -500L
        val progress: (String, Int) -> Unit = { message, percent ->
            if (task.cancelled.get()) throw InterruptedIOException()
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 500L) {
                lastUpdate = now
                main.post {
                    if (activeTask === task && !task.cancelled.get()) {
                        Status(task.title, message, percent.coerceIn(0, 100), true, isModel = task.model != null, requestKey = task.requestKey).let {
                            publish(it)
                            postNotification(NOTIFICATION_ID, it)
                        }
                    }
                }
            }
        }
        var failure: String? = null
        try {
            withFileAccess {
                if (task.cancelled.get()) throw InterruptedIOException("Download cancelled")
                val prefs = ReaderPreferences(applicationContext)
                val model = task.model
                if (model != null) {
                    HolosModelManager.downloadBundle(
                        applicationContext, model, task.cancelled, task.cancellation, progress,
                    )
                    task.cancellation.complete {
                        if (prefs.selectedTtsModelId == model) HolosEngineHolder.resetEngine()
                    }
                } else {
                    val addon = checkNotNull(task.addon)
                    OnnxAddonManager.downloadAddon(
                        applicationContext, addon, task.preferFp16, task.cancelled, task.cancellation, progress,
                    )
                    task.cancellation.complete {
                        when (addon) {
                            OnnxAddonId.FLASH_SR -> prefs.flashSrEnabled = true
                            OnnxAddonId.UK_EMOTION -> prefs.emotionPacingEnabled = true
                            OnnxAddonId.CONTEXTUAL_STRESS -> prefs.contextualStressEnabled = true
                            OnnxAddonId.VOICE_ENCODER -> Unit
                        }
                        HolosEngineHolder.resetAddons()
                    }
                }
            }
        } catch (error: Exception) {
            failure = error.localizedMessage ?: error.javaClass.simpleName
        } finally {
            task.cancellation.finish()
            main.post { finishTask(task, failure) }
        }
    }

    private fun finishTask(task: Task, failure: String?) {
        if (activeTask !== task) return
        val completed = task.cancellation.completed
        val wasCancelled = task.cancelledByUser && !completed
        val error = when {
            wasCancelled -> null
            task.cancelled.get() && !completed -> text("Завантаження перервано. Спробуйте ще раз.", "Download interrupted. Try again.")
            else -> failure
        }
        val result = Status(
            task.title,
            if (wasCancelled) text(
                "Завантаження скасовано. Готові файли та завантажені частини збережено для повторної спроби.",
                "Download cancelled. Completed files and partial downloads are kept for retry.",
            ) else error ?: text("Завантаження завершено", "Download complete"),
            null,
            running = false,
            failed = error != null,
            isModel = task.model != null,
            cancelled = wasCancelled,
            requestKey = task.requestKey,
        )
        ownedTask = null
        downloadThread = null
        val next = requests.finish(task, canContinue = foregroundReady)
        if (next == null) {
            foregroundReady = false
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        if (!events.finish(result)) postNotification(RESULT_NOTIFICATION_ID, result)
        publishQueue()
        if (next != null) {
            val initial = preparing(this, next)
            publish(initial)
            postNotification(NOTIFICATION_ID, initial)
            launchTransfer(next)
        } else {
            stopSelf(lastStartId)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        foregroundReady = false
        ownedTask?.let { VerifiedHttpDownloader.cancel(it.cancelled) }
        downloadThread?.interrupt()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        foregroundReady = false
        ownedTask?.let { VerifiedHttpDownloader.cancel(it.cancelled) }
        downloadThread?.interrupt()
        if (service === this) service = null
        super.onDestroy()
    }

    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))
    private fun text(uk: String, en: String) = AppStrings.t(this, uk, en)

    private fun createChannel() {
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, text("Завантаження моделей", "Model downloads"), NotificationManager.IMPORTANCE_LOW)
                .apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC },
        )
    }

    private fun notification(status: Status): Notification {
        val settings = Intent(this, ReaderSettingsActivity::class.java)
            .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 4)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(this, 17, settings, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(status.title)
            .setContentText(status.message)
            .setStyle(Notification.BigTextStyle().bigText(status.message))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(status.running)
            .setAutoCancel(!status.running)
            .apply {
                if (status.running) setProgress(100, status.percent ?: 0, status.percent == null)
                val active = activeTask
                if (status.running && !status.cancelling && active != null) {
                    val cancelIntent = Intent(this@ModelDownloadService, ModelDownloadService::class.java)
                        .setAction(ACTION_CANCEL)
                        .setData(android.net.Uri.parse("holos-download:${android.net.Uri.encode(active.requestKey)}"))
                        .putExtra(EXTRA_DOWNLOAD_KEY, active.requestKey)
                    val cancel = PendingIntent.getService(
                        this@ModelDownloadService, 18, cancelIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    addAction(Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this@ModelDownloadService, R.drawable.ic_close),
                        text("Скасувати", "Cancel"), cancel,
                    ).build())
                }
            }
            .build()
    }

    private fun postNotification(id: Int, status: Status) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            notifications.notify(id, notification(status))
        }
    }

    companion object {
        private const val ACTION_CANCEL = "com.holos.reader.action.CANCEL_MODEL_DOWNLOAD"
        private const val EXTRA_DOWNLOAD_KEY = "download_key"
        private var application: Context? = null
        private var service: ModelDownloadService? = null
        private const val CHANNEL_ID = "model_downloads"
        private const val NOTIFICATION_ID = 4201
        private const val RESULT_NOTIFICATION_ID = 4202
        private val main = Handler(Looper.getMainLooper())
        private val fileLock = ReentrantLock()
        private val events = ModelDownloadEvents()
        private val requests = ModelDownloadQueue<Task> { it.key }
        private val requestIds = AtomicLong()
        private val queueObservers = LinkedHashSet<(List<QueuedDownload>) -> Unit>()
        private val activeTask: Task? get() = requests.active
        internal val activeDownload: QueuedDownload? get() = activeTask?.queueEntry
        internal val queuedDownloads: List<QueuedDownload> get() = requests.pending.map { it.queueEntry }

        internal fun addonDownloadState(context: Context, addon: OnnxAddonId): AddonDownloadState =
            requests.addonDownloadState({ it.addon == addon }) { OnnxAddonManager.isAddonReady(context, addon) }

        internal val status: Status? get() = events.status
        internal val installedRevision: Long get() = events.installedRevision

        internal fun <T> withFileAccess(block: () -> T): T {
            fileLock.lockInterruptibly()
            try {
                return block()
            } finally {
                fileLock.unlock()
            }
        }

        internal fun observe(
            listener: (Status?) -> Unit,
            refreshInstalled: (Status) -> Unit,
            showSuccess: (Status) -> Boolean,
        ) = events.observe(listener, refreshInstalled, showSuccess)

        internal fun removeObserver(listener: (Status?) -> Unit) = events.remove(listener)

        private fun publish(value: Status) = events.publish(value)

        internal fun observeQueue(listener: (List<QueuedDownload>) -> Unit) {
            queueObservers += listener
            listener(queuedDownloads)
        }

        internal fun removeQueueObserver(listener: (List<QueuedDownload>) -> Unit) {
            queueObservers -= listener
        }

        /** Snapshot the key in the UI so a stale dialog cannot cancel the next transfer. */
        internal fun cancelActive(expectedKey: String): Boolean {
            val task = activeTask?.takeIf { it.requestKey == expectedKey } ?: return false
            if (!task.cancellation.cancel()) return false
            task.cancelledByUser = true
            VerifiedHttpDownloader.cancel(task.cancelled)
            service?.takeIf { it.ownedTask === task }?.downloadThread?.interrupt()
            val context = application ?: return true
            val cancelling = Status(
                task.title, AppStrings.t(context, "Скасування…", "Cancelling…"), null,
                running = true, isModel = task.model != null, cancelling = true, requestKey = task.requestKey,
            )
            publish(cancelling)
            service?.postNotification(NOTIFICATION_ID, cancelling)
            return true
        }

        internal fun removeQueued(key: String) {
            val task = requests.pending.firstOrNull { it.requestKey == key } ?: return
            if (requests.remove(task.key)) publishQueue()
        }

        private fun publishQueue() {
            val queued = queuedDownloads
            queueObservers.toList().forEach { it(queued) }
        }

        internal fun startModel(activity: Activity, model: TtsModelId): DownloadRequestResult =
            start(activity, Task(TtsModelCatalog.byId(model).displayName(AppStrings.isEnglish(activity)), model, null, false))

        internal fun startAddon(activity: Activity, addon: OnnxAddonId, preferFp16: Boolean): DownloadRequestResult =
            start(activity, Task(OnnxAddonCatalog.byId(addon).title(AppStrings.isEnglish(activity)), null, addon, preferFp16))

        private fun preparing(context: Context, task: Task) = Status(
            task.title,
            AppStrings.t(context, "Підготовка завантаження…", "Preparing download…"),
            null,
            running = true,
            isModel = task.model != null,
            requestKey = task.requestKey,
        )

        private fun start(activity: Activity, task: Task): DownloadRequestResult {
            application = activity.applicationContext
            val request = requests.offer(task)
            when (request) {
                DownloadRequestResult.QUEUED -> {
                    publishQueue()
                    Toast.makeText(activity, AppStrings.t(activity, "Додано до черги", "Added to download queue"), Toast.LENGTH_SHORT).show()
                    return request
                }
                DownloadRequestResult.DUPLICATE -> {
                    Toast.makeText(
                        activity,
                        AppStrings.t(activity, "Це завантаження вже триває або в черзі", "This download is already running or queued"),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return request
                }
                else -> Unit
            }
            val initial = preparing(activity, task)
            publish(initial)
            try {
                activity.startForegroundService(Intent(activity, ModelDownloadService::class.java))
            } catch (error: RuntimeException) {
                requests.finish(task, canContinue = false)
                publishQueue()
                publish(initial.copy(message = error.localizedMessage ?: initial.message, running = false, failed = true))
                return DownloadRequestResult.FAILED
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !ReaderPreferences(activity).modelDownloadNotificationPermissionAsked
            ) {
                ReaderPreferences(activity).modelDownloadNotificationPermissionAsked = true
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 420)
            }
            return request
        }
    }
}
