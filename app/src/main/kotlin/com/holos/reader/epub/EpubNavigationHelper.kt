package com.holos.reader.epub

/**
 * Pure-JVM EPUB navigation helpers for landmarks, printed page-lists, fragment anchor
 * resolution, and strict separation between publisher printed page labels and
 * app-approximated page numbers (#183, #186).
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
     * Finds all [PrintPageEntry] targets matching [query] in document order (case-insensitive, trimmed),
     * preserving duplicate printed labels (e.g. frontmatter vs body or multi-part books).
     */
    fun findPrintedPages(pageList: List<PrintPageEntry>, query: String): List<PrintPageEntry> {
        val norm = query.trim()
        if (norm.isEmpty()) return emptyList()
        return pageList.filter { it.label.trim().equals(norm, ignoreCase = true) }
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

    /**
     * Resolves the start of main content: prefers the `bodymatter` landmark when present,
     * falling back to the first linear spine item when landmarks are absent.
     */
    fun resolveStartOfMainContent(landmarks: List<LandmarkEntry>, spine: List<SpineItem>): Pair<Int, String?>? {
        findLandmarkByType(landmarks, "bodymatter")?.let { lm ->
            return lm.spineIndex to lm.fragment?.takeIf { it.isNotBlank() }
        }
        val firstLinear = spine.firstOrNull { it.linear } ?: spine.firstOrNull() ?: return null
        return firstLinear.index to null
    }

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
                val matching = findPrintedPages(pageList, best.label)
                val ordinal = matching.indexOfFirst { it === best }.let { if (it >= 0) it + 1 else 1 }
                return PageIndicator.Printed(
                    label = best.label,
                    entry = best,
                    duplicateOrdinal = ordinal,
                    duplicateTotal = matching.size.coerceAtLeast(1),
                )
            }
        }
        return PageIndicator.Approximate(
            page = approxPage.coerceAtLeast(1),
            totalPages = approxTotalPages.coerceAtLeast(1),
        )
    }
}
