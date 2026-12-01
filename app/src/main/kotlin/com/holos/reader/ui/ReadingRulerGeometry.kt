package com.holos.reader.ui

import kotlin.math.abs

/**
 * Pure geometry calculator for the manual Reading Ruler overlay.
 *
 * Snaps the ruler band to actual rendered wrapped text lines inside the reader
 * viewport (including at `font_scale=2.0` or custom line-spacing) and falls back
 * gracefully when no text lines are visible (e.g. full-viewport illustration).
 */
data class WrappedLineBand(
    val topPx: Float,
    val bottomPx: Float,
) {
    val heightPx: Float get() = (bottomPx - topPx).coerceAtLeast(1f)
    val centerYPx: Float get() = (topPx + bottomPx) * 0.5f
}

data class RulerPlacement(
    val topPx: Float,
    val bottomPx: Float,
    val handleCenterYPx: Float,
    val trackedLineStart: Int,
    val trackedLineCount: Int,
) {
    val heightPx: Float get() = (bottomPx - topPx).coerceAtLeast(0f)
}

object ReadingRulerGeometry {
    const val MIN_LINES = 1
    const val MAX_LINES = 5
    const val DEFAULT_LINES = 1

    const val MIN_OPACITY_PCT = 10
    const val MAX_OPACITY_PCT = 50
    const val DEFAULT_OPACITY_PCT = 20

    const val DEFAULT_POSITION_FRACTION = 0.38f

    fun clampLines(lines: Int): Int = lines.coerceIn(MIN_LINES, MAX_LINES)

    fun clampOpacityPct(pct: Int): Int = pct.coerceIn(MIN_OPACITY_PCT, MAX_OPACITY_PCT)

    fun clampFraction(fraction: Float): Float =
        if (fraction.isNaN() || fraction.isInfinite()) DEFAULT_POSITION_FRACTION else fraction.coerceIn(0f, 1f)

    fun bandAlphaFromPct(pct: Int): Int {
        val clamped = clampOpacityPct(pct)
        return ((clamped / 100f) * 255f).toInt().coerceIn(20, 140)
    }

    fun computePlacement(
        viewportHeightPx: Float,
        anchorFraction: Float,
        lineCount: Int,
        visibleLines: List<WrappedLineBand>,
        fallbackLineHeightPx: Float,
        topInsetPx: Float = 0f,
        bottomInsetPx: Float = 0f,
    ): RulerPlacement {
        val safeViewportH = viewportHeightPx.coerceAtLeast(1f)
        val safeTop = topInsetPx.coerceIn(0f, safeViewportH)
        val safeBottom = (safeViewportH - bottomInsetPx).coerceIn(safeTop + 1f, safeViewportH)
        val usableH = (safeBottom - safeTop).coerceAtLeast(1f)
        val frac = clampFraction(anchorFraction)
        val linesWanted = clampLines(lineCount)
        val anchorY = safeTop + frac * usableH
        val safeFallbackLineH = fallbackLineHeightPx.coerceAtLeast(12f)

        val validLines = visibleLines
            .filter { it.bottomPx > safeTop && it.topPx < safeBottom && it.bottomPx > it.topPx }
            .sortedBy { it.topPx }

        if (validLines.isEmpty()) {
            val bandH = (safeFallbackLineH * linesWanted).coerceAtMost(usableH)
            val top = (anchorY - bandH * 0.5f).coerceIn(safeTop, (safeBottom - bandH).coerceAtLeast(safeTop))
            val bottom = (top + bandH).coerceAtMost(safeBottom)
            return RulerPlacement(
                topPx = top,
                bottomPx = bottom,
                handleCenterYPx = ((top + bottom) * 0.5f).coerceIn(safeTop, safeBottom),
                trackedLineStart = -1,
                trackedLineCount = 0,
            )
        }

        // Find the actual wrapped line whose span contains anchorY, or the closest line center.
        var startIdx = validLines.indexOfFirst { anchorY >= it.topPx && anchorY <= it.bottomPx }
        if (startIdx < 0) {
            var bestIdx = 0
            var bestDist = Float.MAX_VALUE
            for (i in validLines.indices) {
                val dist = abs(validLines[i].centerYPx - anchorY)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            startIdx = bestIdx
        }

        val endIdx = (startIdx + linesWanted - 1).coerceAtMost(validLines.lastIndex)
        val trackedCount = endIdx - startIdx + 1
        var top = validLines[startIdx].topPx
        var bottom = validLines[endIdx].bottomPx

        // If near the end of visible lines and fewer than linesWanted remain, extend downward
        // using median visible line height so the band visually keeps consistent N-line height.
        val missingLines = linesWanted - trackedCount
        if (missingLines > 0) {
            val medianLineH = medianHeight(validLines, safeFallbackLineH)
            bottom = (bottom + missingLines * medianLineH).coerceAtMost(safeBottom)
        }

        top = top.coerceIn(safeTop, safeBottom)
        bottom = bottom.coerceIn(top + 1f, safeBottom)
        val centerY = ((top + bottom) * 0.5f).coerceIn(safeTop, safeBottom)
        return RulerPlacement(
            topPx = top,
            bottomPx = bottom,
            handleCenterYPx = centerY,
            trackedLineStart = startIdx,
            trackedLineCount = trackedCount,
        )
    }

    /**
     * Steps the ruler anchor fraction up (`deltaLines < 0`) or down (`deltaLines > 0`)
     * by actual wrapped lines, falling back to `fallbackLineHeightPx` when no lines exist.
     */
    fun stepFractionByLines(
        currentFraction: Float,
        deltaLines: Int,
        viewportHeightPx: Float,
        visibleLines: List<WrappedLineBand>,
        fallbackLineHeightPx: Float,
        topInsetPx: Float = 0f,
        bottomInsetPx: Float = 0f,
    ): Float {
        if (deltaLines == 0) return clampFraction(currentFraction)
        val safeViewportH = viewportHeightPx.coerceAtLeast(1f)
        val safeTop = topInsetPx.coerceIn(0f, safeViewportH)
        val safeBottom = (safeViewportH - bottomInsetPx).coerceIn(safeTop + 1f, safeViewportH)
        val usableH = (safeBottom - safeTop).coerceAtLeast(1f)
        val curFrac = clampFraction(currentFraction)

        val validLines = visibleLines
            .filter { it.bottomPx > safeTop && it.topPx < safeBottom && it.bottomPx > it.topPx }
            .sortedBy { it.topPx }

        if (validLines.size >= 2) {
            val anchorY = safeTop + curFrac * usableH
            var curIdx = validLines.indexOfFirst { anchorY >= it.topPx && anchorY <= it.bottomPx }
            if (curIdx < 0) {
                curIdx = validLines.indices.minByOrNull { abs(validLines[it].centerYPx - anchorY) } ?: 0
            }
            val targetIdx = (curIdx + deltaLines).coerceIn(0, validLines.lastIndex)
            return ((validLines[targetIdx].centerYPx - safeTop) / usableH).coerceIn(0f, 1f)
        }

        val stepFrac = (fallbackLineHeightPx.coerceAtLeast(12f) * deltaLines) / usableH
        return (curFrac + stepFrac).coerceIn(0f, 1f)
    }

    private fun medianHeight(lines: List<WrappedLineBand>, fallback: Float): Float {
        if (lines.isEmpty()) return fallback
        val sorted = lines.map { it.heightPx }.sorted()
        return sorted[sorted.size / 2].coerceAtLeast(12f)
    }
}
