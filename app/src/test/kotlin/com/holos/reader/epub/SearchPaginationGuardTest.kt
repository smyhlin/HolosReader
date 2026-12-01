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
}
