package com.holos.reader.g2p

import com.holos.reader.tts.SupertonicLanguageSplitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NumericNarrationTest {
    @Test
    fun distinguishesDecimalCommasAndGroupedAmounts() {
        check("Значення 1,234.", "Значення одна ціла двісті тридцять чотири тисячні.")
        check("0,001", "нуль цілих одна тисячна")
        check("10,000", "десять тисяч")
        check("1,234,567", "один мільйон двісті тридцять чотири тисячі п'ятсот шістдесят сім")
        check("1,234.56", "одна тисяча двісті тридцять чотири цілі п'ятдесят шість сотих")
        check("1 000", "одна тисяча")
        check("1\u202F234,5%", "одна тисяча двісті тридцять чотири цілі п'ять десятих відсотків")
        check("1,234%", "одна ціла двісті тридцять чотири тисячні відсотків")
        check("1\u00A0000\u2009000₴", "один мільйон гривень")
    }

    @Test
    fun retainsCurrencySignsAndDeclinesDecimalAmounts() {
        check("−100₴", "мінус сто гривень")
        check("-\$100", "мінус сто доларів")
        check("+€50", "плюс п'ятдесят євро")
        check("-12,50₴", "мінус дванадцять цілих п'ятдесят сотих гривні")
        check("1,5$", "одна ціла п'ять десятих долара")
        check("2₴", "дві гривні")
        check("5-10₴", "п'ять-десять гривень")
        check("2,2", "дві цілі дві десяті")
        check("4,04", "чотири цілі чотири соті")
        check("12,2", "дванадцять цілих дві десяті")
    }

    @Test
    fun readsClockComponentsTogether() {
        check("1:00", "одна година")
        check("21:00", "двадцять одна година")
        check("9:05", "дев'ять годин нуль п'ять хвилин")
        check("12:30:45", "дванадцять годин тридцять хвилин сорок п'ять секунд")
        check("1:00:02", "одна година нуль хвилин нуль дві секунди")
        check("16:9", "шістнадцять:дев'ять")
        check("99:12:01", "дев'яносто дев'ять:дванадцять:один")
    }

    @Test
    fun declinesMeasurementsAndUnitAbbreviations() {
        check("1%", "один відсоток")
        check("+2%", "плюс два відсотки")
        check("−1 °C", "мінус один градус Цельсія")
        check("4°F", "чотири градуси Фаренгейта")
        check("11%", "одинадцять відсотків")
        check("−5%", "мінус п'ять відсотків")
        check("+2‰", "плюс два проміле")
        check("1 тис.", "одна тисяча.")
        check("2 млн.", "два мільйони.")
        check("1 км", "один кілометр")
        check("2 кг", "два кілограми")
        check("1 хв", "одна хвилина")
        check("2 год.", "дві години.")
        check("1 сек", "одна секунда")
        check("21 ст.", "двадцять одне століття.")
        check("100 грн.", "сто гривень.")
        check("2 годинники", "два годинники")
    }

    @Test
    fun distinguishesDatesFromGameStats() {
        val date = "двадцять другого серпня дві тисячі двадцять п'ятого року"
        check("22/08/2025", date)
        check("22.08.2025", date)
        check("29/02/2024", "двадцять дев'ятого лютого дві тисячі двадцять четвертого року")
        check("29/02/2025", "двадцять дев'ять/два/дві тисячі двадцять п'ять")
        check("120/150", "сто двадцять на сто п'ятдесят")
        check("1/2", "один на два")
    }

    @Test
    fun spellsNamedDatesIsoDatesYearPhrasesAndOrdinalsViaUaNumericEngine() {
        check("9 червня 2077 року", "дев'ятого червня дві тисячі сімдесят сьомого року")
        check("9 червня 2077", "дев'ятого червня дві тисячі сімдесят сьомого року")
        check("2077-06-09", "дев'ятого червня дві тисячі сімдесят сьомого року")
        check("у 2077 році", "у дві тисячі сімдесят сьомому році")
        check("2077-й рік", "дві тисячі сімдесят сьомий рік")
        check("2001 року", "дві тисячі першого року")
        check("з 1999 року", "з тисяча дев'ятсот дев'яносто дев'ятого року")
        check("1-й, 2-га, 3-тє, 2000-го", "перший, друга, третє, двохтисячного")
        check("1 000 000 000 000", "трильйон")
    }

    @Test
    fun readsDateSuffixesAndPreservesSentencePunctuation() {
        val date = "дев'ятого червня дві тисячі сімдесят сьомого року"
        check("Запис від 09.06.2077 року.", "Запис від $date.")
        check("Запис від 2077-06-09 р.", "Запис від $date.")
        check("9 червня 2077 р. Він повернувся.", "$date. Він повернувся.")
        check("9 червня 2077 р. він повернувся.", "$date він повернувся.")
        check("9 червня 2077 р., потім виїхав.", "$date, потім виїхав.")
        check("9 че́рвня 2077 ро́ку", date)
        check("Це сталося 1.01.0999 року.", "Це сталося першого січня дев'ятсот дев'яносто дев'ятого року.")
    }

    @Test
    fun expandsExplicitYearEndingsAndAbbreviationsInContext() {
        val whenYear = "У дві тисячі сімдесят сьомому році"
        check("У 2077 р. він повернувся.", "$whenYear він повернувся.")
        check("У 2077‑му році.", "$whenYear.")
        check("У 2077 ро́ці", whenYear)
        check("Від 2077-го року.", "Від дві тисячі сімдесят сьомого року.")
    }

    @Test
    fun speaksSignedLongLimitsAndDigitsBeyondThem() {
        check(
            "−9223372036854775808",
            "мінус дев'ять квінтильйонів двісті двадцять три квадрильйони триста сімдесят два трильйони " +
                "тридцять шість мільярдів вісімсот п'ятдесят чотири мільйони сімсот сімдесят п'ять тисяч вісімсот вісім",
        )
        check("+99999999999999999999", "плюс " + List(20) { "дев'ять" }.joinToString(" "))
        check("1 001", "одна тисяча один")
        check("1 001 001", "один мільйон одна тисяча один")
    }

    @Test
    fun inflectsLargerStarRatingsInRunningText() {
        check("Ранг ★★★☆☆☆☆☆☆☆☆", "Ранг три з одинадцяти зірок")
    }

    @Test
    fun recognizesUkrainianCalendarPhrasesBeforeRoutingMixedLanguage() {
        val text = SupertonicLanguageSplitter.prepareParagraph("Вийшло оновлення Shadow Step 09.06.2077 року.")
        val spans = SupertonicLanguageSplitter.split(text, true)

        assertEquals(SupertonicLanguageSplitter.LanguageSpan("Shadow Step", "en"), spans[1])
        assertEquals(
            SupertonicLanguageSplitter.LanguageSpan("дев'ятого червня дві тисячі сімдесят сьомого року.", "uk"),
            spans[2],
        )
        val english = "Shadow Step launched on 2077-06-09."
        assertEquals(english, SupertonicLanguageSplitter.prepareParagraph(english))
    }

    @Test
    fun normalizesSupplementaryUnicodeDecimalDigitsIdenticallyToAsciiAndPreservesAdjacentAstralChars() {
        val expected = "Відстань до станції дванадцять кілометрів."
        val ascii = "Відстань до станції 12 км."
        val arabicIndic = "Відстань до станції \u0661\u0662 км."
        val adlam = "Відстань до станції \uD83A\uDD51\uD83A\uDD52 км."
        val osmanya = "Відстань до станції \uD801\uDCA1\uD801\uDCA2 км."
        val mathBold = "Відстань до станції \uD835\uDFCF\uD835\uDFD0 км."

        check(ascii, expected)
        check(arabicIndic, expected)
        check(adlam, expected)
        check(osmanya, expected)
        check(mathBold, expected)

        // Adjacent supplementary non-digit characters (e.g. Adlam letter U+1E900, astral symbol U+1F30A) are preserved
        val adlamLetter = "\uD83A\uDD00"
        val wave = "\uD83C\uDF0A"
        val withAdjacentAstral = UkrainianTextNormalizer.normalize("$adlamLetter \uD83A\uDD51\uD83A\uDD52 $wave")
        assertTrue(withAdjacentAstral.contains(adlamLetter))
        assertTrue(withAdjacentAstral.contains("дванадцять"))
        assertTrue(withAdjacentAstral.contains(wave))
    }

    @Test
    fun preservesMixedNumbersAndStandaloneVulgarFractionsWithUnitAgreement() {
        // Issue #746 exact fixtures (adjacent, spaced, following unit, standalone)
        check("Візьміть 1½ склянки води.", "Візьміть одна ціла одна друга склянки води.")
        check("Маса 2½ кг.", "Маса дві цілі одна друга кілограма.")
        check("Маса 2 ½ кг.", "Маса дві цілі одна друга кілограма.")
        check("Маса 2½ кг. Далі вода.", "Маса дві цілі одна друга кілограма. Далі вода.")
        check("2½ кг", "дві цілі одна друга кілограма")
        check("2 ½ кг", "дві цілі одна друга кілограма")
        check("1½ склянки", "одна ціла одна друга склянки")
        check("1\u00A0½ склянки", "одна ціла одна друга склянки")
        check("2\t½", "дві цілі одна друга")
        check("Темп 3¾.", "Темп три цілі три четвертих.")
        check("1½", "одна ціла одна друга")
        check("1½кг", "одна ціла одна друга кілограма")
        check("0½", "нуль цілих одна друга")
        check("12½", "дванадцять цілих одна друга")
        check("21½", "двадцять одна ціла одна друга")
        check("1¼½", "одна ціла одна четверта одна друга")

        // Standalone vulgar fractions (including ½, ¼, ¾, ⅓ and full Unicode set)
        val standalone = mapOf(
            "½" to "одна друга",
            "¼" to "одна четверта",
            "¾" to "три четвертих",
            "⅓" to "одна третя",
            "⅔" to "дві третіх",
            "⅕" to "одна п'ята",
            "⅖" to "дві п'ятих",
            "⅗" to "три п'ятих",
            "⅘" to "чотири п'ятих",
            "⅙" to "одна шоста",
            "⅚" to "п'ять шостих",
            "⅐" to "одна сьома",
            "⅛" to "одна восьма",
            "⅜" to "три восьмих",
            "⅝" to "п'ять восьмих",
            "⅞" to "сім восьмих",
            "⅑" to "одна дев'ята",
            "⅒" to "одна десята",
            "↉" to "нуль третіх",
        )
        for ((glyph, expected) in standalone) {
            check(glyph, expected)
            val normalized = UkrainianTextNormalizer.normalize(glyph)
            assertTrue("Leftover fraction slash in $glyph -> $normalized", '\u2044' !in normalized && '/' !in normalized)
            assertEquals("Expected idempotent output for $glyph", normalized, UkrainianTextNormalizer.normalize(normalized))
        }

        // Units, percentages, degrees, currencies, signs
        check("2½ км", "дві цілі одна друга кілометра")
        check("1½ год.", "одна ціла одна друга години.")
        check("1½ хв", "одна ціла одна друга хвилини")
        check("1½ сек", "одна ціла одна друга секунди")
        check("2½ грн.", "дві цілі одна друга гривні.")
        check("1½%", "одна ціла одна друга відсотка")
        check("1½‰", "одна ціла одна друга проміле")
        check("−1½ °C", "мінус одна ціла одна друга градуса Цельсія")
        check("2½°F", "дві цілі одна друга градуса Фаренгейта")
        check("\$1½", "одна ціла одна друга долара")
        check("2½₴", "дві цілі одна друга гривні")
        check("−1½", "мінус одна ціла одна друга")
        check("-2 ½", "мінус дві цілі одна друга")
        check("+1½", "плюс одна ціла одна друга")
        check("1-2½", "один-дві цілі одна друга")

        // Neighboring dates, times, decimals, ratios must not fuse with a spaced fraction
        check("22.08.2025 ½", "двадцять другого серпня дві тисячі двадцять п'ятого року одна друга")
        check("2025-08-22 ½", "двадцять другого серпня дві тисячі двадцять п'ятого року одна друга")
        check("12:30 ½", "дванадцять годин тридцять хвилин одна друга")
        check("1,5 ½", "одна ціла п'ять десятих одна друга")
        check("1/2 ½", "один на два одна друга")

        // Verify no fused numerator, no residual fraction slash, and ASCII ratios/dates unchanged
        for (sample in listOf("Візьміть 1½ склянки води.", "Маса 2½ кг.", "2 ½ кг", "Темп 3¾.", "½", "¼", "¾", "⅓")) {
            val out = UkrainianTextNormalizer.normalize(sample)
            assertTrue("Unexpected residual fraction slash in $out", '\u2044' !in out && '/' !in out)
            assertTrue("Unexpected digit in $out", out.codePoints().noneMatch(Character::isDigit))
            assertTrue("Unexpected fused 'одинадцять' in $out", !out.contains("одинадцять"))
            assertTrue("Unexpected fused 'двадцять один' in $out", !out.contains("двадцять один"))
            assertTrue("Unexpected fused 'тридцять три' in $out", !out.contains("тридцять три"))
            assertEquals(out, UkrainianTextNormalizer.normalize(out))
        }
        check("Частка 1/2.", "Частка один на два.")
        check("22/08/2025", "двадцять другого серпня дві тисячі двадцять п'ятого року")
    }

    @Test
    fun readsBothDecimalEndpointsAndPrecisionInRanges() {
        val oneHalf = UkrainianTextNormalizer.normalize("1,5")
        val twoHalf = UkrainianTextNormalizer.normalize("2,5")
        val twoFifty = UkrainianTextNormalizer.normalize("2,50")
        val zeroQuarter = UkrainianTextNormalizer.normalize("0,25")
        val zeroThreeQuarters = UkrainianTextNormalizer.normalize("0,75")
        val zeroHalf = UkrainianTextNormalizer.normalize("0,5")
        val two = UkrainianTextNormalizer.normalize("2")

        assertEquals("одна ціла п'ять десятих", oneHalf)
        assertEquals("дві цілі п'ять десятих", twoHalf)
        assertEquals("дві цілі п'ятдесят сотих", twoFifty)

        // Comma and point decimals across hyphen, en dash, and em dash (tight & spaced)
        val dashes = listOf("-", "–", "—", " - ", " – ", " — ", "\u00A0–\u00A0", "\u00A0—\u00A0")
        for (dash in dashes) {
            for (sep in listOf(",", ".")) {
                val input = "Значення 1${sep}5${dash}2${sep}5."
                val expected = "Значення $oneHalf: $twoHalf."
                check(input, expected)
                val out = UkrainianTextNormalizer.normalize(input)
                assertTrue("No split integer words allowed in $input -> $out", !out.contains("один,") && !out.contains("один."))
                assertTrue("No digits allowed in $input -> $out", out.codePoints().noneMatch(Character::isDigit))
                assertEquals(out, UkrainianTextNormalizer.normalize(out))
            }
        }

        // Issue #747 exact cases including mixed decimal/integer endpoints & precision retention
        check("Значення 1,5–2,5.", "Значення $oneHalf: $twoHalf.")
        check("Значення 1.5-2.5.", "Значення $oneHalf: $twoHalf.")
        check("У межах 0,25 — 0,75.", "У межах $zeroQuarter: $zeroThreeQuarters.")
        check("Значення 1,5 та 2,5.", "Значення $oneHalf та $twoHalf.")
        check("0,5–2", "$zeroHalf: $two")
        check("2–2,5", "$two: $twoHalf")
        check("2–2,50", "$two: $twoFifty")
        check("0.5 — 2", "$zeroHalf: $two")
        check("2 - 2.50", "$two: $twoFifty")

        // Trailing punctuation, integer-only controls, grouped thousands, signed endpoints, dates
        check("Значення 1,5–2,5, далі 0,5–2.", "Значення $oneHalf: $twoHalf, далі $zeroHalf: $two.")
        check("10–20", "десять: двадцять")
        check("10-20", "десять: двадцять")
        check("10 — 20", "десять: двадцять")
        check("1 000–2 000", "одна тисяча: дві тисячі")
        check("1,234,567–2,345,678", "один мільйон двісті тридцять чотири тисячі п'ятсот шістдесят сім: два мільйони триста сорок п'ять тисяч шістсот сімдесят вісім")
        check("1,234.56–2,345.67", "одна тисяча двісті тридцять чотири цілі п'ятдесят шість сотих: дві тисячі триста сорок п'ять цілих шістдесят сім сотих")
        check("-1,5 – 2,5", "мінус $oneHalf: $twoHalf")
        check("5-10₴", "п'ять-десять гривень")
        check("2077-06-09", "дев'ятого червня дві тисячі сімдесят сьомого року")
    }

    @Test
    fun keepsClockTimeSeparateFromFollowingThreeDigitOrGroupedQuantity() {
        check("О 12:30 100 грн.", "О дванадцять годин тридцять хвилин сто гривень.")
        check(
            "О 12:30:15 100 учасників фінішували.",
            "О дванадцять годин тридцять хвилин п'ятнадцять секунд сто учасників фінішували.",
        )
        check("О 12:30 500 000 людей.", "О дванадцять годин тридцять хвилин п'ятсот тисяч людей.")
        check("О 12:30 1 000 грн.", "О дванадцять годин тридцять хвилин одна тисяча гривень.")
        check("О 12:30\u00A0500\u00A0000 людей.", "О дванадцять годин тридцять хвилин п'ятсот тисяч людей.")
        check("Переказ: 500 000 грн.", "Переказ: п'ятсот тисяч гривень.")
        check("Сума:1 000 грн.", "Сума:одна тисяча гривень.")
        check("О 12:30 50 людей.", "О дванадцять годин тридцять хвилин п'ятдесят людей.")
        check("99:12:01 100", "дев'яносто дев'ять:дванадцять:один сто")
        check("99:12 500 000", "дев'яносто дев'ять:дванадцять п'ятсот тисяч")
    }

    @Test
    fun binaryDimensionsAndProductsPreserveSpokenSeparator() {
        check("3×4 см", "три на чотири сантиметри")
        check("3 × 4 см", "три на чотири сантиметри")
        check("3x4 см", "три на чотири сантиметри")
        check("3×4×5 см", "три на чотири на п'ять сантиметрів")
        check("1920×1080", UkrainianTextNormalizer.normalize("1920 × 1080"))
        check("2×3=6", UkrainianTextNormalizer.normalize("2 × 3 = 6").replace("три =", "три="))
        // Unary multiplier controls preserved
        check("Бонус ×3.", "Бонус на три.")
        check("Бонус 3×.", "Бонус три ікс.")
    }

    private fun check(input: String, expected: String) {
        assertEquals(input, expected, UkrainianTextNormalizer.normalize(input))
    }
}
