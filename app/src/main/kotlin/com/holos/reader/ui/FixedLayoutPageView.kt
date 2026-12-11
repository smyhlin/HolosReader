package com.holos.reader.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import com.holos.reader.epub.FixedPageDocument
import com.holos.reader.epub.FixedPageElement
import com.holos.reader.epub.FixedPageKind
import com.holos.reader.epub.FixedSpreadSlot
import com.holos.reader.epub.FixedTextAlign
import kotlin.math.abs
import kotlin.math.min

class FixedLayoutPageView(context: Context) : View(context) {

    companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 4.0f
        const val DOUBLE_TAP_SCALE = 2.2f
        const val ACTION_NEXT_PAGE_ID = 0x0F010001
        const val ACTION_PREVIOUS_PAGE_ID = 0x0F010002
        private const val ZOOM_STEP = 1.5f
        private const val PAGE_GAP_PX = 8f
    }

    data class RenderedPage(
        val document: FixedPageDocument,
        val primaryBitmap: Bitmap?,
        val elementBitmaps: Map<String, Bitmap> = emptyMap(),
    )

    private var currentSlot: FixedSpreadSlot? = null
    private var leftPage: RenderedPage? = null
    private var rightPage: RenderedPage? = null
    private var isRtlProgression: Boolean = false
    private var userScale: Float = MIN_SCALE
    private var panX: Float = 0f
    private var panY: Float = 0f
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private var isDragging: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.argb(48, 0, 0, 0)
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val leftPageRect = RectF()
    private val rightPageRect = RectF()

    var onRequestNextSpread: (() -> Unit)? = null
    var onRequestPreviousSpread: (() -> Unit)? = null
    var onToggleChrome: (() -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null

    val currentScale: Float get() = userScale
    val panOffsetX: Float get() = panX
    val panOffsetY: Float get() = panY
    val displayedSpread: FixedSpreadSlot? get() = currentSlot
    val displayedLeftPage: FixedPageDocument? get() = leftPage?.document
    val displayedRightPage: FixedPageDocument? get() = rightPage?.document
    val displayedLeftBitmap: Bitmap? get() = leftPage?.primaryBitmap
    val displayedRightBitmap: Bitmap? get() = rightPage?.primaryBitmap
    val displayedIsRtl: Boolean get() = isRtlProgression
    var canNavigatePrevious: Boolean = false
    var canNavigateNext: Boolean = false
    var renderEpoch: Long = 0L
        private set

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setZoom(userScale * detector.scaleFactor)
                return true
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (userScale > MIN_SCALE + 0.05f) resetZoom() else setZoom(DOUBLE_TAP_SCALE)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (userScale > MIN_SCALE + 0.05f || width <= 0) {
                    onToggleChrome?.invoke()
                    return true
                }
                val frac = e.x / width.toFloat()
                when {
                    frac < 0.25f -> if (isRtlProgression) onRequestNextSpread?.invoke() else onRequestPreviousSpread?.invoke()
                    frac > 0.75f -> if (isRtlProgression) onRequestPreviousSpread?.invoke() else onRequestNextSpread?.invoke()
                    else -> onToggleChrome?.invoke()
                }
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (userScale > MIN_SCALE + 0.05f) return false
                if (abs(velocityX) > abs(velocityY) && abs(velocityX) > 450f) {
                    if (velocityX < 0f) {
                        if (isRtlProgression) onRequestPreviousSpread?.invoke() else onRequestNextSpread?.invoke()
                    } else {
                        if (isRtlProgression) onRequestNextSpread?.invoke() else onRequestPreviousSpread?.invoke()
                    }
                    return true
                }
                return false
            }
        },
    )

    init {
        isFocusable = true
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setBackgroundColor(Color.rgb(24, 24, 28))
    }

    fun setSpread(
        slot: FixedSpreadSlot,
        left: RenderedPage?,
        right: RenderedPage?,
        isRtl: Boolean,
        resetTransform: Boolean = true,
    ) {
        currentSlot = slot
        leftPage = left
        rightPage = right
        isRtlProgression = isRtl
        if (resetTransform) {
            userScale = MIN_SCALE
            panX = 0f
            panY = 0f
        } else {
            clampPan()
        }
        renderEpoch++
        updateAccessibilityDescription()
        invalidate()
    }

    fun setZoom(scale: Float) {
        val clamped = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (abs(clamped - userScale) < 0.001f) return
        userScale = clamped
        if (userScale <= MIN_SCALE + 0.01f) {
            panX = 0f
            panY = 0f
        } else {
            clampPan()
        }
        onZoomChanged?.invoke(userScale)
        invalidate()
    }

    fun zoomIn() = setZoom(userScale * ZOOM_STEP)
    fun zoomOut() = setZoom(userScale / ZOOM_STEP)

    fun resetZoom() {
        userScale = MIN_SCALE
        panX = 0f
        panY = 0f
        onZoomChanged?.invoke(userScale)
        invalidate()
    }

    fun panBy(dx: Float, dy: Float) {
        if (userScale <= MIN_SCALE + 0.01f) return
        panX += dx
        panY += dy
        clampPan()
        invalidate()
    }

    fun getRenderedElementRect(spineIndex: Int, elementIndex: Int): RectF? {
        computeSpreadRects()
        val (page, rect) = when {
            leftPage?.document?.spineIndex == spineIndex -> leftPage!! to leftPageRect
            rightPage?.document?.spineIndex == spineIndex -> rightPage!! to rightPageRect
            else -> return null
        }
        if (rect.isEmpty) return null
        val el = page.document.elements.getOrNull(elementIndex) ?: return null
        val sx = rect.width() / page.document.viewport.width.toFloat()
        val sy = rect.height() / page.document.viewport.height.toFloat()
        return RectF(
            rect.left + el.x * sx,
            rect.top + el.y * sy,
            rect.left + (el.x + el.width) * sx,
            rect.top + (el.y + el.height) * sy,
        )
    }

    fun getRenderedPageRect(spineIndex: Int): RectF? {
        computeSpreadRects()
        return when {
            leftPage?.document?.spineIndex == spineIndex -> RectF(leftPageRect)
            rightPage?.document?.spineIndex == spineIndex -> RectF(rightPageRect)
            else -> null
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clampPan()
        invalidate()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (canNavigateNext) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_NEXT_PAGE_ID, "Next page"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.addAction(
                    if (isRtlProgression) AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT
                    else AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT,
                )
            }
        }
        if (canNavigatePrevious) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_PREVIOUS_PAGE_ID, "Previous page"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.addAction(
                    if (isRtlProgression) AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT
                    else AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT,
                )
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            ACTION_NEXT_PAGE_ID -> {
                if (!canNavigateNext) return false
                onRequestNextSpread?.invoke()
                return true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
            ACTION_PREVIOUS_PAGE_ID -> {
                if (!canNavigatePrevious) return false
                onRequestPreviousSpread?.invoke()
                return true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (action) {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT.id -> {
                    val allowed = if (isRtlProgression) canNavigatePrevious else canNavigateNext
                    if (!allowed) return false
                    if (isRtlProgression) onRequestPreviousSpread?.invoke() else onRequestNextSpread?.invoke()
                    return true
                }
                AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT.id -> {
                    val allowed = if (isRtlProgression) canNavigateNext else canNavigatePrevious
                    if (!allowed) return false
                    if (isRtlProgression) onRequestNextSpread?.invoke() else onRequestPreviousSpread?.invoke()
                    return true
                }
            }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isRtlProgression) onRequestPreviousSpread?.invoke() else onRequestNextSpread?.invoke()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isRtlProgression) onRequestNextSpread?.invoke() else onRequestPreviousSpread?.invoke()
                return true
            }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> {
                onRequestNextSpread?.invoke()
                return true
            }
            KeyEvent.KEYCODE_PAGE_UP -> {
                onRequestPreviousSpread?.invoke()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = true
                if (userScale > MIN_SCALE + 0.01f) parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && event.pointerCount == 1 && userScale > MIN_SCALE + 0.01f) {
                    panBy(event.x - lastTouchX, event.y - lastTouchY)
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_POINTER_UP -> isDragging = false
        }
        return true
    }

    private fun clampPan() {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val maxPanX = (vw * (userScale - 1f) / 2f).coerceAtLeast(0f)
        val maxPanY = (vh * (userScale - 1f) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    private fun computeSpreadRects() {
        leftPageRect.setEmpty()
        rightPageRect.setEmpty()
        val vw = (width - paddingLeft - paddingRight).toFloat()
        val vh = (height - paddingTop - paddingBottom).toFloat()
        if (vw <= 0f || vh <= 0f) return
        val lp = leftPage
        val rp = rightPage
        if (lp != null && rp != null) {
            val lVp = lp.document.viewport
            val rVp = rp.document.viewport
            val totalContentW = lVp.width.toFloat() + rVp.width.toFloat()
            val maxContentH = maxOf(lVp.height.toFloat(), rVp.height.toFloat())
            val scale = min((vw - PAGE_GAP_PX) / totalContentW, vh / maxContentH)
            val lW = lVp.width * scale
            val lH = lVp.height * scale
            val rW = rVp.width * scale
            val rH = rVp.height * scale
            val startX = paddingLeft + (vw - (lW + PAGE_GAP_PX + rW)) / 2f
            leftPageRect.set(startX, paddingTop + (vh - lH) / 2f, startX + lW, paddingTop + (vh + lH) / 2f)
            val rStartX = leftPageRect.right + PAGE_GAP_PX
            rightPageRect.set(rStartX, paddingTop + (vh - rH) / 2f, rStartX + rW, paddingTop + (vh + rH) / 2f)
        } else {
            val single = lp ?: rp ?: return
            val vp = single.document.viewport
            val scale = min(vw / vp.width.toFloat(), vh / vp.height.toFloat())
            val w = vp.width * scale
            val h = vp.height * scale
            val left = paddingLeft + (vw - w) / 2f
            val top = paddingTop + (vh - h) / 2f
            if (lp != null) leftPageRect.set(left, top, left + w, top + h)
            else rightPageRect.set(left, top, left + w, top + h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        computeSpreadRects()
        canvas.save()
        val cx = width / 2f
        val cy = height / 2f
        canvas.translate(cx + panX, cy + panY)
        canvas.scale(userScale, userScale)
        canvas.translate(-cx, -cy)
        leftPage?.let { if (!leftPageRect.isEmpty) drawPage(canvas, it, leftPageRect) }
        rightPage?.let { if (!rightPageRect.isEmpty) drawPage(canvas, it, rightPageRect) }
        canvas.restore()
    }

    private fun drawPage(canvas: Canvas, page: RenderedPage, rect: RectF) {
        val doc = page.document
        bgPaint.color = doc.backgroundColorArgb
        canvas.drawRect(rect, bgPaint)

        if (doc.kind == FixedPageKind.IMAGE_OR_SVG && page.primaryBitmap != null) {
            canvas.drawBitmap(page.primaryBitmap, null, rect, bitmapPaint)
        } else {
            val sx = rect.width() / doc.viewport.width.toFloat()
            val sy = rect.height() / doc.viewport.height.toFloat()
            val uniScale = min(sx, sy)
            for (el in doc.elements) {
                val elRect = RectF(
                    rect.left + el.x * sx,
                    rect.top + el.y * sy,
                    rect.left + (el.x + el.width) * sx,
                    rect.top + (el.y + el.height) * sy,
                )
                when (el) {
                    is FixedPageElement.ImageBox -> {
                        val bmp = page.elementBitmaps[el.entryPath] ?: page.primaryBitmap
                        if (bmp != null) canvas.drawBitmap(bmp, null, elRect, bitmapPaint)
                    }
                    is FixedPageElement.TextBox -> {
                        el.backgroundColorArgb?.let { bg ->
                            bgPaint.color = bg
                            canvas.drawRect(elRect, bgPaint)
                        }
                        textPaint.color = el.textColorArgb
                        textPaint.textSize = (el.fontSizePx * uniScale).coerceAtLeast(8f)
                        textPaint.typeface = when {
                            el.bold && el.italic -> Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
                            el.bold -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
                            el.italic -> Typeface.create(Typeface.SERIF, Typeface.ITALIC)
                            else -> Typeface.SERIF
                        }
                        val alignment = when (el.align) {
                            FixedTextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
                            FixedTextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                            FixedTextAlign.LEFT -> Layout.Alignment.ALIGN_NORMAL
                        }
                        val boxW = elRect.width().toInt().coerceAtLeast(1)
                        val sl = StaticLayout.Builder.obtain(el.text, 0, el.text.length, textPaint, boxW)
                            .setAlignment(alignment)
                            .setIncludePad(false)
                            .build()
                        canvas.save()
                        canvas.clipRect(elRect)
                        canvas.translate(elRect.left, elRect.top)
                        sl.draw(canvas)
                        canvas.restore()
                    }
                }
            }
        }
        canvas.drawRect(rect, borderPaint)
    }

    private fun updateAccessibilityDescription() {
        val pages = currentSlot?.readingOrderSpineIndices.orEmpty().mapNotNull { idx ->
            when {
                leftPage?.document?.spineIndex == idx -> leftPage?.document
                rightPage?.document?.spineIndex == idx -> rightPage?.document
                else -> null
            }
        }
        if (pages.isEmpty()) {
            contentDescription = "Fixed-layout page"
            return
        }
        val parts = pages.map { doc ->
            val label = "Page ${doc.spineIndex + 1}"
            if (doc.hasExtractableText) "$label: ${doc.accessibilityText}"
            else "$label: Image-only fixed page (no extractable text)"
        }
        contentDescription = parts.joinToString("\n")
    }
}
