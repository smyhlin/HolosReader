package com.holos.reader.dictionary

import com.holos.reader.util.BoundedJson
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional, strictly opt-in contract for operator-hosted HolosReaderServer dictionary/translation
 * lookup (HolosReaderServer #28) with deterministic local fallback (#194).
 *
 * Privacy & Consent Guardrails:
 * - Disabled by default; independent of narration server consent & jobs.
 * - Requires explicit user disclosure showing the exact selected word/phrase, any independently
 *   approved context, provider origin, and whether external third-party transfer may occur.
 * - Zero logging of queried words, approved context, or book passages.
 * - Always falls back cleanly to [LocalDictionaryEngine] when disabled, unsupported, unavailable,
 *   timed out, or cancelled.
 */
data class OptionalServerLookupConfig(
    val enabled: Boolean = false,
    val baseOrigin: String = "",
    val bearerToken: String = "",
    val providerLabel: String = "Operator HolosReaderServer",
    val allowExternalProviderTransfer: Boolean = false,
    val timeoutMs: Int = 5_000,
)

data class ServerLookupDisclosure(
    val providerOrigin: String,
    val providerLabel: String,
    val selectedTextToSend: String,
    val approvedContextToSend: String?,
    val sourceLang: String,
    val targetLang: String,
    val externalThirdPartyTransfer: Boolean,
) {
    fun summaryText(): String = buildString {
        append("Provider: ").append(providerLabel)
        if (providerOrigin.isNotBlank()) append(" (").append(providerOrigin).append(')')
        append("\nText to send: \"").append(selectedTextToSend).append('"')
        if (!approvedContextToSend.isNullOrBlank()) {
            append("\nApproved context: \"").append(approvedContextToSend).append('"')
        } else {
            append("\nContext: none (word/phrase only)")
        }
        append("\nDirection: ").append(sourceLang).append(" → ").append(targetLang)
        append("\nExternal transfer: ")
        append(if (externalThirdPartyTransfer) "Enabled (opt-in)" else "Disabled (operator local packs only)")
    }
}

sealed class ServerLookupOutcome {
    data class Disabled(val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Unsupported(val reason: String, val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Unavailable(val reason: String, val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Timeout(val reason: String, val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Cancelled(val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Success(val result: DictionaryLookupResult, val providerLabel: String) : ServerLookupOutcome()
}

object OptionalServerDictionaryClient {

    fun buildDisclosure(
        config: OptionalServerLookupConfig,
        request: DictionaryLookupRequest,
        approvedContext: String? = null,
    ): ServerLookupDisclosure {
        val resolvedSrc = if (request.sourceLang.equals("auto", ignoreCase = true) || request.sourceLang.isBlank()) {
            UkrainianMorphology.detectLanguage(request.selectedText)
        } else {
            request.sourceLang
        }
        return ServerLookupDisclosure(
            providerOrigin = config.baseOrigin.trim().trimEnd('/'),
            providerLabel = config.providerLabel,
            selectedTextToSend = request.selectedText.trim(),
            approvedContextToSend = approvedContext?.trim()?.takeIf { it.isNotEmpty() },
            sourceLang = resolvedSrc,
            targetLang = request.targetLang,
            externalThirdPartyTransfer = config.allowExternalProviderTransfer,
        )
    }

    /**
     * Executes an explicitly user-confirmed optional server lookup, falling back cleanly to
     * [localEngine] on disabled, unsupported (404/422/501), unavailable, timeout, or cancellation.
     */
    fun lookupWithFallback(
        config: OptionalServerLookupConfig,
        request: DictionaryLookupRequest,
        localEngine: LocalDictionaryEngine,
        userConfirmedDisclosure: Boolean,
        approvedContext: String? = null,
        cancelled: AtomicBoolean = AtomicBoolean(false),
    ): ServerLookupOutcome {
        val localFallback by lazy { localEngine.lookup(request) }

        if (!config.enabled || !userConfirmedDisclosure || config.baseOrigin.isBlank()) {
            return ServerLookupOutcome.Disabled(localFallback)
        }
        if (cancelled.get()) {
            return ServerLookupOutcome.Cancelled(localFallback)
        }

        val origin = config.baseOrigin.trim().trimEnd('/')
        val disclosure = buildDisclosure(config, request, approvedContext)
        val payload = buildLookupPayload(disclosure)

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$origin/v1/dictionary/lookup")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = config.timeoutMs.coerceIn(500, 30_000)
                readTimeout = config.timeoutMs.coerceIn(500, 30_000)
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                if (config.bearerToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
                }
            }
            if (cancelled.get()) {
                conn.disconnect()
                return ServerLookupOutcome.Cancelled(localFallback)
            }
            conn.outputStream.use { os ->
                os.write(payload.toByteArray(StandardCharsets.UTF_8))
            }
            if (cancelled.get()) {
                conn.disconnect()
                return ServerLookupOutcome.Cancelled(localFallback)
            }

            val code = conn.responseCode
            when (code) {
                200 -> {
                    val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    val parsed = parseServerResponse(body, disclosure, config.providerLabel)
                    if (parsed != null) {
                        ServerLookupOutcome.Success(parsed, config.providerLabel)
                    } else {
                        ServerLookupOutcome.Unavailable("Invalid server dictionary payload", localFallback)
                    }
                }
                404, 422, 501 -> ServerLookupOutcome.Unsupported("Server dictionary endpoint or language pair unsupported (HTTP $code)", localFallback)
                408, 504 -> ServerLookupOutcome.Timeout("Server dictionary lookup timed out (HTTP $code)", localFallback)
                else -> ServerLookupOutcome.Unavailable("Server dictionary unavailable (HTTP $code)", localFallback)
            }
        } catch (_: SocketTimeoutException) {
            ServerLookupOutcome.Timeout("Server dictionary lookup timed out", localFallback)
        } catch (_: InterruptedIOException) {
            if (cancelled.get()) ServerLookupOutcome.Cancelled(localFallback)
            else ServerLookupOutcome.Timeout("Server dictionary lookup interrupted", localFallback)
        } catch (_: Exception) {
            if (cancelled.get()) ServerLookupOutcome.Cancelled(localFallback)
            else ServerLookupOutcome.Unavailable("Server dictionary unreachable; using local offline dictionary", localFallback)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun buildLookupPayload(d: ServerLookupDisclosure): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"text\":").append(jsonQuote(d.selectedTextToSend)).append(',')
        sb.append("\"source_lang\":").append(jsonQuote(d.sourceLang)).append(',')
        sb.append("\"target_lang\":").append(jsonQuote(d.targetLang)).append(',')
        sb.append("\"allow_external_transfer\":").append(d.externalThirdPartyTransfer)
        if (!d.approvedContextToSend.isNullOrBlank()) {
            sb.append(",\"approved_context\":").append(jsonQuote(d.approvedContextToSend))
        }
        sb.append('}')
        return sb.toString()
    }

    private fun parseServerResponse(
        body: String,
        disclosure: ServerLookupDisclosure,
        providerLabel: String,
    ): DictionaryLookupResult? {
        val root = runCatching { BoundedJson(body).read() }.getOrNull() ?: return null
        val rawEntries = (root["entries"] as? List<*>) ?: emptyList<Any>()
        val entries = ArrayList<DictionaryEntry>(rawEntries.size)
        for (item in rawEntries) {
            val obj = item as? Map<*, *> ?: continue
            val lemma = (obj["lemma"] as? String)?.trim().orEmpty()
            val headword = (obj["headword"] as? String)?.trim().orEmpty().ifBlank { lemma }
            val stressed = (obj["stressed"] as? String)?.trim().orEmpty().ifBlank { headword }
            val pos = (obj["pos"] as? String)?.trim().orEmpty()
            val def = (obj["definition"] as? String)?.trim().orEmpty()
            val trans = (obj["translation"] as? String)?.trim().orEmpty()
            val ex = (obj["example"] as? String)?.trim().orEmpty()
            val packName = (obj["source_name"] as? String)?.trim().orEmpty().ifBlank { providerLabel }
            val license = (obj["license"] as? String)?.trim().orEmpty().ifBlank { "Operator-configured source" }
            if (headword.isNotEmpty() && (def.isNotEmpty() || trans.isNotEmpty())) {
                entries.add(
                    DictionaryEntry(
                        headword = headword,
                        stressedHeadword = stressed,
                        lemma = lemma.ifBlank { UkrainianMorphology.normalizeForLookup(headword) },
                        partOfSpeech = pos,
                        definition = def,
                        translation = trans,
                        example = ex,
                        sourceLang = disclosure.sourceLang,
                        targetLang = disclosure.targetLang,
                        packId = "server-optional",
                        packName = packName,
                        packLicense = license,
                    )
                )
            }
        }
        val status = when {
            entries.isEmpty() -> DictionaryLookupStatus.NOT_FOUND
            entries.size > 1 -> DictionaryLookupStatus.AMBIGUOUS
            else -> DictionaryLookupStatus.FOUND
        }
        return DictionaryLookupResult(
            query = disclosure.selectedTextToSend,
            normalizedQuery = UkrainianMorphology.normalizeForLookup(disclosure.selectedTextToSend),
            resolvedSourceLang = disclosure.sourceLang,
            targetLang = disclosure.targetLang,
            status = status,
            entries = entries,
            alternatives = entries.map { it.stressedHeadword }.distinct(),
            isOfflineLocal = false,
        )
    }

    private fun jsonQuote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
