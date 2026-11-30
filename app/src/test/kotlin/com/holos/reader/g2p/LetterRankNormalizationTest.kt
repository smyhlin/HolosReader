package com.holos.reader.g2p

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterRankNormalizationTest {
    private fun normalize(text: String) = UkrainianTextNormalizer.normalize(text)

    @Test
    fun expandsSupportedNamedRanksWithInflectionsAndSuffixes() {
        assertEquals(
            "ранг е\u0301ф, рангу е\u0301ф е\u0301ф, ранг е\u0301с, ранзі е\u0301с е\u0301с",
            normalize("ранг F, рангу FF, ранг S, ранзі SS"),
        )
        assertEquals(
            "Ранг бі\u0301 плю\u0301с, ранзі е\u0301кс, ранг е\u0301с е\u0301с е\u0301с, ранг сі\u0301 мі\u0301нус.",
            normalize("Ранг B+, ранзі EX, ранг SSS, ранг C-."),
        )
    }

    @Test
    fun expandsSkillListsAcrossNewlinesAndCyrillicHomoglyphsAndStripsParens() {
        assertEquals(
            "Навички: крок е\u0301с, удар е\u0301ф е\u0301ф, стрибок е\u0301с е\u0301с.",
            normalize("Навички: крок (S), удар (FF), стрибок (SS)."),
        )
        assertEquals(
            "Навички: Сталевий Кіготь бі\u0301, Штормовий Спис бі\u0301, Удар Грому е\u0301й, Грозова Розплата е\u0301с.",
            normalize("Навички:\nСталевий Кіготь (B), Штормовий Спис (В), Удар Грому (А), Грозова Розплата (S)."),
        )
    }

    @Test
    fun leavesNonRankContextsAndNegativeExamplesUnchanged() {
        assertEquals("опис (а), опис (б), пункт (В)", normalize("опис (A), опис (B), пункт (В)"))
        assertEquals("ранг абк, ранг бета", normalize("ранг ABC, ранг BETA"))
        assertEquals("ранг а/б", normalize("ранг A/B"))
        assertEquals("хттпс://ексампле.орґ/а/б", normalize("https://example.org/A/B"))
        assertEquals("ранг чотири, розділ дев'ять", normalize("ранг IV, розділ IX"))
        assertEquals("опис (с), фаст, кпу", normalize("опис (S), Fast, CPU"))
        assertEquals("ранг ефект, рангу ффд", normalize("ранг ефект, рангу FFD"))
    }
}
