package com.holos.reader.epub

import com.holos.reader.util.BoundedJson
import java.math.BigDecimal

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
        if (hasExplicitOccurrence) append(",\"occ\":").append(hrefOccurrence)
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
            return try {
                val fields = BoundedJson(raw).read()
                fun integer(key: String, default: Int? = null): Int? =
                    if (key in fields) (fields[key] as? BigDecimal)?.intValueExact() else default
                val pub = fields["pub"] as? String ?: return null
                val href = fields["href"] as? String ?: return null
                val si = integer("si") ?: return null
                val bi = integer("bi") ?: return null
                val v = integer("v", CURRENT_SCHEMA_VERSION) ?: return null
                val occ = integer("occ", 0) ?: return null
                val s = integer("s", 0) ?: return null
                val e = integer("e", s) ?: return null
                val unit = OffsetUnit.fromWire(fields["unit"] as? String)
                if ("unit" in fields && fields["unit"] != unit.wireName) return null
                if (fields.any { (key, value) ->
                        when (key) {
                            "sha", "frag", "q", "pre", "suf" -> value !is String
                            else -> false
                        }
                    }
                ) return null
                PublicationLocator(
                    schemaVersion = v,
                    publicationId = pub,
                    contentSha256 = fields["sha"] as? String,
                    spineIndex = si,
                    spineHref = href,
                    hrefOccurrence = occ,
                    blockIndex = bi,
                    anchorId = fields["frag"] as? String,
                    offsetUnit = unit,
                    startOffset = s,
                    endOffset = e,
                    quote = (fields["q"] as? String).orEmpty(),
                    prefixContext = (fields["pre"] as? String).orEmpty(),
                    suffixContext = (fields["suf"] as? String).orEmpty(),
                    hasExplicitOccurrence = "occ" in fields,
                )
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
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
    fun safePrefix(text: String, maxUnits: Int, expandForward: Boolean = false): String {
        if (maxUnits <= 0 || text.isEmpty()) return ""
        if (text.length <= maxUnits) return text
        var end = clampToSafeUtf16Boundary(text, maxUnits, expandForward = expandForward)
        if (!expandForward && end > maxUnits) {
            end = clampToSafeUtf16Boundary(text, maxUnits - 1, expandForward = false)
        }
        return text.substring(0, end.coerceIn(0, text.length))
    }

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
            occurrenceBefore(spine, spineIndex, href)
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

    internal fun capturePosition(
        publicationId: String,
        contentSha256: String?,
        spine: List<SpineItem>,
        spineIndex: Int,
        block: ReaderBlock,
    ): PublicationLocator? {
        val href = spine.getOrNull(spineIndex)?.href?.takeIf { it.length <= 1024 && it.isNotBlank() } ?: return null
        val text = block.text
        val end = clampToSafeUtf16Boundary(text, 128)
        if (end == 0) return null
        val quote = text.substring(0, end).takeUnless { it.isBlank() } ?: return null
        val contextEnd = clampToSafeUtf16Boundary(text, end + PublicationLocator.CONTEXT_WINDOW)
        return PublicationLocator(
            publicationId = publicationId,
            contentSha256 = contentSha256,
            spineIndex = spineIndex,
            spineHref = href,
            hrefOccurrence = occurrenceBefore(spine, spineIndex, href),
            blockIndex = block.index,
            anchorId = block.anchorId?.takeIf { it.length <= 128 && it.isNotBlank() },
            endOffset = end,
            quote = quote,
            suffixContext = text.substring(end, contextEnd),
        )
    }

    internal fun resolveTextAnchor(
        locator: PublicationLocator,
        spine: List<SpineItem>,
        chapterBlocksProvider: (Int) -> List<ReaderBlock>,
    ): LocatorResolution {
        if (locator.schemaVersion != PublicationLocator.CURRENT_SCHEMA_VERSION ||
            locator.publicationId.isBlank() || locator.spineHref.isBlank() || locator.spineIndex < 0 ||
            locator.blockIndex < 0 || locator.hrefOccurrence < 0 || locator.startOffset < 0 ||
            locator.endOffset <= locator.startOffset || locator.endOffset - locator.startOffset != locator.quote.length ||
            locator.quote.isBlank()
        ) return LocatorResolution.Unresolved("invalid_text_anchor")
        if (!locator.hasExplicitOccurrence && spine.count { it.href == locator.spineHref } > 1) {
            return LocatorResolution.Unresolved("spine_occurrence_missing")
        }
        return resolveInPublication(locator, spine, chapterBlocksProvider, trustCoordinates = false)
    }

    private fun occurrenceBefore(spine: List<SpineItem>, spineIndex: Int, href: String): Int {
        var occurrence = 0
        for (index in 0 until spineIndex) if (spine[index].href == href) occurrence++
        return occurrence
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
        return resolveInPublication(locator, spine, chapterBlocksProvider, trustCoordinates = true)
    }

    private fun resolveInPublication(
        locator: PublicationLocator,
        spine: List<SpineItem>,
        chapterBlocksProvider: (Int) -> List<ReaderBlock>,
        trustCoordinates: Boolean,
    ): LocatorResolution {
        val exactSpine = spine.getOrNull(locator.spineIndex)?.takeIf {
            locator.spineHref.isEmpty() || (
                it.href == locator.spineHref && (
                    !locator.hasExplicitOccurrence ||
                        occurrenceBefore(spine, locator.spineIndex, locator.spineHref) == locator.hrefOccurrence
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

        val directBlock = if (trustCoordinates) blocks.firstOrNull { it.index == locator.blockIndex } else null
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
                data class AnchorHit(val start: Int, val end: Int, val score: Int)
                val anchorHits = ArrayList<AnchorHit>()
                var pos = anchored.text.indexOf(locator.quote)
                while (pos >= 0) {
                    val end = pos + locator.quote.length
                    val score = contextScore(anchored.text, pos, end, locator.prefixContext, locator.suffixContext)
                    anchorHits.add(AnchorHit(pos, end, score))
                    pos = anchored.text.indexOf(locator.quote, pos + 1)
                }
                if (anchorHits.size == 1) {
                    val h = anchorHits[0]
                    return LocatorResolution.Relocated(
                        resolvedSpineIndex, anchored.index, h.start, h.end, "anchor_quote_match",
                    )
                }
                if (anchorHits.size > 1) {
                    val best = anchorHits.maxOf { it.score }
                    val top = anchorHits.filter { it.score == best }
                    if (best > 0 && top.size == 1) {
                        val h = top[0]
                        return LocatorResolution.Relocated(
                            resolvedSpineIndex, anchored.index, h.start, h.end, "anchor_context_disambiguated",
                        )
                    }
                    return LocatorResolution.Ambiguous(
                        anchorHits.map { h ->
                            LocatorResolution.Candidate(
                                spineIndex = resolvedSpineIndex,
                                blockIndex = anchored.index,
                                startOffset = h.start,
                                endOffset = h.end,
                                excerpt = PublicationLocatorResolver.safePrefix(anchored.text, 120),
                            )
                        },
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
                    excerpt = PublicationLocatorResolver.safePrefix(h.block.text, 120),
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

sealed class LocatorNavigationPlan {
    data class Navigate(
        val spineIndex: Int,
        val blockIndex: Int,
        val highlightRange: IntRange?,
        val quoteHint: String?,
        val relocated: Boolean,
    ) : LocatorNavigationPlan()

    data class Unplaced(
        val reason: String,
        val ambiguous: Boolean = false,
    ) : LocatorNavigationPlan()
}

object LocatorNavigationPlanner {
    /**
     * Plans safe navigation for bookmarks, highlights, notes, and vocabulary entries (#494).
     *
     * Unplaced items (`fallbackSpine < 0` or `fallbackBlock < 0`) attempt verified relocation
     * against the current book; unresolved or tied/ambiguous lookups preserve the reader's
     * current position without jumping to chapter 0 or clamping unverified coordinates.
     */
    fun plan(
        locatorJson: String?,
        fallbackSpine: Int,
        fallbackBlock: Int,
        fallbackQuote: String?,
        bookId: String,
        contentSha256: String?,
        spine: List<SpineItem>,
        chapterBlocksProvider: (Int) -> List<ReaderBlock>,
    ): LocatorNavigationPlan {
        val hasValidFallback = fallbackSpine in spine.indices && fallbackBlock >= 0
        val loc = locatorJson?.let { PublicationLocator.fromJson(it) }
        if (loc == null) {
            return if (hasValidFallback) {
                LocatorNavigationPlan.Navigate(
                    spineIndex = fallbackSpine,
                    blockIndex = fallbackBlock,
                    highlightRange = null,
                    quoteHint = fallbackQuote,
                    relocated = false,
                )
            } else {
                LocatorNavigationPlan.Unplaced("missing_locator")
            }
        }
        val quoteHint = loc.quote.ifBlank { fallbackQuote }
        val samePublication = loc.publicationId == bookId ||
            (!loc.contentSha256.isNullOrBlank() && loc.contentSha256.equals(contentSha256, ignoreCase = true))
        val res = if (samePublication) {
            PublicationLocatorResolver.resolve(loc, bookId, contentSha256, spine, chapterBlocksProvider)
        } else {
            PublicationLocatorResolver.resolveTextAnchor(loc, spine, chapterBlocksProvider)
        }
        return when (res) {
            is LocatorResolution.Exact -> LocatorNavigationPlan.Navigate(
                spineIndex = res.spineIndex,
                blockIndex = res.blockIndex,
                highlightRange = if (res.endOffset > res.startOffset) res.startOffset until res.endOffset else null,
                quoteHint = quoteHint,
                relocated = false,
            )
            is LocatorResolution.Relocated -> LocatorNavigationPlan.Navigate(
                spineIndex = res.spineIndex,
                blockIndex = res.blockIndex,
                highlightRange = if (res.endOffset > res.startOffset) res.startOffset until res.endOffset else null,
                quoteHint = quoteHint,
                relocated = true,
            )
            is LocatorResolution.Ambiguous -> LocatorNavigationPlan.Unplaced(
                reason = "ambiguous_${res.candidates.size}",
                ambiguous = true,
            )
            is LocatorResolution.Unresolved -> {
                if (hasValidFallback && samePublication) {
                    LocatorNavigationPlan.Navigate(
                        spineIndex = fallbackSpine,
                        blockIndex = fallbackBlock,
                        highlightRange = null,
                        quoteHint = quoteHint,
                        relocated = false,
                    )
                } else {
                    LocatorNavigationPlan.Unplaced(res.reason, ambiguous = false)
                }
            }
        }
    }
}
