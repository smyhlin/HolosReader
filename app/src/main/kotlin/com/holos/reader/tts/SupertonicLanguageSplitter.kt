package com.holos.reader.tts

import com.holos.reader.epub.InlineLanguageSpan
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.tts.SupertonicOnnx

/**
 * Extendable multilingual span router for Supertonic 3 (#200, #223).
 *
 * Precedence for language resolution:
 * 1. Explicit inline `xml:lang`/`lang` spans ([InlineLanguageSpan], innermost wins on nesting)
 * 2. Block/chapter inherited `xml:lang`/`lang` (`blockLang`)
 * 3. Publication OPF `dc:language` (`bookLang`)
 * 4. Optional heuristic English code-switch detection when [englishPronunciationEnabled] is active
 *    (kept strictly separate from author-supplied language tags)
 * 5. Default fallback `"uk"`
 */
object SupertonicLanguageSplitter {

    data class LanguageSpan(
        val text: String,
        val lang: String,
    )

    enum class LanguageOrigin {
        INLINE_MARKUP,
        BLOCK_MARKUP,
        BOOK_METADATA,
        HEURISTIC_DETECTION,
        DEFAULT_FALLBACK,
    }

    data class RoutedLanguageSpan(
        val text: String,
        val lang: String,
        val sourceStart: Int,
        val sourceEnd: Int,
        val origin: LanguageOrigin,
        val requestedLang: String? = null,
        val usedFallback: Boolean = false,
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

    fun resolveEffectiveBaseLang(
        blockLang: String? = null,
        bookLang: String? = null,
        fallback: String = "uk",
    ): String {
        val bookResolved = resolveSupportedSupertonicLang(bookLang, fallback = fallback)
        return resolveSupportedSupertonicLang(blockLang, fallback = bookResolved)
    }

    /**
     * Splits [text] into ordered [RoutedLanguageSpan] runs preserving visible order, exact source
     * character offsets in [text], and explicit separation between author-supplied markup/metadata
     * and heuristic language detection.
     */
    fun splitWithMarkupDetailed(
        text: String,
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        englishPronunciationEnabled: Boolean = false,
    ): List<RoutedLanguageSpan> {
        if (text.isBlank()) return emptyList()

        val blockPrimary = normalizePrimaryLang(blockLang)
        val bookPrimary = normalizePrimaryLang(bookLang)
        val bookResolved = resolveSupportedSupertonicLang(bookLang, fallback = "uk")
        val effectiveBaseLang = resolveSupportedSupertonicLang(blockLang, fallback = bookResolved)
        val baseOrigin = when {
            blockPrimary != null -> LanguageOrigin.BLOCK_MARKUP
            bookPrimary != null -> LanguageOrigin.BOOK_METADATA
            else -> LanguageOrigin.DEFAULT_FALLBACK
        }
        val baseRequested = blockPrimary ?: bookPrimary
        val baseUsedFallback = baseRequested != null && baseRequested !in SupertonicOnnx.AVAILABLE_LANGS

        // Only run heuristic English detection on unmarked regions when the effective language is
        // Ukrainian and not an unsupported non-Ukrainian author tag that fell back to "uk".
        val allowHeuristicOnUnmarked = englishPronunciationEnabled &&
            effectiveBaseLang == "uk" &&
            !baseUsedFallback &&
            (blockPrimary == null || blockPrimary == "uk")

        val validInline = inlineLangSpans.mapNotNull { sp ->
            val primary = normalizePrimaryLang(sp.lang) ?: return@mapNotNull null
            val s = sp.start.coerceIn(0, text.length)
            val e = sp.end.coerceIn(s, text.length)
            if (e > s) Triple(s, e, primary) else null
        }

        // Resolve innermost inline span per character index (narrowest span wins; later span breaks ties).
        val charInlineIdx = IntArray(text.length) { -1 }
        if (validInline.isNotEmpty()) {
            for (i in 0 until text.length) {
                var bestIdx = -1
                var bestLen = Int.MAX_VALUE
                for (idx in validInline.indices) {
                    val (s, e, _) = validInline[idx]
                    if (i in s until e) {
                        val len = e - s
                        if (len <= bestLen) {
                            bestLen = len
                            bestIdx = idx
                        }
                    }
                }
                charInlineIdx[i] = bestIdx
            }
        }

        val out = ArrayList<RoutedLanguageSpan>(validInline.size * 2 + 2)

        fun appendSpan(candidate: RoutedLanguageSpan) {
            if (candidate.text.isBlank()) return
            val prev = out.lastOrNull()
            if (
                prev != null &&
                prev.lang == candidate.lang &&
                prev.origin == candidate.origin &&
                prev.requestedLang == candidate.requestedLang &&
                prev.usedFallback == candidate.usedFallback &&
                prev.sourceEnd <= candidate.sourceStart
            ) {
                val mergedText = text.substring(prev.sourceStart, candidate.sourceEnd).trim()
                if (mergedText.isNotEmpty()) {
                    out[out.lastIndex] = prev.copy(
                        text = mergedText,
                        sourceEnd = candidate.sourceEnd,
                    )
                    return
                }
            }
            out.add(candidate)
        }

        fun emitTrimmedRegion(start: Int, end: Int, explicitLangPrimary: String?) {
            var s = start
            var e = end
            while (s < e && text[s].isWhitespace()) s++
            while (e > s && text[e - 1].isWhitespace()) e--
            if (e <= s) return

            if (explicitLangPrimary != null) {
                val resolved = resolveSupportedSupertonicLang(explicitLangPrimary, fallback = effectiveBaseLang)
                val usedFallback = explicitLangPrimary !in SupertonicOnnx.AVAILABLE_LANGS
                appendSpan(
                    RoutedLanguageSpan(
                        text = text.substring(s, e),
                        lang = resolved,
                        sourceStart = s,
                        sourceEnd = e,
                        origin = LanguageOrigin.INLINE_MARKUP,
                        requestedLang = explicitLangPrimary,
                        usedFallback = usedFallback,
                    )
                )
            } else if (allowHeuristicOnUnmarked) {
                for (hSpan in splitDetailed(text, s, e, baseOrigin, baseRequested)) {
                    appendSpan(hSpan)
                }
            } else {
                appendSpan(
                    RoutedLanguageSpan(
                        text = text.substring(s, e),
                        lang = effectiveBaseLang,
                        sourceStart = s,
                        sourceEnd = e,
                        origin = baseOrigin,
                        requestedLang = baseRequested,
                        usedFallback = baseUsedFallback,
                    )
                )
            }
        }

        var pos = 0
        while (pos < text.length) {
            val inlineIdx = charInlineIdx[pos]
            var next = pos + 1
            while (next < text.length && charInlineIdx[next] == inlineIdx) {
                next++
            }
            val explicitPrimary = if (inlineIdx >= 0) validInline[inlineIdx].third else null
            emitTrimmedRegion(pos, next, explicitPrimary)
            pos = next
        }
        return out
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
        val detailed = splitWithMarkupDetailed(
            text = text,
            blockLang = blockLang,
            inlineLangSpans = inlineLangSpans,
            bookLang = bookLang,
            englishPronunciationEnabled = englishPronunciationEnabled,
        )
        val out = ArrayList<LanguageSpan>(detailed.size)
        for (sp in detailed) {
            val prev = out.lastOrNull()
            if (prev != null && prev.lang == sp.lang) {
                out[out.lastIndex] = prev.copy(text = "${prev.text} ${sp.text}")
            } else {
                out.add(LanguageSpan(sp.text, sp.lang))
            }
        }
        return out
    }

    private val LATIN_WORD_RE = Regex("[A-Za-z][A-Za-z0-9'’-]*")
    private val CYRILLIC_CHAR_RE = Regex("[\\p{IsCyrillic}]")
    private val NON_WHITESPACE_RE = Regex("\\S+")
    private val ROMAN_NUMERALS = setOf(
        "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X",
        "XI", "XII", "XIII", "XIV", "XV", "XX",
    )

    internal fun prepareParagraph(text: String): String =
        if (CYRILLIC_CHAR_RE.containsMatchIn(text)) UkrainianTextNormalizer.normalizeCalendarPhrases(text) else text

    private fun splitDetailed(
        fullText: String,
        regionStart: Int,
        regionEnd: Int,
        baseOrigin: LanguageOrigin,
        baseRequested: String?,
    ): List<RoutedLanguageSpan> {
        val region = fullText.substring(regionStart, regionEnd)
        val matches = NON_WHITESPACE_RE.findAll(region).toList()
        if (matches.isEmpty()) return emptyList()

        val out = ArrayList<RoutedLanguageSpan>()
        var currentLang = classifyToken(matches.first().value)
        var runStart = regionStart + matches.first().range.first
        var runEnd = regionStart + matches.first().range.last + 1

        fun flushRun() {
            val resolvedLang = if (currentLang == "neutral") "uk" else currentLang
            val origin = if (resolvedLang == "en") LanguageOrigin.HEURISTIC_DETECTION else baseOrigin
            val requested = if (resolvedLang == "en") null else baseRequested
            val piece = fullText.substring(runStart, runEnd).trim()
            if (piece.isNotEmpty()) {
                out.add(
                    RoutedLanguageSpan(
                        text = piece,
                        lang = resolvedLang,
                        sourceStart = runStart,
                        sourceEnd = runEnd,
                        origin = origin,
                        requestedLang = requested,
                        usedFallback = false,
                    )
                )
            }
        }

        for (k in 1 until matches.size) {
            val m = matches[k]
            val lang = classifyToken(m.value)
            val effectiveLang = if (lang == "neutral") currentLang else lang
            val tokStart = regionStart + m.range.first
            val tokEnd = regionStart + m.range.last + 1
            if (effectiveLang == currentLang) {
                runEnd = tokEnd
            } else {
                flushRun()
                currentLang = effectiveLang
                runStart = tokStart
                runEnd = tokEnd
            }
        }
        flushRun()
        return out
    }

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
