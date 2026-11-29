package com.holos.reader.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPreparedStressBoundaryTest {
    @Test
    fun tightNegotiatedLimitsPreserveWholeMarkedWords() {
        val pieces = readerNarrationSegments("То замо́к і за́мок.", 7) { it }
        assertEquals("То замо́к і за́мок.", pieces.joinToString(" "))
        assertTrue(pieces.all { it.codePointCount(0, it.length) <= 7 })
        assertEquals(ReaderApiProblem.PREPARATION_FAILED, assertThrows(ReaderApiException::class.java) {
            readerNarrationSegments("Це замо́к.", 5) { it }
        }.problem)
    }

    @Test
    fun datesAndDigitsStayVerbalizedAtSegmentBoundaries() {
        val raw = "Було 12 яблук. Дата 22.08.2025."
        val one = readerNarrationSegments(raw, 2000) { it }.single()
        val split = readerNarrationSegments(raw, 16) { it }
        assertTrue(split.size > 1)
        assertTrue(split.all { it.codePointCount(0, it.length) <= 16 })
        assertFalse(split.joinToString(" ").any(Char::isDigit))
        assertEquals(one, split.joinToString(" "))
    }
}
