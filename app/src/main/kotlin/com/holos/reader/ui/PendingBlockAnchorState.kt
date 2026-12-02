package com.holos.reader.ui

/**
 * Tracks a programmatic chapter-commit block anchor (cold reopen, bookmark jump, or TOC jump)
 * until the ListView actually realizes it in a committed layout pass.
 *
 * On Android 11 (API 30) and similar configurations, an asynchronous status-bar hide
 * (`WindowInsetsController.hide(statusBars())`) can trigger `AbsListView.onSizeChanged()`
 * between `loadChapter`'s `setSelectionFromTop(resolvedBlock, topOffset)` and the next
 * `ListView.layoutChildren()` pass. Because `BlocksAdapter` already has a laid-out child at
 * position 0 before chapter commit, `AbsListView.onSizeChanged()` calls `rememberSyncState()`,
 * overwriting `mSyncPosition` back to 0 and silently dropping the requested block selection.
 *
 * This coordinator re-applies the anchor at most [maxReapplyAttempts] times while immediately
 * yielding to newer chapter load generations or any user touch/scroll gesture.
 */
internal class PendingBlockAnchorState(
    private val maxReapplyAttempts: Int = 3,
) {
    data class Anchor(
        val chapterGen: Long,
        val blockIndex: Int,
        val topOffsetPx: Int,
        val attempts: Int = 0,
    )

    sealed class Resolution {
        data object None : Resolution()
        data object Realized : Resolution()
        data class Reapply(val blockIndex: Int, val topOffsetPx: Int, val attempt: Int) : Resolution()
        data object Exhausted : Resolution()
    }

    var current: Anchor? = null
        private set

    fun arm(chapterGen: Long, blockIndex: Int, topOffsetPx: Int) {
        current = Anchor(
            chapterGen = chapterGen,
            blockIndex = blockIndex,
            topOffsetPx = topOffsetPx,
            attempts = 0,
        )
    }

    fun cancelForUserGesture() {
        current = null
    }

    fun cancelForNewChapter(activeChapterGen: Long) {
        val pending = current ?: return
        if (pending.chapterGen != activeChapterGen) {
            current = null
        }
    }

    fun evaluate(
        activeChapterGen: Long,
        firstVisiblePosition: Int,
        lastVisiblePosition: Int,
        childCount: Int,
        adapterCount: Int,
        viewportHeight: Int,
        canScrollDown: Boolean = true,
    ): Resolution {
        val pending = current ?: return Resolution.None
        if (pending.chapterGen != activeChapterGen) {
            current = null
            return Resolution.None
        }
        if (childCount <= 0 || viewportHeight <= 0 || adapterCount <= 0) {
            return Resolution.None
        }
        val clampedTarget = pending.blockIndex.coerceIn(0, adapterCount - 1)
        val atTargetTop = firstVisiblePosition == clampedTarget
        val bottomClampedWithTargetVisible =
            !canScrollDown &&
                lastVisiblePosition >= adapterCount - 1 &&
                clampedTarget in firstVisiblePosition..lastVisiblePosition
        if (atTargetTop || bottomClampedWithTargetVisible) {
            current = null
            return Resolution.Realized
        }
        if (pending.attempts >= maxReapplyAttempts) {
            current = null
            return Resolution.Exhausted
        }
        val nextAttempt = pending.attempts + 1
        current = pending.copy(attempts = nextAttempt)
        return Resolution.Reapply(clampedTarget, pending.topOffsetPx, nextAttempt)
    }
}
