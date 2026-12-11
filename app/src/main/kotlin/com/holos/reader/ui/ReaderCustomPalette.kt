package com.holos.reader.ui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class WcagContrastLevel {
    AAA,
    AA,
    LARGE_TEXT,
    LOW,
}

data class ContrastAssessment(
    val textRatio: Double,
    val textLevel: WcagContrastLevel,
    val accentRatio: Double,
    val accentLevel: WcagContrastLevel,
) {
    val isLowTextContrast: Boolean
        get() = textLevel == WcagContrastLevel.LOW || textLevel == WcagContrastLevel.LARGE_TEXT
}

enum class ReaderBackgroundMode(val key: String) {
    NONE("NONE"),
    TEXTURE_PAPER("TEXTURE_PAPER"),
    TEXTURE_LINEN("TEXTURE_LINEN"),
    TEXTURE_PARCHMENT("TEXTURE_PARCHMENT"),
    LOCAL_IMAGE("LOCAL_IMAGE");

    val isTexture: Boolean
        get() = this == TEXTURE_PAPER || this == TEXTURE_LINEN || this == TEXTURE_PARCHMENT

    companion object {
        fun fromKey(raw: String?): ReaderBackgroundMode =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: NONE
    }
}

/**
 * Pure-Kotlin color, WCAG 2.1 contrast, palette derivation, and bounded-decode math
 * for Reader-only custom palettes and backgrounds (#175).
 */
object ReaderCustomPalettePolicy {
    const val DEFAULT_CUSTOM_BG: Int = 0xFFF6EFE0.toInt()
    const val DEFAULT_CUSTOM_TEXT: Int = 0xFF2B2219.toInt()
    const val DEFAULT_CUSTOM_ACCENT: Int = 0xFFB06824.toInt()

    const val DEFAULT_DIMMING_PERCENT: Int = 55
    const val MIN_DIMMING_PERCENT: Int = 0
    const val MAX_DIMMING_PERCENT: Int = 90
    const val DIMMING_STEP_PERCENT: Int = 5

    const val MAX_IMPORT_BYTES: Long = 20L * 1024L * 1024L
    const val MAX_DECODE_DIMENSION_PX: Int = 1600
    const val MAX_SOURCE_PIXELS: Long = 64_000_000L

    fun opaque(argb: Int): Int = (0xFF shl 24) or (argb and 0x00FFFFFF)

    fun parseHexColor(raw: String?): Int? {
        val cleaned = raw?.trim()?.removePrefix("#") ?: return null
        if (cleaned.length != 6) return null
        val rgb = cleaned.toIntOrNull(16) ?: return null
        return opaque(rgb)
    }

    fun formatHexColor(argb: Int): String =
        String.format(java.util.Locale.US, "#%06X", argb and 0x00FFFFFF)

    fun relativeLuminance(argb: Int): Double {
        val r = linearize(((argb ushr 16) and 0xFF) / 255.0)
        val g = linearize(((argb ushr 8) and 0xFF) / 255.0)
        val b = linearize((argb and 0xFF) / 255.0)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun linearize(channel: Double): Double =
        if (channel <= 0.04045) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
        val l1 = relativeLuminance(fgArgb)
        val l2 = relativeLuminance(bgArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    fun classifyContrast(ratio: Double): WcagContrastLevel = when {
        ratio >= 7.0 -> WcagContrastLevel.AAA
        ratio >= 4.5 -> WcagContrastLevel.AA
        ratio >= 3.0 -> WcagContrastLevel.LARGE_TEXT
        else -> WcagContrastLevel.LOW
    }

    fun assessContrast(bgArgb: Int, textArgb: Int, accentArgb: Int): ContrastAssessment {
        val bg = opaque(bgArgb)
        val textRatio = contrastRatio(opaque(textArgb), bg)
        val accentRatio = contrastRatio(opaque(accentArgb), bg)
        return ContrastAssessment(
            textRatio = textRatio,
            textLevel = classifyContrast(textRatio),
            accentRatio = accentRatio,
            accentLevel = classifyContrast(accentRatio),
        )
    }

    fun blendArgb(fromArgb: Int, toArgb: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val r1 = (fromArgb ushr 16) and 0xFF
        val g1 = (fromArgb ushr 8) and 0xFF
        val b1 = fromArgb and 0xFF
        val r2 = (toArgb ushr 16) and 0xFF
        val g2 = (toArgb ushr 8) and 0xFF
        val b2 = toArgb and 0xFF
        val r = (r1 * inv + r2 * t).roundToInt().coerceIn(0, 255)
        val g = (g1 * inv + g2 * t).roundToInt().coerceIn(0, 255)
        val b = (b1 * inv + b2 * t).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun withAlpha(argb: Int, alpha: Int): Int =
        ((alpha.coerceIn(0, 255) shl 24) or (argb and 0x00FFFFFF))

    fun buildCustomUiPalette(bgArgb: Int, textArgb: Int, accentArgb: Int): UiPalette {
        val bg = opaque(bgArgb)
        val text = opaque(textArgb)
        val accent = opaque(accentArgb)
        val isDark = relativeLuminance(bg) < 0.179
        val liftTarget = if (isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val sheetBg = blendArgb(bg, liftTarget, if (isDark) 0.05f else 0.02f)
        val cardBg = blendArgb(bg, liftTarget, if (isDark) 0.10f else 0.06f)
        val activeCardBg = blendArgb(bg, liftTarget, if (isDark) 0.15f else 0.10f)
        val secondaryText = blendArgb(text, bg, 0.30f)
        val mutedText = blendArgb(text, bg, 0.50f)
        val handleColor = blendArgb(text, bg, 0.58f)
        val divider = if (isDark) 0x24FFFFFF else 0x1F000000
        val inlineHighlightBg = withAlpha(accent, if (isDark) 0x30 else 0x24)
        return UiPalette(
            isDark = isDark,
            canvasBg = bg,
            sheetBg = sheetBg,
            cardBg = cardBg,
            activeCardBg = activeCardBg,
            inlineHighlightBg = inlineHighlightBg,
            primaryText = text,
            secondaryText = secondaryText,
            mutedText = mutedText,
            playBtnBg = text,
            playBtnFg = bg,
            accentBlue = accent,
            divider = divider,
            handleColor = handleColor,
        )
    }

    fun clampDimming(percent: Int): Int =
        percent.coerceIn(MIN_DIMMING_PERCENT, MAX_DIMMING_PERCENT)

    fun dimmingScrimArgb(canvasBgArgb: Int, dimmingPercent: Int): Int {
        val clamped = clampDimming(dimmingPercent)
        val alpha = ((clamped / 100f) * 255f).roundToInt().coerceIn(0, 255)
        return withAlpha(canvasBgArgb, alpha)
    }

    /**
     * Computes power-of-two BitmapFactory.Options.inSampleSize so decoded dimensions stay bounded.
     */
    fun computeSampleSize(srcWidth: Int, srcHeight: Int, maxDimPx: Int = MAX_DECODE_DIMENSION_PX): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDimPx <= 0) return 1
        var sample = 1
        var w = srcWidth
        var h = srcHeight
        while (w / 2 >= maxDimPx || h / 2 >= maxDimPx) {
            sample *= 2
            w /= 2
            h /= 2
        }
        return sample
    }

    /**
     * Resolves a saved dialogue text color against the active reader canvas so it never renders
     * unreadable dark-on-dark or washed-out light-on-light text (targets WCAG AA >= 4.5:1).
     */
    fun resolveReadableDialogueTextColor(savedColor: Int, canvasBgArgb: Int, isDark: Boolean): Int {
        if (savedColor == 0) return 0
        val bg = opaque(canvasBgArgb)
        val raw = opaque(savedColor)
        val candidate = if (isDark) {
            raw
        } else if (relativeLuminance(raw) > 0.25) {
            val r = (((raw ushr 16) and 0xFF) * 0.62f).toInt().coerceIn(0, 255)
            val g = (((raw ushr 8) and 0xFF) * 0.62f).toInt().coerceIn(0, 255)
            val b = ((raw and 0xFF) * 0.62f).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        } else {
            raw
        }
        if (contrastRatio(candidate, bg) >= 4.5) return candidate
        val target = if (isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        var lo = 0f
        var hi = 1f
        var best = target
        repeat(12) {
            val mid = (lo + hi) * 0.5f
            val blended = blendArgb(candidate, target, mid)
            if (contrastRatio(blended, bg) >= 4.5) {
                best = blended
                hi = mid
            } else {
                lo = mid
            }
        }
        return best
    }

    /**
     * Prevents very dark custom dialogue background tints from appearing muddy on dark canvases.
     */
    fun resolveDialogueHighlightBaseRgb(rawBgArgb: Int, isDark: Boolean): Int {
        val op = opaque(rawBgArgb)
        val adjusted = if (isDark && relativeLuminance(op) < 0.15) {
            blendArgb(op, 0xFFFFFFFF.toInt(), 0.45f)
        } else {
            op
        }
        return adjusted and 0x00FFFFFF
    }
}
