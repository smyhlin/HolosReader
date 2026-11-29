package com.holos.reader.ui

import android.app.Activity
import android.net.Uri
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderVoiceEnrollment
import com.holos.reader.tts.ReaderPreferences
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal class ReaderPrivateVoiceUi(
    private val activity: Activity,
    private val prefs: ReaderPreferences,
    private val chooseFile: () -> Unit,
    private val refresh: () -> Unit,
) {
    private val settings = ReaderServerSettings(activity)
    private data class Selection(val endpoint: ReaderServerSettings.Endpoint, val capability: ReaderVoiceEnrollment)
    private var pending: Selection? = null
    private var cancelActive: (() -> Unit)? = null

    private fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)

    fun pick(endpoint: ReaderServerSettings.Endpoint, capability: ReaderVoiceEnrollment) {
        if (cancelActive != null || !settings.isAllowed(endpoint)) return
        pending = Selection(endpoint, capability)
        try {
            chooseFile()
        } catch (_: android.content.ActivityNotFoundException) {
            pending = null
            notify(tr("Не вдалося відкрити вибір файлів.", "Could not open the file picker."))
        }
    }

    fun picked(uri: Uri?) {
        val selection = pending ?: return
        pending = null
        if (uri == null || !settings.isAllowed(selection.endpoint)) return
        val address = selection.endpoint.origin.address
        val seconds = "${selection.capability.minSeconds}–${selection.capability.maxSeconds}"
        val key = UUID.randomUUID().toString().replace("-", "")
        UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
            .setTitle(tr("Надіслати зразок голосу?", "Send voice sample?"))
            .setMessage(tr(
                "Моно WAV PCM 16 біт ($seconds с) буде надіслано на $address. Сервер створить і збереже вектор голосу. Надсилайте лише власний запис або запис, на використання якого маєте згоду.",
                "The 16-bit mono PCM WAV ($seconds seconds) will be sent to $address. Your server will create and store a voice embedding. Upload your own recording or a recording you have permission to use.",
            ))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Надіслати", "Upload")) { _, _ -> upload(selection, uri, key) }, prefs.theme)
    }

    private fun upload(selection: Selection, uri: Uri, key: String) {
        val starting = tr("Читання файлу…", "Reading WAV…")
        transfer(selection.endpoint, starting, retry = { upload(selection, uri, key) }) { api, cancel, progress ->
            val current = api.discover(cancel).voiceEnrollment ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            if (current != selection.capability) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            val sample = activity.contentResolver.openInputStream(uri)?.use { input ->
                val result = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    cancel.check()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (result.size() + read > current.maxBytes) throw ReaderApiException(ReaderApiProblem.SERVER, 413)
                    result.write(buffer, 0, read)
                }
                if (result.size() < 44) throw ReaderApiException(ReaderApiProblem.SERVER, 422)
                result.toByteArray()
            } ?: throw IOException("Unavailable voice file")
            try {
                api.enrollVoice(key, sample, current, cancel, { settings.isAllowed(selection.endpoint) }, progress)
            } finally {
                sample.fill(0)
            }
            tr("Власний голос додано.", "Your voice was added.")
        }
    }

    fun delete(endpoint: ReaderServerSettings.Endpoint, id: String, name: String, selected: Boolean) {
        if (cancelActive != null || !settings.isAllowed(endpoint)) return
        UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
            .setTitle(tr("Видалити голос?", "Delete voice?"))
            .setMessage(tr(
                "«$name» буде видалено з каталогу сервера. Уже збережене аудіо залишиться доступним.",
                "“$name” will be removed from the server catalog. Audio you already saved remains available.",
            ))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Видалити", "Delete")) { _, _ ->
                transfer(endpoint, tr("Видалення голосу…", "Deleting voice…")) { api, cancel, _ ->
                    api.deletePrivateVoice(id, cancel)
                    if (selected) tr("Голос видалено. Виберіть інший для озвучки.", "Voice deleted. Choose a replacement for narration.")
                    else tr("Голос видалено.", "Voice deleted.")
                }
            }, prefs.theme)
    }

    fun close() {
        pending = null
        cancelActive?.invoke()
    }

    private fun transfer(
        endpoint: ReaderServerSettings.Endpoint,
        message: String,
        retry: (() -> Unit)? = null,
        send: (ReaderApiV1, ReaderRequestCancellation, (Int, Int) -> Unit) -> String,
    ) {
        if (cancelActive != null || !settings.isAllowed(endpoint)) return
        val cancelled = AtomicBoolean()
        val cancel = ReaderRequestCancellation { cancelled.get() || !settings.isAllowed(endpoint) }
        val stop: () -> Unit = {
            cancelled.set(true)
            cancel.disconnect()
        }
        cancelActive = stop
        val watcher = settings.watchNarrationEndpoint(endpoint, stop)
        val scale = activity.resources.displayMetrics.density
        val status = TextView(activity).apply { text = message }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * scale).toInt()
            setPadding(padding, padding, padding, 0)
            addView(status)
            addView(bar)
        }
        val dialog = UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
            .setView(layout)
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> stop() }
            .setOnCancelListener { stop() }, prefs.theme)
        Thread({
            val result = runCatching {
                val api = ReaderApiV1(endpoint.origin, endpoint.token)
                val success = send(api, cancel) { done, total ->
                    activity.runOnUiThread {
                        if (!cancelled.get() && dialog.isShowing) {
                            bar.isIndeterminate = done == total
                            bar.progress = done * 100 / total
                            status.text = if (done == total) tr("Сервер створює голос…", "Server is creating your voice…")
                                else tr("Надсилання зразка…", "Uploading sample…")
                        }
                    }
                }
                success to api.discover(cancel)
            }
            watcher.close()
            activity.runOnUiThread {
                cancelActive = null
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                if (cancelled.get() || !settings.isAllowed(endpoint)) return@runOnUiThread
                result.onSuccess { (success, caps) ->
                    if (settings.saveTested(endpoint, caps, endpoint)) {
                        refresh()
                        notify(success)
                    }
                }.onFailure { failure ->
                    val detail = errorDetail(failure)
                    val api = failure as? ReaderApiException
                    if (retry != null && (api?.problem == ReaderApiProblem.NETWORK || api?.httpStatus == 503)) {
                        UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
                            .setMessage(detail)
                            .setNegativeButton(tr("Скасувати", "Cancel"), null)
                            .setPositiveButton(tr("Повторити", "Retry")) { _, _ -> retry() }, prefs.theme)
                    } else notify(detail)
                }
            }
        }, "ReaderPrivateVoice").start()
    }

    private fun errorDetail(failure: Throwable): String = when ((failure as? ReaderApiException)?.httpStatus) {
        401, 403 -> tr("Сервер відхилив доступ. Перевірте токен.", "The server denied access. Check the access token.")
        409 -> tr("Сервер відхилив повтор або вичерпано ліміт голосів.", "The server rejected this retry or its private voice limit was reached.")
        410 -> tr("Цей голос уже видалено. Виберіть WAV знову.", "That voice was already deleted. Pick a WAV again.")
        413 -> tr("Файл перевищує ліміт сервера.", "The file exceeds the server’s size limit.")
        422 -> tr("Потрібен справний моно WAV PCM 16 біт у межах тривалості сервера.",
            "Choose a valid 16-bit mono PCM WAV within the server’s duration limit.")
        503 -> tr("Сервер обробляє інший голос. Повторіть.", "The server is processing another voice. Try again.")
        else -> tr("Не вдалося оновити власні голоси. Перевірте сервер і повторіть.",
            "Could not update private voices. Check the server and try again.")
    }

    private fun notify(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
