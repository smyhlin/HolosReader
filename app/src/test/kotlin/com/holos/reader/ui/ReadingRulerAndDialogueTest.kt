package com.holos.reader.ui

import com.holos.reader.epub.PortableLibraryBackup
import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.VoiceRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingRulerAndDialogueTest {

    @Test
    fun emAndEnDashDialogueHighlightsOnlySpokenSpansLeavingAttributionPlain() {
        val emSimple = "— Привіт, друже! Як твої справи?"
        val emSpans = UkrainianDialogueSpanDetector.detectSpokenSpans(emSimple)
        assertEquals(1, emSpans.size)
        assertEquals(emSimple, emSimple.substring(emSpans[0].start, emSpans[0].end))

        val enAttr = "– Ти готова? – запитала Олена."
        val enSpans = UkrainianDialogueSpanDetector.detectSpokenSpans(enAttr)
        assertEquals(1, enSpans.size)
        assertEquals("– Ти готова?", enAttr.substring(enSpans[0].start, enSpans[0].end))
        assertFalse(enAttr.substring(enSpans[0].start, enSpans[0].end).contains("запитала"))
    }

    @Test
    fun attributionInterruptedDashDialogueHighlightsBothSpokenHalves() {
        val text = "— Привіт, — тихо сказав Тарас, — я радий тебе бачити!"
        val spans = UkrainianDialogueSpanDetector.detectSpokenSpans(text)
        assertEquals(2, spans.size)
        assertEquals("— Привіт,", text.substring(spans[0].start, spans[0].end))
        assertEquals("— я радий тебе бачити!", text.substring(spans[1].start, spans[1].end))

        val between = text.substring(spans[0].end, spans[1].start)
        assertTrue("Attribution should remain unstyled between spans: '$between'", between.contains("тихо сказав Тарас"))
    }

    @Test
    fun inlineRhetoricalDashInsideDialogueStaysSingleSpokenSpan() {
        val text = "— Життя — це боротьба! — вигукнув він."
        val spans = UkrainianDialogueSpanDetector.detectSpokenSpans(text)
        assertEquals(1, spans.size)
        assertEquals("— Життя — це боротьба!", text.substring(spans[0].start, spans[0].end))
    }

    @Test
    fun quotedUkrainianDialogueWithAttributionAndContinuation() {
        val standalone = "«Ми встигнемо до світанку!»"
        val s1 = UkrainianDialogueSpanDetector.detectSpokenSpans(standalone)
        assertEquals(1, s1.size)
        assertEquals(standalone, standalone.substring(s1[0].start, s1[0].end))

        val colonIntro = "Він прошепотів: «Не озирайся, іди вперед»."
        val s2 = UkrainianDialogueSpanDetector.detectSpokenSpans(colonIntro)
        assertEquals(1, s2.size)
        assertEquals("«Не озирайся, іди вперед».", colonIntro.substring(s2[0].start, s2[0].end))

        val interrupted = "«Обережно,» — прошепотіла вона, — «попереду прірва!»"
        val s3 = UkrainianDialogueSpanDetector.detectSpokenSpans(interrupted)
        assertEquals(2, s3.size)
        assertEquals("«Обережно,»", interrupted.substring(s3[0].start, s3[0].end))
        assertEquals("«попереду прірва!»", interrupted.substring(s3[1].start, s3[1].end))
    }

    @Test
    fun ambiguousQuotesProseDashesSystemBlocksAndItalicNonDialogueStayPlain() {
        val titleQuote = "Він читав книжку «Шляхи крові» біля вікна."
        assertTrue(UkrainianDialogueSpanDetector.detectSpokenSpans(titleQuote).isEmpty())

        val scareQuote = "Це було «дивно» для всіх присутніх."
        assertTrue(UkrainianDialogueSpanDetector.detectSpokenSpans(scareQuote).isEmpty())

        val proseDash = "Він подивився у вікно — надворі падав дощ."
        assertTrue(UkrainianDialogueSpanDetector.detectSpokenSpans(proseDash).isEmpty())

        val systemLine = "[СИСТЕМА] Рівень підвищено до 12."
        assertTrue(UkrainianDialogueSpanDetector.detectSpokenSpans(systemLine).isEmpty())

        val italicThought = "Він подумав про дім і тяжко зітхнув."
        val italicRange = listOf(0 until italicThought.length)
        assertTrue(
            "Italic non-dialogue must stay plain by default",
            UkrainianDialogueSpanDetector.detectSpokenSpans(italicThought, italicRanges = italicRange).isEmpty(),
        )
    }

    @Test
    fun detectorPreservesUtf16SpansAndLeavesAdaptiveVoiceRouterUnchanged() {
        val samples = listOf(
            "— Привіт, — сказав він, — як справи?",
            "«Обережно!» — крикнула вона.",
            "Він читав книжку «Шляхи крові».",
        )
        for (sample in samples) {
            val spans = UkrainianDialogueSpanDetector.detectSpokenSpans(sample)
            var prevEnd = 0
            for (sp in spans) {
                assertTrue(sp.start >= prevEnd)
                assertTrue(sp.end <= sample.length)
                assertTrue(sp.end > sp.start)
                prevEnd = sp.end
            }
        }
        val routed = AdaptiveVoiceRouter.segmentParagraph("— Привіт, — сказав він, — як справи?")
        assertEquals(3, routed.size)
        assertEquals(VoiceRole.DIALOGUE, routed[0].role)
        assertEquals(VoiceRole.NARRATOR, routed[1].role)
        assertEquals(VoiceRole.DIALOGUE, routed[2].role)
    }

    @Test
    fun readingRulerGeometryTracksActualWrappedLinesAndFontScale200() {
        // Simulate tall wrapped lines at font_scale=2.0 (each line ~96px tall)
        val lines = listOf(
            WrappedLineBand(100f, 196f),
            WrappedLineBand(196f, 292f),
            WrappedLineBand(292f, 388f),
            WrappedLineBand(388f, 484f),
            WrappedLineBand(484f, 580f),
        )
        val oneLine = ReadingRulerGeometry.computePlacement(
            viewportHeightPx = 1000f,
            anchorFraction = 0.25f, // anchorY = 250f -> line 1 (196..292)
            lineCount = 1,
            visibleLines = lines,
            fallbackLineHeightPx = 96f,
        )
        assertEquals(196f, oneLine.topPx, 0.5f)
        assertEquals(292f, oneLine.bottomPx, 0.5f)
        assertEquals(1, oneLine.trackedLineCount)
        assertEquals(1, oneLine.trackedLineStart)

        val threeLines = ReadingRulerGeometry.computePlacement(
            viewportHeightPx = 1000f,
            anchorFraction = 0.25f,
            lineCount = 3,
            visibleLines = lines,
            fallbackLineHeightPx = 96f,
        )
        assertEquals(196f, threeLines.topPx, 0.5f)
        assertEquals(484f, threeLines.bottomPx, 0.5f)
        assertEquals(3, threeLines.trackedLineCount)
        assertEquals(288f, threeLines.heightPx, 0.5f)
    }

    @Test
    fun readingRulerGeometryStepByLinesAndFallbackWithoutTextLines() {
        val lines = listOf(
            WrappedLineBand(100f, 160f),
            WrappedLineBand(160f, 220f),
            WrappedLineBand(220f, 280f),
        )
        val nextFrac = ReadingRulerGeometry.stepFractionByLines(
            currentFraction = 0.13f, // line 0 center = 130
            deltaLines = 1,
            viewportHeightPx = 1000f,
            visibleLines = lines,
            fallbackLineHeightPx = 60f,
        )
        assertEquals(0.19f, nextFrac, 0.01f) // line 1 center = 190

        val prevFrac = ReadingRulerGeometry.stepFractionByLines(
            currentFraction = nextFrac,
            deltaLines = -1,
            viewportHeightPx = 1000f,
            visibleLines = lines,
            fallbackLineHeightPx = 60f,
        )
        assertEquals(0.13f, prevFrac, 0.01f)

        val fallback = ReadingRulerGeometry.computePlacement(
            viewportHeightPx = 1000f,
            anchorFraction = 0.5f,
            lineCount = 2,
            visibleLines = emptyList(),
            fallbackLineHeightPx = 64f,
        )
        assertEquals(0, fallback.trackedLineCount)
        assertEquals(128f, fallback.heightPx, 0.5f)
    }

    @Test
    fun portableBackupIncludesAllNewRulerAndDialoguePreferenceKeys() {
        val raw = mapOf<String, Any?>(
            "highlight_dialogues" to true,
            "dialogue_bg_enabled" to true,
            "dialogue_bg_color" to 0xFF4F8BFF.toInt(),
            "dialogue_text_color" to 0xFF60A5FA.toInt(),
            "dialogue_font_weight" to "BOLD",
            "reading_ruler_enabled" to true,
            "reading_ruler_line_count" to 3,
            "reading_ruler_color" to 0xFFFACC15.toInt(),
            "reading_ruler_opacity_pct" to 25,
            "reading_ruler_position_fraction" to 0.44f,
        )
        val filtered = PortableLibraryBackup.filterSafePreferences(raw)
        assertEquals(raw.keys, filtered.keys)
    }
}
