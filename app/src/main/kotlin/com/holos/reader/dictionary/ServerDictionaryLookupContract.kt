package com.holos.reader.dictionary

import com.holos.reader.util.BoundedJson
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional, strictly opt-in contract for operator-hosted HolosReaderServer dictionary/translation
 * lookup (HolosReaderServer #28) with deterministic local fallback (#194).
 *
 * Privacy & Consent Guardrails:
 * - Disabled by default; independent of narration server consent & jobs.
 * - Disabled integration makes no network requests. Starting a server action may discover
 *   capabilities without selection data; declining the per-request disclosure makes no lookup.
 * - Requires explicit user disclosure showing the exact selected word/phrase, any independently
 *   approved context, mode (lookup vs translation), provider origin, and whether external
 *   third-party transfer may occur.
 * - Zero logging of queried words, approved context, or book passages.
 * - Caches results strictly scoped by origin, server source/version, mode, language direction,
 *   and privacy policy/context setting; automatically invalidates when the server source changes.
 * - Always falls back cleanly to [LocalDictionaryEngine] when disabled, unsupported (including
 *   older servers without dictionary capability), unavailable, timed out, or cancelled.
 */
enum class DictionaryLookupMode(val wireValue: String) {
    LOOKUP("lookup"),
    TRANSLATE("translate"),
}

data class OptionalServerLookupConfig(
    val enabled: Boolean = false,
    val baseOrigin: String = "",
    val bearerToken: String = "",
    val providerLabel: String = "Operator HolosReaderServer",
    val allowExternalProviderTransfer: Boolean = false,
    val allowApprovedContext: Boolean = false,
    val timeoutMs: Int = 5_000,
)

internal data class DictionaryDirection(val source: String, val target: String) {
    companion object {
        fun resolveSource(source: String, text: String): String =
            if (source.isBlank() || source.equals("auto", ignoreCase = true)) {
                UkrainianMorphology.detectLanguage(text)
            } else {
                source.lowercase(Locale.ROOT)
            }
    }
}

data class ServerDictionaryLanguagePair(
    val source: String,
    val target: String,
    val modes: Set<String>,
)

data class ServerDictionaryCapability(
    val version: Int,
    val endpoint: String,
    val modes: Set<String>,
    val sourceId: String,
    val sourceVersion: String,
    val sourceNames: List<String>,
    val languagePairs: List<ServerDictionaryLanguagePair>,
    val externalTransfer: Boolean,
    val privacyPolicy: String,
    val maxTextCodePoints: Int = 128,
    val maxContextCodePoints: Int = 256,
) {
    fun supports(sourceLang: String, targetLang: String, mode: DictionaryLookupMode): Boolean {
        val src = sourceLang.lowercase(Locale.ROOT)
        val tgt = targetLang.lowercase(Locale.ROOT)
        return mode.wireValue in modes && languagePairs.any { pair ->
            pair.source == src && pair.target == tgt && mode.wireValue in pair.modes
        }
    }

    internal fun selectableDirections(text: String, mode: DictionaryLookupMode): List<DictionaryDirection> {
        if (mode.wireValue !in modes) return emptyList()
        val autoSource = DictionaryDirection.resolveSource("auto", text)
        val directions = languagePairs.asSequence()
            .filter { mode.wireValue in it.modes }
            .map { DictionaryDirection(it.source, it.target) }
            .distinct()
            .sortedWith(compareBy(DictionaryDirection::source, DictionaryDirection::target))
            .toList()
        return buildList {
            for (direction in directions) {
                if (direction.source == autoSource) add(direction.copy(source = "auto"))
            }
            addAll(directions)
        }
    }
}

data class ServerLookupDisclosure(
    val providerOrigin: String,
    val providerLabel: String,
    val selectedTextToSend: String,
    val approvedContextToSend: String?,
    val sourceLang: String,
    val targetLang: String,
    val externalThirdPartyTransfer: Boolean,
    val mode: DictionaryLookupMode = DictionaryLookupMode.LOOKUP,
) {
    fun summaryText(): String = buildString {
        append("Mode: ")
        append(if (mode == DictionaryLookupMode.TRANSLATE) "Server translation" else "Server dictionary lookup")
        append("\nProvider: ").append(providerLabel)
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

data class ServerDictionaryCacheKey(
    val origin: String,
    val sourceId: String,
    val sourceVersion: String,
    val mode: DictionaryLookupMode,
    val queryKey: String,
    val sourceLang: String,
    val targetLang: String,
    val allowExternalTransfer: Boolean,
    val contextPrivacyScope: String,
)

class ServerDictionaryCache(private val maxEntries: Int = 128) {
    private val map = object : LinkedHashMap<ServerDictionaryCacheKey, DictionaryLookupResult>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ServerDictionaryCacheKey, DictionaryLookupResult>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: ServerDictionaryCacheKey): DictionaryLookupResult? = map[key]

    @Synchronized
    fun put(key: ServerDictionaryCacheKey, result: DictionaryLookupResult) {
        map[key] = result
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size
}

/**
 * R583: Bound pagination cursor for fetching subsequent server dictionary pages.
 * Anchored to the exact approved selection, language direction, mode, provider origin,
 * and server source identity/version so stale continuations are discarded on any change.
 */
data class ServerLookupContinuation(
    val origin: String,
    val endpoint: String,
    val providerLabel: String,
    val sourceId: String,
    val sourceVersion: String,
    val disclosure: ServerLookupDisclosure,
    val nextOffset: Int,
    val totalMatches: Int?,
    val maxTextCodePoints: Int = 128,
    val maxContextCodePoints: Int = 256,
)

sealed class ServerLookupOutcome {
    data class Disabled(val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Unsupported(val reason: String, val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Unavailable(val reason: String, val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Timeout(val reason: String, val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Cancelled(val fallback: DictionaryLookupResult) : ServerLookupOutcome()
    data class Success(
        val result: DictionaryLookupResult,
        val providerLabel: String,
        val mode: DictionaryLookupMode = DictionaryLookupMode.LOOKUP,
        val fromCache: Boolean = false,
        val sourceId: String = "",
        val sourceVersion: String = "",
        val translationText: String = "",
        val continuation: ServerLookupContinuation? = null,
    ) : ServerLookupOutcome()
}

object OptionalServerDictionaryClient {

    val sharedCache = ServerDictionaryCache()

    fun buildDisclosure(
        config: OptionalServerLookupConfig,
        request: DictionaryLookupRequest,
        approvedContext: String? = null,
        mode: DictionaryLookupMode = DictionaryLookupMode.LOOKUP,
    ): ServerLookupDisclosure {
        val resolvedSrc = DictionaryDirection.resolveSource(request.sourceLang, request.selectedText)
        val effectiveContext = if (config.allowApprovedContext || !approvedContext.isNullOrBlank()) {
            approvedContext?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return ServerLookupDisclosure(
            providerOrigin = config.baseOrigin.trim().trimEnd('/'),
            providerLabel = config.providerLabel,
            selectedTextToSend = request.selectedText.trim(),
            approvedContextToSend = effectiveContext,
            sourceLang = resolvedSrc,
            targetLang = request.targetLang.lowercase(Locale.ROOT),
            externalThirdPartyTransfer = config.allowExternalProviderTransfer,
            mode = mode,
        )
    }

    /** Text-free discovery after the user opens a server dictionary action. */
    internal fun discoverCapability(
        config: OptionalServerLookupConfig,
        cancelled: AtomicBoolean,
    ): ServerDictionaryCapability? {
        val origin = config.baseOrigin.trim().trimEnd('/')
        if (!config.enabled || origin.isEmpty() || cancelled.get()) return null
        return (fetchCapabilities(origin, config, cancelled) as? CapabilityFetchResult.Found)?.capability
    }

    /**
     * Executes an explicitly user-confirmed optional server lookup or translation, checking
     * `/v1/capabilities` for server dictionary advertisement & source version, applying
     * source/direction/privacy-scoped caching, and falling back cleanly to [localEngine] on
     * disabled, unsupported (older server / missing pair), unavailable, timeout, or cancellation.
     */
    fun lookupWithFallback(
        config: OptionalServerLookupConfig,
        request: DictionaryLookupRequest,
        localEngine: LocalDictionaryEngine,
        userConfirmedDisclosure: Boolean,
        approvedContext: String? = null,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        mode: DictionaryLookupMode = DictionaryLookupMode.LOOKUP,
        cache: ServerDictionaryCache? = sharedCache,
    ): ServerLookupOutcome {
        val localFallback by lazy { localEngine.lookup(request) }

        if (!config.enabled || !userConfirmedDisclosure || config.baseOrigin.isBlank()) {
            return ServerLookupOutcome.Disabled(localFallback)
        }
        if (cancelled.get()) {
            return ServerLookupOutcome.Cancelled(localFallback)
        }

        val origin = config.baseOrigin.trim().trimEnd('/')
        val disclosure = buildDisclosure(config, request, approvedContext, mode)

        // 1. Discover capability & current server source version via GET /v1/capabilities
        val capOutcome = fetchCapabilities(origin, config, cancelled)
        val capability = when (capOutcome) {
            is CapabilityFetchResult.Found -> capOutcome.capability
            is CapabilityFetchResult.Unsupported -> return ServerLookupOutcome.Unsupported(capOutcome.reason, localFallback)
            is CapabilityFetchResult.Timeout -> return ServerLookupOutcome.Timeout(capOutcome.reason, localFallback)
            is CapabilityFetchResult.Cancelled -> return ServerLookupOutcome.Cancelled(localFallback)
            is CapabilityFetchResult.Unavailable -> return ServerLookupOutcome.Unavailable(capOutcome.reason, localFallback)
        }

        if (!capability.supports(disclosure.sourceLang, disclosure.targetLang, mode)) {
            return ServerLookupOutcome.Unsupported(
                "Server dictionary does not support ${disclosure.sourceLang.uppercase(Locale.ROOT)} → ${disclosure.targetLang.uppercase(Locale.ROOT)} (${mode.wireValue})",
                localFallback,
            )
        }

        // R379: Enforce advertised Unicode code-point limits before issuing POST.
        val textCodePoints = disclosure.selectedTextToSend.codePointCount(0, disclosure.selectedTextToSend.length)
        if (textCodePoints > capability.maxTextCodePoints) {
            return ServerLookupOutcome.Unsupported(
                "Selected text exceeds server dictionary limit ($textCodePoints/${capability.maxTextCodePoints} characters); shorten the selection.",
                localFallback,
            )
        }
        val ctxText = disclosure.approvedContextToSend
        if (!ctxText.isNullOrEmpty()) {
            val ctxCodePoints = ctxText.codePointCount(0, ctxText.length)
            if (ctxCodePoints > capability.maxContextCodePoints) {
                return ServerLookupOutcome.Unsupported(
                    "Context exceeds server dictionary limit ($ctxCodePoints/${capability.maxContextCodePoints} characters); omit or shorten context.",
                    localFallback,
                )
            }
        }

        // 2. Check cache scoped by origin, sourceId, sourceVersion, mode, direction, and privacy setting
        val cacheKey = buildCacheKey(origin, capability, disclosure)
        if (cache != null) {
            val cached = cache.get(cacheKey)
            if (cached != null) {
                val resolvedResult = if (cached.query == disclosure.selectedTextToSend) cached else cached.copy(
                    query = disclosure.selectedTextToSend,
                    normalizedQuery = UkrainianMorphology.normalizeForLookup(disclosure.selectedTextToSend),
                )
                val providerLabel = capability.sourceNames.firstOrNull().orEmpty().ifBlank { config.providerLabel }
                val trans = resolvedResult.entries.firstOrNull()?.translation.orEmpty()
                val continuation = buildContinuation(
                    result = resolvedResult,
                    origin = origin,
                    endpoint = capability.endpoint.ifBlank { "/v1/dictionary/lookup" },
                    providerLabel = providerLabel,
                    sourceId = capability.sourceId,
                    sourceVersion = capability.sourceVersion,
                    disclosure = disclosure,
                    maxTextCodePoints = capability.maxTextCodePoints,
                    maxContextCodePoints = capability.maxContextCodePoints,
                )
                return ServerLookupOutcome.Success(
                    result = resolvedResult,
                    providerLabel = providerLabel,
                    mode = mode,
                    fromCache = true,
                    sourceId = capability.sourceId,
                    sourceVersion = capability.sourceVersion,
                    translationText = trans,
                    continuation = continuation,
                )
            }
        }

        if (cancelled.get()) {
            return ServerLookupOutcome.Cancelled(localFallback)
        }

        // 3. Execute POST to advertised dictionary endpoint with ONLY disclosed fields
        val payload = buildLookupPayload(disclosure)
        val endpoint = capability.endpoint.ifBlank { "/v1/dictionary/lookup" }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$origin$endpoint")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = config.timeoutMs.coerceIn(250, 30_000)
                readTimeout = config.timeoutMs.coerceIn(250, 30_000)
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
                        // R367: Validate returned sourceId/sourceVersion against discovery before caching under discovery key.
                        val returnedSourceId = parsed.sourceId
                        val returnedSourceVersion = parsed.sourceVersion
                        val sourceIdMismatch = returnedSourceId.isNotBlank() &&
                            capability.sourceId.isNotBlank() &&
                            returnedSourceId != capability.sourceId
                        val sourceVersionMismatch = returnedSourceVersion.isNotBlank() &&
                            capability.sourceVersion.isNotBlank() &&
                            returnedSourceVersion != capability.sourceVersion
                        if (cache != null) {
                            if (!sourceIdMismatch && !sourceVersionMismatch) {
                                cache.put(cacheKey, parsed.result)
                            } else {
                                val actualKey = cacheKey.copy(
                                    sourceId = returnedSourceId.ifBlank { capability.sourceId },
                                    sourceVersion = returnedSourceVersion.ifBlank { capability.sourceVersion },
                                )
                                cache.put(actualKey, parsed.result)
                            }
                        }
                        val effectiveSourceId = returnedSourceId.ifBlank { capability.sourceId }
                        val effectiveSourceVersion = returnedSourceVersion.ifBlank { capability.sourceVersion }
                        val providerLabel = capability.sourceNames.firstOrNull().orEmpty().ifBlank { config.providerLabel }
                        val continuation = buildContinuation(
                            result = parsed.result,
                            origin = origin,
                            endpoint = endpoint,
                            providerLabel = providerLabel,
                            sourceId = effectiveSourceId,
                            sourceVersion = effectiveSourceVersion,
                            disclosure = disclosure,
                            maxTextCodePoints = capability.maxTextCodePoints,
                            maxContextCodePoints = capability.maxContextCodePoints,
                        )
                        ServerLookupOutcome.Success(
                            result = parsed.result,
                            providerLabel = providerLabel,
                            mode = mode,
                            fromCache = false,
                            sourceId = effectiveSourceId,
                            sourceVersion = effectiveSourceVersion,
                            translationText = parsed.translationText,
                            continuation = continuation,
                        )
                    } else {
                        ServerLookupOutcome.Unavailable("Invalid server dictionary payload", localFallback)
                    }
                }
                413 -> {
                    val errBody = runCatching {
                        conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
                    }.getOrNull().orEmpty()
                    val reason = when {
                        errBody.contains("context_too_long") ->
                            "Context exceeds server dictionary limit (${capability.maxContextCodePoints} characters); omit or shorten context."
                        errBody.contains("text_too_long") ->
                            "Selected text exceeds server dictionary limit (${capability.maxTextCodePoints} characters); shorten the selection."
                        else ->
                            "Request exceeds server dictionary size limit (${capability.maxTextCodePoints} text / ${capability.maxContextCodePoints} context characters)."
                    }
                    ServerLookupOutcome.Unsupported(reason, localFallback)
                }
                422 -> {
                    val errCode = readBoundedErrorCode(conn)
                    val msg = if (errCode == "dictionary_response_too_large") {
                        "Dictionary entry is too large for the server response limit; try another dictionary or shorten the entry."
                    } else {
                        "Server dictionary endpoint or language pair unsupported (HTTP $code)"
                    }
                    ServerLookupOutcome.Unsupported(msg, localFallback)
                }
                404, 501 -> ServerLookupOutcome.Unsupported("Server dictionary endpoint or language pair unsupported (HTTP $code)", localFallback)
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

    /**
     * R583: Fetches the next page of a truncated server dictionary response using the bound
     * [continuation], advancing strictly by the server's `returned_matches` count while guarding
     * against stale selections, origin/source-version drift, oversized inputs, and zero-progress loops.
     */
    fun loadNextPage(
        config: OptionalServerLookupConfig,
        currentResult: DictionaryLookupResult,
        continuation: ServerLookupContinuation,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        limit: Int? = null,
        cache: ServerDictionaryCache? = sharedCache,
    ): ServerLookupOutcome {
        if (!config.enabled || config.baseOrigin.isBlank()) {
            return ServerLookupOutcome.Disabled(currentResult)
        }
        if (cancelled.get()) {
            return ServerLookupOutcome.Cancelled(currentResult)
        }
        val origin = config.baseOrigin.trim().trimEnd('/')
        if (origin != continuation.origin) {
            return ServerLookupOutcome.Unsupported("Server origin changed; run a new lookup.", currentResult)
        }
        val d = continuation.disclosure
        if (currentResult.isOfflineLocal ||
            currentResult.query.trim() != d.selectedTextToSend.trim() ||
            !currentResult.resolvedSourceLang.equals(d.sourceLang, ignoreCase = true) ||
            !currentResult.targetLang.equals(d.targetLang, ignoreCase = true)
        ) {
            return ServerLookupOutcome.Unsupported("Lookup selection changed; run a new lookup.", currentResult)
        }
        if (!currentResult.truncated ||
            continuation.nextOffset <= 0 ||
            (continuation.totalMatches != null && continuation.nextOffset >= continuation.totalMatches)
        ) {
            return ServerLookupOutcome.Success(
                result = currentResult.copy(truncated = false),
                providerLabel = continuation.providerLabel,
                mode = d.mode,
                fromCache = false,
                sourceId = continuation.sourceId,
                sourceVersion = continuation.sourceVersion,
                translationText = currentResult.entries.firstOrNull()?.translation.orEmpty(),
                continuation = null,
            )
        }

        val textCodePoints = d.selectedTextToSend.codePointCount(0, d.selectedTextToSend.length)
        if (textCodePoints > continuation.maxTextCodePoints) {
            return ServerLookupOutcome.Unsupported(
                "Selected text exceeds server dictionary limit ($textCodePoints/${continuation.maxTextCodePoints} characters); shorten the selection.",
                currentResult,
            )
        }
        val ctxText = d.approvedContextToSend
        if (!ctxText.isNullOrEmpty()) {
            val ctxCodePoints = ctxText.codePointCount(0, ctxText.length)
            if (ctxCodePoints > continuation.maxContextCodePoints) {
                return ServerLookupOutcome.Unsupported(
                    "Context exceeds server dictionary limit ($ctxCodePoints/${continuation.maxContextCodePoints} characters); omit or shorten context.",
                    currentResult,
                )
            }
        }

        val payload = buildLookupPayload(d, offset = continuation.nextOffset, limit = limit)
        val endpoint = continuation.endpoint.ifBlank { "/v1/dictionary/lookup" }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$origin$endpoint")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = config.timeoutMs.coerceIn(250, 30_000)
                readTimeout = config.timeoutMs.coerceIn(250, 30_000)
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                if (config.bearerToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
                }
            }
            if (cancelled.get()) {
                conn.disconnect()
                return ServerLookupOutcome.Cancelled(currentResult)
            }
            conn.outputStream.use { os ->
                os.write(payload.toByteArray(StandardCharsets.UTF_8))
            }
            if (cancelled.get()) {
                conn.disconnect()
                return ServerLookupOutcome.Cancelled(currentResult)
            }

            val code = conn.responseCode
            when (code) {
                200 -> {
                    val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    val parsed = parseServerResponse(
                        body = body,
                        disclosure = d,
                        providerLabel = continuation.providerLabel,
                        requestOffset = continuation.nextOffset,
                    ) ?: return ServerLookupOutcome.Unavailable("Invalid server dictionary payload", currentResult)

                    val sourceIdMismatch = parsed.sourceId.isNotBlank() &&
                        continuation.sourceId.isNotBlank() &&
                        parsed.sourceId != continuation.sourceId
                    val sourceVersionMismatch = parsed.sourceVersion.isNotBlank() &&
                        continuation.sourceVersion.isNotBlank() &&
                        parsed.sourceVersion != continuation.sourceVersion
                    if (sourceIdMismatch || sourceVersionMismatch) {
                        return ServerLookupOutcome.Unsupported(
                            "Server dictionary source changed; run a new lookup.",
                            currentResult,
                        )
                    }

                    // Zero-progress guard: stop pagination if the server returned 0 matches or failed to advance.
                    if (parsed.result.returnedMatches <= 0 || parsed.result.nextOffset <= continuation.nextOffset) {
                        val settled = currentResult.copy(truncated = false)
                        return ServerLookupOutcome.Success(
                            result = settled,
                            providerLabel = continuation.providerLabel,
                            mode = d.mode,
                            fromCache = false,
                            sourceId = continuation.sourceId,
                            sourceVersion = continuation.sourceVersion,
                            translationText = settled.entries.firstOrNull()?.translation.orEmpty(),
                            continuation = null,
                        )
                    }

                    val mergedEntries = ArrayList<DictionaryEntry>(currentResult.entries.size + parsed.result.entries.size)
                    val seenEntries = HashSet<DictionaryEntry>(currentResult.entries.size + parsed.result.entries.size)
                    for (entry in currentResult.entries) {
                        if (seenEntries.add(entry)) mergedEntries.add(entry)
                    }
                    for (entry in parsed.result.entries) {
                        if (seenEntries.add(entry)) mergedEntries.add(entry)
                    }

                    val mergedTotal = parsed.result.totalMatches ?: currentResult.totalMatches
                    val advancedOffset = parsed.result.nextOffset
                    val stillTruncated = parsed.result.truncated &&
                        (mergedTotal == null || advancedOffset < mergedTotal)
                    val mergedStatus = when {
                        mergedEntries.isEmpty() -> DictionaryLookupStatus.NOT_FOUND
                        mergedEntries.size > 1 -> DictionaryLookupStatus.AMBIGUOUS
                        else -> DictionaryLookupStatus.FOUND
                    }
                    val mergedResult = currentResult.copy(
                        status = mergedStatus,
                        entries = mergedEntries,
                        alternatives = mergedEntries.map { entry ->
                            if (entry.partOfSpeech.isNotBlank()) "${entry.stressedHeadword} (${entry.partOfSpeech})"
                            else entry.stressedHeadword
                        }.distinct(),
                        truncated = stillTruncated,
                        totalMatches = mergedTotal,
                        returnedMatches = advancedOffset,
                        nextOffset = advancedOffset,
                    )
                    if (cache != null) {
                        val cacheKey = buildCacheKeyForSource(
                            origin = origin,
                            sourceId = continuation.sourceId,
                            sourceVersion = continuation.sourceVersion,
                            disclosure = d,
                        )
                        cache.put(cacheKey, mergedResult)
                    }
                    val nextContinuation = buildContinuation(
                        result = mergedResult,
                        origin = origin,
                        endpoint = endpoint,
                        providerLabel = continuation.providerLabel,
                        sourceId = continuation.sourceId,
                        sourceVersion = continuation.sourceVersion,
                        disclosure = d,
                        maxTextCodePoints = continuation.maxTextCodePoints,
                        maxContextCodePoints = continuation.maxContextCodePoints,
                    )
                    ServerLookupOutcome.Success(
                        result = mergedResult,
                        providerLabel = continuation.providerLabel,
                        mode = d.mode,
                        fromCache = false,
                        sourceId = continuation.sourceId,
                        sourceVersion = continuation.sourceVersion,
                        translationText = mergedResult.entries.firstOrNull()?.translation.orEmpty(),
                        continuation = nextContinuation,
                    )
                }
                413 -> ServerLookupOutcome.Unsupported(
                    "Request exceeds server dictionary size limit (${continuation.maxTextCodePoints} text / ${continuation.maxContextCodePoints} context characters).",
                    currentResult,
                )
                422 -> {
                    val errCode = readBoundedErrorCode(conn)
                    val msg = if (errCode == "dictionary_response_too_large") {
                        "Next dictionary page is too large for the server response limit; earlier senses are preserved."
                    } else {
                        "Server dictionary pagination unsupported (HTTP $code)"
                    }
                    ServerLookupOutcome.Unsupported(msg, currentResult)
                }
                404, 501 -> ServerLookupOutcome.Unsupported("Server dictionary pagination unsupported (HTTP $code)", currentResult)
                408, 504 -> ServerLookupOutcome.Timeout("Server dictionary lookup timed out (HTTP $code)", currentResult)
                else -> ServerLookupOutcome.Unavailable("Server dictionary unavailable (HTTP $code)", currentResult)
            }
        } catch (_: SocketTimeoutException) {
            ServerLookupOutcome.Timeout("Server dictionary lookup timed out", currentResult)
        } catch (_: InterruptedIOException) {
            if (cancelled.get()) ServerLookupOutcome.Cancelled(currentResult)
            else ServerLookupOutcome.Timeout("Server dictionary lookup interrupted", currentResult)
        } catch (_: Exception) {
            if (cancelled.get()) ServerLookupOutcome.Cancelled(currentResult)
            else ServerLookupOutcome.Unavailable("Server dictionary unreachable", currentResult)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun buildContinuation(
        result: DictionaryLookupResult,
        origin: String,
        endpoint: String,
        providerLabel: String,
        sourceId: String,
        sourceVersion: String,
        disclosure: ServerLookupDisclosure,
        maxTextCodePoints: Int,
        maxContextCodePoints: Int,
    ): ServerLookupContinuation? {
        if (!result.truncated || result.nextOffset <= 0) return null
        if (result.totalMatches != null && result.nextOffset >= result.totalMatches) return null
        return ServerLookupContinuation(
            origin = origin,
            endpoint = endpoint,
            providerLabel = providerLabel,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            disclosure = disclosure,
            nextOffset = result.nextOffset,
            totalMatches = result.totalMatches,
            maxTextCodePoints = maxTextCodePoints,
            maxContextCodePoints = maxContextCodePoints,
        )
    }

    private sealed class CapabilityFetchResult {
        data class Found(val capability: ServerDictionaryCapability) : CapabilityFetchResult()
        data class Unsupported(val reason: String) : CapabilityFetchResult()
        data class Timeout(val reason: String) : CapabilityFetchResult()
        data class Cancelled(val reason: String) : CapabilityFetchResult()
        data class Unavailable(val reason: String) : CapabilityFetchResult()
    }

    private fun fetchCapabilities(
        origin: String,
        config: OptionalServerLookupConfig,
        cancelled: AtomicBoolean,
    ): CapabilityFetchResult {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$origin/v1/capabilities")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = config.timeoutMs.coerceIn(250, 30_000)
                readTimeout = config.timeoutMs.coerceIn(250, 30_000)
                setRequestProperty("Accept", "application/json")
                if (config.bearerToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
                }
            }
            if (cancelled.get()) {
                conn.disconnect()
                return CapabilityFetchResult.Cancelled("Cancelled")
            }
            val code = conn.responseCode
            when (code) {
                200 -> {
                    val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    val cap = parseCapabilities(body)
                    if (cap != null) {
                        CapabilityFetchResult.Found(cap)
                    } else {
                        CapabilityFetchResult.Unsupported("Server does not advertise dictionary capability")
                    }
                }
                404, 422, 501 -> CapabilityFetchResult.Unsupported("Server dictionary capability unsupported (HTTP $code)")
                408, 504 -> CapabilityFetchResult.Timeout("Server capability check timed out (HTTP $code)")
                else -> CapabilityFetchResult.Unavailable("Server unavailable (HTTP $code)")
            }
        } catch (_: SocketTimeoutException) {
            CapabilityFetchResult.Timeout("Server capability check timed out")
        } catch (_: InterruptedIOException) {
            if (cancelled.get()) CapabilityFetchResult.Cancelled("Cancelled")
            else CapabilityFetchResult.Timeout("Server capability check interrupted")
        } catch (_: Exception) {
            if (cancelled.get()) CapabilityFetchResult.Cancelled("Cancelled")
            else CapabilityFetchResult.Unavailable("Server unreachable; using local offline dictionary")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun parseCapabilities(body: String): ServerDictionaryCapability? {
        val root = runCatching { BoundedJson(body).read() }.getOrNull() ?: return null
        val dict = root["dictionary"] as? Map<*, *> ?: return null
        val version = (dict["version"] as? Number)?.toInt() ?: 1
        val endpoint = (dict["endpoint"] as? String)?.trim().orEmpty().ifBlank { "/v1/dictionary/lookup" }
        val modes = dictionaryModes(dict, setOf("lookup", "translate"))
        val sourceId = (dict["sourceId"] as? String)?.trim().orEmpty()
        val sourceVersion = (dict["sourceVersion"] as? String)?.trim().orEmpty()
        val sourceNames = (dict["sources"] as? List<*>)
            ?.mapNotNull { item ->
                val obj = item as? Map<*, *> ?: return@mapNotNull null
                (obj["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            }
            ?: emptyList()
        val pairs = if (!dict.containsKey("languagePairs")) {
            // Legacy dictionary capabilities advertised the conventional bilingual directions only.
            listOf(ServerDictionaryLanguagePair("uk", "en", modes), ServerDictionaryLanguagePair("en", "uk", modes))
        } else {
            (dict["languagePairs"] as? List<*>).orEmpty().mapNotNull { item ->
                val obj = item as? Map<*, *> ?: return@mapNotNull null
                val src = (obj["source"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val tgt = (obj["target"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (src.isEmpty() || tgt.isEmpty() || src == "auto" || tgt == "auto") return@mapNotNull null
                ServerDictionaryLanguagePair(src, tgt, dictionaryModes(obj, modes))
            }
        }
        val externalTransfer = (dict["externalTransfer"] as? Boolean) ?: false
        val privacyPolicy = (dict["privacyPolicy"] as? String)?.trim().orEmpty()
        val maxTextCodePoints = ((dict["maxTextCodePoints"] as? Number)?.toInt() ?: 128).coerceAtLeast(1)
        val maxContextCodePoints = ((dict["maxContextCodePoints"] as? Number)?.toInt() ?: 256).coerceAtLeast(1)
        return ServerDictionaryCapability(
            version = version,
            endpoint = endpoint,
            modes = modes,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            sourceNames = sourceNames,
            languagePairs = pairs,
            externalTransfer = externalTransfer,
            privacyPolicy = privacyPolicy,
            maxTextCodePoints = maxTextCodePoints,
            maxContextCodePoints = maxContextCodePoints,
        )
    }

    private fun dictionaryModes(fields: Map<*, *>, defaultModes: Set<String>): Set<String> =
        if (!fields.containsKey("modes")) defaultModes else (fields["modes"] as? List<*>).orEmpty()
            .mapNotNull { (it as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) }
            .toSet()

    private fun buildCacheKey(
        origin: String,
        capability: ServerDictionaryCapability,
        disclosure: ServerLookupDisclosure,
    ): ServerDictionaryCacheKey = buildCacheKeyForSource(
        origin = origin,
        sourceId = capability.sourceId,
        sourceVersion = capability.sourceVersion,
        disclosure = disclosure,
    )

    private fun buildCacheKeyForSource(
        origin: String,
        sourceId: String,
        sourceVersion: String,
        disclosure: ServerLookupDisclosure,
    ): ServerDictionaryCacheKey {
        val text = disclosure.selectedTextToSend
        val contextScope = if (disclosure.approvedContextToSend.isNullOrBlank()) {
            "none"
        } else {
            "ctx:" + sha256Hex(disclosure.approvedContextToSend)
        }
        return ServerDictionaryCacheKey(
            origin = origin,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            mode = disclosure.mode,
            queryKey = if (disclosure.externalThirdPartyTransfer) text else serverPackQueryKey(text),
            sourceLang = disclosure.sourceLang,
            targetLang = disclosure.targetLang,
            allowExternalTransfer = disclosure.externalThirdPartyTransfer,
            contextPrivacyScope = contextScope,
        )
    }

    private fun serverPackQueryKey(text: String): String {
        // The native pack uses whole-string root casing (İ → i + U+0307), not the
        // offline dictionary's per-character fold. Keep marks and supplementary letters.
        val spelling = Normalizer.normalize(UkrainianMorphology.normalizeApostrophes(text), Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .trim {
                when (it.category) {
                    CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
                    CharCategory.START_PUNCTUATION, CharCategory.END_PUNCTUATION,
                    CharCategory.OTHER_PUNCTUATION -> it != '\''
                    else -> false
                }
            }
        // The server checks for an explicit acute on the wire, before NFC composition.
        return if (UkrainianMorphology.COMBINING_ACUTE in text) "stress:$spelling" else "plain:$spelling"
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            sb.append(String.format("%02x", digest[i]))
        }
        return sb.toString()
    }

    private fun buildLookupPayload(
        d: ServerLookupDisclosure,
        offset: Int = 0,
        limit: Int? = null,
    ): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"text\":").append(jsonQuote(d.selectedTextToSend)).append(',')
        sb.append("\"source_lang\":").append(jsonQuote(d.sourceLang)).append(',')
        sb.append("\"target_lang\":").append(jsonQuote(d.targetLang)).append(',')
        sb.append("\"mode\":").append(jsonQuote(d.mode.wireValue)).append(',')
        sb.append("\"allow_external_transfer\":").append(d.externalThirdPartyTransfer)
        if (!d.approvedContextToSend.isNullOrBlank()) {
            sb.append(",\"approved_context\":").append(jsonQuote(d.approvedContextToSend))
        }
        if (offset > 0) {
            sb.append(",\"offset\":").append(offset)
        }
        if (limit != null && limit > 0) {
            sb.append(",\"limit\":").append(limit)
        }
        sb.append('}')
        return sb.toString()
    }

    internal data class ParsedServerResponse(
        val result: DictionaryLookupResult,
        val sourceId: String,
        val sourceVersion: String,
        val translationText: String,
    )

    internal fun parseServerResponse(
        body: String,
        disclosure: ServerLookupDisclosure,
        providerLabel: String,
        requestOffset: Int = 0,
    ): ParsedServerResponse? {
        val root = runCatching { BoundedJson(body).read() }.getOrNull() ?: return null
        val rawEntries = (root["entries"] as? List<*>) ?: emptyList<Any>()
        val sourceId = (root["source_id"] as? String)?.trim().orEmpty()
        val sourceVersion = (root["source_version"] as? String)?.trim().orEmpty()
        val topTranslation = (root["translation"] as? String)?.trim().orEmpty()
        val serverStatus = (root["status"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val truncated = (root["truncated"] as? Boolean) ?: false
        val totalMatches = (root["total_matches"] as? Number)?.toInt()
        val returnedMatches = (root["returned_matches"] as? Number)?.toInt()?.coerceAtLeast(0) ?: rawEntries.size
        val nextOffset = if (returnedMatches > 0 && requestOffset <= Int.MAX_VALUE - returnedMatches) {
            requestOffset + returnedMatches
        } else {
            requestOffset
        }
        val effectiveTruncated = truncated && returnedMatches > 0 &&
            (totalMatches == null || nextOffset < totalMatches)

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
            // R444: Preserve per-entry language pair when server returns a bilingual fallback entry
            // while keeping the outer DictionaryLookupResult anchored to the requested direction.
            val entrySourceLang = (obj["source_lang"] as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank)
                ?: disclosure.sourceLang
            val entryTargetLang = (obj["target_lang"] as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank)
                ?: disclosure.targetLang
            val hasDisplayableContent = if (disclosure.mode == DictionaryLookupMode.TRANSLATE) {
                trans.isNotEmpty()
            } else {
                // R872: In Lookup mode, preserve an exact stressed headword row that carries
                // stress + part of speech even when descriptive fields are blank, so a different
                // stress sense (e.g. замо́к) does not silently replace the requested stress (за́мок).
                def.isNotEmpty() || trans.isNotEmpty() || ex.isNotEmpty() ||
                    (UkrainianMorphology.COMBINING_ACUTE in stressed && pos.isNotEmpty())
            }
            if (headword.isNotEmpty() && hasDisplayableContent) {
                entries.add(
                    DictionaryEntry(
                        headword = headword,
                        stressedHeadword = stressed,
                        lemma = lemma.ifBlank { UkrainianMorphology.normalizeForLookup(headword) },
                        partOfSpeech = pos,
                        definition = def,
                        translation = trans,
                        example = ex,
                        sourceLang = entrySourceLang,
                        targetLang = entryTargetLang,
                        packId = sourceId.ifBlank { "server-optional" },
                        packName = packName,
                        packLicense = license,
                    )
                )
            }
        }
        val status = when {
            entries.isEmpty() -> DictionaryLookupStatus.NOT_FOUND
            serverStatus == "ambiguous" -> DictionaryLookupStatus.AMBIGUOUS
            serverStatus == "found" -> DictionaryLookupStatus.FOUND
            entries.size > 1 -> DictionaryLookupStatus.AMBIGUOUS
            else -> DictionaryLookupStatus.FOUND
        }
        val result = DictionaryLookupResult(
            query = disclosure.selectedTextToSend,
            normalizedQuery = UkrainianMorphology.normalizeForLookup(disclosure.selectedTextToSend),
            resolvedSourceLang = disclosure.sourceLang,
            targetLang = disclosure.targetLang,
            status = status,
            entries = entries,
            alternatives = entries.map { entry ->
                if (entry.partOfSpeech.isNotBlank()) "${entry.stressedHeadword} (${entry.partOfSpeech})"
                else entry.stressedHeadword
            }.distinct(),
            isOfflineLocal = false,
            truncated = effectiveTruncated,
            totalMatches = totalMatches,
            returnedMatches = returnedMatches,
            nextOffset = nextOffset,
        )
        return ParsedServerResponse(
            result = result,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            translationText = topTranslation.ifBlank { entries.firstOrNull()?.translation.orEmpty() },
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

    internal fun readBoundedErrorCode(conn: HttpURLConnection?, maxBytes: Int = 4096): String? = runCatching {
        val stream = conn?.errorStream ?: return@runCatching null
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        stream.close()
        val text = String(buf, 0, total, StandardCharsets.UTF_8)
        Regex(""""error"\s*:\s*"([a-zA-Z0-9_.-]+)"""").find(text)?.groupValues?.get(1)
            ?: Regex(""""code"\s*:\s*"([a-zA-Z0-9_.-]+)"""").find(text)?.groupValues?.get(1)
    }.getOrNull()
}
