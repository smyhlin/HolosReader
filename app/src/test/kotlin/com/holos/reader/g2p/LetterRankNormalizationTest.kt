package com.holos.reader.g2p

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterRankNormalizationTest {
    private fun normalize(text: String) = UkrainianTextNormalizer.normalize(text)

    @Test
    fun expandsOnlySupportedStandaloneNamedRanks() {
        assertEquals("ранг еф, рангу еф еф, ранг ес, ранзі сс", normalize("ранг F, рангу FF, ранг S, ранзі SS"))
        assertEquals("Ранг ес ес.", normalize("Ранг SS."))
    }

    @Test
    fun expandsMultipleRankLabelsInAnExplicitSkillList() {
        assertEquals(
            "Навички: крок (ес), удар (еф еф), стрибок (ес ес).",
            normalize("Навички: крок (S), удар (FF), стрибок (SS)."),
        )
    }

    @Test
    fun expandsLatinAAndBInRankAndSkillContexts() {
        assertEquals("Ранг ей, рангу бі.", normalize("Ранг A, рангу B."))
        assertEquals("Навички: крок (ей), удар (бі).", normalize("Навички: крок (A), удар (B)."))
    }

    @Test
    fun leavesAAndBInOtherContextsToTheExistingNormalizer() {
        assertEquals("опис (а), опис (б)", normalize("опис (A), опис (B)"))
        assertEquals("ранг абк, ранг бета", normalize("ранг ABC, ранг BETA"))
        assertEquals("ранг а/б", normalize("ранг A/B"))
        assertEquals("хттпс://ексампле.орґ/а/б", normalize("https://example.org/A/B"))
        assertEquals("Навички: крок (А), удар (В).", normalize("Навички: крок (А), удар (В)."))
    }

    @Test
    fun doesNotChangeBaselineHandlingOfRomanRanksAndUnrelatedLatinTokens() {
        assertEquals("ранг чотири, розділ дев'ять", normalize("ранг IV, розділ IX"))
        assertEquals("опис (с), фаст, кпу", normalize("опис (S), Fast, CPU"))
        assertEquals("ранг ефект, рангу ффд", normalize("ранг ефект, рангу FFD"))
        assertEquals("хттпс://ексампле.орґ/фф", normalize("https://example.org/FF"))
    }
}
