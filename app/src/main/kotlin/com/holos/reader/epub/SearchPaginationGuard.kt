package com.holos.reader.epub

import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates search query generation and pagination cursor binding so a delayed page
 * from an earlier query or stress mode cannot re-populate results or re-enable Load more (#213).
 */
internal class SearchPaginationGuard(initialIgnoreAcute: Boolean = true) {
    private val generation = AtomicLong(0L)
    var nextCursorRowId: Long = 0L
        private set
    var nextCursorCharOffset: Int = -1
        private set
    var hasMore: Boolean = false
        private set
    var cursorQuery: String = ""
        private set
    var cursorIgnoreAcute: Boolean = initialIgnoreAcute
        private set
    var appendInFlight: Boolean = false
        private set

    fun invalidateImmediate() {
        generation.incrementAndGet()
        nextCursorRowId = 0L
        nextCursorCharOffset = -1
        hasMore = false
        cursorQuery = ""
        appendInFlight = false
    }

    fun currentGeneration(): Long = generation.get()

    fun beginQuery(query: String, ignoreAcute: Boolean, append: Boolean): Long? {
        val q = query.trim()
        if (!append) {
            val gen = generation.incrementAndGet()
            nextCursorRowId = 0L
            nextCursorCharOffset = -1
            hasMore = false
            cursorQuery = ""
            appendInFlight = false
            return gen
        }
        if (appendInFlight || !hasMore || q != cursorQuery || ignoreAcute != cursorIgnoreAcute) return null
        appendInFlight = true
        return generation.incrementAndGet()
    }

    fun failQuery(gen: Long) {
        if (generation.get() == gen) {
            appendInFlight = false
        }
    }

    fun commitPage(gen: Long, query: String, ignoreAcute: Boolean, nextRow: Long, nextOffset: Int, more: Boolean): Boolean {
        if (generation.get() != gen) return false
        appendInFlight = false
        nextCursorRowId = nextRow
        nextCursorCharOffset = nextOffset
        hasMore = more
        cursorQuery = query.trim()
        cursorIgnoreAcute = ignoreAcute
        return true
    }
}
