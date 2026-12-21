package com.holos.reader.epub

/**
 * Pure-JVM EPUB navigation helpers for landmarks, printed page-lists, fragment anchor
 * resolution, and strict separation between publisher printed page labels and
 * app-approximated reflow page numbers (#183, #186).
 */
object EpubNavigationHelper {

    sealed class PageIndicator {
        abstract val isPrintedPage: Boolean

        data class Printed(
            val label: String,
            val entry: PrintPageEntry,
            val duplicateOrdinal: Int = 1,
            val duplicateTotal: Int = 1,
        ) : PageIndicator() {
            override val isPrintedPage: Boolean = true
        }

        data class Approximate(
            val page: Int,
            val totalPages: Int,
        ) : PageIndicator() {
            override val isPrintedPage: Boolean = false
        }

        fun formatDisplay(en: Boolean = false): String = when (this) {
            is Printed -> {
                val prefix = if (en) "p." else "стор."
                if (duplicateTotal > 1) "$prefix $label ($duplicateOrdinal/$duplicateTotal)" else "$prefix $label"
            }
            is Approximate -> "~$page / $totalPages"
        }

        fun formatAccessibilityDescription(en: Boolean = false): String = when (this) {
            is Printed -> {
                val base = if (en) "Printed page $label" else "Друкована сторінка $label"
                if (duplicateTotal > 1) {
                    if (en) "$base, match $duplicateOrdinal of $duplicateTotal"
                    else "$base, збіг $duplicateOrdinal з $duplicateTotal"
                } else {
                    base
                }
            }
            is Approximate -> {
                if (en) "Approximate page $page of $totalPages"
                else "Приблизна сторінка $page з $totalPages"
            }
        }
    }

    /**
     * Returns `(ordinal, total)` (1-based) for [entry] among all entries in [pageList]
     * sharing the same normalized label (trimmed, case-insensitive).
     */
    fun duplicatePositionOf(pageList: List<PrintPageEntry>, entry: PrintPageEntry): Pair<Int, Int> {
        val norm = entry.label.trim()
        val matching = pageList.filter { it.label.trim().equals(norm, ignoreCase = true) }
        if (matching.size <= 1) return 1 to 1
        val refIdx = matching.indexOfFirst { it === entry }
        val idx = if (refIdx >= 0) refIdx else matching.indexOfFirst { it == entry }
        return ((if (idx >= 0) idx + 1 else 1) to matching.size)
    }

    /**
     * Finds all [PrintPageEntry] targets matching [query] exactly (case-insensitive, trimmed),
     * preserving duplicate printed labels in document order.
     */
    fun findPrintedPages(pageList: List<PrintPageEntry>, query: String): List<PrintPageEntry> {
        val norm = query.trim()
        if (norm.isEmpty()) return emptyList()
        return pageList.filter { it.label.trim().equals(norm, ignoreCase = true) }
    }

    /**
     * Filters [pageList] for interactive go-to-page search: blank returns all entries;
     * otherwise exact matches come first, followed by prefix and substring matches.
     */
    fun filterPrintedPages(pageList: List<PrintPageEntry>, query: String): List<PrintPageEntry> {
        val norm = query.trim()
        if (norm.isEmpty()) return pageList
        val exact = ArrayList<PrintPageEntry>()
        val partial = ArrayList<PrintPageEntry>()
        for (entry in pageList) {
            val label = entry.label.trim()
            when {
                label.equals(norm, ignoreCase = true) -> exact.add(entry)
                label.contains(norm, ignoreCase = true) -> partial.add(entry)
            }
        }
        return if (exact.isEmpty()) partial else exact + partial
    }

    /**
     * Finds the first [LandmarkEntry] whose whitespace-separated `epub:type` token list contains [role]
     * (case-insensitive) and resolves to a valid spine index.
     */
    fun findLandmarkByType(landmarks: List<LandmarkEntry>, role: String): LandmarkEntry? {
        val target = role.trim()
        if (target.isEmpty()) return null
        return landmarks.firstOrNull { entry ->
            entry.spineIndex >= 0 && entry.type.split(Regex("\\s+")).any { it.equals(target, ignoreCase = true) }
        }
    }

    /** Returns true if [landmarks] declares a resolvable `bodymatter` target within [chapterCount]. */
    fun hasValidBodymatterLandmark(landmarks: List<LandmarkEntry>, chapterCount: Int): Boolean {
        val lm = findLandmarkByType(landmarks, "bodymatter") ?: return false
        return isValidNavigationTarget(lm.spineIndex, chapterCount)
    }

    /**
     * Resolves the start of main content: prefers the `bodymatter` landmark when present
     * (and within [spine]), falling back to the first linear spine item when landmarks are absent.
     */
    fun resolveStartOfMainContent(landmarks: List<LandmarkEntry>, spine: List<SpineItem>): Pair<Int, String?>? {
        findLandmarkByType(landmarks, "bodymatter")?.let { lm ->
            if (isValidNavigationTarget(lm.spineIndex, spine.size)) {
                return lm.spineIndex to lm.fragment?.takeIf { it.isNotBlank() }
            }
        }
        val firstLinear = spine.firstOrNull { it.linear } ?: spine.firstOrNull() ?: return null
        return firstLinear.index to null
    }

    /** Human-readable localized role badge for an EPUB 3 `epub:type` landmark string. */
    fun landmarkRoleLabel(epubType: String, en: Boolean = false): String? {
        val tokens = epubType.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        for (tok in tokens) {
            when (tok) {
                "bodymatter" -> return if (en) "Main content" else "Основний текст"
                "frontmatter" -> return if (en) "Front matter" else "Вступна частина"
                "backmatter" -> return if (en) "Back matter" else "Заключна частина"
                "toc" -> return if (en) "Table of contents" else "Зміст"
                "cover" -> return if (en) "Cover" else "Обкладинка"
                "titlepage" -> return if (en) "Title page" else "Титульна сторінка"
                "preface" -> return if (en) "Preface" else "Передмова"
                "foreword" -> return if (en) "Foreword" else "Вступне слово"
                "introduction" -> return if (en) "Introduction" else "Вступ"
                "prologue" -> return if (en) "Prologue" else "Пролог"
                "epilogue" -> return if (en) "Epilogue" else "Епілог"
                "footnotes", "endnotes" -> return if (en) "Notes" else "Примітки"
                "glossary" -> return if (en) "Glossary" else "Глосарій"
                "bibliography" -> return if (en) "Bibliography" else "Бібліографія"
                "index" -> return if (en) "Index" else "Покажчик"
                "loi" -> return if (en) "Illustrations" else "Ілюстрації"
                "lot" -> return if (en) "Tables" else "Таблиці"
            }
        }
        return null
    }

    fun isValidNavigationTarget(spineIndex: Int, chapterCount: Int): Boolean =
        chapterCount > 0 && spineIndex in 0 until chapterCount

    /**
     * Resolves a fragment anchor inside [chapter] using exact match first, then case-insensitive
     * lookup in [ParsedChapter.anchorToBlock], then [ReaderBlock.anchorId].
     */
    fun resolveFragmentBlock(chapter: ParsedChapter, fragment: String?): Int? {
        val frag = fragment?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        chapter.anchorToBlock[frag]?.let { return it }
        chapter.anchorToBlock.entries.firstOrNull { it.key.equals(frag, ignoreCase = true) }?.value?.let { return it }
        chapter.blocks.firstOrNull { it.anchorId == frag }?.index?.let { return it }
        chapter.blocks.firstOrNull { it.anchorId.equals(frag, ignoreCase = true) }?.index?.let { return it }
        return null
    }

    data class ResolvedInternalLink(
        val spineIndex: Int,
        val fragment: String?,
        val isSameChapter: Boolean,
        val hasExplicitPath: Boolean = false,
    )

    private val EXTERNAL_SCHEMES = listOf("http:", "https:", "mailto:", "tel:", "javascript:", "data:")

    private fun normalizeRelativePath(baseDir: String, hrefPath: String): String {
        val combined = if (baseDir.isEmpty() || hrefPath.startsWith("/")) {
            hrefPath.trimStart('/')
        } else {
            "$baseDir/$hrefPath"
        }
        val stack = ArrayDeque<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    /**
     * Resolves an internal EPUB/FB2-derived link [rawHref] relative to the active chapter
     * ([currentSpineIndex], [currentChapterHref]) against [spine].
     *
     * Supports same-chapter fragment links (`#fn1`) and cross-file links (`ch_notes.xhtml#n1`,
     * `../notes/endnotes.xhtml#e2`). Returns null for external URIs or unresolvable paths.
     */
    fun resolveInternalLinkTarget(
        rawHref: String,
        currentSpineIndex: Int,
        currentChapterHref: String?,
        spine: List<SpineItem>,
    ): ResolvedInternalLink? {
        val trimmed = rawHref.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        if (EXTERNAL_SCHEMES.any { lower.startsWith(it) }) return null

        val (rawPath, fragment) = EpubStreamingParser.splitRawHref(trimmed)
        if (rawPath.isEmpty()) {
            if (fragment.isNullOrBlank()) return null
            if (currentSpineIndex !in spine.indices) return null
            return ResolvedInternalLink(
                spineIndex = currentSpineIndex,
                fragment = fragment,
                isSameChapter = true,
            )
        }

        val currentDir = currentChapterHref
            ?.takeIf { it.contains('/') }
            ?.substringBeforeLast('/')
            .orEmpty()
        val resolvedPath = normalizeRelativePath(currentDir, rawPath)

        val matched = spine.firstOrNull { normalizeRelativePath("", it.href) == resolvedPath }
            ?: spine.firstOrNull { normalizeRelativePath("", it.href).equals(resolvedPath, ignoreCase = true) }
            ?: run {
                val targetName = resolvedPath.substringAfterLast('/')
                val byName = spine.filter {
                    it.href.substringAfterLast('/').equals(targetName, ignoreCase = true)
                }
                if (byName.size == 1) byName.first() else null
            }
            ?: return null

        return ResolvedInternalLink(
            spineIndex = matched.index,
            fragment = fragment,
            isSameChapter = matched.index == currentSpineIndex,
            hasExplicitPath = true,
        )
    }

    /**
     * Extracts readable footnote preview text starting at [targetBlockIdx] inside [chapter],
     * joining consecutive [BlockType.FOOTNOTE] paragraphs belonging to the same note (until the
     * next anchored note or non-footnote block) and stripping trailing backlink glyphs (`↩`).
     */
    fun extractFootnotePreviewText(chapter: ParsedChapter, targetBlockIdx: Int): String {
        val first = chapter.blocks.getOrNull(targetBlockIdx) ?: return ""
        if (first.type != BlockType.FOOTNOTE) {
            return first.text.trimEnd(' ', '↩').trim()
        }
        val parts = ArrayList<String>()
        var idx = targetBlockIdx
        while (idx < chapter.blocks.size) {
            val blk = chapter.blocks[idx]
            if (idx > targetBlockIdx && (blk.type != BlockType.FOOTNOTE || !blk.anchorId.isNullOrBlank())) {
                break
            }
            val cleaned = blk.text.trimEnd(' ', '↩').trim()
            if (cleaned.isNotEmpty()) parts.add(cleaned)
            idx++
        }
        return parts.joinToString("\n\n")
    }

    fun resolveSameChapterTargetBlock(
        chapter: ParsedChapter,
        resolved: ResolvedInternalLink,
    ): Int? {
        if (!resolved.isSameChapter) return null
        val frag = resolved.fragment?.trim()?.takeIf { it.isNotEmpty() }
        if (frag != null) {
            return resolveFragmentBlock(chapter, frag)
        }
        return if (resolved.hasExplicitPath && chapter.blocks.isNotEmpty()) 0 else null
    }

    fun shouldUseHistoryUndoForBacklink(
        resolved: ResolvedInternalLink?,
        undoTarget: Pair<Int, Int>?,
        sameChapterTargetBlock: Int?,
        blockBacklinkCount: Int,
    ): Boolean {
        if (undoTarget == null) return false
        if (resolved == null) return true
        if (undoTarget.first != resolved.spineIndex) return false
        if (resolved.isSameChapter) {
            return sameChapterTargetBlock == null || sameChapterTargetBlock == undoTarget.second
        }
        return blockBacklinkCount <= 1
    }

    fun findTappedLinkForOffset(
        links: List<InlineLink>,
        offset: Int,
        tolerance: Int = 2,
    ): InlineLink? {
        if (links.isEmpty()) return null
        val exact = links.filter { offset >= it.start && offset < it.end }
        if (exact.isNotEmpty()) {
            return exact.minByOrNull { it.end - it.start }
        }
        val trailingBoundary = links.filter { offset == it.end && it.end > it.start }
        if (trailingBoundary.isNotEmpty()) {
            return trailingBoundary.minByOrNull { it.end - it.start }
        }
        var best: InlineLink? = null
        var bestDist = Int.MAX_VALUE
        for (link in links) {
            val dist = when {
                offset < link.start -> link.start - offset
                offset > link.end -> offset - link.end
                else -> 0
            }
            if (dist <= tolerance && dist < bestDist) {
                bestDist = dist
                best = link
            }
        }
        return best
    }

    fun buildLinkAccessibilityLabels(block: ReaderBlock, en: Boolean): List<String> {
        if (block.links.isEmpty()) return emptyList()
        val textLen = block.text.length
        val baseLabels = block.links.map { link ->
            val rolePrefix = when {
                link.isNoteRef -> if (en) "Open note" else "Відкрити примітку"
                link.isBacklink -> if (en) "Return to text" else "Повернутися до тексту"
                else -> if (en) "Follow link" else "Перейти за посиланням"
            }
            val start = link.start.coerceIn(0, textLen)
            val end = link.end.coerceIn(start, textLen)
            val snippet = block.text.substring(start, end).trim()
                .replace(Regex("\\s+"), " ")
                .let { if (it.length > 36) it.take(35).trimEnd() + "…" else it }
            if (snippet.isNotEmpty()) "$rolePrefix: $snippet" else rolePrefix
        }
        val counts = HashMap<String, Int>()
        for (lbl in baseLabels) counts[lbl] = (counts[lbl] ?: 0) + 1
        val seen = HashMap<String, Int>()
        return baseLabels.map { lbl ->
            if ((counts[lbl] ?: 0) > 1) {
                val n = (seen[lbl] ?: 0) + 1
                seen[lbl] = n
                "$lbl ($n)"
            } else {
                lbl
            }
        }
    }

    /**
     * Resolves the active [PageIndicator] at `(spineIndex, blockIndex)`:
     * returns [PageIndicator.Printed] if a publisher page-list target maps to or precedes [blockIndex]
     * in [spineIndex], otherwise falls back cleanly to [PageIndicator.Approximate] without ever
     * mislabeling an app estimate as a printed page.
     */
    fun resolvePageIndicator(
        pageList: List<PrintPageEntry>,
        spineIndex: Int,
        blockIndex: Int,
        chapter: ParsedChapter,
        approxPage: Int,
        approxTotalPages: Int,
    ): PageIndicator {
        val sameSpine = pageList.filter { it.spineIndex == spineIndex }
        if (sameSpine.isNotEmpty()) {
            var best: PrintPageEntry? = null
            var bestBlock = Int.MIN_VALUE
            for (entry in sameSpine) {
                val targetBlock = if (entry.fragment.isNullOrBlank()) {
                    0
                } else {
                    resolveFragmentBlock(chapter, entry.fragment) ?: continue
                }
                if (targetBlock <= blockIndex && targetBlock >= bestBlock) {
                    best = entry
                    bestBlock = targetBlock
                }
            }
            if (best != null) {
                val (ordinal, total) = duplicatePositionOf(pageList, best)
                return PageIndicator.Printed(
                    label = best.label,
                    entry = best,
                    duplicateOrdinal = ordinal,
                    duplicateTotal = total,
                )
            }
        }
        return PageIndicator.Approximate(
            page = approxPage.coerceAtLeast(1),
            totalPages = approxTotalPages.coerceAtLeast(1),
        )
    }

    /**
     * Formats the reader footer text + TalkBack description so publisher printed pages
     * and dynamic reflow estimates are always clearly distinguished.
     */
    fun formatFooterLabel(
        indicator: PageIndicator,
        approxPage: Int,
        approxTotalPages: Int,
        timeLeftText: String? = null,
        en: Boolean = false,
    ): Pair<String, String> {
        val approx = PageIndicator.Approximate(approxPage.coerceAtLeast(1), approxTotalPages.coerceAtLeast(1))
        val visualBase = when (indicator) {
            is PageIndicator.Printed -> "${indicator.formatDisplay(en)}  ·  ${approx.formatDisplay(en)}"
            is PageIndicator.Approximate -> "${approx.page} / ${approx.totalPages}"
        }
        val visual = if (!timeLeftText.isNullOrBlank()) "$visualBase · $timeLeftText" else visualBase
        val a11yBase = when (indicator) {
            is PageIndicator.Printed -> "${indicator.formatAccessibilityDescription(en)}. ${approx.formatAccessibilityDescription(en)}"
            is PageIndicator.Approximate -> approx.formatAccessibilityDescription(en)
        }
        val a11y = if (!timeLeftText.isNullOrBlank()) "$a11yBase, $timeLeftText" else a11yBase
        return visual to a11y
    }
}
