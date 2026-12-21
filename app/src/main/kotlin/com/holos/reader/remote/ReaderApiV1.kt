package com.holos.reader.remote

import android.content.Context
import android.media.MediaCodec
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.holos.reader.util.BoundedJson
import com.holos.reader.tts.BlockTimingTrack
import com.holos.reader.tts.LiveTimedFrameDemuxInputStream
import com.holos.reader.tts.LiveTimingEndEvent
import com.holos.reader.tts.LiveTimingFrameParser
import com.holos.reader.tts.LiveTimingSpanEvent
import com.holos.reader.tts.TimedTextSpan
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.tts.UkrainianTextSpanMapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal const val HEADER_HOLOS_TRACE_ID = "X-Holos-Trace-Id"

internal data class RemoteStreamTraceEvent(
    val stage: Stage,
    val traceId: String,
    val useOpus: Boolean,
    val sampleRate: Int,
    val reqElapsedUs: Long = 0L,
    val httpStatus: Int = 0,
    val firstPcmFrames: Int = 0,
    val serverEchoedTraceId: String? = null,
) {
    enum class Stage { REQUEST_START, HEADERS_RECEIVED, FIRST_PCM_FRAME }
}

internal fun sanitizeTraceId(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > 64) return null
    for (ch in trimmed) {
        val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '_'
        if (!ok) return null
    }
    return trimmed
}

internal class ReaderOrigin private constructor(val uri: URI) {
    val address: String get() = uri.toASCIIString()
    val isPrivateLanHttp: Boolean get() = uri.scheme == "http"

    companion object {
        fun parseUserAddress(text: String): ReaderOrigin {
            val address = text.trim()
            return parse(if ("://" in address) address else "https://$address")
        }

        /** Only an explicitly confirmed, literal private LAN address may use plaintext. */
        fun parsePrivateLanAddress(text: String): ReaderOrigin {
            val address = text.trim()
            val url = runCatching { URI(if ("://" in address) address else "http://$address") }.getOrNull()
            require(url != null && url.scheme.equals("http", ignoreCase = true) && url.host != null &&
                !url.rawAuthority.endsWith(':') && url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null &&
                (url.rawPath.isEmpty() || url.rawPath == "/") && (url.port == -1 || url.port in 1..65535)
            ) { "Expected a literal private LAN address" }
            val ip = requireNotNull(privateReaderIp(url.host))
            return ReaderOrigin(URI("http", null, ip.hostAddress, url.port.takeUnless { it == 80 } ?: -1, null, null, null))
        }

        fun parseStored(text: String): ReaderOrigin =
            if (text.startsWith("http://")) parsePrivateLanAddress(text) else parse(text)

        fun parse(text: String): ReaderOrigin {
            val url = runCatching { URI(text.trim()) }.getOrNull()
            require(url != null && url.scheme.equals("https", ignoreCase = true) && url.host != null &&
                !url.rawAuthority.endsWith(':') && url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null &&
                (url.rawPath.isEmpty() || url.rawPath == "/") && (url.port == -1 || url.port in 1..65535)
            ) { "Expected a trusted HTTPS origin" }
            return ReaderOrigin(URI("https", null, url.host.lowercase(Locale.ROOT), url.port.takeUnless { it == 443 } ?: -1, null, null, null))
        }
    }
}

internal data class ReaderVoice(
    val voice: String,
    val recipe: String,
    val backend: String,
    val sampleRate: Int,
    val acceptsPreparedText: Boolean = false,
    val model: String? = null,
    val supportsOggOpus: Boolean = false,
    val opusProfile: ReaderOpusProfile? = null,
    val timing: TimingCapability = TimingCapability.BLOCK_LEGACY,
    val narrationControls: ReaderNarrationControlsCapability? = null,
    val recipePrecondition: Boolean = false,
)

internal data class ReaderOfflineVoice(
    val voice: ReaderVoice,
    val cacheVersion: Int,
    val pauseMs: Int,
    val maxRequestBytes: Int,
    val maxChapters: Int,
    val maxBlocksPerChapter: Int,
    val maxSegmentsPerBlock: Int,
)

internal data class ReaderCapabilities(
    val maxTextCodePoints: Int,
    val live: ReaderVoice,
    val offline: ReaderOfflineVoice?,
    val adaptive: ReaderAdaptiveCatalog? = null,
    val flashSr: ReaderFlashSrProfile? = null,
    val adaptiveFlashSr: ReaderAdaptiveCatalog? = null,
    val emotion: ReaderEmotionProfile? = null,
    val contextualStress: ReaderContextualStressProfile? = null,
    val mixedVoices: ReaderAdaptiveCatalog? = null,
    val mixedFlashVoices: ReaderAdaptiveCatalog? = null,
    val voiceEnrollment: ReaderVoiceEnrollment? = null,
    val flashSrLiveVoice: ReaderVoice? = null,
    val flashSrOfflineVoice: ReaderVoice? = null,
    val sync: ReaderSyncCapability? = null,
)

internal enum class ReaderApiProblem {
    AUTHENTICATION, TLS, INCOMPATIBLE, REDIRECT, BUSY, JOB_SPOOL_UNAVAILABLE, RECIPE_CHANGED, SERVER, NETWORK,
    PREPARED_UNAVAILABLE, PREPARATION_FAILED, ADAPTIVE_UNAVAILABLE, PRIVATE_VOICE_UNAVAILABLE, AUDIO_ADDON_UNAVAILABLE, NO_SPEECH, CONTEXTUAL_STRESS_UNAVAILABLE, CONTEXTUAL_STRESS_REJECTED, EMOTION_UNAVAILABLE, DIRECT_LAN_REQUIRED, LAN_POLICY_DENIED,
    SYNC_STORAGE_FULL,
    OPUS_DATA_SAVER_BLOCKED,
    OPUS_STREAM_INTERRUPTED,
    NARRATION_CONTROLS_UNAVAILABLE,
    NARRATION_CONTROLS_INVALID,
}

internal class ReaderApiException(
    val problem: ReaderApiProblem,
    val httpStatus: Int = 0,
    val retryAfterSeconds: Int? = null,
    val errorCode: String? = null,
) : IOException(problem.name)

/** R361: Local filesystem open/write/sync error during Save Audio download (distinct from network I/O). */
internal class ReaderLocalStorageException(cause: IOException) : IOException("local_storage_error", cause)

internal fun validReaderToken(token: String?): Boolean =
    token == null || token.length in 1..2048 && token.all { it in '!'..'~' }

internal class ReaderApiV1(
    private val origin: ReaderOrigin,
    private val token: String?,
    private val context: Context? = null,
    private val allowPrivateLanHttp: Boolean = false,
    private val createOpusDecoder: () -> MediaCodec = OggOpusLiveDecoder::createDecoder,
    private val createOpusPacketDecoder: (() -> OpusPacketDecoder)? = null,
    private val sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
    private val lanSocketFactory: ((InetAddress) -> Socket)? = null,
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) {
    companion object {
        internal const val MAX_OPUS_POST_START_RETRIES = 1
        internal const val MAX_OPUS_POST_START_BUSY_RETRIES = 2
        internal const val MAX_OPUS_POST_START_RETRY_AFTER_S = 10
        internal const val MAX_PCM_POST_START_RETRIES = 1
        internal const val MAX_PCM_POST_START_BUSY_RETRIES = 2
        internal const val MAX_PRE_START_BUSY_RETRIES = 3
        internal const val MAX_PRE_START_RETRY_AFTER_S = 5
        internal const val MAX_PREFLIGHT_BUSY_RETRIES = 2
        internal const val MAX_PREFLIGHT_RETRY_AFTER_S = 5
        internal const val MAX_PACING_SEGMENTS = 16
        internal const val MAX_PACING_REQUEST_BYTES = 256 * 1024
        internal const val MAX_CAPABILITIES_BYTES = 1024 * 1024
        internal const val ARTIFACT_DOWNLOAD_STALL_TIMEOUT_NS = 90L * 1_000_000_000L
        internal const val ARTIFACT_DOWNLOAD_SOCKET_READ_TIMEOUT_MS = 90_000
        internal const val ARTIFACT_DOWNLOAD_MAX_TOTAL_NS = 60L * 60L * 1_000_000_000L
        private const val MAX_CAPABILITIES_JSON_VALUES = 64_000
    }

    internal fun sleepCancellable(totalMs: Long, cancel: ReaderRequestCancellation) {
        var remaining = totalMs.coerceAtLeast(0L)
        while (remaining > 0L) {
            cancel.check()
            val step = minOf(remaining, 200L)
            try {
                sleepMillis(step)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            remaining -= step
        }
        cancel.check()
    }
    init {
        require(!origin.isPrivateLanHttp || allowPrivateLanHttp && (context != null || lanSocketFactory != null)) {
            "Explicit LAN HTTP approval is required"
        }
        require(validReaderToken(token)) {
            "Invalid bearer token"
        }
    }

    internal fun networkCost(): NetworkCost = defaultNetworkCost(context)

    internal fun isMeteredNetwork(): Boolean = networkCost() != NetworkCost.UNMETERED_WIFI

    internal fun defaultTransportPolicy(): LiveTransportPolicy =
        context?.let { ReaderServerSettings(it).liveTransportPolicy() } ?: LiveTransportPolicy.AUTOMATIC

    internal fun createOpusDecoderInstance(): MediaCodec = createOpusDecoder()

    fun discover(cancel: ReaderRequestCancellation = ReaderRequestCancellation()): ReaderCapabilities =
        request("/v1/capabilities", "application/json", null, cancel) { connection, input ->
            if (connection.contentLengthLong > MAX_CAPABILITIES_BYTES || !connection.hasMime("application/json")) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            readCapabilities(input.readLimited(MAX_CAPABILITIES_BYTES))
        }

    fun streamBlock(
        capabilities: ReaderCapabilities,
        text: String,
        speed: Float,
        cancel: ReaderRequestCancellation,
        stressify: (String) -> String,
        awaitPlayback: () -> Boolean,
        maySendText: () -> Boolean,
        adaptivePlan: ReaderAdaptivePlan? = null,
        flashSr: ReaderFlashSrProfile? = null,
        contextualSegments: List<PreparedStressOutputSegment>? = null,
        emotionPacing: ReaderEmotionProfile? = null,
        onPacedPause: (Int) -> Unit = {},
        liveTransportPolicy: LiveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
        liveTransportPolicyProvider: (() -> LiveTransportPolicy)? = null,
        isMeteredNetwork: (() -> Boolean)? = null,
        networkCost: () -> NetworkCost = { defaultNetworkCost(context) },
        deviceHasOpusDecoder: () -> Boolean = { OggOpusLiveDecoder.isOpusDecoderAvailable() },
        allowMeteredPcmFallback: Boolean = false,
        onEffectiveTransport: ((EffectiveLiveTransport) -> Unit)? = null,
        onTransportStats: ((LiveAudioFormat, Long) -> Unit)? = null,
        onRoleSwitchPauseFrames: ((Int) -> Unit)? = null,
        narrationControl: ReaderNarrationControl? = null,
        segmentControls: ((Int, String, ReaderVoice) -> ReaderNarrationControl?)? = null,
        traceId: String? = null,
        onStreamTrace: ((RemoteStreamTraceEvent) -> Unit)? = null,
        onLiveBlockTiming: ((BlockTimingTrack) -> Unit)? = null,
        onPcm: (FloatArray) -> Unit,
    ): Boolean {
        cancel.check()
        requirePreparedText(capabilities.live)
        require(adaptivePlan == null || flashSr == null)
        flashSr?.verify(capabilities)
        val plan = flashSr?.combinedPlan ?: adaptivePlan
        plan?.verify(capabilities, offline = false, flash = flashSr != null)
        val voices = plan?.catalog(capabilities, flashSr != null)?.live
        val defaultVoice = flashSr?.liveDescriptor(capabilities) ?: capabilities.live
        val segments = when {
            contextualSegments != null -> contextualSegments.map { segment ->
                val voice = if (plan == null) defaultVoice
                    else checkNotNull(voices).getValue(plan.voiceIds[segment.role.ordinal])
                segment.text to voice
            }
            plan != null -> plan.segments(text, capabilities.maxTextCodePoints, offline = false, stressify).map { segment ->
                segment.text to checkNotNull(voices).getValue(segment.voice)
            }
            else -> readerNarrationSegments(text, capabilities.maxTextCodePoints, stressify).map { it to defaultVoice }
        }
        val controlledSegments = segments.mapIndexed { segIdx, (segment, voice) ->
            val ctrl = (segmentControls?.invoke(segIdx, segment, voice) ?: narrationControl)
                ?.takeIf { it.isActive }
            verifyNarrationControlSupport(voice, ctrl)
            Triple(segment, voice, ctrl)
        }
        val emotionSpeed = if (emotionPacing == null || controlledSegments.isEmpty()) speed else {
            if (!awaitPlayback()) return false
            if (!emotionPacing.paragraphPacing || capabilities.emotion != emotionPacing)
                throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
            val resolved = resolvePacing(
                controlledSegments.map { it.first }, speed, emotionPacing, cancel, awaitPlayback, maySendText,
            ) ?: return false
            val (speedMilli, pauseMs) = resolved
            onPacedPause(pauseMs)
            speedMilli / 1000f
        }
        val coalesced = ArrayList<Triple<String, ReaderVoice, ReaderNarrationControl?>>(controlledSegments.size)
        for ((segment, voice, ctrl) in controlledSegments) {
            val prev = coalesced.lastOrNull()
            if (prev != null && prev.second.voice == voice.voice && prev.second.recipe == voice.recipe &&
                prev.third == ctrl && (prev.third?.breakMs ?: 0) == 0) {
                val merged = "${prev.first} $segment"
                if (merged.codePointCount(0, merged.length) <= capabilities.maxTextCodePoints) {
                    coalesced[coalesced.lastIndex] = Triple(merged, voice, ctrl)
                    continue
                }
            }
            coalesced.add(Triple(segment, voice, ctrl))
        }
        val liveNetworkCost: () -> NetworkCost = if (isMeteredNetwork != null) {
            { if (isMeteredNetwork()) NetworkCost.METERED else NetworkCost.UNMETERED_WIFI }
        } else {
            networkCost
        }
        // Snapshot network cost once per passage/block boundary so mid-block playback never oscillates codecs.
        val blockNetworkCost = liveNetworkCost()
        var emittedOpusInBlock = false
        // R835: Once a block falls back to PCM (or restarts under one-time Data Saver PCM approval),
        // keep all remaining segments of that block on PCM without re-probing Opus.
        var blockLockedToPcm = allowMeteredPcmFallback &&
            liveTransportPolicy == LiveTransportPolicy.DATA_SAVER &&
            blockNetworkCost == NetworkCost.METERED
        val fullPreparedText = coalesced.joinToString(" ") { it.first }
        val segPreparedOffsets = IntArray(coalesced.size)
        run {
            var pos = 0
            for (i in coalesced.indices) {
                segPreparedOffsets[i] = pos
                pos += coalesced[i].first.length + 1
            }
        }
        var blockFramesEmitted = 0L
        var blockLastSpeechEndFrame = 0L
        var blockTimingNegotiated = false
        var blockTimingInvalidated = false
        var blockGranularity = TimingGranularity.BLOCK
        val blockPreparedSpans = ArrayList<TimedTextSpan>()

        fun emitInvalidatedBlockTrack() {
            blockTimingInvalidated = true
            blockPreparedSpans.clear()
            onLiveBlockTiming?.invoke(
                BlockTimingTrack(
                    blockId = -1,
                    granularity = TimingGranularity.BLOCK,
                    startFrame = 0L,
                    speechFrames = blockFramesEmitted.coerceAtLeast(blockLastSpeechEndFrame),
                    spans = emptyList(),
                )
            )
        }

        fun publishProjectedBlockTrack(speechFramesOverride: Long? = null) {
            if (onLiveBlockTiming == null || blockTimingInvalidated || blockPreparedSpans.isEmpty()) return
            val projected = UkrainianTextSpanMapper.projectPreparedSpansToOriginal(
                original = text,
                prepared = fullPreparedText,
                preparedSpans = blockPreparedSpans,
            )
            if (projected == null) {
                emitInvalidatedBlockTrack()
                return
            }
            val speech = speechFramesOverride
                ?: maxOf(blockFramesEmitted, blockPreparedSpans.last().endFrame)
            onLiveBlockTiming.invoke(
                BlockTimingTrack(
                    blockId = -1,
                    granularity = blockGranularity,
                    startFrame = 0L,
                    speechFrames = speech,
                    spans = projected,
                )
            )
        }

        val countingOnPcm: (FloatArray) -> Unit = { chunk ->
            blockFramesEmitted += chunk.size
            onPcm(chunk)
        }

        // R403: Decide live timing policy for the complete coalesced paragraph before emitting
        // its first PCM so mixed timed + block-only role orders behave identically (block-only).
        if (onLiveBlockTiming != null && coalesced.isNotEmpty()) {
            val anyLiveTimed = coalesced.any { (_, voice, _) -> voice.timing.supportsLiveFramedTiming }
            val allLiveTimed = coalesced.all { (_, voice, _) -> voice.timing.supportsLiveFramedTiming }
            if (anyLiveTimed && !allLiveTimed) {
                emitInvalidatedBlockTrack()
            }
        }

        for ((idx, item) in coalesced.withIndex()) {
            val (segment, voice, ctrl) = item
            if (!awaitPlayback()) return false
            if (idx > 0) {
                val prev = coalesced[idx - 1]
                val prevVoice = prev.second
                val prevBreakMs = prev.third?.breakMs ?: 0
                if (prevVoice.voice != voice.voice || prevVoice.recipe != voice.recipe) {
                    // R452: Credit any explicit trailing breakMs already emitted on the previous segment.
                    val shortfallMs = (135 - prevBreakMs).coerceAtLeast(0)
                    if (shortfallMs > 0 && onRoleSwitchPauseFrames != null) {
                        val pauseFrames = prevVoice.sampleRate * shortfallMs / 1000
                        onRoleSwitchPauseFrames(pauseFrames)
                        blockFramesEmitted += pauseFrames
                    }
                }
            }
            val segStartFrame = blockFramesEmitted
            val segPreparedOffset = segPreparedOffsets[idx]
            val baseSpanCount = blockPreparedSpans.size
            val wantLiveTiming = onLiveBlockTiming != null && !blockTimingInvalidated && voice.timing.supportsLiveFramedTiming
            if (wantLiveTiming) {
                if (!blockTimingNegotiated) {
                    blockTimingNegotiated = true
                    // Pre-seed block-only track while waiting for the first wire TIMING_SPAN so
                    // live-timed playback never flashes unverified estimated word highlights.
                    onLiveBlockTiming.invoke(
                        BlockTimingTrack(
                            blockId = -1,
                            granularity = TimingGranularity.BLOCK,
                            startFrame = 0L,
                            speechFrames = 0L,
                            spans = emptyList(),
                        )
                    )
                }
            } else if (blockTimingNegotiated && onLiveBlockTiming != null && !blockTimingInvalidated) {
                // Mixed capability within one block: downgrade honestly to block-only.
                emitInvalidatedBlockTrack()
            }

            // Explicit narration control rate takes precedence over automatic emotion pacing;
            // user speed is sent unchanged so the server applies user speed * control.rate once.
            val segmentSpeed = if (ctrl?.rateMilli != null) speed else emotionSpeed
            val usedOpus = stream(capabilities, segment, segmentSpeed, cancel, maySendText, countingOnPcm,
                voice, adaptive = plan != null, flash = flashSr != null,
                awaitPlayback = awaitPlayback,
                liveTransportPolicy = liveTransportPolicy,
                liveTransportPolicyProvider = liveTransportPolicyProvider,
                blockNetworkCost = blockNetworkCost,
                liveNetworkCost = liveNetworkCost,
                deviceHasOpusDecoder = deviceHasOpusDecoder,
                allowPcmFallback = !emittedOpusInBlock,
                allowMeteredPcmFallback = allowMeteredPcmFallback,
                forcePcmForBlock = blockLockedToPcm,
                onEffectiveTransport = onEffectiveTransport,
                onTransportStats = onTransportStats,
                narrationControl = ctrl,
                traceId = traceId,
                onStreamTrace = onStreamTrace,
                requestLiveTiming = wantLiveTiming,
                onLiveAttemptStart = {
                    if (!blockTimingInvalidated) {
                        while (blockPreparedSpans.size > baseSpanCount) {
                            blockPreparedSpans.removeAt(blockPreparedSpans.lastIndex)
                        }
                    }
                },
                onLiveSpan = { ev ->
                    if (!blockTimingInvalidated) {
                        val absStart = segStartFrame + ev.startFrame
                        val absEnd = segStartFrame + ev.endFrame
                        val prevEnd = blockPreparedSpans.lastOrNull()?.endFrame ?: 0L
                        val u16Start = segPreparedOffset + ev.utf16Start
                        val u16End = segPreparedOffset + ev.utf16End
                        if (ev.granularity == TimingGranularity.BLOCK ||
                            u16Start < 0 || u16End <= u16Start || u16End > fullPreparedText.length ||
                            absEnd <= absStart || absStart < prevEnd
                        ) {
                            emitInvalidatedBlockTrack()
                        } else {
                            if (blockGranularity == TimingGranularity.BLOCK) {
                                blockGranularity = ev.granularity
                            }
                            blockPreparedSpans.add(TimedTextSpan(u16Start, u16End, absStart, absEnd))
                            blockLastSpeechEndFrame = absEnd
                            publishProjectedBlockTrack()
                        }
                    }
                },
                onLiveTimingEnd = { endEv ->
                    if (!blockTimingInvalidated) {
                        blockLastSpeechEndFrame = segStartFrame + endEv.speechFrames
                        if (blockPreparedSpans.isNotEmpty()) {
                            publishProjectedBlockTrack(speechFramesOverride = blockLastSpeechEndFrame)
                        } else {
                            emitInvalidatedBlockTrack()
                        }
                    }
                },
                onLiveTimingInvalid = {
                    if (!blockTimingInvalidated) emitInvalidatedBlockTrack()
                })
            if (usedOpus) emittedOpusInBlock = true else blockLockedToPcm = true
        }
        return true
    }

    private fun buildPacingBody(segments: List<String>, speed: Float, profile: ReaderEmotionProfile): ByteArray {
        val text = segments.joinToString(",", "[", "]", transform = ::readerJsonQuote)
        return """{"recipe":${readerJsonQuote(profile.recipe)},"textMode":"$READER_PREPARED_TEXT_MODE","speed":$speed,"segments":$text}"""
            .encodeToByteArray()
    }

    /**
     * R351: Partition prepared segments into bounded pacing estimator requests respecting
     * the server's 16-segment and 256 KiB per-request limits without dropping any segment.
     */
    internal fun partitionPacingRequests(
        segments: List<String>,
        speed: Float,
        profile: ReaderEmotionProfile,
        maxSegments: Int = MAX_PACING_SEGMENTS,
        maxBytes: Int = MAX_PACING_REQUEST_BYTES,
    ): List<ByteArray> {
        if (segments.isEmpty()) return emptyList()
        val bodies = ArrayList<ByteArray>()
        var cursor = 0
        while (cursor < segments.size) {
            val group = ArrayList<String>()
            var acceptedBody: ByteArray? = null
            while (cursor < segments.size && group.size < maxSegments) {
                group.add(segments[cursor])
                val candidate = buildPacingBody(group, speed, profile)
                if (candidate.size <= maxBytes) {
                    acceptedBody = candidate
                    cursor++
                } else {
                    group.removeAt(group.lastIndex)
                    break
                }
            }
            if (acceptedBody == null) {
                // Single segment alone exceeds maxBytes: fail cleanly as incompatible rather than sending oversized body.
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            bodies.add(acceptedBody)
        }
        return bodies
    }

    private fun resolvePacing(
        segments: List<String>,
        speed: Float,
        profile: ReaderEmotionProfile,
        cancel: ReaderRequestCancellation,
        awaitPlayback: () -> Boolean,
        maySendText: () -> Boolean,
    ): Pair<Int, Int>? {
        val bodies = partitionPacingRequests(segments, speed, profile)
        if (bodies.isEmpty()) return null
        var speedMilliSum = 0L
        var lastPauseMs = 0
        for (body in bodies) {
            var busyRetries = 0
            while (true) {
                cancel.check()
                if (!awaitPlayback()) return null
                try {
                    val (groupSpeed, groupPause) = request(
                        "/v1/emotion-pacing-prepared", "application/json", body, cancel, maySendText,
                    ) { connection, input ->
                        val response = readJobJson(connection, input)
                        try {
                            require(response["recipe"] == profile.recipe)
                            val pause = response.int("pauseMs", 120..250)
                            require(pause in READER_PACING_PAUSES_MS)
                            response.int("speedMilli", 500..2500) to pause
                        } catch (_: IllegalArgumentException) {
                            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
                        }
                    }
                    speedMilliSum += groupSpeed
                    lastPauseMs = groupPause
                    break
                } catch (e: ReaderApiException) {
                    cancel.check()
                    // R376: Retry transient 503 emotion_busy within a bounded budget honoring Retry-After.
                    if (e.problem == ReaderApiProblem.BUSY && busyRetries < MAX_PREFLIGHT_BUSY_RETRIES && maySendText()) {
                        busyRetries++
                        val waitSec = (e.retryAfterSeconds ?: 1).coerceIn(1, MAX_PREFLIGHT_RETRY_AFTER_S)
                        sleepCancellable(waitSec * 1000L, cancel)
                        continue
                    }
                    throw e
                }
            }
        }
        val avgSpeedMilli = ((speedMilliSum + bodies.size / 2L) / bodies.size).toInt().coerceIn(500, 2500)
        return avgSpeedMilli to lastPauseMs
    }

    fun resolveStressDecisions(
        exchange: ReaderStressExchange,
        profile: ReaderContextualStressProfile,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
    ): List<PreparedStressBatchChoice> {
        val payload = exchange.body()
        var busyRetries = 0
        while (true) {
            cancel.check()
            try {
                return request(
                    "/v1/contextual-stress-prepared", "application/json", payload, cancel, maySendText,
                ) { connection, input ->
                    try {
                        require(connection.hasMime("application/json") &&
                            connection.contentLengthLong <= MAX_STRESS_RESPONSE_BYTES &&
                            connection.getHeaderField("X-Holos-Stress-Recipe") == profile.recipe)
                        exchange.acceptDecisions(input.readLimited(MAX_STRESS_RESPONSE_BYTES))
                    } catch (error: Exception) {
                        cancel.check()
                        if (error is ReaderApiException) throw error
                        throw ReaderApiException(ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED)
                    }
                }
            } catch (e: ReaderApiException) {
                cancel.check()
                // R350: Retry transient 503 contextual_busy within a bounded budget using the same immutable projection.
                if (e.problem == ReaderApiProblem.BUSY && busyRetries < MAX_PREFLIGHT_BUSY_RETRIES && maySendText()) {
                    busyRetries++
                    val waitSec = (e.retryAfterSeconds ?: 1).coerceIn(1, MAX_PREFLIGHT_RETRY_AFTER_S)
                    sleepCancellable(waitSec * 1000L, cancel)
                    continue
                }
                throw e
            }
        }
    }

    fun resolveStress(
        exchange: ReaderStressExchange,
        profile: ReaderContextualStressProfile,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
    ): List<PreparedStressOutputSegment> {
        val payload = exchange.body()
        var busyRetries = 0
        while (true) {
            cancel.check()
            try {
                return request(
                    "/v1/contextual-stress-prepared", "application/json", payload, cancel, maySendText,
                ) { connection, input ->
                    try {
                        require(connection.hasMime("application/json") &&
                            connection.contentLengthLong <= MAX_STRESS_RESPONSE_BYTES &&
                            connection.getHeaderField("X-Holos-Stress-Recipe") == profile.recipe)
                        exchange.accept(input.readLimited(MAX_STRESS_RESPONSE_BYTES))
                    } catch (error: Exception) {
                        cancel.check()
                        if (error is ReaderApiException) throw error
                        throw ReaderApiException(ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED)
                    }
                }
            } catch (e: ReaderApiException) {
                cancel.check()
                // R350: Retry transient 503 contextual_busy within a bounded budget using the same immutable projection.
                if (e.problem == ReaderApiProblem.BUSY && busyRetries < MAX_PREFLIGHT_BUSY_RETRIES && maySendText()) {
                    busyRetries++
                    val waitSec = (e.retryAfterSeconds ?: 1).coerceIn(1, MAX_PREFLIGHT_RETRY_AFTER_S)
                    sleepCancellable(waitSec * 1000L, cancel)
                    continue
                }
                throw e
            }
        }
    }

    private fun stream(
        capabilities: ReaderCapabilities,
        text: String,
        speed: Float,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
        onPcm: (FloatArray) -> Unit,
        voice: ReaderVoice,
        adaptive: Boolean,
        flash: Boolean = false,
        awaitPlayback: () -> Boolean,
        liveTransportPolicy: LiveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
        liveTransportPolicyProvider: (() -> LiveTransportPolicy)? = null,
        blockNetworkCost: NetworkCost = defaultNetworkCost(context),
        liveNetworkCost: () -> NetworkCost = { blockNetworkCost },
        deviceHasOpusDecoder: () -> Boolean = { OggOpusLiveDecoder.isOpusDecoderAvailable() },
        allowPcmFallback: Boolean = true,
        allowMeteredPcmFallback: Boolean = false,
        forcePcmForBlock: Boolean = false,
        onEffectiveTransport: ((EffectiveLiveTransport) -> Unit)? = null,
        onTransportStats: ((LiveAudioFormat, Long) -> Unit)? = null,
        narrationControl: ReaderNarrationControl? = null,
        traceId: String? = null,
        onStreamTrace: ((RemoteStreamTraceEvent) -> Unit)? = null,
        requestLiveTiming: Boolean = false,
        onLiveAttemptStart: (() -> Unit)? = null,
        onLiveSpan: ((LiveTimingSpanEvent) -> Unit)? = null,
        onLiveTimingEnd: ((LiveTimingEndEvent) -> Unit)? = null,
        onLiveTimingInvalid: (() -> Unit)? = null,
    ): Boolean {
        require(text.isNotBlank() && text.codePointCount(0, text.length) <= capabilities.maxTextCodePoints)
        require(speed in 0.5f..2.5f)
        val serverSupportsOpus = voice.supportsOggOpus &&
            (voice.sampleRate == 24000 || voice.sampleRate == 48000)
        val decision = if (forcePcmForBlock) {
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true)
        } else {
            ReaderOpusNegotiator.chooseLiveFormat(
                policy = liveTransportPolicy,
                serverSupportsOpus = serverSupportsOpus,
                deviceHasOpusDecoder = deviceHasOpusDecoder(),
                networkCost = blockNetworkCost,
                allowMeteredPcmFallback = allowMeteredPcmFallback,
            )
        }
        val selected = when (decision) {
            is LiveFormatDecision.Blocked -> throw ReaderApiException(
                ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED,
                errorCode = if (serverSupportsOpus && !deviceHasOpusDecoder()) "opus_decoder_unavailable" else null,
            )
            is LiveFormatDecision.Selected -> decision
        }
        fun isRetryableBusy(error: ReaderApiException): Boolean =
            error.problem == ReaderApiProblem.BUSY && (
                error.errorCode == "synthesis_busy" ||
                    (error.errorCode == null && error.retryAfterSeconds != null)
            )

        fun retrySynthesisBusy(error: ReaderApiException, retries: Int): Boolean {
            if (!isRetryableBusy(error) ||
                retries >= MAX_PRE_START_BUSY_RETRIES || !maySendText()) return false
            val waitSeconds = (error.retryAfterSeconds ?: 1).coerceIn(1, MAX_PRE_START_RETRY_AFTER_S)
            sleepCancellable(waitSeconds * 1000L, cancel)
            if (!awaitPlayback()) throw InterruptedIOException()
            cancel.check()
            return maySendText()
        }

        fun filteringPcmEmitter(
            skipFrames: Long,
            onSkipped: (Int) -> Unit,
            onEmitted: (FloatArray) -> Unit,
        ): (FloatArray) -> Unit {
            var skippedInAttempt = 0L
            return { chunk ->
                if (skippedInAttempt >= skipFrames) {
                    onEmitted(chunk)
                } else {
                    val toDrop = minOf(skipFrames - skippedInAttempt, chunk.size.toLong()).toInt()
                    skippedInAttempt += toDrop
                    onSkipped(toDrop)
                    if (toDrop < chunk.size) {
                        onEmitted(chunk.copyOfRange(toDrop, chunk.size))
                    }
                }
            }
        }

        var pcmFellBack = selected.fellBackToPcm
        if (selected.format == LiveAudioFormat.OGG_OPUS) {
            var emittedFrames = 0L
            var postStartRetries = 0
            var postStartBusyRetries = 0
            var preStartBusyRetries = 0
            var reportedOpusTransport = false
            val opusTransport = EffectiveLiveTransport(
                format = LiveAudioFormat.OGG_OPUS,
                sampleRate = voice.sampleRate,
                bitrateBps = voice.opusProfile?.bitrateBps ?: ReaderOpusProfile().bitrateBps,
                policy = liveTransportPolicy,
                networkCost = blockNetworkCost,
                fellBackToPcm = false,
            )
            while (true) {
                cancel.check()
                val skipFrames = emittedFrames
                var skippedInAttempt = 0L
                val filteringOnPcm = filteringPcmEmitter(
                    skipFrames = skipFrames,
                    onSkipped = { skippedInAttempt += it },
                    onEmitted = { chunk ->
                        if (!reportedOpusTransport) {
                            reportedOpusTransport = true
                            onEffectiveTransport?.invoke(opusTransport)
                        }
                        emittedFrames += chunk.size
                        onPcm(chunk)
                    },
                )
                try {
                    if (requestLiveTiming) onLiveAttemptStart?.invoke()
                    streamWithFormat(
                        capabilities, text, speed, cancel, maySendText,
                        onPcm = filteringOnPcm,
                        voice = voice, adaptive = adaptive, flash = flash, useOpus = true,
                        onTransportStats = onTransportStats,
                        narrationControl = narrationControl,
                        traceId = traceId,
                        onStreamTrace = onStreamTrace,
                        requestLiveTiming = requestLiveTiming,
                        onLiveSpan = onLiveSpan,
                        onLiveTimingEnd = onLiveTimingEnd,
                        onLiveTimingInvalid = onLiveTimingInvalid,
                    )
                    if (skipFrames > 0L && skippedInAttempt < skipFrames) {
                        throw ReaderApiException(ReaderApiProblem.OPUS_STREAM_INTERRUPTED)
                    }
                    return true
                } catch (e: ReaderApiException) {
                    cancel.check()
                    val isPostStart = emittedFrames > 0L || e.problem == ReaderApiProblem.OPUS_STREAM_INTERRUPTED
                    if (isPostStart) {
                        // Post-start fault: never fall back to uncompressed PCM (guarantees zero PCM
                        // retries on metered DATA_SAVER and prevents mid-block codec mixing).
                        // Perform bounded Opus-only retries, honoring Retry-After on 503 synthesis_busy,
                        // and skipping already-emitted frames so speech is neither duplicated nor skipped.
                        if (e.problem == ReaderApiProblem.BUSY) {
                            if (postStartBusyRetries < MAX_OPUS_POST_START_BUSY_RETRIES && maySendText()) {
                                val waitSeconds = (e.retryAfterSeconds ?: 1).coerceIn(1, MAX_OPUS_POST_START_RETRY_AFTER_S)
                                sleepCancellable(waitSeconds * 1000L, cancel)
                                if (!awaitPlayback()) throw InterruptedIOException()
                                cancel.check()
                                if (!maySendText()) throw InterruptedIOException()
                                postStartBusyRetries++
                                continue
                            }
                            throw e
                        }
                        val retryable = e.problem == ReaderApiProblem.OPUS_STREAM_INTERRUPTED ||
                            e.problem == ReaderApiProblem.NETWORK
                        if (retryable && postStartRetries < MAX_OPUS_POST_START_RETRIES && maySendText()) {
                            if (!awaitPlayback()) throw InterruptedIOException()
                            cancel.check()
                            if (!maySendText()) throw InterruptedIOException()
                            postStartRetries++
                            continue
                        }
                        val preserveProblem = e.problem == ReaderApiProblem.NETWORK ||
                            e.problem == ReaderApiProblem.AUTHENTICATION ||
                            e.problem == ReaderApiProblem.RECIPE_CHANGED ||
                            e.problem == ReaderApiProblem.ADAPTIVE_UNAVAILABLE ||
                            e.problem == ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE ||
                            e.problem == ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE ||
                            e.problem == ReaderApiProblem.NO_SPEECH ||
                            e.problem == ReaderApiProblem.EMOTION_UNAVAILABLE ||
                            e.problem == ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE ||
                            e.problem == ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED ||
                            e.problem == ReaderApiProblem.TLS ||
                            e.problem == ReaderApiProblem.REDIRECT ||
                            e.problem == ReaderApiProblem.INCOMPATIBLE ||
                            e.problem == ReaderApiProblem.OPUS_STREAM_INTERRUPTED
                        throw if (preserveProblem) e
                        else ReaderApiException(ReaderApiProblem.OPUS_STREAM_INTERRUPTED, e.httpStatus)
                    }
                    // Fail-before-audio (emittedFrames == 0L):
                    // R460: Honor server Retry-After for transient 503 synthesis_busy before audio starts.
                    if (retrySynthesisBusy(e, preStartBusyRetries)) {
                        preStartBusyRetries++
                        continue
                    }
                    if (e.problem != ReaderApiProblem.INCOMPATIBLE) throw e
                    val metered = blockNetworkCost != NetworkCost.UNMETERED_WIFI ||
                        liveNetworkCost() != NetworkCost.UNMETERED_WIFI
                    if (liveTransportPolicy == LiveTransportPolicy.DATA_SAVER && metered && !allowMeteredPcmFallback) {
                        throw ReaderApiException(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
                    }
                    if (!allowPcmFallback) throw ReaderApiException(ReaderApiProblem.OPUS_STREAM_INTERRUPTED, e.httpStatus)
                    pcmFellBack = true
                    break
                }
            }
        }
        // R393 / R460 / R491: Recheck fresh network cost before every PCM POST, honor Retry-After
        // on pre-audio 503 synthesis_busy, and recover cleanly from post-start PCM interruptions.
        var emittedFrames = 0L
        var pcmPreStartBusyRetries = 0
        var pcmPostStartRetries = 0
        var pcmPostStartBusyRetries = 0
        var reportedPcmTransport = false
        while (true) {
            cancel.check()
            var pcmNetworkCost = blockNetworkCost
            var activePolicy = liveTransportPolicy
            var meteredDataSaver = false
            val skipFrames = emittedFrames
            var skippedInAttempt = 0L
            val filteringOnPcm = filteringPcmEmitter(
                skipFrames = skipFrames,
                onSkipped = { skippedInAttempt += it },
                onEmitted = { chunk ->
                    if (chunk.isNotEmpty()) {
                        if (!reportedPcmTransport) {
                            reportedPcmTransport = true
                            onEffectiveTransport?.invoke(
                                EffectiveLiveTransport(
                                    format = LiveAudioFormat.PCM_S16LE,
                                    sampleRate = voice.sampleRate,
                                    bitrateBps = null,
                                    policy = activePolicy,
                                    networkCost = pcmNetworkCost,
                                    fellBackToPcm = pcmFellBack,
                                    userApprovedMeteredFallback = meteredDataSaver,
                                )
                            )
                        }
                        emittedFrames += chunk.size
                        onPcm(chunk)
                    }
                },
            )
            if (requestLiveTiming) onLiveAttemptStart?.invoke()
            try {
                streamWithFormat(
                    capabilities, text, speed, cancel,
                    maySendText = {
                        // The request checks this before connecting and again before writing.
                        // Preserve the chosen codec on retry, but never bypass current policy.
                        if (!maySendText()) false else {
                            pcmNetworkCost = liveNetworkCost()
                            activePolicy = liveTransportPolicyProvider?.invoke() ?: liveTransportPolicy
                            meteredDataSaver = activePolicy == LiveTransportPolicy.DATA_SAVER &&
                                pcmNetworkCost != NetworkCost.UNMETERED_WIFI
                            if (meteredDataSaver && !allowMeteredPcmFallback) {
                                throw ReaderApiException(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
                            }
                            true
                        }
                    },
                    onPcm = filteringOnPcm,
                    voice = voice, adaptive = adaptive, flash = flash, useOpus = false,
                    onTransportStats = onTransportStats,
                    narrationControl = narrationControl,
                    traceId = traceId,
                    onStreamTrace = onStreamTrace,
                    requestLiveTiming = requestLiveTiming,
                    onLiveSpan = onLiveSpan,
                    onLiveTimingEnd = onLiveTimingEnd,
                    onLiveTimingInvalid = onLiveTimingInvalid,
                )
                if (skipFrames > 0L && skippedInAttempt < skipFrames) {
                    throw ReaderApiException(ReaderApiProblem.NETWORK)
                }
                return false
            } catch (e: ReaderApiException) {
                cancel.check()
                if (emittedFrames > 0L) {
                    if (e.problem == ReaderApiProblem.BUSY) {
                        if (pcmPostStartBusyRetries < MAX_PCM_POST_START_BUSY_RETRIES && maySendText()) {
                            val waitSeconds = (e.retryAfterSeconds ?: 1).coerceIn(1, MAX_OPUS_POST_START_RETRY_AFTER_S)
                            sleepCancellable(waitSeconds * 1000L, cancel)
                            if (!awaitPlayback()) throw InterruptedIOException()
                            cancel.check()
                            if (!maySendText()) throw InterruptedIOException()
                            pcmPostStartBusyRetries++
                            continue
                        }
                        throw e
                    }
                    if (e.problem == ReaderApiProblem.NETWORK &&
                        pcmPostStartRetries < MAX_PCM_POST_START_RETRIES && maySendText()
                    ) {
                        if (!awaitPlayback()) throw InterruptedIOException()
                        cancel.check()
                        if (!maySendText()) throw InterruptedIOException()
                        pcmPostStartRetries++
                        continue
                    }
                    throw e
                }
                if (retrySynthesisBusy(e, pcmPreStartBusyRetries)) {
                    pcmPreStartBusyRetries++
                    continue
                }
                throw e
            }
        }
    }

    private fun streamWithFormat(
        capabilities: ReaderCapabilities,
        text: String,
        speed: Float,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
        onPcm: (FloatArray) -> Unit,
        voice: ReaderVoice,
        adaptive: Boolean,
        flash: Boolean,
        useOpus: Boolean,
        onTransportStats: ((LiveAudioFormat, Long) -> Unit)?,
        narrationControl: ReaderNarrationControl? = null,
        traceId: String? = null,
        onStreamTrace: ((RemoteStreamTraceEvent) -> Unit)? = null,
        requestLiveTiming: Boolean = false,
        onLiveSpan: ((LiveTimingSpanEvent) -> Unit)? = null,
        onLiveTimingEnd: ((LiveTimingEndEvent) -> Unit)? = null,
        onLiveTimingInvalid: (() -> Unit)? = null,
    ) {
        val activeControl = narrationControl?.takeIf { it.isActive }
        val extension = buildString {
            if (adaptive) append(""","adaptiveVoiceVersion":$READER_ADAPTIVE_VOICE_VERSION""")
            if (flash) append(""","audioAddonVersion":$READER_AUDIO_ADDON_VERSION,"audioAddons":["$READER_FLASH_SR"]""")
            if (adaptive || flash || voice.recipePrecondition) append(""","recipe":${readerJsonQuote(voice.recipe)}""")
            if (useOpus) append(""","audioFormat":"ogg_opus"""")
            if (activeControl != null) {
                append(""","narrationControlsVersion":$READER_NARRATION_CONTROLS_VERSION,"narrationControl":${activeControl.toJsonObject()}""")
            }
            if (requestLiveTiming) append(""","liveTimingVersion":${TimingCapability.CURRENT_VERSION}""")
        }
        val body = """{"text":${readerJsonQuote(text)},"voice":${readerJsonQuote(voice.voice)},"speed":$speed,"textMode":"$READER_PREPARED_TEXT_MODE"$extension}""".toByteArray(Charsets.UTF_8)
        require(body.size <= 16_384)
        val accept = when {
            requestLiveTiming -> TimingCapability.LIVE_TIMED_MEDIA_TYPE
            useOpus -> "audio/ogg; codecs=opus"
            else -> "audio/pcm"
        }
        val cleanTrace = sanitizeTraceId(traceId)
        val reqStartNs = System.nanoTime()
        if (cleanTrace != null) {
            onStreamTrace?.invoke(
                RemoteStreamTraceEvent(
                    stage = RemoteStreamTraceEvent.Stage.REQUEST_START,
                    traceId = cleanTrace,
                    useOpus = useOpus,
                    sampleRate = voice.sampleRate,
                ),
            )
        }
        request("/v1/synthesize", accept, body, cancel, maySendText, traceId = cleanTrace) { connection, input ->
            verifyPreparedMode(connection.getHeaderField("X-Holos-Text-Mode"))
            val expectedMime = when {
                requestLiveTiming -> TimingCapability.LIVE_TIMED_MEDIA_TYPE
                useOpus -> "audio/ogg"
                else -> "audio/pcm"
            }
            val expectedFormat = if (useOpus) "ogg_opus" else "pcm_s16le"
            val controlRecipeHeader = connection.getHeaderField("X-Holos-Narration-Controls-Recipe")
            val timingVersionHeader = connection.getHeaderField("X-Holos-Timing-Version")?.toIntOrNull()
            val timingGranHeader = TimingGranularity.fromWire(connection.getHeaderField("X-Holos-Timing-Granularity"))
            if (!connection.hasMime(expectedMime) ||
                connection.getHeaderField("X-Holos-Audio-Format") != expectedFormat ||
                connection.getHeaderField("X-Holos-Sample-Rate")?.toIntOrNull() != voice.sampleRate ||
                connection.getHeaderField("X-Holos-Channels") != "1" ||
                connection.getHeaderField("X-Holos-Recipe") != voice.recipe ||
                ((adaptive || flash) && connection.getHeaderField("X-Holos-Voice") != voice.voice) ||
                (flash && connection.getHeaderField("X-Holos-Audio-Addons") != READER_FLASH_SR) ||
                (activeControl != null && controlRecipeHeader != activeControl.expectedLiveRecipe()) ||
                (activeControl == null && controlRecipeHeader != null) ||
                (requestLiveTiming && (timingVersionHeader != TimingCapability.CURRENT_VERSION || timingGranHeader == null))
            ) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            if (cleanTrace != null) {
                val headersUs = ((System.nanoTime() - reqStartNs) / 1_000L).coerceAtLeast(0L)
                onStreamTrace?.invoke(
                    RemoteStreamTraceEvent(
                        stage = RemoteStreamTraceEvent.Stage.HEADERS_RECEIVED,
                        traceId = cleanTrace,
                        useOpus = useOpus,
                        sampleRate = voice.sampleRate,
                        reqElapsedUs = headersUs,
                        httpStatus = connection.responseCode,
                        serverEchoedTraceId = sanitizeTraceId(connection.getHeaderField(HEADER_HOLOS_TRACE_ID)),
                    ),
                )
            }
            var firstPcmReported = false
            fun reportFirstPcmIfNeeded(frameCount: Int) {
                if (!firstPcmReported && frameCount > 0 && cleanTrace != null) {
                    firstPcmReported = true
                    val firstPcmUs = ((System.nanoTime() - reqStartNs) / 1_000L).coerceAtLeast(0L)
                    onStreamTrace?.invoke(
                        RemoteStreamTraceEvent(
                            stage = RemoteStreamTraceEvent.Stage.FIRST_PCM_FRAME,
                            traceId = cleanTrace,
                            useOpus = useOpus,
                            sampleRate = voice.sampleRate,
                            reqElapsedUs = firstPcmUs,
                            firstPcmFrames = frameCount,
                        ),
                    )
                }
            }

            var segTimingInvalid = false
            var segSpanCount = 0
            var segLastSpanEnd = 0L
            var segEndEvent: LiveTimingEndEvent? = null
            fun markTimingInvalid() {
                if (!segTimingInvalid) {
                    segTimingInvalid = true
                    onLiveTimingInvalid?.invoke()
                }
            }
            // R353: Validate response timing granularity against negotiated capability; downgrade
            // honestly to coarse block highlighting on mismatch while keeping audio playing.
            if (requestLiveTiming &&
                (timingGranHeader != voice.timing.granularity || timingGranHeader == TimingGranularity.BLOCK)
            ) {
                markTimingInvalid()
            }
            val demuxStream: LiveTimedFrameDemuxInputStream? = if (requestLiveTiming) {
                LiveTimedFrameDemuxInputStream(
                    raw = input,
                    checkCancelled = cancel::check,
                    onSpanFrame = { rawJson ->
                        if (!segTimingInvalid) {
                            val ev = LiveTimingFrameParser.parseSpan(rawJson)
                            if (ev == null ||
                                ev.sampleRate != voice.sampleRate ||
                                ev.textUnits != TimingCapability.TEXT_UNITS_UTF16_PREPARED ||
                                ev.granularity != timingGranHeader ||
                                ev.utf16End > text.length ||
                                ev.startFrame < segLastSpanEnd
                            ) {
                                markTimingInvalid()
                            } else {
                                segLastSpanEnd = ev.endFrame
                                segSpanCount++
                                onLiveSpan?.invoke(ev)
                            }
                        }
                    },
                    onEndFrame = { rawJson ->
                        if (!segTimingInvalid) {
                            val ev = LiveTimingFrameParser.parseEnd(rawJson)
                            if (ev == null ||
                                segEndEvent != null ||
                                ev.sampleRate != voice.sampleRate ||
                                ev.textUnits != TimingCapability.TEXT_UNITS_UTF16_PREPARED ||
                                ev.granularity != timingGranHeader ||
                                ev.spanCount != segSpanCount ||
                                ev.speechFrames < segLastSpanEnd
                            ) {
                                markTimingInvalid()
                            } else {
                                segEndEvent = ev
                            }
                        }
                    },
                )
            } else {
                null
            }
            val streamInput: InputStream = demuxStream ?: input

            if (useOpus) {
                var decodedInAttempt = 0L
                val summary = try {
                    OggOpusLiveDecoder.decodeStream(
                        input = streamInput,
                        targetSampleRate = voice.sampleRate,
                        cancel = cancel,
                        createPacketDecoder = createOpusPacketDecoder
                            ?: { OggOpusLiveDecoder.createMediaCodecPacketDecoder(createOpusDecoder) },
                        onPcm = { chunk ->
                            reportFirstPcmIfNeeded(chunk.size)
                            decodedInAttempt += chunk.size
                            onPcm(chunk)
                        },
                    )
                } catch (e: IOException) {
                    cancel.check()
                    if (decodedInAttempt > 0L) {
                        throw ReaderApiException(ReaderApiProblem.OPUS_STREAM_INTERRUPTED)
                    }
                    throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
                }
                if (demuxStream != null) {
                    runCatching { demuxStream.drainTrailingMetadata() }.onFailure { markTimingInvalid() }
                    val endEv = segEndEvent
                    if (!segTimingInvalid) {
                        if (endEv == null ||
                            endEv.totalFrames != summary.emittedTargetFrames ||
                            (endEv.preSkip48k != null && endEv.preSkip48k != summary.preSkip48k)
                        ) {
                            markTimingInvalid()
                        } else {
                            onLiveTimingEnd?.invoke(endEv)
                        }
                    }
                }
                onTransportStats?.invoke(LiveAudioFormat.OGG_OPUS, summary.wireBytes)
                return@request
            }
            var trailing = 0
            var frames = 0L
            val buffer = ByteArray(8192)
            while (true) {
                cancel.check()
                val count = streamInput.read(buffer, trailing, buffer.size - trailing)
                cancel.check()
                if (count < 0) break
                val end = count + trailing
                val complete = end / 2
                if (complete > 0) {
                    reportFirstPcmIfNeeded(complete)
                    frames += complete
                    val pcm = FloatArray(complete) { i ->
                        val lo = buffer[i * 2].toInt() and 0xff
                        val hi = buffer[i * 2 + 1].toInt()
                        ((hi shl 8) or lo) / 32768f
                    }
                    onPcm(pcm)
                }
                trailing = end % 2
                if (trailing != 0) buffer[0] = buffer[end - 1]
            }
            val bytes = if (demuxStream == null) connection.contentLengthLong else -1L
            if (frames == 0L ||
                (demuxStream == null && ((bytes >= 0 && bytes % 2L != 0L) || (bytes < 0 && trailing != 0)))
            ) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            if (trailing != 0 ||
                (bytes >= 0 && frames * 2 != bytes) ||
                (demuxStream != null && !demuxStream.sawTimingEndFrame)
            ) {
                throw ReaderApiException(ReaderApiProblem.NETWORK)
            }
            if (demuxStream != null && !segTimingInvalid) {
                val endEv = segEndEvent
                if (endEv == null || endEv.totalFrames != frames) {
                    markTimingInvalid()
                } else {
                    onLiveTimingEnd?.invoke(endEv)
                }
            }
            onTransportStats?.invoke(LiveAudioFormat.PCM_S16LE, frames * 2)
        }
    }

    fun submit(
        job: ReaderChapterJob, cancel: ReaderRequestCancellation, maySendText: () -> Boolean,
    ) {
        request(job.path, "application/json", job.body, cancel, maySendText, method = "PUT", successCode = 202) { connection, input ->
            val data = readJobJson(connection, input)
            verifyPreparedMode(data["textMode"])
            validJob(data["id"] == job.id && matchesJob(data, job))
        }
    }

    fun chapterProgress(job: ReaderChapterJob, cancel: ReaderRequestCancellation): ReaderJobProgress =
        request(job.path, "application/json", null, cancel) { connection, input ->
            val data = readJobJson(connection, input)
            verifyPreparedMode(data["textMode"])
            validJob(matchesJob(data, job))
            val speed = data["speed"] as? BigDecimal
            // Some native v1 servers retain speed as float and then serialize its widened double.
            // Require the exact requested float, not textual equality with its shortest decimal.
            validJob(speed != null && speed >= BigDecimal("0.5") && speed <= BigDecimal("2.5") &&
                speed.toFloat() == job.speed)
            val chapters = data["chapters"] as? List<*>
            val chapter = chapters?.singleOrNull() as? Map<*, *>
            validJob((chapter?.get("id") as? BigDecimal)?.compareTo(job.chapterIndex.toBigDecimal()) == 0)
            val ready = chapter?.get("ready") as? Boolean ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            val total = data["totalBlocks"] as? BigDecimal
            val completed = runCatching { (data["completedBlocks"] as? BigDecimal)?.intValueExact() }.getOrNull()
            validJob(total?.compareTo(job.blockIds.size.toBigDecimal()) == 0 && completed != null && completed in 0..job.blockIds.size)
            val state = data["state"]
            validJob(state in setOf("queued", "rendering", "ready", "failed", "cancelled"))
            val terminal = state in setOf("ready", "failed", "cancelled")
            validJob((state == "ready") == ready && (!ready || completed == job.blockIds.size))
            val failure = ReaderJobFailure.entries.firstOrNull { it.wireValue == data["failureCode"] }
                .takeIf { state == "failed" }
            ReaderJobProgress(checkNotNull(completed), ready, terminal, failure)
        }

    fun downloadChapterArtifact(
        job: ReaderChapterJob,
        artifact: ReaderChapterArtifact,
        target: File,
        cancel: ReaderRequestCancellation,
        nanoTime: () -> Long = System::nanoTime,
    ) {
        val serverName = artifact.serverFileName(job.audioFormat)
        request(
            "${job.path}/chapters/${job.chapterIndex}/$serverName",
            "*/*",
            null,
            cancel,
            readTimeoutMillis = ARTIFACT_DOWNLOAD_SOCKET_READ_TIMEOUT_MS,
        ) { connection, input ->
            val length = connection.getHeaderField("Content-Length")?.toLongOrNull()
            val expectedHash = connection.getHeaderField("X-Holos-Content-SHA256")
            validJob(length != null && length in 1..artifact.maxBytes &&
                expectedHash != null && expectedHash.length == 64 && expectedHash.all { it in '0'..'9' || it in 'a'..'f' } &&
                connection.getHeaderField("Content-Encoding").let { it == null || it.equals("identity", ignoreCase = true) })
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            // R462: Use a progress-aware stall timeout instead of a fixed 10-minute wall-clock cap
            // so slow but steady Save Audio downloads complete past 10 minutes while stalled streams fail promptly.
            val startNs = nanoTime()
            val maxDeadline = startNs + ARTIFACT_DOWNLOAD_MAX_TOTAL_NS
            var stallDeadline = startNs + ARTIFACT_DOWNLOAD_STALL_TIMEOUT_NS
            var received = 0L
            val output = try {
                FileOutputStream(target)
            } catch (e: IOException) {
                throw ReaderLocalStorageException(e)
            }
            output.use { out ->
                while (true) {
                    cancel.check()
                    val nowBefore = nanoTime()
                    if (nowBefore - stallDeadline >= 0L || nowBefore - maxDeadline >= 0L) {
                        throw ReaderApiException(ReaderApiProblem.NETWORK)
                    }
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) {
                        val nowAfter = nanoTime()
                        if (nowAfter - stallDeadline >= 0L || nowAfter - maxDeadline >= 0L) {
                            throw ReaderApiException(ReaderApiProblem.NETWORK)
                        }
                        stallDeadline = nowAfter + ARTIFACT_DOWNLOAD_STALL_TIMEOUT_NS
                        received += count
                        validJob(received <= checkNotNull(length))
                        try {
                            out.write(buffer, 0, count)
                        } catch (e: IOException) {
                            throw ReaderLocalStorageException(e)
                        }
                        digest.update(buffer, 0, count)
                    }
                }
                if (received != length) throw ReaderApiException(ReaderApiProblem.NETWORK)
                validJob(digest.digest().readerHex() == expectedHash)
                cancel.check()
                try {
                    out.fd.sync()
                } catch (e: IOException) {
                    throw ReaderLocalStorageException(e)
                }
            }
        }
    }

    /**
     * Downloads the optional `chapter.wav.timing.v1.json` sidecar for a completed chapter.
     * Returns `true` when the sidecar was fetched and its length and SHA-256 matched, or `false`
     * when the server returned 404 (backward-compatible fallback for older servers).
     */
    fun downloadOptionalTimingSidecar(
        job: ReaderChapterJob,
        sidecarName: String,
        target: File,
        cancel: ReaderRequestCancellation,
    ): Boolean {
        val maxBytes = 2L * 1024L * 1024L
        return request(
            "${job.path}/chapters/${job.chapterIndex}/$sidecarName",
            "application/json",
            null,
            cancel,
            allowMissing = true,
        ) { connection, input ->
            if (connection.responseCode == 404) return@request false
            val length = connection.getHeaderField("Content-Length")?.toLongOrNull()
            val expectedHash = connection.getHeaderField("X-Holos-Content-SHA256")
            validJob(length != null && length in 1..maxBytes &&
                expectedHash != null && expectedHash.length == 64 && expectedHash.all { it in '0'..'9' || it in 'a'..'f' } &&
                connection.getHeaderField("Content-Encoding").let { it == null || it.equals("identity", ignoreCase = true) })
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var received = 0L
            FileOutputStream(target).use { output ->
                while (true) {
                    cancel.check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    validJob(received <= checkNotNull(length))
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                }
                if (received != length) throw ReaderApiException(ReaderApiProblem.NETWORK)
                validJob(digest.digest().readerHex() == expectedHash)
                cancel.check()
                output.fd.sync()
            }
            true
        }
    }

    fun release(job: ReaderChapterJob) {
        request(
            job.path, "application/json", null, ReaderRequestCancellation(),
            method = "DELETE", successCode = 202,
        ) { _, _ -> Unit }
    }

    private fun readJobJson(connection: HttpURLConnection, input: InputStream): Map<String, Any?> {
        validJob(connection.hasMime("application/json"))
        try {
            val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            return BoundedJson(utf8.decode(ByteBuffer.wrap(input.readLimited(64 * 1024))).toString()).read()
        } catch (_: IllegalArgumentException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        }
    }

    private fun matchesJob(data: Map<String, Any?>, job: ReaderChapterJob): Boolean =
        data["requestSha256"] == job.requestSha256 && data["recipe"] == job.recipe &&
            data["emotionPacingRecipe"] == job.emotionPacing?.recipe &&
            (if (job.audioFormat == LiveAudioFormat.OGG_OPUS) {
                data["audioFormat"] == LiveAudioFormat.OGG_OPUS.wireName
            } else {
                data["audioFormat"] == null || data["audioFormat"] == LiveAudioFormat.PCM_S16LE.wireName
            }) &&
            (job.voicePlanSha256 == null || data["voicePlanSha256"] == job.voicePlanSha256 &&
                (data["adaptiveVoiceVersion"] as? BigDecimal)?.compareTo(READER_ADAPTIVE_VOICE_VERSION.toBigDecimal()) == 0) &&
            (job.flashSr == null || data["audioAddons"] == listOf(READER_FLASH_SR) &&
                (data["audioAddonVersion"] as? BigDecimal)?.compareTo(READER_AUDIO_ADDON_VERSION.toBigDecimal()) == 0 &&
                (data["sampleRate"] as? BigDecimal)?.compareTo(READER_FLASH_SR_RATE.toBigDecimal()) == 0) &&
            (if (job.narrationControlsPlanSha256 != null) {
                (data["narrationControlsVersion"] as? BigDecimal)?.compareTo(READER_NARRATION_CONTROLS_VERSION.toBigDecimal()) == 0 &&
                    data["narrationControlsRecipe"] == job.narrationControlsRecipe &&
                    data["narrationControlsPlanSha256"] == job.narrationControlsPlanSha256 &&
                    data["narrationControlsSource"] == READER_NARRATION_CONTROLS_SOURCE
            } else {
                data["narrationControlsVersion"] == null &&
                    data["narrationControlsRecipe"] == null &&
                    data["narrationControlsPlanSha256"] == null
            })

    private fun validJob(valid: Boolean) {
        if (!valid) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
    }

    private fun verifyPreparedMode(mode: Any?) {
        if (mode != READER_PREPARED_TEXT_MODE) throw ReaderApiException(ReaderApiProblem.PREPARED_UNAVAILABLE)
    }

    fun enrollVoice(
        key: String,
        wav: ByteArray,
        capability: ReaderVoiceEnrollment,
        cancel: ReaderRequestCancellation,
        maySendSample: () -> Boolean,
        progress: (Int, Int) -> Unit,
    ): String {
        require(!origin.isPrivateLanHttp && token != null)
        require(key.length == 32 && key.all { it in '0'..'9' || it in 'a'..'f' })
        require(wav.size in 44..capability.maxBytes)
        return request("/v1/voice-enrollments/$key", "application/json", wav, cancel, maySendSample,
            method = "PUT", contentType = "audio/wav", readTimeoutMillis = 60_000, uploadProgress = progress) { connection, input ->
            val receipt = readJobJson(connection, input)
            val id = receipt["id"] as? String
            validJob(id != null && isPrivateServerVoice(id) && receipt["model"] == "holos-tts")
            requireNotNull(id)
        }
    }

    fun deletePrivateVoice(id: String, cancel: ReaderRequestCancellation) {
        require(!origin.isPrivateLanHttp && token != null && isPrivateServerVoice(id))
        request("/v1/private-voices/$id", "application/json", null, cancel, method = "DELETE") { connection, input ->
            validJob(readJobJson(connection, input)["deleted"] == true)
        }
    }

    fun syncStatus(
        cancel: ReaderRequestCancellation = ReaderRequestCancellation(),
        maySync: () -> Boolean,
    ): SyncStatusResponse {
        return request("/v1/sync/status", "application/json", null, cancel, method = "GET", maySendRequest = maySync) { connection, input ->
            if (connection.contentLengthLong > 64 * 1024 || !connection.hasMime("application/json")) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            SyncWireCodec.parseStatusResponse(input.readLimited(64 * 1024).toString(Charsets.UTF_8))
        }
    }

    fun pushSyncEvents(
        bodyJson: String,
        cancel: ReaderRequestCancellation = ReaderRequestCancellation(),
        maySync: () -> Boolean,
    ): SyncPushResponse {
        if (!maySync()) throw SyncDestinationChanged()
        val payload = bodyJson.toByteArray(Charsets.UTF_8)
        // R372: Bound push receipts at 4 MiB so batches of up to 64 large (32 KiB) conflict snapshots succeed
        // while genuinely over-budget or abusive responses are still rejected.
        val maxReceiptBytes = 4 * 1024 * 1024
        return request("/v1/sync/events", "application/json", payload, cancel, method = "POST", maySendRequest = maySync) { connection, input ->
            if (connection.contentLengthLong > maxReceiptBytes || !connection.hasMime("application/json")) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            SyncWireCodec.parsePushResponse(input.readLimited(maxReceiptBytes).toString(Charsets.UTF_8))
        }
    }

    fun pullSyncEvents(
        sinceSeq: Long,
        limit: Int = 100,
        cancel: ReaderRequestCancellation = ReaderRequestCancellation(),
        maySync: () -> Boolean,
    ): SyncPullResponse {
        val safeSince = sinceSeq.coerceAtLeast(0L)
        val safeLimit = limit.coerceIn(1, 256)
        return request("/v1/sync/events?since=$safeSince&limit=$safeLimit", "application/json", null, cancel, method = "GET", maySendRequest = maySync) { connection, input ->
            if (connection.contentLengthLong > 512 * 1024 || !connection.hasMime("application/json")) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            SyncWireCodec.parsePullResponse(input.readLimited(512 * 1024).toString(Charsets.UTF_8))
        }
    }

    internal fun <T> request(
        path: String,
        accept: String,
        body: ByteArray?,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean = { false },
        method: String = if (body == null) "GET" else "POST",
        successCode: Int = 200,
        allowMissing: Boolean = false,
        readTimeoutMillis: Int? = null,
        contentType: String = "application/json; charset=utf-8",
        uploadProgress: ((Int, Int) -> Unit)? = null,
        traceId: String? = null,
        maySendRequest: (() -> Boolean)? = null,
        read: (HttpURLConnection, InputStream) -> T,
    ): T {
        fun checkSendAllowed() {
            if (maySendRequest != null) {
                if (!maySendRequest()) throw SyncDestinationChanged()
            } else {
                check(body == null || maySendText()) { "Remote narration consent is required" }
            }
        }

        try {
            cancel.check()
            checkSendAllowed()
            val requestUrl = origin.uri.resolve(path)
            require(path.startsWith('/') && !path.startsWith("//") &&
                requestUrl.scheme == origin.uri.scheme && requestUrl.rawAuthority == origin.uri.rawAuthority)
            val connection = if (origin.isPrivateLanHttp) {
                val openSocket: (InetAddress) -> Socket = lanSocketFactory ?: { address ->
                    val ctx = requireNotNull(context) { "LAN transport requires an Android context" }
                    androidDirectLanSocket(ctx, address)
                }
                LanReaderHttpConnection(requestUrl, openSocket)
            } else {
                connect(requestUrl)
            }
            try {
                cancel.attach(connection)
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = readTimeoutMillis ?: if (path == "/v1/synthesize") 130_000 else 12_000
                connection.useCaches = false
                connection.requestMethod = method
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (path == "/v1/capabilities") {
                    connection.setRequestProperty("X-Holos-Voice-Catalog", "mixed-pcm-v1")
                    if (!origin.isPrivateLanHttp && token != null) connection.setRequestProperty("X-Holos-Voice-Enrollment", "1")
                }
                sanitizeTraceId(traceId)?.let { connection.setRequestProperty(HEADER_HOLOS_TRACE_ID, it) }
                token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                cancel.check()
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", contentType)
                    connection.setFixedLengthStreamingMode(body.size)
                    checkSendAllowed()
                    connection.outputStream.use {
                        cancel.check()
                        checkSendAllowed()
                        if (uploadProgress == null) it.write(body) else {
                            var sent = 0
                            while (sent < body.size) {
                                cancel.check()
                                check(maySendText()) { "Voice sample consent is no longer current" }
                                val count = minOf(16 * 1024, body.size - sent)
                                it.write(body, sent, count)
                                sent += count
                                uploadProgress(sent, body.size)
                            }
                        }
                    }
                }
                if (maySendRequest?.invoke() == false) throw SyncDestinationChanged()
                val status = connection.responseCode
                when (status) {
                    successCode -> Unit
                    404 -> if (allowMissing) return read(connection, java.io.ByteArrayInputStream(byteArrayOf()))
                        else throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE, status)
                    in 300..399 -> throw ReaderApiException(ReaderApiProblem.REDIRECT, status)
                    401, 403 -> throw ReaderApiException(ReaderApiProblem.AUTHENTICATION, status)
                    400 -> {
                        val problem = when (connection.readJsonErrorCode(cancel)) {
                            "unsupported_narration_controls_version",
                            "unsupported_narration_control",
                            -> ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE
                            "invalid_narration_control" -> ReaderApiProblem.NARRATION_CONTROLS_INVALID
                            else -> ReaderApiProblem.SERVER
                        }
                        throw ReaderApiException(problem, status)
                    }
                    405 -> throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE, status)
                    409 -> {
                        val code = connection.readJsonErrorCode(cancel)
                        throw ReaderApiException(ReaderApiProblem.SERVER, status, errorCode = code)
                    }
                    412 -> throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED, status)
                    422 -> {
                        val code = connection.readJsonErrorCode(cancel)
                        val problem = when (code) {
                            "contextual_stress_unavailable" -> ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE
                            "contextual_invalid_projection" -> ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED
                            "emotion_unavailable" -> ReaderApiProblem.EMOTION_UNAVAILABLE
                            "adaptive_voice_unavailable" -> ReaderApiProblem.ADAPTIVE_UNAVAILABLE
                            "private_voice_unavailable" -> ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE
                            "audio_addon_unavailable" -> ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE
                            "no_speech" -> ReaderApiProblem.NO_SPEECH
                            "unsupported_audio_format" -> ReaderApiProblem.INCOMPATIBLE
                            else -> ReaderApiProblem.SERVER
                        }
                        throw ReaderApiException(problem, status, errorCode = code)
                    }
                    503 -> {
                        val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                        val code = connection.readJsonErrorCode(cancel)
                        val problem = if (code == "job_spool_unavailable") {
                            ReaderApiProblem.JOB_SPOOL_UNAVAILABLE
                        } else {
                            ReaderApiProblem.BUSY
                        }
                        throw ReaderApiException(problem, status, retryAfterSeconds = retryAfter, errorCode = code)
                    }
                    507 -> {
                        if (token != null && method == "POST" && path == "/v1/sync/events" &&
                            connection.readJsonErrorCode(cancel) == "sync_storage_full"
                        ) {
                            throw ReaderApiException(ReaderApiProblem.SYNC_STORAGE_FULL, status, errorCode = "sync_storage_full")
                        }
                        throw ReaderApiException(ReaderApiProblem.SERVER, status)
                    }
                    else -> throw ReaderApiException(ReaderApiProblem.SERVER, status)
                }
                cancel.check()
                return connection.inputStream.use { read(connection, it) }
            } finally {
                if (cancel.detach(connection)) connection.disconnect()
            }
        } catch (error: SyncDestinationChanged) {
            throw error
        } catch (error: ReaderApiException) {
            throw error
        } catch (error: ReaderLocalStorageException) {
            throw error
        } catch (error: InterruptedIOException) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        } catch (_: SSLException) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.TLS)
        } catch (_: IOException) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        }
    }

    private fun HttpURLConnection.hasMime(type: String): Boolean =
        getHeaderField("Content-Type")?.substringBefore(';')?.trim().equals(type, ignoreCase = true)

    private fun HttpURLConnection.readJsonErrorCode(cancel: ReaderRequestCancellation): String? {
        val maxBytes = 1024
        if (!hasMime("application/json")) return null
        val length = contentLengthLong
        if (length > maxBytes) return null
        return try {
            errorStream?.use {
                val bytes = it.readLimited(maxBytes)
                if (length >= 0 && length != bytes.size.toLong()) return null
                BoundedJson(bytes.decodeToString(throwOnInvalidSequence = true)).read()["error"] as? String
            }
        } catch (_: IOException) {
            cancel.check()
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun readCapabilities(bytes: ByteArray): ReaderCapabilities {
        try {
            val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            val data = BoundedJson(utf8.decode(ByteBuffer.wrap(bytes)).toString(), maxValues = MAX_CAPABILITIES_JSON_VALUES).read()
            require(data.int("apiVersion", 1..1) == 1)
            val offline = if (data["offline"] == null) {
                require(data.containsKey("offline"))
                null
            } else {
                val descriptor = data.obj("offline")
                ReaderOfflineVoice(
                    descriptor.voice("offline"), descriptor.int("cacheVersion", 2..2), descriptor.int("pauseMs", 260..260),
                    descriptor.int("maxRequestBytes", 1..2 * 1024 * 1024), descriptor.int("maxChapters", 1..256),
                    descriptor.int("maxBlocksPerChapter", 1..1024), descriptor.int("maxSegmentsPerBlock", 1..16),
                )
            }
            val live = data.obj("live").voice("live")
            val adaptive = listOf("preparedVoiceCatalog", "adaptiveVoices").firstNotNullOfOrNull { key ->
                data[key]?.let { runCatching { readAdaptiveCatalog(data.obj(key)) }.getOrNull() }
            }
            // R388: Allow live-only FlashSR discovery even when Save Audio (offline) is disabled.
            val hasMatchingOffline = offline != null && offline.voice.voice == live.voice && offline.voice.acceptsPreparedText
            val flash = data["audioAddons"]?.takeIf { live.acceptsPreparedText }
                ?.let { runCatching { readFlashProfile(data.obj("audioAddons"), live.voice, hasMatchingOffline) }.getOrNull() }
            val combined = if (adaptive != null && live.acceptsPreparedText) {
                runCatching {
                    val addons = data.obj("adaptiveVoices")["audioAddons"] as? List<*> ?: return@runCatching null
                    require(addons.size <= 32)
                    val entry = addons.filterIsInstance<Map<*, *>>().filter { it["addons"] == listOf(READER_FLASH_SR) }.singleOrNull()
                        ?: return@runCatching null
                    readAdaptiveCatalog(entry, nested = true).also { catalog ->
                        require(catalog.live.keys.all { it in adaptive.live } && catalog.offline.keys.all { it in adaptive.offline })
                        require((catalog.live.values + catalog.offline.values).all { it.sampleRate == READER_FLASH_SR_RATE })
                    }
                }.getOrNull()
            } else null
            val paragraph = if (!origin.isPrivateLanHttp && token != null &&
                offline?.voice?.acceptsPreparedText == true && live.acceptsPreparedText) runCatching {
                val descriptor = data.obj("emotionPacing")
                require(descriptor.int("version", 1..1) == 1 && descriptor["scope"] == "paragraph" &&
                    descriptor["textMode"] == READER_PREPARED_TEXT_MODE && descriptor["precision"] == "int8" &&
                    descriptor["recipe"] == READER_PARAGRAPH_PACING_RECIPE)
                ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap())
            }.getOrNull() else null
            val legacyEmotion = if (!origin.isPrivateLanHttp && token != null && offline != null &&
                live.acceptsPreparedText && offline.voice.acceptsPreparedText &&
                live.sampleRate == EMOTION_LAB_RATE && offline.voice.sampleRate == EMOTION_LAB_RATE &&
                live.voice == offline.voice.voice && live.backend == "ort-cpu" && offline.voice.backend == "ort-cpu"
            ) {
                val descriptor = runCatching { data.obj("emotionPreparedBlock") }.getOrNull()
                if (descriptor != null) {
                    listOf(ReaderEmotionProfile.operatorLocalV2, ReaderEmotionProfile.research).firstNotNullOfOrNull { candidate ->
                        runCatching {
                            candidate.confirm(descriptor, ordinary = true)
                            candidate.takeIf {
                                it.voices[live.voice] == live.recipe &&
                                    it.offlineVoices[offline.voice.voice] == offline.voice.recipe
                            }
                        }.getOrNull()
                    }
                } else null
            } else null
            val stress = if (!origin.isPrivateLanHttp &&
                token != null && offline?.voice?.acceptsPreparedText == true && live.acceptsPreparedText
            ) runCatching {
                val fields = data.obj("contextualStressPrepared")
                require(fields.keys == setOf("version", "profile", "textMode", "recipe"))
                require(fields.int("version", 1..1) == 1 && fields["textMode"] == READER_PREPARED_TEXT_MODE)
                ReaderContextualStressProfile(fields.text("profile"), fields.text("recipe"))
            }.getOrNull() else null
            fun mixed(key: String): ReaderAdaptiveCatalog? = runCatching {
                val native = requireNotNull(adaptive)
                readAdaptiveCatalog(data.obj(key)).takeIf { catalog ->
                    catalog.live.keys == native.live.keys && catalog.offline.keys == native.offline.keys &&
                        (catalog.live.values + catalog.offline.values).all { it.sampleRate == READER_FLASH_SR_RATE }
                }
            }.getOrNull()
            val enrollment = if (!origin.isPrivateLanHttp && token != null && adaptive != null && offline != null) runCatching {
                val fields = data.obj("voiceEnrollment")
                val ownerScope = fields["ownerScope"]
                val validOwnerScope = ownerScope == "deployment-owner-v1" ||
                    (ownerScope == "multi-owner-v1" && fields.text("ownerId").isNotEmpty())
                require(fields.int("version", 1..1) == 1 &&
                    validOwnerScope && fields["mediaType"] == "audio/wav" &&
                    fields["encoding"] == "pcm_s16le" && fields.int("channels", 1..1) == 1 &&
                    (fields["operations"] as? List<*>)?.toSet() == setOf("enroll", "list", "delete"))
                ReaderVoiceEnrollment(fields.int("maxBytes", 44..(16 * 1024 * 1024)),
                    fields.int("minSeconds", 1..60), fields.int("maxSeconds", 1..60),
                    fields.int("minSampleRate", 8000..192000), fields.int("maxSampleRate", 8000..192000))
            }.getOrNull() else null
            val syncCap = runCatching {
                val fields = data.obj("sync")
                val version = fields.int("version", 1..1)
                val endpoint = fields.text("endpoint")
                val ownerScope = fields.text("ownerScope")
                val ownerId = (fields["ownerId"] as? String)?.trim()?.takeIf { it.isNotEmpty() && '|' !in it }
                if (ownerScope == "multi-owner-v1") require(ownerId != null)
                val maxEvents = fields.int("maxEventsPerBatch", 1..256)
                val maxBytes = fields.int("maxRequestBytes", 1024..(4 * 1024 * 1024))
                ReaderSyncCapability(version, endpoint, ownerScope, maxEvents, maxBytes, ownerId)
            }.getOrNull()
            return ReaderCapabilities(data.int("maxTextCodePoints", 1..2000), live, offline, adaptive, flash?.first,
                combined, paragraph ?: legacyEmotion, stress, mixed("mixedVoiceCatalog"), mixed("mixedFlashVoiceCatalog"), enrollment,
                flashSrLiveVoice = flash?.second, flashSrOfflineVoice = flash?.third, sync = syncCap)
        } catch (_: IllegalArgumentException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        } catch (_: ArithmeticException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        }
    }

    private fun Map<*, *>.voice(expectedOperation: String? = null): ReaderVoice {
        require(int("channels", 1..1) == 1 && text("format") == "pcm_s16le")
        val mode = (this["textModes"] as? List<*>)?.contains(READER_PREPARED_TEXT_MODE) == true
        val sampleRate = int("sampleRate", 8_000..96_000)
        val formats = (this["audioFormats"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        val hasOpus = "ogg_opus" in formats && (sampleRate == 24000 || sampleRate == 48000)
        val opusProfile = (this["opusProfile"] as? Map<*, *>)?.let { p ->
            runCatching {
                ReaderOpusProfile(
                    codec = p.text("codec"),
                    container = p.text("container"),
                    channels = p.int("channels", 1..1),
                    inputSampleRate = p.int("inputSampleRate", 8_000..96_000),
                    outputSampleRate = p.int("outputSampleRate", 48_000..48_000),
                    bitrateBps = p.int("bitrateBps", 6_000..512_000),
                    frameDurationMs = p.int("frameDurationMs", 5..60),
                    timeline = p.text("timeline"),
                )
            }.getOrNull()
        }
        val timing = TimingCapability.fromMap(this["timing"] as? Map<*, *>)
        val narrationControls = ReaderNarrationControlsCapability.fromMap(
            this["narrationControls"] as? Map<*, *>,
            expectedOperation = expectedOperation,
        )
        val recipePrecondition = this["recipePrecondition"] == true
        return ReaderVoice(
            text("voice"), text("recipe"), text("backend"), sampleRate, mode,
            this["model"]?.let { text("model") }, hasOpus, opusProfile, timing, narrationControls,
            recipePrecondition,
        )
    }

    private fun defaultNetworkCost(ctx: Context?): NetworkCost {
        ReaderNetworkCostProvider.override?.let { return it() }
        val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkCost.UNKNOWN
        return runCatching {
            val active = cm.activeNetwork ?: return@runCatching NetworkCost.UNKNOWN
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching NetworkCost.UNKNOWN
            if (cm.isActiveNetworkMetered ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            ) {
                NetworkCost.METERED
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                NetworkCost.UNMETERED_WIFI
            } else {
                NetworkCost.UNKNOWN
            }
        }.getOrDefault(NetworkCost.UNKNOWN)
    }

    private fun readAdaptiveCatalog(value: Map<*, *>, nested: Boolean = false): ReaderAdaptiveCatalog {
        if (!nested) require(value.int("version", 1..1) == READER_ADAPTIVE_VOICE_VERSION)
        fun voices(key: String): Map<String, ReaderVoice> {
            val entries = value[key] as? List<*> ?: throw IllegalArgumentException()
            require(entries.size <= READER_MAX_CATALOG_VOICES)
            val parsed = entries.map {
                val descriptor = it as? Map<*, *> ?: throw IllegalArgumentException()
                descriptor.text("model")
                descriptor.voice(key).also { result -> require(result.acceptsPreparedText) }
            }
            return parsed.associateBy(ReaderVoice::voice).also { require(it.size == parsed.size) }
        }
        val live = voices("live")
        val offline = voices("offline")
        require(live.isNotEmpty())
        val recipe = value["offlineRecipe"]?.let { value.text("offlineRecipe") }
        require(offline.isEmpty() == (recipe == null))
        return ReaderAdaptiveCatalog(live, offline, recipe)
    }

    private fun readFlashProfile(
        value: Map<*, *>,
        primary: String,
        allowOffline: Boolean = true,
    ): Triple<ReaderFlashSrProfile, ReaderVoice, ReaderVoice?>? {
        require(value.int("version", 1..1) == READER_AUDIO_ADDON_VERSION)
        fun find(key: String): ReaderVoice? {
            val array = value[key] as? List<*> ?: return null
            require(array.size <= 32)
            return array.mapNotNull { item ->
                val entry = item as? Map<*, *> ?: return@mapNotNull null
                if (entry["addons"] != listOf(READER_FLASH_SR) || entry["voice"] != primary) return@mapNotNull null
                entry.text("model")
                entry.voice(key).takeIf { it.sampleRate == READER_FLASH_SR_RATE && it.acceptsPreparedText }
            }.singleOrNull()
        }
        val live = find("live") ?: return null
        val offline = if (allowOffline) find("offline") else null
        val offlineRecipe = offline?.recipe ?: READER_LIVE_ONLY_OFFLINE_RECIPE
        return Triple(ReaderFlashSrProfile(primary, live.recipe, offlineRecipe), live, offline)
    }

    private fun Map<*, *>.obj(key: String): Map<*, *> =
        this[key] as? Map<*, *> ?: throw IllegalArgumentException()

    private fun Map<*, *>.int(key: String, range: IntRange): Int =
        ((this[key] as? BigDecimal)?.intValueExact() ?: throw IllegalArgumentException()).also { require(it in range) }

    private fun Map<*, *>.text(key: String): String =
        (this[key] as? String ?: throw IllegalArgumentException()).also {
            require(it.length in 1..256 && it.all { char -> char in '!'..'~' })
        }

    private fun InputStream.readLimited(maxBytes: Int): ByteArray {
        val deadline = System.nanoTime() + 12_000_000_000L
        val buffer = ByteArray(4096)
        val out = ByteArrayOutputStream()
        while (true) {
            if (Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0) throw InterruptedIOException()
            val size = read(buffer)
            if (size < 0) return out.toByteArray()
            if (out.size() + size > maxBytes) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            out.write(buffer, 0, size)
        }
    }
}

internal class ReaderRequestCancellation(private val ended: () -> Boolean = { false }) {
    private val active = AtomicReference<HttpURLConnection?>()

    fun check() {
        if (ended() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    fun attach(connection: HttpURLConnection) {
        check(active.compareAndSet(null, connection))
        check()
    }

    fun detach(connection: HttpURLConnection): Boolean = active.compareAndSet(connection, null)

    /** Stop/seek may run on the UI thread, so transport teardown runs off it. */
    fun disconnect() {
        val connection = active.getAndSet(null) ?: return
        Thread({ runCatching { connection.disconnect() } }, "ReaderRemoteDisconnect").apply {
            isDaemon = true
            start()
        }
    }
}

internal fun readerJsonQuote(text: String): String = buildString {
    append('"')
    for (char in text) when (char) {
        '"', '\\' -> append('\\').append(char)
        in '\u0000'..'\u001f' -> append("\\u").append(char.code.toString(16).padStart(4, '0'))
        else -> append(char)
    }
    append('"')
}
