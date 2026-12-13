package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaSessionClockPolicyTest {

    @Test
    fun ttsMediaSessionAdvancesAtWallClockRateWithoutDoubleApplyingNarrationSpeed() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "a".repeat(140)),
            ReaderBlock(1, BlockType.PARAGRAPH, "b".repeat(140)),
        )
        val timeline = ChapterTimeline(blocks)

        // At 0.5x, 1.0x, and 2.0x: estimateTimingMs already scales duration to wall-clock ms.
        // MediaSession rate must be 1.0f so after elapsedWallMs == durMs / 2, progress is 50%, not 100%.
        for (speed in listOf(0.5f, 1.0f, 2.0f)) {
            val (startPosMs, durMs) = timeline.estimateTimingMs(activeBlockIndex = 0, speed = speed)
            assertEquals(0L, startPosMs)
            val rate = MediaSessionClockPolicy.ttsMediaSessionRate(isPlaying = true, isPaused = false)
            assertEquals(1.0f, rate, 0.0001f)

            val halfWallMs = durMs / 2L
            val extrapolated = MediaSessionClockPolicy.extrapolatePositionMs(startPosMs, durMs, rate, halfWallMs)
            assertEquals(halfWallMs, extrapolated)
            // Seek fraction round-trip stays consistent with block boundaries.
            val fraction = extrapolated.toFloat() / durMs.toFloat()
            assertEquals(1, timeline.blockIndexForFraction(fraction))
        }

        // Paused state reports rate 0f so position freezes.
        assertEquals(0f, MediaSessionClockPolicy.ttsMediaSessionRate(isPlaying = true, isPaused = true), 0.0001f)
        assertEquals(0f, MediaSessionClockPolicy.ttsMediaSessionRate(isPlaying = false, isPaused = false), 0.0001f)
    }

    @Test
    fun mediaOverlayClockRetainsRecordedAudioPlaybackSpeedIndependently() {
        assertEquals(1.5f, MediaSessionClockPolicy.mediaOverlayMediaSessionRate(true, false, 1.5f), 0.0001f)
        assertEquals(0.5f, MediaSessionClockPolicy.mediaOverlayMediaSessionRate(true, false, 0.5f), 0.0001f)
        assertEquals(0f, MediaSessionClockPolicy.mediaOverlayMediaSessionRate(true, true, 1.5f), 0.0001f)
        // Recorded 20s clip played at 2.0x advances 10s of file position in 5s of wall time.
        assertEquals(10_000L, MediaSessionClockPolicy.extrapolatePositionMs(0L, 20_000L, 2.0f, 5_000L))
    }
}
