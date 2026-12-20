package com.holos.reader.epub

import java.util.Locale

/**
 * Search text normalization with exact UTF-16 source-offset back-mapping (#213).
 *
 * - Normalizes Unicode case and apostrophe variants (`’`, `ʼ`, `` ` ``, `ʹ` -> `'`).
 * - Optionally ignores combining acute stress marks (`\u0301`) while keeping distinct letters
 *   (`ґ`/`г`, `і`/`и`, `ї`/`і`, `є`/`е`) strictly distinct.
 * - Maps every match back to exact original UTF-16 `[start, end)` offsets in the source block.
 */
object BookSearchNormalizer {

    private const val COMBINING_ACUTE = '\u0301'
    private const val COMBINING_BREVE = '\u0306'
    private const val COMBINING_DIAERESIS = '\u0308'
    private const val SOFT_HYPHEN = '\u00AD'

    data class NormalizedText(
        val text: String,
        /** For each UTF-16 index i in [text], [sourceIndex][i] is its original UTF-16 index in raw. */
        val sourceIndex: IntArray,
        val rawLength: Int,
    )

    private fun composeUkrainianPair(base: Char, combining: Char): Char? = when {
        (base == 'і' || base == 'І') && combining == COMBINING_DIAERESIS -> 'ї'
        (base == 'и' || base == 'И') && combining == COMBINING_BREVE -> 'й'
        else -> null
    }

    fun normalizeWithMapping(raw: String, ignoreCombiningAcute: Boolean = true): NormalizedText {
        val sb = StringBuilder(raw.length)
        var map = IntArray((raw.length + 1).coerceAtLeast(8))
        var outLen = 0
        fun emit(ch: Char, srcIdx: Int) {
            if (outLen == map.size) map = map.copyOf(map.size * 2)
            sb.append(ch)
            map[outLen] = srcIdx
            outLen++
        }
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == SOFT_HYPHEN || (ignoreCombiningAcute && ch == COMBINING_ACUTE)) {
                i++
                continue
            }
            // Canonical composition for decomposed Ukrainian ї (і + U+0308) and й (и + U+0306) (#385)
            if (i + 1 < raw.length) {
                val composed = composeUkrainianPair(ch, raw[i + 1])
                if (composed != null) {
                    emit(composed, i)
                    i += 2
                    continue
                }
            }
            val normalizedChar = when (ch) {
                '\u2019', '\u02BC', '\u0060', '\u02B9', '\u02BD', '\u2018' -> '\''
                else -> ch
            }
            if (normalizedChar != '\u0130') {
                emit(normalizedChar.lowercaseChar(), i)
            } else {
                val lowered = normalizedChar.toString().lowercase(Locale.ROOT)
                for (k in 0 until lowered.length) {
                    emit(lowered[k], i)
                }
            }
            i++
        }
        return NormalizedText(
            text = sb.toString(),
            sourceIndex = map.copyOf(outLen),
            rawLength = raw.length,
        )
    }

    /** Fast allocation-light normalization for indexing when source offset mapping is not needed. */
    fun normalizeTextOnly(raw: String, ignoreCombiningAcute: Boolean = true): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == SOFT_HYPHEN || (ignoreCombiningAcute && ch == COMBINING_ACUTE)) {
                i++
                continue
            }
            if (i + 1 < raw.length) {
                val composed = composeUkrainianPair(ch, raw[i + 1])
                if (composed != null) {
                    sb.append(composed)
                    i += 2
                    continue
                }
            }
            val normalizedChar = when (ch) {
                '\u2019', '\u02BC', '\u0060', '\u02B9', '\u02BD', '\u2018' -> '\''
                else -> ch
            }
            if (normalizedChar != '\u0130') {
                sb.append(normalizedChar.lowercaseChar())
            } else {
                sb.append(normalizedChar.toString().lowercase(Locale.ROOT))
            }
            i++
        }
        return sb.toString()
    }

    fun normalizeQuery(query: String, ignoreCombiningAcute: Boolean = true): String =
        normalizeTextOnly(query.trim(), ignoreCombiningAcute)

    /**
     * Finds all non-overlapping matches of [query] inside [raw], returning exact original UTF-16
     * `[startOffset, endOffset)` ranges (inclusive of any trailing combining acute mark).
     */
    fun findAllMatches(
        raw: String,
        query: String,
        ignoreCombiningAcute: Boolean = true,
        maxMatches: Int = 32,
    ): List<IntRange> {
        val normQuery = normalizeQuery(query, ignoreCombiningAcute)
        if (normQuery.isEmpty() || raw.isEmpty()) return emptyList()
        val norm = normalizeWithMapping(raw, ignoreCombiningAcute)
        val hits = ArrayList<IntRange>()
        var pos = norm.text.indexOf(normQuery)
        while (pos >= 0 && hits.size < maxMatches) {
            val endNorm = pos + normQuery.length
            val rawStart = norm.sourceIndex[pos]
            var rawEnd = if (endNorm < norm.sourceIndex.size) {
                norm.sourceIndex[endNorm]
            } else {
                raw.length
            }
            // If the last matched character was followed by a skipped combining acute, include it
            while (rawEnd < raw.length && ignoreCombiningAcute && raw[rawEnd] == COMBINING_ACUTE) {
                rawEnd++
            }
            val safeStart = PublicationLocatorResolver.clampToSafeUtf16Boundary(raw, rawStart, expandForward = false)
            val safeEnd = PublicationLocatorResolver.clampToSafeUtf16Boundary(raw, maxOf(safeStart, rawEnd), expandForward = true)
            hits.add(safeStart until safeEnd)
            pos = norm.text.indexOf(normQuery, endNorm)
        }
        return hits
    }

    fun buildSnippet(raw: String, startOffset: Int, endOffset: Int, radius: Int = 48): String {
        val s = PublicationLocatorResolver.clampToSafeUtf16Boundary(raw, (startOffset - radius).coerceAtLeast(0), expandForward = false)
        val e = PublicationLocatorResolver.clampToSafeUtf16Boundary(raw, (endOffset + radius).coerceAtMost(raw.length), expandForward = true)
        val prefix = if (s > 0) "…" else ""
        val suffix = if (e < raw.length) "…" else ""
        return prefix + raw.substring(s, e).replace('\n', ' ').trim() + suffix
    }
}
