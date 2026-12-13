package com.holos.reader.epub

import java.util.Locale

/**
 * Pure-Kotlin library organization domain models, deterministic Ukrainian alphabetical collation,
 * series ordering (supporting fractional/missing indices and same-title books), saved views,
 * and active-filter-scoped bulk selection (#191).
 */
data class LibraryCollection(
    val id: String,
    val name: String,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

data class BookUserMetadata(
    val bookId: String,
    val titleOverride: String? = null,
    val authorOverride: String? = null,
    val descriptionOverride: String? = null,
    val seriesName: String? = null,
    val seriesIndex: Double? = null,
    val seriesIndexCleared: Boolean = false,
    val importedSeriesName: String? = null,
    val importedSeriesIndex: Double? = null,
    val updatedAtMs: Long = 0L,
) {
    fun effectiveTitle(importedTitle: String): String =
        titleOverride?.takeIf { it.isNotBlank() } ?: importedTitle

    fun effectiveAuthor(importedAuthor: String): String =
        authorOverride?.takeIf { it.isNotBlank() } ?: importedAuthor

    fun effectiveDescription(importedDescription: String): String =
        descriptionOverride ?: importedDescription

    fun effectiveSeriesName(): String? = when (seriesName) {
        null -> importedSeriesName?.trim()?.takeIf { it.isNotEmpty() }
        else -> seriesName.trim().takeIf { it.isNotEmpty() }
    }

    fun effectiveSeriesIndex(): Double? = when {
        seriesIndexCleared -> null
        seriesName != null && seriesName.isBlank() -> null
        seriesIndex != null -> seriesIndex
        else -> importedSeriesIndex
    }

    fun hasUserEdits(): Boolean =
        titleOverride != null ||
            authorOverride != null ||
            descriptionOverride != null ||
            seriesName != null ||
            seriesIndex != null ||
            seriesIndexCleared

    fun withRefreshedImportedSeries(newImportedName: String?, newImportedIndex: Double?): BookUserMetadata =
        copy(
            importedSeriesName = newImportedName?.trim()?.takeIf { it.isNotEmpty() },
            importedSeriesIndex = newImportedIndex?.takeIf { it.isFinite() && it >= 0.0 },
        )

    fun clearUserOverrides(nowMs: Long = System.currentTimeMillis()): BookUserMetadata =
        copy(
            titleOverride = null,
            authorOverride = null,
            descriptionOverride = null,
            seriesName = null,
            seriesIndex = null,
            seriesIndexCleared = false,
            updatedAtMs = nowMs,
        )
}

data class SavedLibraryView(
    val id: String,
    val name: String,
    val searchQuery: String = "",
    val statusFilter: String = "ALL",
    val collectionId: String? = null,
    val seriesFilter: String? = null,
    val sortBy: String = LibrarySortMode.RECENT,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    fun matchesQuery(query: LibraryQuerySpec): Boolean =
        searchQuery.trim() == query.searchQuery.trim() &&
            statusFilter == query.statusFilter &&
            collectionId == query.collectionId &&
            seriesFilter == query.seriesFilter &&
            sortBy == query.sortBy

    companion object {
        fun resolveActiveId(
            views: List<SavedLibraryView>,
            persistedActiveId: String?,
            currentQuery: LibraryQuerySpec,
        ): String? {
            if (persistedActiveId.isNullOrBlank()) return null
            val active = views.firstOrNull { it.id == persistedActiveId } ?: return null
            return if (active.matchesQuery(currentQuery)) active.id else null
        }
    }
}

data class LibraryQuerySpec(
    val searchQuery: String = "",
    val sortBy: String = LibrarySortMode.RECENT,
    val statusFilter: String = "ALL",
    val collectionId: String? = null,
    val seriesFilter: String? = null,
)

object LibrarySortMode {
    const val RECENT = "RECENT"
    const val TITLE = "TITLE"
    const val AUTHOR = "AUTHOR"
    const val SERIES = "SERIES"
    const val PROGRESS = "PROGRESS"
    const val ADDED = "ADDED"

    val ALL: List<String> = listOf(RECENT, TITLE, AUTHOR, SERIES, PROGRESS, ADDED)
}

object LibraryTagUtils {
    /**
     * Parses comma-separated tags, trimming whitespace, dropping blanks, and deduplicating
     * case-insensitively while preserving first-seen order and casing.
     */
    fun parseTags(raw: String): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (part in raw.split(',')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            if (seen.add(trimmed.lowercase(Locale.ROOT))) {
                out.add(trimmed)
            }
        }
        return out
    }

    /**
     * Unions normalized [tagsToAdd] into [existingTags], preserving existing tag order and
     * ignoring blanks and case-insensitive duplicates. Returns null when [tagsToAdd] contains
     * no non-blank tags (so callers perform no write).
     */
    fun mergeAddedTags(existingTags: String, tagsToAdd: String): String? {
        val additions = parseTags(tagsToAdd)
        if (additions.isEmpty()) return null
        val merged = ArrayList<String>()
        val seen = HashSet<String>()
        for (tag in parseTags(existingTags)) {
            if (seen.add(tag.lowercase(Locale.ROOT))) {
                merged.add(tag)
            }
        }
        for (tag in additions) {
            if (seen.add(tag.lowercase(Locale.ROOT))) {
                merged.add(tag)
            }
        }
        return merged.joinToString(", ")
    }
}

object SeriesIndexFormatter {
    sealed class ParseResult {
        data object Blank : ParseResult()
        data class Valid(val value: Double) : ParseResult()
        data object Invalid : ParseResult()
    }

    fun parseInput(raw: String?): ParseResult {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ParseResult.Blank
        val value = parse(trimmed)
        return if (value != null) ParseResult.Valid(value) else ParseResult.Invalid
    }

    fun parse(raw: String?): Double? {
        val cleaned = raw?.trim()?.replace(',', '.')?.takeIf { it.isNotEmpty() } ?: return null
        val value = cleaned.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < 0.0) return null
        return value
    }

    fun format(index: Double?): String? {
        if (index == null || !index.isFinite() || index < 0.0) return null
        val asLong = index.toLong()
        if (index == asLong.toDouble()) return asLong.toString()
        val formatted = String.format(Locale.US, "%.4f", index)
            .trimEnd('0')
            .trimEnd('.')
        return formatted.ifEmpty { "0" }
    }

    fun formatSeriesBadge(seriesName: String?, seriesIndex: Double?): String? {
        val name = seriesName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val idx = format(seriesIndex)
        return if (idx != null) "$name #$idx" else name
    }
}

/**
 * Deterministic Ukrainian alphabetical collation independent of host JVM/Android ICU tables.
 * Orders Ukrainian Cyrillic strictly as:
 * А Б В Г Ґ Д Е Є Ж З И І Ї Й К Л М Н О П Р С Т У Ф Х Ц Ч Ш Щ Ь Ю Я
 * (case-insensitive primary comparison with deterministic tie-breaking).
 */
object UkrainianCollation : Comparator<String> {
    private val UK_ORDER: Map<Char, Int> = buildMap {
        val alphabet = listOf(
            'а', 'б', 'в', 'г', 'ґ', 'д', 'е', 'є', 'ж', 'з', 'и', 'і', 'ї', 'й',
            'к', 'л', 'м', 'н', 'о', 'п', 'р', 'с', 'т', 'у', 'ф', 'х', 'ц', 'ч',
            'ш', 'щ', 'ь', 'ю', 'я',
        )
        // Spread by 10 so non-Ukrainian Cyrillic letters can slot cleanly without shifting Ukrainian letters.
        alphabet.forEachIndexed { idx, ch -> put(ch, (idx + 1) * 10) }
        put('ё', 75) // after е (70), before є (80)
        put('ы', 115) // after и (110), before і (120)
        put('э', 85) // after є (80), before ж (90)
        put('ъ', 315) // after ь (310), before ю (320)
    }

    private fun isIgnorableApostrophe(ch: Char): Boolean =
        ch == '\'' || ch == '\u2019' || ch == '\u02BC' || ch == '`'

    private fun charWeight(ch: Char): Int {
        val lower = ch.lowercaseChar()
        UK_ORDER[lower]?.let { return 0x1000 + it }
        if (lower in '0'..'9') return 0x0100 + (lower.code - '0'.code)
        if (lower in 'a'..'z') return 0x2000 + (lower.code - 'a'.code)
        if (ch.isWhitespace()) return 0x0010
        return 0x3000 + lower.code
    }

    override fun compare(a: String?, b: String?): Int {
        val s1 = a.orEmpty().trim()
        val s2 = b.orEmpty().trim()
        if (s1 == s2) return 0

        var i = 0
        var j = 0
        while (i < s1.length || j < s2.length) {
            while (i < s1.length && isIgnorableApostrophe(s1[i])) i++
            while (j < s2.length && isIgnorableApostrophe(s2[j])) j++
            if (i >= s1.length || j >= s2.length) break
            val w1 = charWeight(s1[i])
            val w2 = charWeight(s2[j])
            if (w1 != w2) return w1.compareTo(w2)
            i++
            j++
        }
        // Remaining non-ignorable characters
        var rem1 = 0
        while (i < s1.length) { if (!isIgnorableApostrophe(s1[i])) rem1++; i++ }
        var rem2 = 0
        while (j < s2.length) { if (!isIgnorableApostrophe(s2[j])) rem2++; j++ }
        if (rem1 != rem2) return rem1.compareTo(rem2)

        // Deterministic secondary tie-breaker
        return s1.compareTo(s2)
    }
}

object LibrarySortAndFilter {
    fun filterAndSort(books: List<BookRecord>, query: LibraryQuerySpec): List<BookRecord> {
        val q = query.searchQuery.trim()
        val status = query.statusFilter.ifBlank { "ALL" }
        val colId = query.collectionId?.trim()?.takeIf { it.isNotEmpty() }
        val series = query.seriesFilter?.trim()?.takeIf { it.isNotEmpty() }

        val filtered = books.filter { b ->
            if (status != "ALL" && !b.status.code.equals(status, ignoreCase = true)) return@filter false
            if (colId != null && colId !in b.collectionIds) return@filter false
            if (series != null) {
                val bookSeries = b.seriesName?.trim()
                if (bookSeries == null || !bookSeries.equals(series, ignoreCase = true)) return@filter false
            }
            if (q.isNotEmpty()) {
                val hit = b.title.contains(q, ignoreCase = true) ||
                    b.author.contains(q, ignoreCase = true) ||
                    b.tags.contains(q, ignoreCase = true) ||
                    (b.seriesName?.contains(q, ignoreCase = true) == true) ||
                    b.importedTitle.contains(q, ignoreCase = true) ||
                    b.importedAuthor.contains(q, ignoreCase = true)
                if (!hit) return@filter false
            }
            true
        }

        return sort(filtered, query.sortBy)
    }

    fun sort(books: List<BookRecord>, sortBy: String): List<BookRecord> = when (sortBy) {
        LibrarySortMode.TITLE -> books.sortedWith(TITLE_COMPARATOR)
        LibrarySortMode.AUTHOR -> books.sortedWith(AUTHOR_COMPARATOR)
        LibrarySortMode.SERIES -> books.sortedWith(SERIES_COMPARATOR)
        LibrarySortMode.PROGRESS -> books.sortedWith(PROGRESS_COMPARATOR)
        LibrarySortMode.ADDED -> books.sortedWith(ADDED_COMPARATOR)
        else -> books.sortedWith(RECENT_COMPARATOR)
    }

    /**
     * Resolves the exact book IDs a bulk action may mutate under the currently active filter.
     * Any selected book hidden by a filter/search change is excluded.
     */
    fun resolveEffectiveBulkSelection(selectedIds: Set<String>, visibleBooks: List<BookRecord>): List<String> {
        if (selectedIds.isEmpty() || visibleBooks.isEmpty()) return emptyList()
        return visibleBooks.mapNotNull { book -> book.id.takeIf { it in selectedIds } }
    }

    private fun compareSeriesIndex(a: Double?, b: Double?): Int = when {
        a != null && b != null -> a.compareTo(b)
        a != null -> -1 // numbered volumes come before unnumbered entries
        b != null -> 1
        else -> 0
    }

    private fun compareBookTieBreak(a: BookRecord, b: BookRecord): Int {
        UkrainianCollation.compare(a.title, b.title).let { if (it != 0) return it }
        UkrainianCollation.compare(a.author, b.author).let { if (it != 0) return it }
        a.addedAtMs.compareTo(b.addedAtMs).let { if (it != 0) return it }
        return a.id.compareTo(b.id)
    }

    val TITLE_COMPARATOR: Comparator<BookRecord> = Comparator { a, b ->
        UkrainianCollation.compare(a.title, b.title).let { if (it != 0) return@Comparator it }
        compareSeriesIndex(a.seriesIndex, b.seriesIndex).let { if (it != 0) return@Comparator it }
        compareBookTieBreak(a, b)
    }

    val AUTHOR_COMPARATOR: Comparator<BookRecord> = Comparator { a, b ->
        UkrainianCollation.compare(a.author, b.author).let { if (it != 0) return@Comparator it }
        compareSeriesPart(a, b).let { if (it != 0) return@Comparator it }
        compareBookTieBreak(a, b)
    }

    val SERIES_COMPARATOR: Comparator<BookRecord> = Comparator { a, b ->
        compareSeriesPart(a, b).let { if (it != 0) return@Comparator it }
        compareBookTieBreak(a, b)
    }

    private fun compareSeriesPart(a: BookRecord, b: BookRecord): Int {
        val sa = a.seriesName?.trim()?.takeIf { it.isNotEmpty() }
        val sb = b.seriesName?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            sa != null && sb != null -> {
                val byName = UkrainianCollation.compare(sa, sb)
                if (byName != 0) byName else compareSeriesIndex(a.seriesIndex, b.seriesIndex)
            }
            sa != null -> -1 // books in a series precede standalone books
            sb != null -> 1
            else -> 0
        }
    }

    val PROGRESS_COMPARATOR: Comparator<BookRecord> = Comparator { a, b ->
        val pa = a.lastChapterIndex.toDouble() / a.chapterCount.coerceAtLeast(1)
        val pb = b.lastChapterIndex.toDouble() / b.chapterCount.coerceAtLeast(1)
        pb.compareTo(pa).let { if (it != 0) return@Comparator it }
        compareBookTieBreak(a, b)
    }

    val ADDED_COMPARATOR: Comparator<BookRecord> = Comparator { a, b ->
        b.addedAtMs.compareTo(a.addedAtMs).let { if (it != 0) return@Comparator it }
        a.id.compareTo(b.id)
    }

    val RECENT_COMPARATOR: Comparator<BookRecord> = Comparator { a, b ->
        val ra = maxOf(a.lastReadAtMs, a.addedAtMs)
        val rb = maxOf(b.lastReadAtMs, b.addedAtMs)
        rb.compareTo(ra).let { if (it != 0) return@Comparator it }
        a.id.compareTo(b.id)
    }
}
