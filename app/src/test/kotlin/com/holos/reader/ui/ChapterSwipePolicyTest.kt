package com.holos.reader.ui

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
}
