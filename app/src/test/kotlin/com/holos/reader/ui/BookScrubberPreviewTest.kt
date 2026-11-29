package com.holos.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookScrubberPreviewTest {
    @Test
    fun crossChapterPreviewAndCommitUseTheSamePageMapping() {
        val starts = intArrayOf(0, 5, 9)
        assertEquals(0, bookScrubberTarget(4, 9, starts)?.chapter)
        assertEquals(1, bookScrubberTarget(5, 9, starts)?.chapter)
        assertEquals(0, bookScrubberTarget(5, 9, starts)?.blockIndex(20))
        assertEquals(19, bookScrubberTarget(8, 9, starts)?.blockIndex(20))
        assertNull(bookScrubberTarget(0, 1, intArrayOf()))
    }

    @Test
    fun staleLoadCannotReplaceTheLatestDestinationOrSurviveTheGesture() {
        val preview = BookScrubberPreview()
        preview.start(0, 3)
        val first = checkNotNull(preview.active)
        first.target = BookScrubberTarget(1, 0.25f)
        first.target = BookScrubberTarget(2, 0.50f)
        assertNull(preview.latestTarget(first, 1))
        assertEquals(first.target, preview.latestTarget(first, 2))
        assertEquals(0 to 3, preview.finish())
        assertNull(preview.finish())

        preview.start(1, 4)
        checkNotNull(preview.active).target = BookScrubberTarget(2, 0.75f)
        assertNull(preview.latestTarget(first, 2))
    }
}
