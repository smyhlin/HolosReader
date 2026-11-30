package com.holos.reader.remote

/**
 * Ogg Opus live transport contract, negotiation policy, and RFC 7845 demux/timeline helpers (#152).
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

internal enum class LiveAudioFormat(val wireName: String) {
    PCM_S16LE("pcm_s16le"),
    OGG_OPUS("ogg_opus"),
}

internal enum class LiveTransportPolicy {
    PCM_ONLY,
    PREFER_OPUS_FALLBACK_PCM,
    FORCE_OPUS_DATA_SAVER,
}

internal sealed class LiveFormatDecision {
    data class Selected(val format: LiveAudioFormat, val fellBackToPcm: Boolean) : LiveFormatDecision()
    data class Blocked(val reason: String) : LiveFormatDecision()
}

internal object ReaderOpusNegotiator {
    fun chooseLiveFormat(
        policy: LiveTransportPolicy,
        serverSupportsOpus: Boolean,
        deviceHasOpusDecoder: Boolean,
        isMeteredNetwork: Boolean,
    ): LiveFormatDecision {
        val opusUsable = serverSupportsOpus && deviceHasOpusDecoder
        return when (policy) {
            LiveTransportPolicy.PCM_ONLY -> LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = false)
            LiveTransportPolicy.PREFER_OPUS_FALLBACK_PCM -> {
                if (opusUsable) LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false)
                else LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true)
            }
            LiveTransportPolicy.FORCE_OPUS_DATA_SAVER -> {
                if (opusUsable) LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false)
                else if (isMeteredNetwork) LiveFormatDecision.Blocked("data_saver_blocks_pcm_fallback_on_metered_network")
                else LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true)
            }
        }
    }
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
