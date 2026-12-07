package com.holos.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderCustomPalettePolicyTest {

    @Test
    fun contrastRatioMatchesWcagReferenceBounds() {
        val blackOnWhite = ReaderCustomPalettePolicy.contrastRatio(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        assertEquals(21.0, blackOnWhite, 0.05)

        val sameColor = ReaderCustomPalettePolicy.contrastRatio(0xFF334455.toInt(), 0xFF334455.toInt())
        assertEquals(1.0, sameColor, 0.001)

        val aaa = ReaderCustomPalettePolicy.assessContrast(
            bgArgb = 0xFFF6EFE0.toInt(),
            textArgb = 0xFF2B2219.toInt(),
            accentArgb = 0xFFB06824.toInt(),
        )
        assertEquals(WcagContrastLevel.AAA, aaa.textLevel)
        assertFalse(aaa.isLowTextContrast)

        val low = ReaderCustomPalettePolicy.assessContrast(
            bgArgb = 0xFF222222.toInt(),
            textArgb = 0xFF333333.toInt(),
            accentArgb = 0xFF444444.toInt(),
        )
        assertEquals(WcagContrastLevel.LOW, low.textLevel)
        assertTrue(low.isLowTextContrast)
        assertTrue(low.textRatio < 3.0)
    }

    @Test
    fun hexColorParsingAndFormattingValidatesInput() {
        assertEquals(0xFF1A2B3C.toInt(), ReaderCustomPalettePolicy.parseHexColor("#1a2b3c"))
        assertEquals(0xFF1A2B3C.toInt(), ReaderCustomPalettePolicy.parseHexColor(" 1A2B3C "))
        assertEquals("#1A2B3C", ReaderCustomPalettePolicy.formatHexColor(0x001A2B3C))
        assertNull(ReaderCustomPalettePolicy.parseHexColor("#12345"))
        assertNull(ReaderCustomPalettePolicy.parseHexColor("#ZZZZZZ"))
        assertNull(ReaderCustomPalettePolicy.parseHexColor(""))
        assertNull(ReaderCustomPalettePolicy.parseHexColor(null))
    }

    @Test
    fun buildCustomUiPaletteDerivesDarkAndLightSurfaces() {
        val darkPal = ReaderCustomPalettePolicy.buildCustomUiPalette(
            bgArgb = 0xFF101820.toInt(),
            textArgb = 0xFFF2F5F8.toInt(),
            accentArgb = 0xFF5DA9FF.toInt(),
        )
        assertTrue(darkPal.isDark)
        assertEquals(0xFF101820.toInt(), darkPal.canvasBg)
        assertEquals(0xFFF2F5F8.toInt(), darkPal.primaryText)
        assertEquals(0xFF5DA9FF.toInt(), darkPal.accentBlue)
        assertEquals(darkPal.primaryText, darkPal.playBtnBg)
        assertEquals(darkPal.canvasBg, darkPal.playBtnFg)

        val lightPal = ReaderCustomPalettePolicy.buildCustomUiPalette(
            bgArgb = 0xFFFDF8EC.toInt(),
            textArgb = 0xFF1E1A16.toInt(),
            accentArgb = 0xFF9E5210.toInt(),
        )
        assertFalse(lightPal.isDark)
        assertEquals(0xFFFDF8EC.toInt(), lightPal.canvasBg)
        assertEquals(0xFF1E1A16.toInt(), lightPal.primaryText)
        assertEquals(0xFF9E5210.toInt(), lightPal.accentBlue)
    }

    @Test
    fun boundedDecodeSampleSizeKeepsLargeImagesWithinLimit() {
        assertEquals(1, ReaderCustomPalettePolicy.computeSampleSize(800, 600, 1600))
        assertEquals(1, ReaderCustomPalettePolicy.computeSampleSize(1600, 1200, 1600))
        assertEquals(2, ReaderCustomPalettePolicy.computeSampleSize(3200, 2400, 1600))
        assertEquals(4, ReaderCustomPalettePolicy.computeSampleSize(6400, 4800, 1600))
        assertEquals(1, ReaderCustomPalettePolicy.computeSampleSize(0, 0, 1600))
    }

    @Test
    fun dimmingScrimClampsRangeAndPreservesCanvasRgb() {
        val zero = ReaderCustomPalettePolicy.dimmingScrimArgb(0xFFF6EFE0.toInt(), -25)
        assertEquals(0x00F6EFE0, zero)

        val max = ReaderCustomPalettePolicy.dimmingScrimArgb(0xFFF6EFE0.toInt(), 150)
        val maxAlpha = (max ushr 24) and 0xFF
        assertEquals(230, maxAlpha) // 90% of 255 = 229.5 -> 230
        assertEquals(0x00F6EFE0, max and 0x00FFFFFF)
    }

    @Test
    fun backgroundModeParsesKnownKeysAndFallsBackToNone() {
        assertEquals(ReaderBackgroundMode.TEXTURE_PAPER, ReaderBackgroundMode.fromKey("TEXTURE_PAPER"))
        assertEquals(ReaderBackgroundMode.LOCAL_IMAGE, ReaderBackgroundMode.fromKey("local_image"))
        assertEquals(ReaderBackgroundMode.NONE, ReaderBackgroundMode.fromKey("unknown"))
        assertEquals(ReaderBackgroundMode.NONE, ReaderBackgroundMode.fromKey(null))
        assertTrue(ReaderBackgroundMode.TEXTURE_LINEN.isTexture)
        assertFalse(ReaderBackgroundMode.LOCAL_IMAGE.isTexture)
        assertNotNull(ReaderBackgroundMode.TEXTURE_PARCHMENT)
    }

    @Test
    fun dialogueTextColorLiftsDarkSwatchOnDarkCanvasAndPreservesReadableSwatches() {
        val darkCanvas = 0xFF1A1B1E.toInt()
        val lightCanvas = 0xFFFFFFFF.toInt()

        // Default 0 stays 0
        assertEquals(0, ReaderCustomPalettePolicy.resolveReadableDialogueTextColor(0, darkCanvas, isDark = true))

        // Dark-on-dark swatch (#112233) must be lifted to >= 4.5:1 contrast on dark canvas
        val lifted = ReaderCustomPalettePolicy.resolveReadableDialogueTextColor(0xFF112233.toInt(), darkCanvas, isDark = true)
        assertTrue(ReaderCustomPalettePolicy.contrastRatio(lifted, darkCanvas) >= 4.5)

        // Already-readable blue swatch on dark canvas stays unchanged
        val readableDark = ReaderCustomPalettePolicy.resolveReadableDialogueTextColor(0xFF60A5FA.toInt(), darkCanvas, isDark = true)
        assertEquals(0xFF60A5FA.toInt(), readableDark)

        // Bright yellow swatch on light canvas is darkened to >= 4.5:1 contrast
        val darkenedLight = ReaderCustomPalettePolicy.resolveReadableDialogueTextColor(0xFFFACC15.toInt(), lightCanvas, isDark = false)
        assertTrue(ReaderCustomPalettePolicy.contrastRatio(darkenedLight, lightCanvas) >= 4.5)

        // Dark dialogue background tint is lifted on dark canvas
        val bgRgb = ReaderCustomPalettePolicy.resolveDialogueHighlightBaseRgb(0xFF334455.toInt(), isDark = true)
        assertTrue(ReaderCustomPalettePolicy.relativeLuminance((0xFF shl 24) or bgRgb) > 0.15)
    }
}
