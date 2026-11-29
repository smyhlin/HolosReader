package com.holos.reader.tts

import android.content.Context
import com.holos.tts.HolosLiteRt

internal object LiteRtRuntime {
    const val available = true

    fun open(context: Context): HolosSpeechRuntime {
        val runtime = LiteRtSpeechRuntime(HolosLiteRt(context, LiteRtBundle.openVerified(context), fp16 = false))
        try {
            // A driver can report success when its decoder returns zeros. Activate only
            // after a complete steady-state decode produces finite non-silent audio.
            var hasSpeech = false
            runtime.encode("ˈbudʲ ˈɫaskɐ.", null, null, 1f).stream({ false }) { samples ->
                check(samples.all(Float::isFinite))
                hasSpeech = hasSpeech || samples.any { kotlin.math.abs(it) > 0.001f }
            }
            check(hasSpeech) { "LiteRT decoder produced no speech" }
            return runtime
        } catch (failure: Throwable) {
            runCatching { runtime.close() }
            throw failure
        }
    }
}

private class LiteRtSpeechRuntime(private val runtime: HolosLiteRt) : HolosSpeechRuntime {
    override val sampleRate get() = runtime.sampleRate
    override val voices get() = runtime.voices
    override val cacheRevision = LiteRtBundle.CACHE_REVISION

    // The GPU graph and its reusable buffers require one operation at a time.
    private val lock = Any()

    override fun encode(phonemes: String, voice: String?, custom: FloatArray?, speed: Float): HolosUtterance {
        val result = synchronized(lock) {
            if (custom == null) runtime.encode(phonemes, voice, speed) else runtime.encode(phonemes, custom, speed)
        }
        return HolosUtterance { cancelled, onChunk ->
            synchronized(lock) {
                if (!cancelled()) runtime.stream(result, isCancelled = cancelled) { onChunk(it) }
            }
        }
    }

    override fun close() = synchronized(lock) { runtime.close() }
}
