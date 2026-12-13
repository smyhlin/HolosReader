package com.holos.reader.epub

import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates search query generation, pagination cursor binding, and incremental index
 * tail-refresh reconciliation so delayed pages cannot corrupt results (#213) and newly
 * indexed chapters still surface after Load more exhausts a partial index (#627).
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
    var lastObservedIndexProgress: Int = 0
        private set
    var committedIndexProgress: Int = -1
        private set
    var pendingTailRefresh: Boolean = false
        private set
    private var inFlightIndexProgress: Int = 0

    fun invalidateImmediate() {
        generation.incrementAndGet()
        nextCursorRowId = 0L
        nextCursorCharOffset = -1
        hasMore = false
        cursorQuery = ""
        appendInFlight = false
        committedIndexProgress = -1
        pendingTailRefresh = false
    }

    fun currentGeneration(): Long = generation.get()

    /**
     * Records the latest indexed-chapter count reported by incremental indexing.
     * If an append or tail refresh is currently in flight while the index advances,
     * marks [pendingTailRefresh] so the dialog reconciles once the in-flight page commits.
     */
    fun onIndexProgress(indexedChapters: Int) {
        if (indexedChapters > lastObservedIndexProgress) {
            lastObservedIndexProgress = indexedChapters
            if (appendInFlight && lastObservedIndexProgress > inFlightIndexProgress) {
                pendingTailRefresh = true
            }
        }
    }

    /**
     * Returns true when an exhausted page for [query]/[ignoreAcute] was committed against
     * an older index snapshot and should probe after the last committed cursor for newly indexed matches.
     */
    fun needsTailRefresh(query: String, ignoreAcute: Boolean): Boolean {
        val q = query.trim()
        if (q.isEmpty() || appendInFlight || hasMore) return false
        if (cursorQuery.isEmpty() || q != cursorQuery || ignoreAcute != cursorIgnoreAcute) return false
        if (committedIndexProgress < 0) return false
        return pendingTailRefresh || lastObservedIndexProgress > committedIndexProgress
    }

    fun beginQuery(query: String, ignoreAcute: Boolean, append: Boolean, tailRefresh: Boolean = false): Long? {
        val q = query.trim()
        if (!append) {
            val gen = generation.incrementAndGet()
            nextCursorRowId = 0L
            nextCursorCharOffset = -1
            hasMore = false
            cursorQuery = ""
            appendInFlight = false
            committedIndexProgress = -1
            pendingTailRefresh = false
            inFlightIndexProgress = lastObservedIndexProgress
            return gen
        }
        if (appendInFlight || q != cursorQuery || ignoreAcute != cursorIgnoreAcute) return null
        if (tailRefresh) {
            if (hasMore || committedIndexProgress < 0 || (!pendingTailRefresh && lastObservedIndexProgress <= committedIndexProgress)) {
                return null
            }
            pendingTailRefresh = false
        } else if (!hasMore) {
            return null
        }
        appendInFlight = true
        inFlightIndexProgress = lastObservedIndexProgress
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
        committedIndexProgress = inFlightIndexProgress
        pendingTailRefresh = !more && lastObservedIndexProgress > committedIndexProgress
        return true
    }
}
