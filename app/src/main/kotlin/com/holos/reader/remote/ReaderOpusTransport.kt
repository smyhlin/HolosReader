package com.holos.reader.remote

/**
 * Ogg Opus live transport contract, three-way streaming-quality policy, network-cost model,
 * and RFC 7845 demux/timeline helpers (#152).
 */
internal data class ReaderOpusProfile(
    val codec: String = "opus",
    val container: String = "ogg",
    val channels: Int = 1,
    val inputSampleRate: Int = 24000,
    val outputSampleRate: Int = 48000,
    val bitrateBps: Int = 32000,
    val frameDurationMs: Int = 20,
    val timeline: String = "presentation_frames_after_preskip_excluding_end_padding",
)

enum class LiveAudioFormat(val wireName: String) {
    PCM_S16LE("pcm_s16le"),
    OGG_OPUS("ogg_opus"),
}

enum class NetworkCost {
    UNMETERED_WIFI,
    METERED,
    UNKNOWN,
}

/**
 * Process-scoped override used only by instrumented tests to deterministically exercise
 * metered, unmetered Wi-Fi, unknown cost, and mid-playback network transitions.
 */
internal object ReaderNetworkCostProvider {
    @Volatile
    var override: (() -> NetworkCost)? = null
}

enum class LiveTransportPolicy {
    AUTOMATIC,
    DATA_SAVER,
    HIGH_QUALITY;

    fun label(en: Boolean): String = when (this) {
        AUTOMATIC -> if (en) "Automatic" else "Автоматично"
        DATA_SAVER -> if (en) "Data saver" else "Економія трафіку"
        HIGH_QUALITY -> if (en) "High quality" else "Висока якість"
    }

    fun summary(en: Boolean): String = when (this) {
        AUTOMATIC -> if (en) {
            "Economical Ogg Opus on metered or unknown networks; higher quality on unmetered Wi-Fi (falls back to PCM16 if Opus is unavailable)."
        } else {
            "Економний Ogg Opus у лімітованій або невідомій мережі; вища якість у безлімітному Wi-Fi (резервний PCM16, якщо Opus недоступний)."
        }
        DATA_SAVER -> if (en) {
            "Forces economical Ogg Opus even on Wi-Fi. Asks for explicit consent before falling back to uncompressed PCM16 on metered networks."
        } else {
            "Примусово використовує економний Ogg Opus навіть у Wi-Fi. Запитує явну згоду перед переходом на нестиснений PCM16 у лімітованій мережі."
        }
        HIGH_QUALITY -> if (en) {
            "Requests the best supported lossless PCM16 profile on all networks, including mobile data."
        } else {
            "Запитує найкращий підтримуваний профіль без втрат (PCM16) у всіх мережах, зокрема в мобільній."
        }
    }

    companion object {
        /**
         * Parses a persisted `live_transport_policy` value and reports whether an in-place
         * migration from a legacy value is required.
         *
         * Legacy mapping:
         * - `PREFER_OPUS_FALLBACK_PCM` -> `AUTOMATIC` (migrated = true)
         * - `FORCE_OPUS_DATA_SAVER` -> `DATA_SAVER` (migrated = true)
         * - `PCM_ONLY` -> `HIGH_QUALITY` (migrated = true)
         *
         * Missing (`null`) or unknown/corrupt values resolve safely to `AUTOMATIC` (`migrated = false`).
         */
        fun fromPersisted(raw: String?): Pair<LiveTransportPolicy, Boolean> = when (raw) {
            "AUTOMATIC" -> AUTOMATIC to false
            "DATA_SAVER" -> DATA_SAVER to false
            "HIGH_QUALITY" -> HIGH_QUALITY to false
            "PREFER_OPUS_FALLBACK_PCM" -> AUTOMATIC to true
            "FORCE_OPUS_DATA_SAVER" -> DATA_SAVER to true
            "PCM_ONLY" -> HIGH_QUALITY to true
            else -> AUTOMATIC to false
        }
    }
}

data class EffectiveLiveTransport(
    val format: LiveAudioFormat,
    val sampleRate: Int,
    val bitrateBps: Int? = null,
    val policy: LiveTransportPolicy,
    val networkCost: NetworkCost,
    val fellBackToPcm: Boolean,
    val userApprovedMeteredFallback: Boolean = false,
) {
    fun shortLabel(en: Boolean): String {
        val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else "$sampleRate Hz"
        return when (format) {
            LiveAudioFormat.OGG_OPUS -> {
                val kbps = bitrateBps?.let { "${it / 1000} kbps · " }.orEmpty()
                "Ogg Opus · $kbps$khz"
            }
            LiveAudioFormat.PCM_S16LE -> {
                val base = "PCM16 · $khz"
                when {
                    userApprovedMeteredFallback -> if (en) "$base (metered fallback)" else "$base (резерв, лімітована)"
                    fellBackToPcm -> if (en) "$base (fallback)" else "$base (резерв)"
                    else -> base
                }
            }
        }
    }
}

internal sealed class LiveFormatDecision {
    data class Selected(
        val format: LiveAudioFormat,
        val fellBackToPcm: Boolean,
        val userApprovedMeteredFallback: Boolean = false,
    ) : LiveFormatDecision()

    data class Blocked(val reason: String) : LiveFormatDecision()
}

internal object ReaderOpusNegotiator {
    fun chooseLiveFormat(
        policy: LiveTransportPolicy,
        serverSupportsOpus: Boolean,
        deviceHasOpusDecoder: Boolean,
        networkCost: NetworkCost,
        allowMeteredPcmFallback: Boolean = false,
    ): LiveFormatDecision {
        val opusUsable = serverSupportsOpus && deviceHasOpusDecoder
        return when (policy) {
            LiveTransportPolicy.HIGH_QUALITY ->
                LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = false)
            LiveTransportPolicy.AUTOMATIC -> when (networkCost) {
                NetworkCost.UNMETERED_WIFI ->
                    LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = false)
                NetworkCost.METERED, NetworkCost.UNKNOWN ->
                    if (opusUsable) LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false)
                    else LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true)
            }
            LiveTransportPolicy.DATA_SAVER -> when {
                opusUsable -> LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false)
                networkCost == NetworkCost.UNMETERED_WIFI ->
                    LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true)
                allowMeteredPcmFallback ->
                    LiveFormatDecision.Selected(
                        LiveAudioFormat.PCM_S16LE,
                        fellBackToPcm = true,
                        userApprovedMeteredFallback = true,
                    )
                else -> LiveFormatDecision.Blocked("data_saver_blocks_pcm_fallback_on_metered_network")
            }
        }
    }

    fun chooseLiveFormat(
        policy: LiveTransportPolicy,
        serverSupportsOpus: Boolean,
        deviceHasOpusDecoder: Boolean,
        isMeteredNetwork: Boolean,
        allowMeteredPcmFallback: Boolean = false,
    ): LiveFormatDecision = chooseLiveFormat(
        policy = policy,
        serverSupportsOpus = serverSupportsOpus,
        deviceHasOpusDecoder = deviceHasOpusDecoder,
        networkCost = if (isMeteredNetwork) NetworkCost.METERED else NetworkCost.UNMETERED_WIFI,
        allowMeteredPcmFallback = allowMeteredPcmFallback,
    )
}

internal data class OpusHeadInfo(
    val version: Int,
    val channels: Int,
    val preSkip48k: Int,
    val inputSampleRate: Int,
)

internal object OggOpusHeaderParser {
    fun parseOpusHead(packet: ByteArray): OpusHeadInfo? {
        if (packet.size < 19) return null
        val magic = String(packet, 0, 8, Charsets.US_ASCII)
        if (magic != "OpusHead") return null
        val version = packet[8].toInt() and 0xFF
        val channels = packet[9].toInt() and 0xFF
        val preSkip = (packet[10].toInt() and 0xFF) or ((packet[11].toInt() and 0xFF) shl 8)
        val rate = (packet[12].toInt() and 0xFF) or
            ((packet[13].toInt() and 0xFF) shl 8) or
            ((packet[14].toInt() and 0xFF) shl 16) or
            ((packet[15].toInt() and 0xFF) shl 24)
        if (version != 1 || channels !in 1..2) return null
        return OpusHeadInfo(version, channels, preSkip, rate)
    }

    /** Computes exact 48 kHz presentation frame count excluding pre-skip and end padding. */
    fun presentationFrames48k(finalGranulePos: Long, preSkip48k: Int): Long =
        (finalGranulePos - preSkip48k.toLong()).coerceAtLeast(0L)
}
