package com.holos.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PendingBlockAnchorStateTest {

    @Test
    fun reappliesWhenOnSizeChangedClobbersSelectionBackToZero() {
        val state = PendingBlockAnchorState(maxReapplyAttempts = 3)
        state.arm(chapterGen = 1L, blockIndex = 5, topOffsetPx = -8)

        // Simulates layout after AbsListView.onSizeChanged() clobbered mSyncPosition to 0
        val res1 = state.evaluate(
            activeChapterGen = 1L,
            firstVisiblePosition = 0,
            lastVisiblePosition = 7,
            childCount = 8,
            adapterCount = 32,
            viewportHeight = 1585,
        )
        assertEquals(PendingBlockAnchorState.Resolution.Reapply(5, -8, 1), res1)

        // Next layout realizes block 5 at the top
        val res2 = state.evaluate(
            activeChapterGen = 1L,
            firstVisiblePosition = 5,
            lastVisiblePosition = 9,
            childCount = 5,
            adapterCount = 32,
            viewportHeight = 1585,
        )
        assertEquals(PendingBlockAnchorState.Resolution.Realized, res2)
        assertNull(state.current)
    }

    @Test
    fun realizesWhenNaturallyBottomClampedWithTargetVisible() {
        val state = PendingBlockAnchorState()
        state.arm(chapterGen = 2L, blockIndex = 5, topOffsetPx = -8)

        val resPartial = state.evaluate(
            activeChapterGen = 2L,
            firstVisiblePosition = 0,
            lastVisiblePosition = 6,
            childCount = 7,
            adapterCount = 7,
            viewportHeight = 1585,
            canScrollDown = true,
        )
        assertEquals(PendingBlockAnchorState.Resolution.Reapply(5, -8, 1), resPartial)

        val res = state.evaluate(
            activeChapterGen = 2L,
            firstVisiblePosition = 3,
            lastVisiblePosition = 6,
            childCount = 4,
            adapterCount = 7,
            viewportHeight = 1585,
            canScrollDown = false,
        )
        assertEquals(PendingBlockAnchorState.Resolution.Realized, res)
        assertNull(state.current)
    }

    @Test
    fun yieldsImmediatelyToUserGesture() {
        val state = PendingBlockAnchorState()
        state.arm(chapterGen = 1L, blockIndex = 5, topOffsetPx = -8)
        state.cancelForUserGesture()

        val res = state.evaluate(
            activeChapterGen = 1L,
            firstVisiblePosition = 0,
            lastVisiblePosition = 7,
            childCount = 8,
            adapterCount = 32,
            viewportHeight = 1585,
        )
        assertEquals(PendingBlockAnchorState.Resolution.None, res)
        assertNull(state.current)
    }

    @Test
    fun yieldsImmediatelyToNewerChapterGeneration() {
        val state = PendingBlockAnchorState()
        state.arm(chapterGen = 1L, blockIndex = 5, topOffsetPx = -8)

        val res = state.evaluate(
            activeChapterGen = 2L,
            firstVisiblePosition = 0,
            lastVisiblePosition = 2,
            childCount = 3,
            adapterCount = 3,
            viewportHeight = 1585,
        )
        assertEquals(PendingBlockAnchorState.Resolution.None, res)
        assertNull(state.current)
    }

    @Test
    fun exhaustsAfterMaxAttemptsWithoutLooping() {
        val state = PendingBlockAnchorState(maxReapplyAttempts = 2)
        state.arm(chapterGen = 1L, blockIndex = 5, topOffsetPx = -8)

        assertEquals(
            PendingBlockAnchorState.Resolution.Reapply(5, -8, 1),
            state.evaluate(1L, 0, 3, 4, 32, 1524),
        )
        assertEquals(
            PendingBlockAnchorState.Resolution.Reapply(5, -8, 2),
            state.evaluate(1L, 0, 3, 4, 32, 1524),
        )
        assertEquals(
            PendingBlockAnchorState.Resolution.Exhausted,
            state.evaluate(1L, 0, 3, 4, 32, 1524),
        )
        assertNull(state.current)
    }

    @Test
    fun waitsWhenViewportNotYetLaidOut() {
        val state = PendingBlockAnchorState()
        state.arm(chapterGen = 1L, blockIndex = 5, topOffsetPx = -8)

        assertEquals(
            PendingBlockAnchorState.Resolution.None,
            state.evaluate(1L, 0, -1, 0, 32, 0),
        )
        assertEquals(5, state.current?.blockIndex)
    }
}
