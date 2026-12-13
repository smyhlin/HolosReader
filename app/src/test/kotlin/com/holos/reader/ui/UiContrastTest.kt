package com.holos.reader.ui

import com.holos.reader.tts.ReaderTheme
import org.junit.Assert.assertTrue
import org.junit.Test

class UiContrastTest {
    @Test
    fun libraryCopyAndSelectedLabelsMeetNormalTextContrast() {
        for (theme in ReaderTheme.entries) {
            val p = UiTheme.palette(theme)
            readable(p.secondaryText, p.cardBg)
            readable(p.secondaryText, p.canvasBg)
            readable(onAccentColor(p.accentBlue), p.accentBlue)
        }
        for (accent in intArrayOf(0xfffaff30.toInt(), 0xff110832.toInt(), 0xff757575.toInt(), 0xff767676.toInt())) {
            readable(onAccentColor(accent), accent)
        }
    }

    private fun readable(text: Int, surface: Int) {
        val ratio = ReaderCustomPalettePolicy.contrastRatio(text, surface)
        assertTrue("${text.toUInt().toString(16)} on ${surface.toUInt().toString(16)}: $ratio", ratio >= 4.5)
    }
}
