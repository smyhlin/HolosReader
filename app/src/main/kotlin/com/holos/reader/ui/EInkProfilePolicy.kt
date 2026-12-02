package com.holos.reader.ui

import android.view.KeyEvent

enum class HardwarePageKeyAction {
    NONE,
    NEXT_PAGE,
    PREVIOUS_PAGE,
    NEXT_CHAPTER,
    PREVIOUS_CHAPTER,
}

data class HardwareKeyDecision(
    val action: HardwarePageKeyAction,
    val consumed: Boolean,
    val throttled: Boolean = false,
    val nextAcceptedMs: Long = 0L,
)

/**
 * Pure-Kotlin software policy for the low-motion e-ink reading profile and hardware page controls (#225).
 *
 * Software scope (verified on standard Android phones & AVDs):
 * - High-contrast pure monochrome palette (#FFFFFF canvas, #000000 ink, zero translucency/dithering).
 * - Disables motion/fade animations (scroll animations, word-highlight alpha animator, chapter pull physics).
 * - Suppresses unnecessary whole-screen redraws during stationary reading and narration word ticks.
 * - Configurable hardware page turn keys (Volume Up/Down, Page Up/Down, Space, D-pad) with held-key
 *   repeat throttling, RTL awareness, and safe media-volume coexistence while audio is actively playing.
 * - Static >=48dp Prev/Next page buttons as TalkBack / non-gesture alternatives.
 *
 * Note: Vendor-specific physical e-ink display waveform/refresh APIs remain explicitly out-of-scope
 * for software-only acceptance and require physical e-ink hardware qualification.
 */
object EInkProfilePolicy {
    const val EINK_REPEAT_THROTTLE_MS = 240L
    const val STANDARD_REPEAT_THROTTLE_MS = 140L

    /** High-contrast 21:1 pure monochrome light palette tailored for e-ink and glare-free reading. */
    fun buildEInkPalette(): UiPalette = UiPalette(
        isDark = false,
        canvasBg = 0xFFFFFFFF.toInt(),
        sheetBg = 0xFFFFFFFF.toInt(),
        cardBg = 0xFFF2F2F2.toInt(),
        activeCardBg = 0xFFE0E0E0.toInt(),
        inlineHighlightBg = 0x26000000,
        primaryText = 0xFF000000.toInt(),
        secondaryText = 0xFF1F1F1F.toInt(),
        mutedText = 0xFF424242.toInt(),
        playBtnBg = 0xFF000000.toInt(),
        playBtnFg = 0xFFFFFFFF.toInt(),
        accentBlue = 0xFF000000.toInt(),
        divider = 0xFF000000.toInt(),
        handleColor = 0xFF000000.toInt(),
    )

    fun effectiveReduceMotion(
        eInkModeEnabled: Boolean,
        reduceMotionPref: Boolean,
        systemAnimatorScale: Float = 1f,
    ): Boolean = eInkModeEnabled || reduceMotionPref || systemAnimatorScale <= 0f

    fun shouldAnimateWordHighlight(
        eInkModeEnabled: Boolean,
        reduceMotion: Boolean,
    ): Boolean = !eInkModeEnabled && !reduceMotion

    /**
     * In e-ink mode, skip per-word in-place redraws within the same stationary block so narration
     * highlights at block granularity rather than flashing the screen on every spoken word.
     */
    fun shouldSuppressStationaryWordRedraw(
        eInkModeEnabled: Boolean,
        sameActiveBlock: Boolean,
    ): Boolean = eInkModeEnabled && sameActiveBlock

    fun shouldShowStaticPageControls(
        eInkModeEnabled: Boolean,
        staticControlsPref: Boolean,
        layoutMode: ReaderLayoutMode,
        talkBackEnabled: Boolean = false,
    ): Boolean = when {
        eInkModeEnabled && staticControlsPref -> true
        layoutMode.isPaginated && (staticControlsPref || talkBackEnabled) -> true
        else -> false
    }

    fun repeatThrottleMs(eInkModeEnabled: Boolean): Long =
        if (eInkModeEnabled) EINK_REPEAT_THROTTLE_MS else STANDARD_REPEAT_THROTTLE_MS

    fun resolveHardwareKeyAction(
        keyCode: Int,
        repeatCount: Int,
        nowMs: Long,
        lastAcceptedMs: Long,
        eInkModeEnabled: Boolean,
        volumeKeyScroll: Boolean,
        volumeKeysInverted: Boolean,
        isAudioActivelyPlaying: Boolean,
        isPaginated: Boolean,
        isRtl: Boolean,
        hasModifier: Boolean,
        isShiftPressed: Boolean = false,
    ): HardwareKeyDecision {
        val rawAction = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP -> {
                val volumeTurnActive = volumeKeyScroll || eInkModeEnabled
                // Never hijack volume keys while TTS audio is actively playing so system media volume works.
                if (!volumeTurnActive || isAudioActivelyPlaying) {
                    return HardwareKeyDecision(HardwarePageKeyAction.NONE, consumed = false, nextAcceptedMs = lastAcceptedMs)
                }
                val isDown = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                val forward = if (volumeKeysInverted) !isDown else isDown
                if (forward) HardwarePageKeyAction.NEXT_PAGE else HardwarePageKeyAction.PREVIOUS_PAGE
            }
            KeyEvent.KEYCODE_PAGE_DOWN -> HardwarePageKeyAction.NEXT_PAGE
            KeyEvent.KEYCODE_PAGE_UP -> HardwarePageKeyAction.PREVIOUS_PAGE
            KeyEvent.KEYCODE_SPACE -> {
                if (isPaginated || eInkModeEnabled) {
                    if (isShiftPressed) HardwarePageKeyAction.PREVIOUS_PAGE else HardwarePageKeyAction.NEXT_PAGE
                } else {
                    HardwarePageKeyAction.NONE
                }
            }
            KeyEvent.KEYCODE_LEFT_BRACKET ->
                if (isRtl) HardwarePageKeyAction.NEXT_CHAPTER else HardwarePageKeyAction.PREVIOUS_CHAPTER
            KeyEvent.KEYCODE_RIGHT_BRACKET ->
                if (isRtl) HardwarePageKeyAction.PREVIOUS_CHAPTER else HardwarePageKeyAction.NEXT_CHAPTER
            KeyEvent.KEYCODE_DPAD_LEFT -> when {
                hasModifier -> if (isRtl) HardwarePageKeyAction.NEXT_CHAPTER else HardwarePageKeyAction.PREVIOUS_CHAPTER
                isPaginated || eInkModeEnabled -> if (isRtl) HardwarePageKeyAction.NEXT_PAGE else HardwarePageKeyAction.PREVIOUS_PAGE
                else -> HardwarePageKeyAction.NONE
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> when {
                hasModifier -> if (isRtl) HardwarePageKeyAction.PREVIOUS_CHAPTER else HardwarePageKeyAction.NEXT_CHAPTER
                isPaginated || eInkModeEnabled -> if (isRtl) HardwarePageKeyAction.PREVIOUS_PAGE else HardwarePageKeyAction.NEXT_PAGE
                else -> HardwarePageKeyAction.NONE
            }
            else -> HardwarePageKeyAction.NONE
        }

        if (rawAction == HardwarePageKeyAction.NONE) {
            return HardwareKeyDecision(HardwarePageKeyAction.NONE, consumed = false, nextAcceptedMs = lastAcceptedMs)
        }

        // Throttle held/repeated keys so holding a hardware key steps smoothly without runaway skipping.
        if (repeatCount > 0) {
            val throttle = repeatThrottleMs(eInkModeEnabled)
            if (lastAcceptedMs > 0L && (nowMs - lastAcceptedMs) < throttle) {
                return HardwareKeyDecision(
                    action = HardwarePageKeyAction.NONE,
                    consumed = true,
                    throttled = true,
                    nextAcceptedMs = lastAcceptedMs,
                )
            }
        }

        return HardwareKeyDecision(
            action = rawAction,
            consumed = true,
            throttled = false,
            nextAcceptedMs = nowMs,
        )
    }
}
