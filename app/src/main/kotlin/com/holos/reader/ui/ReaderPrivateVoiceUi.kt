package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderCapabilities
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderVoiceEnrollment
import com.holos.reader.tts.ReaderPreferences
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class PrivateVoiceMutationOutcome {
    data class Completed(val message: String, val capabilities: ReaderCapabilities) : PrivateVoiceMutationOutcome()
    data class ConfirmedRefreshFailed(val message: String, val error: Throwable) : PrivateVoiceMutationOutcome()
    data class MutationFailed(val error: Throwable) : PrivateVoiceMutationOutcome()
}

/**
 * R347: Separate confirmed mutation receipt from follow-up catalog discovery so a failed
 * refresh never misreports a committed enrollment/deletion or reissues the mutation on retry.
 */
internal fun runPrivateVoiceMutation(
    send: () -> String,
    discover: () -> ReaderCapabilities,
): PrivateVoiceMutationOutcome {
    val message = try {
        send()
    } catch (t: Throwable) {
        return PrivateVoiceMutationOutcome.MutationFailed(t)
    }
    return try {
        PrivateVoiceMutationOutcome.Completed(message, discover())
    } catch (t: Throwable) {
        PrivateVoiceMutationOutcome.ConfirmedRefreshFailed(message, t)
    }
}

internal class PrivateVoiceSampleChangedException : IOException("Approved voice sample bytes changed or became unavailable")

/**
 * R377: Bind private voice upload retries to the exact approved WAV bytes and enrollment key,
 * preventing 409 conflicts when a document provider edits or revokes the URI between retries.
 */
internal class PendingPrivateVoiceUpload(val key: String) {
    private var retainedBytes: ByteArray? = null
    private var cleared = false

    /** The serial attempt owns the sample until its PUT returns, including on cancellation. */
    fun <T> withSample(
        cancel: ReaderRequestCancellation,
        readUri: () -> ByteArray,
        send: (ByteArray) -> T,
    ): T {
        cancel.check()
        val sample = synchronized(this) {
            if (cleared) throw InterruptedIOException()
            retainedBytes.also { retainedBytes = null }
        } ?: readUri()
        try {
            synchronized(this) {
                if (cleared) throw InterruptedIOException()
            }
            cancel.check()
            return send(sample)
        } finally {
            val retained = synchronized(this) {
                if (cleared) false else {
                    retainedBytes = sample
                    true
                }
            }
            if (!retained) sample.fill(0)
        }
    }

    fun clear() {
        val sample = synchronized(this) {
            cleared = true
            retainedBytes.also { retainedBytes = null }
        }
        sample?.fill(0)
    }
}

internal class ReaderPrivateVoiceUi(
    private val activity: Activity,
    private val prefs: ReaderPreferences,
    private val chooseFile: () -> Unit,
    private val refresh: (String?) -> Unit,
) {
    private val settings = ReaderServerSettings(activity)
    private var pending: ReaderServerSettings.VoiceEnrollmentSelection? = null
    private var activeUpload: PendingPrivateVoiceUpload? = null
    private var activeTransfer: Transfer? = null
    private var closed = false

    private class Transfer(mayContinue: () -> Boolean) {
        private val cancelled = AtomicBoolean()
        val request = ReaderRequestCancellation { cancelled.get() || !mayContinue() }
        val isCancelled: Boolean get() = cancelled.get()
        var dialog: AlertDialog? = null

        fun stop() {
            cancelled.set(true)
            request.disconnect()
        }
    }

    private fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)

    fun savePendingPickerState(): String? = pending?.encode()

    fun restorePendingPickerState(raw: String?) {
        pending = ReaderServerSettings.VoiceEnrollmentSelection.decode(raw)
    }

    fun pick(endpoint: ReaderServerSettings.Endpoint, capability: ReaderVoiceEnrollment) {
        if (closed || activeTransfer != null) return
        pending = settings.selectVoiceEnrollment(endpoint, capability) ?: return notifyPickerSettingsChanged()
        try {
            chooseFile()
        } catch (_: android.content.ActivityNotFoundException) {
            pending = null
            notify(tr("Не вдалося відкрити вибір файлів.", "Could not open the file picker."))
        }
    }

    fun picked(uri: Uri?) {
        if (closed) return
        val selection = pending
        pending = null
        if (uri == null) return
        if (selection == null) {
            notify(tr(
                "Стан вибору файлу втрачено. Відкрийте «Голоси» та оберіть WAV-файл ще раз.",
                "Voice file selection was interrupted. Open Voices and select the WAV file again.",
            ))
            return
        }
        val endpoint = settings.resolveVoiceEnrollment(selection) ?: return notifyPickerSettingsChanged()
        val address = endpoint.origin.address
        val seconds = "${selection.capability.minSeconds}–${selection.capability.maxSeconds}"
        val rates = "${selection.capability.minSampleRate}–${selection.capability.maxSampleRate} Hz"
        val key = UUID.randomUUID().toString().replace("-", "")
        UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
            .setTitle(tr("Надіслати зразок голосу?", "Send voice sample?"))
            .setMessage(tr(
                "Моно WAV PCM 16 біт ($seconds с, $rates) буде надіслано на $address. Сервер створить і збереже вектор голосу. Надсилайте лише власний запис або запис, на використання якого маєте згоду.",
                "The 16-bit mono PCM WAV ($seconds seconds, $rates) will be sent to $address. Your server will create and store a voice embedding. Upload your own recording or a recording you have permission to use.",
            ))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Надіслати", "Upload")) { _, _ ->
                if (!closed && activeTransfer == null) {
                    activeUpload?.clear()
                    val bound = PendingPrivateVoiceUpload(key)
                    activeUpload = bound
                    upload(endpoint, selection, uri, bound)
                }
            }, prefs.theme)
    }

    private fun upload(
        endpoint: ReaderServerSettings.Endpoint,
        selection: ReaderServerSettings.VoiceEnrollmentSelection,
        uri: Uri,
        bound: PendingPrivateVoiceUpload,
    ) {
        if (activeUpload !== bound) return
        val abandon: () -> Unit = {
            bound.clear()
            if (activeUpload === bound) activeUpload = null
        }
        val mayContinue = { settings.isVoiceEnrollmentAllowed(selection) }
        if (!mayContinue()) {
            abandon()
            notifyPickerSettingsChanged()
            return
        }
        var enrolledId: String? = null
        transfer(
            endpoint = endpoint,
            message = tr("Читання файлу…", "Reading WAV…"),
            retry = { upload(endpoint, selection, uri, bound) },
            onConfirmedOrAbandoned = abandon,
            mayContinue = mayContinue,
            capability = selection.capability,
            enrolledVoiceIdProvider = { enrolledId },
        ) { api, cancel, progress ->
            val current = api.discover(cancel).voiceEnrollment ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            if (current != selection.capability) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            bound.withSample(cancel, { readSample(uri, current.maxBytes, cancel) }) { sample ->
                enrolledId = api.enrollVoice(bound.key, sample, current, cancel, mayContinue, progress)
            }
            tr("Власний голос додано.", "Your voice was added.")
        }
    }

    private fun readSample(uri: Uri, limit: Int, cancel: ReaderRequestCancellation): ByteArray {
        cancel.check()
        var bytes = ByteArray(minOf(16 * 1024, limit))
        var size = 0
        var handedOff = false
        try {
            activity.contentResolver.openInputStream(uri)?.use { input ->
                while (true) {
                    cancel.check()
                    if (size == bytes.size) {
                        val extra = input.read()
                        cancel.check()
                        if (extra < 0) break
                        if (size == limit) throw ReaderApiException(ReaderApiProblem.SERVER, 413)
                        val previous = bytes
                        bytes = previous.copyOf(minOf(previous.size * 2, limit))
                        previous.fill(0)
                        bytes[size++] = extra.toByte()
                        continue
                    }
                    val read = input.read(bytes, size, bytes.size - size)
                    if (read < 0) break
                    size += read
                }
            } ?: throw PrivateVoiceSampleChangedException()
            cancel.check()
            if (size < 44) throw ReaderApiException(ReaderApiProblem.SERVER, 422)
            handedOff = size == bytes.size
            return if (handedOff) bytes else bytes.copyOf(size)
        } finally {
            if (!handedOff) bytes.fill(0)
        }
    }

    fun delete(endpoint: ReaderServerSettings.Endpoint, id: String, name: String, selected: Boolean) {
        if (closed || activeTransfer != null || !settings.isAllowed(endpoint)) return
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
        val transfer = activeTransfer
        transfer?.stop()
        activeTransfer = null
        closed = true
        pending = null
        activeUpload?.clear()
        activeUpload = null
        transfer?.dialog?.dismiss()
    }

    private fun refreshCatalogOnly(endpoint: ReaderServerSettings.Endpoint, confirmedMessage: String?, enrolledVoiceId: String? = null) {
        if (closed || activeTransfer != null || !settings.isAllowed(endpoint)) return
        val transfer = Transfer { settings.isAllowed(endpoint) }
        activeTransfer = transfer
        val watcher = settings.watchNarrationEndpoint(endpoint, transfer::stop)
        val scale = activity.resources.displayMetrics.density
        val status = TextView(activity).apply {
            text = tr("Оновлення каталогу голосів…", "Refreshing voice catalog…")
        }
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
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> transfer.stop() }
            .setOnCancelListener { transfer.stop() }, prefs.theme)
        transfer.dialog = dialog
        Thread({
            val result = runCatching { ReaderApiV1(endpoint.origin, endpoint.token).discover(transfer.request) }
            watcher.close()
            activity.runOnUiThread {
                if (activeTransfer !== transfer) return@runOnUiThread
                activeTransfer = null
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                if (transfer.isCancelled || !settings.isAllowed(endpoint)) return@runOnUiThread
                result.onSuccess { caps ->
                    if (settings.saveTested(endpoint, caps, endpoint)) {
                        refresh(null)
                        notify(confirmedMessage ?: tr("Каталог голосів оновлено.", "Voice catalog refreshed."))
                    }
                }.onFailure {
                    showRefreshOnlyRetryDialog(endpoint, confirmedMessage)
                }
            }
        }, "ReaderPrivateVoiceRefresh").start()
    }

    private fun showRefreshOnlyRetryDialog(endpoint: ReaderServerSettings.Endpoint, confirmedMessage: String?, enrolledVoiceId: String? = null) {
        val header = confirmedMessage?.let { "$it\n\n" }.orEmpty()
        UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
            .setMessage(
                header + tr(
                    "Не вдалося оновити каталог голосів із сервера. Оновіть каталог пізніше — повторно надсилати файл не потрібно.",
                    "Could not refresh the voice catalog from the server. Refresh the catalog when ready — no re-upload is needed.",
                ),
            )
            .setNegativeButton(tr("Закрити", "Close"), null)
            .setPositiveButton(tr("Оновити каталог", "Refresh catalog")) { _, _ ->
                refreshCatalogOnly(endpoint, confirmedMessage, enrolledVoiceId)
            }, prefs.theme)
    }

    private fun transfer(
        endpoint: ReaderServerSettings.Endpoint,
        message: String,
        retry: (() -> Unit)? = null,
        onConfirmedOrAbandoned: () -> Unit = {},
        mayContinue: () -> Boolean = { settings.isAllowed(endpoint) },
        capability: ReaderVoiceEnrollment? = null,
        enrolledVoiceIdProvider: () -> String? = { null },
        send: (ReaderApiV1, ReaderRequestCancellation, (Int, Int) -> Unit) -> String,
    ) {
        if (closed || activeTransfer != null || !mayContinue()) {
            onConfirmedOrAbandoned()
            return
        }
        val transfer = Transfer(mayContinue)
        val cancel = transfer.request
        activeTransfer = transfer
        val watcher = settings.watchNarrationEndpoint(endpoint, transfer::stop)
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
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> transfer.stop() }
            .setOnCancelListener { transfer.stop() }, prefs.theme)
        transfer.dialog = dialog
        Thread({
            val api = ReaderApiV1(endpoint.origin, endpoint.token)
            val outcome = runPrivateVoiceMutation(
                send = {
                    send(api, cancel) { done, total ->
                        activity.runOnUiThread {
                            if (activeTransfer === transfer && !transfer.isCancelled && dialog.isShowing) {
                                bar.isIndeterminate = done == total
                                bar.progress = done * 100 / total
                                status.text = if (done == total) tr("Сервер створює голос…", "Server is creating your voice…")
                                    else tr("Надсилання зразка…", "Uploading sample…")
                            }
                        }
                    }
                },
                discover = { api.discover(cancel) },
            )
            watcher.close()
            activity.runOnUiThread {
                if (activeTransfer !== transfer) return@runOnUiThread
                activeTransfer = null
                if (activity.isDestroyed || activity.isFinishing) {
                    onConfirmedOrAbandoned()
                    return@runOnUiThread
                }
                if (dialog.isShowing) dialog.dismiss()
                if (transfer.isCancelled || !mayContinue()) {
                    onConfirmedOrAbandoned()
                    return@runOnUiThread
                }
                when (outcome) {
                    is PrivateVoiceMutationOutcome.Completed -> {
                        onConfirmedOrAbandoned()
                        if (settings.saveTested(endpoint, outcome.capabilities, endpoint)) {
                            refresh(null)
                            notify(outcome.message)
                        }
                    }
                    is PrivateVoiceMutationOutcome.ConfirmedRefreshFailed -> {
                        onConfirmedOrAbandoned()
                        showRefreshOnlyRetryDialog(endpoint, outcome.message, enrolledVoiceIdProvider())
                    }
                    is PrivateVoiceMutationOutcome.MutationFailed -> {
                        val failure = outcome.error
                        if (failure is PrivateVoiceSampleChangedException) {
                            onConfirmedOrAbandoned()
                            UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
                                .setMessage(tr(
                                    "Вибраний WAV-файл змінився або став недоступним. Оновіть каталог, щоб перевірити, чи зберігся голос, або виберіть файл знову.",
                                    "The selected WAV file changed or is no longer readable. Refresh the catalog to check whether the voice was saved, or pick a file again.",
                                ))
                                .setNegativeButton(tr("Закрити", "Close"), null)
                                .setPositiveButton(tr("Оновити каталог", "Refresh catalog")) { _, _ ->
                                    refreshCatalogOnly(endpoint, null)
                                }, prefs.theme)
                            return@runOnUiThread
                        }
                        val detail = errorDetail(failure)
                        val apiErr = failure as? ReaderApiException
                        if (retry != null && (apiErr?.problem == ReaderApiProblem.NETWORK || apiErr?.httpStatus == 503)) {
                            UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, prefs.theme)
                                .setMessage(detail)
                                .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> onConfirmedOrAbandoned() }
                                .setOnCancelListener { onConfirmedOrAbandoned() }
                                .setPositiveButton(tr("Повторити", "Retry")) { _, _ -> retry() }, prefs.theme)
                        } else {
                            onConfirmedOrAbandoned()
                            notify(detail)
                        }
                    }
                }
            }
        }, "ReaderPrivateVoice").start()
    }

    private fun errorDetail(failure: Throwable, capability: ReaderVoiceEnrollment? = null): String =
        formatPrivateVoiceEnrollmentError(failure, capability, isUkrainian = tr("uk", "en") == "uk")

    private fun notifyPickerSettingsChanged() = notify(tr(
        "Налаштування сервера змінилися. Відкрийте «Голоси» та оберіть WAV-файл ще раз.",
        "Server settings changed. Open Voices and select the WAV file again.",
    ))

    private fun notify(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}

internal fun formatPrivateVoiceEnrollmentError(
    failure: Throwable,
    capability: ReaderVoiceEnrollment? = null,
    isUkrainian: Boolean,
): String {
    fun loc(uk: String, en: String) = if (isUkrainian) uk else en
    val apiErr = failure as? ReaderApiException
    return when (apiErr?.httpStatus) {
    401, 403 -> loc("Сервер відхилив доступ. Перевірте токен.", "The server denied access. Check the access token.")
    409 -> when (apiErr.errorCode) {
        "private_voice_limit" -> loc(
            "Ліміт приватних голосів на цьому сервері вичерпано. Видаліть невикористаний голос або зверніться до оператора сервера за додатковим місцем.",
            "Your private voice quota on this server is full. Review and remove an existing voice or ask the server operator for more capacity.",
        )
        "voice_enrollment_conflict" -> loc(
            "Цей ключ завантаження вже використано для іншого запису. Виберіть WAV-файл ще раз, щоб почати нове завантаження.",
            "This upload key was already used for different audio. Pick the WAV file again to start a fresh upload.",
        )
        else -> loc(
            "Сервер відхилив завантаження голосу через конфлікт. Спробуйте ще раз пізніше.",
            "The server rejected this voice upload due to a conflict. Try again later.",
        )
    }
    410 -> loc("Цей голос уже видалено. Виберіть WAV знову.", "That voice was already deleted. Pick a WAV again.")
    413 -> loc("Файл перевищує ліміт сервера.", "The file exceeds the server’s size limit.")
    422 -> if (capability != null) {
        val sec = "${capability.minSeconds}–${capability.maxSeconds}"
        val hz = "${capability.minSampleRate}–${capability.maxSampleRate} Hz"
        loc(
            "Потрібен справний моно WAV PCM 16 біт ($sec с, $hz).",
            "Choose a valid 16-bit mono PCM WAV ($sec seconds, $hz).",
        )
    } else {
        loc("Потрібен справний моно WAV PCM 16 біт у межах тривалості й частоти сервера.",
            "Choose a valid 16-bit mono PCM WAV within the server’s duration and sample-rate limits.")
    }
    503 -> loc("Сервер обробляє інший голос. Повторіть.", "The server is processing another voice. Try again.")
    else -> loc("Не вдалося оновити власні голоси. Перевірте сервер і повторіть.",
        "Could not update private voices. Check the server and try again.")
    }
}

