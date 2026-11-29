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
}
