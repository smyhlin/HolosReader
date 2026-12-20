package com.holos.reader.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.holos.reader.R
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationStyle

/**
 * Floating 2-row inline selection & highlight toolbar anchored directly beside the selected
 * word or phrase on the reader page:
 * - Row 1: Copy, Note, Delete (when highlight exists), Search in book, Dictionary/Translate,
 *          Spoiler-aware Glossary, Start continuous book narration.
 * - Row 2: 3 highlight style buttons (Fill / Underline / Wavy) + 5 instant color dots.
 */
@SuppressLint("ViewConstructor")
class ReaderSelectionToolbar(context: Context) : LinearLayout(context) {

    interface Callbacks {
        fun onCopy()
        fun onNote()
        fun onDelete()
        fun onSearch()
        fun onDictionary()
        fun onGlossary()
        fun onPlayFromHere()
        fun onMore()
        fun onSelectStyle(style: AnnotationStyle)
        fun onSelectColor(color: AnnotationColor)
    }

    private val dp = context.resources.displayMetrics.density
    private fun d(v: Int): Int = (v * dp).toInt()
    private fun tr(uk: String, en: String): String = AppStrings.t(context, uk, en)

    private var callbacks: Callbacks? = null
    private var activeStyle: AnnotationStyle = AnnotationStyle.HIGHLIGHT
    private var activeColor: AnnotationColor = AnnotationColor.YELLOW
    private var hasExistingAnnotation: Boolean = false
    private var isDarkUi: Boolean = true

    private val notePreviewTv: TextView
    private val deleteBtn: ImageButton
    private val row1Buttons = ArrayList<ImageButton>()
    private val styleButtons = LinkedHashMap<AnnotationStyle, StyleIconView>()
    private val colorButtons = LinkedHashMap<AnnotationColor, ColorDotView>()
    private val hDivider: View
    private val vDivider: View

    init {
        orientation = VERTICAL
        setPadding(d(10), d(8), d(10), d(8))
        elevation = 12f * dp
        isClickable = true
        isFocusable = true
        visibility = View.GONE

        notePreviewTv = TextView(context).apply {
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(d(6), d(2), d(6), d(6))
            visibility = View.GONE
            setOnClickListener { callbacks?.onNote() }
        }
        addView(notePreviewTv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, WRAP_CONTENT))

        // Row 1: Action icons
        val row1 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun iconBtn(iconRes: Int, labelUk: String, labelEn: String, onClick: () -> Unit): ImageButton {
            val btn = ImageButton(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setBackgroundColor(Color.TRANSPARENT)
                setPadding(d(8), d(8), d(8), d(8))
                contentDescription = tr(labelUk, labelEn)
                setOnClickListener { onClick() }
            }
            row1Buttons.add(btn)
            return btn
        }
        val btnLp = { LayoutParams(d(36), d(36)) }
        row1.addView(iconBtn(R.drawable.ic_copy, "Копіювати", "Copy") { callbacks?.onCopy() }, btnLp())
        row1.addView(iconBtn(R.drawable.ic_highlight_note, "Нотатка", "Add note") { callbacks?.onNote() }, btnLp())
        deleteBtn = iconBtn(R.drawable.ic_delete, "Видалити виділення", "Remove highlight") { callbacks?.onDelete() }.apply {
            visibility = View.GONE
        }
        row1.addView(deleteBtn, btnLp())
        row1.addView(iconBtn(R.drawable.ic_search, "Пошук у книзі", "Search in book") { callbacks?.onSearch() }, btnLp())
        row1.addView(iconBtn(R.drawable.ic_translate, "Словник / Переклад", "Dictionary / Translate") { callbacks?.onDictionary() }, btnLp())
        row1.addView(iconBtn(R.drawable.ic_book, "Глосарій", "Glossary") { callbacks?.onGlossary() }, btnLp())
        row1.addView(iconBtn(R.drawable.ic_headphones, "Слухати звідси", "Read aloud from here") { callbacks?.onPlayFromHere() }, btnLp())
        row1.addView(iconBtn(R.drawable.ic_more_horiz, "Ще дії", "More actions") { callbacks?.onMore() }, btnLp())
        val row1Scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(row1, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(row1Scroll, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        hDivider = View(context)
        addView(hDivider, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(1)).apply {
            topMargin = d(4)
            bottomMargin = d(6)
        })

        // Row 2: 3 style toggles + vertical divider + 5 color dots
        val row2 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (st in AnnotationStyle.entries) {
            val sv = StyleIconView(context, st).apply {
                contentDescription = tr(st.labelUk, st.labelEn)
                setOnClickListener {
                    activeStyle = st
                    refreshControls()
                    callbacks?.onSelectStyle(st)
                }
            }
            styleButtons[st] = sv
            row2.addView(sv, LayoutParams(d(34), d(32)).apply {
                if (row2.childCount > 0) marginStart = d(4)
            })
        }
        vDivider = View(context)
        row2.addView(vDivider, LayoutParams(d(1), d(20)).apply {
            marginStart = d(8)
            marginEnd = d(8)
        })
        for (color in AnnotationColor.entries) {
            val dot = ColorDotView(context, color).apply {
                contentDescription = tr(color.labelUk, color.labelEn)
                setOnClickListener {
                    activeColor = color
                    refreshControls()
                    callbacks?.onSelectColor(color)
                }
            }
            colorButtons[color] = dot
            row2.addView(dot, LayoutParams(d(30), d(30)).apply {
                if (color != AnnotationColor.entries.first()) marginStart = d(4)
            })
        }
        val row2Scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(row2, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(row2Scroll, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    fun bind(
        palette: UiPalette,
        style: AnnotationStyle,
        color: AnnotationColor,
        existingAnnotation: Boolean,
        noteText: String,
        callbacks: Callbacks,
    ) {
        this.callbacks = callbacks
        this.activeStyle = style
        this.activeColor = color
        this.hasExistingAnnotation = existingAnnotation
        this.isDarkUi = palette.isDark

        val bgColor = if (palette.isDark) 0xF525272C.toInt() else 0xFAFFFFFF.toInt()
        val borderColor = if (palette.isDark) 0x33FFFFFF else 0x22000000
        background = GradientDrawable().apply {
            setColor(bgColor)
            setStroke(d(1), borderColor)
            cornerRadius = d(16).toFloat()
        }
        hDivider.setBackgroundColor(borderColor)
        vDivider.setBackgroundColor(borderColor)

        val iconTint = if (palette.isDark) 0xFFE5E7EB.toInt() else 0xFF1F2937.toInt()
        for (btn in row1Buttons) {
            btn.setColorFilter(if (btn === deleteBtn) 0xFFEF4444.toInt() else iconTint)
        }
        deleteBtn.visibility = if (existingAnnotation) View.VISIBLE else View.GONE

        if (noteText.isNotBlank()) {
            notePreviewTv.text = "📝 $noteText"
            notePreviewTv.setTextColor(if (palette.isDark) 0xFFD1D5DB.toInt() else 0xFF374151.toInt())
            notePreviewTv.visibility = View.VISIBLE
        } else {
            notePreviewTv.visibility = View.GONE
        }

        refreshControls()
    }

    fun updateState(style: AnnotationStyle, color: AnnotationColor, existingAnnotation: Boolean, noteText: String) {
        activeStyle = style
        activeColor = color
        hasExistingAnnotation = existingAnnotation
        deleteBtn.visibility = if (existingAnnotation) View.VISIBLE else View.GONE
        if (noteText.isNotBlank()) {
            notePreviewTv.text = "📝 $noteText"
            notePreviewTv.visibility = View.VISIBLE
        } else {
            notePreviewTv.visibility = View.GONE
        }
        refreshControls()
    }

    private fun refreshControls() {
        val textCol = if (isDarkUi) Color.WHITE else 0xFF111827.toInt()
        val ringCol = if (isDarkUi) Color.WHITE else 0xFF111827.toInt()
        styleButtons.forEach { (st, view) ->
            val selected = st == activeStyle
            view.isSelected = selected
            view.configure(
                selected = selected,
                accentColor = activeColor.solidArgb,
                textColor = textCol,
                ringColor = ringCol,
            )
        }
        colorButtons.forEach { (c, dot) ->
            val selected = hasExistingAnnotation && c == activeColor
            dot.isSelected = selected
            dot.configure(selected = selected, ringColor = ringCol)
        }
    }

    /**
     * Positions this floating toolbar cleanly below (or above if near bottom) the target
     * selection rectangle expressed in parent container coordinates.
     */
    fun anchorNear(selectionRectInParent: RectF, parentWidth: Int, parentHeight: Int) {
        measure(
            MeasureSpec.makeMeasureSpec((parentWidth - d(16)).coerceAtLeast(d(200)), MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec((parentHeight - d(16)).coerceAtLeast(d(80)), MeasureSpec.AT_MOST),
        )
        val w = measuredWidth
        val h = measuredHeight
        val margin = d(8).toFloat()
        val gap = d(10).toFloat()

        val desiredX = selectionRectInParent.centerX() - w / 2f
        val x = desiredX.coerceIn(margin, (parentWidth - w - margin).coerceAtLeast(margin))

        val belowY = selectionRectInParent.bottom + gap
        val aboveY = selectionRectInParent.top - h - gap
        val bottomSafeLimit = parentHeight - d(86) // keep clear of bottom mini-player/bar
        val topSafeLimit = d(56).toFloat()

        val y = when {
            belowY + h <= bottomSafeLimit -> belowY
            aboveY >= topSafeLimit -> aboveY
            else -> belowY.coerceIn(topSafeLimit, (parentHeight - h - margin).coerceAtLeast(topSafeLimit))
        }

        val lp = (layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = x.toInt()
        lp.topMargin = y.toInt()
        layoutParams = lp
        visibility = View.VISIBLE
        bringToFront()
    }

    private inner class StyleIconView(
        ctx: Context,
        private val style: AnnotationStyle,
    ) : View(ctx) {
        private var selected = false
        private var accentColor = AnnotationColor.YELLOW.solidArgb
        private var textColor = Color.WHITE
        private var ringColor = Color.WHITE

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 15f * dp
        }
        private val rect = RectF()
        private val wavePath = Path()

        init {
            isClickable = true
            isFocusable = true
        }

        fun configure(selected: Boolean, accentColor: Int, textColor: Int, ringColor: Int) {
            this.selected = selected
            this.accentColor = accentColor
            this.textColor = textColor
            this.ringColor = ringColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            if (selected) {
                strokePaint.color = ringColor
                strokePaint.strokeWidth = 1.6f * dp
                rect.set(2f * dp, 2f * dp, w - 2f * dp, h - 2f * dp)
                canvas.drawRoundRect(rect, 7f * dp, 7f * dp, strokePaint)
            }

            val cx = w * 0.5f
            val cy = h * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f

            when (style) {
                AnnotationStyle.HIGHLIGHT -> {
                    bgPaint.color = accentColor
                    rect.set(6f * dp, 5f * dp, w - 6f * dp, h - 5f * dp)
                    canvas.drawRoundRect(rect, 5f * dp, 5f * dp, bgPaint)
                    textPaint.color = 0xFF111827.toInt()
                    canvas.drawText("A", cx, cy, textPaint)
                }
                AnnotationStyle.UNDERLINE -> {
                    textPaint.color = textColor
                    canvas.drawText("A", cx, cy - 1.5f * dp, textPaint)
                    bgPaint.color = accentColor
                    rect.set(7f * dp, h - 6.5f * dp, w - 7f * dp, h - 4.2f * dp)
                    canvas.drawRoundRect(rect, 1.2f * dp, 1.2f * dp, bgPaint)
                }
                AnnotationStyle.SQUIGGLY -> {
                    textPaint.color = textColor
                    canvas.drawText("A", cx, cy - 1.5f * dp, textPaint)
                    strokePaint.color = accentColor
                    strokePaint.strokeWidth = 1.6f * dp
                    val left = 7f * dp
                    val right = w - 7f * dp
                    val baseY = h - 5.2f * dp
                    val step = (right - left) / 4f
                    val amp = 1.8f * dp
                    wavePath.rewind()
                    wavePath.moveTo(left, baseY)
                    for (i in 0 until 4) {
                        val x1 = left + i * step
                        val x2 = x1 + step
                        val mid = (x1 + x2) * 0.5f
                        val ctrlY = if (i % 2 == 0) baseY - amp else baseY + amp
                        wavePath.quadTo(mid, ctrlY, x2, baseY)
                    }
                    canvas.drawPath(wavePath, strokePaint)
                }
            }
        }
    }

    private inner class ColorDotView(
        ctx: Context,
        private val color: AnnotationColor,
    ) : View(ctx) {
        private var selected = false
        private var ringColor = Color.WHITE
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * dp
        }

        init {
            isClickable = true
            isFocusable = true
        }

        fun configure(selected: Boolean, ringColor: Int) {
            this.selected = selected
            this.ringColor = ringColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = 10.5f * dp
            fillPaint.color = color.solidArgb
            canvas.drawCircle(cx, cy, r, fillPaint)
            if (selected) {
                ringPaint.color = ringColor
                canvas.drawCircle(cx, cy, r + 2.5f * dp, ringPaint)
            }
        }
    }
}
