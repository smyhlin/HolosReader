package com.holos.reader.ui

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.EpubNavigationHelper
import com.holos.reader.epub.PrintPageEntry
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginatedReflowEngineTest {

    private fun sampleBlocks(count: Int): List<ReaderBlock> =
        (0 until count).map { i ->
            ReaderBlock(
                index = i,
                type = BlockType.PARAGRAPH,
                text = "Paragraph $i " + "word ".repeat(35),
            )
        }

    private fun viewport(
        widthPx: Int = 1080,
        heightPx: Int = 1800,
        density: Float = 3f,
        fontSizeSp: Float = 19f,
        mode: ReaderLayoutMode = ReaderLayoutMode.PAGINATED_ADAPTIVE,
        isRtl: Boolean = false,
    ) = PaginationViewport(
        widthPx = widthPx,
        heightPx = heightPx,
        density = density,
        fontSizeSp = fontSizeSp,
        lineSpacingMult = 1.42f,
        sideMarginDp = 18,
        paragraphMarginDp = 6,
        layoutMode = mode,
        isRtl = isRtl,
    )

    @Test
    fun adaptiveModeUsesSingleColumnOnNarrowAndTwoPageSpreadOnExpandedWidth() {
        val blocks = sampleBlocks(24)
        // 1080px / 3.0 = 360dp (narrow phone portrait)
        val narrow = PaginatedReflowEngine.paginate(blocks, viewport(widthPx = 1080, heightPx = 1800, density = 3f))
        assertEquals(1, narrow.columnsPerSpread)
        assertEquals(narrow.totalPages, narrow.totalSpreads)

        // 2100px / 3.0 = 700dp (expanded tablet/landscape)
        val expanded = PaginatedReflowEngine.paginate(blocks, viewport(widthPx = 2100, heightPx = 1080, density = 3f))
        assertEquals(2, expanded.columnsPerSpread)
        assertTrue(expanded.totalPages >= 2)
        assertEquals((expanded.totalPages + 1) / 2, expanded.totalSpreads)

        // Explicit single-page mode stays 1 column even on wide screens
        val singleForced = PaginatedReflowEngine.paginate(
            blocks,
            viewport(widthPx = 2100, heightPx = 1080, density = 3f, mode = ReaderLayoutMode.PAGINATED),
        )
        assertEquals(1, singleForced.columnsPerSpread)
    }

    @Test
    fun oddPageCountInTwoPageSpreadLeavesEmptyTrailingPaneWithoutDuplicatingBlocks() {
        // Use deterministic fixed block heights: usableHeight = 600, each block = 250 -> 2 blocks/page.
        // 6 blocks -> 3 pages (odd!) -> 2 spreads: (page0, page1) and (page2, null).
        val blocks = sampleBlocks(6)
        val vp = viewport(widthPx = 2100, heightPx = 600, density = 3f, mode = ReaderLayoutMode.PAGINATED_ADAPTIVE)
        val result = PaginatedReflowEngine.paginate(blocks, vp) { _, _ -> 250 }

        assertEquals(2, result.columnsPerSpread)
        assertEquals(3, result.totalPages)
        assertEquals(2, result.totalSpreads)
        assertNotNull(result.spreads[0].secondaryPage)
        assertNull(result.spreads[1].secondaryPage)

        val allBlocks = result.spreads.flatMap { it.allBlockIndices }
        assertEquals((0 until 6).toList(), allBlocks)
    }

    @Test
    fun rtlSpreadReversesVisualLeftRightPanesAndTapZones() {
        val blocks = sampleBlocks(6)
        val vp = viewport(widthPx = 2100, heightPx = 600, density = 3f, isRtl = true)
        val result = PaginatedReflowEngine.paginate(blocks, vp) { _, _ -> 250 }

        val firstSpread = result.spreads[0]
        // In RTL, earlier page (page 0) is on the visual RIGHT; later page (page 1) is on the visual LEFT.
        assertEquals(0, firstSpread.visualRightPage?.pageIndex)
        assertEquals(1, firstSpread.visualLeftPage?.pageIndex)

        // Odd trailing spread in RTL: primary page (page 2) on visual RIGHT, visual LEFT is empty.
        val lastSpread = result.spreads[1]
        assertEquals(2, lastSpread.visualRightPage?.pageIndex)
        assertNull(lastSpread.visualLeftPage)

        // Tap left third advances forward in RTL, right third goes back.
        assertEquals(TapZoneAction.PAGE_DOWN, PaginatedReflowEngine.classifyPaginatedTap(150f, 300f, 1000, 600, isRtl = true))
        assertEquals(TapZoneAction.PAGE_UP, PaginatedReflowEngine.classifyPaginatedTap(850f, 300f, 1000, 600, isRtl = true))
        assertEquals(TapZoneAction.TOGGLE_CHROME, PaginatedReflowEngine.classifyPaginatedTap(500f, 300f, 1000, 600, isRtl = true))

        // Active text selection suppresses tap-zone page turns.
        assertEquals(TapZoneAction.NONE, PaginatedReflowEngine.classifyPaginatedTap(150f, 300f, 1000, 600, isRtl = true, hasActiveSelection = true))
    }

    @Test
    fun keepWithNextHeadingNeverStrandsHeadingAtBottomOfPage() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Para 0"),
            ReaderBlock(1, BlockType.PARAGRAPH, "Para 1"),
            ReaderBlock(2, BlockType.HEADING_2, "Section Heading"),
            ReaderBlock(3, BlockType.PARAGRAPH, "Body after heading"),
        )
        // Page height = 500; Para 0 = 200, Para 1 = 200 (total 400); Heading = 80, Body = 200.
        // Without keep-with-next, Heading (80) would fit on page 0 (480 <= 500) stranded alone.
        // With keep-with-next, Heading moves to page 1 with Block 3.
        val vp = viewport(widthPx = 1080, heightPx = 500, density = 3f, mode = ReaderLayoutMode.PAGINATED)
        val result = PaginatedReflowEngine.paginate(blocks, vp) { blk, _ ->
            if (blk.type == BlockType.HEADING_2) 80 else 200
        }

        assertEquals(2, result.totalPages)
        assertEquals(listOf(0, 1), result.pages[0].blockIndices)
        assertEquals(listOf(2, 3), result.pages[1].blockIndices)
    }

    @Test
    fun oversizedImageOrTableBlockOccupiesItsOwnPageCleanly() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Intro"),
            ReaderBlock(1, BlockType.IMAGE, "Big Figure", imageEntryPath = "images/fig1.png"),
            ReaderBlock(2, BlockType.PARAGRAPH, "After image"),
        )
        val vp = viewport(widthPx = 1080, heightPx = 400, density = 3f, mode = ReaderLayoutMode.PAGINATED)
        val result = PaginatedReflowEngine.paginate(blocks, vp) { blk, _ ->
            if (blk.type == BlockType.IMAGE) 700 else 150
        }
        assertEquals(3, result.totalPages)
        assertEquals(listOf(0), result.pages[0].blockIndices)
        assertEquals(listOf(1), result.pages[1].blockIndices)
        assertEquals(listOf(2), result.pages[2].blockIndices)
    }

    @Test
    fun layoutInvalidatesOnFontSizeAndRotationAndPreservesSemanticAnchorBlock() {
        val blocks = sampleBlocks(30)
        val portraitSmall = PaginatedReflowEngine.paginate(blocks, viewport(widthPx = 1080, heightPx = 1800, fontSizeSp = 16f))
        val portraitLarge = PaginatedReflowEngine.paginate(blocks, viewport(widthPx = 1080, heightPx = 1800, fontSizeSp = 24f))
        val landscape = PaginatedReflowEngine.paginate(blocks, viewport(widthPx = 1800, heightPx = 1080, fontSizeSp = 24f))

        assertNotEquals(portraitSmall.layoutKey, portraitLarge.layoutKey)
        assertNotEquals(portraitLarge.layoutKey, landscape.layoutKey)
        assertTrue(
            "Larger font should produce more or equal layout pages",
            portraitLarge.totalPages >= portraitSmall.totalPages,
        )

        val anchorBlock = 15
        val s1 = portraitSmall.spreadIndexForBlock(anchorBlock)
        val s2 = portraitLarge.spreadIndexForBlock(anchorBlock)
        val s3 = landscape.spreadIndexForBlock(anchorBlock)
        assertTrue(portraitSmall.spreads[s1].containsBlock(anchorBlock))
        assertTrue(portraitLarge.spreads[s2].containsBlock(anchorBlock))
        assertTrue(landscape.spreads[s3].containsBlock(anchorBlock))
    }

    @Test
    fun paginatedFooterKeepsLayoutPageNumbersSeparateFromPublisherPrintLabels() {
        val blocks = sampleBlocks(6)
        val vp = viewport(widthPx = 2100, heightPx = 600, density = 3f)
        val result = PaginatedReflowEngine.paginate(blocks, vp) { _, _ -> 250 }

        val printInd = EpubNavigationHelper.PageIndicator.Printed(
            label = "42",
            entry = PrintPageEntry(label = "42", href = "ch1.xhtml#p42", spineIndex = 0, fragment = "p42"),
        )
        val (displayEn, a11yEn) = PaginatedReflowEngine.formatPaginatedFooter(
            result = result,
            spreadIndex = 0,
            printIndicator = printInd,
            timeLeftText = "~3 min",
            en = true,
        )
        assertTrue("Expected publisher print label", displayEn.contains("42"))
        assertTrue("Expected distinct layout spread label", displayEn.contains("Layout 1–2 / 3"))
        assertTrue("Expected distinct a11y layout label", a11yEn.contains("Layout pages 1 to 2 of 3"))

        val (displayUk, _) = PaginatedReflowEngine.formatPaginatedFooter(
            result = result,
            spreadIndex = 1,
            printIndicator = null,
            timeLeftText = null,
            en = false,
        )
        assertEquals("Верстка 3 / 3", displayUk)
        assertFalse(displayUk.contains("Друк"))
    }
}
