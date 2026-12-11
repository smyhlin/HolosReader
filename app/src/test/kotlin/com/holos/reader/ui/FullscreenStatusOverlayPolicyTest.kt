package com.holos.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenStatusOverlayPolicyTest {
    @Test
    fun visibilityRequiresFullscreenOptInAndHiddenChrome() {
        assertFalse(FullscreenStatusOverlayPolicy.shouldShow(fullscreenMode = true, overlayEnabled = false, chromeVisible = false))
        assertFalse(FullscreenStatusOverlayPolicy.shouldShow(fullscreenMode = false, overlayEnabled = true, chromeVisible = false))
        assertFalse(FullscreenStatusOverlayPolicy.shouldShow(fullscreenMode = true, overlayEnabled = true, chromeVisible = true))
        assertTrue(FullscreenStatusOverlayPolicy.shouldShow(fullscreenMode = true, overlayEnabled = true, chromeVisible = false))
    }

    @Test
    fun formatsBatteryPercentCompactLabelAndAccessibilityDescription() {
        assertNull(FullscreenStatusOverlayPolicy.computeBatteryPercent(-1, 100))
        assertNull(FullscreenStatusOverlayPolicy.computeBatteryPercent(50, 0))
        assertEquals(84, FullscreenStatusOverlayPolicy.computeBatteryPercent(84, 100))
        assertEquals(100, FullscreenStatusOverlayPolicy.computeBatteryPercent(120, 100))

        assertEquals("13:45 · 84%", FullscreenStatusOverlayPolicy.formatCompactStatus("13:45", 84, isCharging = false))
        assertEquals("13:45 · ⚡84%", FullscreenStatusOverlayPolicy.formatCompactStatus("13:45", 84, isCharging = true))
        assertEquals("13:45", FullscreenStatusOverlayPolicy.formatCompactStatus("13:45", null, isCharging = false))

        assertEquals(
            "Time 13:45, Battery 84 percent, charging",
            FullscreenStatusOverlayPolicy.formatAccessibilityDescription("13:45", 84, isCharging = true, english = true),
        )
        assertEquals(
            "Час 13:45, Заряд 84 відсотків",
            FullscreenStatusOverlayPolicy.formatAccessibilityDescription("13:45", 84, isCharging = false, english = false),
        )
    }
}
