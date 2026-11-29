package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTrackQueuedFramesEstimateTest {
    @Test fun estimatesQueuedFramesFromActualWritesAndHead() {
        assertEquals(600L, audioTrackQueuedFramesEstimate(1_000L, 400))
        assertEquals(0L, audioTrackQueuedFramesEstimate(1_000L, 1_000))
        assertEquals(-1L, audioTrackQueuedFramesEstimate(1_000L, 1_001))
    }

    @Test fun handlesSignedAndWrappingPlaybackHead() {
        assertEquals(24L, audioTrackQueuedFramesEstimate(0x8000_0010L, 0x7FFF_FFF8))
        assertEquals(24L, audioTrackQueuedFramesEstimate(0x1_0000_0010L, -8))
        assertEquals(12L, audioTrackQueuedFramesEstimate(0x1_0000_0010L, 4))
    }

    @org.junit.Test
    fun trackPositionStaysMonotonicAcrossUnsignedWrap() {
        val position = AudioTrackFramePosition()
        assertEquals(0x7FFF_FFFFL, position.update(Int.MAX_VALUE))
        assertEquals(0x8000_0000L, position.update(Int.MIN_VALUE))
        assertEquals(0xFFFF_FFFFL, position.update(-1))
        assertEquals(0x1_0000_0002L, position.update(2))
        assertEquals(0x1_0000_0002L, position.update(1))
        assertEquals(0x1_0000_0004L, position.update(4))
    }
}
