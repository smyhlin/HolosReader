package com.holos.reader.dictionary

import java.text.Normalizer
import java.util.Locale

/**
 * Pure-Kotlin Ukrainian & English word normalization, tokenization, and inflection-to-lemma
 * candidate generation for offline dictionary lookup (#194) and spoiler-aware glossary matching (#198).
 *
 * Design invariants:
 * - Normalizes all Ukrainian apostrophe variants (`’`, `ʼ`, `` ` ``, `ʹ`, `‛`, `‘` -> `'`).
 * - Strips combining acute stress marks (`\u0301`) for lookup while preserving distinct letters
 *   (`ґ`/`г`, `і`/`и`, `ї`/`і`, `є`/`е`).
 * - Zero logging of user text or private book passages.
 */
object UkrainianMorphology {

    internal const val COMBINING_ACUTE = '\u0301'

    enum class MatchKind {
        EXACT,
        NORMALIZED,
        INFLECTED,
        STEM_ALTERNATION,
    }

    data class LemmaCandidate(
        val lemma: String,
        val matchKind: MatchKind,
        val priority: Int,
    )

    data class ExtractedWord(
        val raw: String,
        val startOffset: Int,
        val endOffset: Int,
    )

    internal fun isApostropheCodePoint(cp: Int): Boolean = when (cp) {
        '\''.code, 0x2019, 0x02BC, 0x0060, 0x02B9, 0x02BD, 0x2018, 0x201B -> true
        else -> false
    }

    fun normalizeApostrophes(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val step = Character.charCount(cp)
            if (isApostropheCodePoint(cp)) {
                sb.append('\'')
            } else {
                sb.appendCodePoint(cp)
            }
            i += step
        }
        return sb.toString()
    }

    fun stripStressMarks(input: String): String {
        if (input.indexOf(COMBINING_ACUTE) < 0) return input
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch != COMBINING_ACUTE) sb.append(ch)
        }
        return sb.toString()
    }

    /**
     * Normalizes a single word or short phrase for dictionary/glossary matching:
     * composes canonically equivalent Unicode (NFC), normalizes apostrophes, strips combining
     * acute stress marks, trims surrounding punctuation, collapses whitespace, and lowercases with
     * Locale.ROOT (keeping ґ/г, і/и, ї/і, є/е and lexical diacritics distinct).
     */
    private fun trimOuterCodePoints(input: String): String {
        if (input.isEmpty()) return ""
        var start = 0
        var end = input.length
        // R834 + S197: Trim the full outer run of non-letter/non-digit punctuation, apostrophes,
        // and hyphens using full Unicode code points (preserving supplementary-plane letters like 𠮷
        // and trailing combining/spacing marks like Devanagari vowel signs and combining acute).
        while (start < end) {
            val cp = input.codePointAt(start)
            val isTrim = !Character.isLetterOrDigit(cp) || cp == '\''.code || cp == '-'.code
            if (!isTrim) break
            start += Character.charCount(cp)
        }
        while (end > start) {
            val cp = input.codePointBefore(end)
            val isTrim = (!Character.isLetterOrDigit(cp) && !isWordMarkCodePoint(cp)) ||
                cp == '\''.code || cp == '-'.code
            if (!isTrim) break
            end -= Character.charCount(cp)
        }
        return if (start >= end) "" else input.substring(start, end)
    }

    private fun lowercaseWholePreservingDottedI(input: String): String {
        // R867: Use whole-string Locale.ROOT lowercasing so context-sensitive Unicode SpecialCasing
        // (e.g. Greek word-final Σ -> ς in ΦΩΣ -> φως, while internal ΣΩΜΑ -> σωμα) works cleanly,
        // while preserving dotted-I (U+0130 -> 'i' without combining dot above).
        val noDottedI = if (input.indexOf('\u0130') >= 0) input.replace("\u0130", "i") else input
        return noDottedI.lowercase(Locale.ROOT)
    }

    fun normalizeForLookup(raw: String): String {
        val precomposed = Normalizer.normalize(normalizeApostrophes(raw), Normalizer.Form.NFC)
        val unstressed = Normalizer.normalize(stripStressMarks(precomposed), Normalizer.Form.NFC)
        val cleaned = trimOuterCodePoints(unstressed)
        if (cleaned.isEmpty()) return ""
        val sb = StringBuilder(cleaned.length)
        var prevSpace = false
        var i = 0
        while (i < cleaned.length) {
            val cp = cleaned.codePointAt(i)
            val step = Character.charCount(cp)
            if (Character.isWhitespace(cp)) {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                prevSpace = false
                sb.appendCodePoint(cp)
            }
            i += step
        }
        return lowercaseWholePreservingDottedI(sb.toString().trim())
    }

    /**
     * Normalizes a word for stressed homograph comparison and cache keying: composes canonically
     * equivalent Unicode (NFC), normalizes apostrophes, trims outer punctuation while keeping
     * combining acute stress marks (`\u0301`) and trailing word-attached vowel signs, and lowercases
     * with Locale.ROOT.
     */
    fun normalizeForStressedComparison(raw: String): String {
        val nfc = Normalizer.normalize(normalizeApostrophes(raw.trim()), Normalizer.Form.NFC)
        val cleaned = trimOuterCodePoints(nfc)
        return lowercaseWholePreservingDottedI(cleaned)
    }

    fun hasCyrillic(text: String): Boolean =
        text.any { ch -> ch in '\u0400'..'\u04FF' }

    fun hasLatin(text: String): Boolean =
        text.any { ch -> (ch in 'a'..'z') || (ch in 'A'..'Z') }

    fun detectLanguage(text: String): String = when {
        hasCyrillic(text) -> "uk"
        hasLatin(text) -> "en"
        else -> "uk"
    }

    /**
     * Extracts clickable/selectable words from a paragraph, keeping embedded apostrophes,
     * combining stress marks, and intra-word hyphens intact.
     */
    fun extractWords(text: String, maxWords: Int = 64): List<ExtractedWord> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<ExtractedWord>()
        var i = 0
        val n = text.length
        while (i < n && out.size < maxWords) {
            while (i < n) {
                val cp = text.codePointAt(i)
                if (Character.isLetter(cp)) break
                i += Character.charCount(cp)
            }
            if (i >= n) break
            val start = i
            i += Character.charCount(text.codePointAt(i))
            while (i < n) {
                val step = wordBodyStep(text, i)
                if (step <= 0) break
                i += step
            }
            var end = i
            while (end > start) {
                val cp = text.codePointBefore(end)
                if (Character.isLetterOrDigit(cp) || isWordMarkCodePoint(cp)) break
                end -= Character.charCount(cp)
            }
            if (end > start) {
                val raw = text.substring(start, end)
                var hasLetter = false
                var j = 0
                while (j < raw.length) {
                    val cp = raw.codePointAt(j)
                    if (Character.isLetter(cp)) {
                        hasLetter = true
                        break
                    }
                    j += Character.charCount(cp)
                }
                if (hasLetter) {
                    out.add(ExtractedWord(raw, start, end))
                }
            }
        }
        return out
    }

    private fun isWordMarkCodePoint(cp: Int): Boolean {
        val type = Character.getType(cp)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
    }

    private fun wordBodyStep(text: String, idx: Int): Int {
        val cp = text.codePointAt(idx)
        val step = Character.charCount(cp)
        if (Character.isLetterOrDigit(cp) || isWordMarkCodePoint(cp)) return step
        // R833: Share apostrophe predicate (including U+2018 ‘ and U+201B ‛) for internal joins only.
        if (isApostropheCodePoint(cp) || cp == '-'.code) {
            val next = idx + step
            if (next < text.length && Character.isLetter(text.codePointAt(next))) {
                return step
            }
        }
        return 0
    }

    /**
     * Generates ordered lemma candidates for an inflected Ukrainian or English surface form.
     * Supports ambiguous forms (e.g., `коси` -> `коса`, `косити`; `води` -> `вода`, `водити`;
     * `книжок` -> `книжка`; `столом` -> `стіл`; `м'ячем` -> `м'яч`).
     */
    fun candidateLemmas(rawSurface: String, sourceLang: String = "auto"): List<LemmaCandidate> {
        val norm = normalizeForLookup(rawSurface)
        if (norm.isEmpty()) return emptyList()

        val seen = LinkedHashMap<String, LemmaCandidate>()
        val wasModified = rawSurface.trim().lowercase(Locale.ROOT) != norm
        // R597: Seed the non-empty exact/normalized query (including one-letter headwords such as
        // Я, і, I, a) before applying the >=2 char stem floor to generated inflection candidates.
        seen[norm] = LemmaCandidate(norm, if (wasModified) MatchKind.NORMALIZED else MatchKind.EXACT, 0)

        fun add(lemma: String, kind: MatchKind, priority: Int) {
            val clean = lemma.trim()
            if (clean.length < 2) return
            val existing = seen[clean]
            if (existing == null || priority < existing.priority) {
                seen[clean] = LemmaCandidate(clean, kind, priority)
            }
        }

        // Multi-word phrase: also try normalizing each token if needed, but don't stem phrases aggressively
        if (' ' in norm) {
            return seen.values.sortedBy { it.priority }
        }

        val lang = sourceLang.trim().lowercase(Locale.ROOT)
        if (norm.length >= 2) {
            when {
                lang == "uk" && hasCyrillic(norm) -> generateUkrainianCandidates(norm, ::add)
                lang == "en" && hasLatin(norm) -> generateEnglishCandidates(norm, ::add)
                lang.isEmpty() || lang == "auto" -> {
                    if (hasCyrillic(norm)) generateUkrainianCandidates(norm, ::add)
                    else if (hasLatin(norm)) generateEnglishCandidates(norm, ::add)
                }
            }
        }

        return seen.values.sortedBy { it.priority }
    }

    private fun generateUkrainianCandidates(
        word: String,
        add: (String, MatchKind, Int) -> Unit,
    ) {
        // 1. Irregular / high-frequency stem-alternation Ukrainian paradigms
        val stemAlternations = mapOf(
            "стола" to "стіл", "столу" to "стіл", "столом" to "стіл", "столі" to "стіл", "столи" to "стіл", "столів" to "стіл",
            "ночі" to "ніч", "ніччю" to "ніч", "ночей" to "ніч", "ночам" to "ніч", "ночами" to "ніч",
            "коня" to "кінь", "коню" to "кінь", "конем" to "кінь", "коні" to "кінь", "коней" to "кінь",
            "слова" to "слово", "словом" to "слово", "слів" to "слово", "словах" to "слово", "словами" to "слово",
            "вікна" to "вікно", "вікон" to "вікно", "вікном" to "вікно", "вікні" to "вікно",
            "книжок" to "книжка", "книжці" to "книжка", "книжками" to "книжка", "книжках" to "книжка",
            "книги" to "книга", "книзі" to "книга", "книгою" to "книга", "книг" to "книга",
            "матері" to "мати", "матір" to "мати", "матір'ю" to "мати", "матерів" to "мати",
            "імені" to "ім'я", "іменем" to "ім'я", "імена" to "ім'я", "імен" to "ім'я",
            "сім'ї" to "сім'я", "сім'єю" to "сім'я", "сім'ю" to "сім'я", "сімей" to "сім'я",
            "м'яча" to "м'яч", "м'ячем" to "м'яч", "м'ячі" to "м'яч", "м'ячів" to "м'яч",
            "тіні" to "тінь", "тінню" to "тінь", "тіней" to "тінь", "тіням" to "тінь", "тінями" to "тінь",
            "дорозі" to "дорога", "дорогою" to "дорога", "доріг" to "дорога",
            "замки" to "замок", "замку" to "замок", "замком" to "замок", "замків" to "замок", "замках" to "замок",
            "літопису" to "літопис", "літописом" to "літопис", "літописі" to "літопис", "літописи" to "літопис",
            "подорожі" to "подорож", "подорожжю" to "подорож", "подорожей" to "подорож",
            "людини" to "людина", "людині" to "людина", "людиною" to "людина", "людей" to "людина", "люди" to "людина",
        )
        stemAlternations[word]?.let { add(it, MatchKind.STEM_ALTERNATION, 1) }

        // 2. Strip reflexive suffix -ся / -сь for verbs
        val baseVerb = when {
            word.endsWith("ся") && word.length > 4 -> word.dropLast(2)
            word.endsWith("сь") && word.length > 4 -> word.dropLast(2)
            else -> null
        }
        if (baseVerb != null) {
            add(baseVerb, MatchKind.INFLECTED, 5)
            generateUkrainianVerbInfinitives(baseVerb) { cand, prio ->
                add("${cand}ся", MatchKind.INFLECTED, prio)
                add(cand, MatchKind.INFLECTED, prio + 1)
            }
        }

        // 3. Noun declension suffixes (ordered longest first)
        val nounRules = listOf(
            // Instrumental / dative / locative plural & singular
            "ами" to listOf("а", "", "о"),
            "ями" to listOf("я", "ь", "е"),
            "ові" to listOf("", "о"),
            "еві" to listOf("", "ь", "е"),
            "єві" to listOf("й", "є"),
            "ою" to listOf("а"),
            "ею" to listOf("я"),
            "єю" to listOf("я"),
            "ам" to listOf("а", "", "о"),
            "ям" to listOf("я", "ь", "е"),
            "ах" to listOf("а", "", "о"),
            "ях" to listOf("я", "ь", "е"),
            "ом" to listOf("", "о"),
            "ем" to listOf("", "ь", "е"),
            "єм" to listOf("й", "є"),
            "ів" to listOf("", "ь", "о", "а"),
            "їв" to listOf("й", "я"),
            "ей" to listOf("ь", "я", ""),
            "ов" to listOf("", "о"),
            "и" to listOf("а", "", "ити"),
            "і" to listOf("а", "я", "", "ь", "о", "е"),
            "ї" to listOf("я", "й", "є"),
            "у" to listOf("а", "", "о"),
            "ю" to listOf("я", "", "ь", "й"),
            "а" to listOf("", "о"),
            "я" to listOf("ь", "е", ""),
            "е" to listOf("", "а"),
        )
        for ((suffix, replacements) in nounRules) {
            if (word.endsWith(suffix) && word.length - suffix.length >= 2) {
                val stem = word.dropLast(suffix.length)
                for ((idx, rep) in replacements.withIndex()) {
                    val candidate = stem + rep
                    if (candidate != word && candidate.length >= 2) {
                        add(candidate, MatchKind.INFLECTED, 10 + idx)
                    }
                    // Handle palatalization in dative/locative: ц -> к (книжці -> книжка), з -> г (дорозі -> дорога), с -> х
                    if (suffix == "і" && rep == "а" && stem.isNotEmpty()) {
                        val altLast = when (stem.last()) {
                            'ц' -> 'к'
                            'з' -> 'г'
                            'с' -> 'х'
                            else -> null
                        }
                        if (altLast != null) {
                            add(stem.dropLast(1) + altLast + "а", MatchKind.STEM_ALTERNATION, 8)
                        }
                    }
                }
            }
        }

        // 4. Adjective declension suffixes -> masculine nominative -ий / -ій
        val adjSuffixes = listOf(
            "ими", "іми", "ого", "ому", "ій", "ої", "им", "ім", "их", "іх", "ою", "ею", "а", "я", "е", "є", "у", "ю", "і"
        )
        for (suffix in adjSuffixes) {
            if (word.endsWith(suffix) && word.length - suffix.length >= 3) {
                val stem = word.dropLast(suffix.length)
                add(stem + "ий", MatchKind.INFLECTED, 20)
                add(stem + "ій", MatchKind.INFLECTED, 21)
            }
        }

        // 5. Verb conjugation suffixes -> infinitive -ти
        generateUkrainianVerbInfinitives(word) { cand, prio ->
            add(cand, MatchKind.INFLECTED, prio)
        }
    }

    private fun generateUkrainianVerbInfinitives(
        word: String,
        add: (String, Int) -> Unit,
    ) {
        val verbRules = listOf(
            "увати" to listOf("увати"),
            "ювати" to listOf("ювати"),
            "ають" to listOf("ати"),
            "яють" to listOf("яти"),
            "ують" to listOf("увати", "ути"),
            "юють" to listOf("ювати", "юти"),
            "аємо" to listOf("ати"),
            "яємо" to listOf("яти"),
            "аєте" to listOf("ати"),
            "яєте" to listOf("яти"),
            "аєш" to listOf("ати"),
            "яєш" to listOf("яти"),
            "ала" to listOf("ати"),
            "ало" to listOf("ати"),
            "али" to listOf("ати"),
            "ила" to listOf("ити"),
            "ило" to listOf("ити"),
            "или" to listOf("ити"),
            "іла" to listOf("іти"),
            "іло" to listOf("іти"),
            "іли" to listOf("іти"),
            "ав" to listOf("ати"),
            "яв" to listOf("яти"),
            "ив" to listOf("ити"),
            "ів" to listOf("іти"),
            "ає" to listOf("ати"),
            "яє" to listOf("яти"),
            "аю" to listOf("ати"),
            "яю" to listOf("яти"),
            "ить" to listOf("ити"),
            "ать" to listOf("ати", "ити"),
            "ять" to listOf("яти", "ити"),
            "уть" to listOf("ути", "ти"),
            "ють" to listOf("юти", "ти"),
            "иш" to listOf("ити"),
            "еш" to listOf("ти", "ати", "ити"),
            "имо" to listOf("ити"),
            "ите" to listOf("ити"),
            "емо" to listOf("ти", "ати"),
            "ете" to listOf("ти", "ати"),
            "и" to listOf("ити"),
            "у" to listOf("ити", "ати", "ти"),
            "ю" to listOf("ити", "яти", "ти"),
        )
        for ((suffix, reps) in verbRules) {
            if (word.endsWith(suffix) && word.length - suffix.length >= 2) {
                val stem = word.dropLast(suffix.length)
                for ((idx, rep) in reps.withIndex()) {
                    val cand = stem + rep
                    if (cand != word && cand.length >= 3) {
                        add(cand, 15 + idx)
                    }
                }
            }
        }
    }

    private fun generateEnglishCandidates(
        word: String,
        add: (String, MatchKind, Int) -> Unit,
    ) {
        if (word.endsWith("ies") && word.length > 4) add(word.dropLast(3) + "y", MatchKind.INFLECTED, 10)
        if (word.endsWith("ied") && word.length > 4) add(word.dropLast(3) + "y", MatchKind.INFLECTED, 10)
        if (word.endsWith("es") && word.length > 3) add(word.dropLast(2), MatchKind.INFLECTED, 11)
        if (word.endsWith("s") && word.length > 3 && !word.endsWith("ss")) add(word.dropLast(1), MatchKind.INFLECTED, 10)
        fun isEnVowel(c: Char): Boolean = c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u'
        fun isEnConsonant(c: Char): Boolean = c in 'a'..'z' && !isEnVowel(c)
        fun isCvcSilentEStem(stem: String): Boolean {
            if (stem.length < 3) return false
            val c1 = stem[stem.length - 1]
            val v = stem[stem.length - 2]
            val c0 = stem[stem.length - 3]
            return isEnConsonant(c1) && c1 != 'w' && c1 != 'x' && c1 != 'y' &&
                isEnVowel(v) && isEnConsonant(c0)
        }
        fun isDoubledConsonantStem(stem: String): Boolean {
            if (stem.length < 3) return false
            val c1 = stem[stem.length - 1]
            return c1 == stem[stem.length - 2] && isEnConsonant(c1)
        }
        if (word.endsWith("ed") && word.length > 4) {
            val stem = word.dropLast(2)
            if (isCvcSilentEStem(stem)) {
                add(stem + "e", MatchKind.INFLECTED, 11)
                add(stem, MatchKind.INFLECTED, 12)
            } else {
                add(stem, MatchKind.INFLECTED, 11)
                if (isDoubledConsonantStem(stem)) {
                    add(stem.dropLast(1), MatchKind.INFLECTED, 12)
                }
                add(word.dropLast(1), MatchKind.INFLECTED, 13)
            }
        }
        if (word.endsWith("ing") && word.length > 5) {
            val stem = word.dropLast(3)
            if (isCvcSilentEStem(stem)) {
                add(stem + "e", MatchKind.INFLECTED, 11)
                add(stem, MatchKind.INFLECTED, 12)
            } else {
                add(stem, MatchKind.INFLECTED, 11)
                if (isDoubledConsonantStem(stem)) {
                    add(stem.dropLast(1), MatchKind.INFLECTED, 12)
                }
                add(stem + "e", MatchKind.INFLECTED, 13)
            }
        }
    }
}
