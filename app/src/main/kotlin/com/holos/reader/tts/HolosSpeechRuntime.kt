package com.holos.reader.tts

import com.holos.tts.HolosOnnx

fun interface HolosUtterance {
    fun stream(cancelled: () -> Boolean, onChunk: (FloatArray) -> Unit)
}

interface HolosSpeechRuntime : AutoCloseable {
    val sampleRate: Int
    val voices: List<String>
    val cacheRevision: String
    fun encode(phonemes: String, voice: String?, custom: FloatArray?, speed: Float): HolosUtterance
}

internal class OnnxSpeechRuntime(private val runtime: HolosOnnx) : HolosSpeechRuntime {
    override val sampleRate get() = runtime.sampleRate
    override val voices get() = runtime.voices
    override val cacheRevision = ""

    override fun encode(phonemes: String, voice: String?, custom: FloatArray?, speed: Float): HolosUtterance {
        val result = if (custom == null) runtime.encode(phonemes, voice, speed) else runtime.encode(phonemes, custom, speed)
        return HolosUtterance { cancelled, onChunk ->
            runtime.stream(result, trimSilence = true, isCancelled = cancelled) { onChunk(it) }
        }
    }

    override fun close() = runtime.close()
}
