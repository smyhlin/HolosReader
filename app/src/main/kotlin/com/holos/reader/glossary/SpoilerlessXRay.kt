package com.holos.reader.glossary

import com.holos.reader.dictionary.UkrainianMorphology
import com.holos.reader.epub.PublicationLocator
import java.util.Locale

/**
 * Precision of a reading-order spoiler cutoff.
 *
 * - [EXACT_OFFSET]: verified UTF-16 end-exclusive offset inside [XRayCutoff.blockIndex].
 *   Spans strictly ending at or before [XRayCutoff.endExclusiveOffset] are eligible.
 * - [BLOCK_START]: coarse anchor at the start of [XRayCutoff.blockIndex]; only strictly
 *   earlier completed blocks are eligible (conservative "through the previous paragraph").
 * - [UNRESOLVED]: chapter/block could not be resolved; returns a neutral empty state.
 */
enum class CutoffPrecision {
    EXACT_OFFSET,
    BLOCK_START,
    UNRESOLVED,
}

data class XRayCutoff(
    val spineIndex: Int,
    val blockIndex: Int,
    val endExclusiveOffset: Int = 0,
    val precision: CutoffPrecision = CutoffPrecision.BLOCK_START,
) {
    val isResolved: Boolean
        get() = precision != CutoffPrecision.UNRESOLVED && spineIndex >= 0 && blockIndex >= 0

    fun isLocationEligible(loc: BookLocation, isBlockOnlyLegacy: Boolean = false): Boolean {
        if (!isResolved) return false
        if (loc.spineIndex != spineIndex) return loc.spineIndex < spineIndex
        if (loc.blockIndex != blockIndex) return loc.blockIndex < blockIndex
        return when (precision) {
            CutoffPrecision.UNRESOLVED -> false
            CutoffPrecision.BLOCK_START -> false
            CutoffPrecision.EXACT_OFFSET -> {
                if (isBlockOnlyLegacy) {
                    false
                } else {
                    val spanEnd = if (loc.endOffset > loc.startOffset) loc.endOffset else loc.startOffset
                    spanEnd <= endExclusiveOffset && loc.startOffset <= endExclusiveOffset
                }
            }
        }
    }

    fun isSpanEligible(spine: Int, block: Int, startOffset: Int, endOffset: Int): Boolean =
        isLocationEligible(BookLocation(spine, block, startOffset, endOffset), isBlockOnlyLegacy = false)

    fun citationLabel(isUkrainian: Boolean): String = when {
        !isResolved -> if (isUkrainian) "Позицію не визначено" else "Position unresolved"
        precision == CutoffPrecision.BLOCK_START -> {
            if (blockIndex > 0) {
                if (isUkrainian) "До попереднього абзацу (Розд. ${spineIndex + 1}, абз. $blockIndex)"
                else "Through the previous paragraph (Ch. ${spineIndex + 1}, ¶ $blockIndex)"
            } else if (spineIndex > 0) {
                if (isUkrainian) "До початку розд. ${spineIndex + 1}"
                else "Through start of Ch. ${spineIndex + 1}"
            } else {
                if (isUkrainian) "Початок книги (Розд. 1, абз. 1)"
                else "Start of book (Ch. 1, ¶ 1)"
            }
        }
        else -> {
            if (isUkrainian) "До вибраного місця (Розд. ${spineIndex + 1}, абз. ${blockIndex + 1})"
            else "Up to selection (Ch. ${spineIndex + 1}, ¶ ${blockIndex + 1})"
        }
    }

    fun toBookLocation(): BookLocation = BookLocation(
        spineIndex = spineIndex.coerceAtLeast(0),
        blockIndex = blockIndex.coerceAtLeast(0),
        startOffset = if (precision == CutoffPrecision.EXACT_OFFSET) endExclusiveOffset else 0,
        endOffset = if (precision == CutoffPrecision.EXACT_OFFSET) endExclusiveOffset else 0,
    )

    companion object {
        val UNRESOLVED = XRayCutoff(-1, -1, 0, CutoffPrecision.UNRESOLVED)

        fun exactSelection(spineIndex: Int, blockIndex: Int, endExclusiveOffset: Int): XRayCutoff =
            XRayCutoff(spineIndex, blockIndex, endExclusiveOffset.coerceAtLeast(0), CutoffPrecision.EXACT_OFFSET)

        fun blockStart(spineIndex: Int, blockIndex: Int): XRayCutoff =
            XRayCutoff(spineIndex, blockIndex, 0, CutoffPrecision.BLOCK_START)
    }
}

/** Checks the original occurrence without remapping to a different block. */
internal fun isExactXRayCitation(
    location: BookLocation,
    locatorJson: String?,
    bookId: String,
    contentSha256: String?,
    spineHrefs: List<String>,
    blockText: String,
): Boolean {
    if (location.startOffset !in 0..blockText.length ||
        location.endOffset !in location.startOffset..blockText.length
    ) return false
    if (locatorJson == null) return true
    val locator = PublicationLocator.fromJson(locatorJson) ?: return false
    val href = spineHrefs.getOrNull(location.spineIndex) ?: return false
    if (locator.publicationId != bookId ||
        (locator.contentSha256 != null && locator.contentSha256 != contentSha256) ||
        locator.spineIndex != location.spineIndex || locator.blockIndex != location.blockIndex ||
        locator.spineHref != href
    ) return false
    val hrefOccurrence = spineHrefs.take(location.spineIndex).count { it == href }
    if (locator.hasExplicitOccurrence && locator.hrefOccurrence != hrefOccurrence) return false
    if (locator.startOffset !in 0..blockText.length ||
        locator.endOffset !in locator.startOffset..blockText.length
    ) return false
    if (location.endOffset > location.startOffset &&
        (locator.startOffset != location.startOffset || locator.endOffset != location.endOffset)
    ) return false
    return locator.quote.isEmpty() ||
        blockText.regionMatches(locator.startOffset, locator.quote, 0, locator.quote.length) &&
        locator.quote.length <= locator.endOffset - locator.startOffset
}

enum class XRayScope {
    IN_THIS_CHAPTER,
    BOOK_SO_FAR,
}

enum class GlossaryMetadataClaimKind(val code: String) {
    CANONICAL_NAME("CANONICAL_NAME"),
    DISAMBIGUATOR("DISAMBIGUATOR"),
    CATEGORY("CATEGORY");

    companion object {
        fun fromCode(code: String?): GlossaryMetadataClaimKind =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: DISAMBIGUATOR
    }
}

/**
 * Evidence-anchored alias or identity link.
 * The link between [aliasText] and [entryId] becomes eligible ONLY when [evidenceLocation]
 * is at or before the current [XRayCutoff].
 */
data class GlossaryAliasEvidence(
    val id: Long = 0L,
    val entryId: Long,
    val bookId: String,
    val editionKey: String,
    val aliasText: String,
    val normalizedAlias: String = UkrainianMorphology.normalizeForLookup(aliasText),
    val evidenceLocation: BookLocation,
    val evidenceLocatorJson: String? = null,
    val evidenceExcerpt: String = "",
    val sourceKind: GlossarySourceKind = GlossarySourceKind.MANUAL,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Evidence-anchored metadata claim (disambiguator, category, or canonical name reveal).
 */
data class GlossaryMetadataEvidence(
    val id: Long = 0L,
    val entryId: Long,
    val bookId: String,
    val editionKey: String,
    val claimKind: GlossaryMetadataClaimKind,
    val claimValue: String,
    val evidenceLocation: BookLocation,
    val evidenceLocatorJson: String? = null,
    val sourceKind: GlossarySourceKind = GlossarySourceKind.MANUAL,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Indexed textual occurrence of a surface phrase inside a single parsed reader block.
 * Offsets are original UTF-16 code units matching [PublicationLocator].
 */
data class XRayMention(
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val surfaceText: String,
    val normalizedKey: String,
    val lemmaKey: String,
    val excerpt: String,
    val isProperCandidate: Boolean = false,
    val locatorJson: String? = null,
) {
    val location: BookLocation get() = BookLocation(spineIndex, blockIndex, startOffset, endOffset)
}

data class XRayBlockText(
    val spineIndex: Int,
    val blockIndex: Int,
    val text: String,
    val anchorId: String? = null,
)

enum class XRayRecapKind {
    AUTHORED_FACT,
    VERBATIM_QUOTATION,
}

/**
 * Safe, display-only recap item. Never contains unverified future text.
 */
data class SafeXRayRecapItem(
    val kind: XRayRecapKind,
    val text: String,
    val location: BookLocation,
    val locatorJson: String?,
    val citationLabel: String,
)

/**
 * Safe, display-only cited occurrence in reading order.
 */
data class SafeXRayOccurrence(
    val location: BookLocation,
    val locatorJson: String?,
    val citationLabel: String,
    val excerpt: String,
    val matchedSurface: String,
    val isAmbiguous: Boolean = false,
)

/**
 * Strict safe presentation card for default X-Ray browse, search, selection, and detail views.
 *
 * By construction, this type holds NO raw [GlossaryEntry], NO `hiddenFutureFacts`, and NO
 * future counters. Every field is derived exclusively from data eligible at [SafeXRayResult.cutoff].
 */
data class SafeXRayCard(
    val cardKey: String,
    val entryId: Long?,
    val displayTitle: String,
    val safeDisambiguator: String,
    val category: GlossaryCategory?,
    val establishedAliases: List<String>,
    val recapItems: List<SafeXRayRecapItem>,
    val occurrences: List<SafeXRayOccurrence>,
    val firstSeenLocation: BookLocation,
    val firstSeenCitation: String,
    val mostRecentCitation: String,
    val mentionCount: Int,
    val isSavedInGlossary: Boolean,
    val matchedSurface: String? = null,
    val isAmbiguousTextMatch: Boolean = false,
    val accessibilitySummary: String = "",
)

/**
 * Strict safe result returned to all default X-Ray UI views.
 */
data class SafeXRayResult(
    val scope: XRayScope,
    val cutoff: XRayCutoff,
    val cutoffLabel: String,
    val query: String,
    val cards: List<SafeXRayCard>,
    val isUnresolved: Boolean = false,
)

/**
 * Explicitly requested reveal payload for a single already-visible entry in an open detail view.
 * Never attached to default [SafeXRayCard] or list/search projections.
 */
data class RevealedXRayDetails(
    val entryId: Long,
    val canonicalName: String,
    val legacyDisambiguator: String,
    val legacyAliases: List<String>,
    val laterFacts: List<GlossaryFact>,
    val laterAliasLinks: List<GlossaryAliasEvidence>,
    val laterMetadataClaims: List<GlossaryMetadataEvidence>,
) {
    val hasAdditionalInfo: Boolean
        get() = laterFacts.isNotEmpty() || laterAliasLinks.isNotEmpty() ||
            laterMetadataClaims.isNotEmpty() || legacyDisambiguator.isNotBlank() || legacyAliases.isNotEmpty()
}

/**
 * Candidate phrase offered by the paragraph menu when the reader long-taps a paragraph
 * without an explicit text selection.
 */
data class ParagraphTermCandidate(
    val surfaceText: String,
    val normalizedKey: String,
    val startOffset: Int,
    val endOffset: Int,
    val entryId: Long? = null,
    val subtitle: String = "",
)

/**
 * Deterministic, offline, UTF-16-safe scanner for extracting mentions, bounded excerpts,
 * and modest proper-name candidates from parsed reader blocks.
 */
object XRayTextScanner {

    const val INDEX_VERSION = 2
    private val wordSeparators = Regex("[\\s\\p{Z}]+")

    private val UK_STOP_WORDS = setOf(
        "і", "й", "та", "але", "або", "що", "як", "це", "він", "вона", "воно", "вони",
        "ми", "ви", "ти", "я", "їх", "його", "її", "нам", "вам", "мене", "тебе", "себе",
        "у", "в", "на", "до", "від", "із", "зі", "з", "за", "під", "над", "при", "про",
        "для", "без", "через", "після", "перед", "між", "коли", "тоді", "лише", "тільки",
        "вже", "ще", "тут", "там", "де", "куди", "звідки", "чому", "тому", "щоб", "якщо",
        "хоч", "хоча", "ні", "не", "так", "адже", "бо", "також", "теж", "навіть", "біля",
        "коло", "поряд", "потім", "раптом", "одного", "разу", "один", "одна", "одне",
        "два", "три", "весь", "вся", "все", "всі", "цей", "ця", "ці", "той", "та", "ті",
        "свій", "своя", "своє", "свої", "мій", "моя", "моє", "наш", "ваш", "який", "яка",
        "яке", "які", "хто", "чим", "кому", "ким", "проте", "однак", "зате", "ніби",
    )

    private val EN_STOP_WORDS = setOf(
        "the", "a", "an", "and", "or", "but", "if", "then", "when", "while", "where",
        "he", "she", "it", "they", "we", "you", "i", "his", "her", "its", "their", "our",
        "in", "on", "at", "to", "for", "of", "with", "from", "by", "about", "into", "over",
        "after", "before", "between", "through", "during", "without", "within", "near",
        "this", "that", "these", "those", "there", "here", "only", "just", "still", "already",
        "not", "no", "yes", "so", "as", "is", "are", "was", "were", "be", "been", "being",
        "have", "has", "had", "do", "does", "did", "will", "would", "could", "should",
        "one", "two", "three", "all", "some", "every", "each", "chapter", "part", "book",
    )

    private data class RawToken(
        val raw: String,
        val start: Int,
        val end: Int,
        val normalized: String,
        val primaryLemma: String,
        val startsUppercase: Boolean,
        val isSentenceStart: Boolean,
    )

    /**
     * Scans a single block into indexed mentions (single-word tokens + up to 3-word proper phrases).
     * All start/end offsets are exact UTF-16 code units in [block.text], safe with surrogate pairs
     * and combining stress marks.
     */
    fun scanBlock(
        block: XRayBlockText,
        bookId: String = "",
        contentSha256: String? = null,
        spineHref: String = "",
        hrefOccurrence: Int = 0,
    ): List<XRayMention> {
        val text = block.text
        if (text.isBlank()) return emptyList()
        val tokens = tokenizeUtf16(text)
        if (tokens.isEmpty()) return emptyList()

        val out = ArrayList<XRayMention>(tokens.size + 4)

        fun buildLocator(start: Int, end: Int): String? {
            if (bookId.isBlank() || spineHref.isBlank()) return null
            val safeStart = start.coerceIn(0, text.length)
            val safeEnd = end.coerceIn(safeStart, text.length)
            val quote = text.substring(safeStart, safeEnd)
            val preStart = (safeStart - PublicationLocator.CONTEXT_WINDOW).coerceAtLeast(0)
            val sufEnd = (safeEnd + PublicationLocator.CONTEXT_WINDOW).coerceAtMost(text.length)
            return PublicationLocator(
                publicationId = bookId,
                contentSha256 = contentSha256,
                spineIndex = block.spineIndex,
                spineHref = spineHref,
                hrefOccurrence = hrefOccurrence,
                blockIndex = block.blockIndex,
                anchorId = block.anchorId,
                startOffset = safeStart,
                endOffset = safeEnd,
                quote = quote,
                prefixContext = text.substring(preStart, safeStart),
                suffixContext = text.substring(safeEnd, sufEnd),
            ).toJson()
        }

        // 1. Single-word tokens (retain 1-letter tokens for literal multi-word phrases like "у плащі" / "a red lantern" #384,
        //    while keeping standalone proper-name suggestions >= 2 chars)
        for (tok in tokens) {
            if (tok.normalized.isEmpty()) continue
            val isStop = tok.normalized in UK_STOP_WORDS || tok.normalized in EN_STOP_WORDS
            val isProper = tok.normalized.length >= 2 && tok.startsUppercase && !isStop && !tok.isSentenceStart
            out.add(
                XRayMention(
                    spineIndex = block.spineIndex,
                    blockIndex = block.blockIndex,
                    startOffset = tok.start,
                    endOffset = tok.end,
                    surfaceText = tok.raw,
                    normalizedKey = tok.normalized,
                    lemmaKey = tok.primaryLemma,
                    excerpt = boundedExcerpt(text, tok.start, tok.end),
                    isProperCandidate = isProper,
                    locatorJson = buildLocator(tok.start, tok.end),
                )
            )
        }

        // 2. Multi-word proper-name phrases (2 to 3 adjacent capitalized tokens separated only by spaces)
        var i = 0
        while (i < tokens.size) {
            val first = tokens[i]
            if (!first.startsUppercase || first.normalized in UK_STOP_WORDS || first.normalized in EN_STOP_WORDS) {
                i++
                continue
            }
            var j = i + 1
            while (j < tokens.size && j - i < 3) {
                val prev = tokens[j - 1]
                val next = tokens[j]
                val gap = text.substring(prev.end, next.start)
                if (gap.isNotEmpty() && gap.all { it == ' ' || it == '\u00A0' } &&
                    next.startsUppercase &&
                    next.normalized !in UK_STOP_WORDS && next.normalized !in EN_STOP_WORDS
                ) {
                    val phraseRaw = text.substring(first.start, next.end)
                    val phraseNorm = normalizePhrase(phraseRaw)
                    out.add(
                        XRayMention(
                            spineIndex = block.spineIndex,
                            blockIndex = block.blockIndex,
                            startOffset = first.start,
                            endOffset = next.end,
                            surfaceText = phraseRaw,
                            normalizedKey = phraseNorm,
                            lemmaKey = phraseNorm,
                            excerpt = boundedExcerpt(text, first.start, next.end),
                            isProperCandidate = true,
                            locatorJson = buildLocator(first.start, next.end),
                        )
                    )
                    j++
                } else {
                    break
                }
            }
            i++
        }

        return out
    }

    /**
     * Clips a verbatim quotation in [blockText] so no character at or after [endExclusiveOffset]
     * can ever leak when quoting from the cutoff block itself.
     */
    fun clippedExcerptAtCutoff(
        blockText: String,
        matchStart: Int,
        matchEnd: Int,
        cutoff: XRayCutoff,
        spineIndex: Int,
        blockIndex: Int,
        maxChars: Int = 180,
    ): String {
        val visibleSource = if (
            cutoff.precision == CutoffPrecision.EXACT_OFFSET &&
            spineIndex == cutoff.spineIndex &&
            blockIndex == cutoff.blockIndex
        ) {
            val limit = cutoff.endExclusiveOffset.coerceIn(0, blockText.length)
            blockText.substring(0, limit)
        } else {
            blockText
        }
        return boundedExcerpt(visibleSource, matchStart.coerceAtMost(visibleSource.length), matchEnd.coerceAtMost(visibleSource.length), maxChars)
    }

    fun boundedExcerpt(text: String, matchStart: Int, matchEnd: Int, maxChars: Int = 180): String {
        val trimmed = text.trim()
        if (trimmed.length <= maxChars) return trimmed
        val safeStart = matchStart.coerceIn(0, text.length)
        val safeEnd = matchEnd.coerceIn(safeStart, text.length)
        val half = ((maxChars - (safeEnd - safeStart)).coerceAtLeast(24)) / 2
        var winStart = (safeStart - half).coerceAtLeast(0)
        var winEnd = (safeEnd + half).coerceAtMost(text.length)
        // Never split UTF-16 surrogate pairs
        if (winStart > 0 && Character.isLowSurrogate(text[winStart])) winStart--
        if (winEnd < text.length && Character.isLowSurrogate(text[winEnd])) winEnd++
        val prefix = if (winStart > 0) "…" else ""
        val suffix = if (winEnd < text.length) "…" else ""
        return (prefix + text.substring(winStart, winEnd).trim() + suffix)
    }

    /**
     * Extracts eligible candidate names/terms from a single paragraph when the reader invokes
     * the paragraph menu without an explicit text selection. Never falls back to blindly
     * returning the first word of the paragraph.
     */
    /**
     * Evaluates each candidate span in [block] strictly at THAT candidate's own end-exclusive
     * UTF-16 cutoff so an early mention in a paragraph can NEVER carry an identity, alias link,
     * or disambiguator established later in the same paragraph.
     */
    fun extractParagraphCandidatesPerOffset(
        block: XRayBlockText,
        entries: List<GlossaryEntry>,
        factsByEntryId: Map<Long, List<GlossaryFact>>,
        aliasEvidenceByEntryId: Map<Long, List<GlossaryAliasEvidence>>,
        metadataEvidenceByEntryId: Map<Long, List<GlossaryMetadataEvidence>>,
        mentions: List<XRayMention>,
        isUkrainian: Boolean,
    ): List<ParagraphTermCandidate> {
        val blockMentions = scanBlock(block)
        if (blockMentions.isEmpty()) return emptyList()

        val candidates = ArrayList<ParagraphTermCandidate>()
        val seenKeys = HashSet<String>()

        for (m in blockMentions) {
            val candCutoff = XRayCutoff.exactSelection(block.spineIndex, block.blockIndex, m.endOffset)
            val projected = SafeXRayEngine.project(
                entries = entries,
                factsByEntryId = factsByEntryId,
                aliasEvidenceByEntryId = aliasEvidenceByEntryId,
                metadataEvidenceByEntryId = metadataEvidenceByEntryId,
                mentions = emptyList(),
                cutoff = candCutoff,
                scope = XRayScope.BOOK_SO_FAR,
                query = m.surfaceText,
                isUkrainian = isUkrainian,
            )
            val savedMatches = projected.cards.filter { it.isSavedInGlossary }
            if (savedMatches.isNotEmpty()) {
                for (card in savedMatches) {
                    val dedupe = "e:${card.cardKey}:${m.normalizedKey}"
                    if (seenKeys.add(dedupe)) {
                        candidates.add(
                            ParagraphTermCandidate(
                                surfaceText = m.surfaceText,
                                normalizedKey = m.normalizedKey,
                                startOffset = m.startOffset,
                                endOffset = m.endOffset,
                                entryId = card.entryId,
                                subtitle = card.safeDisambiguator.ifBlank { card.firstSeenCitation },
                            )
                        )
                    }
                }
            } else if (m.isProperCandidate) {
                val dedupe = "p:${m.normalizedKey}"
                if (seenKeys.add(dedupe) && candidates.none { it.normalizedKey == m.normalizedKey }) {
                    candidates.add(
                        ParagraphTermCandidate(
                            surfaceText = m.surfaceText,
                            normalizedKey = m.normalizedKey,
                            startOffset = m.startOffset,
                            endOffset = m.endOffset,
                            entryId = null,
                            subtitle = "",
                        )
                    )
                }
            }
            if (candidates.size >= 12) break
        }
        return candidates
    }

    fun extractParagraphCandidates(
        block: XRayBlockText,
        eligibleEntries: List<SafeXRayCard>,
    ): List<ParagraphTermCandidate> {
        val mentions = scanBlock(block)
        if (mentions.isEmpty()) return emptyList()

        val entryKeys = LinkedHashMap<String, MutableList<SafeXRayCard>>()
        for (card in eligibleEntries) {
            val keys = buildSet {
                add(normalizePhrase(card.displayTitle))
                card.establishedAliases.forEach { add(normalizePhrase(it)) }
            }.filter { it.isNotEmpty() }
            for (k in keys) {
                entryKeys.getOrPut(k) { ArrayList() }.add(card)
            }
        }

        val candidates = ArrayList<ParagraphTermCandidate>()
        val seenKeys = HashSet<String>()

        // 1. Prioritize mentions matching already-eligible glossary entries
        for (m in mentions) {
            val matchedCards = entryKeys[m.normalizedKey] ?: entryKeys[m.lemmaKey]
            if (!matchedCards.isNullOrEmpty()) {
                for (card in matchedCards) {
                    val dedupe = "e:${card.cardKey}:${m.normalizedKey}"
                    if (seenKeys.add(dedupe)) {
                        candidates.add(
                            ParagraphTermCandidate(
                                surfaceText = m.surfaceText,
                                normalizedKey = m.normalizedKey,
                                startOffset = m.startOffset,
                                endOffset = m.endOffset,
                                entryId = card.entryId,
                                subtitle = card.safeDisambiguator.ifBlank { card.firstSeenCitation },
                            )
                        )
                    }
                }
            }
        }

        // 2. Add proper-name candidates in this paragraph (excluding ordinary sentence starters)
        for (m in mentions) {
            if (!m.isProperCandidate) continue
            val dedupe = "p:${m.normalizedKey}"
            if (seenKeys.add(dedupe) && candidates.none { it.normalizedKey == m.normalizedKey }) {
                candidates.add(
                    ParagraphTermCandidate(
                        surfaceText = m.surfaceText,
                        normalizedKey = m.normalizedKey,
                        startOffset = m.startOffset,
                        endOffset = m.endOffset,
                        entryId = null,
                        subtitle = "",
                    )
                )
            }
        }

        return candidates.take(12)
    }

    fun normalizePhrase(raw: String): String {
        val noStress = UkrainianMorphology.stripStressMarks(UkrainianMorphology.normalizeApostrophes(raw))
        val tokens = noStress.lowercase(Locale.ROOT)
            .splitToSequence(wordSeparators)
            .map { it.trim { ch -> !ch.isLetterOrDigit() && ch != '\'' && ch != '-' } }
            .filter { it.isNotEmpty() }
        return tokens.joinToString(" ")
    }

    private fun tokenizeUtf16(text: String): List<RawToken> {
        val tokens = ArrayList<RawToken>()
        val len = text.length
        var i = 0
        var atSentenceStart = true

        while (i < len) {
            val cp = Character.codePointAt(text, i)
            val cpLen = Character.charCount(cp)
            if (!Character.isLetter(cp)) {
                if (cp == '.'.code || cp == '!'.code || cp == '?'.code || cp == '\n'.code || cp == '…'.code) {
                    atSentenceStart = true
                }
                i += cpLen
                continue
            }
            val start = i
            val firstCp = cp
            i += cpLen
            while (i < len) {
                val nextCp = Character.codePointAt(text, i)
                val nextLen = Character.charCount(nextCp)
                val isCombining = Character.getType(nextCp) == Character.NON_SPACING_MARK.toInt()
                val isApostrophe = nextCp == '\''.code || nextCp == '\u2019'.code || nextCp == '\u02BC'.code
                val isHyphen = nextCp == '-'.code
                if (Character.isLetter(nextCp) || isCombining) {
                    i += nextLen
                } else if ((isApostrophe || isHyphen) && i + nextLen < len && Character.isLetter(Character.codePointAt(text, i + nextLen))) {
                    i += nextLen
                } else {
                    break
                }
            }
            val end = i
            val raw = text.substring(start, end)
            val norm = UkrainianMorphology.normalizeForLookup(raw)
            if (norm.isNotEmpty()) {
                val primaryLemma = UkrainianMorphology.candidateLemmas(raw).firstOrNull()?.lemma ?: norm
                tokens.add(
                    RawToken(
                        raw = raw,
                        start = start,
                        end = end,
                        normalized = norm,
                        primaryLemma = primaryLemma,
                        startsUppercase = Character.isUpperCase(firstCp),
                        isSentenceStart = atSentenceStart,
                    )
                )
            }
            atSentenceStart = false
        }
        return tokens
    }
}

/**
 * Single authoritative spoilerless X-Ray projection engine.
 *
 * Enforces the Prefix Equivalence Rule: every list, order, search result, alias, category,
 * disambiguator, summary, excerpt, count, and TalkBack label is computed strictly from
 * eligible data at or before [XRayCutoff].
 */
object SafeXRayEngine {

    fun formatCitation(loc: BookLocation, isUkrainian: Boolean): String =
        if (isUkrainian) "Розд. ${loc.spineIndex + 1}, абз. ${loc.blockIndex + 1}"
        else "Ch. ${loc.spineIndex + 1}, ¶ ${loc.blockIndex + 1}"

    fun project(
        entries: List<GlossaryEntry>,
        factsByEntryId: Map<Long, List<GlossaryFact>>,
        aliasEvidenceByEntryId: Map<Long, List<GlossaryAliasEvidence>>,
        metadataEvidenceByEntryId: Map<Long, List<GlossaryMetadataEvidence>>,
        mentions: List<XRayMention>,
        cutoff: XRayCutoff,
        scope: XRayScope,
        query: String = "",
        isUkrainian: Boolean = false,
        includeFrontMatterCast: Boolean = false,
        blockTextsByKey: Map<Pair<Int, Int>, String> = emptyMap(),
    ): SafeXRayResult {
        val cutoffLabel = cutoff.citationLabel(isUkrainian)
        if (!cutoff.isResolved) {
            return SafeXRayResult(
                scope = scope,
                cutoff = cutoff,
                cutoffLabel = cutoffLabel,
                query = query.trim(),
                cards = emptyList(),
                isUnresolved = true,
            )
        }

        // 1. Filter ALL raw mentions strictly <= cutoff BEFORE any matching, counting, or ranking!
        val eligibleMentions = mentions.filter { m ->
            cutoff.isSpanEligible(m.spineIndex, m.blockIndex, m.startOffset, m.endOffset)
        }.sortedWith(compareBy<XRayMention>({ it.spineIndex }, { it.blockIndex }, { it.startOffset }))

        // 2. Project each authored entry strictly at cutoff (filtering out future-only entries)
        data class EligibleAuthored(
            val entry: GlossaryEntry,
            val safeName: String,
            val safeDisambiguator: String,
            val safeCategory: GlossaryCategory?,
            val eligibleAliases: List<GlossaryAliasEvidence>,
            val eligibleFacts: List<GlossaryFact>,
            val firstEligibleLocation: BookLocation,
            val matchTerms: Set<String>,
            val matchLemmas: Set<String>,
        )

        val eligibleAuthored = ArrayList<EligibleAuthored>()
        for (entry in entries) {
            val isFrontMatterPublisher = entry.sourceKind == GlossarySourceKind.PUBLICATION &&
                entry.firstLocation.spineIndex == 0 && !includeFrontMatterCast

            val entryFacts = factsByEntryId[entry.id].orEmpty()
                .filter { fact ->
                    // Never let an ordinary narrative fact unlock a gated front-matter cast-list fact
                    if (isFrontMatterPublisher && fact.location.spineIndex == 0) return@filter false
                    cutoff.isLocationEligible(fact.location, isBlockOnlyLegacy = isBlockOnly(fact.location))
                }
                .sortedWith(compareBy<GlossaryFact>({ it.location.spineIndex }, { it.location.blockIndex }, { it.location.startOffset }))

            val entryAliasEv = aliasEvidenceByEntryId[entry.id].orEmpty()
                .filter { ev ->
                    if (isFrontMatterPublisher && ev.sourceKind == GlossarySourceKind.PUBLICATION && ev.evidenceLocation.spineIndex == 0) {
                        return@filter false
                    }
                    cutoff.isLocationEligible(ev.evidenceLocation, isBlockOnlyLegacy = isBlockOnly(ev.evidenceLocation))
                }
                .sortedWith(compareBy<GlossaryAliasEvidence>({ it.evidenceLocation.spineIndex }, { it.evidenceLocation.blockIndex }, { it.evidenceLocation.startOffset }))

            val entryMetaEv = metadataEvidenceByEntryId[entry.id].orEmpty()
                .filter { ev ->
                    if (isFrontMatterPublisher && ev.sourceKind == GlossarySourceKind.PUBLICATION && ev.evidenceLocation.spineIndex == 0) {
                        return@filter false
                    }
                    cutoff.isLocationEligible(ev.evidenceLocation, isBlockOnlyLegacy = isBlockOnly(ev.evidenceLocation))
                }
                .sortedWith(compareBy<GlossaryMetadataEvidence>({ it.evidenceLocation.spineIndex }, { it.evidenceLocation.blockIndex }, { it.evidenceLocation.startOffset }))

            // Front-matter publisher introduction is gated unless explicitly opted in
            val entryFirstEligible = !isFrontMatterPublisher && cutoff.isLocationEligible(
                entry.firstLocation,
                isBlockOnlyLegacy = isBlockOnly(entry.firstLocation),
            )

            // Gate canonical name strictly on eligible evidence: an early fact alone MUST NOT
            // unlock a canonical name whose own introduction is still in the future!
            val eligibleNameClaim = entryMetaEv
                .lastOrNull { it.claimKind == GlossaryMetadataClaimKind.CANONICAL_NAME }
                ?.claimValue
            val safeName = eligibleNameClaim
                ?: if (entryFirstEligible) entry.canonicalName else entryAliasEv.firstOrNull()?.aliasText

            // Entry is visible ONLY when at least one eligible name or alias establishes how it is known at cutoff.
            if (safeName.isNullOrBlank()) {
                continue
            }

            val firstLoc = listOfNotNull(
                entry.firstLocation.takeIf { entryFirstEligible },
                entryFacts.firstOrNull()?.location,
                entryAliasEv.firstOrNull()?.evidenceLocation,
                entryMetaEv.firstOrNull()?.evidenceLocation,
            ).minOrNull() ?: continue

            // Conservative legacy rule: unanchored legacy disambiguator is NOT leaked by default;
            // only eligible GlossaryMetadataEvidence(DISAMBIGUATOR) is surfaced.
            val safeDisambig = entryMetaEv
                .lastOrNull { it.claimKind == GlossaryMetadataClaimKind.DISAMBIGUATOR }
                ?.claimValue.orEmpty()

            // Gate category strictly on its own eligible claim or eligible entry introduction
            val safeCategory = entryMetaEv
                .lastOrNull { it.claimKind == GlossaryMetadataClaimKind.CATEGORY }
                ?.let { GlossaryCategory.fromCode(it.claimValue) }
                ?: if (entryFirstEligible) entry.category else null

            val terms = LinkedHashSet<String>()
            val lemmas = LinkedHashSet<String>()
            fun registerTerm(raw: String) {
                val norm = XRayTextScanner.normalizePhrase(raw)
                if (norm.isNotEmpty()) {
                    terms.add(norm)
                    if (' ' !in norm) {
                        UkrainianMorphology.candidateLemmas(raw).forEach { lemmas.add(it.lemma) }
                    }
                }
            }
            registerTerm(safeName)
            entryAliasEv.forEach { registerTerm(it.aliasText) }

            eligibleAuthored.add(
                EligibleAuthored(
                    entry = entry,
                    safeName = safeName,
                    safeDisambiguator = safeDisambig,
                    safeCategory = safeCategory,
                    eligibleAliases = entryAliasEv,
                    eligibleFacts = entryFacts,
                    firstEligibleLocation = firstLoc,
                    matchTerms = terms,
                    matchLemmas = lemmas,
                )
            )
        }

        // Build ownership once so attribution scales with mentions plus glossary terms.
        val ambiguousOwner = Long.MIN_VALUE
        fun registerOwner(index: MutableMap<String, Long>, key: String, id: Long) {
            val existing = index[key]
            index[key] = if (existing == null || existing == id) id else ambiguousOwner
        }

        val exactOwners = HashMap<String, Long>()
        val lemmaOwners = HashMap<String, Long>()
        for (entry in eligibleAuthored) {
            entry.matchTerms.forEach { registerOwner(exactOwners, it, entry.entry.id) }
            entry.matchLemmas.forEach { registerOwner(lemmaOwners, it, entry.entry.id) }
        }

        val occurrencesByEntryId = LinkedHashMap<Long, MutableList<SafeXRayOccurrence>>()
        val ambiguousMentions = ArrayList<XRayMention>()
        val unattributedMentions = ArrayList<XRayMention>()

        for (mention in eligibleMentions) {
            val exactOwner = exactOwners[mention.normalizedKey]
            val lemmaOwner = lemmaOwners[mention.lemmaKey]
            when {
                exactOwner == ambiguousOwner || lemmaOwner == ambiguousOwner ||
                    (exactOwner != null && lemmaOwner != null && exactOwner != lemmaOwner) ->
                    ambiguousMentions.add(mention)
                exactOwner != null || lemmaOwner != null -> {
                    val ownerId = exactOwner ?: requireNotNull(lemmaOwner)
                    occurrencesByEntryId.getOrPut(ownerId) { ArrayList() }.add(
                        toSafeOccurrence(mention, cutoff, isUkrainian, blockTextsByKey, isAmbiguous = false)
                    )
                }
                else -> unattributedMentions.add(mention)
            }
        }

        // 4. Build safe cards for all eligible authored entries
        val sameNameGroups = eligibleAuthored.groupBy { XRayTextScanner.normalizePhrase(it.safeName) }
        val authoredCards = eligibleAuthored.map { a ->
            val rawOccurrences = occurrencesByEntryId[a.entry.id].orEmpty()
            val factOccurrences = a.eligibleFacts.map { f ->
                val safeExcerpt = clipFactExcerpt(f, cutoff, blockTextsByKey)
                SafeXRayOccurrence(
                    location = f.location,
                    locatorJson = sanitizeLocatorJsonAtCutoff(f.locatorJson, cutoff, f.location.spineIndex, f.location.blockIndex),
                    citationLabel = formatCitation(f.location, isUkrainian),
                    excerpt = safeExcerpt.ifBlank { f.factText },
                    matchedSurface = a.safeName,
                )
            }
            val allOccs = (rawOccurrences + factOccurrences)
                .distinctBy { listOf(it.location.spineIndex, it.location.blockIndex, it.location.startOffset) }
                .sortedWith(compareBy<SafeXRayOccurrence>({ it.location.spineIndex }, { it.location.blockIndex }, { it.location.startOffset }))

            val scopeOccs = if (scope == XRayScope.IN_THIS_CHAPTER && query.isBlank()) {
                allOccs.filter { it.location.spineIndex == cutoff.spineIndex }
            } else {
                allOccs
            }

            val recapItems = buildList {
                a.eligibleFacts.forEach { f ->
                    add(
                        SafeXRayRecapItem(
                            kind = XRayRecapKind.AUTHORED_FACT,
                            text = f.factText,
                            location = f.location,
                            locatorJson = sanitizeLocatorJsonAtCutoff(f.locatorJson, cutoff, f.location.spineIndex, f.location.blockIndex),
                            citationLabel = formatCitation(f.location, isUkrainian),
                        )
                    )
                }
                if (isEmpty() && allOccs.isNotEmpty()) {
                    val firstOcc = allOccs.first()
                    add(
                        SafeXRayRecapItem(
                            kind = XRayRecapKind.VERBATIM_QUOTATION,
                            text = firstOcc.excerpt,
                            location = firstOcc.location,
                            locatorJson = firstOcc.locatorJson,
                            citationLabel = firstOcc.citationLabel,
                        )
                    )
                }
            }

            val needsNeutralDisambig = (sameNameGroups[XRayTextScanner.normalizePhrase(a.safeName)]?.size ?: 0) > 1
            val effectiveDisambig = when {
                a.safeDisambiguator.isNotBlank() -> a.safeDisambiguator
                needsNeutralDisambig -> {
                    val cit = formatCitation(a.firstEligibleLocation, isUkrainian)
                    if (isUkrainian) "Перша поява: $cit" else "First seen: $cit"
                }
                else -> ""
            }
            val firstOccLoc = allOccs.firstOrNull()?.location ?: a.firstEligibleLocation
            val mostRecentLoc = allOccs.lastOrNull()?.location ?: a.firstEligibleLocation
            val firstCit = formatCitation(firstOccLoc, isUkrainian)
            val recentCit = formatCitation(mostRecentLoc, isUkrainian)
            val establishedAliases = a.eligibleAliases.map { it.aliasText }.distinct()

            SafeXRayCard(
                cardKey = "entry:${a.entry.id}",
                entryId = a.entry.id,
                displayTitle = a.safeName,
                safeDisambiguator = effectiveDisambig,
                category = a.safeCategory,
                establishedAliases = establishedAliases,
                recapItems = recapItems,
                occurrences = allOccs,
                firstSeenLocation = firstOccLoc,
                firstSeenCitation = firstCit,
                mostRecentCitation = recentCit,
                mentionCount = allOccs.size,
                isSavedInGlossary = true,
                accessibilitySummary = buildAccessibilitySummary(
                    title = a.safeName,
                    disambig = effectiveDisambig,
                    firstCit = firstCit,
                    count = allOccs.size,
                    isUkrainian = isUkrainian,
                ),
            ) to scopeOccs.isNotEmpty()
        }

        val trimmedQuery = query.trim()

        // 5. Typed search / selection query path
        if (trimmedQuery.isNotEmpty()) {
            val normQuery = XRayTextScanner.normalizePhrase(trimmedQuery)
            if (normQuery.isEmpty()) return SafeXRayResult(scope, cutoff, cutoffLabel, trimmedQuery, emptyList())
            val queryLemmas = if (' ' !in normQuery) {
                UkrainianMorphology.candidateLemmas(trimmedQuery).map { it.lemma }.toSet()
            } else {
                emptySet()
            }

            val matchedAuthored = authoredCards.map { it.first }.filter { card ->
                val entryData = eligibleAuthored.first { it.entry.id == card.entryId }
                normQuery in entryData.matchTerms ||
                    entryData.matchTerms.any { it.contains(normQuery) } ||
                    queryLemmas.any { it in entryData.matchLemmas }
            }.map { card ->
                card.copy(matchedSurface = trimmedQuery)
            }

            // Also surface ambiguous or unattributed textual matches for this query,
            // including literal multi-word phrases (e.g. "ранкова варта") in unannotated books!
            val directTextMentions = (ambiguousMentions + unattributedMentions).filter { m ->
                m.normalizedKey == normQuery ||
                    m.lemmaKey == normQuery ||
                    m.lemmaKey in queryLemmas ||
                    (normQuery.length >= 3 && m.normalizedKey.contains(normQuery))
            }
            // R371: Always union ordinary and literal phrase matches by source span so an
            // earlier lowercase hit never disappears when a capitalized match becomes eligible!
            val phraseMentions = if (' ' in normQuery) {
                findLiteralPhraseMentions(eligibleMentions, normQuery, blockTextsByKey)
            } else {
                emptyList()
            }
            val matchingTextMentions = (directTextMentions + phraseMentions)
                .distinctBy { listOf(it.spineIndex, it.blockIndex, it.startOffset) }
                .sortedWith(compareBy<XRayMention>({ it.spineIndex }, { it.blockIndex }, { it.startOffset }))

            val cards = ArrayList<SafeXRayCard>()
            cards.addAll(matchedAuthored)

            if (matchingTextMentions.isNotEmpty() && (matchedAuthored.isEmpty() || ambiguousMentions.any { it in matchingTextMentions })) {
                val textOccs = matchingTextMentions.map { m ->
                    toSafeOccurrence(m, cutoff, isUkrainian, blockTextsByKey, isAmbiguous = matchedAuthored.size > 1)
                }.distinctBy { listOf(it.location.spineIndex, it.location.blockIndex, it.location.startOffset) }

                val firstOcc = textOccs.first()
                val lastOcc = textOccs.last()
                val surface = matchingTextMentions.first().surfaceText
                val isAmbiguous = matchedAuthored.size > 1
                val disambig = if (isAmbiguous) {
                    if (isUkrainian) "Неоднозначна згадка в тексті" else "Unattributed text mention"
                } else {
                    if (isUkrainian) "Згадки в тексті (не збережено в глосарії)" else "Text occurrences (not saved in glossary)"
                }
                cards.add(
                    SafeXRayCard(
                        cardKey = "text:$normQuery",
                        entryId = null,
                        displayTitle = surface,
                        safeDisambiguator = disambig,
                        category = null,
                        establishedAliases = emptyList(),
                        recapItems = listOf(
                            SafeXRayRecapItem(
                                kind = XRayRecapKind.VERBATIM_QUOTATION,
                                text = firstOcc.excerpt,
                                location = firstOcc.location,
                                locatorJson = firstOcc.locatorJson,
                                citationLabel = firstOcc.citationLabel,
                            )
                        ),
                        occurrences = textOccs,
                        firstSeenLocation = firstOcc.location,
                        firstSeenCitation = firstOcc.citationLabel,
                        mostRecentCitation = lastOcc.citationLabel,
                        mentionCount = textOccs.size,
                        isSavedInGlossary = false,
                        matchedSurface = surface,
                        isAmbiguousTextMatch = isAmbiguous,
                        accessibilitySummary = buildAccessibilitySummary(
                            title = surface,
                            disambig = disambig,
                            firstCit = firstOcc.citationLabel,
                            count = textOccs.size,
                            isUkrainian = isUkrainian,
                        ),
                    )
                )
            }

            // R399: Honor the active XRayScope tab (IN_THIS_CHAPTER vs BOOK_SO_FAR) during typed search!
            val scopedCards = if (scope == XRayScope.IN_THIS_CHAPTER) {
                cards.filter { card -> card.occurrences.any { it.location.spineIndex == cutoff.spineIndex } }
            } else {
                cards
            }
            val ordered = scopedCards.sortedWith(
                compareByDescending<SafeXRayCard> { it.isSavedInGlossary }
                    .thenBy { it.firstSeenLocation.spineIndex }
                    .thenBy { it.firstSeenLocation.blockIndex }
                    .thenBy { it.displayTitle.lowercase(Locale.ROOT) }
            )
            return SafeXRayResult(
                scope = scope,
                cutoff = cutoff,
                cutoffLabel = cutoffLabel,
                query = trimmedQuery,
                cards = ordered,
            )
        }

        // 6. Browse path ("In this chapter" vs "Book so far")
        val browseCards = ArrayList<SafeXRayCard>()
        for ((card, hasInChapter) in authoredCards) {
            if (scope == XRayScope.BOOK_SO_FAR || hasInChapter) {
                browseCards.add(card)
            }
        }

        // Modest, explainable automatic proper-name discovery for unannotated text
        val properCandidates = unattributedMentions
            .filter { it.isProperCandidate }
            .groupBy { it.lemmaKey }

        for ((lemmaKey, group) in properCandidates) {
            val inScope = if (scope == XRayScope.IN_THIS_CHAPTER) {
                group.any { it.spineIndex == cutoff.spineIndex }
            } else {
                group.size >= 2 || group.any { ' ' in it.surfaceText }
            }
            if (!inScope) continue
            val occs = group.map { m ->
                toSafeOccurrence(m, cutoff, isUkrainian, blockTextsByKey, isAmbiguous = false)
            }.distinctBy { listOf(it.location.spineIndex, it.location.blockIndex, it.location.startOffset) }
            if (occs.isEmpty()) continue
            val surface = group.first().surfaceText
            val firstOcc = occs.first()
            val lastOcc = occs.last()
            val disambig = if (isUkrainian) "Знайдено в тексті" else "Found in text"
            browseCards.add(
                SafeXRayCard(
                    cardKey = "discovered:$lemmaKey",
                    entryId = null,
                    displayTitle = surface,
                    safeDisambiguator = disambig,
                    category = null,
                    establishedAliases = emptyList(),
                    recapItems = listOf(
                        SafeXRayRecapItem(
                            kind = XRayRecapKind.VERBATIM_QUOTATION,
                            text = firstOcc.excerpt,
                            location = firstOcc.location,
                            locatorJson = firstOcc.locatorJson,
                            citationLabel = firstOcc.citationLabel,
                        )
                    ),
                    occurrences = occs,
                    firstSeenLocation = firstOcc.location,
                    firstSeenCitation = firstOcc.citationLabel,
                    mostRecentCitation = lastOcc.citationLabel,
                    mentionCount = occs.size,
                    isSavedInGlossary = false,
                    matchedSurface = surface,
                    accessibilitySummary = buildAccessibilitySummary(
                        title = surface,
                        disambig = disambig,
                        firstCit = firstOcc.citationLabel,
                        count = occs.size,
                        isUkrainian = isUkrainian,
                    ),
                )
            )
        }

        val orderedBrowse = browseCards.sortedWith(
            compareByDescending<SafeXRayCard> { it.isSavedInGlossary }
                .thenByDescending { it.mentionCount }
                .thenBy { it.firstSeenLocation.spineIndex }
                .thenBy { it.firstSeenLocation.blockIndex }
                .thenBy { it.displayTitle.lowercase(Locale.ROOT) }
        )

        return SafeXRayResult(
            scope = scope,
            cutoff = cutoff,
            cutoffLabel = cutoffLabel,
            query = "",
            cards = orderedBrowse,
        )
    }

    /**
     * Separate explicitly-invoked query for deliberate spoiler reveal on a single entry.
     * Must ONLY be called after explicit user confirmation on an already-visible entry detail view.
     */
    fun queryRevealedDetails(
        entry: GlossaryEntry,
        facts: List<GlossaryFact>,
        aliasEvidences: List<GlossaryAliasEvidence>,
        metadataEvidences: List<GlossaryMetadataEvidence>,
        cutoff: XRayCutoff,
    ): RevealedXRayDetails {
        val anchoredAliases = aliasEvidences.map { it.normalizedAlias }.toSet()
        val unanchoredLegacyAliases = entry.aliases.filter {
            XRayTextScanner.normalizePhrase(it) !in anchoredAliases
        }
        val hasAnchoredDisambig = metadataEvidences.any { it.claimKind == GlossaryMetadataClaimKind.DISAMBIGUATOR }
        val legacyDisambig = if (hasAnchoredDisambig) "" else entry.disambiguator

        val laterFacts = facts.filter { !cutoff.isLocationEligible(it.location, isBlockOnlyLegacy = isBlockOnly(it.location)) }
            .sortedWith(compareBy<GlossaryFact>({ it.location.spineIndex }, { it.location.blockIndex }, { it.location.startOffset }))
        val laterAliases = aliasEvidences.filter { !cutoff.isLocationEligible(it.evidenceLocation, isBlockOnlyLegacy = isBlockOnly(it.evidenceLocation)) }
            .sortedWith(compareBy<GlossaryAliasEvidence>({ it.evidenceLocation.spineIndex }, { it.evidenceLocation.blockIndex }, { it.evidenceLocation.startOffset }))
        val laterMeta = metadataEvidences.filter { !cutoff.isLocationEligible(it.evidenceLocation, isBlockOnlyLegacy = isBlockOnly(it.evidenceLocation)) }
            .sortedWith(compareBy<GlossaryMetadataEvidence>({ it.evidenceLocation.spineIndex }, { it.evidenceLocation.blockIndex }, { it.evidenceLocation.startOffset }))

        return RevealedXRayDetails(
            entryId = entry.id,
            canonicalName = entry.canonicalName,
            legacyDisambiguator = legacyDisambig,
            legacyAliases = unanchoredLegacyAliases,
            laterFacts = laterFacts,
            laterAliasLinks = laterAliases,
            laterMetadataClaims = laterMeta,
        )
    }

    private fun isBlockOnly(loc: BookLocation): Boolean = loc.startOffset == 0 && loc.endOffset == 0

    private fun findLiteralPhraseMentions(
        eligibleMentions: List<XRayMention>,
        normQuery: String,
        blockTextsByKey: Map<Pair<Int, Int>, String>,
    ): List<XRayMention> {
        val queryTokens = normQuery.split(' ').filter { it.isNotEmpty() }
        if (queryTokens.size < 2) return emptyList()
        val firstTerm = queryTokens.first()
        if (eligibleMentions.none { it.normalizedKey == firstTerm || it.lemmaKey == firstTerm }) return emptyList()
        val singleWordsByBlock = eligibleMentions
            .filter { ' ' !in it.normalizedKey }
            .groupBy { it.spineIndex to it.blockIndex }
        val out = ArrayList<XRayMention>()
        for ((blockKey, blockTokens) in singleWordsByBlock) {
            val source = blockTextsByKey[blockKey]
            val sorted = blockTokens.sortedBy { it.startOffset }
            if (sorted.size < queryTokens.size) continue
            for (i in 0..(sorted.size - queryTokens.size)) {
                val first = sorted[i]
                if (first.normalizedKey != firstTerm && first.lemmaKey != firstTerm) continue
                var matched = true
                val phrase = StringBuilder()
                for (k in queryTokens.indices) {
                    val tok = sorted[i + k]
                    if (tok.normalizedKey != queryTokens[k] && tok.lemmaKey != queryTokens[k]) {
                        matched = false
                        break
                    }
                    if (k > 0) {
                        val prev = sorted[i + k - 1]
                        val gapLength = tok.startOffset - prev.endOffset
                        val gap = if (gapLength <= 0) null else if (source != null && tok.startOffset <= source.length) {
                            source.substring(prev.endOffset, tok.startOffset)
                        } else {
                            PublicationLocator.fromJson(prev.locatorJson)?.suffixContext
                                ?.takeIf { it.length >= gapLength }?.take(gapLength)
                        }
                        if (gap == null || gap.any { !it.isWhitespace() && !Character.isSpaceChar(it) }) {
                            matched = false
                            break
                        }
                        phrase.append(gap)
                    }
                    phrase.append(tok.surfaceText)
                }
                if (matched) {
                    val last = sorted[i + queryTokens.size - 1]
                    val surface = phrase.toString()
                    val mergedLocator = first.locatorJson?.let { raw ->
                        PublicationLocator.fromJson(raw)?.copy(
                            startOffset = first.startOffset,
                            endOffset = last.endOffset,
                            quote = surface,
                            suffixContext = "",
                        )?.toJson()
                    }
                    out.add(
                        XRayMention(
                            spineIndex = first.spineIndex,
                            blockIndex = first.blockIndex,
                            startOffset = first.startOffset,
                            endOffset = last.endOffset,
                            surfaceText = surface,
                            normalizedKey = normQuery,
                            lemmaKey = normQuery,
                            excerpt = first.excerpt,
                            isProperCandidate = false,
                            locatorJson = mergedLocator,
                        )
                    )
                }
            }
        }
        return out
    }

    internal fun sanitizeLocatorJsonAtCutoff(
        locatorJson: String?,
        cutoff: XRayCutoff,
        spineIndex: Int,
        blockIndex: Int,
    ): String? {
        if (locatorJson.isNullOrBlank()) return locatorJson
        val isCutoffBlock = cutoff.precision == CutoffPrecision.EXACT_OFFSET &&
            spineIndex == cutoff.spineIndex && blockIndex == cutoff.blockIndex
        if (!isCutoffBlock) return locatorJson
        val parsed = PublicationLocator.fromJson(locatorJson) ?: return null
        val maxQuoteLen = (cutoff.endExclusiveOffset - parsed.startOffset).coerceAtLeast(0)
        val clippedQuote = if (parsed.quote.length > maxQuoteLen) parsed.quote.substring(0, maxQuoteLen) else parsed.quote
        val clippedEnd = parsed.endOffset.coerceAtMost(cutoff.endExclusiveOffset)
        return parsed.copy(
            endOffset = clippedEnd,
            quote = clippedQuote,
            suffixContext = "",
        ).toJson()
    }

    private fun toSafeOccurrence(
        m: XRayMention,
        cutoff: XRayCutoff,
        isUkrainian: Boolean,
        blockTextsByKey: Map<Pair<Int, Int>, String>,
        isAmbiguous: Boolean,
    ): SafeXRayOccurrence {
        val isCutoffBlock = cutoff.precision == CutoffPrecision.EXACT_OFFSET &&
            m.spineIndex == cutoff.spineIndex && m.blockIndex == cutoff.blockIndex
        val rawBlock = blockTextsByKey[m.spineIndex to m.blockIndex]
        val safeExcerpt = when {
            rawBlock != null -> XRayTextScanner.clippedExcerptAtCutoff(
                blockText = rawBlock,
                matchStart = m.startOffset,
                matchEnd = m.endOffset,
                cutoff = cutoff,
                spineIndex = m.spineIndex,
                blockIndex = m.blockIndex,
            )
            // Never fall back to full-block cached excerpt inside the cutoff block:
            // use ONLY the verified matched surfaceText (guaranteed <= endExclusiveOffset)!
            isCutoffBlock -> m.surfaceText
            else -> m.excerpt
        }
        return SafeXRayOccurrence(
            location = m.location,
            locatorJson = sanitizeLocatorJsonAtCutoff(m.locatorJson, cutoff, m.spineIndex, m.blockIndex),
            citationLabel = formatCitation(m.location, isUkrainian),
            excerpt = safeExcerpt,
            matchedSurface = m.surfaceText,
            isAmbiguous = isAmbiguous,
        )
    }

    private fun clipFactExcerpt(
        fact: GlossaryFact,
        cutoff: XRayCutoff,
        blockTextsByKey: Map<Pair<Int, Int>, String>,
    ): String {
        val isCutoffBlock = cutoff.precision == CutoffPrecision.EXACT_OFFSET &&
            fact.location.spineIndex == cutoff.spineIndex && fact.location.blockIndex == cutoff.blockIndex
        val rawBlock = blockTextsByKey[fact.location.spineIndex to fact.location.blockIndex]
        if (rawBlock != null && fact.location.endOffset > fact.location.startOffset) {
            return XRayTextScanner.clippedExcerptAtCutoff(
                blockText = rawBlock,
                matchStart = fact.location.startOffset,
                matchEnd = fact.location.endOffset,
                cutoff = cutoff,
                spineIndex = fact.location.spineIndex,
                blockIndex = fact.location.blockIndex,
            )
        }
        if (isCutoffBlock) return ""
        return fact.excerpt
    }

    private fun buildAccessibilitySummary(
        title: String,
        disambig: String,
        firstCit: String,
        count: Int,
        isUkrainian: Boolean,
    ): String = buildList {
        add(title)
        if (disambig.isNotBlank()) add(disambig)
        add(if (isUkrainian) "Перша поява: $firstCit" else "First seen: $firstCit")
        add(if (isUkrainian) "Згадок: $count" else "Mentions: $count")
    }.joinToString(". ")
}
