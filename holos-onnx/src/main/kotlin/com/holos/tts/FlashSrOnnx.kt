package com.holos.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight 487 KB neural audio super-resolution engine (`YatharthS/FlashSR`).
 *
 * Verified ONNX I/O:
 * - Input:  `audio_values`  [1, N]   float32 @ 16,000 Hz
 * - Output: `reconstruction` [1, 3*N] float32 @ 48,000 Hz
 *
 * Automatically resamples 24 kHz (or any input rate) to 16 kHz, runs FlashSR ONNX
 * over contiguous utterance audio with contextual windows and emits duration-matched 48 kHz audio.
 */
class FlashSrOnnx @JvmOverloads constructor(
    modelFile: File,
    options: OrtSession.SessionOptions? = null,
    private val closeOptionsOnClose: Boolean = false,
) : AutoCloseable {

    private val rwLock = ReentrantReadWriteLock()
    @Volatile
    private var closed = false

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var ownedOptions: OrtSession.SessionOptions? = null
    private val session: OrtSession

    init {
        require(modelFile.exists() && modelFile.length() > 0L) {
            "Missing FlashSR ONNX model: ${modelFile.path}"
        }
        val ownOpts = options == null || closeOptionsOnClose
        val sessOpts = options ?: OrtSession.SessionOptions()
        if (ownOpts) ownedOptions = sessOpts
        try {
            session = env.createSession(modelFile.path, sessOpts)
        } catch (t: Throwable) {
            if (ownOpts) {
                try { sessOpts.close() } catch (_: Throwable) {}
                ownedOptions = null
            }
            throw t
        }
    }

    /**
     * Enhances [samples] from [inputSampleRate] (e.g. 24,000 Hz from HolosTTS)
     * to 48,000 Hz studio clarity.
     */
    @JvmOverloads
    fun enhanceTo48k(
        samples: FloatArray,
        inputSampleRate: Int,
        isCancelled: () -> Boolean = { false },
        dryReference: FloatArray? = null,
    ): FloatArray = rwLock.read {
        if (samples.isEmpty() || isCancelled()) return FloatArray(0)
        val expected = (samples.size.toLong() * OUTPUT_RATE / inputSampleRate).toInt()
        fun resolveDry(): FloatArray =
            dryReference?.takeIf { it.size == expected } ?: resampleLinear(samples, inputSampleRate, OUTPUT_RATE)
        fun fallback(): FloatArray =
            dryReference?.takeIf { it.size == expected }?.copyOf() ?: resampleLinear(samples, inputSampleRate, OUTPUT_RATE)
        if (closed) return fallback()
        val audio16k = when {
            inputSampleRate > INPUT_RATE -> downsampleForModel(samples, inputSampleRate)
            inputSampleRate < INPUT_RATE -> resampleLinear(samples, inputSampleRate, INPUT_RATE)
            else -> samples
        }
        if (audio16k.size < MIN_CHUNK_SAMPLES || !hasUsableSignal(audio16k)) {
            return fallback()
        }

        val produced = audio16k.size * RATE_MULTIPLIER
        val enhanced = FloatArray(produced)
        val contextOutOffset = CONTEXT_SAMPLES * RATE_MULTIPLIER
        var paddedBuffer: FloatArray? = null
        for (start in audio16k.indices step WINDOW_SAMPLES) {
            if (isCancelled()) return FloatArray(0)
            val end = minOf(start + WINDOW_SAMPLES, audio16k.size)
            val left = maxOf(0, start - CONTEXT_SAMPLES)
            val right = minOf(audio16k.size, end + CONTEXT_SAMPLES)
            val paddedLen = end - start + 2 * CONTEXT_SAMPLES
            val padded = paddedBuffer?.takeIf { it.size == paddedLen }?.also { it.fill(0f) }
                ?: FloatArray(paddedLen).also { paddedBuffer = it }
            audio16k.copyInto(padded, CONTEXT_SAMPLES - (start - left), left, right)
            val copied = runOnnxInto(
                audio16k = padded,
                dst = enhanced,
                dstOffset = start * RATE_MULTIPLIER,
                srcOffset = contextOutOffset,
                copyLen = (end - start) * RATE_MULTIPLIER,
            )
            if (!copied) return fallback()
        }
        if (isCancelled()) return FloatArray(0)
        val dry = resolveDry()
        if (dry.size != expected || !matchModelLevel(enhanced, dry)) {
            return if (dry === dryReference) dry.copyOf() else dry
        }
        // Keep the original speech as an anchor. The network can boost quiet
        // regions quite differently from louder regions even after RMS matching.
        val out = when {
            enhanced.size == dry.size -> enhanced
            dry !== dryReference -> dry
            else -> FloatArray(dry.size)
        }
        val lastEnhanced = enhanced.lastIndex
        for (i in dry.indices) {
            val d = dry[i]
            val wet = enhanced[if (i <= lastEnhanced) i else lastEnhanced]
            out[i] = d + 0.25f * (wet - d)
        }
        return out
    }

    private fun runOnnxInto(
        audio16k: FloatArray,
        dst: FloatArray,
        dstOffset: Int,
        srcOffset: Int,
        copyLen: Int,
    ): Boolean {
        val len = audio16k.size
        val expectedOut = len * RATE_MULTIPLIER
        OnnxTensor.createTensor(env, FloatBuffer.wrap(audio16k), longArrayOf(1L, len.toLong())).use { input ->
            session.run(mapOf("audio_values" to input)).use { res ->
                val raw = res.get("reconstruction").orElse(null) ?: return false
                val tensor = raw as? OnnxTensor
                val fb = tensor?.floatBuffer
                if (fb != null) {
                    if (fb.remaining() != expectedOut) return false
                    fb.position(fb.position() + srcOffset)
                    fb.get(dst, dstOffset, copyLen)
                    return true
                }
                val output = raw.value
                val flat = when (output) {
                    is FloatArray -> output
                    is Array<*> -> output.singleOrNull() as? FloatArray
                    else -> null
                } ?: return false
                if (flat.size != expectedOut) return false
                flat.copyInto(dst, dstOffset, srcOffset, srcOffset + copyLen)
                return true
            }
        }
    }

    override fun close() {
        rwLock.write {
            if (closed) return
            closed = true
            try { session.close() } catch (_: Throwable) {}
            try { ownedOptions?.close() } catch (_: Throwable) {}
            ownedOptions = null
        }
    }

    companion object {
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 48_000
        const val PROCESSING_REVISION = 2
        private const val RATE_MULTIPLIER = OUTPUT_RATE / INPUT_RATE
        private const val WINDOW_SAMPLES = 2 * INPUT_RATE
        private const val CONTEXT_SAMPLES = 512
        private const val MIN_CHUNK_SAMPLES = 320
        private const val DOWNSAMPLE_RADIUS = 32

        private val FIR_24K_TO_16K: FloatArray = buildLowPassTaps(24_000)
        private val FIR_24K_TO_16K_HALF: FloatArray = buildHalfShiftTaps(FIR_24K_TO_16K)
        private val firTapCache = ConcurrentHashMap<Int, FloatArray>()

        private fun buildLowPassTaps(fromRate: Int): FloatArray {
            val radius = DOWNSAMPLE_RADIUS
            val cutoff = 0.45 * INPUT_RATE / fromRate
            val raw = DoubleArray(2 * radius + 1) { idx ->
                val offset = idx - radius
                val sinc = if (offset == 0) 2.0 * cutoff else sin(2.0 * PI * cutoff * offset) / (PI * offset)
                sinc * (0.5 + 0.5 * cos(PI * offset / radius))
            }
            val invGain = 1.0 / raw.sum()
            return FloatArray(raw.size) { idx -> (raw[idx] * invGain).toFloat() }
        }

        private fun buildHalfShiftTaps(taps: FloatArray): FloatArray {
            val half = FloatArray(taps.size + 1)
            half[0] = 0.5f * taps[0]
            for (i in 1 until taps.size) {
                half[i] = 0.5f * (taps[i] + taps[i - 1])
            }
            half[taps.size] = 0.5f * taps[taps.lastIndex]
            return half
        }

        private fun hasUsableSignal(samples: FloatArray): Boolean {
            for (i in samples.indices) {
                if (abs(samples[i]) >= 0.0005f) return true
            }
            return false
        }

        private fun convolveClamped(input: FloatArray, center: Int, taps: FloatArray): Float {
            val lastIdx = input.lastIndex
            var acc = 0f
            val base = center - DOWNSAMPLE_RADIUS
            for (j in taps.indices) {
                val idx = base + j
                val clamped = when {
                    idx < 0 -> 0
                    idx > lastIdx -> lastIdx
                    else -> idx
                }
                acc += input[clamped] * taps[j]
            }
            return acc
        }

        private fun convolveInterior(input: FloatArray, base: Int, taps: FloatArray): Float {
            var acc = 0f
            for (j in taps.indices) {
                acc += input[base + j] * taps[j]
            }
            return acc
        }

        /**
         * Remove the model's DC bias and match the original speech level in-place.
         * Returns false for invalid output or an utterance without usable signal.
         */
        fun matchModelLevel(enhanced: FloatArray, reference: FloatArray): Boolean {
            if (enhanced.isEmpty() || reference.isEmpty()) return false
            val alpha = exp(-2.0 * PI * 25 / OUTPUT_RATE).toFloat()
            var previousInput = enhanced[0]
            var previousOutput = 0f
            var energy = 0.0
            var peak = 0f
            for (i in enhanced.indices) {
                val current = enhanced[i]
                if (!current.isFinite() || abs(current) > 2f) return false
                val filtered = alpha * (previousOutput + current - previousInput)
                enhanced[i] = filtered
                previousInput = current
                previousOutput = filtered
                val absFiltered = abs(filtered)
                if (absFiltered > peak) peak = absFiltered
                energy += filtered.toDouble() * filtered
            }
            val rms = sqrt(energy / enhanced.size)
            var refEnergy = 0.0
            for (i in reference.indices) {
                val r = reference[i].toDouble()
                refEnergy += r * r
            }
            val desired = sqrt(refEnergy / reference.size)
            if (rms < 1e-5 || !desired.isFinite() || desired < 1e-5) return false
            val gain = minOf(desired / rms, 0.98 / peak, 2.0).toFloat()
            for (i in enhanced.indices) enhanced[i] *= gain
            return true
        }

        // Windowed sinc low-pass before decimation; linear interpolation alone aliases
        // components above 8 kHz into the band that FlashSR uses as its reference.
        fun downsampleForModel(input: FloatArray, fromRate: Int): FloatArray {
            if (input.isEmpty() || fromRate <= INPUT_RATE) return resampleLinear(input, fromRate, INPUT_RATE)
            val outLen = ((input.size.toDouble() * INPUT_RATE) / fromRate).toInt().coerceAtLeast(1)
            val out = FloatArray(outLen)
            val lastIdx = input.lastIndex

            if (fromRate == 24_000) {
                val taps = FIR_24K_TO_16K
                val halfTaps = FIR_24K_TO_16K_HALF
                val maxInteriorIdx0 = lastIdx - DOWNSAMPLE_RADIUS - 1
                var i = 0
                while (i < outLen) {
                    val k = i ushr 1
                    val isOdd = (i and 1) != 0
                    val idx0 = 3 * k + if (isOdd) 1 else 0
                    if (idx0 >= DOWNSAMPLE_RADIUS && idx0 <= maxInteriorIdx0) {
                        val base = idx0 - DOWNSAMPLE_RADIUS
                        out[i] = if (isOdd) {
                            convolveInterior(input, base, halfTaps)
                        } else {
                            convolveInterior(input, base, taps)
                        }
                    } else {
                        val clampedIdx0 = idx0.coerceIn(0, lastIdx)
                        if (isOdd) {
                            val clampedIdx1 = (clampedIdx0 + 1).coerceAtMost(lastIdx)
                            out[i] = 0.5f * (convolveClamped(input, clampedIdx0, taps) + convolveClamped(input, clampedIdx1, taps))
                        } else {
                            out[i] = convolveClamped(input, clampedIdx0, taps)
                        }
                    }
                    i++
                }
                return out
            }

            val taps = firTapCache.computeIfAbsent(fromRate, ::buildLowPassTaps)
            val ratio = fromRate.toDouble() / INPUT_RATE.toDouble()
            val maxInteriorIdx = lastIdx - DOWNSAMPLE_RADIUS
            for (i in 0 until outLen) {
                val srcPos = i * ratio
                val idx0 = floor(srcPos).toInt().coerceIn(0, lastIdx)
                val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
                val frac = (srcPos - idx0).toFloat()
                val v0 = if (idx0 >= DOWNSAMPLE_RADIUS && idx0 <= maxInteriorIdx) {
                    convolveInterior(input, idx0 - DOWNSAMPLE_RADIUS, taps)
                } else {
                    convolveClamped(input, idx0, taps)
                }
                if (frac == 0f || idx1 == idx0) {
                    out[i] = v0
                } else {
                    val v1 = if (idx1 >= DOWNSAMPLE_RADIUS && idx1 <= maxInteriorIdx) {
                        convolveInterior(input, idx1 - DOWNSAMPLE_RADIUS, taps)
                    } else {
                        convolveClamped(input, idx1, taps)
                    }
                    out[i] = v0 * (1f - frac) + v1 * frac
                }
            }
            return out
        }

        fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
            if (input.isEmpty() || fromRate <= 0 || toRate <= 0) return FloatArray(0)
            if (fromRate == toRate) return input.copyOf()
            if (toRate == fromRate * 2) {
                val n = input.size
                val out = FloatArray(n * 2)
                val lastIdx = n - 1
                var j = 0
                for (k in 0 until lastIdx) {
                    val a = input[k]
                    out[j] = a
                    out[j + 1] = 0.5f * (a + input[k + 1])
                    j += 2
                }
                val last = input[lastIdx]
                out[j] = last
                out[j + 1] = last
                return out
            }
            val ratio = fromRate.toDouble() / toRate.toDouble()
            val outLen = ((input.size.toDouble() * toRate) / fromRate).toInt().coerceAtLeast(1)
            val out = FloatArray(outLen)
            val lastIdx = input.size - 1
            for (i in 0 until outLen) {
                val srcPos = i * ratio
                val idx0 = floor(srcPos).toInt().coerceIn(0, lastIdx)
                val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
                val frac = (srcPos - idx0).toFloat()
                out[i] = input[idx0] * (1f - frac) + input[idx1] * frac
            }
            return out
        }
    }
}
