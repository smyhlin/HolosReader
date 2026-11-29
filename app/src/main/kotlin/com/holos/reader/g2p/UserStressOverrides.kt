package com.holos.reader.g2p

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * User-editable pronunciation & stress overrides (`stress_user.txt`), ideal for light novel /
 * fantasy character names, skills, and homographs.
 *
 * Thread-safe via atomic immutable snapshot swaps (`@Volatile`).
 * Supports:
 * - `ка+ва`             -> marks stress on the vowel before `+` (or after `+` if placed before a vowel)
 * - `Сюань=Сюа+нь`      -> replaces whole word with custom stressed spelling
 * - `Сяо Янь=Ся+о Янь`  -> multi-word phrase override applied before word tokenization
 * - `# comment`         -> ignored
 */
class UserStressOverrides {

    internal class Snapshot(
        private val words: Map<String, String>,
        private val phrases: List<Pair<Regex, String>>,
        val rawText: String,
    ) {
        fun lookup(wordLower: String): String? = words[normalizeKey(wordLower)]
        fun applyPhraseOverrides(text: String): String = phrases.fold(text) { current, (re, replacement) ->
            re.replace(current, Regex.escapeReplacement(replacement))
        }
        /** Isolated trace of the same ordered substitutions as applyPhraseOverrides. */
        internal fun tracePhraseOverrides(text: String): Pair<String, List<IntRange>> {
            var current = text
            var protected = emptyList<IntRange>()
            for ((pattern, replacement) in phrases) {
                val next = StringBuilder(current.length)
                val nextProtected = mutableListOf<IntRange>()
                fun copy(start: Int, end: Int) {
                    val offset = next.length - start
                    next.append(current, start, end)
                    for (span in protected) {
                        val left = maxOf(start, span.first)
                        val right = minOf(end, span.last + 1)
                        if (left < right) nextProtected += (left + offset) until (right + offset)
                    }
                }
                var cursor = 0
                for (match in pattern.findAll(current)) {
                    copy(cursor, match.range.first)
                    val start = next.length
                    next.append(replacement)
                    nextProtected += start until next.length
                    cursor = match.range.last + 1
                }
                copy(cursor, current.length)
                current = next.toString()
                protected = nextProtected
            }
            return current to protected
        }

        fun size(): Int = words.size + phrases.size

        /** Local only, based on effective rules, not comments, path, timestamps or secrets. */
        val revision: String? by lazy {
            if (size() == 0) null else {
                val digest = MessageDigest.getInstance("SHA-256")
                fun add(value: String) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                    digest.update(bytes)
                }
                add("reader-custom-pronunciation-v1")
                add("word")
                add(words.size.toString())
                for ((key, replacement) in words.toSortedMap()) { add(key); add(replacement) }
                add("phrase")
                add(phrases.size.toString())
                for ((pattern, replacement) in phrases) { add(pattern.pattern); add(replacement) }
                digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
        }
    }

    @Volatile
    internal var snapshot = Snapshot(emptyMap(), emptyList(), DEFAULT_TEMPLATE)
        private set

    internal fun frozenCopy(from: Snapshot = snapshot): UserStressOverrides =
        UserStressOverrides().also { it.snapshot = from }

    fun loadFromFile(file: File) {
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText(DEFAULT_TEMPLATE, Charsets.UTF_8)
        }
        loadFromText(file.readText(Charsets.UTF_8))
    }

    fun loadFromText(text: String) {
        val nextWords = LinkedHashMap<String, String>()
        val nextPhrases = ArrayList<Pair<Regex, String>>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if ('=' in line) {
                val (keyRaw, valRaw) = line.split('=', limit = 2)
                val key = normalizeKey(keyRaw.trim())
                val replacement = convertPlusToAcute(valRaw.trim())
                if (key.isNotEmpty() && replacement.isNotEmpty()) {
                    if (key.any { it.isWhitespace() }) {
                        val pattern = Regex("(?iu)(?<![\\p{L}])" + Regex.escape(key) + "(?![\\p{L}])")
                        nextPhrases.add(pattern to replacement)
                    } else {
                        nextWords[key] = replacement
                    }
                }
            } else if ('+' in line) {
                val stressed = convertPlusToAcute(line)
                val base = normalizeKey(line.replace("+", ""))
                if (base.isNotEmpty()) {
                    nextWords[base] = stressed
                }
            }
        }
        // Longer phrases first so specific multi-word rules win over shorter substrings
        nextPhrases.sortByDescending { it.first.pattern.length }
        snapshot = Snapshot(nextWords.toMap(), nextPhrases.toList(), text)
    }

    fun getRawText(): String = snapshot.rawText

    fun lookup(wordLower: String): String? = snapshot.lookup(wordLower)

    fun applyPhraseOverrides(text: String): String = snapshot.applyPhraseOverrides(text)

    fun size(): Int = snapshot.size()

    companion object {
        private const val ACUTE = '\u0301'
        private const val VOWELS = "аеєиіїоуюяАЕЄИІЇОУЮЯ"
        private val RE_APOS = Regex("[’`ʼ]")

        private fun normalizeKey(raw: String): String =
            RE_APOS.replace(raw.lowercase(), "'")

        val DEFAULT_TEMPLATE = """
            # Словник власних наголосів та вимови HolosReader
            # Формат 1 (наголос через + після голосної): ка+ва -> ка́ва
            # Формат 2 (повна заміна слова або фрази): Сяо Янь=Ся+о Янь
            # Приклади (розкоментуйте, прибравши #):
            # за+мок
            # рано+бе
            # ісека+й
        """.trimIndent() + "\n"

        /**
         * Converts `+` stress notation into Unicode acute U+0301.
         * Supports both `ка+ва` (after vowel) and `к+ава` (before vowel, moved to next vowel).
         */
        fun convertPlusToAcute(input: String): String {
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                val ch = input[i]
                if (ch == '+') {
                    if (sb.isNotEmpty() && sb[sb.length - 1] in VOWELS) {
                        sb.append(ACUTE)
                    } else if (i + 1 < input.length && input[i + 1] in VOWELS) {
                        sb.append(input[i + 1]).append(ACUTE)
                        i++
                    }
                } else {
                    sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }
    }
}
