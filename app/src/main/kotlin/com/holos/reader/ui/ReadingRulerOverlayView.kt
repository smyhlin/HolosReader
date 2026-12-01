package com.holos.reader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * Purely visual, touch-transparent reading ruler band overlay.
 *
 * Contains zero interactive controls and always returns `false` for touch dispatch/handling
 * so content taps, text selection, illustration taps, inline links, and long-press note actions
 * pass directly through to the reader content underneath.
 */
class ReadingRulerOverlayView(context: Context) : View(context) {

    private val dp = context.resources.displayMetrics.density
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * dp
    }

    var bandColorRgb: Int = 0xFF4F8BFF.toInt()
        set(value) {
            if (field != value) {
                field = value
                updatePaints()
                invalidate()
            }
        }

    var opacityPct: Int = ReadingRulerGeometry.DEFAULT_OPACITY_PCT
        set(value) {
            val clamped = ReadingRulerGeometry.clampOpacityPct(value)
            if (field != clamped) {
                field = clamped
                updatePaints()
                invalidate()
            }
        }

    var placement: RulerPlacement = RulerPlacement(0f, 0f, 0f, -1, 0)
        private set

    init {
        tag = "reading_ruler_overlay"
        isClickable = false
        isFocusable = false
        isLongClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        updatePaints()
    }

    fun updatePlacement(newPlacement: RulerPlacement) {
        if (placement != newPlacement) {
            placement = newPlacement
            invalidate()
        }
    }

    private fun updatePaints() {
        val rgb = bandColorRgb and 0x00FFFFFF
        val fillAlpha = ReadingRulerGeometry.bandAlphaFromPct(opacityPct)
        val edgeAlpha = (fillAlpha + 68).coerceIn(72, 196)
        bandPaint.color = (fillAlpha shl 24) or rgb
        edgePaint.color = (edgeAlpha shl 24) or rgb
    }

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean = false

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = placement
        if (p.bottomPx <= p.topPx || width <= 0) return
        val w = width.toFloat()
        canvas.drawRect(0f, p.topPx, w, p.bottomPx, bandPaint)
        canvas.drawLine(0f, p.topPx, w, p.topPx, edgePaint)
        canvas.drawLine(0f, p.bottomPx, w, p.bottomPx, edgePaint)
    }
}
