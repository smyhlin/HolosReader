package com.holos.reader.tts

import android.content.Context
import com.holos.tts.HolosLiteRt

internal object LiteRtRuntime {
    const val available = true

    fun open(context: Context): HolosSpeechRuntime =
        LiteRtSpeechRuntime(HolosLiteRt(context, LiteRtBundle.openVerified(context)))
}

private class LiteRtSpeechRuntime(private val runtime: HolosLiteRt) : HolosSpeechRuntime {
    override val sampleRate get() = runtime.sampleRate
    override val voices get() = runtime.voices
    override val cacheRevision = LiteRtBundle.REVISION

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
