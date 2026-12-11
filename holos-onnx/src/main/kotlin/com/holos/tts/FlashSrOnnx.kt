package com.holos.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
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
    private val scratchSlot = AtomicReference<ScratchBuffers?>(null)

    private class ScratchBuffers {
        var audio16k: FloatArray? = null
        var padded: FloatArray? = null
        val inputShape = LongArray(2).also { it[0] = 1L }
    }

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

        val scratch = scratchSlot.getAndSet(null) ?: ScratchBuffers()
        try {
            val audio16k: FloatArray
            val audio16kLen: Int
            when {
                inputSampleRate > INPUT_RATE -> {
                    audio16kLen = ((samples.size.toDouble() * INPUT_RATE) / inputSampleRate).toInt().coerceAtLeast(1)
                    val cached = scratch.audio16k
                    audio16k = if (cached != null && cached.size >= audio16kLen) {
                        cached
                    } else {
                        FloatArray(audio16kLen).also {
                            if (audio16kLen <= MAX_SCRATCH_16K) scratch.audio16k = it
                        }
                    }
                    downsampleForModelInto(samples, inputSampleRate, audio16k, audio16kLen)
                }
                inputSampleRate < INPUT_RATE -> {
                    audio16kLen = ((samples.size.toDouble() * INPUT_RATE) / inputSampleRate).toInt().coerceAtLeast(1)
                    val cached = scratch.audio16k
                    audio16k = if (cached != null && cached.size >= audio16kLen) {
                        cached
                    } else {
                        FloatArray(audio16kLen).also {
                            if (audio16kLen <= MAX_SCRATCH_16K) scratch.audio16k = it
                        }
                    }
                    resampleLinearInto(samples, inputSampleRate, INPUT_RATE, audio16k, audio16kLen)
                }
                else -> {
                    audio16k = samples
                    audio16kLen = samples.size
                }
            }
            if (audio16kLen < MIN_CHUNK_SAMPLES || !hasUsableSignal(audio16k, audio16kLen)) {
                return fallback()
            }

            val produced = audio16kLen * RATE_MULTIPLIER
            val enhanced = FloatArray(produced)
            val contextOutOffset = CONTEXT_SAMPLES * RATE_MULTIPLIER
            for (start in 0 until audio16kLen step WINDOW_SAMPLES) {
                if (isCancelled()) return FloatArray(0)
                val end = minOf(start + WINDOW_SAMPLES, audio16kLen)
                val left = maxOf(0, start - CONTEXT_SAMPLES)
                val right = minOf(audio16kLen, end + CONTEXT_SAMPLES)
                val paddedLen = end - start + 2 * CONTEXT_SAMPLES
                val cachedPadded = scratch.padded
                val padded = if (cachedPadded != null && cachedPadded.size == paddedLen) {
                    cachedPadded.fill(0f)
                    cachedPadded
                } else {
                    FloatArray(paddedLen).also {
                        if (paddedLen <= MAX_SCRATCH_PADDED) scratch.padded = it
                    }
                }
                audio16k.copyInto(padded, CONTEXT_SAMPLES - (start - left), left, right)
                val copied = runOnnxInto(
                    audio16k = padded,
                    inputShape = scratch.inputShape,
                    dst = enhanced,
                    dstOffset = start * RATE_MULTIPLIER,
                    srcOffset = contextOutOffset,
                    copyLen = (end - start) * RATE_MULTIPLIER,
                )
                if (!copied) return fallback()
            }
            if (isCancelled()) return FloatArray(0)
            val dry = resolveDry()
            if (dry.size != expected) {
                return if (dry === dryReference) dry.copyOf() else dry
            }
            // Keep the original speech as an anchor. The network can boost quiet
            // regions quite differently from louder regions even after RMS matching.
            val out = when {
                enhanced.size == dry.size -> enhanced
                dry !== dryReference -> dry
                else -> FloatArray(dry.size)
            }
            if (!matchModelLevelAndBlend(enhanced, dry, out)) {
                return if (dry === dryReference) dry.copyOf() else dry
            }
            return out
        } finally {
            if (!closed) {
                scratchSlot.compareAndSet(null, scratch)
            }
        }
    }

    private fun runOnnxInto(
        audio16k: FloatArray,
        inputShape: LongArray,
        dst: FloatArray,
        dstOffset: Int,
        srcOffset: Int,
        copyLen: Int,
    ): Boolean {
        val len = audio16k.size
        val expectedOut = len * RATE_MULTIPLIER
        inputShape[1] = len.toLong()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(audio16k), inputShape).use { input ->
            session.run(Collections.singletonMap("audio_values", input)).use { res ->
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
            scratchSlot.set(null)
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
        private const val MAX_SCRATCH_16K = WINDOW_SAMPLES + 2 * CONTEXT_SAMPLES
        private const val MAX_SCRATCH_PADDED = WINDOW_SAMPLES + 2 * CONTEXT_SAMPLES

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

        private fun hasUsableSignal(samples: FloatArray, length: Int = samples.size): Boolean {
            for (i in 0 until length) {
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

        // Exploits even symmetry of the 65-tap windowed-sinc filter (taps[j] == taps[64 - j]).
        private fun convolveSymmetricOddLen(input: FloatArray, base: Int, taps: FloatArray): Float {
            var acc = input[base + DOWNSAMPLE_RADIUS] * taps[DOWNSAMPLE_RADIUS]
            val lastTap = taps.lastIndex
            var j = 0
            while (j < DOWNSAMPLE_RADIUS) {
                acc += (input[base + j] + input[base + lastTap - j]) * taps[j]
                j++
            }
            return acc
        }

        // Exploits even symmetry of the 66-tap half-shift filter (halfTaps[j] == halfTaps[65 - j]).
        private fun convolveSymmetricEvenLen(input: FloatArray, base: Int, halfTaps: FloatArray): Float {
            var acc = 0f
            val lastTap = halfTaps.lastIndex
            val half = halfTaps.size ushr 1
            var j = 0
            while (j < half) {
                acc += (input[base + j] + input[base + lastTap - j]) * halfTaps[j]
                j++
            }
            return acc
        }

        /**
         * Remove the model's DC bias and match the original speech level in-place.
         * Returns false for invalid output or an utterance without usable signal.
         */
        fun matchModelLevel(enhanced: FloatArray, reference: FloatArray): Boolean {
            val gain = computeMatchedGain(enhanced, reference)
            if (gain == 0f) return false
            for (i in enhanced.indices) enhanced[i] *= gain
            return true
        }

        /**
         * Fuses DC-bias removal, RMS level matching, and the 25% wet / 75% dry anchor blend
         * into two memory passes instead of four. Returns false on non-finite or silent output.
         */
        fun matchModelLevelAndBlend(enhanced: FloatArray, dry: FloatArray, out: FloatArray): Boolean {
            if (enhanced.isEmpty() || dry.isEmpty() || out.size < dry.size) return false
            val gain = computeMatchedGain(enhanced, dry)
            if (gain == 0f) return false
            val lastEnhanced = enhanced.lastIndex
            val common = minOf(dry.size, enhanced.size)
            for (i in 0 until common) {
                val d = dry[i]
                out[i] = d + 0.25f * (enhanced[i] * gain - d)
            }
            if (common < dry.size) {
                val tailWet = enhanced[lastEnhanced] * gain
                for (i in common until dry.size) {
                    val d = dry[i]
                    out[i] = d + 0.25f * (tailWet - d)
                }
            }
            return true
        }

        private fun computeMatchedGain(enhanced: FloatArray, reference: FloatArray): Float {
            if (enhanced.isEmpty() || reference.isEmpty()) return 0f
            val alpha = exp(-2.0 * PI * 25 / OUTPUT_RATE).toFloat()
            var previousInput = enhanced[0]
            var previousOutput = 0f
            var energy = 0.0
            var refEnergy = 0.0
            var peak = 0f
            val common = minOf(enhanced.size, reference.size)
            for (i in 0 until common) {
                val current = enhanced[i]
                if (!current.isFinite() || abs(current) > 2f) return 0f
                val filtered = alpha * (previousOutput + current - previousInput)
                enhanced[i] = filtered
                previousInput = current
                previousOutput = filtered
                val absFiltered = abs(filtered)
                if (absFiltered > peak) peak = absFiltered
                energy += filtered.toDouble() * filtered
                val r = reference[i].toDouble()
                refEnergy += r * r
            }
            for (i in common until enhanced.size) {
                val current = enhanced[i]
                if (!current.isFinite() || abs(current) > 2f) return 0f
                val filtered = alpha * (previousOutput + current - previousInput)
                enhanced[i] = filtered
                previousInput = current
                previousOutput = filtered
                val absFiltered = abs(filtered)
                if (absFiltered > peak) peak = absFiltered
                energy += filtered.toDouble() * filtered
            }
            for (i in common until reference.size) {
                val r = reference[i].toDouble()
                refEnergy += r * r
            }
            val rms = sqrt(energy / enhanced.size)
            val desired = sqrt(refEnergy / reference.size)
            if (rms < 1e-5 || !desired.isFinite() || desired < 1e-5) return 0f
            return minOf(desired / rms, 0.98 / peak, 2.0).toFloat()
        }

        // Windowed sinc low-pass before decimation; linear interpolation alone aliases
        // components above 8 kHz into the band that FlashSR uses as its reference.
        fun downsampleForModel(input: FloatArray, fromRate: Int): FloatArray {
            if (input.isEmpty() || fromRate <= INPUT_RATE) return resampleLinear(input, fromRate, INPUT_RATE)
            val outLen = ((input.size.toDouble() * INPUT_RATE) / fromRate).toInt().coerceAtLeast(1)
            val out = FloatArray(outLen)
            downsampleForModelInto(input, fromRate, out, outLen)
            return out
        }

        internal fun downsampleForModelInto(input: FloatArray, fromRate: Int, out: FloatArray, outLen: Int) {
            if (outLen <= 0 || input.isEmpty()) return
            if (fromRate <= INPUT_RATE) {
                resampleLinearInto(input, fromRate, INPUT_RATE, out, outLen)
                return
            }
            val lastIdx = input.lastIndex

            if (fromRate == 24_000) {
                val taps = FIR_24K_TO_16K
                val halfTaps = FIR_24K_TO_16K_HALF
                val maxInteriorIdx0 = lastIdx - DOWNSAMPLE_RADIUS - 1
                // Split into left boundary, branch-free symmetric interior pairs, and right boundary.
                val firstInteriorK = (DOWNSAMPLE_RADIUS + 2) / 3
                val firstInteriorI = minOf(outLen, firstInteriorK shl 1)
                var i = 0
                while (i < firstInteriorI) {
                    val k = i ushr 1
                    val isOdd = (i and 1) != 0
                    val idx0 = (3 * k + if (isOdd) 1 else 0).coerceIn(0, lastIdx)
                    out[i] = if (isOdd) {
                        val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
                        0.5f * (convolveClamped(input, idx0, taps) + convolveClamped(input, idx1, taps))
                    } else {
                        convolveClamped(input, idx0, taps)
                    }
                    i++
                }
                val maxPairK = if (maxInteriorIdx0 >= 1) (maxInteriorIdx0 - 1) / 3 else -1
                val interiorPairEndI = if (maxPairK >= firstInteriorK) {
                    minOf(outLen and 1.inv(), (maxPairK + 1) shl 1)
                } else {
                    firstInteriorI
                }
                var base = 3 * (i ushr 1) - DOWNSAMPLE_RADIUS
                while (i < interiorPairEndI) {
                    out[i] = convolveSymmetricOddLen(input, base, taps)
                    out[i + 1] = convolveSymmetricEvenLen(input, base + 1, halfTaps)
                    base += 3
                    i += 2
                }
                while (i < outLen) {
                    val k = i ushr 1
                    val isOdd = (i and 1) != 0
                    val idx0 = 3 * k + if (isOdd) 1 else 0
                    if (idx0 >= DOWNSAMPLE_RADIUS && idx0 <= maxInteriorIdx0) {
                        val b = idx0 - DOWNSAMPLE_RADIUS
                        out[i] = if (isOdd) {
                            convolveSymmetricEvenLen(input, b, halfTaps)
                        } else {
                            convolveSymmetricOddLen(input, b, taps)
                        }
                    } else {
                        val clampedIdx0 = idx0.coerceIn(0, lastIdx)
                        out[i] = if (isOdd) {
                            val clampedIdx1 = (clampedIdx0 + 1).coerceAtMost(lastIdx)
                            0.5f * (convolveClamped(input, clampedIdx0, taps) + convolveClamped(input, clampedIdx1, taps))
                        } else {
                            convolveClamped(input, clampedIdx0, taps)
                        }
                    }
                    i++
                }
                return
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
        }

        fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
            if (input.isEmpty() || fromRate <= 0 || toRate <= 0) return FloatArray(0)
            if (fromRate == toRate) return input.copyOf()
            val outLen = if (toRate == fromRate * 2) {
                input.size * 2
            } else {
                ((input.size.toDouble() * toRate) / fromRate).toInt().coerceAtLeast(1)
            }
            val out = FloatArray(outLen)
            resampleLinearInto(input, fromRate, toRate, out, outLen)
            return out
        }

        fun resampleLinearInto(
            input: FloatArray,
            fromRate: Int,
            toRate: Int,
            out: FloatArray,
            outLen: Int = out.size,
        ) {
            if (input.isEmpty() || fromRate <= 0 || toRate <= 0 || outLen <= 0) return
            if (fromRate == toRate) {
                input.copyInto(out, 0, 0, minOf(input.size, outLen))
                return
            }
            if (toRate == fromRate * 2 && outLen == input.size * 2) {
                val n = input.size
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
                return
            }
            val ratio = fromRate.toDouble() / toRate.toDouble()
            val lastIdx = input.size - 1
            for (i in 0 until outLen) {
                val srcPos = i * ratio
                val idx0 = floor(srcPos).toInt().coerceIn(0, lastIdx)
                val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
                val frac = (srcPos - idx0).toFloat()
                out[i] = input[idx0] * (1f - frac) + input[idx1] * frac
            }
        }
    }
}
