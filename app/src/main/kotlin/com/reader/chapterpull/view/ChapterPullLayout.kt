package com.reader.chapterpull.view

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import com.holos.reader.ui.ChapterSwipeDirection
import com.holos.reader.ui.ChapterSwipeOutcome
import com.holos.reader.ui.ChapterSwipePolicy
import com.reader.chapterpull.core.ArmingEvent
import com.reader.chapterpull.core.ChapterPullConfig
import com.reader.chapterpull.core.ChapterPullHaptics
import com.reader.chapterpull.core.ChapterPullPalette
import com.reader.chapterpull.core.ChapterPullPhysics
import com.reader.chapterpull.core.ChapterPullStrings
import com.reader.chapterpull.core.ChapterPullStyle
import com.reader.chapterpull.core.ChapterTarget
import com.reader.chapterpull.core.PullDirection
import kotlin.math.abs

/**
 * Pure Android Framework (zero AndroidX) bidirectional pull-to-navigate ViewGroup
 * for ListView / ScrollView / WebView EPUB readers.
 */
class ChapterPullLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var style: ChapterPullStyle = ChapterPullStyle.ELASTIC_CAPSULE_BADGE
        set(value) {
            field = value
            indicatorView.style = value
        }

    var palette: ChapterPullPalette = ChapterPullPalette.Dark
        set(value) {
            field = value
            indicatorView.palette = value
        }

    var strings: ChapterPullStrings = ChapterPullStrings()
        set(value) {
            field = value
            indicatorView.strings = value
        }

    var config: ChapterPullConfig = ChapterPullConfig()
        set(value) {
            field = value
            refreshMetrics()
        }

    var previousChapter: ChapterTarget? = null
    var nextChapter: ChapterTarget? = null

    var onPreviousChapter: (() -> Unit)? = null
    var onNextChapter: (() -> Unit)? = null

    /** Optional gate preventing pull gestures while a chapter load is in flight. */
    var pullEnabled: () -> Boolean = { true }

    /** Optional dynamic bottom inset (e.g., overlapping mini-player/bottom bar) in pixels. */
    var bottomInsetProvider: (() -> Float)? = null

    var canChildScrollUp: (() -> Boolean)? = null
    var canChildScrollDown: (() -> Boolean)? = null

    /** Opt-in horizontal chapter swipe support (#173), mutually exclusive with vertical pull. */
    var horizontalSwipeEnabled: () -> Boolean = { false }
    var isHorizontalSwipeRtl: () -> Boolean = { layoutDirection == View.LAYOUT_DIRECTION_RTL }
    var hasActiveTextSelection: () -> Boolean = { false }
    var reduceMotionProvider: () -> Boolean
        get() = indicatorView.reduceMotionProvider
        set(value) { indicatorView.reduceMotionProvider = value }
    var onHorizontalPreviousChapter: (() -> Unit)? = null
    var onHorizontalNextChapter: (() -> Unit)? = null
    var onHorizontalBoundaryReached: ((ChapterSwipeDirection) -> Unit)? = null

    private val indicatorView = ChapterIndicatorView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var triggerThresholdPx: Float = 0f
    private var maxVisualOffsetPx: Float = 0f
    private var activationSlopPx: Float = 0f

    private var rawDragPx: Float = 0f
    private var visualOffsetPx: Float = 0f
    private var isArmed: Boolean = false
    private var isTouchDragging: Boolean = false
    private var isHorizontalDragging: Boolean = false
    private var downTouchX: Float = 0f
    private var downTouchY: Float = 0f
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private var horizontalVelocityTracker: VelocityTracker? = null

    private var settleAnimator: ValueAnimator? = null
    private var horizontalSettleAnimator: ValueAnimator? = null
    private val settleInterpolator = DecelerateInterpolator(2.2f)

    init {
        clipChildren = true
        clipToPadding = true
        refreshMetrics()
        addView(indicatorView)
    }

    private fun refreshMetrics() {
        val d = resources.displayMetrics.density
        triggerThresholdPx = config.triggerThresholdDp * d
        maxVisualOffsetPx = config.maxVisualOffsetDp * d
        activationSlopPx = config.activationSlopDp * d
    }

    private fun contentView(): View? {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child !== indicatorView) return child
        }
        return null
    }

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        if (child !== indicatorView && indexOfChild(indicatorView) >= 0) {
            indicatorView.bringToFront()
        }
    }

    companion object {
        val ACTION_PREVIOUS_CHAPTER_ID: Int = View.generateViewId()
        val ACTION_NEXT_CHAPTER_ID: Int = View.generateViewId()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetGesture()
    }

    private fun resetGesture() {
        isHorizontalDragging = false
        isTouchDragging = false
        isArmed = false
        rawDragPx = 0f
        recycleHorizontalVelocityTracker()
        settleAnimator?.cancel()
        resetHorizontalTranslation(animate = false)
        applyVisualOffset(0f)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (!pullEnabled()) return
        if (previousChapter != null) {
            info.addAction(
                AccessibilityNodeInfo.AccessibilityAction(
                    ACTION_PREVIOUS_CHAPTER_ID,
                    strings.shortPreviousLabel,
                ),
            )
        }
        if (nextChapter != null) {
            info.addAction(
                AccessibilityNodeInfo.AccessibilityAction(
                    ACTION_NEXT_CHAPTER_ID,
                    strings.shortNextLabel,
                ),
            )
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            ACTION_PREVIOUS_CHAPTER_ID -> {
                if (!pullEnabled()) return false
                return if (previousChapter != null) {
                    (onHorizontalPreviousChapter ?: onPreviousChapter)?.invoke()
                    true
                } else {
                    onHorizontalBoundaryReached?.invoke(ChapterSwipeDirection.PREVIOUS)
                    false
                }
            }
            ACTION_NEXT_CHAPTER_ID -> {
                if (!pullEnabled()) return false
                return if (nextChapter != null) {
                    (onHorizontalNextChapter ?: onNextChapter)?.invoke()
                    true
                } else {
                    onHorizontalBoundaryReached?.invoke(ChapterSwipeDirection.NEXT)
                    false
                }
            }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    /** Plays a brief directional slide-in when a new chapter enters after a pull commit. */
    fun animateChapterEntrance(fromDirection: PullDirection) {
        val child = contentView() ?: return
        if (reduceMotionProvider()) {
            child.translationY = 0f
            child.alpha = 1f
            return
        }
        val startOffset = (if (fromDirection == PullDirection.BOTTOM) 42f else -42f) * resources.displayMetrics.density
        child.animate().cancel()
        child.translationY = startOffset
        child.alpha = 0.72f
        child.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(settleInterpolator)
            .start()
    }

    /** Plays a brief horizontal directional slide-in after a horizontal chapter swipe commit. */
    fun animateHorizontalChapterEntrance(direction: ChapterSwipeDirection) {
        val child = contentView() ?: return
        if (direction == ChapterSwipeDirection.NONE || reduceMotionProvider()) {
            child.translationX = 0f
            child.alpha = 1f
            return
        }
        val rtl = isHorizontalSwipeRtl()
        val entersFromRight = if (!rtl) direction == ChapterSwipeDirection.NEXT else direction == ChapterSwipeDirection.PREVIOUS
        val startOffset = (if (entersFromRight) 42f else -42f) * resources.displayMetrics.density
        child.animate().cancel()
        child.translationX = startOffset
        child.alpha = 0.78f
        child.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(settleInterpolator)
            .start()
    }

    private fun systemHorizontalGestureInsetsPx(): Pair<Float, Float> {
        val insets = rootWindowInsets ?: return 0f to 0f
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val g = insets.getInsets(WindowInsets.Type.systemGestures())
                g.left.toFloat() to g.right.toFloat()
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                @Suppress("DEPRECATION")
                val g = insets.systemGestureInsets
                g.left.toFloat() to g.right.toFloat()
            }
            else -> 0f to 0f
        }
    }

    private fun canDescendantScrollHorizontally(view: View, dx: Float, x: Float, y: Float): Boolean {
        val scrollDir = if (dx > 0f) -1 else 1
        if (view !== this && view.canScrollHorizontally(scrollDir)) return true
        if (view is ViewGroup) {
            val sx = view.scrollX
            val sy = view.scrollY
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val cx = x + sx - child.left
                val cy = y + sy - child.top
                if (cx >= 0f && cx < child.width && cy >= 0f && cy < child.height) {
                    if (canDescendantScrollHorizontally(child, dx, cx, cy)) return true
                }
            }
        }
        return false
    }

    private fun recycleHorizontalVelocityTracker() {
        horizontalVelocityTracker?.recycle()
        horizontalVelocityTracker = null
    }

    private fun resetHorizontalTranslation(animate: Boolean) {
        horizontalSettleAnimator?.cancel()
        val child = contentView() ?: return
        val startX = child.translationX
        if (!animate || reduceMotionProvider() || abs(startX) <= 0.5f) {
            child.translationX = 0f
            return
        }
        horizontalSettleAnimator = ValueAnimator.ofFloat(startX, 0f).apply {
            duration = 200L
            interpolator = settleInterpolator
            addUpdateListener { anim ->
                contentView()?.translationX = anim.animatedValue as Float
            }
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val child = contentView() ?: return false
        // Cancel alone leaves the last frame in place. Restore it before child hit testing,
        // even if chapter navigation was disabled while the return was in flight.
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            (isTouchDragging || isHorizontalDragging ||
                settleAnimator?.isStarted == true || horizontalSettleAnimator?.isStarted == true)
        ) {
            resetGesture()
        }
        val allowPull = pullEnabled()
        val allowHorizontal = allowPull && horizontalSwipeEnabled()
        if (!allowPull) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downTouchX = ev.x
                downTouchY = ev.y
                lastTouchX = ev.x
                lastTouchY = ev.y
                recycleHorizontalVelocityTracker()
                if (allowHorizontal) {
                    horizontalVelocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                horizontalVelocityTracker?.addMovement(ev)
                val dx = ev.x - downTouchX
                val dy = ev.y - downTouchY
                if (abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.25f) {
                    val atTop = !(canChildScrollUp?.invoke() ?: child.canScrollVertically(-1))
                    val atBottom = !(canChildScrollDown?.invoke() ?: child.canScrollVertically(1))
                    if ((dy > 0f && atTop) || (dy < 0f && atBottom)) {
                        isTouchDragging = true
                        recycleHorizontalVelocityTracker()
                        lastTouchY = ev.y
                        indicatorView.bottomInsetPx = bottomInsetProvider?.invoke() ?: 0f
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                } else if (allowHorizontal) {
                    val (leftInset, rightInset) = systemHorizontalGestureInsetsPx()
                    val minEdgePx = ChapterSwipePolicy.DEFAULT_EDGE_EXCLUSION_DP * resources.displayMetrics.density
                    val childHoriz = canDescendantScrollHorizontally(this, dx, downTouchX, downTouchY) ||
                        canDescendantScrollHorizontally(this, dx, ev.x, ev.y)
                    val shouldStart = ChapterSwipePolicy.shouldBeginHorizontalDrag(
                        enabled = true,
                        startX = downTouchX,
                        viewportWidth = width,
                        dx = dx,
                        dy = dy,
                        touchSlopPx = touchSlop.toFloat(),
                        leftInsetPx = leftInset,
                        rightInsetPx = rightInset,
                        minEdgeInsetPx = minEdgePx,
                        hasActiveSelection = hasActiveTextSelection(),
                        childCanScrollHorizontally = childHoriz,
                    )
                    if (shouldStart) {
                        isHorizontalDragging = true
                        lastTouchX = ev.x
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }

            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isTouchDragging = false
                isHorizontalDragging = false
                recycleHorizontalVelocityTracker()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isHorizontalDragging) {
            horizontalVelocityTracker?.addMovement(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    lastTouchX = event.x
                    if (!reduceMotionProvider() && config.translateContent) {
                        val dx = event.x - downTouchX
                        val previewDir = ChapterSwipePolicy.directionForDelta(dx, isHorizontalSwipeRtl())
                        val hasTarget = when (previewDir) {
                            ChapterSwipeDirection.PREVIOUS -> previousChapter != null
                            ChapterSwipeDirection.NEXT -> nextChapter != null
                            ChapterSwipeDirection.NONE -> false
                        }
                        val maxShift = (if (hasTarget) 64f else 24f) * resources.displayMetrics.density
                        val damped = ChapterPullPhysics.dampedOffsetPx(
                            rawDragPx = dx,
                            maxVisualOffsetPx = maxShift,
                            resistanceFactor = if (hasTarget) 0.32f else 0.14f,
                        )
                        contentView()?.translationX = damped
                    }
                    return true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    isHorizontalDragging = false
                    recycleHorizontalVelocityTracker()
                    resetHorizontalTranslation(animate = true)
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                    val dx = event.x - downTouchX
                    val dy = event.y - downTouchY
                    horizontalVelocityTracker?.computeCurrentVelocity(1000)
                    val velocityX = horizontalVelocityTracker?.xVelocity ?: 0f
                    isHorizontalDragging = false
                    recycleHorizontalVelocityTracker()

                    val direction = ChapterSwipePolicy.resolveCommittedDirection(
                        dx = dx,
                        dy = dy,
                        velocityXPxPerSec = velocityX,
                        viewportWidth = width,
                        density = resources.displayMetrics.density,
                        isRtl = isHorizontalSwipeRtl(),
                        cancelled = cancelled,
                        hasActiveSelection = hasActiveTextSelection(),
                    )
                    val outcome = ChapterSwipePolicy.resolveTargetChapter(
                        direction = direction,
                        previousLinearIndex = if (previousChapter != null) 0 else null,
                        nextLinearIndex = if (nextChapter != null) 1 else null,
                    )
                    when (outcome) {
                        is ChapterSwipeOutcome.Navigate -> {
                            resetHorizontalTranslation(animate = false)
                            if (config.enableHaptics) {
                                ChapterPullHaptics.performChapterCommit(this)
                            }
                            when (outcome.direction) {
                                ChapterSwipeDirection.PREVIOUS -> onHorizontalPreviousChapter?.invoke()
                                ChapterSwipeDirection.NEXT -> onHorizontalNextChapter?.invoke()
                                ChapterSwipeDirection.NONE -> Unit
                            }
                        }
                        is ChapterSwipeOutcome.BoundaryReached -> {
                            resetHorizontalTranslation(animate = true)
                            onHorizontalBoundaryReached?.invoke(outcome.direction)
                        }
                        ChapterSwipeOutcome.None -> {
                            resetHorizontalTranslation(animate = true)
                        }
                    }
                    return true
                }
            }
            return true
        }
        if (!isTouchDragging) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val deltaY = event.y - lastTouchY
                lastTouchY = event.y
                handleDragDelta(deltaY)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                isTouchDragging = false
                handleRelease(cancelled = true)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isTouchDragging = false
                handleRelease(cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleDragDelta(deltaPx: Float): Float {
        if (deltaPx == 0f) return 0f

        val nextRaw = rawDragPx + deltaPx
        val clampedRaw = when {
            rawDragPx > 0f && nextRaw < 0f -> 0f
            rawDragPx < 0f && nextRaw > 0f -> 0f
            else -> nextRaw
        }
        val consumed = clampedRaw - rawDragPx
        rawDragPx = clampedRaw

        val direction = when {
            rawDragPx > 0f -> PullDirection.TOP
            rawDragPx < 0f -> PullDirection.BOTTOM
            else -> null
        }
        val hasTarget = when (direction) {
            PullDirection.TOP -> previousChapter != null
            PullDirection.BOTTOM -> nextChapter != null
            null -> false
        }

        val effectiveMax = if (hasTarget) maxVisualOffsetPx else maxVisualOffsetPx * 0.48f
        val damped = ChapterPullPhysics.dampedOffsetPx(
            rawDragPx = rawDragPx,
            maxVisualOffsetPx = effectiveMax,
            resistanceFactor = config.dragResistanceFactor,
        )

        val (nextArmed, event) = ChapterPullPhysics.evaluateArming(
            currentlyArmed = isArmed,
            visualOffsetPx = damped,
            triggerThresholdPx = triggerThresholdPx,
            disarmHysteresisRatio = config.disarmHysteresisRatio,
            hasTarget = hasTarget,
        )
        if (nextArmed != isArmed) {
            isArmed = nextArmed
            if (config.enableHaptics) {
                when (event) {
                    ArmingEvent.ARMED -> ChapterPullHaptics.performThresholdArmed(this)
                    ArmingEvent.DISARMED -> ChapterPullHaptics.performThresholdDisarmed(this)
                    ArmingEvent.NONE -> Unit
                }
            }
        }

        applyVisualOffset(damped)
        return consumed
    }

    private fun applyVisualOffset(offsetPx: Float) {
        visualOffsetPx = offsetPx
        contentView()?.translationY = if (config.translateContent) offsetPx else 0f

        val direction = when {
            offsetPx > 0.5f -> PullDirection.TOP
            offsetPx < -0.5f -> PullDirection.BOTTOM
            else -> null
        }
        if (direction == null) {
            indicatorView.reset()
            return
        }

        val target = if (direction == PullDirection.TOP) previousChapter else nextChapter
        val progress = ChapterPullPhysics.clampedProgress(offsetPx, triggerThresholdPx, activationSlopPx)
        val overPull = ChapterPullPhysics.progressFromVisualOffset(offsetPx, triggerThresholdPx)
        indicatorView.updatePullState(
            direction = direction,
            progress = progress,
            overPullRatio = overPull,
            visualGapPx = abs(offsetPx),
            isArmed = isArmed,
            target = target,
        )
    }

    private fun handleRelease(cancelled: Boolean) {
        val direction = when {
            visualOffsetPx > 0.5f -> PullDirection.TOP
            visualOffsetPx < -0.5f -> PullDirection.BOTTOM
            else -> null
        }
        val shouldCommit = !cancelled && isArmed && direction != null

        rawDragPx = 0f
        isArmed = false

        if (shouldCommit && direction != null) {
            if (config.enableHaptics) {
                ChapterPullHaptics.performChapterCommit(this)
            }
            settleAnimator?.cancel()
            applyVisualOffset(0f)
            when (direction) {
                PullDirection.TOP -> onPreviousChapter?.invoke()
                PullDirection.BOTTOM -> onNextChapter?.invoke()
            }
            return
        }

        settleAnimator?.cancel()
        val startOffset = visualOffsetPx
        if (abs(startOffset) <= 0.5f || reduceMotionProvider()) {
            applyVisualOffset(0f)
            return
        }
        settleAnimator = ValueAnimator.ofFloat(startOffset, 0f).apply {
            duration = 260L
            interpolator = settleInterpolator
            addUpdateListener { anim ->
                applyVisualOffset(anim.animatedValue as Float)
            }
            start()
        }
    }
}
