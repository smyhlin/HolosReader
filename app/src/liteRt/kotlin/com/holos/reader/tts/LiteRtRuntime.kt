package com.holos.reader.tts

import android.content.Context
import android.util.Log
import com.google.ai.edge.litert.CompiledModel
import com.holos.tts.HolosLiteRt

internal data class OpenedLiteRt(
    val runtime: HolosSpeechRuntime,
    val backendLabel: String,
)

internal object LiteRtRuntime {
    private const val TAG = "LiteRtRuntime"
    const val available = true

    private val gpuBackends = listOf(
        CompiledModel.GpuOptions.Backend.OPENCL to "LiteRT (CPU + OpenCL GPU)",
        CompiledModel.GpuOptions.Backend.OPENGL to "LiteRT (CPU + OpenGL GPU)",
        CompiledModel.GpuOptions.Backend.AUTOMATIC to "LiteRT (CPU + Auto GPU)",
    )

    fun open(context: Context): HolosSpeechRuntime = openWithDetails(context).runtime

    fun openWithDetails(context: Context): OpenedLiteRt {
        val bundleDir = LiteRtBundle.openVerified(context)
        var lastError: Throwable? = null
        for ((backend, label) in gpuBackends) {
            val runtime = try {
                LiteRtSpeechRuntime(HolosLiteRt(context, bundleDir, fp16 = false, gpuBackend = backend))
            } catch (failure: Throwable) {
                Log.w(TAG, "LiteRT init failed for $label", failure)
                lastError = failure
                continue
            }
            try {
                // A driver can report success when its decoder returns zeros. Activate only
                // after a complete steady-state decode produces finite non-silent audio.
                var hasSpeech = false
                runtime.encode("ˈbudʲ ˈɫaskɐ.", null, null, 1f).stream({ false }) { samples ->
                    check(samples.all(Float::isFinite))
                    hasSpeech = hasSpeech || samples.any { kotlin.math.abs(it) > 0.001f }
                }
                check(hasSpeech) { "LiteRT decoder produced no speech ($label)" }
                Log.i(TAG, "Verified LiteRT runtime: $label")
                return OpenedLiteRt(runtime, label)
            } catch (failure: Throwable) {
                Log.w(TAG, "LiteRT smoke verification failed for $label", failure)
                runCatching { runtime.close() }
                lastError = failure
            }
        }
        throw IllegalStateException("No LiteRT GPU backend produced valid speech", lastError)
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
