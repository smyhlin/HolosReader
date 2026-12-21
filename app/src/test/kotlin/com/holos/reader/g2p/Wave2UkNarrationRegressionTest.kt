package com.holos.reader.g2p

import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.VoiceRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2UkNarrationRegressionTest {

    @Test
    fun r810_majorCurrencySymbolWithExplicitMinorUnit() {
        val uahSpaced = UkrainianTextNormalizer.normalize("100 ₴ 50 копійок")
        assertTrue("Expected 100 hryvnias 50 kopiok, got: $uahSpaced", uahSpaced.contains("сто гривень п'ятдесят копійок"))
        val uahCompact = UkrainianTextNormalizer.normalize("100₴50 копійок")
        assertTrue("Got: $uahCompact", uahCompact.contains("сто гривень п'ятдесят копійок"))
        val eur = UkrainianTextNormalizer.normalize("10 € 25 центів")
        assertTrue("Got: $eur", eur.contains("десять євро двадцять п'ять центів"))
    }

    @Test
    fun r811_binaryUnicodeMinusBetweenNumbers() {
        val compact = UkrainianTextNormalizer.normalize("8−3=5")
        assertEquals("вісім мінус три дорівнює п'ять", compact)
        val spaced = UkrainianTextNormalizer.normalize("8 − 3 = 5")
        assertEquals("вісім мінус три дорівнює п'ять", spaced)
        val unary = UkrainianTextNormalizer.normalize("−5 °C")
        assertEquals("мінус п'ять градусів Цельсія", unary)
        val range = UkrainianTextNormalizer.normalize("3–8")
        assertFalse("En-dash range should not become мінус: $range", range.contains("мінус"))
    }

    @Test
    fun r827_supplementaryUnicodeDigitsPreservedInVoiceRouter() {
        val tagged = AdaptiveVoiceRouter.segmentParagraph("[Очки] \uD835\uDFCF\uD835\uDFD0")
        assertEquals(2, tagged.size)
        assertEquals(VoiceRole.SYSTEM, tagged[0].role)
        assertEquals(VoiceRole.NARRATOR, tagged[1].role)
        assertEquals("\uD835\uDFCF\uD835\uDFD0", tagged[1].text)

        val standalone = AdaptiveVoiceRouter.segmentParagraph("\uD835\uDFCF\uD835\uDFD0")
        assertEquals(1, standalone.size)
        assertEquals(VoiceRole.NARRATOR, standalone[0].role)
    }

    @Test
    fun r828_multipleBracketedSystemSpansDoNotConsumeMiddleProseOrDialogue() {
        val mixedDialogue = AdaptiveVoiceRouter.segmentParagraph("[Здоров’я: 15] — Зачекай! — гукнув він. [Мана: 4]")
        assertEquals(
            listOf(VoiceRole.SYSTEM, VoiceRole.DIALOGUE, VoiceRole.NARRATOR, VoiceRole.SYSTEM),
            mixedDialogue.map { it.role }
        )
        assertEquals("[Здоров’я: 15]", mixedDialogue[0].text)
        assertEquals("Зачекай!", mixedDialogue[1].text)
        assertEquals("гукнув він.", mixedDialogue[2].text)
        assertEquals("[Мана: 4]", mixedDialogue[3].text)

        val mixedProse = AdaptiveVoiceRouter.segmentParagraph("[Бонус] Він підняв меч. [Кінець]")
        assertEquals(
            listOf(VoiceRole.SYSTEM, VoiceRole.NARRATOR, VoiceRole.SYSTEM),
            mixedProse.map { it.role }
        )
        assertEquals("Він підняв меч.", mixedProse[1].text)
    }

    @Test
    fun r829_inlineSystemTagInsideDialogueResumesDialogue() {
        val dash = AdaptiveVoiceRouter.segmentParagraph("— Натисни [Почати] і чекай.")
        assertEquals(
            listOf(VoiceRole.DIALOGUE, VoiceRole.SYSTEM, VoiceRole.DIALOGUE),
            dash.map { it.role }
        )
        assertEquals("і чекай.", dash[2].text)

        val quoted = AdaptiveVoiceRouter.segmentParagraph("«Натисни [Почати] і чекай!»")
        assertEquals(
            listOf(VoiceRole.DIALOGUE, VoiceRole.SYSTEM, VoiceRole.DIALOGUE),
            quoted.map { it.role }
        )

        val colonQuoted = AdaptiveVoiceRouter.segmentParagraph("Він сказав: «Натисни [Почати] і чекай!»")
        assertEquals(
            listOf(VoiceRole.NARRATOR, VoiceRole.DIALOGUE, VoiceRole.SYSTEM, VoiceRole.DIALOGUE),
            colonQuoted.map { it.role }
        )

        val withAttribution = AdaptiveVoiceRouter.segmentParagraph("— Натисни [Почати] і чекай, — сказав він.")
        assertEquals(
            listOf(VoiceRole.DIALOGUE, VoiceRole.SYSTEM, VoiceRole.DIALOGUE, VoiceRole.NARRATOR),
            withAttribution.map { it.role }
        )
        assertEquals("сказав він.", withAttribution[3].text)
    }

    @Test
    fun r830_preserveSentencePeriodAfterUnitAbbreviations() {
        assertEquals(
            "Ми пройшли п'ять кілометрів. Потім зупинилися.",
            UkrainianTextNormalizer.normalize("Ми пройшли 5 км. Потім зупинилися.")
        )
        assertEquals(
            "Ціна сто гривень. Він заплатив.",
            UkrainianTextNormalizer.normalize("Ціна 100 грн. Він заплатив.")
        )
        assertEquals(
            "Вона чекала п'ять хвилин. Двері відчинились.",
            UkrainianTextNormalizer.normalize("Вона чекала 5 хв. Двері відчинились.")
        )
        assertEquals(
            "Через дві години ми повернулися.",
            UkrainianTextNormalizer.normalize("Через 2 год. ми повернулися.")
        )
    }

    @Test
    fun r831_decimalStarRatings() {
        val dot = UkrainianTextNormalizer.normalize("4.5★")
        assertEquals("чотири цілі п'ять десятих зірки", dot)
        val comma = UkrainianTextNormalizer.normalize("4,5★")
        assertEquals("чотири цілі п'ять десятих зірки", comma)
        val emoji = UkrainianTextNormalizer.normalize("4.5⭐")
        assertEquals("чотири цілі п'ять десятих зірки", emoji)
        val zero = UkrainianTextNormalizer.normalize("0,5★")
        assertEquals("нуль цілих п'ять десятих зірки", zero)
        val intControl = UkrainianTextNormalizer.normalize("5★")
        assertEquals("п'ять зірок", intControl)
    }

    @Test
    fun r832_largeCurrencyOverflowDoesNotBecomeZero() {
        val big = UkrainianTextNormalizer.normalize("9223372036854775808 грн")
        assertFalse("Overflow must not become нуль гривень: $big", big.startsWith("нуль"))
        assertTrue("Expected digit-by-digit + гривень, got: $big", big.contains("дев'ять два два") && big.endsWith("гривень"))

        val sym = UkrainianTextNormalizer.normalize("9223372036854775808 ₴")
        assertTrue("Got: $sym", sym.contains("дев'ять два два") && sym.endsWith("гривень"))

        val neg = UkrainianTextNormalizer.normalize("−9223372036854775808 грн")
        assertTrue("Got: $neg", neg.startsWith("мінус дев'ять два два") && neg.endsWith("гривень"))

        val dec = UkrainianTextNormalizer.normalize("9223372036854775808,50 грн")
        assertTrue("Got: $dec", dec.contains("дев'ять два два") && dec.contains("п'ятдесят сотих") && dec.endsWith("гривні"))
    }

    @Test
    fun r847_superscriptExponentsPreserved() {
        val p4 = UkrainianTextNormalizer.normalize("Значення дорівнює 10⁴.", ensureTerminalPunctuation = true)
        val lit = UkrainianTextNormalizer.normalize("Значення дорівнює 104.", ensureTerminalPunctuation = true)
        assertFalse("10⁴ and 104 must differ: $p4 vs $lit", p4 == lit)
        assertTrue("Got: $p4", p4.contains("десять в степені чотири"))

        val p6 = UkrainianTextNormalizer.normalize("10⁶")
        assertEquals("десять в степені шість", p6)

        val p10 = UkrainianTextNormalizer.normalize("10¹⁰")
        assertEquals("десять в степені десять", p10)

        val p12 = UkrainianTextNormalizer.normalize("10¹²")
        assertEquals("десять в степені дванадцять", p12)

        assertEquals("десять в квадраті", UkrainianTextNormalizer.normalize("10²"))
        assertEquals("десять в кубі", UkrainianTextNormalizer.normalize("10³"))
    }

    @Test
    fun r848_tablespoonAbbreviationBeforeCentury() {
        assertEquals("Додайте одна столова ложка олії.", UkrainianTextNormalizer.normalize("Додайте 1 ст. л. олії."))
        assertEquals("Додайте дві столові ложки цукру.", UkrainianTextNormalizer.normalize("Додайте 2 ст. л. цукру."))
        assertEquals("Додайте п'ять столових ложок води.", UkrainianTextNormalizer.normalize("Додайте 5 ст.л. води."))
        assertEquals("Додайте дві столові ложки цукру.", UkrainianTextNormalizer.normalize("Додайте 2 ст.\u00A0л. цукру."))
        assertEquals("Минуло два століття.", UkrainianTextNormalizer.normalize("Минуло 2 ст."))
    }

    @Test
    fun r861_alphanumericCodesNotHijackedByRomanNumerals() {
        val d4 = UkrainianTextNormalizer.normalize("Сектор D4 і D4.")
        assertFalse("D4 must not become 5004: $d4", d4.contains("п'ять тисяч"))
        assertTrue("Got: $d4", d4.contains("ді\u0301 чотири"))

        val c4 = UkrainianTextNormalizer.normalize("Модель C4.")
        assertFalse("C4 must not become 1004: $c4", c4.contains("тисяч"))
        assertTrue("Got: $c4", c4.contains("сі\u0301 чотири"))

        val fullwidth = UkrainianTextNormalizer.normalize("Сектор D４.")
        assertTrue("Got: $fullwidth", fullwidth.contains("ді\u0301 чотири"))

        val romanCtrl = UkrainianTextNormalizer.normalize("Сектор IV.")
        assertEquals("Сектор чотири.", romanCtrl)
    }

    @Test
    fun r862_compactHyphenDateRanges() {
        val dotted = UkrainianTextNormalizer.normalize("Дати 01.01.2025-31.12.2025.")
        assertTrue("Expected Jan 1 and Dec 31, got: $dotted",
            dotted.contains("першого січня дві тисячі двадцять п'ятого року") &&
            dotted.contains("тридцять першого грудня дві тисячі двадцять п'ятого року"))

        val slash = UkrainianTextNormalizer.normalize("Дати 01/01/2025-31/12/2025.")
        assertTrue("Got: $slash",
            slash.contains("першого січня дві тисячі двадцять п'ятого року") &&
            slash.contains("тридцять першого грудня дві тисячі двадцять п'ятого року"))

        val leap = UkrainianTextNormalizer.normalize("29.02.2024-01.03.2024")
        assertTrue("Got: $leap",
            leap.contains("двадцять дев'ятого лютого дві тисячі двадцять четвертого року") &&
            leap.contains("першого березня дві тисячі двадцять четвертого року"))

        val invalid = UkrainianTextNormalizer.normalize("29/02/2025")
        assertFalse("Invalid leap date must not expand as February: $invalid", invalid.contains("лютого"))
    }

    @Test
    fun r863_yenAndWonUseFeminineNumerals() {
        assertEquals("одна єна", UkrainianTextNormalizer.normalize("¥1"))
        assertEquals("дві єни", UkrainianTextNormalizer.normalize("2¥"))
        assertEquals("двадцять одна вона", UkrainianTextNormalizer.normalize("₩21"))
        assertEquals("двадцять дві вони", UkrainianTextNormalizer.normalize("22₩"))
    }

    @Test
    fun r871_hourlyRates() {
        assertEquals("Швидкість шістдесят кілометрів за годину.", UkrainianTextNormalizer.normalize("Швидкість 60 км/год."))
        assertEquals("Зарплата п'ятсот гривень за годину.", UkrainianTextNormalizer.normalize("Зарплата 500 грн/год."))
        assertEquals("Продуктивність тридцять кілограмів за годину.", UkrainianTextNormalizer.normalize("Продуктивність 30 кг/год."))
        assertEquals("один кілометр за годину", UkrainianTextNormalizer.normalize("1км/год"))
        assertEquals("два кілометри за годину", UkrainianTextNormalizer.normalize("2\u00A0км/год"))
        assertEquals("сто двадцять на сто п'ятдесят", UkrainianTextNormalizer.normalize("120/150"))
    }
}
