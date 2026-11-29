package com.holos.reader.ui

import org.junit.Assert.*
import org.junit.Test

class ReaderNavigationHistoryTest {
    @Test fun failedLoadDoesNotConsumeHistory() {
        val history = ReaderNavigationHistory()
        history.record(0 to 7)
        val failed = checkNotNull(history.undo(1 to 12))
        assertEquals(0 to 7, failed.destination)
        assertTrue(history.canUndo)
        assertFalse(history.canRedo)
        val retry = checkNotNull(history.undo(1 to 12))
        assertTrue(history.commit(retry))
        assertFalse(history.commit(failed))
        assertFalse(history.canUndo)
        assertEquals(1 to 12, history.redo(0 to 7)?.destination)
    }

    @Test fun supersededAndRepeatedCompletionsCannotCorruptHistory() {
        val history = ReaderNavigationHistory()
        history.record(0 to 1)
        val obsolete = checkNotNull(history.undo(1 to 2))
        history.record(1 to 2)
        assertFalse(history.commit(obsolete))
        val current = checkNotNull(history.undo(2 to 3))
        assertEquals(1 to 2, current.destination)
        assertTrue(history.commit(current))
        assertFalse(history.commit(current))
        assertEquals(0 to 1, history.undo(1 to 2)?.destination)
        assertEquals(2 to 3, history.redo(1 to 2)?.destination)
    }

    @Test fun branchingClearsRedoAndHistoryRemainsBounded() {
        val history = ReaderNavigationHistory(capacity = 2)
        history.record(0 to 1)
        history.record(1 to 2)
        history.record(1 to 2)
        history.record(2 to 3)
        assertTrue(history.commit(checkNotNull(history.undo(3 to 4))))
        assertTrue(history.commit(checkNotNull(history.undo(2 to 3))))
        assertFalse(history.canUndo)
        assertTrue(history.canRedo)
        history.record(4 to 5)
        assertFalse(history.canRedo)
        assertEquals(4 to 5, history.undo(5 to 6)?.destination)
    }
}
