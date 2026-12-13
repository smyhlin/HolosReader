package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchPaginationGuardTest {

    @Test
    fun `delayed page from previous query is rejected immediately on text edit before debounce fires`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        val gen1 = requireNotNull(guard.beginQuery("замок", ignoreAcute = true, append = false))

        // User edits text while gen1 is still in flight (before 220ms debounce fires)
        guard.invalidateImmediate()

        // Delayed response for gen1 arrives -> must be rejected and must not restore hasMore or cursor
        assertFalse(guard.commitPage(gen1, "замок", ignoreAcute = true, nextRow = 42L, nextOffset = 10, more = true))
        assertFalse(guard.hasMore)
        assertEquals(0L, guard.nextCursorRowId)
        assertNull(guard.beginQuery("замок", ignoreAcute = true, append = true))
    }

    @Test
    fun `stress toggle invalidates previous cursor and rejects stale append or delayed page`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        val gen1 = requireNotNull(guard.beginQuery("за́мок", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(gen1, "за́мок", ignoreAcute = true, nextRow = 15L, nextOffset = 4, more = true))
        assertTrue(guard.hasMore)

        // Switching exact-stress mode starts a fresh generation and clears cursor
        val gen2 = requireNotNull(guard.beginQuery("за́мок", ignoreAcute = false, append = false))
        assertFalse(guard.hasMore)
        assertEquals(0L, guard.nextCursorRowId)
        assertNull(guard.beginQuery("за́мок", ignoreAcute = true, append = true))

        // Fresh gen2 commits cleanly and allows matching append
        assertTrue(guard.commitPage(gen2, "за́мок", ignoreAcute = false, nextRow = 30L, nextOffset = 8, more = true))
        assertNotNull(guard.beginQuery("за́мок", ignoreAcute = false, append = true))
    }

    @Test
    fun `stovidsotkova load more then mayachok rejects delayed append and binds fresh page`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        val genA1 = requireNotNull(guard.beginQuery("стовідсоткова", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(genA1, "стовідсоткова", ignoreAcute = true, nextRow = 40L, nextOffset = 12, more = true))
        assertTrue(guard.hasMore)

        // Load more starts page 2 for query A
        val genA2 = requireNotNull(guard.beginQuery("стовідсоткова", ignoreAcute = true, append = true))
        assertTrue(guard.appendInFlight)

        // Duplicate Load more tap while page 2 is still in flight must be ignored
        assertNull(guard.beginQuery("стовідсоткова", ignoreAcute = true, append = true))

        // User switches query to Маячок before A's page 2 completes
        guard.invalidateImmediate()
        assertFalse(guard.appendInFlight)
        val genB1 = requireNotNull(guard.beginQuery("Маячок", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(genB1, "Маячок", ignoreAcute = true, nextRow = 99L, nextOffset = 3, more = false))

        // Delayed page 2 for стовідсоткова arrives late -> rejected without touching Маячок cursor
        assertFalse(guard.commitPage(genA2, "стовідсоткова", ignoreAcute = true, nextRow = 80L, nextOffset = 5, more = true))
        assertEquals("Маячок", guard.cursorQuery)
        assertEquals(99L, guard.nextCursorRowId)
        assertFalse(guard.hasMore)
    }

    @Test
    fun `failed append clears appendInFlight so retry can proceed cleanly`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        val gen1 = requireNotNull(guard.beginQuery("стовідсоткова", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(gen1, "стовідсоткова", ignoreAcute = true, nextRow = 40L, nextOffset = 0, more = true))

        val genAppend1 = requireNotNull(guard.beginQuery("стовідсоткова", ignoreAcute = true, append = true))
        assertTrue(guard.appendInFlight)
        guard.failQuery(genAppend1)
        assertFalse(guard.appendInFlight)
        assertTrue(guard.hasMore)

        val genAppend2 = requireNotNull(guard.beginQuery("стовідсоткова", ignoreAcute = true, append = true))
        assertTrue(guard.commitPage(genAppend2, "стовідсоткова", ignoreAcute = true, nextRow = 60L, nextOffset = 0, more = false))
        assertFalse(guard.appendInFlight)
        assertFalse(guard.hasMore)
    }

    @Test
    fun `exhausted partial index probes tail after index advances without redundant re-probes`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        guard.onIndexProgress(50)

        // Page 1 (40 hits) + Load more page 2 (25 hits -> 65 total, exhausted on partial index 50/100)
        val gen1 = requireNotNull(guard.beginQuery("артефакт", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(gen1, "артефакт", ignoreAcute = true, nextRow = 40L, nextOffset = 5, more = true))
        val gen2 = requireNotNull(guard.beginQuery("артефакт", ignoreAcute = true, append = true))
        assertTrue(guard.commitPage(gen2, "артефакт", ignoreAcute = true, nextRow = 65L, nextOffset = 3, more = false))
        assertFalse(guard.hasMore)
        assertFalse(guard.needsTailRefresh("артефакт", ignoreAcute = true))
        // Ordinary append still rejected when exhausted
        assertNull(guard.beginQuery("артефакт", ignoreAcute = true, append = true))
        assertNull(guard.beginQuery("артефакт", ignoreAcute = true, append = true, tailRefresh = true))

        // Indexing completes chapters 51..100 -> tail probe allowed from cursor (65, 3)
        guard.onIndexProgress(100)
        assertTrue(guard.needsTailRefresh("артефакт", ignoreAcute = true))
        val tailGen = requireNotNull(guard.beginQuery("артефакт", ignoreAcute = true, append = true, tailRefresh = true))
        assertEquals(65L, guard.nextCursorRowId)
        assertEquals(3, guard.nextCursorCharOffset)
        // Duplicate probe while in flight is rejected
        assertNull(guard.beginQuery("артефакт", ignoreAcute = true, append = true, tailRefresh = true))

        // Commit 10 new hits (or 0 new hits) at completed snapshot 100
        assertTrue(guard.commitPage(tailGen, "артефакт", ignoreAcute = true, nextRow = 75L, nextOffset = 2, more = false))
        assertEquals(75L, guard.nextCursorRowId)
        assertEquals(100, guard.committedIndexProgress)
        assertFalse(guard.needsTailRefresh("артефакт", ignoreAcute = true))
        // Repeated progress callback at 100 does not trigger another probe
        guard.onIndexProgress(100)
        assertFalse(guard.needsTailRefresh("артефакт", ignoreAcute = true))
    }

    @Test
    fun `tail refresh returning more than one page re-enables Load more pagination`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        guard.onIndexProgress(50)

        val gen1 = requireNotNull(guard.beginQuery("магія", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(gen1, "магія", ignoreAcute = true, nextRow = 40L, nextOffset = 0, more = true))
        val gen2 = requireNotNull(guard.beginQuery("магія", ignoreAcute = true, append = true))
        assertTrue(guard.commitPage(gen2, "магія", ignoreAcute = true, nextRow = 65L, nextOffset = 1, more = false))

        // Index finishes with >40 new matches -> tail probe commits hasMore = true
        guard.onIndexProgress(100)
        val tailGen = requireNotNull(guard.beginQuery("магія", ignoreAcute = true, append = true, tailRefresh = true))
        assertTrue(guard.commitPage(tailGen, "магія", ignoreAcute = true, nextRow = 105L, nextOffset = 4, more = true))
        assertTrue(guard.hasMore)
        assertFalse(guard.needsTailRefresh("магія", ignoreAcute = true))

        // User can now tap Load more normally to fetch remaining hits
        val nextPageGen = requireNotNull(guard.beginQuery("магія", ignoreAcute = true, append = true))
        assertTrue(guard.commitPage(nextPageGen, "магія", ignoreAcute = true, nextRow = 120L, nextOffset = 9, more = false))
        assertFalse(guard.hasMore)
        assertEquals(120L, guard.nextCursorRowId)
    }

    @Test
    fun `index completion during in-flight Load more reconciles via tail refresh after commit`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        guard.onIndexProgress(50)

        val gen1 = requireNotNull(guard.beginQuery("дракон", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(gen1, "дракон", ignoreAcute = true, nextRow = 40L, nextOffset = 0, more = true))

        // Load more starts at snapshot 50
        val gen2 = requireNotNull(guard.beginQuery("дракон", ignoreAcute = true, append = true))
        assertTrue(guard.appendInFlight)

        // Indexing completes while gen2 is still running
        guard.onIndexProgress(100)
        assertTrue(guard.pendingTailRefresh)
        assertFalse(guard.needsTailRefresh("дракон", ignoreAcute = true)) // blocked until gen2 finishes

        // gen2 commits exhausted (hasMore = false) against snapshot 50 -> triggers tail refresh
        assertTrue(guard.commitPage(gen2, "дракон", ignoreAcute = true, nextRow = 65L, nextOffset = 7, more = false))
        assertEquals(50, guard.committedIndexProgress)
        assertTrue(guard.needsTailRefresh("дракон", ignoreAcute = true))

        val tailGen = requireNotNull(guard.beginQuery("дракон", ignoreAcute = true, append = true, tailRefresh = true))
        assertTrue(guard.commitPage(tailGen, "дракон", ignoreAcute = true, nextRow = 75L, nextOffset = 1, more = false))
        assertEquals(100, guard.committedIndexProgress)
        assertFalse(guard.needsTailRefresh("дракон", ignoreAcute = true))
    }

    @Test
    fun `query edit or stress mode toggle invalidates in-flight tail refresh`() {
        val guard = SearchPaginationGuard(initialIgnoreAcute = true)
        guard.onIndexProgress(50)

        val gen1 = requireNotNull(guard.beginQuery("за́мок", ignoreAcute = true, append = false))
        assertTrue(guard.commitPage(gen1, "за́мок", ignoreAcute = true, nextRow = 20L, nextOffset = 2, more = false))

        guard.onIndexProgress(100)
        val tailGen = requireNotNull(guard.beginQuery("за́мок", ignoreAcute = true, append = true, tailRefresh = true))

        // User toggles stress mode before tail probe completes
        guard.invalidateImmediate()
        assertFalse(guard.commitPage(tailGen, "за́мок", ignoreAcute = true, nextRow = 35L, nextOffset = 4, more = true))
        assertFalse(guard.hasMore)
        assertFalse(guard.needsTailRefresh("за́мок", ignoreAcute = false))

        // Fresh query in exact-stress mode commits against already-observed snapshot 100
        val freshGen = requireNotNull(guard.beginQuery("за́мок", ignoreAcute = false, append = false))
        assertTrue(guard.commitPage(freshGen, "за́мок", ignoreAcute = false, nextRow = 12L, nextOffset = 0, more = false))
        assertEquals(100, guard.committedIndexProgress)
        assertFalse(guard.needsTailRefresh("за́мок", ignoreAcute = false))
    }
}
