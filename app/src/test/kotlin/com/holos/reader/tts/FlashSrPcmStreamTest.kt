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

    @Test
    fun interiorSamplesUseWetDirectlyAndSeamsRemainContinuousAcrossWindows() {
        val input = source(75_123)
        val chunks = mutableListOf<FloatArray>()
        val drySnapshots = mutableListOf<FloatArray>()
        val stream = FlashSrPcmStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = { _, dry ->
                drySnapshots += dry.copyOf()
                FloatArray(dry.size) { i -> dry[i] + 0.12f }
            },
        ) { pcm, _ ->
            chunks += pcm
        }
        stream.push(input)
        stream.finish()

        val reference = dry(input)
        assertEquals(reference.size, chunks.sumOf { it.size })
        val blendFrames = 48_000 * 8 / 1000 // 384
        // Window 0 seam & interior checks
        assertEquals(reference[0], chunks[0][0], 1e-6f)
        assertEquals(reference[blendFrames] + 0.12f, chunks[0][blendFrames], 1e-6f)
        assertEquals(reference[48_000 - blendFrames - 1] + 0.12f, chunks[0][48_000 - blendFrames - 1], 1e-6f)
        assertEquals(reference[47_999], chunks[0].last(), 1e-6f)
        // Window 1 starts cleanly at dry reference sample 48_000 (deterministic seam continuity)
        assertEquals(reference[48_000], chunks[1][0], 1e-6f)
        assertEquals(reference[48_000 + blendFrames] + 0.12f, chunks[1][blendFrames], 1e-6f)
    }

    @Test
    fun nonFiniteWetSliceFallsBackToDryWithoutCorruptingFrameCount() {
        val input = source(26_000)
        val chunks = mutableListOf<FloatArray>()
        val stream = FlashSrPcmStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = { _, dry ->
                dry.copyOf().also { it[100] = Float.NaN }
            },
        ) { pcm, _ ->
            chunks += pcm
        }
        stream.push(input)
        stream.finish()
        val reference = dry(input)
        assertEquals(reference.size, chunks.sumOf { it.size })
        assertArrayEquals(reference, chunks.flatMap { it.asIterable() }.toFloatArray(), 1e-6f)
    }

    @Test
    fun sustainedMultiWindowSequencePreservesExactDurationOrderAndSeamsAcrossScratchReuse() {
        // 10.5 seconds @ 24 kHz = 252,000 samples -> 10 full windows (9 reusing interior scratch) + tail.
        val totalIn = 252_000
        val input = source(totalIn)
        val chunks = mutableListOf<FloatArray>()
        val finals = mutableListOf<Boolean>()
        var windowCalls = 0
        val stream = FlashSrPcmStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = { extended, dry ->
                windowCalls++
                assertEquals(extended.size * 2, dry.size)
                FloatArray(dry.size) { i -> dry[i] + 0.05f }
            },
        ) { pcm, final ->
            chunks += pcm
            finals += final
        }

        // Feed irregular HolosOnnx-like chunks (silence-trimmed first chunk, 24k chunks, odd tail)
        val chunkSizes = intArrayOf(21_360, 24_000, 24_000, 19_500, 24_000, 24_000, 24_000, 24_000, 24_000, 24_000, 19_140)
        var pos = 0
        for (sz in chunkSizes) {
            stream.push(input.copyOfRange(pos, pos + sz))
            pos += sz
        }
        assertEquals(totalIn, pos)
        stream.finish()
        // Repeated finish() is a safe no-op
        stream.finish()

        val reference = dry(input)
        assertEquals(11, windowCalls)
        assertEquals(11, chunks.size)
        assertEquals(List(10) { false } + true, finals)
        assertEquals(reference.size, chunks.sumOf { it.size })

        // Verify every emitted window has intact 8 ms dry joins and non-aliased interior wet samples.
        var outPos = 0
        for ((wIdx, chunk) in chunks.withIndex()) {
            assertEquals("window $wIdx start seam", reference[outPos], chunk.first(), 1e-6f)
            assertEquals("window $wIdx end seam", reference[outPos + chunk.lastIndex], chunk.last(), 1e-6f)
            if (chunk.size > 1000) {
                assertEquals("window $wIdx interior wet", reference[outPos + 500] + 0.05f, chunk[500], 1e-6f)
            }
            outPos += chunk.size
        }
        assertEquals(reference.size, outPos)
    }

    @Test
    fun midStreamSeekCancelDropsRemainingWindowsWithoutStaleTail() {
        var cancelled = false
        val emitted = mutableListOf<FloatArray>()
        val stream = FlashSrPcmStream(
            inputRate = rate,
            isCancelled = { cancelled },
            enhanceWithDry = { _, dry ->
                if (emitted.size == 1) cancelled = true
                dry.copyOf()
            },
        ) { pcm, _ ->
            emitted += pcm
        }
        stream.push(source(75_000))
        stream.finish()
        // Window 0 emitted; window 1 cancelled during enhancement; window 2 and tail suppressed.
        assertEquals(1, emitted.size)
        assertEquals(48_000, emitted.single().size)
    }
}
