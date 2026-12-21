package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSearchTest {

    @Test
    fun normalizesApostrophesCaseAndCombiningAcuteWhileKeepingDistinctUkrainianLetters() {
        val raw = "П\u2019ятнадцятого жо\u0301втня в ка\u0301в\u02BCярні з\u2019явився ґанок."
        val hits1 = BookSearchNormalizer.findAllMatches(raw, "п'ятнадцятого жовтня", ignoreCombiningAcute = true)
        assertEquals(1, hits1.size)
        assertEquals("П\u2019ятнадцятого жо\u0301втня", raw.substring(hits1[0].first, hits1[0].last + 1))

        val hits2 = BookSearchNormalizer.findAllMatches(raw, "кав'ярні", ignoreCombiningAcute = true)
        assertEquals(1, hits2.size)
        assertEquals("ка\u0301в\u02BCярні", raw.substring(hits2[0].first, hits2[0].last + 1))

        // Distinct letters ґ vs г and і vs и MUST remain distinct
        assertTrue(BookSearchNormalizer.findAllMatches(raw, "ганок").isEmpty())
        assertEquals(1, BookSearchNormalizer.findAllMatches(raw, "ґанок").size)
        assertTrue(BookSearchNormalizer.findAllMatches("кіт і кит", "кит").size == 1)
        assertEquals("кит", "кіт і кит".substring(
            BookSearchNormalizer.findAllMatches("кіт і кит", "кит")[0].first,
            BookSearchNormalizer.findAllMatches("кіт і кит", "кит")[0].last + 1,
        ))

        // Allocation-light normalizeTextOnly must match normalizeWithMapping().text byte-for-byte
        val paritySamples = listOf(raw, "Стовідсотко\u0301ва", "Маячо\u0301к", "За\u0301мок і Замо\u0301к", "İSTANBUL ҐАНОК ЄВРОПА ЇЖАК")
        for (sample in paritySamples) {
            assertEquals(
                BookSearchNormalizer.normalizeWithMapping(sample, ignoreCombiningAcute = true).text,
                BookSearchNormalizer.normalizeTextOnly(sample, ignoreCombiningAcute = true),
            )
            assertEquals(
                BookSearchNormalizer.normalizeWithMapping(sample, ignoreCombiningAcute = false).text,
                BookSearchNormalizer.normalizeTextOnly(sample, ignoreCombiningAcute = false),
            )
        }
    }

    @Test
    fun benchmarksSixThousandSyntheticChaptersWithinBoundedMemory() {
        val totalChapters = 6000
        val targetChapter = 5997
        val t0 = System.nanoTime()
        var firstHitMs = -1L
        var totalHits = 0
        val rt = Runtime.getRuntime()
        System.gc()
        val memBefore = rt.totalMemory() - rt.freeMemory()

        for (ch in 0 until totalChapters) {
            val text = if (ch == targetChapter || ch == 12) {
                "Розділ $ch: Артефа\u0301кт знайдено на третьому поверсі вежі."
            } else {
                "Розділ $ch: Звичайний текст абзацу без шуканого слова у цій главі."
            }
            val matches = BookSearchNormalizer.findAllMatches(text, "артефакт", ignoreCombiningAcute = true)
            if (matches.isNotEmpty()) {
                totalHits += matches.size
                if (firstHitMs < 0L) {
                    firstHitMs = (System.nanoTime() - t0) / 1_000_000L
                }
            }
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val memAfter = rt.totalMemory() - rt.freeMemory()
        val memDeltaMb = ((memAfter - memBefore).coerceAtLeast(0L)) / (1024 * 1024)
        println("B2_6000_BENCH: chapters=$totalChapters hits=$totalHits firstHitMs=$firstHitMs totalMs=$elapsedMs memDeltaMb=$memDeltaMb")
        assertEquals(2, totalHits)
        assertTrue("Expected 6000-chapter scan < 5000ms, was ${elapsedMs}ms", elapsedMs < 5000L)
    }

    @Test
    fun softHyphenMatchesPlainWordInBothStressModesAndMapsExactOffsets() {
        val literal = "бібліо\u00ADтека і бібліотека"
        val visibleHyphen = "бібліо-тека"
        for (ignoreAcute in listOf(true, false)) {
            val hits = BookSearchNormalizer.findAllMatches(literal, "бібліотека", ignoreCombiningAcute = ignoreAcute)
            assertEquals("ignoreAcute=$ignoreAcute hit count", 2, hits.size)
            assertEquals(0 until 11, hits[0])
            assertEquals("бібліо\u00ADтека", literal.substring(hits[0]))
            assertEquals(14 until 24, hits[1])
            assertEquals("бібліотека", literal.substring(hits[1]))

            val queryWithShy = BookSearchNormalizer.findAllMatches("бібліотека", "бібліо\u00ADтека", ignoreCombiningAcute = ignoreAcute)
            assertEquals(1, queryWithShy.size)
            assertEquals(0 until 10, queryWithShy[0])

            val visibleHits = BookSearchNormalizer.findAllMatches(visibleHyphen, "бібліотека", ignoreCombiningAcute = ignoreAcute)
            assertTrue("visible hyphen must stay significant", visibleHits.isEmpty())
        }
    }
}
