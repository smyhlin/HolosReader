package com.holos.reader.epub

/**
 * Versioned, revision-safe internal publication locator contract (#187).
 *
 * Offset unit is explicitly [OffsetUnit.UTF16_CODE_UNIT] (matching Kotlin/Android String indices),
 * clamped so boundaries never split UTF-16 surrogate pairs or Unicode combining marks.
 * Original integer block IDs are preserved as-is so offline WAV/.idx artifacts are never rewritten.
 */
enum class OffsetUnit(val wireName: String) {
    UTF16_CODE_UNIT("utf16_code_unit");

    companion object {
        fun fromWire(value: String?): OffsetUnit =
            entries.firstOrNull { it.wireName == value } ?: UTF16_CODE_UNIT
    }
}

data class PublicationLocator(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val publicationId: String,
    val contentSha256: String? = null,
    val spineIndex: Int,
    val spineHref: String,
    val hrefOccurrence: Int = 0,
    val blockIndex: Int,
    val anchorId: String? = null,
    val offsetUnit: OffsetUnit = OffsetUnit.UTF16_CODE_UNIT,
    val startOffset: Int = 0,
    val endOffset: Int = 0,
    val quote: String = "",
    val prefixContext: String = "",
    val suffixContext: String = "",
    val hasExplicitOccurrence: Boolean = true,
) {
    fun toJson(): String = buildString(256) {
        append('{')
        append("\"v\":").append(schemaVersion)
        append(",\"pub\":").append(jsonStr(publicationId))
        if (contentSha256 != null) append(",\"sha\":").append(jsonStr(contentSha256))
        append(",\"si\":").append(spineIndex)
        append(",\"href\":").append(jsonStr(spineHref))
        append(",\"occ\":").append(hrefOccurrence)
        append(",\"bi\":").append(blockIndex)
        if (anchorId != null) append(",\"frag\":").append(jsonStr(anchorId))
        append(",\"unit\":").append(jsonStr(offsetUnit.wireName))
        append(",\"s\":").append(startOffset)
        append(",\"e\":").append(endOffset)
        if (quote.isNotEmpty()) append(",\"q\":").append(jsonStr(quote))
        if (prefixContext.isNotEmpty()) append(",\"pre\":").append(jsonStr(prefixContext))
        if (suffixContext.isNotEmpty()) append(",\"suf\":").append(jsonStr(suffixContext))
        append('}')
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val CONTEXT_WINDOW = 48

        fun fromJson(raw: String?): PublicationLocator? {
            if (raw.isNullOrBlank()) return null
            val fields = parseFlatJsonObject(raw) ?: return null
            val pub = fields["pub"] as? String ?: return null
            val href = fields["href"] as? String ?: return null
            val si = (fields["si"] as? Number)?.toInt() ?: return null
            val bi = (fields["bi"] as? Number)?.toInt() ?: return null
            val v = (fields["v"] as? Number)?.toInt() ?: CURRENT_SCHEMA_VERSION
            val hasOcc = fields.containsKey("occ")
            val occ = (fields["occ"] as? Number)?.toInt() ?: 0
            val s = (fields["s"] as? Number)?.toInt() ?: 0
            val e = (fields["e"] as? Number)?.toInt() ?: s
            return PublicationLocator(
                schemaVersion = v,
                publicationId = pub,
                contentSha256 = fields["sha"] as? String,
                spineIndex = si,
                spineHref = href,
                hrefOccurrence = occ,
                blockIndex = bi,
                anchorId = fields["frag"] as? String,
                offsetUnit = OffsetUnit.fromWire(fields["unit"] as? String),
                startOffset = s,
                endOffset = e,
                quote = (fields["q"] as? String).orEmpty(),
                prefixContext = (fields["pre"] as? String).orEmpty(),
                suffixContext = (fields["suf"] as? String).orEmpty(),
                hasExplicitOccurrence = hasOcc,
            )
        }

        private fun jsonStr(value: String): String = buildString(value.length + 2) {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }

        private fun parseFlatJsonObject(input: String): Map<String, Any>? {
            val s = input.trim()
            if (!s.startsWith('{') || !s.endsWith('}')) return null
            val out = LinkedHashMap<String, Any>()
            var i = 1
            val n = s.length - 1
            while (i < n) {
                while (i < n && (s[i].isWhitespace() || s[i] == ',')) i++
                if (i >= n) break
                if (s[i] != '"') return null
                val (key, nextAfterKey) = readJsonString(s, i) ?: return null
                i = nextAfterKey
                while (i < n && s[i].isWhitespace()) i++
                if (i >= n || s[i] != ':') return null
                i++
                while (i < n && s[i].isWhitespace()) i++
                if (i >= n) return null
                if (s[i] == '"') {
                    val (strVal, nextIdx) = readJsonString(s, i) ?: return null
                    out[key] = strVal
                    i = nextIdx
                } else {
                    val start = i
                    while (i < n && s[i] != ',' && !s[i].isWhitespace()) i++
                    val token = s.substring(start, i)
                    val num = token.toIntOrNull() ?: return null
                    out[key] = num
                }
            }
            return out
        }

        private fun readJsonString(s: String, startQuote: Int): Pair<String, Int>? {
            var i = startQuote + 1
            val sb = StringBuilder()
            while (i < s.length) {
                val ch = s[i++]
                when (ch) {
                    '"' -> return sb.toString() to i
                    '\\' -> {
                        if (i >= s.length) return null
                        when (val esc = s[i++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) return null
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }
    }
}

sealed class LocatorResolution {
    data class Exact(
        val spineIndex: Int,
        val blockIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
    ) : LocatorResolution()

    data class Relocated(
        val spineIndex: Int,
        val blockIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val reason: String,
    ) : LocatorResolution()

    data class Candidate(
        val spineIndex: Int,
        val blockIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val excerpt: String,
    )

    data class Ambiguous(
        val candidates: List<Candidate>,
    ) : LocatorResolution()

    data class Unresolved(
        val reason: String,
    ) : LocatorResolution()
}

object PublicationLocatorResolver {

    /**
     * Clamps [offset] into `[0, text.length]` without splitting a UTF-16 surrogate pair
     * or detaching a trailing Unicode combining mark from its base character.
     */
    fun clampToSafeUtf16Boundary(text: String, offset: Int, expandForward: Boolean = false): Int {
        var idx = offset.coerceIn(0, text.length)
        if (idx == 0 || idx == text.length) return idx
        if (Character.isLowSurrogate(text[idx])) {
            idx = if (expandForward) (idx + 1).coerceAtMost(text.length) else (idx - 1).coerceAtLeast(0)
        }
        while (idx in 1 until text.length && isCombiningMark(text, idx)) {
            idx = if (expandForward) {
                idx + Character.charCount(Character.codePointAt(text, idx))
            } else {
                val prev = Character.codePointBefore(text, idx)
                (idx - Character.charCount(prev)).coerceAtLeast(0)
            }
        }
        return idx.coerceIn(0, text.length)
    }

    private fun isCombiningMark(text: String, idx: Int): Boolean {
        val cp = Character.codePointAt(text, idx)
        val type = Character.getType(cp)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
    }

    fun capture(
        publicationId: String,
        contentSha256: String?,
        spine: List<SpineItem>,
        spineIndex: Int,
        blocks: List<ReaderBlock>,
        blockIndex: Int,
        startOffset: Int = 0,
        endOffset: Int = 0,
    ): PublicationLocator {
        val spineItem = spine.getOrNull(spineIndex)
        val href = spineItem?.href.orEmpty()
        val occurrence = if (href.isNotEmpty()) {
            spine.take(spineIndex).count { it.href == href }
        } else 0
        val block = blocks.firstOrNull { it.index == blockIndex } ?: blocks.getOrNull(blockIndex)
        val text = block?.text.orEmpty()
        val safeStart = clampToSafeUtf16Boundary(text, startOffset, expandForward = false)
        val safeEnd = clampToSafeUtf16Boundary(text, maxOf(safeStart, endOffset), expandForward = true)
        val quote = if (safeEnd > safeStart) text.substring(safeStart, safeEnd) else ""
        val preStart = clampToSafeUtf16Boundary(text, (safeStart - PublicationLocator.CONTEXT_WINDOW).coerceAtLeast(0), expandForward = false)
        val sufEnd = clampToSafeUtf16Boundary(text, (safeEnd + PublicationLocator.CONTEXT_WINDOW).coerceAtMost(text.length), expandForward = true)
        return PublicationLocator(
            publicationId = publicationId,
            contentSha256 = contentSha256,
            spineIndex = spineIndex,
            spineHref = href,
            hrefOccurrence = occurrence,
            blockIndex = block?.index ?: blockIndex,
            anchorId = block?.anchorId?.takeIf { it.isNotBlank() },
            offsetUnit = OffsetUnit.UTF16_CODE_UNIT,
            startOffset = safeStart,
            endOffset = safeEnd,
            quote = quote,
            prefixContext = if (safeStart > preStart) text.substring(preStart, safeStart) else "",
            suffixContext = if (sufEnd > safeEnd) text.substring(safeEnd, sufEnd) else "",
        )
    }

    fun resolve(
        locator: PublicationLocator,
        currentPublicationId: String,
        currentContentSha256: String?,
        spine: List<SpineItem>,
        chapterBlocksProvider: (Int) -> List<ReaderBlock>,
    ): LocatorResolution {
        val samePub = locator.publicationId == currentPublicationId ||
            (!locator.contentSha256.isNullOrBlank() && locator.contentSha256 == currentContentSha256)
        if (!samePub) return LocatorResolution.Unresolved("publication_mismatch")

        val exactSpine = spine.getOrNull(locator.spineIndex)?.takeIf {
            locator.spineHref.isEmpty() || (
                it.href == locator.spineHref && (
                    !locator.hasExplicitOccurrence ||
                        spine.take(locator.spineIndex).count { item -> item.href == locator.spineHref } == locator.hrefOccurrence
                    )
                )
        }
        val resolvedSpineIndex: Int
        val spineRelocated: Boolean
        if (exactSpine != null) {
            resolvedSpineIndex = locator.spineIndex
            spineRelocated = false
        } else {
            val matching = spine.withIndex().filter { it.value.href == locator.spineHref }
            val byOcc = matching.getOrNull(locator.hrefOccurrence)
            if (byOcc != null) {
                resolvedSpineIndex = byOcc.index
                spineRelocated = true
            } else {
                return LocatorResolution.Unresolved("spine_missing")
            }
        }

        val blocks = chapterBlocksProvider(resolvedSpineIndex)
        if (blocks.isEmpty()) return LocatorResolution.Unresolved("chapter_empty")

        val directBlock = blocks.firstOrNull { it.index == locator.blockIndex }
        if (directBlock != null) {
            val text = directBlock.text
            if (locator.quote.isEmpty()) {
                val s = clampToSafeUtf16Boundary(text, locator.startOffset, expandForward = false)
                val e = clampToSafeUtf16Boundary(text, maxOf(s, locator.endOffset), expandForward = true)
                return if (!spineRelocated) {
                    LocatorResolution.Exact(resolvedSpineIndex, directBlock.index, s, e)
                } else {
                    LocatorResolution.Relocated(resolvedSpineIndex, directBlock.index, s, e, "spine_shifted")
                }
            }
            if (locator.startOffset >= 0 && locator.endOffset <= text.length &&
                locator.endOffset > locator.startOffset &&
                text.substring(locator.startOffset, locator.endOffset) == locator.quote
            ) {
                val preOk = locator.prefixContext.isEmpty() ||
                    text.substring(0, locator.startOffset).endsWith(locator.prefixContext)
                val sufOk = locator.suffixContext.isEmpty() ||
                    text.substring(locator.endOffset).startsWith(locator.suffixContext)
                if (preOk && sufOk) {
                    return if (!spineRelocated) {
                        LocatorResolution.Exact(resolvedSpineIndex, directBlock.index, locator.startOffset, locator.endOffset)
                    } else {
                        LocatorResolution.Relocated(resolvedSpineIndex, directBlock.index, locator.startOffset, locator.endOffset, "spine_shifted")
                    }
                }
            }
        }

        if (!locator.anchorId.isNullOrBlank()) {
            val anchored = blocks.firstOrNull { it.anchorId == locator.anchorId }
            if (anchored != null) {
                if (locator.quote.isEmpty()) {
                    return LocatorResolution.Relocated(resolvedSpineIndex, anchored.index, 0, 0, "anchor_match")
                }
                val idx = anchored.text.indexOf(locator.quote)
                if (idx >= 0) {
                    return LocatorResolution.Relocated(
                        resolvedSpineIndex, anchored.index, idx, idx + locator.quote.length, "anchor_quote_match",
                    )
                }
            }
        }

        if (locator.quote.isEmpty()) {
            return LocatorResolution.Unresolved("block_missing_without_quote")
        }
        data class Hit(val block: ReaderBlock, val start: Int, val end: Int, val score: Int)
        val hits = ArrayList<Hit>()
        for (b in blocks) {
            var pos = b.text.indexOf(locator.quote)
            while (pos >= 0) {
                val end = pos + locator.quote.length
                val score = contextScore(b.text, pos, end, locator.prefixContext, locator.suffixContext)
                hits.add(Hit(b, pos, end, score))
                pos = b.text.indexOf(locator.quote, pos + 1)
            }
        }
        if (hits.isEmpty()) return LocatorResolution.Unresolved("quote_not_found")
        if (hits.size == 1) {
            val h = hits[0]
            return LocatorResolution.Relocated(resolvedSpineIndex, h.block.index, h.start, h.end, "unique_quote_match")
        }

        val bestScore = hits.maxOf { it.score }
        val topHits = hits.filter { it.score == bestScore }
        if (bestScore > 0 && topHits.size == 1) {
            val h = topHits[0]
            return LocatorResolution.Relocated(resolvedSpineIndex, h.block.index, h.start, h.end, "context_disambiguated")
        }

        return LocatorResolution.Ambiguous(
            hits.map { h ->
                LocatorResolution.Candidate(
                    spineIndex = resolvedSpineIndex,
                    blockIndex = h.block.index,
                    startOffset = h.start,
                    endOffset = h.end,
                    excerpt = h.block.text.take(120),
                )
            },
        )
    }

    private fun contextScore(
        text: String,
        start: Int,
        end: Int,
        expectedPrefix: String,
        expectedSuffix: String,
    ): Int {
        var score = 0
        if (expectedPrefix.isNotEmpty()) {
            val actualPrefix = text.substring((start - expectedPrefix.length).coerceAtLeast(0), start)
            score += commonSuffixLength(actualPrefix, expectedPrefix)
        }
        if (expectedSuffix.isNotEmpty()) {
            val actualSuffix = text.substring(end, (end + expectedSuffix.length).coerceAtMost(text.length))
            score += commonPrefixLength(actualSuffix, expectedSuffix)
        }
        return score
    }

    private fun commonSuffixLength(a: String, b: String): Int {
        var i = 0
        val limit = minOf(a.length, b.length)
        while (i < limit && a[a.length - 1 - i] == b[b.length - 1 - i]) i++
        return i
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        var i = 0
        val limit = minOf(a.length, b.length)
        while (i < limit && a[i] == b[i]) i++
        return i
    }
}
