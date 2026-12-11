package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [EpubNavigationHelper]: printed vs. approximate page indicators,
 * duplicate label disambiguation, lowercase Roman numerals, start of main content,
 * landmark role labels, missing-target guards, and TalkBack accessibility formatting (#186).
 */
class EpubNavigationHelperTest {

    @Test
    fun distinguishesPrintedPageFromApproximateEstimateIncludingTalkBack() {
        val pageList = listOf(
            PrintPageEntry("iv", "preface.xhtml#p-iv", spineIndex = 1, fragment = "p-iv"),
            PrintPageEntry("1", "ch1.xhtml#p-1", spineIndex = 2, fragment = "p-1"),
            PrintPageEntry("2", "ch1.xhtml#p-2", spineIndex = 2, fragment = "p-2"),
        )
        val prefaceChapter = ParsedChapter(
            blocks = listOf(ReaderBlock(0, BlockType.HEADING_2, "Preface", anchorId = "p-iv")),
            anchorToBlock = mapOf("p-iv" to 0),
        )
        val titleChapter = ParsedChapter(
            blocks = listOf(ReaderBlock(0, BlockType.HEADING_1, "Title Page")),
            anchorToBlock = emptyMap(),
        )

        // Unnumbered front matter -> Approximate only (never mislabeled as printed page)
        val unnumbered = EpubNavigationHelper.resolvePageIndicator(
            pageList = pageList,
            spineIndex = 0,
            blockIndex = 0,
            chapter = titleChapter,
            approxPage = 1,
            approxTotalPages = 12,
        )
        assertFalse(unnumbered.isPrintedPage)
        assertTrue(unnumbered is EpubNavigationHelper.PageIndicator.Approximate)
        assertEquals("Approximate page 1 of 12", unnumbered.formatAccessibilityDescription(en = true))
        val (unnumberedVisual, unnumberedA11y) = EpubNavigationHelper.formatFooterLabel(unnumbered, 1, 12, en = true)
        assertEquals("1 / 12", unnumberedVisual)
        assertEquals("Approximate page 1 of 12", unnumberedA11y)

        // Lowercase Roman numeral page iv
        val roman = EpubNavigationHelper.resolvePageIndicator(
            pageList = pageList,
            spineIndex = 1,
            blockIndex = 0,
            chapter = prefaceChapter,
            approxPage = 2,
            approxTotalPages = 12,
        )
        assertTrue(roman.isPrintedPage)
        assertEquals("p. iv", roman.formatDisplay(en = true))
        assertEquals("стор. iv", roman.formatDisplay(en = false))
        assertEquals("Printed page iv", roman.formatAccessibilityDescription(en = true))
        val (romanVisual, romanA11y) = EpubNavigationHelper.formatFooterLabel(roman, 2, 12, timeLeftText = "~3 min", en = true)
        assertEquals("p. iv  ·  ~2 / 12 · ~3 min", romanVisual)
        assertEquals("Printed page iv. Approximate page 2 of 12, ~3 min", romanA11y)
    }

    @Test
    fun disambiguatesDuplicatePrintedPageLabelsAndFiltersExactFirst() {
        val dup1 = PrintPageEntry("1", "front.xhtml#p1", spineIndex = 1, fragment = "p1")
        val dup2 = PrintPageEntry("1", "body.xhtml#p1", spineIndex = 2, fragment = "p1")
        val p10 = PrintPageEntry("10", "body.xhtml#p10", spineIndex = 2, fragment = "p10")
        val pageList = listOf(dup1, dup2, p10)

        assertEquals(1 to 2, EpubNavigationHelper.duplicatePositionOf(pageList, dup1))
        assertEquals(2 to 2, EpubNavigationHelper.duplicatePositionOf(pageList, dup2))
        assertEquals(1 to 1, EpubNavigationHelper.duplicatePositionOf(pageList, p10))

        // Exact matches come before partial substring matches ("10")
        val filtered = EpubNavigationHelper.filterPrintedPages(pageList, "1")
        assertEquals(listOf(dup1, dup2, p10), filtered)
        assertEquals(listOf(dup1, dup2), EpubNavigationHelper.findPrintedPages(pageList, " 1 "))

        val bodyChapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Epigraph"),
                ReaderBlock(1, BlockType.HEADING_1, "Chapter 1", anchorId = "p1"),
            ),
            anchorToBlock = mapOf("p1" to 1),
        )
        val indicator = EpubNavigationHelper.resolvePageIndicator(pageList, 2, 1, bodyChapter, 4, 20)
        assertTrue(indicator is EpubNavigationHelper.PageIndicator.Printed)
        assertEquals("p. 1 (2/2)", indicator.formatDisplay(en = true))
        assertEquals("Printed page 1, match 2 of 2", indicator.formatAccessibilityDescription(en = true))
    }

    @Test
    fun resolvesStartOfMainContentLandmarksAndMissingTargetGuards() {
        val spine = listOf(
            SpineItem(0, "c0", "cover.xhtml", "application/xhtml+xml", linear = false),
            SpineItem(1, "c1", "preface.xhtml", "application/xhtml+xml", linear = true),
            SpineItem(2, "c2", "ch1.xhtml", "application/xhtml+xml", linear = true),
        )
        val landmarks = listOf(
            LandmarkEntry("frontmatter", "Preface", "preface.xhtml", spineIndex = 1, fragment = null),
            LandmarkEntry("bodymatter chapter", "Start of Story", "ch1.xhtml#body-start", spineIndex = 2, fragment = "body-start"),
            LandmarkEntry("backmatter", "Broken", "missing.xhtml#x", spineIndex = -1, fragment = "x"),
        )

        assertTrue(EpubNavigationHelper.hasValidBodymatterLandmark(landmarks, spine.size))
        assertEquals(2 to "body-start", EpubNavigationHelper.resolveStartOfMainContent(landmarks, spine))

        // Without landmarks, falls back to first linear spine item (index 1, skipping non-linear 0)
        assertFalse(EpubNavigationHelper.hasValidBodymatterLandmark(emptyList(), spine.size))
        assertEquals(1 to null, EpubNavigationHelper.resolveStartOfMainContent(emptyList(), spine))

        // Missing/out-of-bounds target checks
        assertFalse(EpubNavigationHelper.isValidNavigationTarget(-1, spine.size))
        assertFalse(EpubNavigationHelper.isValidNavigationTarget(3, spine.size))
        assertTrue(EpubNavigationHelper.isValidNavigationTarget(2, spine.size))

        // Localized landmark role labels
        assertEquals("Main content", EpubNavigationHelper.landmarkRoleLabel("bodymatter chapter", en = true))
        assertEquals("Основний текст", EpubNavigationHelper.landmarkRoleLabel("bodymatter", en = false))
        assertNull(EpubNavigationHelper.landmarkRoleLabel("custom-unknown", en = true))
    }

    @Test
    fun resolvesFragmentCaseInsensitivelyAndHandlesNoMetadataBook() {
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Intro"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Target", anchorId = "P-IV"),
            ),
            anchorToBlock = mapOf("P-IV" to 1),
        )
        assertEquals(1, EpubNavigationHelper.resolveFragmentBlock(chapter, "p-iv"))
        assertNull(EpubNavigationHelper.resolveFragmentBlock(chapter, "missing-anchor"))

        val noMeta = EpubNavigationHelper.resolvePageIndicator(
            pageList = emptyList(),
            spineIndex = 0,
            blockIndex = 1,
            chapter = chapter,
            approxPage = 3,
            approxTotalPages = 9,
        )
        assertFalse(noMeta.isPrintedPage)
        assertEquals("~3 / 9", noMeta.formatDisplay(en = true))
    }
}
