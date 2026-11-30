package com.holos.reader.g2p

import com.holos.reader.remote.READER_PREPARATION_REVISION
import com.holos.reader.remote.readerNarrationSegments
import com.holos.reader.tts.AudioCacheRecipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared Ukrainian pronunciation regression corpus for local Holos and remote reader-prepared-v1 (#228).
 */
class UkrainianPronunciationCorpusTest {

    @Test
    fun expandsLocativeFloorOrdinalsWithoutAffectingControls() {
        checkBoth("На 3 поверсі кімната 42.", "На третьому поверсі кімната сорок два.")
        checkBoth("на 21 поверсі", "на двадцять першому поверсі")
        checkBoth("3 поверхи", "три поверхи")
        checkBoth("кімната 3", "кімната три")
        checkBoth("на третьому поверсі", "на третьому поверсі")
    }

    @Test
    fun expandsDayMonthCalendarPhrasesAndRejectsInvalidDays() {
        checkBoth("Зустріч 15 жовтня.", "Зустріч п'ятнадцятого жовтня.")
        checkBoth("1 січня", "першого січня")
        checkBoth("21 березня", "двадцять першого березня")
        checkBoth("15 жовтня 2025", "п'ятнадцятого жовтня дві тисячі двадцять п'ятого року")
        checkBoth("15 яблук", "п'ятнадцять яблук")
        checkBoth("32 жовтня", "тридцять два жовтня")
        checkBoth("30 лютого", "тридцять лютого")
    }

    @Test
    fun expandsExpiryMonthYearAndProtectsDecimalsAndVersions() {
        checkBoth(
            "Термін дії до 12.2027.",
            "Термін дії до грудня дві тисячі двадцять сьомого року.",
        )
        checkBoth(
            "Придатний до 01.2028.",
            "Придатний до січня дві тисячі двадцять восьмого року.",
        )
        checkBoth(
            "Термін дії до 15.12.2027.",
            "Термін дії до п'ятнадцятого грудня дві тисячі двадцять сьомого року.",
        )
        checkBoth(
            "Термін дії до 13.2027.",
            "Термін дії до тринадцять цілих дві тисячі двадцять сім десятитисячних.",
        )
        checkBoth(
            "Версія 12.2027.",
            "Версія дванадцять цілих дві тисячі двадцять сім десятитисячних.",
        )
        checkBoth(
            "Довжина 12.2027 м.",
            "Довжина дванадцять цілих дві тисячі двадцять сім десятитисячних м.",
        )
    }

    @Test
    fun preservesAuthoredStressAndUserStressOverrides() {
        assertEquals("ка́ва", UserStressOverrides.convertPlusToAcute("ка+ва"))
        assertEquals("ка́ва", UserStressOverrides.convertPlusToAcute("к+ава"))
        assertEquals("Му́дрого короля.", UkrainianTextNormalizer.normalize("Му+дрого короля."))
        assertEquals("за́мок на горі.", UkrainianTextNormalizer.normalize("за́мок на горі."))
    }

    @Test
    fun bumpsCacheIdentityAndPreparationRevisionForNewNormalization() {
        assertEquals(7, AudioCacheRecipe.CURRENT_RECIPE_VERSION)
        assertEquals("uk-reader-stress-v2", READER_PREPARATION_REVISION)
        val v7 = AudioCacheRecipe(
            recipeVersion = AudioCacheRecipe.CURRENT_RECIPE_VERSION,
            modelId = "holos_fp32",
            selectedVoice = "tetiana",
            adaptiveVoicesEnabled = false,
            speechSpeed = 1.0f,
        )
        val v6 = v7.copy(recipeVersion = 6)
        assertNotEquals(v6.cacheKeyHex(), v7.cacheKeyHex())
        assertTrue(v6.cacheKeyHex().length == 24)
        assertTrue(v7.cacheKeyHex().length == 24)
    }


    @Test
    fun speaksTargetedLatinAbbreviationsInUkrainianHolosPath() {
        checkBoth("Файл PDF через USB.", "Файл пі-ді-еф через ю-ес-бі.")
        checkBoth("Навігатор GPS та AI.", "Навігатор джі-пі-ес та ей-ай.")
    }

    private fun checkBoth(input: String, expected: String) {
        val local = UkrainianTextNormalizer.normalize(input)
        assertEquals("local: $input", expected, local)
        val expectedPrepared = if (expected.last() in ".?!:-…") expected else "$expected."
        val remote = readerNarrationSegments(input, maxPoints = 500) { it }
        assertEquals("remote segments: $input", listOf(expectedPrepared), remote)
        assertFalse("remote contains digits: $remote", remote.joinToString(" ").any(Char::isDigit))
    }
}
