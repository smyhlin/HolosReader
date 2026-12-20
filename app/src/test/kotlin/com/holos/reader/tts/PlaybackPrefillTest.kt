package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPrefillTest {
    @Test
    fun lowWaterAndRefillUseTheOutputRateForEachRoute() {
        for (rate in listOf(24_000, 44_100, 48_000)) {
            val buffer = PlaybackPrefill<String>(rate, 1200)
            val written = 2L * rate
            assertFalse(buffer.trackDrained(written, written - rate / 10))
            assertFalse(buffer.trackDrained(written, written - rate / 20))
            assertFalse(buffer.trackDrained(written, written - 1))
            assertTrue(buffer.trackDrained(written, written))
            assertFalse(buffer.trackDrained(written, written + 1))

            buffer.add("short", rate / 2)
            assertFalse(buffer.ready)
            buffer.add("enough", rate)
            assertTrue(buffer.ready)
        }
    }

    @Test
    fun refillPreservesMixedRoutePcmAndRepeatedBlockBoundariesInOrder() {
        val buffer = PlaybackPrefill<String>(48_000, 1200)
        buffer.add("Holos PCM", 14_400)
        buffer.add("Supertonic PCM", 24_000)
        buffer.add("block end")
        assertFalse(buffer.ready)
        buffer.add("A–B replay PCM", 24_000)
        assertTrue(buffer.ready)
        assertEquals(listOf("Holos PCM", "Supertonic PCM", "block end", "A–B replay PCM"), buffer.packets)
        buffer.clear()
        assertEquals(0, buffer.frames)
        assertTrue(buffer.packets.isEmpty())
    }

    @Test
    fun blockEndFlushesStartupBufferBeforeResettingMarkerAndPreservesRecoveryOrder() {
        val events = mutableListOf<String>()
        val startupBuffer = PlaybackPrefill<PlaybackPacket>(24_000, 1200)
        startupBuffer.add(PlaybackPacket.Audio(0, FloatArray(12_000)), 12_000)
        val blockEnd = PlaybackPacket.BlockEnd(0, 12_000L)

        // Startup: flush buffered pass first, then reset marker so pass 2 emits a new marker.
        assertTrue(
            consumeBufferedBlockEnd(
                packet = blockEnd,
                recovering = false,
                playbackStarted = false,
                prebuffer = startupBuffer,
                flushPrebuffer = {
                    events.add("flush")
                    true
                },
                resetLastEnqueuedBlock = { events.add("reset") },
            ),
        )
        assertEquals(listOf("flush", "reset"), events)
        assertEquals(1, startupBuffer.packets.size)

        // Failed startup flush: stop immediately without resetting marker state.
        events.clear()
        assertFalse(
            consumeBufferedBlockEnd(
                packet = blockEnd,
                recovering = false,
                playbackStarted = false,
                prebuffer = startupBuffer,
                flushPrebuffer = {
                    events.add("flush-fail")
                    false
                },
                resetLastEnqueuedBlock = { events.add("reset") },
            ),
        )
        assertEquals(listOf("flush-fail"), events)

        // Recovery: append BlockEnd behind buffered audio without flushing or resetting early.
        events.clear()
        val recoveryBuffer = PlaybackPrefill<PlaybackPacket>(24_000, 1200)
        recoveryBuffer.add(PlaybackPacket.Audio(0, FloatArray(6_000)), 6_000)
        assertTrue(
            consumeBufferedBlockEnd(
                packet = blockEnd,
                recovering = true,
                playbackStarted = false,
                prebuffer = recoveryBuffer,
                flushPrebuffer = {
                    events.add("flush")
                    true
                },
                resetLastEnqueuedBlock = { events.add("reset") },
            ),
        )
        assertTrue(events.isEmpty())
        assertEquals(2, recoveryBuffer.packets.size)
        assertTrue(recoveryBuffer.packets[0] is PlaybackPacket.Audio)
        assertEquals(blockEnd, recoveryBuffer.packets[1])

        // Steady state: reset immediately without flushing.
        events.clear()
        assertTrue(
            consumeBufferedBlockEnd(
                packet = blockEnd,
                recovering = false,
                playbackStarted = true,
                prebuffer = recoveryBuffer,
                flushPrebuffer = {
                    events.add("flush")
                    true
                },
                resetLastEnqueuedBlock = { events.add("reset") },
            ),
        )
        assertEquals(listOf("reset"), events)
    }
}
