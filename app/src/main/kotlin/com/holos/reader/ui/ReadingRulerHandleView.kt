package com.holos.reader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

/**
 * Dedicated edge control for moving the Reading Ruler band.
 *
 * Lives outside the text band interior at the right margin, provides a 48dp touch target,
 * supports smooth vertical drag as well as TalkBack custom actions (Move up / Move down),
 * and never triggers reader content taps, progress saves, or TTS restarts.
 */
class ReadingRulerHandleView(context: Context) : View(context) {

    companion object {
        const val TAG_NAME = "reading_ruler_move_handle"
        val ACTION_MOVE_UP_ID: Int = View.generateViewId()
        val ACTION_MOVE_DOWN_ID: Int = View.generateViewId()
    }

    private val dp = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * dp
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pillRect = RectF()

    var accentColor: Int = 0xFF4F8BFF.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var surfaceColor: Int = 0xEE1E2028.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var gripColor: Int = 0xFFFFFFFF.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var hapticsEnabled: Boolean = true
    var labelUp: String = "Move reading ruler up"
    var labelDown: String = "Move reading ruler down"

    var onDragToParentY: ((parentY: Float, commit: Boolean) -> Unit)? = null
    var onStepLines: ((deltaLines: Int) -> Unit)? = null

    private var downRawY = 0f
    private var startTranslationY = 0f
    private var dragging = false

    init {
        tag = TAG_NAME
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.SeekBar"
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_MOVE_UP_ID, labelUp))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_MOVE_DOWN_ID, labelDown))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                return when (action) {
                    ACTION_MOVE_UP_ID, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onStepLines?.invoke(-1)
                        true
                    }
                    ACTION_MOVE_DOWN_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onStepLines?.invoke(1)
                        true
                    }
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        }
    }

    fun updateA11yLabels(
        description: String,
        stateText: String,
        moveUpLabel: String,
        moveDownLabel: String,
    ) {
        contentDescription = description
        labelUp = moveUpLabel
        labelDown = moveDownLabel
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stateDescription = stateText
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onStepLines?.invoke(1)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downRawY = event.rawY
                startTranslationY = translationY
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - downRawY
                if (!dragging && abs(dy) >= touchSlop * 0.5f) {
                    dragging = true
                }
                if (dragging) {
                    val centerInParent = startTranslationY + dy + height * 0.5f
                    onDragToParentY?.invoke(centerInParent, false)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (dragging) {
                    val centerInParent = startTranslationY + (event.rawY - downRawY) + height * 0.5f
                    onDragToParentY?.invoke(centerInParent, true)
                    if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                } else {
                    performClick()
                }
                dragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pillW = 24f * dp
        val pillH = 38f * dp
        val right = width - 4f * dp
        val left = (right - pillW).coerceAtLeast(2f * dp)
        val top = (height - pillH) * 0.5f
        val bottom = top + pillH
        val radius = 12f * dp

        pillPaint.color = surfaceColor
        strokePaint.color = accentColor
        pillRect.set(left, top, right, bottom)
        canvas.drawRoundRect(pillRect, radius, radius, pillPaint)
        canvas.drawRoundRect(pillRect, radius, radius, strokePaint)

        // Draw 3 crisp horizontal grip bars inside the handle pill
        gripPaint.color = gripColor
        val cx = (left + right) * 0.5f
        val cy = (top + bottom) * 0.5f
        val barHalfW = 5f * dp
        val barH = 1.6f * dp
        for (offset in intArrayOf(-5, 0, 5)) {
            val y = cy + offset * dp
            pillRect.set(cx - barHalfW, y - barH * 0.5f, cx + barHalfW, y + barH * 0.5f)
            canvas.drawRoundRect(pillRect, barH, barH, gripPaint)
        }
    }
}
