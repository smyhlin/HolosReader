package com.holos.reader.tts

import com.holos.tts.FlashSrOnnx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashSrOnnxTest {

    @Test
    fun downsamples24kTo16kWithExactTwoThirdsRatio() {
        val input24k = FloatArray(2400) { i -> i / 2400f }
        val out16k = FlashSrOnnx.resampleLinear(input24k, 24_000, 16_000)
        assertEquals(1600, out16k.size)
        assertEquals(0.0f, out16k.first(), 1e-4f)
        assertTrue(out16k.last() > 0.99f)
    }

    @Test
    fun upsamples16kTo48kWithExactThreeXRatio() {
        val input16k = FloatArray(1600) { 0.25f }
        val out48k = FlashSrOnnx.resampleLinear(input16k, 16_000, 48_000)
        assertEquals(4800, out48k.size)
        assertEquals(0.25f, out48k[2400], 1e-5f)
    }

    @Test
    fun emptyOrInvalidRatesReturnEmpty() {
        assertEquals(0, FlashSrOnnx.resampleLinear(FloatArray(0), 24_000, 16_000).size)
        assertEquals(0, FlashSrOnnx.resampleLinear(floatArrayOf(0.5f), 0, 16_000).size)
        assertEquals(0, FlashSrOnnx.resampleLinear(floatArrayOf(0.5f), 24_000, -1).size)
    }

    @Test
    fun sameRateReturnsCopy() {
        val src = floatArrayOf(0.1f, -0.2f, 0.3f)
        val out = FlashSrOnnx.resampleLinear(src, 24_000, 24_000)
        assertEquals(3, out.size)
        assertEquals(-0.2f, out[1], 1e-6f)
    }

    @org.junit.Test
    fun flashSrInputResamplerSuppressesEnergyAboveTheTargetNyquistRate() {
        fun rms(frequency: Double): Double {
            val samples = FloatArray(2400) { i -> kotlin.math.sin(2.0 * Math.PI * frequency * i / 24_000).toFloat() }
            val filtered = FlashSrOnnx.downsampleForModel(samples, 24_000)
            assertEquals(1600, filtered.size)
            val steadyState = filtered.copyOfRange(40, filtered.lastIndex - 40)
            return kotlin.math.sqrt(steadyState.sumOf { (it * it).toDouble() } / steadyState.size)
        }

        org.junit.Assert.assertTrue(rms(1_000.0) > 0.65)
        org.junit.Assert.assertTrue(rms(10_000.0) < 0.02)
    }

    @org.junit.Test
    fun flashSrRemovesModelBiasAndPreservesQuietSignalLevel() {
        val original = FloatArray(4800) { i -> (0.02 * kotlin.math.cos(2 * Math.PI * i / 48)).toFloat() }
        val model = FloatArray(original.size) { i -> 0.46f + original[i] * 28f }
        org.junit.Assert.assertTrue(FlashSrOnnx.matchModelLevel(model, original))
        val tail = model.drop(2400)
        org.junit.Assert.assertTrue(kotlin.math.abs(tail.average()) < 0.001)
        val rms = kotlin.math.sqrt(tail.sumOf { (it * it).toDouble() } / tail.size)
        assertEquals(0.02 / kotlin.math.sqrt(2.0), rms, 0.001)
        org.junit.Assert.assertFalse(FlashSrOnnx.matchModelLevel(FloatArray(100) { 0.46f }, original))
    }

    @Test
    fun direct24kTo16kDownsamplerMatchesWindowedSincReferenceAndExactLengths() {
        fun referenceDownsample(input: FloatArray, fromRate: Int): FloatArray {
            val radius = 32
            val cutoff = 0.45 * FlashSrOnnx.INPUT_RATE / fromRate
            val taps = DoubleArray(2 * radius + 1) { idx ->
                val offset = idx - radius
                val sinc = if (offset == 0) 2 * cutoff else kotlin.math.sin(2 * Math.PI * cutoff * offset) / (Math.PI * offset)
                sinc * (0.5 + 0.5 * kotlin.math.cos(Math.PI * offset / radius))
            }
            val gain = taps.sum()
            val lowPassed = FloatArray(input.size) { i ->
                var sample = 0.0
                for (j in taps.indices) sample += input[(i + j - radius).coerceIn(input.indices)] * taps[j]
                (sample / gain).toFloat()
            }
            return FlashSrOnnx.resampleLinear(lowPassed, fromRate, FlashSrOnnx.INPUT_RATE)
        }

        for (len in intArrayOf(1, 7, 65, 320, 768, 25_536, 25_537)) {
            val input = FloatArray(len) { i ->
                (0.5 * kotlin.math.sin(2.0 * Math.PI * 800.0 * i / 24_000) +
                    0.25 * kotlin.math.sin(2.0 * Math.PI * 9_500.0 * i / 24_000)).toFloat()
            }
            val expected = referenceDownsample(input, 24_000)
            val actual = FlashSrOnnx.downsampleForModel(input, 24_000)
            assertEquals("length mismatch for input=$len", expected.size, actual.size)
            for (i in actual.indices) {
                assertEquals("sample $i mismatch for input=$len", expected[i], actual[i], 1e-5f)
            }
        }
    }

    @Test
    fun resampleLinear2xFastPathMatchesGeneralInterpolation() {
        for (len in intArrayOf(1, 2, 3, 17, 25_536)) {
            val input = FloatArray(len) { i -> kotlin.math.sin(i * 0.13).toFloat() }
            val out = FlashSrOnnx.resampleLinear(input, 24_000, 48_000)
            assertEquals(len * 2, out.size)
            for (k in 0 until len - 1) {
                assertEquals(input[k], out[2 * k], 1e-6f)
                assertEquals(0.5f * (input[k] + input[k + 1]), out[2 * k + 1], 1e-6f)
            }
            assertEquals(input.last(), out[out.size - 2], 1e-6f)
            assertEquals(input.last(), out[out.size - 1], 1e-6f)
        }
    }
}
