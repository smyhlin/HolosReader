package com.holos.reader.g2p

import java.text.Normalizer
import ua.numeric.CalendarWords
import ua.numeric.Case
import ua.numeric.Gender
import ua.numeric.NumberForm
import ua.numeric.Quantity
import ua.numeric.UaNumericEngine
import ua.numeric.quantity

/**
 * Production Ukrainian Book / Light Novel / LitRPG Text Normalizer & Symbol Verbalizer
 * aligned with `spaces/patriotyk/HolosTTS/app.py` prosody conventions:
 *
 * - Silently strips decorative scene-break dividers (`***`, `~~~`, `───`, `❖ ❖ ❖`)
 * - Converts star ratings (`★★★`, `5★`, `★★★☆☆`) with exact Ukrainian plural grammar
 * - Expands Ukrainian dates (`22.08.2025` -> `двадцять другого серпня дві тисячі двадцять п'ятого року`)
 * - Expands time (`15:30`), ordinals (`1-й`, `2-га`, `3-тє`), Roman chapters (`Розділ IV`)
 * - Expands currencies (`$`, `€`, `₴`, `£`, `¥`, `₩`), percentages (`%`), permille (`‰`), degrees (`°C`)
 * - Expands RPG/math/status symbols (`+50`, `-20`, `±5`, `×3`, `120/150`, `10 → 25`, `≤`, `≥`, `∞`, `✓`, `✗`, `⚔`, `🛡`, `⚡`, `🔥`)
 * - Preserves inline `+` stress notation from patriotyk's Space (`Му+дрого` -> `Му́дрого`)
 * - Applies Space prosody rules: NFKC normalization, dash-to-colon pause (` - ` -> `: `), and terminal punctuation
 */
object UkrainianTextNormalizer {

    private const val ACUTE = '\u0301'

    private val RE_INVISIBLE = Regex("[\u00AD\u200B\u200C\u200D\uFEFF]")
    private val RE_SCENE_BREAK = Regex("^[\\s*~=_\\-─━═❖◆◇●○■□✦✧❦❧•·▪▫★☆]+$")
    private val RE_SPACES = Regex("[\\s\\u00A0]+")

    // Inline `+` stress after a Ukrainian vowel (e.g. "Му+дрого", "Русі+")
    private val RE_INLINE_PLUS_STRESS = Regex("([аеєиіїоуюяАЕЄИІЇОУЮЯ])\\+(?=[а-щьюяґєіїА-ЩЬЮЯҐЄІЇ'’]|$|\\s|[.,!?;:\\-—–])")

    // Star ratings: e.g. ★★★☆☆, ★★★, 4.5★, 5★
    private val RE_MIXED_STARS = Regex("([★⭐✪✦]+)([☆✧]+)")
    private val RE_RUN_STARS = Regex("[★⭐✪✦]{2,}")
    private val RE_DECIMAL_STARS = Regex("(?<!\\d)(\\d+[.,]\\d+)\\s*[★⭐✪✦]")
    private val RE_NUM_STARS = Regex("(?<!\\d)(\\d+)\\s*[★⭐✪✦]")

    // R847: Complete superscript digit exponent attached to a numeric base (e.g. 10⁴, 10⁶, 10¹⁰, 10¹²)
    private val SUPERSCRIPT_DIGITS = mapOf(
        '⁰' to '0', '¹' to '1', '²' to '2', '³' to '3', '⁴' to '4',
        '⁵' to '5', '⁶' to '6', '⁷' to '7', '⁸' to '8', '⁹' to '9',
    )
    private val RE_NUMERIC_SUPERSCRIPT = Regex("(?<=\\d)(⁻)?([⁰¹²³⁴⁵⁶⁷⁸⁹]+)")

    private val RE_SPACE_GROUPED = Regex("""(?<![\d.,])(?<!\d:)([1-9]\d{0,2})(?: \d{3})+(?!\d)""")
    private val RE_COMMA_GROUPED = Regex("""(?<![\d.,])([1-9]\d{0,2})(,\d{3})+(?!\d|,\d)""")
    private val RE_CYRILLIC = Regex("""\p{IsCyrillic}""")
    private const val UNARY_SIGN = """(?:(?<![\p{L}\p{N}])[+±−-])?"""
    private const val AMOUNT = """\d+(?:[.,]\d+)?"""

    // Roman numerals after chapter/skill/rank/title nouns (supports Latin I/V/X and Cyrillic І/ІІ/ІІІ)
    private val RE_CHAPTER_ROMAN = Regex(
        "(?<![\\p{L}])((?iu:розділ[уаі]?|глав[аиіу]?|том[уаі]?|книг[аиу]?|частин[аиу]?|акт[уаі]?|епізод[уаі]?|" +
            "навичк[аиу]?|вміння|рівень|рівн[яюі]|ранг[уаі]?|ступ[іе]н[ьяюі]?|етап[уаі]?|стаді[яюї]|фаз[аиу]?|" +
            "клас[уаі]?|тір[уаі]?|тир[уаі]?|поверх[уаі]?|кол[оау]|сфер[аиу]?|печатк[аиу]?|форм[аиу]?|версі[яюї]|" +
            "покоління|століття|сцен[аиу]?|ді[яюї]|пункт[уаі]?|арк[аиу]?|квест[уаі]?|ліг[аиу]?|орден[уаі]?|" +
            "легіон[уаі]?|сері[яюї]|модел[ьі]|тип[уаі]?|марк[аиу]?|категорі[яюї]|груп[аиу]?|сектор[уаі]?|" +
            "зон[аиу]?|блок[уаі]?|веж[аіу]|епох[аиу]?|ер[аиу]|вік[уаі]?|корол[ььяюі]|імператор[ауі]?|цар[ььяюі]?|" +
            "княз[ььяюі]?|герцог[ауі]?|пап[аиу]|патріарх[ауі]?|лорд[ауі]?|майст[е]?р[ауі]?|маг[ауі]?|святий))\\s+([IVXLCDMІ]+)(?![\\p{L}\\p{N}])"
    )
    // Standalone uppercase multi-char Roman numerals (II, III, IV, VI, VII, VIII, IX, XI..XX, or Cyrillic ІІ, ІІІ)
    private val RE_STANDALONE_ROMAN = Regex(
        "(?<![\\p{L}\\p{N}])(II|III|IV|VI|VII|VIII|IX|XI|XII|XIII|XIV|XV|XVI|XVII|XVIII|XIX|XX|ІІ|ІІІ)(?![\\p{L}\\p{N}])"
    )
    // Standalone Latin capital I (U+0049) surrounded by Ukrainian context (e.g. "I «...»", "I:", "— I.")
    private val RE_LATIN_I_NUMERAL = Regex(
        """(?<![A-Za-zА-ЩЬЮЯҐЄІЇа-щьюяґєії])I(?=[\s]*[«»"„“”:.,;!?\)\]]|\s+[А-ЩЬЮЯҐЄІЇа-щьюяґєії])"""
    )

    private val LETTER_RANKS = mapOf(
        "A" to "е\u0301й",
        "B" to "бі\u0301",
        "C" to "сі\u0301",
        "D" to "ді\u0301",
        "E" to "і\u0301",
        "F" to "е\u0301ф",
        "FF" to "е\u0301ф е\u0301ф",
        "G" to "джі\u0301",
        "S" to "е\u0301с",
        "SS" to "е\u0301с е\u0301с",
        "SSS" to "е\u0301с е\u0301с е\u0301с",
        "EX" to "е\u0301кс",
    )
    private val ALPHANUMERIC_CODE_LETTERS = mapOf(
        'A' to "е\u0301й",
        'B' to "бі\u0301",
        'C' to "сі\u0301",
        'D' to "ді\u0301",
        'E' to "і\u0301",
        'F' to "е\u0301ф",
        'G' to "джі\u0301",
        'H' to "е\u0301йч",
        'I' to "а\u0301й",
        'J' to "дже\u0301й",
        'K' to "ке\u0301й",
        'L' to "е\u0301л",
        'M' to "е\u0301м",
        'N' to "е\u0301н",
        'O' to "о\u0301у",
        'P' to "пі\u0301",
        'Q' to "к'ю\u0301",
        'R' to "а\u0301р",
        'S' to "е\u0301с",
        'T' to "ті\u0301",
        'U' to "ю\u0301",
        'V' to "ві\u0301",
        'W' to "да\u0301блю",
        'X' to "і\u0301кс",
        'Y' to "ва\u0301й",
        'Z' to "зе\u0301т",
    )
    // Standalone uppercase Latin single-letter + single-digit prose codes (e.g. F0, F3, B2)
    private val RE_ALPHANUMERIC_CODE =
        Regex("""(?<![\p{L}\p{N}_/\\:.-])([A-Z])([0-9])(?![\p{L}\p{N}_/\\:-]|\.[\p{L}\p{N}])""")
    private val RE_NAMED_LETTER_RANK =
        Regex("""(?<![\p{L}\p{N}_/])((?iu:ранг(?:у|а|и|ів|ом)?|ранзі)[ \t]+)([A-ZАВСЕ]+)([+-](?![\p{L}\p{N}]))?(?![\p{L}\p{N}_/-]|\.[\p{L}\p{N}])""")
    private val RE_SKILL_RANK_CONTEXT =
        Regex("""(?<![\p{L}\p{N}_])((?iu:навичка|навички|вміння)(?:[ \t]*:[ \t\r\n]*|[ \t]+))((?:(?!\r?\n\r?\n)[^.!?…])+)""")
    private val RE_PARENTHETIC_RANK = Regex("""(?<=[\p{IsCyrillic}\p{M}»”])[ \t]*\(([A-ZАВСЕ]+)([+-])?\)""")

    private fun resolveLetterRank(rawCode: String, suffix: String?): String? {
        val canonical = buildString(rawCode.length) {
            for (ch in rawCode) {
                append(
                    when (ch) {
                        'А' -> 'A'
                        'В' -> 'B'
                        'С' -> 'C'
                        'Е' -> 'E'
                        else -> ch
                    }
                )
            }
        }
        val base = LETTER_RANKS[canonical] ?: return null
        return when (suffix) {
            "+" -> "$base плю\u0301с"
            "-" -> "$base мі\u0301нус"
            else -> base
        }
    }

    // Contextual locative floor ordinals: "На 3 поверсі" -> "На третьому поверсі"
    private val RE_FLOOR_LOCATIVE = Regex(
        """(?iu)(?<![\p{L}\p{N}])(на|у|в)([\p{Zs}\t]+)(\d{1,3})([\p{Zs}\t]+)(по\u0301?версі)(?![\p{L}\p{N}])"""
    )

    // Ukrainian hyphenated ordinals (supports ASCII hyphen, non-breaking hyphen U+2011, en/em-dash, minus; 0..999999)
    private val RE_ORDINAL = Regex(
        "(?iu)(?<!\\d)(\\d{1,6})[-\u2010\u2011\u2012\u2013\u2014\u2212]" +
            "(ього|ого|того|шого|ьої|ої|тьої|тої|шої|ьому|ому|тому|шому|ьою|ою|тьою|тою|шою|ими|іми|тими|тіми|шими|" +
            "тий|тій|ший|гий|ий|ій|тим|тім|шим|гим|им|ім|тих|тіх|ших|гих|их|іх|" +
            "го|му|ми|ша|га|тя|та|тє|те|ше|ге|ті|ші|гі|ту|тю|шу|гу|й|а|я|е|є|ї|у|ю|і|м|х)(?![\\p{L}])"
    )

    private val RE_TIME = Regex("""(?<![\d:])(\d{1,2}):(\d{2})(?::(\d{2}))?(?![\d:])""")

    // R810: Major amount + currency symbol + explicit minor-unit amount (e.g. `100 ₴ 50 копійок`, `10 € 25 центів`)
    private val RE_CURR_SPLIT_MINOR = Regex(
        """(?iu)(?<!\d)($UNARY_SIGN)(\d+)\s*([$€₴£¥₩₿])\s*(\d+)(?=\s*(копій(?:ка|ки|ок)|коп\.?|цент(?:ів|и|а)?|пенс(?:ів|и|а)?|сен(?:ів|и|а)?)(?![\p{L}\d]))"""
    )
    private val RE_CURR_PREFIX = Regex("""($UNARY_SIGN)([$€₴£¥₩₿])\s*($AMOUNT)""")
    private val RE_CURR_SUFFIX = Regex("""(?<!\d)($UNARY_SIGN)($AMOUNT)\s*([$€₴£¥₩₿])""")
    // R811: Binary Unicode minus (U+2212) between numeric operands (e.g. `8−3=5`, `8 − 3 = 5`)
    private val RE_BINARY_MINUS = Regex("""(?<=\d)\s*\u2212\s*(?=\d)""")

    // RPG stat transitions (10 -> 25, 10 → 25, Lv.5 ⇒ Lv.6)
    private val RE_ARROW_TRANSITION = Regex("\\s*(?:->|=>|→|⇒|➜|➔|⟶)\\s*")

    // HP/MP/XP fractions (120/150)
    private val RE_FRACTION = Regex("""(?<![\d/])(\d+)\s*/\s*(\d+)(?![\d/])""")

    // Binary dimensions/products (3×4 см, 3x4 см, 2×3=6, 1920×1080, 3×4×5 см).
    // Lookahead keeps the right operand available for chained dimensions and respects identifier boundaries.
    private val RE_BINARY_MULT = Regex("""(?<![\p{L}\d])(\d+(?:[.,]\d+)?)\s*[×xX]\s*(?=\d+(?:[.,]\d+)?(?![\p{L}\d]))""")

    // Multipliers (×3, x3, 3×, 3x)
    private val RE_MULT_PREFIX = Regex("(?<!\\p{L})[×xX]\\s*(\\d+(?:[.,]\\d+)?)")
    private val RE_MULT_SUFFIX = Regex("(?<!\\d)(\\d+(?:[.,]\\d+)?)\\s*[×xX](?!\\p{L})")

    // Degrees (°C, °F, °), Percentages (%), Permille (‰), Superscript powers
    private val RE_DEG_C = Regex("""(?<!\d)($UNARY_SIGN$AMOUNT)\s*°\s*[CcСс](?!\p{L})""")
    private val RE_DEG_F = Regex("""(?<!\d)($UNARY_SIGN$AMOUNT)\s*°\s*[Ff](?!\p{L})""")
    private val RE_DEG = Regex("""(?<!\d)($UNARY_SIGN$AMOUNT)\s*°""")
    // Only a standalone sign belongs to the value. A dash after a digit remains a range separator.
    private val RE_PERCENT = Regex("((?:(?<![\\p{L}\\p{N}])[+±-])?\\d+(?:[.,]\\d+)?)\\s*%")
    private val RE_PERMILLE = Regex("((?:(?<![\\p{L}\\p{N}])[+±-])?\\d+(?:[.,]\\d+)?)\\s*‰")

    // Signed deltas (+50, -20, ±5)
    private val RE_PLUS_MINUS = Regex("±\\s*(\\d+(?:[.,]\\d+)?)")
    private val RE_POS_DELTA = Regex("(?<=\\s|^|\\(|\\[)\\+(\\d+(?:[.,]\\d+)?)")
    private val RE_NEG_DELTA = Regex("(?<=\\s|^|\\(|\\[)-(\\d+(?:[.,]\\d+)?)")

    private val RE_DECIMAL = Regex("(?<!\\d)(\\d+)[.,](\\d+)(?!\\d)")
    private val RE_RANGE = Regex(
        """(?<![\d.,])(\d+(?:[.,]\d+)?)[ \u00A0\t]*[–—-][ \u00A0\t]*(\d+(?:[.,]\d+)?)(?![\d]|[.,]\d)"""
    )
    private val RE_HASH_NUM = Regex("#(\\d+)")
    private val RE_INT = Regex("\\d+")
    private val RE_LATIN_WORD = Regex("[A-Za-z\u00C0-\u024F\u1E00-\u1EFF]+")
    private val RE_ALL_DASHES = Regex("[\\u1806\\u2010\\u2011\\u2012\\u2013\\u2014\\u2015\\u207B\\u208B\\u2212\\u2E3A\\u2E3B]")

    private data class CountedUnit(
        val one: String,
        val few: String,
        val many: String,
        val genitiveSingular: String = few,
        val feminine: Boolean = false,
        val neuter: Boolean = false,
    ) {
        fun form(value: Long): String = pluralForm(value, one, few, many)

        fun count(value: Long): String {
            val gender = when {
                neuter -> Gender.NEUTER
                feminine -> Gender.FEMININE
                else -> Gender.MASCULINE
            }
            return "${cardinalToWords(value, gender)} ${form(value)}"
        }
    }

    private val HOUR = CountedUnit("година", "години", "годин", feminine = true)
    private val MINUTE = CountedUnit("хвилина", "хвилини", "хвилин", feminine = true)
    private val SECOND = CountedUnit("секунда", "секунди", "секунд", feminine = true)
    private val HRYVNIA = CountedUnit("гривня", "гривні", "гривень", feminine = true)
    private val DEGREE = CountedUnit("градус", "градуси", "градусів", genitiveSingular = "градуса")
    private val PERCENT = CountedUnit("відсоток", "відсотки", "відсотків", genitiveSingular = "відсотка")
    private val NUMBER_UNITS = mapOf(
        "тис" to CountedUnit("тисяча", "тисячі", "тисяч", feminine = true),
        "млн" to CountedUnit("мільйон", "мільйони", "мільйонів", genitiveSingular = "мільйона"),
        "млрд" to CountedUnit("мільярд", "мільярди", "мільярдів", genitiveSingular = "мільярда"),
        "ст" to CountedUnit("століття", "століття", "століть", neuter = true),
        "км" to CountedUnit("кілометр", "кілометри", "кілометрів", genitiveSingular = "кілометра"),
        "см" to CountedUnit("сантиметр", "сантиметри", "сантиметрів", genitiveSingular = "сантиметра"),
        "мм" to CountedUnit("міліметр", "міліметри", "міліметрів", genitiveSingular = "міліметра"),
        "кг" to CountedUnit("кілограм", "кілограми", "кілограмів", genitiveSingular = "кілограма"),
        "год" to HOUR,
        "хв" to MINUTE,
        "сек" to SECOND,
        "с" to SECOND,
        "грн" to HRYVNIA,
    )
    private val TABLESPOON = CountedUnit("столова ложка", "столові ложки", "столових ложок", genitiveSingular = "столової ложки", feminine = true)
    // R848: Counted tablespoon abbreviation (`1 ст. л.`, `5 ст.л.`) before century `ст.`
    private val RE_TABLESPOON = Regex(
        """(?iu)(?<!\d)($UNARY_SIGN$AMOUNT)[ \u00A0\t]*ст\.[ \u00A0\t]*л(\.)?(?![\p{L}\d])"""
    )
    // R871: Hourly rates (`60 км/год`, `500 грн/год`, `30 кг/год`, `1км/год`) before standalone unit pass
    private val RE_PER_HOUR = Regex(
        """(?iu)(?<!\d)($UNARY_SIGN$AMOUNT)[ \u00A0\t]*(млрд|млн|грн|км|см|мм|кг|тис(?=\.))\.?[ \u00A0\t]*/[ \u00A0\t]*год(\.)?(?![\p{L}\d])"""
    )
    private val RE_NUMBER_UNIT = Regex(
        """(?iu)(?<!\d)($UNARY_SIGN$AMOUNT)\s*(млрд|млн|год|сек|грн|км|см|мм|кг|хв|тис(?=\.)|ст(?=\.)|с(?=\.))(?![\p{L}\d])(\.)?"""
    )

    private val VULGAR_FRACTIONS: Map<Char, Pair<Long, Long>> = mapOf(
        '¼' to (1L to 4L),
        '½' to (1L to 2L),
        '¾' to (3L to 4L),
        '⅐' to (1L to 7L),
        '⅑' to (1L to 9L),
        '⅒' to (1L to 10L),
        '⅓' to (1L to 3L),
        '⅔' to (2L to 3L),
        '⅕' to (1L to 5L),
        '⅖' to (2L to 5L),
        '⅗' to (3L to 5L),
        '⅘' to (4L to 5L),
        '⅙' to (1L to 6L),
        '⅚' to (5L to 6L),
        '⅛' to (1L to 8L),
        '⅜' to (3L to 8L),
        '⅝' to (5L to 8L),
        '⅞' to (7L to 8L),
        '↉' to (0L to 3L),
    )
    private val RE_VULGAR_FRACTION = Regex("[¼½¾⅐⅑⅒⅓⅔⅕⅖⅗⅘⅙⅚⅛⅜⅝⅞↉]")
    private val RE_VULGAR_SUFFIX = Regex(
        """^[ \u00A0\t]*(?:(°\s*[CcFfСс]?(?!\p{L})|[%‰]|[$€₴£¥₩₿])|((?iu:млрд|млн|год|сек|грн|км|см|мм|кг|хв|тис(?=\.)|ст(?=\.)|с(?=\.)))(?![\p{L}\d])(\.)?)"""
    )
    private val RE_SENTENCE_START_AFTER_DOT = Regex("""^[ \u00A0\t]+\p{Lu}""")

    private val ABBREVIATIONS = listOf(
        Regex("(?iu)(?<![\\p{L}])і т\\.\\s*д\\.") to "і так далі",
        Regex("(?iu)(?<![\\p{L}])і т\\.\\s*п\\.") to "і тому подібне",
        Regex("(?iu)(?<![\\p{L}])т\\.\\s*д\\.") to "так далі",
        Regex("(?iu)(?<![\\p{L}])т\\.\\s*п\\.") to "тому подібне",
        Regex("(?iu)(?<![\\p{L}])н\\.\\s*е\\.") to "нашої ери",
        Regex("(?iu)(?<![\\p{L}])до н\\.\\s*е\\.") to "до нашої ери",
        Regex("(?iu)(?<![\\p{L}])рр\\.(?=\\s|$|,)") to "років",
        Regex("(?<=\\d)\\s*р\\.(?=\\s|$|,)") to " року",
        Regex("(?iu)(?<![\\p{L}])макс\\.") to "максимального",
        Regex("(?iu)(?<![\\p{L}])мін\\.") to "мінімального",
        Regex("(?iu)(?<![\\p{L}])прибл\\.") to "приблизно",
        // Popular LitRPG / web-novel abbreviations
        Regex("\\bHP\\b") to "ейч-пі",
        Regex("\\bMP\\b") to "ем-пі",
        Regex("\\bSP\\b") to "ес-пі",
        Regex("\\bXP\\b") to "ікс-пі",
        Regex("\\bEXP\\b") to "експа",
        Regex("\\bDPS\\b") to "ді-пі-ес",
        Regex("\\bAOE\\b", RegexOption.IGNORE_CASE) to "аое",
        Regex("\\b(?:LVL|Lv)(?=\\.|\\s|\\d|$)", RegexOption.IGNORE_CASE) to "рівень ",
        Regex("\\bNPC\\b") to "ен-пі-сі",
        Regex("\\bRPG\\b") to "ар-пі-джі",
        Regex("\\bVR\\b") to "ві-ар",
        Regex("\\bAI\\b") to "ей-ай",
        Regex("\\bPDF\\b") to "пі-ді-еф",
        Regex("\\bGPS\\b") to "джі-пі-ес",
        Regex("\\bUSB\\b") to "ю-ес-бі",
    )

    // Standalone Unicode/ASCII symbols frequently used in light novels & system windows
    private val SYMBOL_WORDS = listOf(
        "≠" to " не дорівнює ",
        "≈" to " приблизно ",
        "≤" to " менше або дорівнює ",
        "≥" to " більше або дорівнює ",
        "÷" to " поділити на ",
        "∞" to " нескінченність ",
        "√" to " корінь з ",
        "²" to " в квадраті ",
        "³" to " в кубі ",
        "№" to " номер ",
        "§" to " параграф ",
        "©" to " копірайт ",
        "™" to " торгова марка ",
        "↑" to " вгору ",
        "↓" to " вниз ",
        "←" to " вліво ",
        "⇐" to " вліво ",
        "↔" to " між ",
        "✓" to " виконано ",
        "✔" to " виконано ",
        "☑" to " виконано ",
        "✗" to " провалено ",
        "✘" to " провалено ",
        "☒" to " провалено ",
        "★" to " зірка ",
        "⭐" to " зірка ",
        "✪" to " зірка ",
        "✦" to " зірка ",
        "☆" to " порожня зірка ",
        "✧" to " порожня зірка ",
        "⚔" to " бій ",
        "🛡" to " захист ",
        "⚡" to " блискавка ",
        "🔥" to " вогонь ",
        "❄" to " лід ",
        "💀" to " смерть ",
        "❤" to " серце ",
        "♥" to " серце ",
        "👑" to " корона ",
        "💎" to " діамант ",
        "⚠" to " увага ",
        "&" to " і ",
        "=" to " дорівнює ",
        "<" to " менше ",
        ">" to " більше ",
        "@" to " собачка ",
        // Silent decorative symbols (music notes, bullets, brackets, quotes)
        "♪" to " ", "♫" to " ", "🎵" to " ", "🎶" to " ",
        "•" to " ", "▪" to " ", "❖" to " ", "◆" to " ", "◇" to " ",
        "«" to " ", "»" to " ", "„" to " ", "“" to " ", "”" to " ", "\"" to " ",
        "[" to " ", "]" to " ", "{" to " ", "}" to " ", "【" to " ", "】" to " ",
        "「" to " ", "」" to " ", "『" to " ", "』" to " ", "《" to " ", "》" to " ",
    )


    private val RE_HYPHEN_STRETCH = Regex("""(?<![\p{L}-])([А-ЯІЇЄҐа-яіїєґ]{1,6}(?:-[А-ЯІЇЄҐа-яіїєґ]{1,6}){1,})(?![\p{L}-])""")
    private val RE_LAUGH_REPEAT = Regex("""(?<![\p{L}-])((?:[Хх][аеіо]|[Гг]і|[Мм]у|[Бб]у)(?:-(?:[Хх][аеіо]|[Гг]і|[Мм]у|[Бб]у)){3,})(?![\p{L}-])""")
    private val RE_LONG_LETTER_RUN = Regex("""([А-ЯІЇЄҐа-яіїєґ])\1{3,}""")
    private const val UKR_VOWELS_ALL = "аеєиіїоуюяАЕЄИІЇОУЮЯ"

    /**
     * Collapses hyphen-stretched screams/groans (`А-А-А-АРГХ!` -> `Аааргх!`,
     * `М-м-м-гх-х-х-а-а-а…` -> `Ммгххааа…`), single-letter stutters (`Щ-що?!` -> `Що?!`),
     * and excessive laughter repeats (`Хе-хе-хе-хе` -> `Хе-хе-хе`) so HolosTTS
     * voices them smoothly instead of spelling out isolated letters.
     */
    internal fun normalizeStretchedInterjections(input: String): String {
        var text = input

        // 1. Cap excessive laughter repetitions (4+ identical syllables -> 3)
        text = RE_LAUGH_REPEAT.replace(text) { m ->
            m.value.split('-').take(3).joinToString("-")
        }

        // 2. Hyphen-stretched screams/groans & single-letter stutters (`А-А-А-АРГХ`, `М-м-м-гх-х-х-а-а-а`, `Щ-що`, `Кх-х`)
        text = RE_HYPHEN_STRETCH.replace(text) { m ->
            val parts = m.value.split('-')
            val isStutterWord = parts.size == 2 && parts[0].length == 1 && parts[1].length >= 2 &&
                parts[0][0].lowercaseChar() == parts[1][0].lowercaseChar() &&
                !m.value.equals("з-за", ignoreCase = true)
            val isLaughter = parts.all { it.length == 2 && it.equals(parts[0], ignoreCase = true) }
            val isLongStretch = !isLaughter && parts.size >= 3 && parts.count { it.length <= 2 } >= 2
            val isTrailingEcho = parts.size == 2 && parts[1].length <= 2 &&
                parts[1].all { it.lowercaseChar() == parts[1].first().lowercaseChar() } &&
                parts[0].last().lowercaseChar() == parts[1].first().lowercaseChar() &&
                !m.value.equals("з-за", ignoreCase = true)
            when {
                isStutterWord -> parts[0] + parts[1].substring(1)
                isLongStretch || isTrailingEcho -> {
                    val joined = buildString {
                        parts.forEachIndexed { idx, part ->
                            if (idx == 0) {
                                append(part.first())
                                if (part.length > 1) append(part.substring(1).lowercase())
                            } else {
                                append(part.lowercase())
                            }
                        }
                    }
                    capRepeatedLetters(joined)
                }
                else -> m.value
            }
        }

        // 4. Non-hyphenated 4+ letter runs (`Аггггх` -> `Аггх`, `Ааааа` -> `Ааа`)
        text = RE_LONG_LETTER_RUN.replace(text) { m ->
            val ch = m.groupValues[1]
            val cap = if (ch[0] in UKR_VOWELS_ALL) 3 else 2
            ch + ch.lowercase().repeat(cap - 1)
        }
        return text
    }

    private fun normalizeUnicodeDecimalDigits(text: String): String {
        var i = 0
        var hasNonAsciiDecimal = false
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp !in '0'.code..'9'.code && Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()) {
                hasNonAsciiDecimal = true
                break
            }
            i += Character.charCount(cp)
        }
        if (!hasNonAsciiDecimal) return text
        val sb = StringBuilder(text.length)
        var j = 0
        while (j < text.length) {
            val cp = text.codePointAt(j)
            val charCount = Character.charCount(cp)
            if (cp !in '0'.code..'9'.code && Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()) {
                val d = Character.digit(cp, 10)
                if (d in 0..9) {
                    sb.append(('0'.code + d).toChar())
                } else {
                    sb.appendCodePoint(cp)
                }
            } else {
                sb.appendCodePoint(cp)
            }
            j += charCount
        }
        return sb.toString()
    }

    private fun capRepeatedLetters(s: String): String {
        if (s.length <= 2) return s
        val out = StringBuilder(s.length)
        var runChar = '\u0000'
        var runCount = 0
        for (ch in s) {
            val lower = ch.lowercaseChar()
            if (lower == runChar) {
                runCount++
                val maxRun = if (ch in UKR_VOWELS_ALL) 3 else 2
                if (runCount <= maxRun) out.append(ch)
            } else {
                runChar = lower
                runCount = 1
                out.append(ch)
            }
        }
        return out.toString()
    }

    fun normalize(raw: String, ensureTerminalPunctuation: Boolean = false): String {
        var text = RE_INVISIBLE.replace(raw, "").trim()
        if (text.isEmpty() || RE_SCENE_BREAK.matches(text)) return ""

        // 1. Preserve patriotyk Space inline `+` stress (e.g. "Му+дрого" -> "Му́дрого") BEFORE math `+`
        text = RE_INLINE_PLUS_STRESS.replace(text, "$1$ACUTE")

        // 1b. Expand numeric superscript exponents (10⁴, 10¹⁰, 10¹²) BEFORE single-char ²/³ and NFKC (R847)
        text = RE_NUMERIC_SUPERSCRIPT.replace(text) { m ->
            val neg = m.groupValues[1].isNotEmpty()
            val exp = m.groupValues[2].map { SUPERSCRIPT_DIGITS.getValue(it) }.joinToString("")
            when {
                !neg && exp == "2" -> " в квадраті "
                !neg && exp == "3" -> " в кубі "
                neg -> " в степені -$exp "
                else -> " в степені $exp "
            }
        }
        // Expand '№', '²', '³', '™' and Unicode vulgar fractions BEFORE NFKC
        // (NFKC decomposes №->No, ²->2, ³->3, ™->TM, and 1½->11⁄2 fusing the whole part with the numerator).
        text = text
            .replace("№", " номер ")
            .replace("²", " в квадраті ")
            .replace("³", " в кубі ")
            .replace("™", " торгова марка ")
        text = expandVulgarFractions(text)

        // 2. NFKC normalization (matches spaces/patriotyk/HolosTTS/app.py), preserving combining acute
        text = Normalizer.normalize(text, Normalizer.Form.NFKC)
        // R358 / R615: Convert all Unicode decimal digits (BMP and supplementary, e.g. Arabic-Indic ١٢,
        // Adlam 𞥑𞥒, Osmanya 𐒡𐒢) by code point to ASCII digits so all numeric, decimal, date, and unit
        // rules apply identically while preserving adjacent supplementary non-digit characters.
        text = normalizeUnicodeDecimalDigits(text)
        text = text.replace("...", "…")

        // Resolve separators before amounts, units, and plain numbers take different paths.
        val cyrillicContext = RE_CYRILLIC.containsMatchIn(text) || text.any { it in "₴%‰°" }
        text = RE_SPACE_GROUPED.replace(text) { it.value.replace(" ", "") }
        text = RE_COMMA_GROUPED.replace(text) { m ->
            val unambiguousGrouping = m.value.count { it == ',' } > 1 ||
                text.getOrNull(m.range.last + 1) == '.' && text.getOrNull(m.range.last + 2)?.isDigit() == true
            if (unambiguousGrouping || !cyrillicContext) m.value.replace(",", "") else m.value
        }

        // 2b. Collapse stretched screams/groans & stutters before dash/prosody rules
        text = normalizeStretchedInterjections(text)

        // 3. Star ratings & ranks (★★★☆☆, ★★★, 5★)
        text = RE_MIXED_STARS.replace(text) { m ->
            val filled = m.groupValues[1].length.toLong()
            val total = (m.groupValues[1].length + m.groupValues[2].length).toLong()
            val totalGen = UaNumericEngine.cardinal(total, Case.GENITIVE, Gender.FEMININE).toNormalizerApostrophe()
            " ${numberToWords(filled, feminine = true)} з $totalGen ${pluralForm(total, "зірки", "зірок", "зірок")} "
        }
        text = RE_DECIMAL_STARS.replace(text) { m ->
            " ${decimalToWords(m.groupValues[1])} зірки "
        }
        text = RE_NUM_STARS.replace(text) { m ->
            val n = m.groupValues[1].toLongOrNull() ?: 1L
            " ${numberToWords(n, feminine = true)} ${pluralForm(n, "зірка", "зірки", "зірок")} "
        }
        text = RE_RUN_STARS.replace(text) { m ->
            val n = m.value.length.toLong()
            " ${numberToWords(n, feminine = true)} ${pluralForm(n, "зірка", "зірки", "зірок")} "
        }

        // 4. Full dates and calendar year phrases.
        text = normalizeCalendarPhrases(text)

        // 4b. Contextual locative floor ordinals before general cardinal/ordinal passes.
        text = RE_FLOOR_LOCATIVE.replace(text) { m ->
            val floor = m.groupValues[3].toLongOrNull() ?: return@replace m.value
            if (floor !in 1..999) return@replace m.value
            val ordinal = UaNumericEngine.ordinal(floor, Case.LOCATIVE, Gender.MASCULINE).toNormalizerApostrophe()
            "${m.groupValues[1]}${m.groupValues[2]}$ordinal${m.groupValues[4]}${m.groupValues[5]}"
        }

        // 5a. Letter ranks & skill lists BEFORE Roman numerals so C/D ranks are not read as 100/500
        text = RE_NAMED_LETTER_RANK.replace(text) { match ->
            val spoken = resolveLetterRank(match.groupValues[2], match.groupValues[3].ifEmpty { null })
                ?: return@replace match.value
            match.groupValues[1] + spoken
        }
        text = RE_SKILL_RANK_CONTEXT.replace(text) { context ->
            val items = RE_PARENTHETIC_RANK.replace(context.groupValues[2]) { match ->
                val spoken = resolveLetterRank(match.groupValues[1], match.groupValues[2].ifEmpty { null })
                    ?: return@replace match.value
                val lead = match.value.substringBefore('(').ifEmpty { " " }
                lead + spoken
            }
            context.groupValues[1] + items
        }

        // 5b. Roman numerals (Latin & Cyrillic І/ІІ/ІІІ) after nouns + standalone II/III/IV..XX + Latin I
        text = RE_CHAPTER_ROMAN.replace(text) { m ->
            val roman = m.groupValues[2].uppercase().replace('І', 'I')
            val num = parseRoman(roman)
            if (num != null && num in 1..3999) "${m.groupValues[1]} $num" else m.value
        }
        text = RE_STANDALONE_ROMAN.replace(text) { m ->
            val roman = m.groupValues[1].replace('І', 'I')
            val num = parseRoman(roman)
            if (num != null && num in 2..3999) num.toString() else m.value
        }
        text = RE_LATIN_I_NUMERAL.replace(text, "1")

        // 6. Ukrainian ordinals (1-й, 2-га, 3-тє, 5-го)
        text = RE_ORDINAL.replace(text) { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val suf = m.groupValues[2].lowercase()
            ordinalToWords(n, suf) ?: "${numberToWords(n.toLong())}-$suf"
        }

        // 7. Clock times with optional seconds.
        text = RE_TIME.replace(text) { m ->
            val hours = m.groupValues[1].toLong()
            val minutes = m.groupValues[2].toLong()
            val seconds = m.groupValues[3].toLongOrNull()
            if (hours !in 0..23 || minutes !in 0..59 || (seconds != null && seconds !in 0..59)) {
                return@replace m.value
            }
            buildList {
                add(HOUR.count(hours))
                if (minutes != 0L || seconds != null) add(clockPart(minutes, MINUTE))
                if (seconds != null) add(clockPart(seconds, SECOND))
            }.joinToString(" ")
        }

        // 8. Currencies and Unicode minus (R810 split major+symbol+minor before prefix; R811 binary U+2212).
        text = RE_CURR_SPLIT_MINOR.replace(text) { m ->
            val minorWord = m.groupValues[5].lowercase()
            val minorFem = minorWord.startsWith("коп")
            val minorVal = m.groupValues[4].toLongOrNull()
            val minorSpoken = if (minorVal != null) numberToWords(minorVal, feminine = minorFem) else integerToWords(m.groupValues[4])
            "${spokenSign(m.groupValues[1])}${currencyToWords(m.groupValues[2], m.groupValues[3])} $minorSpoken"
        }
        text = RE_CURR_PREFIX.replace(text) { m -> spokenSign(m.groupValues[1]) + currencyToWords(m.groupValues[3], m.groupValues[2]) }
        text = RE_CURR_SUFFIX.replace(text) { m -> spokenSign(m.groupValues[1]) + currencyToWords(m.groupValues[2], m.groupValues[3]) }
        text = RE_BINARY_MINUS.replace(text, " мінус ")
        text = Regex("\u2212(?=\\d)").replace(text, "-")

        // 9. Degrees, percentages, permille
        // 8b. Binary dimensions/products before counted units and unary multipliers (R754).
        text = RE_BINARY_MULT.replace(text) { m -> "${m.groupValues[1]} на " }

        text = RE_DEG_C.replace(text) { m -> "${speakMeasurement(m.groupValues[1], DEGREE)} Цельсія" }
        text = RE_DEG_F.replace(text) { m -> "${speakMeasurement(m.groupValues[1], DEGREE)} Фаренгейта" }
        text = RE_DEG.replace(text) { m -> speakMeasurement(m.groupValues[1], DEGREE) }
        text = RE_PERCENT.replace(text) { m -> speakMeasurement(m.groupValues[1], PERCENT) }
        text = RE_PERMILLE.replace(text) { m -> "${signedNumToWords(m.groupValues[1])} проміле" }

        // R848: Counted tablespoon (`1 ст. л.`, `5 ст.л.`) before century `ст.`
        text = RE_TABLESPOON.replace(text) { m ->
            val amount = m.groupValues[1]
            val spoken = speakMeasurement(amount, TABLESPOON)
            val tail = text.substring(m.range.last + 1)
            val punctuation = if (m.groupValues[2].isNotEmpty() &&
                (tail.isBlank() || RE_SENTENCE_START_AFTER_DOT.containsMatchIn(tail))) "." else ""
            spoken + punctuation
        }

        // R871: Hourly rates (`60 км/год`, `500 грн/год`, `30 кг/год`) before standalone unit pass
        text = RE_PER_HOUR.replace(text) { m ->
            val amount = m.groupValues[1]
            val unit = NUMBER_UNITS.getValue(m.groupValues[2].lowercase())
            val spoken = if (unit == HRYVNIA) {
                spokenSign(amount.takeWhile { it in "+-−±" }) + currencyToWords(amount.trimStart('+', '-', '−', '±'), "₴")
            } else speakMeasurement(amount, unit)
            val tail = text.substring(m.range.last + 1)
            val punctuation = if (m.groupValues[3].isNotEmpty() &&
                (tail.isBlank() || RE_SENTENCE_START_AFTER_DOT.containsMatchIn(tail))) "." else ""
            "$spoken за годину$punctuation"
        }

        // R830: Preserve sentence-ending period after unit abbreviations when followed by uppercase sentence start
        text = RE_NUMBER_UNIT.replace(text) { m ->
            val amount = m.groupValues[1]
            val unit = NUMBER_UNITS.getValue(m.groupValues[2].lowercase())
            val spoken = if (unit == HRYVNIA) {
                spokenSign(amount.takeWhile { it in "+-−±" }) + currencyToWords(amount.trimStart('+', '-', '−', '±'), "₴")
            } else speakMeasurement(amount, unit)
            val tail = text.substring(m.range.last + 1)
            val punctuation = if (m.groupValues[3].isNotEmpty() &&
                (tail.isBlank() || RE_SENTENCE_START_AFTER_DOT.containsMatchIn(tail))) "." else ""
            spoken + punctuation
        }

        // 10. RPG arrows, HP/MP fractions, multipliers, signed deltas
        text = RE_ARROW_TRANSITION.replace(text, " переходить у ")
        text = RE_FRACTION.replace(text) { m ->
            "${integerToWords(m.groupValues[1])} на ${integerToWords(m.groupValues[2])}"
        }
        text = RE_MULT_PREFIX.replace(text) { m -> "на ${numOrDecimalToWords(m.groupValues[1])}" }
        text = RE_MULT_SUFFIX.replace(text) { m -> "${numOrDecimalToWords(m.groupValues[1])} ікс" }
        text = RE_PLUS_MINUS.replace(text) { m -> "плюс-мінус ${numOrDecimalToWords(m.groupValues[1])}" }
        text = RE_POS_DELTA.replace(text) { m -> "плюс ${numOrDecimalToWords(m.groupValues[1])}" }
        text = RE_NEG_DELTA.replace(text) { m -> signedNumToWords(m.value) }

        // 11. Abbreviations (Ukrainian + LitRPG)
        for ((re, repl) in ABBREVIATIONS) {
            text = re.replace(text, repl)
        }

        // 11b. Standalone uppercase Latin single-letter + single-digit prose codes (e.g. F0, F3, B2)
        text = RE_ALPHANUMERIC_CODE.replace(text) { m ->
            val letter = ALPHANUMERIC_CODE_LETTERS[m.groupValues[1][0]] ?: return@replace m.value
            val digit = digitToWord(m.groupValues[2][0])
            "$letter $digit"
        }

        // 12. Hash numbers (#12 -> номер дванадцять), ranges, decimals, remaining integers
        text = RE_HASH_NUM.replace(text) { m -> "номер ${integerToWords(m.groupValues[1])}" }
        text = RE_RANGE.replace(text) { m ->
            "${numOrDecimalToWords(m.groupValues[1])} — ${numOrDecimalToWords(m.groupValues[2])}"
        }
        text = RE_DECIMAL.replace(text) { m -> decimalToWords("${m.groupValues[1]},${m.groupValues[2]}") }
        text = RE_INT.replace(text) { integerToWords(it.value) }

        // 13. Popular novel / status symbols -> Ukrainian words
        for ((sym, word) in SYMBOL_WORDS) {
            if (sym in text) text = text.replace(sym, word)
        }
        text = text.replace('*', ' ').replace('#', ' ')

        // 14. Transliterate remaining Latin words
        text = RE_LATIN_WORD.replace(text) { m -> transliterateLatin(m.value) }

        // 15. Upstream patriotyk Space prosody rules: unify dashes & convert ` - ` to `: `
        text = RE_ALL_DASHES.replace(text, "-")
        text = Regex("""\s*\|\s*""").replace(text, "; ")
        text = RE_SPACES.replace(text, " ").trim()
        text = text.replace(" - ", ": ")
        text = Regex("\\s+([,.;:!?…])").replace(text, "$1").replace(",.", ".").replace(";.", ".").trim()

        if (ensureTerminalPunctuation && text.isNotEmpty() && text.last() !in ".?!:-…") {
            text += "."
        }
        return text
    }

    private fun expandVulgarFractions(text: String): String {
        if (!RE_VULGAR_FRACTION.containsMatchIn(text)) return text
        val out = StringBuilder(text.length + 32)
        var cursor = 0
        val matches = RE_VULGAR_FRACTION.findAll(text).toList()
        for (match in matches) {
            val fracIdx = match.range.first
            if (fracIdx < cursor) continue
            val (numerator, denominator) = VULGAR_FRACTIONS.getValue(text[fracIdx])

            var start = fracIdx
            var wholeStr: String? = null
            var gapStart = fracIdx
            while (gapStart > cursor && text[gapStart - 1] in " \u00A0\t") {
                gapStart--
            }
            var digitStart = gapStart
            while (digitStart > cursor && text[digitStart - 1] in '0'..'9') {
                digitStart--
            }
            if (digitStart < gapStart) {
                val hasGap = gapStart < fracIdx
                val prev = text.getOrNull(digitStart - 1)
                val prevPrev = text.getOrNull(digitStart - 2)
                val blockedByContext = prev != null && (
                    prev.isLetterOrDigit() || prev in ".,:/" ||
                        (hasGap && prev in "-–—−" && prevPrev != null && prevPrev.isLetterOrDigit())
                    )
                if (!blockedByContext) {
                    wholeStr = text.substring(digitStart, gapStart)
                    start = digitStart
                }
            }

            var prefixCurrency: String? = null
            val beforeCurrency = text.getOrNull(start - 1)
            if (beforeCurrency != null && beforeCurrency in "$€₴£¥₩₿") {
                val beforeSym = text.getOrNull(start - 2)
                if (start - 1 >= cursor && (beforeSym == null || !beforeSym.isLetterOrDigit())) {
                    prefixCurrency = beforeCurrency.toString()
                    start -= 1
                }
            }

            var sign = ""
            val beforeSign = text.getOrNull(start - 1)
            if (beforeSign != null && beforeSign in "+±−-" && start - 1 >= cursor) {
                val beforeSignPrev = text.getOrNull(start - 2)
                if (beforeSignPrev == null || !beforeSignPrev.isLetterOrDigit()) {
                    sign = beforeSign.toString()
                    start -= 1
                }
            }

            var end = fracIdx + 1
            var suffixUnit = ""
            val suffixMatch = RE_VULGAR_SUFFIX.find(text.substring(end))
            if (suffixMatch != null) {
                val symbolToken = suffixMatch.groupValues[1]
                val unitToken = suffixMatch.groupValues[2]
                val dot = suffixMatch.groupValues[3]
                val isCurrencyToken = symbolToken.length == 1 && symbolToken[0] in "$€₴£¥₩₿"
                if (!(isCurrencyToken && prefixCurrency != null)) {
                    val consumedEnd = end + suffixMatch.range.last + 1
                    val tail = text.substring(consumedEnd)
                    val keepDot = dot.isNotEmpty() && (tail.isBlank() || RE_SENTENCE_START_AFTER_DOT.containsMatchIn(tail))
                    suffixUnit = when {
                        symbolToken.startsWith("°") -> when {
                            symbolToken.endsWith("C", ignoreCase = true) || symbolToken.endsWith("С", ignoreCase = true) ->
                                " ${DEGREE.genitiveSingular} Цельсія"
                            symbolToken.endsWith("F", ignoreCase = true) ->
                                " ${DEGREE.genitiveSingular} Фаренгейта"
                            else -> " ${DEGREE.genitiveSingular}"
                        }
                        symbolToken == "%" -> " ${PERCENT.genitiveSingular}"
                        symbolToken == "‰" -> " проміле"
                        isCurrencyToken -> " ${currencyGenitiveSingular(symbolToken)}"
                        else -> {
                            val unit = NUMBER_UNITS.getValue(unitToken.lowercase())
                            " ${unit.genitiveSingular}" + if (keepDot) "." else ""
                        }
                    }
                    end = consumedEnd
                }
            }
            if (prefixCurrency != null && suffixUnit.isEmpty()) {
                suffixUnit = " ${currencyGenitiveSingular(prefixCurrency)}"
            }

            val fractionWords = UaNumericEngine.fraction(numerator, denominator).toNormalizerApostrophe()
            val quantityWords = if (wholeStr != null) {
                val whole = wholeStr.toLongOrNull()
                if (whole != null) {
                    val wholeWords = numberToWords(whole, feminine = true)
                    val wholeLabel = pluralForm(whole, "ціла", "цілі", "цілих")
                    "$wholeWords $wholeLabel $fractionWords"
                } else {
                    "${integerToWords(wholeStr)} цілих $fractionWords"
                }
            } else {
                fractionWords
            }

            out.append(text, cursor, start)
            val charBefore = out.lastOrNull()
            if (charBefore != null && (charBefore.isLetterOrDigit() || charBefore in VULGAR_FRACTIONS)) {
                out.append(' ')
            }
            out.append(spokenSign(sign))
            out.append(quantityWords)
            out.append(suffixUnit)
            val charAfter = text.getOrNull(end)
            if (charAfter != null && (charAfter.isLetterOrDigit() || charAfter in VULGAR_FRACTIONS)) {
                out.append(' ')
            }
            cursor = end
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }

    private fun currencyGenitiveSingular(sym: String): String = when (sym) {
        "$" -> "долара"
        "€" -> "євро"
        "₴" -> "гривні"
        "£" -> "фунта"
        "¥" -> "єни"
        "₩" -> "вони"
        "₿" -> "біткоїна"
        else -> ""
    }

    private fun clockPart(value: Long, unit: CountedUnit): String =
        (if (value in 1..9) "нуль " else "") + unit.count(value)

    private fun spokenSign(sign: String): String = when (sign) {
        "+" -> "плюс "
        "-", "−" -> "мінус "
        "±" -> "плюс-мінус "
        else -> ""
    }

    private fun speakMeasurement(amount: String, unit: CountedUnit): String {
        val magnitude = amount.trimStart('+', '-', '−', '±')
        val value = magnitude.toLongOrNull()
        return if (value == null) "${signedNumToWords(amount)} ${unit.many}"
        else spokenSign(amount.takeWhile { it in "+-−±" }) + unit.count(value)
    }

    private fun signedNumToWords(s: String): String = when {
        s.startsWith("±") -> "плюс-мінус ${numOrDecimalToWords(s.substring(1))}"
        s.startsWith("+") -> "плюс ${numOrDecimalToWords(s.substring(1))}"
        s.startsWith("-") -> s.toLongOrNull()?.takeIf { it == Long.MIN_VALUE }?.let { numberToWords(it) }
            ?: "мінус ${numOrDecimalToWords(s.substring(1))}"
        else -> numOrDecimalToWords(s)
    }

    private fun numOrDecimalToWords(s: String): String =
        if ('.' in s || ',' in s) decimalToWords(s) else integerToWords(s)

    private fun currencyToWords(numStr: String, sym: String): String {
        val isDec = '.' in numStr || ',' in numStr
        val parsed = if (isDec) null else numStr.toLongOrNull()
        val fem = sym == "₴" || sym == "¥" || sym == "₩"
        val spokenNum = when {
            isDec -> decimalToWords(numStr)
            parsed != null -> numberToWords(parsed, feminine = fem)
            else -> integerToWords(numStr)
        }
        val nForPlural = parsed ?: 0L
        val unit = when (sym) {
            "$" -> if (isDec) "долара" else pluralForm(nForPlural, "долар", "долари", "доларів")
            "€" -> "євро"
            "₴" -> if (isDec) "гривні" else HRYVNIA.form(nForPlural)
            "£" -> if (isDec) "фунта" else pluralForm(nForPlural, "фунт", "фунти", "фунтів")
            "¥" -> if (isDec) "єни" else pluralForm(nForPlural, "єна", "єни", "єн")
            "₩" -> if (isDec) "вони" else pluralForm(nForPlural, "вона", "вони", "вон")
            "₿" -> if (isDec) "біткоїна" else pluralForm(nForPlural, "біткоїн", "біткоїни", "біткоїнів")
            else -> ""
        }
        return "$spokenNum $unit"
    }

    private fun String.toNormalizerApostrophe(): String = replace('’', '\'')

    internal fun normalizeCalendarPhrases(text: String): String =
        CalendarWords.replaceInText(text) { it.toNormalizerApostrophe() }

    private fun ordinalToWords(n: Int, suf: String): String? {
        if (n < 0 || n > 999_999) return null
        val (case, gender, number) = when (suf) {
            "й", "ий", "ій", "тий", "тій", "ший", "гий" -> Triple(Case.NOMINATIVE, Gender.MASCULINE, NumberForm.SINGULAR)
            "а", "ша", "га", "тя", "та", "я" -> Triple(Case.NOMINATIVE, Gender.FEMININE, NumberForm.SINGULAR)
            "е", "є", "тє", "те", "ше", "ге" -> Triple(Case.NOMINATIVE, Gender.NEUTER, NumberForm.SINGULAR)
            "і", "ті", "ші", "гі" -> Triple(Case.NOMINATIVE, Gender.MASCULINE, NumberForm.PLURAL)
            "го", "ого", "ього", "того", "шого" -> Triple(Case.GENITIVE, Gender.MASCULINE, NumberForm.SINGULAR)
            "ї", "ої", "ьої", "тої", "тьої", "шої" -> Triple(Case.GENITIVE, Gender.FEMININE, NumberForm.SINGULAR)
            "му", "ому", "ьому", "тому", "шому" -> Triple(Case.DATIVE, Gender.MASCULINE, NumberForm.SINGULAR)
            "у", "ю", "ту", "тю", "шу", "гу" -> Triple(Case.ACCUSATIVE, Gender.FEMININE, NumberForm.SINGULAR)
            "м", "им", "ім", "тим", "тім", "шим", "гим" -> Triple(Case.INSTRUMENTAL, Gender.MASCULINE, NumberForm.SINGULAR)
            "ою", "ьою", "тою", "тьою", "шою" -> Triple(Case.INSTRUMENTAL, Gender.FEMININE, NumberForm.SINGULAR)
            "х", "их", "іх", "тих", "тіх", "ших", "гих" -> Triple(Case.GENITIVE, Gender.MASCULINE, NumberForm.PLURAL)
            "ми", "ими", "іми", "тими", "тіми", "шими" -> Triple(Case.INSTRUMENTAL, Gender.MASCULINE, NumberForm.PLURAL)
            else -> return null
        }
        return UaNumericEngine.ordinal(n.toLong(), case, gender, number).toNormalizerApostrophe()
    }

    private fun parseRoman(s: String): Int? {
        val map = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)
        var total = 0; var prev = 0
        for (i in s.length - 1 downTo 0) {
            val v = map[s[i]] ?: return null
            if (v < prev) total -= v else total += v
            prev = v
        }
        return if (total > 0) total else null
    }

    private fun decimalToWords(numStr: String): String {
        val parts = numStr.split('.', ',')
        if (parts.size != 2) return numStr
        val wholeLong = parts[0].toLongOrNull()
        val fracLong = parts[1].toLongOrNull()
        val wholeWords = if (wholeLong != null) numberToWords(wholeLong, feminine = true) else integerToWords(parts[0])
        val wholeLabel = if (wholeLong != null) pluralForm(wholeLong, "ціла", "цілі", "цілих") else "цілих"
        if (fracLong == null) {
            return "$wholeWords кома ${parts[1].map { digitToWord(it) }.joinToString(" ")}"
        }
        val frac = fracLong
        val fracWords = numberToWords(frac, feminine = true)
        val fracUnit = when (parts[1].length) {
            1 -> pluralForm(frac, "десята", "десяті", "десятих")
            2 -> pluralForm(frac, "сота", "соті", "сотих")
            3 -> pluralForm(frac, "тисячна", "тисячні", "тисячних")
            4 -> pluralForm(frac, "десятитисячна", "десятитисячні", "десятитисячних")
            5 -> pluralForm(frac, "стотисячна", "стотисячні", "стотисячних")
            6 -> pluralForm(frac, "мільйонна", "мільйонні", "мільйонних")
            else -> return "$wholeWords кома ${parts[1].map { digitToWord(it) }.joinToString(" ")}"
        }
        return "$wholeWords $wholeLabel $fracWords $fracUnit"
    }

    private fun digitToWord(ch: Char): String = when (ch) {
        '0' -> "нуль"; '1' -> "один"; '2' -> "два"; '3' -> "три"; '4' -> "чотири"
        '5' -> "п'ять"; '6' -> "шість"; '7' -> "сім"; '8' -> "вісім"; '9' -> "дев'ять"
        else -> ""
    }

    private fun integerToWords(digits: String): String =
        digits.toLongOrNull()?.let { numberToWords(it) } ?: digits.map(::digitToWord).joinToString(" ")

    fun numberToWords(n: Long, feminine: Boolean = false): String =
        cardinalToWords(n, if (feminine) Gender.FEMININE else Gender.MASCULINE)

    private fun cardinalToWords(n: Long, gender: Gender): String =
        UaNumericEngine.cardinal(
            n,
            gender = gender,
            // Keep the reader's established treatment of thousands, millions and billions.
            explicitScaleOnes = n in -999_999_999_999L..999_999_999_999L,
        ).toNormalizerApostrophe()

    private fun pluralForm(n: Long, one: String, few: String, many: String): String = when (quantity(n)) {
        Quantity.ONE -> one
        Quantity.FEW -> few
        Quantity.MANY -> many
    }

    private fun foldLatinDiacritics(word: String): String {
        val special = buildString(word.length + 4) {
            for (ch in word) {
                when (ch) {
                    'Ł', 'ł' -> append('l')
                    'Đ', 'đ', 'Ð', 'ð' -> append('d')
                    'Ø', 'ø' -> append('o')
                    'ß' -> append("ss")
                    'Æ', 'æ' -> append("ae")
                    'Œ', 'œ' -> append("oe")
                    'Þ', 'þ' -> append("th")
                    else -> append(ch)
                }
            }
        }
        val nfd = Normalizer.normalize(special, Normalizer.Form.NFD)
        return buildString(nfd.length) {
            for (ch in nfd) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
            }
        }
    }

    private fun transliterateLatin(rawWord: String): String {
        val word = foldLatinDiacritics(rawWord)
        val lower = word.lowercase()
        val sb = StringBuilder(lower.length * 2)
        var i = 0
        while (i < lower.length) {
            val rest = lower.substring(i)
            when {
                rest.startsWith("shch") -> { sb.append("щ"); i += 4 }
                rest.startsWith("tion") -> { sb.append("шн"); i += 4 }
                rest.startsWith("sh") -> { sb.append("ш"); i += 2 }
                rest.startsWith("ch") -> { sb.append("ч"); i += 2 }
                rest.startsWith("th") -> { sb.append("з"); i += 2 }
                rest.startsWith("ph") -> { sb.append("ф"); i += 2 }
                rest.startsWith("ck") -> { sb.append("к"); i += 2 }
                rest.startsWith("qu") -> { sb.append("кв"); i += 2 }
                rest.startsWith("ee") || rest.startsWith("ea") -> { sb.append("і"); i += 2 }
                rest.startsWith("oo") -> { sb.append("у"); i += 2 }
                else -> {
                    sb.append(
                        when (lower[i]) {
                            'a' -> "а"; 'b' -> "б"; 'c' -> "к"; 'd' -> "д"; 'e' -> "е"
                            'f' -> "ф"; 'g' -> "ґ"; 'h' -> "х"; 'i' -> "і"; 'j' -> "дж"
                            'k' -> "к"; 'l' -> "л"; 'm' -> "м"; 'n' -> "н"; 'o' -> "о"
                            'p' -> "п"; 'q' -> "к"; 'r' -> "р"; 's' -> "с"; 't' -> "т"
                            'u' -> "у"; 'v' -> "в"; 'w' -> "в"; 'x' -> "кс"; 'y' -> "і"
                            'z' -> "з"
                            else -> ""
                        }
                    )
                    i++
                }
            }
        }
        return sb.toString()
    }
}
