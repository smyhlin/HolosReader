package com.holos.reader.tts

import com.holos.tts.HolosOnnx
import com.holos.tts.SupertonicOnnx

fun interface HolosUtterance {
    fun stream(cancelled: () -> Boolean, onChunk: (FloatArray) -> Unit)
}

interface HolosSpeechRuntime : AutoCloseable {
    val sampleRate: Int
    val voices: List<String>
    val cacheRevision: String
    fun encode(phonemes: String, voice: String?, custom: FloatArray?, speed: Float): HolosUtterance
}

interface SupertonicSpeechRuntime : AutoCloseable {
    val sampleRate: Int
    val voices: List<String>
    fun synthesize(
        text: String,
        lang: String,
        voice: String?,
        speed: Float,
        steps: Int,
        isCancelled: () -> Boolean,
    ): FloatArray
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

internal class OnnxSupertonicRuntime(private val runtime: SupertonicOnnx) : SupertonicSpeechRuntime {
    override val sampleRate get() = runtime.sampleRate
    override val voices get() = runtime.voices

    override fun synthesize(
        text: String,
        lang: String,
        voice: String?,
        speed: Float,
        steps: Int,
        isCancelled: () -> Boolean,
    ): FloatArray = runtime.synthesize(
        text = text,
        lang = lang,
        voice = voice,
        speed = speed,
        steps = steps,
        isCancelled = isCancelled,
    )

    override fun close() = runtime.close()
}
