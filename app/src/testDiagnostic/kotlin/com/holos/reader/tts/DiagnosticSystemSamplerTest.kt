package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSystemSamplerTest {
    @Test fun cpuTimeBecomesProcessCoreEquivalentsRatherThanPercent() {
        assertEquals(1_500L, cpuCoreEquivalentsMilli(30L, 3_030L, 2_000_000_000L))
        assertEquals(500L, cpuCoreEquivalentsMilli(30L, 1_030L, 2_000_000_000L))
        assertEquals(0L, cpuCoreEquivalentsMilli(30L, 30L, 2_000_000_000L))
        assertEquals(-1L, cpuCoreEquivalentsMilli(30L, 20L, 2_000_000_000L))
        assertEquals(-1L, cpuCoreEquivalentsMilli(-1L, 20L, 2_000_000_000L))
        assertEquals(-1L, cpuCoreEquivalentsMilli(30L, 30L, 0L))
    }

    @Test fun headroomRejectsUnsupportedValuesButAllowsAboveOne() {
        assertEquals(-1L, thermalHeadroomMilli(Float.NaN))
        assertEquals(-1L, thermalHeadroomMilli(Float.POSITIVE_INFINITY))
        assertEquals(-1L, thermalHeadroomMilli(-0.1f))
        assertEquals(1_250L, thermalHeadroomMilli(1.25f))
    }

    @Test fun headroomRateLimitUsesMonotonicTimeAndIsNotPerPlaybackRun() {
        val gate = ThermalHeadroomGate()
        assertTrue(gate.claim(2L))
        assertFalse(gate.claim(2L))
        assertFalse(gate.claim(10_000_000_001L))
        assertTrue(gate.claim(10_000_000_002L))
        assertFalse(gate.claim(19_000_000_000L))
    }
}
