package com.holos.reader.ui

enum class TapZoneAction { NONE, PAGE_UP, PAGE_DOWN, TOGGLE_CHROME }

object TapZoneScrollPolicy {
    private const val EDGE_GUTTER_FRACTION = 0.08f
    private const val TOP_BAND_FRACTION = 0.28f
    private const val BOTTOM_BAND_FRACTION = 0.72f
    private const val OVERLAP_RATIO = 0.88f

    fun classify(
        enabled: Boolean, x: Float, y: Float, width: Int, height: Int, hasActiveSelection: Boolean = false,
    ): TapZoneAction {
        if (hasActiveSelection || width <= 0 || height <= 0) return TapZoneAction.NONE
        val nx = x / width.toFloat(); val ny = y / height.toFloat()
        if (nx < EDGE_GUTTER_FRACTION || nx > 1f - EDGE_GUTTER_FRACTION) return TapZoneAction.NONE
        if (!enabled) return TapZoneAction.TOGGLE_CHROME
        return when {
            ny <= TOP_BAND_FRACTION -> TapZoneAction.PAGE_UP
            ny >= BOTTOM_BAND_FRACTION -> TapZoneAction.PAGE_DOWN
            else -> TapZoneAction.TOGGLE_CHROME
        }
    }

    fun scrollDeltaPx(viewportHeightPx: Int, action: TapZoneAction): Int {
        val step = (viewportHeightPx * OVERLAP_RATIO).toInt().coerceAtLeast(1)
        return when (action) {
            TapZoneAction.PAGE_UP -> -step
            TapZoneAction.PAGE_DOWN -> step
            TapZoneAction.TOGGLE_CHROME, TapZoneAction.NONE -> 0
        }
    }
}
