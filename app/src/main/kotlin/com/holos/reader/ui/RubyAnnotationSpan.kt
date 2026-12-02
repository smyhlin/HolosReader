package com.holos.reader.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.text.style.ReplacementSpan
import kotlin.math.ceil

/**
 * Renders EPUB `<ruby>` `<rt>` furigana above base characters without mutating the underlying
 * UTF-16 [CharSequence] offsets, keeping search, selection, and TTS ranges invariant (#185, #200).
 */
class RubyAnnotationSpan(
    private val rubyText: String,
    private val rubyScale: Float = 0.52f,
) : ReplacementSpan() {

    private val rubyPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        val baseW = paint.measureText(text, start, end)
        rubyPaint.set(paint)
        rubyPaint.textSize = (paint.textSize * rubyScale).coerceAtLeast(8f)
        val rubyW = rubyPaint.measureText(rubyText)
        if (fm != null) {
            val orig = paint.fontMetricsInt
            val rubyMetrics = rubyPaint.fontMetricsInt
            val rubyHeight = (rubyMetrics.descent - rubyMetrics.ascent).coerceAtLeast(1)
            fm.ascent = orig.ascent - rubyHeight
            fm.top = orig.top - rubyHeight
            fm.descent = orig.descent
            fm.bottom = orig.bottom
        }
        return ceil(maxOf(baseW, rubyW)).toInt()
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val baseW = paint.measureText(text, start, end)
        rubyPaint.set(paint)
        rubyPaint.textSize = (paint.textSize * rubyScale).coerceAtLeast(8f)
        val rubyW = rubyPaint.measureText(rubyText)
        val slotW = maxOf(baseW, rubyW)

        val baseX = x + (slotW - baseW) * 0.5f
        canvas.drawText(text, start, end, baseX, y.toFloat(), paint)

        val rubyX = x + (slotW - rubyW) * 0.5f
        val origMetrics = paint.fontMetrics
        val rubyBaseline = y + origMetrics.ascent - rubyPaint.fontMetrics.descent
        canvas.drawText(rubyText, rubyX, rubyBaseline, rubyPaint)
    }
}
