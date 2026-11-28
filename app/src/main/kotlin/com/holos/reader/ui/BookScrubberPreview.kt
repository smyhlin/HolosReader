package com.holos.reader.ui

import com.holos.reader.tts.ReadingProgressPolicy
import kotlin.math.roundToInt

internal data class BookScrubberTarget(val chapter: Int, val fraction: Float) {
    fun blockIndex(blockCount: Int): Int = (fraction * (blockCount - 1).coerceAtLeast(0)).roundToInt()
}

/** A drag holds a viewport anchor and an independent preview target. */
internal class BookScrubberPreview {
    class Drag(val origin: Pair<Int, Int>) {
        var target: BookScrubberTarget? = null
            internal set
    }

    var active: Drag? = null
        private set

    fun start(chapter: Int, block: Int) {
        active = Drag(chapter to block)
    }

    fun finish(): Pair<Int, Int>? = active?.origin.also { active = null }

    fun latestTarget(drag: Drag, chapter: Int): BookScrubberTarget? =
        active?.takeIf { it === drag }?.target?.takeIf { it.chapter == chapter }
}

internal fun bookScrubberTarget(page: Int, totalPages: Int, starts: IntArray): BookScrubberTarget? {
    if (starts.size < 2) return null
    val clamped = page.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
    var lo = 0
    var hi = starts.size - 2
    var chapter = 0
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (starts[mid] <= clamped) {
            chapter = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    val start = starts[chapter]
    val pages = (starts[chapter + 1] - start).coerceAtLeast(1)
    return BookScrubberTarget(chapter, ReadingProgressPolicy.chapterFractionForPage(clamped, start, pages))
}
