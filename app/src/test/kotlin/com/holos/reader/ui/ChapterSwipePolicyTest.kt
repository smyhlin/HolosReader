package com.holos.reader.ui

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderAccessibilitySemantics
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.TableCellMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterSwipePolicyTest {
    @Test
    fun ignoresEdgeBackZonesSelectionAndHorizontalScrollableChildren() {
        val density = 3f
        val minEdge = ChapterSwipePolicy.DEFAULT_EDGE_EXCLUSION_DP * density // 84px
        val width = 1080

        // Disabled by default
        assertFalse(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = false, startX = 540f, viewportWidth = width,
                dx = -120f, dy = 10f, touchSlopPx = 24f, minEdgeInsetPx = minEdge,
            )
        )
        // Left & right system edge-back zones rejected (both fallback and larger systemGestureInsets)
        assertTrue(ChapterSwipePolicy.isInEdgeExclusionZone(20f, width, leftInsetPx = 0f, rightInsetPx = 0f, minEdgeInsetPx = minEdge))
        assertTrue(ChapterSwipePolicy.isInEdgeExclusionZone(1050f, width, leftInsetPx = 0f, rightInsetPx = 0f, minEdgeInsetPx = minEdge))
        assertTrue(ChapterSwipePolicy.isInEdgeExclusionZone(110f, width, leftInsetPx = 120f, rightInsetPx = 120f, minEdgeInsetPx = minEdge))
        assertFalse(ChapterSwipePolicy.isInEdgeExclusionZone(540f, width, leftInsetPx = 120f, rightInsetPx = 120f, minEdgeInsetPx = minEdge))

        assertFalse(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true, startX = 40f, viewportWidth = width,
                dx = 120f, dy = 5f, touchSlopPx = 24f, minEdgeInsetPx = minEdge,
            )
        )
        // Active text selection blocks swipe
        assertFalse(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true, startX = 540f, viewportWidth = width,
                dx = -120f, dy = 5f, touchSlopPx = 24f, minEdgeInsetPx = minEdge,
                hasActiveSelection = true,
            )
        )
        // Horizontally scrollable child (wide table / illustration) blocks swipe
        assertFalse(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true, startX = 540f, viewportWidth = width,
                dx = -120f, dy = 5f, touchSlopPx = 24f, minEdgeInsetPx = minEdge,
                childCanScrollHorizontally = true,
            )
        )
        // Vertical scroll or diagonal gesture does not trigger horizontal swipe
        assertFalse(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true, startX = 540f, viewportWidth = width,
                dx = -60f, dy = 90f, touchSlopPx = 24f, minEdgeInsetPx = minEdge,
            )
        )
        // Clean horizontal drag in interior begins swipe
        assertTrue(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true, startX = 540f, viewportWidth = width,
                dx = -60f, dy = 12f, touchSlopPx = 24f, minEdgeInsetPx = minEdge,
            )
        )
    }

    @Test
    fun resolvesLtrRtlFlingCancelAndChapterBoundaries() {
        val width = 1080
        val density = 3f

        // LTR: drag left -> NEXT, drag right -> PREVIOUS
        assertEquals(
            ChapterSwipeDirection.NEXT,
            ChapterSwipePolicy.resolveCommittedDirection(dx = -300f, dy = 20f, velocityXPxPerSec = 0f, viewportWidth = width, density = density, isRtl = false),
        )
        assertEquals(
            ChapterSwipeDirection.PREVIOUS,
            ChapterSwipePolicy.resolveCommittedDirection(dx = 300f, dy = 20f, velocityXPxPerSec = 0f, viewportWidth = width, density = density, isRtl = false),
        )

        // RTL: drag right -> NEXT, drag left -> PREVIOUS
        assertEquals(
            ChapterSwipeDirection.NEXT,
            ChapterSwipePolicy.resolveCommittedDirection(dx = 300f, dy = 20f, velocityXPxPerSec = 0f, viewportWidth = width, density = density, isRtl = true),
        )
        assertEquals(
            ChapterSwipeDirection.PREVIOUS,
            ChapterSwipePolicy.resolveCommittedDirection(dx = -300f, dy = 20f, velocityXPxPerSec = 0f, viewportWidth = width, density = density, isRtl = true),
        )

        // Short intentional fling commits when velocity aligns with drag
        assertEquals(
            ChapterSwipeDirection.NEXT,
            ChapterSwipePolicy.resolveCommittedDirection(dx = -140f, dy = 10f, velocityXPxPerSec = -1600f, viewportWidth = width, density = density, isRtl = false),
        )
        // Opposing velocity (reversing back before release) does NOT commit
        assertEquals(
            ChapterSwipeDirection.NONE,
            ChapterSwipePolicy.resolveCommittedDirection(dx = -140f, dy = 10f, velocityXPxPerSec = 1600f, viewportWidth = width, density = density, isRtl = false),
        )
        // Canceled gesture never commits
        assertEquals(
            ChapterSwipeDirection.NONE,
            ChapterSwipePolicy.resolveCommittedDirection(dx = -400f, dy = 0f, velocityXPxPerSec = -2000f, viewportWidth = width, density = density, cancelled = true),
        )
        // Sub-threshold release never commits
        assertEquals(
            ChapterSwipeDirection.NONE,
            ChapterSwipePolicy.resolveCommittedDirection(dx = -80f, dy = 5f, velocityXPxPerSec = -100f, viewportWidth = width, density = density),
        )

        // Chapter boundary guards (first/last chapter)
        assertEquals(
            ChapterSwipeOutcome.BoundaryReached(ChapterSwipeDirection.PREVIOUS),
            ChapterSwipePolicy.resolveTargetChapter(ChapterSwipeDirection.PREVIOUS, previousLinearIndex = null, nextLinearIndex = 1),
        )
        assertEquals(
            ChapterSwipeOutcome.BoundaryReached(ChapterSwipeDirection.NEXT),
            ChapterSwipePolicy.resolveTargetChapter(ChapterSwipeDirection.NEXT, previousLinearIndex = 2, nextLinearIndex = null),
        )
        assertEquals(
            ChapterSwipeOutcome.Navigate(2, ChapterSwipeDirection.NEXT),
            ChapterSwipePolicy.resolveTargetChapter(ChapterSwipeDirection.NEXT, previousLinearIndex = 0, nextLinearIndex = 2),
        )
        assertEquals(
            ChapterSwipeOutcome.Navigate(0, ChapterSwipeDirection.PREVIOUS),
            ChapterSwipePolicy.resolveTargetChapter(ChapterSwipeDirection.PREVIOUS, previousLinearIndex = 0, nextLinearIndex = 2),
        )
    }

    @Test
    fun scaled200ThreeColumnTableYieldsHorizontalSwipeWhileProseRowCommitsNext() {
        // Exact 3-column table from richChapterHtml (HolosReader #313) on a 1080px @ 420dpi (~411dp) portrait viewport.
        val portraitWidthPx = 1080
        val density = 2.625f
        val portraitWidthDp = portraitWidthPx / density // 411.4dp
        val minEdgeInsetPx = ChapterSwipePolicy.DEFAULT_EDGE_EXCLUSION_DP * density
        val touchSlopPx = 8f * density
        val startX = portraitWidthPx * 0.78f
        val dragDx = portraitWidthPx * (0.22f - 0.78f) // right-to-left swipe for NEXT

        val blocks = listOf(
            ReaderBlock(index = 0, type = BlockType.PARAGRAPH, text = "Intro prose paragraph."),
            ReaderBlock(
                index = 1,
                type = BlockType.TABLE_ROW,
                text = "Metric | Portrait | Landscape",
                isTableHeader = true,
                tableRowIndex = 0,
                tableRowCount = 2,
                tableColumnCount = 3,
                tableCells = listOf(
                    TableCellMetadata(text = "Metric", isHeader = true, rowIndex = 0, colIndex = 0),
                    TableCellMetadata(text = "Portrait", isHeader = true, rowIndex = 0, colIndex = 1),
                    TableCellMetadata(text = "Landscape", isHeader = true, rowIndex = 0, colIndex = 2),
                ),
            ),
            ReaderBlock(
                index = 2,
                type = BlockType.TABLE_ROW,
                text = "Swipe | Verified | Verified",
                isTableHeader = false,
                tableRowIndex = 1,
                tableRowCount = 2,
                tableColumnCount = 3,
                tableCells = listOf(
                    TableCellMetadata(text = "Swipe", isHeader = false, rowIndex = 1, colIndex = 0),
                    TableCellMetadata(text = "Verified", isHeader = false, rowIndex = 1, colIndex = 1),
                    TableCellMetadata(text = "Verified", isHeader = false, rowIndex = 1, colIndex = 2),
                ),
            ),
            ReaderBlock(index = 3, type = BlockType.PARAGRAPH, text = "Body prose paragraph below table."),
        )

        val widthsAt200 = ReaderAccessibilitySemantics.computeTableColumnWidthsDp(
            blocks = blocks,
            tableRowPosition = 1,
            fontSizeSp = 18f,
            fontScale = 2.0f,
        )
        val widthsAt100 = ReaderAccessibilitySemantics.computeTableColumnWidthsDp(
            blocks = blocks,
            tableRowPosition = 1,
            fontSizeSp = 18f,
            fontScale = 1.0f,
        )

        assertEquals(3, widthsAt200.size)
        val totalTableWidth200Dp = widthsAt200.sum()
        val totalTableWidth100Dp = widthsAt100.sum()
        assertTrue(
            "Expected 200%-scaled 3-column table ($totalTableWidth200Dp dp) to exceed 411dp portrait viewport",
            totalTableWidth200Dp >= 540 && totalTableWidth200Dp > portraitWidthDp,
        )
        assertTrue(
            "Expected 100%-scaled 3-column table ($totalTableWidth100Dp dp) to fit within 411dp portrait viewport",
            totalTableWidth100Dp < portraitWidthDp,
        )

        val tableCanScrollHorizontallyAt200 = totalTableWidth200Dp > portraitWidthDp
        assertTrue(tableCanScrollHorizontallyAt200)

        // Swiping over the 200%-scaled wide table must yield to the child HorizontalScrollView.
        assertFalse(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true,
                startX = startX,
                viewportWidth = portraitWidthPx,
                dx = dragDx,
                dy = 0f,
                touchSlopPx = touchSlopPx,
                minEdgeInsetPx = minEdgeInsetPx,
                childCanScrollHorizontally = tableCanScrollHorizontallyAt200,
            ),
        )

        // Swiping over a non-horizontally-scrollable prose row begins the drag and commits NEXT.
        assertTrue(
            ChapterSwipePolicy.shouldBeginHorizontalDrag(
                enabled = true,
                startX = startX,
                viewportWidth = portraitWidthPx,
                dx = dragDx,
                dy = 0f,
                touchSlopPx = touchSlopPx,
                minEdgeInsetPx = minEdgeInsetPx,
                childCanScrollHorizontally = false,
            ),
        )
        assertEquals(
            ChapterSwipeDirection.NEXT,
            ChapterSwipePolicy.resolveCommittedDirection(
                dx = dragDx,
                dy = 0f,
                velocityXPxPerSec = 0f,
                viewportWidth = portraitWidthPx,
                density = density,
                isRtl = false,
            ),
        )
    }
}
