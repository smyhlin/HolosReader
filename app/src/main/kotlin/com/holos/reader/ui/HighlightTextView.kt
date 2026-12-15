package com.holos.reader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.RegionIterator
import android.text.Layout
import android.view.View
import android.widget.TextView
import com.holos.reader.epub.AnnotationStyle

/**
 * Custom TextView that renders silky-smooth antialiased rounded-pill / soft-underline TTS word
 * highlights AND an optional subtle rounded left-accent-bar active paragraph card — replacing
 * Android's harsh, blocky rectangular BackgroundColorSpan while keeping 100% native line-wrapping
 * and Bionic Reading bold-prefix fixation intact.
 */
class HighlightTextView(context: Context) : TextView(context) {
    data class AnnotationSpanHighlight(
        val start: Int,
        val end: Int,
        val colorArgb: Int,
        val hasNote: Boolean = false,
        val style: AnnotationStyle = AnnotationStyle.HIGHLIGHT,
    )
    private var dialogueHighlights: List<AnnotationSpanHighlight> = emptyList()
    private val dialoguePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun setDialogueHighlights(items: List<AnnotationSpanHighlight>) {
        if (dialogueHighlights != items) { dialogueHighlights = items; invalidate() }
    }
    fun currentDialogueHighlights(): List<AnnotationSpanHighlight> = dialogueHighlights

    private var annotationHighlights: List<AnnotationSpanHighlight> = emptyList()
    private val annotationPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val squigglyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val squigglyPath = Path()
    fun setAnnotationHighlights(items: List<AnnotationSpanHighlight>) {
        if (annotationHighlights != items) { annotationHighlights = items; invalidate() }
    }

    // Direct inline text selection + draggable teardrop handles
    private var activeSelStart: Int = -1
    private var activeSelEnd: Int = -1
    private var activeSelAccent: Int = 0xFF22B8CF.toInt()
    private val selFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selHandleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val startHandleCenter = android.graphics.PointF(-1f, -1f)
    private val endHandleCenter = android.graphics.PointF(-1f, -1f)
    private var handlesValid: Boolean = false

    fun setActiveSelection(start: Int, end: Int, accentColor: Int = 0xFF22B8CF.toInt()) {
        val lo = minOf(start, end)
        val hi = maxOf(start, end)
        if (activeSelStart != lo || activeSelEnd != hi || activeSelAccent != accentColor) {
            activeSelStart = lo
            activeSelEnd = hi
            activeSelAccent = accentColor
            invalidate()
        }
    }

    fun clearActiveSelection() {
        if (activeSelStart != -1 || activeSelEnd != -1) {
            activeSelStart = -1
            activeSelEnd = -1
            handlesValid = false
            invalidate()
        }
    }

    fun hasActiveSelection(): Boolean = activeSelStart >= 0 && activeSelEnd > activeSelStart

    fun activeSelectionRange(): IntRange? =
        if (activeSelStart >= 0 && activeSelEnd > activeSelStart) activeSelStart until activeSelEnd else null

    /**
     * Returns -1 if touching the start handle, +1 if touching the end handle, or 0 otherwise.
     */
    fun hitTestSelectionHandle(localX: Float, localY: Float): Int {
        if (!hasActiveSelection() || !handlesValid) return 0
        val slopSq = (28f * dp) * (28f * dp)
        val dsx = localX - startHandleCenter.x
        val dsy = localY - startHandleCenter.y
        val dStart = dsx * dsx + dsy * dsy
        val dex = localX - endHandleCenter.x
        val dey = localY - endHandleCenter.y
        val dEnd = dex * dex + dey * dey
        return when {
            dStart <= slopSq && dEnd <= slopSq -> if (dStart <= dEnd) -1 else 1
            dStart <= slopSq -> -1
            dEnd <= slopSq -> 1
            else -> 0
        }
    }

    fun selectionBoundsInView(): RectF? {
        if (!hasActiveSelection()) return null
        val rects = computeHighlightRectsForRange(activeSelStart, activeSelEnd)
        if (rects.isEmpty()) return null
        val union = RectF(rects[0])
        for (i in 1 until rects.size) union.union(rects[i])
        union.bottom += 18f * dp
        return union
    }

    private var highlightParagraph: Boolean = false
    private var paraCardColor: Int = 0
    private var paraBarColor: Int = 0

    private var wordStart: Int = -1
    private var wordEnd: Int = -1
    private var wordHighlightStyle: String = "BACKGROUND"
    private var wordHighlightColor: Int = 0
    private var wordAlpha: Float = 1f

    private val dp = context.resources.displayMetrics.density
    private val paraBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val paraBarPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wordStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * dp
    }
    private val rect = RectF()
    private val selectionPath = Path()
    private val clipRegion = Region()
    private val selectionRegion = Region()
    private val iterRect = Rect()

    /**
     * Computes BiDi-safe visual highlight rectangles (in view coordinates) for UTF-16 range
     * `[start, end)` using Android's `Layout.getSelectionPath`, preserving exact run geometry
     * across mixed LTR/RTL lines (e.g. Ukrainian + Arabic + numerals + Latin) before and after reflow (#200).
     */
    fun computeHighlightRectsForRange(start: Int, end: Int): List<RectF> {
        val lyt = layout ?: return emptyList()
        val txtLen = text?.length ?: 0
        if (txtLen <= 0) return emptyList()
        val st = start.coerceIn(0, txtLen)
        val en = end.coerceIn(st, txtLen)
        if (en <= st) return emptyList()

        val padL = totalPaddingLeft.toFloat()
        val padT = totalPaddingTop.toFloat()
        val out = ArrayList<RectF>(4)

        val lytW = lyt.width.coerceAtLeast(width).coerceAtLeast(1)
        val lytH = lyt.height.coerceAtLeast(height).coerceAtLeast(1)
        selectionPath.rewind()
        lyt.getSelectionPath(st, en, selectionPath)
        if (!selectionPath.isEmpty) {
            selectionPath.computeBounds(rect, true)
            clipRegion.set(
                minOf(0, kotlin.math.floor(rect.left).toInt()),
                minOf(0, kotlin.math.floor(rect.top).toInt()),
                maxOf(lytW, kotlin.math.ceil(rect.right).toInt()),
                maxOf(lytH, kotlin.math.ceil(rect.bottom).toInt()),
            )
            selectionRegion.setPath(selectionPath, clipRegion)
            val it = RegionIterator(selectionRegion)
            while (it.next(iterRect)) {
                if (iterRect.width() > 0 && iterRect.height() > 0) {
                    out.add(
                        RectF(
                            padL + iterRect.left,
                            padT + iterRect.top,
                            padL + iterRect.right,
                            padT + iterRect.bottom,
                        ),
                    )
                }
            }
        }
        if (out.isNotEmpty()) return out

        // Fallback when path decomposition yields empty (e.g. zero-width before full layout)
        val sl = lyt.getLineForOffset(st)
        val el = lyt.getLineForOffset((en - 1).coerceAtLeast(st))
        for (line in sl..el) {
            val ls = if (line == sl) st else lyt.getLineStart(line)
            val le = if (line == el) en else lyt.getLineEnd(line)
            if (le <= ls) continue
            val isRtlLine = lyt.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT
            val x1 = padL + lyt.getPrimaryHorizontal(ls)
            val x2 = if (line == el && le < lyt.getLineEnd(line)) {
                padL + lyt.getPrimaryHorizontal(le)
            } else if (isRtlLine) {
                padL + lyt.getLineLeft(line)
            } else {
                padL + lyt.getLineRight(line)
            }
            out.add(
                RectF(
                    minOf(x1, x2),
                    padT + lyt.getLineTop(line).toFloat(),
                    maxOf(x1, x2),
                    padT + lyt.getLineBottom(line).toFloat(),
                ),
            )
        }
        return out
    }

    private fun isRtlEffective(): Boolean {
        val lyt = layout
        if (lyt != null && lyt.lineCount > 0) {
            return lyt.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
        }
        return textDirection == View.TEXT_DIRECTION_RTL || layoutDirection == View.LAYOUT_DIRECTION_RTL
    }

    fun setParagraphHighlight(active: Boolean, cardColor: Int = 0, accentBarColor: Int = 0) {
        if (highlightParagraph != active || paraCardColor != cardColor || paraBarColor != accentBarColor) {
            highlightParagraph = active
            paraCardColor = cardColor
            paraBarColor = accentBarColor
            invalidate()
        }
    }

    fun setWordHighlight(start: Int, end: Int, style: String, color: Int, alpha: Float = 1f) {
        wordStart = start
        wordEnd = end
        wordHighlightStyle = style
        wordHighlightColor = color
        wordAlpha = alpha
        invalidate()
    }

    fun clearWordHighlight() {
        if (wordStart != -1 || wordEnd != -1) {
            wordStart = -1
            wordEnd = -1
            invalidate()
        }
    }

    fun currentWordHighlightRange(): IntRange? =
        if (wordStart >= 0 && wordEnd > wordStart) wordStart until wordEnd else null

    fun isParagraphHighlighted(): Boolean = highlightParagraph

    override fun onDraw(canvas: Canvas) {
        // 1. Soft rounded paragraph card + slim rounded left accent bar (replaces blocky line-by-line BackgroundColorSpan)
        if (highlightParagraph && paraCardColor != 0) {
            val r = 10f * dp
            val insetV = 2f * dp
            paraBgPaint.color = paraCardColor
            rect.set(0f, insetV, width.toFloat(), (height - insetV).coerceAtLeast(insetV))
            canvas.drawRoundRect(rect, r, r, paraBgPaint)

            if (paraBarColor != 0) {
                paraBarPaint.color = paraBarColor
                val barW = 3f * dp
                val barInsetV = 8f * dp
                if (height > barInsetV * 2f + 4f * dp) {
                    if (isRtlEffective()) {
                        rect.set(width - barW, barInsetV, width.toFloat(), height - barInsetV)
                    } else {
                        rect.set(0f, barInsetV, barW, height - barInsetV)
                    }
                    canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paraBarPaint)
                }
            }
        }

        val annLyt = layout
        val annTxtLen = text?.length ?: 0
        if (annLyt != null && dialogueHighlights.isNotEmpty() && annTxtLen > 0) {
            val hPad = 2.5f * dp
            for (dlg in dialogueHighlights) {
                dialoguePaint.color = dlg.colorArgb
                for (r in computeHighlightRectsForRange(dlg.start, dlg.end)) {
                    rect.set(
                        (r.left - hPad).coerceAtLeast(0f),
                        r.top + dp,
                        (r.right + hPad).coerceAtMost(width.toFloat()),
                        r.bottom - dp,
                    )
                    canvas.drawRoundRect(rect, 5f * dp, 5f * dp, dialoguePaint)
                }
            }
        }
        if (annLyt != null && annotationHighlights.isNotEmpty() && annTxtLen > 0) {
            val solidMask = 0xE6 shl 24
            for (ann in annotationHighlights) {
                val rects = computeHighlightRectsForRange(ann.start, ann.end)
                if (rects.isEmpty()) continue
                val solidColor = solidMask or (ann.colorArgb and 0x00FFFFFF)
                when (ann.style) {
                    AnnotationStyle.HIGHLIGHT -> {
                        annotationPaint.color = ann.colorArgb
                        for (r in rects) {
                            rect.set(
                                r.left.coerceAtLeast(0f),
                                r.top + dp,
                                r.right.coerceAtMost(width.toFloat()),
                                r.bottom - dp,
                            )
                            canvas.drawRoundRect(rect, 4f * dp, 4f * dp, annotationPaint)
                        }
                        if (ann.hasNote) {
                            annotationPaint.color = solidColor
                            val barH = 2.0f * dp
                            for (r in rects) {
                                rect.set(
                                    r.left.coerceAtLeast(0f),
                                    (r.bottom - barH - dp * 0.5f).coerceAtLeast(r.top),
                                    r.right.coerceAtMost(width.toFloat()),
                                    r.bottom - dp * 0.5f,
                                )
                                canvas.drawRoundRect(rect, barH / 2f, barH / 2f, annotationPaint)
                            }
                        }
                    }
                    AnnotationStyle.UNDERLINE -> {
                        annotationPaint.color = solidColor
                        val barH = 2.4f * dp
                        for (r in rects) {
                            val left = r.left.coerceAtLeast(0f)
                            val right = r.right.coerceAtMost(width.toFloat())
                            val yBot = r.bottom - 0.5f * dp
                            rect.set(left, (yBot - barH).coerceAtLeast(r.top), right, yBot)
                            canvas.drawRoundRect(rect, barH / 2f, barH / 2f, annotationPaint)
                        }
                    }
                    AnnotationStyle.SQUIGGLY -> {
                        squigglyPaint.color = solidColor
                        squigglyPaint.strokeWidth = 1.9f * dp
                        val amp = 2.0f * dp
                        val halfWave = 4.2f * dp
                        for (r in rects) {
                            val left = r.left.coerceAtLeast(0f)
                            val right = r.right.coerceAtMost(width.toFloat())
                            if (right - left < 2f * dp) continue
                            val baseY = r.bottom - 2.2f * dp
                            squigglyPath.rewind()
                            squigglyPath.moveTo(left, baseY)
                            var x = left
                            var dir = -1f
                            while (x < right) {
                                val nextX = (x + halfWave).coerceAtMost(right)
                                val midX = (x + nextX) * 0.5f
                                val ctrlY = baseY + dir * amp
                                squigglyPath.quadTo(midX, ctrlY, nextX, baseY)
                                x = nextX
                                dir = -dir
                            }
                            canvas.drawPath(squigglyPath, squigglyPaint)
                        }
                    }
                }
            }
        }
        // Inline active selection fill (handles drawn after super.onDraw so they stay crisp above text)
        var activeSelRects: List<RectF> = emptyList()
        if (annLyt != null && hasActiveSelection() && annTxtLen > 0) {
            activeSelRects = computeHighlightRectsForRange(activeSelStart, activeSelEnd)
            selFillPaint.color = (0x44 shl 24) or (activeSelAccent and 0x00FFFFFF)
            for (r in activeSelRects) {
                rect.set(
                    r.left.coerceAtLeast(0f),
                    r.top + dp * 0.5f,
                    r.right.coerceAtMost(width.toFloat()),
                    r.bottom - dp * 0.5f,
                )
                canvas.drawRoundRect(rect, 4f * dp, 4f * dp, selFillPaint)
            }
        }
        // 2. Smooth antialiased rounded pill or sleek underline behind the currently spoken word
        val lyt = layout
        val txtLen = text?.length ?: 0
        if (lyt != null && wordStart in 0 until txtLen && wordEnd in (wordStart + 1)..txtLen && wordHighlightStyle != "TEXT_COLOR") {
            val hPad = 3.5f * dp
            val vPad = 1.0f * dp
            val runRects = computeHighlightRectsForRange(wordStart, wordEnd)
            for (r in runRects) {
                val left = (r.left - hPad).coerceAtLeast(0f)
                val right = (r.right + hPad).coerceAtMost(width.toFloat())
                val top = r.top + vPad
                val bottom = r.bottom - vPad

                if (wordHighlightStyle == "UNDERLINE") {
                    val uAlpha = (95 + (135 * wordAlpha)).toInt().coerceIn(80, 230)
                    wordPaint.color = (uAlpha shl 24) or (wordHighlightColor and 0x00FFFFFF)
                    val barH = 2.6f * dp
                    rect.set(left + hPad * 0.5f, bottom - barH, right - hPad * 0.5f, bottom)
                    canvas.drawRoundRect(rect, barH / 2f, barH / 2f, wordPaint)
                } else {
                    val overlapsDialogue = dialogueHighlights.any { it.start < wordEnd && it.end > wordStart }
                    val pAlpha = if (overlapsDialogue) {
                        (56 + (56 * wordAlpha)).toInt().coerceIn(52, 118)
                    } else {
                        (24 + (48 * wordAlpha)).toInt().coerceIn(20, 76)
                    }
                    wordPaint.color = (pAlpha shl 24) or (wordHighlightColor and 0x00FFFFFF)
                    val pillR = 6f * dp
                    rect.set(left, top, right, bottom)
                    canvas.drawRoundRect(rect, pillR, pillR, wordPaint)
                    if (overlapsDialogue) {
                        val sAlpha = (140 + (80 * wordAlpha)).toInt().coerceIn(130, 225)
                        wordStrokePaint.color = (sAlpha shl 24) or (wordHighlightColor and 0x00FFFFFF)
                        canvas.drawRoundRect(rect, pillR, pillR, wordStrokePaint)
                    }
                }
            }
        }

        super.onDraw(canvas)
        if (activeSelRects.isNotEmpty()) {
            val first = activeSelRects.first()
            val last = activeSelRects.last()
            val r = 7.5f * dp
            val sx = first.left.coerceIn(r, (width - r).coerceAtLeast(r))
            val sy = (first.bottom + r * 0.35f).coerceAtMost(height - r)
            val ex = last.right.coerceIn(r, (width - r).coerceAtLeast(r))
            val ey = (last.bottom + r * 0.35f).coerceAtMost(height - r)
            startHandleCenter.set(sx, sy)
            endHandleCenter.set(ex, ey)
            handlesValid = true

            selHandlePaint.color = activeSelAccent
            selHandleRingPaint.color = 0x55FFFFFF
            selHandleRingPaint.strokeWidth = 1.5f * dp
            // Vertical stem + circle teardrop for start handle
            canvas.drawRect(first.left.coerceAtLeast(0f), first.top, (first.left + 2f * dp).coerceAtMost(width.toFloat()), first.bottom, selHandlePaint)
            canvas.drawCircle(sx, sy, r, selHandlePaint)
            canvas.drawCircle(sx, sy, r, selHandleRingPaint)
            // Vertical stem + circle teardrop for end handle
            canvas.drawRect((last.right - 2f * dp).coerceAtLeast(0f), last.top, last.right.coerceAtMost(width.toFloat()), last.bottom, selHandlePaint)
            canvas.drawCircle(ex, ey, r, selHandlePaint)
            canvas.drawCircle(ex, ey, r, selHandleRingPaint)
        } else {
            handlesValid = false
        }
    }
}
