package com.holos.reader.ui

import kotlin.math.abs

enum class ChapterSwipeDirection { NONE, PREVIOUS, NEXT }

sealed class ChapterSwipeOutcome {
    data object None : ChapterSwipeOutcome()
    data class Navigate(val targetChapterIndex: Int, val direction: ChapterSwipeDirection) : ChapterSwipeOutcome()
    data class BoundaryReached(val direction: ChapterSwipeDirection) : ChapterSwipeOutcome()
}

/**
 * Pure JVM policy for opt-in horizontal chapter swipe gestures (#173).
 *
 * Design invariants:
 * - Opt-in (disabled by default for migration safety).
 * - Preserves Android system edge-back gesture zones (uses max of reported systemGestureInsets
 *   and a safe minimum fallback gutter).
 * - Coexists with vertical scrolling (strict horizontal dominance ratio), text selection,
 *   and horizontally scrollable descendants (wide tables / illustrations).
 * - Respects RTL reading/layout direction.
 * - Canceled gestures never commit or alter reading position / narration queue.
 * - First/last chapter boundaries are explicit and never wrap or corrupt position.
 */
object ChapterSwipePolicy {
    const val DEFAULT_EDGE_EXCLUSION_DP = 28f
    const val HORIZONTAL_DOMINANCE_RATIO = 1.5f
    const val COMMIT_DOMINANCE_RATIO = 1.25f
    const val MIN_DISTANCE_DP = 56f
    const val MAX_DISTANCE_DP = 120f
    const val VIEWPORT_DISTANCE_FRACTION = 0.22f
    const val MIN_FLING_DISTANCE_DP = 36f
    const val MIN_FLING_VELOCITY_DP_PER_SEC = 420f

    fun isInEdgeExclusionZone(
        startX: Float,
        viewportWidth: Int,
        leftInsetPx: Float = 0f,
        rightInsetPx: Float = 0f,
        minEdgeInsetPx: Float = 0f,
    ): Boolean {
        if (viewportWidth <= 0) return true
        val effectiveLeft = maxOf(leftInsetPx.coerceAtLeast(0f), minEdgeInsetPx.coerceAtLeast(0f))
        val effectiveRight = maxOf(rightInsetPx.coerceAtLeast(0f), minEdgeInsetPx.coerceAtLeast(0f))
        if (effectiveLeft + effectiveRight >= viewportWidth.toFloat()) return true
        return startX < effectiveLeft || startX > viewportWidth.toFloat() - effectiveRight
    }

    fun shouldBeginHorizontalDrag(
        enabled: Boolean,
        startX: Float,
        viewportWidth: Int,
        dx: Float,
        dy: Float,
        touchSlopPx: Float,
        leftInsetPx: Float = 0f,
        rightInsetPx: Float = 0f,
        minEdgeInsetPx: Float = 0f,
        hasActiveSelection: Boolean = false,
        childCanScrollHorizontally: Boolean = false,
    ): Boolean {
        if (!enabled || hasActiveSelection || childCanScrollHorizontally) return false
        if (isInEdgeExclusionZone(startX, viewportWidth, leftInsetPx, rightInsetPx, minEdgeInsetPx)) return false
        val adx = abs(dx)
        if (adx <= touchSlopPx.coerceAtLeast(0f)) return false
        return adx > abs(dy) * HORIZONTAL_DOMINANCE_RATIO
    }

    fun directionForDelta(dx: Float, isRtl: Boolean): ChapterSwipeDirection = when {
        dx == 0f -> ChapterSwipeDirection.NONE
        !isRtl -> if (dx < 0f) ChapterSwipeDirection.NEXT else ChapterSwipeDirection.PREVIOUS
        else -> if (dx > 0f) ChapterSwipeDirection.NEXT else ChapterSwipeDirection.PREVIOUS
    }

    fun distanceThresholdPx(viewportWidth: Int, density: Float): Float {
        if (viewportWidth <= 0 || density <= 0f) return Float.MAX_VALUE
        val minPx = MIN_DISTANCE_DP * density
        val maxPx = MAX_DISTANCE_DP * density
        return (viewportWidth * VIEWPORT_DISTANCE_FRACTION).coerceIn(minPx, maxPx)
    }

    fun resolveCommittedDirection(
        dx: Float,
        dy: Float,
        velocityXPxPerSec: Float,
        viewportWidth: Int,
        density: Float,
        isRtl: Boolean = false,
        cancelled: Boolean = false,
        hasActiveSelection: Boolean = false,
    ): ChapterSwipeDirection {
        if (cancelled || hasActiveSelection || viewportWidth <= 0 || density <= 0f) {
            return ChapterSwipeDirection.NONE
        }
        val adx = abs(dx)
        if (adx <= abs(dy) * COMMIT_DOMINANCE_RATIO) return ChapterSwipeDirection.NONE

        val distThreshold = distanceThresholdPx(viewportWidth, density)
        val minFlingDist = MIN_FLING_DISTANCE_DP * density
        val minFlingVel = MIN_FLING_VELOCITY_DP_PER_SEC * density
        val sameSignFling = dx * velocityXPxPerSec > 0f
        val committed = adx >= distThreshold ||
            (adx >= minFlingDist && abs(velocityXPxPerSec) >= minFlingVel && sameSignFling)
        if (!committed) return ChapterSwipeDirection.NONE

        return directionForDelta(dx, isRtl)
    }

    fun resolveTargetChapter(
        direction: ChapterSwipeDirection,
        previousLinearIndex: Int?,
        nextLinearIndex: Int?,
    ): ChapterSwipeOutcome = when (direction) {
        ChapterSwipeDirection.NONE -> ChapterSwipeOutcome.None
        ChapterSwipeDirection.PREVIOUS ->
            if (previousLinearIndex != null) {
                ChapterSwipeOutcome.Navigate(previousLinearIndex, direction)
            } else {
                ChapterSwipeOutcome.BoundaryReached(direction)
            }
        ChapterSwipeDirection.NEXT ->
            if (nextLinearIndex != null) {
                ChapterSwipeOutcome.Navigate(nextLinearIndex, direction)
            } else {
                ChapterSwipeOutcome.BoundaryReached(direction)
            }
    }
}
