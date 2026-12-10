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
import com.holos.reader.remote.ReaderCapabilities
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderVoiceEnrollment
import com.holos.reader.tts.ReaderPreferences
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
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
    private var expectedSha256: String? = null
    private var retainedBytes: ByteArray? = null

    fun sha256OrNull(): String? = expectedSha256

    @Synchronized
    fun bytesForAttempt(readUri: () -> ByteArray): ByteArray {
        retainedBytes?.let { return it.copyOf() }
        val loaded = readUri()
        val digest = sha256Hex(loaded)
        val expected = expectedSha256
        if (expected == null) {
            expectedSha256 = digest
            retainedBytes = loaded.copyOf()
            return loaded
        }
        if (digest != expected) {
            loaded.fill(0)
            throw PrivateVoiceSampleChangedException()
        }
        retainedBytes = loaded.copyOf()
        return loaded
    }

    /** Clears retained RAM copy while preserving expectedSha256 to detect any subsequent URI mutation. */
    @Synchronized
    fun evictBufferKeepDigest() {
        retainedBytes?.fill(0)
        retainedBytes = null
    }

    @Synchronized
    fun clear() {
        retainedBytes?.fill(0)
        retainedBytes = null
        expectedSha256 = null
    }

    companion object {
        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/**
 * R454: Serializable, secret-free identity for a pending private voice WAV picker request so
 * Activity recreation can revalidate the still-approved endpoint and resume confirmation safely.
 * Never stores bearer tokens or WAV sample bytes.
 */
internal data class PendingPrivateVoicePickerState(
    val originAddress: String,
    val credentialGeneration: Long,
    val enrollmentCapability: ReaderVoiceEnrollment,
) {
    fun encode(): String = "$originAddress\n$credentialGeneration\n${enrollmentCapability.encode()}"

    fun matches(originAddress: String, credentialGeneration: Long, capability: ReaderVoiceEnrollment?): Boolean =
        this.originAddress == originAddress &&
            this.credentialGeneration == credentialGeneration &&
            this.enrollmentCapability == capability

    companion object {
        fun decode(raw: String?): PendingPrivateVoicePickerState? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('\n', limit = 3)
            if (parts.size != 3) return null
            val origin = parts[0].trim()
            val generation = parts[1].trim().toLongOrNull() ?: return null
            val cap = ReaderVoiceEnrollment.decode(parts[2].trim()) ?: return null
            if (origin.isEmpty() || generation < 0L) return null
            return PendingPrivateVoicePickerState(origin, generation, cap)
        }
    }
}

internal class ReaderPrivateVoiceUi(
    private val activity: Activity,
    private val prefs: ReaderPreferences,
    private val chooseFile: () -> Unit,
    private val refresh: () -> Unit,
) {
    private val settings = ReaderServerSettings(activity)
    private data class Selection(
        val endpoint: ReaderServerSettings.Endpoint,
        val credentialGeneration: Long,
        val capability: ReaderVoiceEnrollment,
    )
    private var pending: Selection? = null
    private var restoredPending: PendingPrivateVoicePickerState? = null
    private var activeUpload: PendingPrivateVoiceUpload? = null
    private var cancelActive: (() -> Unit)? = null

    private fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)

    fun savePendingPickerState(): String? {
        pending?.let {
            return PendingPrivateVoicePickerState(it.endpoint.origin.address, it.credentialGeneration, it.capability).encode()
        }
        return restoredPending?.encode()
    }

    fun restorePendingPickerState(raw: String?) {
        restoredPending = PendingPrivateVoicePickerState.decode(raw)
    }

    fun pick(endpoint: ReaderServerSettings.Endpoint, capability: ReaderVoiceEnrollment) {
        if (cancelActive != null || !settings.isAllowed(endpoint)) return
        pending = Selection(endpoint, settings.credentialGeneration(), capability)
        restoredPending = null
        try {
            chooseFile()
        } catch (_: android.content.ActivityNotFoundException) {
            pending = null
            notify(tr("Не вдалося відкрити вибір файлів.", "Could not open the file picker."))
        }
    }

    fun picked(uri: Uri?) {
        val direct = pending
        val restored = restoredPending
        pending = null
        restoredPending = null
        if (uri == null) return
        val selection = direct?.let { sel ->
            if (settings.credentialGeneration() == sel.credentialGeneration && settings.isAllowed(sel.endpoint)) {
                sel
            } else {
                notify(
                    tr(
                        "Налаштування сервера змінилися. Відкрийте «Голоси» та оберіть WAV-файл ще раз.",
                        "Server settings changed. Open Voices and select the WAV file again.",
                    ),
                )
                return
            }
        } ?: restored?.let { state ->
            val current = settings.forNarration()
            val overview = settings.overview()
            val currentGen = settings.credentialGeneration()
            if (
                current != null &&
                settings.isAllowed(current) &&
                state.matches(current.origin.address, currentGen, overview?.voiceEnrollment)
            ) {
                Selection(current, currentGen, state.enrollmentCapability)
            } else {
                notify(
                    tr(
                        "Налаштування сервера змінилися. Відкрийте «Голоси» та оберіть WAV-файл ще раз.",
                        "Server settings changed. Open Voices and select the WAV file again.",
                    ),
                )
                return
            }
        } ?: run {
            notify(
                tr(
                    "Стан вибору файлу втрачено. Відкрийте «Голоси» та оберіть WAV-файл ще раз.",
                    "Voice file selection was interrupted. Open Voices and select the WAV file again.",
                ),
            )
            return
        }
        if (!settings.isAllowed(selection.endpoint)) {
            notify(
                tr(
                    "Налаштування сервера змінилися. Відкрийте «Голоси» та оберіть WAV-файл ще раз.",
                    "Server settings changed. Open Voices and select the WAV file again.",
                ),
            )
            return
        }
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
            .setPositiveButton(tr("Надіслати", "Upload")) { _, _ ->
                activeUpload?.clear()
                val bound = PendingPrivateVoiceUpload(key)
                activeUpload = bound
                upload(selection, uri, bound)
            }, prefs.theme)
    }

    private fun upload(selection: Selection, uri: Uri, bound: PendingPrivateVoiceUpload) {
        val starting = tr("Читання файлу…", "Reading WAV…")
        transfer(
            endpoint = selection.endpoint,
            message = starting,
            retry = { upload(selection, uri, bound) },
            onConfirmedOrAbandoned = {
                bound.clear()
                if (activeUpload === bound) activeUpload = null
            },
        ) { api, cancel, progress ->
            val current = api.discover(cancel).voiceEnrollment ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            if (current != selection.capability) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            val sample = bound.bytesForAttempt {
                activity.contentResolver.openInputStream(uri)?.use { input ->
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
                } ?: throw PrivateVoiceSampleChangedException()
            }
            try {
                api.enrollVoice(bound.key, sample, current, cancel, { settings.isAllowed(selection.endpoint) }, progress)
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
        activeUpload?.clear()
        activeUpload = null
        cancelActive?.invoke()
    }

    private fun refreshCatalogOnly(endpoint: ReaderServerSettings.Endpoint, confirmedMessage: String?) {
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
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> stop() }
            .setOnCancelListener { stop() }, prefs.theme)
        Thread({
            val result = runCatching { ReaderApiV1(endpoint.origin, endpoint.token).discover(cancel) }
            watcher.close()
            activity.runOnUiThread {
                cancelActive = null
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                if (cancelled.get() || !settings.isAllowed(endpoint)) return@runOnUiThread
                result.onSuccess { caps ->
                    if (settings.saveTested(endpoint, caps, endpoint)) {
                        refresh()
                        notify(confirmedMessage ?: tr("Каталог голосів оновлено.", "Voice catalog refreshed."))
                    }
                }.onFailure {
                    showRefreshOnlyRetryDialog(endpoint, confirmedMessage)
                }
            }
        }, "ReaderPrivateVoiceRefresh").start()
    }

    private fun showRefreshOnlyRetryDialog(endpoint: ReaderServerSettings.Endpoint, confirmedMessage: String?) {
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
                refreshCatalogOnly(endpoint, confirmedMessage)
            }, prefs.theme)
    }

    private fun transfer(
        endpoint: ReaderServerSettings.Endpoint,
        message: String,
        retry: (() -> Unit)? = null,
        onConfirmedOrAbandoned: () -> Unit = {},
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
            val api = ReaderApiV1(endpoint.origin, endpoint.token)
            val outcome = runPrivateVoiceMutation(
                send = {
                    send(api, cancel) { done, total ->
                        activity.runOnUiThread {
                            if (!cancelled.get() && dialog.isShowing) {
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
                cancelActive = null
                if (activity.isDestroyed || activity.isFinishing) {
                    onConfirmedOrAbandoned()
                    return@runOnUiThread
                }
                if (dialog.isShowing) dialog.dismiss()
                if (cancelled.get() || !settings.isAllowed(endpoint)) {
                    onConfirmedOrAbandoned()
                    return@runOnUiThread
                }
                when (outcome) {
                    is PrivateVoiceMutationOutcome.Completed -> {
                        onConfirmedOrAbandoned()
                        if (settings.saveTested(endpoint, outcome.capabilities, endpoint)) {
                            refresh()
                            notify(outcome.message)
                        }
                    }
                    is PrivateVoiceMutationOutcome.ConfirmedRefreshFailed -> {
                        onConfirmedOrAbandoned()
                        showRefreshOnlyRetryDialog(endpoint, outcome.message)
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
