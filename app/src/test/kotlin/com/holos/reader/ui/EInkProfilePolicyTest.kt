package com.holos.reader.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkProfilePolicyTest {

    @Test
    fun eInkPaletteIsHighContrastMonochromeAndReducesMotion() {
        val palette = EInkProfilePolicy.buildEInkPalette()
        assertFalse(palette.isDark)
        assertEquals(0xFFFFFFFF.toInt(), palette.canvasBg)
        assertEquals(0xFF000000.toInt(), palette.primaryText)
        assertEquals(0xFF000000.toInt(), palette.accentBlue)

        assertTrue(EInkProfilePolicy.effectiveReduceMotion(eInkModeEnabled = true, reduceMotionPref = false, systemAnimatorScale = 1f))
        assertFalse(EInkProfilePolicy.shouldAnimateWordHighlight(eInkModeEnabled = true, reduceMotion = false))
        assertTrue(EInkProfilePolicy.shouldSuppressStationaryWordRedraw(eInkModeEnabled = true, sameActiveBlock = true))
        assertFalse(EInkProfilePolicy.shouldSuppressStationaryWordRedraw(eInkModeEnabled = false, sameActiveBlock = true))
    }

    @Test
    fun hardwareVolumeKeysTurnPagesWhenIdleAndYieldToSystemVolumeDuringActiveAudio() {
        val idleDown = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 0,
            nowMs = 1000L,
            lastAcceptedMs = 0L,
            eInkModeEnabled = true,
            volumeKeyScroll = false,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = false,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertTrue(idleDown.consumed)
        assertEquals(HardwarePageKeyAction.NEXT_PAGE, idleDown.action)

        val invertedDown = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 0,
            nowMs = 1500L,
            lastAcceptedMs = 1000L,
            eInkModeEnabled = true,
            volumeKeyScroll = false,
            volumeKeysInverted = true,
            isAudioActivelyPlaying = false,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertTrue(invertedDown.consumed)
        assertEquals(HardwarePageKeyAction.PREVIOUS_PAGE, invertedDown.action)

        // When audio is actively playing, volume keys MUST NOT be hijacked.
        val duringAudio = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 0,
            nowMs = 2000L,
            lastAcceptedMs = 1500L,
            eInkModeEnabled = true,
            volumeKeyScroll = true,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = true,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertFalse(duringAudio.consumed)
        assertEquals(HardwarePageKeyAction.NONE, duringAudio.action)
    }

    @Test
    fun heldKeyRepeatIsThrottledWithoutLeakingToSystem() {
        val first = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 0,
            nowMs = 1000L,
            lastAcceptedMs = 0L,
            eInkModeEnabled = true,
            volumeKeyScroll = true,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = false,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertEquals(HardwarePageKeyAction.NEXT_PAGE, first.action)

        // Rapid repeat 50ms later is consumed & throttled (no runaway page skip, no volume leak).
        val tooSoon = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 1,
            nowMs = 1050L,
            lastAcceptedMs = first.nextAcceptedMs,
            eInkModeEnabled = true,
            volumeKeyScroll = true,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = false,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertTrue(tooSoon.consumed)
        assertTrue(tooSoon.throttled)
        assertEquals(HardwarePageKeyAction.NONE, tooSoon.action)

        // Repeat after 250ms (>= EINK_REPEAT_THROTTLE_MS) advances cleanly.
        val accepted = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 2,
            nowMs = 1260L,
            lastAcceptedMs = tooSoon.nextAcceptedMs,
            eInkModeEnabled = true,
            volumeKeyScroll = true,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = false,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertTrue(accepted.consumed)
        assertFalse(accepted.throttled)
        assertEquals(HardwarePageKeyAction.NEXT_PAGE, accepted.action)
    }

    @Test
    fun dpadNavigationRespectsRtlAndStaticControlsVisibilityForTalkBack() {
        val rtlLeft = EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = KeyEvent.KEYCODE_DPAD_LEFT,
            repeatCount = 0,
            nowMs = 1000L,
            lastAcceptedMs = 0L,
            eInkModeEnabled = false,
            volumeKeyScroll = false,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = false,
            isPaginated = true,
            isRtl = true,
            hasModifier = false,
        )
        assertEquals(HardwarePageKeyAction.NEXT_PAGE, rtlLeft.action)

        assertTrue(
            EInkProfilePolicy.shouldShowStaticPageControls(
                eInkModeEnabled = true,
                staticControlsPref = true,
                layoutMode = ReaderLayoutMode.SCROLL,
                talkBackEnabled = false,
            ),
        )
        assertTrue(
            EInkProfilePolicy.shouldShowStaticPageControls(
                eInkModeEnabled = false,
                staticControlsPref = false,
                layoutMode = ReaderLayoutMode.PAGINATED,
                talkBackEnabled = true,
            ),
        )
        assertFalse(
            EInkProfilePolicy.shouldShowStaticPageControls(
                eInkModeEnabled = false,
                staticControlsPref = false,
                layoutMode = ReaderLayoutMode.SCROLL,
                talkBackEnabled = false,
            ),
        )
    }
}
