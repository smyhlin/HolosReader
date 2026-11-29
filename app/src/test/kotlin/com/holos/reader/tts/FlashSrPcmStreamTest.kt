package com.holos.reader.tts

import com.holos.tts.FlashSrOnnx
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class FlashSrPcmStreamTest {
    private val rate = 24_000
    private fun source(count: Int) = FloatArray(count) { sin(it / 100.0).toFloat() * 0.3f }
    private fun dry(samples: FloatArray) = FlashSrOnnx.resampleLinear(samples, rate, 48_000)

    @Test
    fun emitsBeforeEndAndKeepsExactPcmOrderWithInvalidModelOutput() {
        val input = source(63_019)
        val chunks = mutableListOf<FloatArray>()
        val endings = mutableListOf<Boolean>()
        val stream = FlashSrPcmStream(rate, { false }, { FloatArray(3) }) { pcm, final ->
            chunks += pcm
            endings += final
        }
        stream.push(input.copyOfRange(0, 23_000))
        assertTrue(chunks.isEmpty())
        stream.push(input.copyOfRange(23_000, 27_000))
        assertEquals(48_000, chunks.single().size)
        stream.push(input.copyOfRange(27_000, input.size))
        stream.finish()
        assertEquals(listOf(false, false, true), endings)
        assertArrayEquals(dry(input), chunks.flatMap { it.asIterable() }.toFloatArray(), 0.00001f)
    }

    @Test
    fun enhancedWindowsReturnToDrySignalAtJoinsAndKeepTheirDuration() {
        val input = source(49_000)
        val chunks = mutableListOf<FloatArray>()
        val stream = FlashSrPcmStream(rate, { false }, { dry(it).map { sample -> sample + 0.09f }.toFloatArray() }) { pcm, _ ->
            chunks += pcm
        }
        stream.push(input)
        stream.finish()
        val reference = dry(input)
        assertEquals(reference.size, chunks.sumOf { it.size })
        assertEquals(reference[47_999], chunks[0].last(), 0.00001f)
        assertEquals(reference[48_000], chunks[1].first(), 0.00001f)
        assertTrue(chunks[0][1000] > reference[1000])
    }

    @Test
    fun cancellationDuringEnhancementDiscardsTheWindowAndTail() {
        var cancelled = false
        val stream = FlashSrPcmStream(rate, { cancelled }, {
            cancelled = true
            dry(it)
        }) { _, _ -> error("cancelled audio was emitted") }
        stream.push(source(30_000))
        stream.finish()
        assertTrue(cancelled)
    }
}
