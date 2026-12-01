package com.holos.reader.tts

import com.holos.reader.epub.InlineLanguageSpan
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.tts.SupertonicOnnx

/**
 * Extendable multilingual span router for Supertonic 3 (#200, #223).
 *
 * Precedence for language resolution:
 * 1. Explicit inline `xml:lang`/`lang` spans ([InlineLanguageSpan])
 * 2. Block/chapter inherited `xml:lang`/`lang` (`blockLang`)
 * 3. Publication OPF `dc:language` (`bookLang`)
 * 4. Optional heuristic English code-switch detection when [englishPronunciationEnabled] is active
 * 5. Default fallback `"uk"`
 */
object SupertonicLanguageSplitter {

    data class LanguageSpan(
        val text: String,
        val lang: String,
    )

    fun normalizePrimaryLang(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.replace('_', '-')?.takeIf { it.isNotEmpty() } ?: return null
        val primary = cleaned.substringBefore('-').trim()
        return primary.takeIf { it.isNotEmpty() }
    }

    fun resolveSupportedSupertonicLang(raw: String?, fallback: String = "uk"): String {
        val primary = normalizePrimaryLang(raw) ?: return fallback
        return if (primary in SupertonicOnnx.AVAILABLE_LANGS) primary else fallback
    }

    /**
     * Splits [text] into ordered `(text, lang)` spans honoring explicit XHTML inline `xml:lang`/`lang`
     * spans, block/chapter inherited `blockLang`, and OPF `bookLang` before falling back to heuristic
     * English splitting on unmarked Ukrainian runs.
     */
    fun splitWithMarkup(
        text: String,
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        englishPronunciationEnabled: Boolean = false,
    ): List<LanguageSpan> {
        if (text.isBlank()) return emptyList()
        val effectiveBaseLang = resolveSupportedSupertonicLang(blockLang ?: bookLang, fallback = "uk")

        val validInline = inlineLangSpans
            .filter { !it.lang.isNullOrBlank() && it.end > it.start && it.start < text.length && it.end > 0 }
            .sortedBy { it.start }

        if (validInline.isEmpty()) {
            return if (effectiveBaseLang == "uk") {
                split(text, englishPronunciationEnabled)
            } else {
                listOf(LanguageSpan(text.trim(), effectiveBaseLang))
            }
        }

        val out = ArrayList<LanguageSpan>(validInline.size * 2 + 1)
        var cursor = 0

        fun emitRegion(segment: String, explicitLang: String?) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) return
            val spans = if (explicitLang != null) {
                listOf(LanguageSpan(trimmed, resolveSupportedSupertonicLang(explicitLang, fallback = effectiveBaseLang)))
            } else if (effectiveBaseLang == "uk") {
                split(trimmed, englishPronunciationEnabled)
            } else {
                listOf(LanguageSpan(trimmed, effectiveBaseLang))
            }
            for (sp in spans) {
                val prev = out.lastOrNull()
                if (prev != null && prev.lang == sp.lang) {
                    out[out.lastIndex] = prev.copy(text = "${prev.text} ${sp.text}")
                } else {
                    out.add(sp)
                }
            }
        }

        for (span in validInline) {
            val s = span.start.coerceIn(0, text.length)
            val e = span.end.coerceIn(s, text.length)
            if (e <= cursor) continue
            val effStart = maxOf(s, cursor)
            if (effStart > cursor) {
                emitRegion(text.substring(cursor, effStart), explicitLang = null)
            }
            emitRegion(text.substring(effStart, e), explicitLang = span.lang)
            cursor = e
        }
        if (cursor < text.length) {
            emitRegion(text.substring(cursor), explicitLang = null)
        }
        return out
    }

    private val LATIN_WORD_RE = Regex("[A-Za-z][A-Za-z0-9'’-]*")
    private val CYRILLIC_CHAR_RE = Regex("[\\p{IsCyrillic}]")
    private val ROMAN_NUMERALS = setOf(
        "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X",
        "XI", "XII", "XIII", "XIV", "XV", "XX",
    )

    internal fun prepareParagraph(text: String): String =
        if (CYRILLIC_CHAR_RE.containsMatchIn(text)) UkrainianTextNormalizer.normalizeCalendarPhrases(text) else text

    fun split(text: String, englishPronunciationEnabled: Boolean): List<LanguageSpan> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (!englishPronunciationEnabled) {
            return listOf(LanguageSpan(clean, "uk"))
        }

        val tokens = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        val classified = tokens.map { tok -> tok to classifyToken(tok) }

        val merged = ArrayList<LanguageSpan>()
        var currentLang = classified.first().second
        val buf = StringBuilder()

        for ((tok, lang) in classified) {
            val effectiveLang = if (lang == "neutral") currentLang else lang
            if (buf.isEmpty()) {
                currentLang = effectiveLang
                buf.append(tok)
            } else if (effectiveLang == currentLang) {
                buf.append(' ').append(tok)
            } else {
                val piece = buf.toString().trim()
                if (piece.isNotEmpty()) merged.add(LanguageSpan(piece, currentLang))
                buf.clear()
                currentLang = effectiveLang
                buf.append(tok)
            }
        }
        val tail = buf.toString().trim()
        if (tail.isNotEmpty()) merged.add(LanguageSpan(tail, currentLang))

        return merged.map { span ->
            if (span.lang == "neutral") span.copy(lang = "uk") else span
        }
    }

    private fun classifyToken(token: String): String {
        val stripped = token.trim { !it.isLetterOrDigit() }
        if (stripped.isEmpty()) return "neutral"
        if (CYRILLIC_CHAR_RE.containsMatchIn(stripped)) return "uk"
        if (stripped in ROMAN_NUMERALS) return "uk"
        if (LATIN_WORD_RE.matches(stripped) && stripped.any { it in 'A'..'Z' || it in 'a'..'z' }) {
            if (stripped.length == 1 && stripped != "a" && stripped != "A") return "uk"
            return "en"
        }
        return "neutral"
    }
}
