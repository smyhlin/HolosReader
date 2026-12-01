package com.holos.reader.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.min

/**
 * Interactive pinch-to-zoom, double-tap, and drag-to-pan ImageView for the EPUB illustration
 * gallery viewer (#189).
 *
 * Also exposes programmatic [zoomIn], [zoomOut], [resetZoom], and [panBy] so both TalkBack/button
 * controls and UI tests can drive zoom/pan deterministically.
 */
class ZoomableImageView(context: Context) : ImageView(context) {

    companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 4.0f
        const val DOUBLE_TAP_SCALE = 2.5f
        private const val ZOOM_STEP = 1.5f
    }

    private val drawMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private var baseScale = 1f
    private var userScale = MIN_SCALE
    private var panX = 0f
    private var panY = 0f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false

    var onZoomChanged: ((Float) -> Unit)? = null

    val currentScale: Float
        get() = userScale

    val panOffsetX: Float
        get() = panX

    val panOffsetY: Float
        get() = panY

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
                if (userScale > MIN_SCALE + 0.05f) {
                    resetZoom()
                } else {
                    setZoom(DOUBLE_TAP_SCALE)
                }
                return true
            }
        },
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        userScale = MIN_SCALE
        panX = 0f
        panY = 0f
        super.setImageBitmap(bm)
        updateMatrix()
        onZoomChanged?.invoke(userScale)
    }

    override fun setImageDrawable(drawable: Drawable?) {
        userScale = MIN_SCALE
        panX = 0f
        panY = 0f
        super.setImageDrawable(drawable)
        updateMatrix()
        onZoomChanged?.invoke(userScale)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateMatrix()
    }

    fun setZoom(scale: Float) {
        val clamped = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (abs(clamped - userScale) < 0.001f) return
        userScale = clamped
        if (userScale <= MIN_SCALE + 0.01f) {
            panX = 0f
            panY = 0f
        }
        updateMatrix()
        onZoomChanged?.invoke(userScale)
    }

    fun zoomIn() = setZoom(userScale * ZOOM_STEP)

    fun zoomOut() = setZoom(userScale / ZOOM_STEP)

    fun resetZoom() {
        userScale = MIN_SCALE
        panX = 0f
        panY = 0f
        updateMatrix()
        onZoomChanged?.invoke(userScale)
    }

    fun panBy(dx: Float, dy: Float) {
        if (userScale <= MIN_SCALE + 0.01f) return
        panX += dx
        panY += dy
        updateMatrix()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return super.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = true
                if (userScale > MIN_SCALE + 0.01f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && event.pointerCount == 1 && userScale > MIN_SCALE + 0.01f) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    panBy(dx, dy)
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                isDragging = false
            }
        }
        return true
    }

    private fun updateMatrix() {
        val d = drawable ?: return
        val vw = (width - paddingLeft - paddingRight).toFloat()
        val vh = (height - paddingTop - paddingBottom).toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        baseScale = min(vw / dw, vh / dh)
        val effectiveScale = baseScale * userScale
        val scaledW = dw * effectiveScale
        val scaledH = dh * effectiveScale

        val maxPanX = ((scaledW - vw) / 2f).coerceAtLeast(0f)
        val maxPanY = ((scaledH - vh) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val tx = (vw - scaledW) / 2f + panX
        val ty = (vh - scaledH) / 2f + panY

        drawMatrix.reset()
        drawMatrix.postScale(effectiveScale, effectiveScale)
        drawMatrix.postTranslate(tx, ty)
        drawMatrix.getValues(matrixValues)
        imageMatrix = drawMatrix
    }
}
