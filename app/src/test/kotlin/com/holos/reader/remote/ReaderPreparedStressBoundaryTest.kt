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

    @Test
    fun supplementaryDecimalDigitsPrepareCleanlyAndRejectUnpreparedDigits() {
        val control = readerNarrationSegments("Відстань до станції 12 км.", 2000) { it }.single()
        val adlam = readerNarrationSegments("Відстань до станції \uD83A\uDD51\uD83A\uDD52 км.", 2000) { it }.single()
        val osmanya = readerNarrationSegments("Відстань до станції \uD801\uDCA1\uD801\uDCA2 км.", 2000) { it }.single()
        assertEquals(control, adlam)
        assertEquals(control, osmanya)
        assertFalse(adlam.codePoints().anyMatch(Character::isDigit))
        assertFalse(osmanya.codePoints().anyMatch(Character::isDigit))

        // Prepared-text validation still rejects genuinely unprepared supplementary digits from stressify
        assertEquals(ReaderApiProblem.PREPARATION_FAILED, assertThrows(ReaderApiException::class.java) {
            readerNarrationSegments("Тест.", 2000) { "$it \uD83A\uDD51" }
        }.problem)
    }
}
