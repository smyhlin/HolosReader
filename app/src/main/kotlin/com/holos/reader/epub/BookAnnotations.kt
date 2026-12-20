package com.holos.reader.epub

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.holos.reader.util.BoundedJson
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class AnnotationKind(val code: String) {
    HIGHLIGHT("HIGHLIGHT"),
    NOTE("NOTE");

    companion object {
        fun fromCode(code: String?): AnnotationKind =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: HIGHLIGHT
    }
}

enum class AnnotationStyle(val code: String, val labelUk: String, val labelEn: String) {
    HIGHLIGHT("highlight", "Виділення", "Highlight"),
    UNDERLINE("underline", "Підкреслення", "Underline"),
    SQUIGGLY("squiggly", "Хвилясте підкреслення", "Wavy underline");

    companion object {
        fun fromColorSpec(spec: String?): AnnotationStyle {
            val suffix = spec?.substringAfter('|', "")?.trim().orEmpty()
            return entries.firstOrNull { it.code.equals(suffix, ignoreCase = true) } ?: HIGHLIGHT
        }

        fun encode(colorHex: String, style: AnnotationStyle): String {
            val base = AnnotationColor.fromHex(colorHex).hex
            return if (style == HIGHLIGHT) base else "$base|${style.code}"
        }
    }
}

enum class AnnotationColor(val hex: String, val fillArgb: Int, val labelUk: String, val labelEn: String) {
    YELLOW("#FDE047", 0x55FDE047, "Жовтий", "Yellow"),
    GREEN("#86EFAC", 0x5586EFAC, "Зелений", "Green"),
    BLUE("#93C5FD", 0x5593C5FD, "Блакитний", "Blue"),
    PINK("#F9A8D4", 0x55F9A8D4, "Рожевий", "Pink"),
    VIOLET("#C4B5FD", 0x55C4B5FD, "Фіолетовий", "Violet");

    val solidArgb: Int get() = fillArgb or 0xFF000000.toInt()

    companion object {
        fun fromHex(hex: String?): AnnotationColor {
            val base = hex?.substringBefore('|')?.trim()
            return entries.firstOrNull { it.hex.equals(base, ignoreCase = true) } ?: YELLOW
        }
    }
}

data class BookAnnotation(
    val id: Long = 0L,
    val bookId: String,
    val kind: AnnotationKind = AnnotationKind.HIGHLIGHT,
    val colorHex: String = AnnotationColor.YELLOW.hex,
    val noteText: String = "",
    val quote: String,
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val locatorJson: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
) {
    fun color(): AnnotationColor = AnnotationColor.fromHex(colorHex)
    fun style(): AnnotationStyle = AnnotationStyle.fromColorSpec(colorHex)
    fun locator(): PublicationLocator? = PublicationLocator.fromJson(locatorJson)
}

data class ResolvedChapterAnnotation(
    val annotation: BookAnnotation,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val relocated: Boolean = false,
    val resolutionReason: String? = null,
)

/**
 * Pure text-range helpers for ergonomic highlight/note selection, word/sentence snapping,
 * and hit-testing without mid-word truncation.
 */
object AnnotationSelection {
    data class TextRange(val start: Int, val end: Int) {
        val length: Int get() = (end - start).coerceAtLeast(0)
        fun isNotEmpty(): Boolean = end > start
    }

    private fun isCombiningMark(c: Char): Boolean =
        Character.getType(c).toByte() == Character.NON_SPACING_MARK

    private fun isWordChar(c: Char): Boolean =
        c.isLetterOrDigit() || isCombiningMark(c) || c == '\'' || c == '’' || c == 'ʼ' || c == '-'

    /**
     * Clamps [rawStart, rawEnd) to safe UTF-16 boundaries and trims outer whitespace.
     */
    fun normalizeUserRange(text: String, rawStart: Int, rawEnd: Int): TextRange? {
        if (text.isEmpty()) return null
        val lo = minOf(rawStart, rawEnd).coerceIn(0, text.length)
        val hi = maxOf(rawStart, rawEnd).coerceIn(lo, text.length)
        var s = PublicationLocatorResolver.clampToSafeUtf16Boundary(text, lo, expandForward = false)
        var e = PublicationLocatorResolver.clampToSafeUtf16Boundary(text, hi, expandForward = true)
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return if (e > s) TextRange(s, e) else null
    }

    /**
     * Returns the trimmed full paragraph range without arbitrary mid-word truncation.
     */
    fun paragraphRange(text: String): TextRange {
        return normalizeUserRange(text, 0, text.length) ?: TextRange(0, text.length)
    }

    /**
     * Finds the word containing [offset] (or nearest word within 2 characters).
     */
    fun wordRangeAt(text: String, offset: Int): TextRange? {
        if (text.isEmpty()) return null
        val clamped = offset.coerceIn(0, text.length - 1)
        var anchor = clamped
        if (!isWordChar(text[anchor])) {
            val candidates = intArrayOf(clamped - 1, clamped + 1, clamped - 2, clamped + 2)
            val found = candidates.firstOrNull { it in text.indices && isWordChar(text[it]) } ?: return null
            anchor = found
        }
        var s = anchor
        var e = anchor + 1
        while (s > 0 && isWordChar(text[s - 1])) s--
        while (e < text.length && isWordChar(text[e])) e++
        // Trim stray leading/trailing hyphens or apostrophes
        while (s < e && !text[s].isLetterOrDigit()) s++
        while (e > s && !text[e - 1].isLetterOrDigit() && !isCombiningMark(text[e - 1])) e--
        return normalizeUserRange(text, s, e)
    }

    /**
     * Finds the sentence containing [offset], respecting ellipses, closing quotes/brackets,
     * and line breaks. Never cuts mid-word.
     */
    fun sentenceRangeAt(text: String, offset: Int): TextRange {
        if (text.isEmpty()) return TextRange(0, 0)
        val clamped = offset.coerceIn(0, text.length - 1)
        val boundaries = ArrayList<TextRange>()
        var segStart = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val isNewline = ch == '\n'
            val isTerminal = ch == '.' || ch == '!' || ch == '?' || ch == '…'
            if (isNewline) {
                normalizeUserRange(text, segStart, i)?.let { boundaries.add(it) }
                segStart = i + 1
                i++
                continue
            }
            if (isTerminal) {
                var end = i + 1
                // Consume consecutive punctuation (?!, ..., !!)
                while (end < text.length && (text[end] == '.' || text[end] == '!' || text[end] == '?' || text[end] == '…')) {
                    end++
                }
                // Consume closing quotes or brackets immediately following punctuation
                while (end < text.length && text[end] in charArrayOf('"', '»', '”', '“', ')', ']', '’')) {
                    end++
                }
                val isEllipsis = (ch == '…') || (end - i >= 2 && text[i] == '.' && text[i + 1] == '.')
                var nextNonWs = end
                while (nextNonWs < text.length && text[nextNonWs].isWhitespace()) nextNonWs++
                val ellipsisContinuesLowercase = isEllipsis && nextNonWs < text.length && text[nextNonWs].isLowerCase()
                val nextIsBoundary = (end >= text.length || text[end].isWhitespace()) && !ellipsisContinuesLowercase
                if (nextIsBoundary) {
                    normalizeUserRange(text, segStart, end)?.let { boundaries.add(it) }
                    segStart = end
                }
                i = end
                continue
            }
            i++
        }
        if (segStart < text.length) {
            normalizeUserRange(text, segStart, text.length)?.let { boundaries.add(it) }
        }
        if (boundaries.isEmpty()) return paragraphRange(text)
        // Exact containment first
        boundaries.firstOrNull { clamped in it.start until it.end }?.let { return it }
        // Nearest sentence to tap offset
        return boundaries.minByOrNull { seg ->
            when {
                clamped < seg.start -> seg.start - clamped
                clamped >= seg.end -> clamped - seg.end + 1
                else -> 0
            }
        } ?: paragraphRange(text)
    }

    /**
     * Picks a smart initial highlight range: the sentence under [tapOffset] when available,
     * otherwise the full trimmed paragraph (never chopping mid-word).
     */
    fun defaultSelectionRange(text: String, tapOffset: Int?): TextRange {
        if (text.isEmpty()) return TextRange(0, 0)
        return if (tapOffset != null) sentenceRangeAt(text, tapOffset) else paragraphRange(text)
    }

    /**
     * Hit-tests resolved chapter annotations in a block for a tapped character offset.
     * Prefers exact containment and narrower (more specific) spans when highlights overlap.
     */
    fun findMatchingSpan(
        spans: List<ResolvedChapterAnnotation>,
        charOffset: Int,
        tolerance: Int = 1,
    ): ResolvedChapterAnnotation? {
        if (spans.isEmpty() || charOffset < 0) return null
        val exact = spans.filter { charOffset in it.startOffset until it.endOffset }
        if (exact.isNotEmpty()) {
            return exact.minByOrNull { it.endOffset - it.startOffset }
        }
        val tol = tolerance.coerceAtLeast(0)
        val near = spans.filter { charOffset in (it.startOffset - tol)..(it.endOffset - 1 + tol) }
        return near.minByOrNull { it.endOffset - it.startOffset }
    }

    /**
     * Detects whether an existing annotation already covers the exact same [startOffset, endOffset) range.
     */
    fun findDuplicateRangeAnnotation(
        spans: List<ResolvedChapterAnnotation>,
        startOffset: Int,
        endOffset: Int,
    ): BookAnnotation? = spans.firstOrNull {
        it.startOffset == startOffset && it.endOffset == endOffset
    }?.annotation
}

enum class AnnotationResolutionKind {
    EXACT,
    RELOCATED,
    AMBIGUOUS,
    UNRESOLVED,
}

data class AnnotationAnchorStatus(
    val annotation: BookAnnotation,
    val kind: AnnotationResolutionKind,
    val resolvedSpineIndex: Int?,
    val resolvedBlockIndex: Int?,
    val startOffset: Int,
    val endOffset: Int,
    val reason: String? = null,
)

/**
 * Resolves persisted book annotations onto a chapter's parsed blocks using revision-safe
 * [PublicationLocator]s so shifted editions re-anchor accurately and unresolved annotations
 * never paint bogus spans on unrelated paragraphs.
 */
object ChapterAnnotationResolver {

    fun resolveForChapter(
        bookId: String,
        contentSha256: String?,
        spine: List<SpineItem>,
        targetSpineIndex: Int,
        blocks: List<ReaderBlock>,
        allBookAnnotations: List<BookAnnotation>,
    ): Map<Int, List<ResolvedChapterAnnotation>> {
        if (blocks.isEmpty() || allBookAnnotations.isEmpty()) return emptyMap()
        val targetHref = spine.getOrNull(targetSpineIndex)?.href
        val out = LinkedHashMap<Int, MutableList<ResolvedChapterAnnotation>>()

        for (ann in allBookAnnotations) {
            val loc = ann.locator()
            if (loc != null) {
                val relevantChapter = ann.spineIndex == targetSpineIndex ||
                    (!targetHref.isNullOrEmpty() && loc.spineHref == targetHref)
                if (!relevantChapter) continue
                val res = PublicationLocatorResolver.resolve(
                    locator = loc,
                    currentPublicationId = bookId,
                    currentContentSha256 = contentSha256,
                    spine = spine,
                    chapterBlocksProvider = { idx -> if (idx == targetSpineIndex) blocks else emptyList() },
                )
                when (res) {
                    is LocatorResolution.Exact -> if (res.spineIndex == targetSpineIndex && res.endOffset > res.startOffset) {
                        out.getOrPut(res.blockIndex) { ArrayList() }.add(
                            ResolvedChapterAnnotation(ann, res.blockIndex, res.startOffset, res.endOffset, relocated = false),
                        )
                    }
                    is LocatorResolution.Relocated -> if (res.spineIndex == targetSpineIndex && res.endOffset > res.startOffset) {
                        out.getOrPut(res.blockIndex) { ArrayList() }.add(
                            ResolvedChapterAnnotation(ann, res.blockIndex, res.startOffset, res.endOffset, relocated = true, resolutionReason = res.reason),
                        )
                    }
                    is LocatorResolution.Ambiguous, is LocatorResolution.Unresolved -> {
                        // Keep unresolved/ambiguous annotations visible in AnnotationsDialog with
                        // their original quote & context rather than painting on a wrong block.
                    }
                }
            } else if (ann.spineIndex == targetSpineIndex) {
                val block = blocks.firstOrNull { it.index == ann.blockIndex } ?: continue
                val text = block.text
                if (text.isEmpty()) continue
                val safeStart = PublicationLocatorResolver.clampToSafeUtf16Boundary(text, ann.startOffset, expandForward = false)
                val safeEnd = PublicationLocatorResolver.clampToSafeUtf16Boundary(text, ann.endOffset, expandForward = true)
                if (ann.quote.isBlank()) {
                    if (safeEnd > safeStart) {
                        out.getOrPut(block.index) { ArrayList() }.add(
                            ResolvedChapterAnnotation(ann, block.index, safeStart, safeEnd, relocated = false),
                        )
                    }
                } else if (safeEnd > safeStart && text.substring(safeStart, safeEnd) == ann.quote) {
                    out.getOrPut(block.index) { ArrayList() }.add(
                        ResolvedChapterAnnotation(ann, block.index, safeStart, safeEnd, relocated = false),
                    )
                } else {
                    val found = text.indexOf(ann.quote)
                    if (found >= 0) {
                        out.getOrPut(block.index) { ArrayList() }.add(
                            ResolvedChapterAnnotation(ann, block.index, found, found + ann.quote.length, relocated = true, resolutionReason = "legacy_quote_relocated"),
                        )
                    }
                }
            }
        }
        return out
    }

    fun inspectBookAnnotations(
        bookId: String,
        contentSha256: String?,
        spine: List<SpineItem>,
        allBookAnnotations: List<BookAnnotation>,
        chapterBlocksProvider: (Int) -> List<ReaderBlock>,
    ): List<AnnotationAnchorStatus> {
        val blockCache = HashMap<Int, List<ReaderBlock>>()
        fun blocksFor(idx: Int): List<ReaderBlock> = blockCache.getOrPut(idx) { chapterBlocksProvider(idx) }
        return allBookAnnotations.map { ann ->
            val loc = ann.locator()
            if (loc != null) {
                when (val res = PublicationLocatorResolver.resolve(loc, bookId, contentSha256, spine, ::blocksFor)) {
                    is LocatorResolution.Exact -> AnnotationAnchorStatus(
                        ann, AnnotationResolutionKind.EXACT, res.spineIndex, res.blockIndex, res.startOffset, res.endOffset,
                    )
                    is LocatorResolution.Relocated -> AnnotationAnchorStatus(
                        ann, AnnotationResolutionKind.RELOCATED, res.spineIndex, res.blockIndex, res.startOffset, res.endOffset, res.reason,
                    )
                    is LocatorResolution.Ambiguous -> {
                        val first = res.candidates.firstOrNull()
                        AnnotationAnchorStatus(
                            ann, AnnotationResolutionKind.AMBIGUOUS, first?.spineIndex, first?.blockIndex,
                            first?.startOffset ?: ann.startOffset, first?.endOffset ?: ann.endOffset, "ambiguous_${res.candidates.size}",
                        )
                    }
                    is LocatorResolution.Unresolved -> AnnotationAnchorStatus(
                        ann, AnnotationResolutionKind.UNRESOLVED, null, null, ann.startOffset, ann.endOffset, res.reason,
                    )
                }
            } else {
                val blocks = blocksFor(ann.spineIndex)
                val block = blocks.firstOrNull { it.index == ann.blockIndex }
                if (block != null && (ann.quote.isBlank() || block.text.contains(ann.quote))) {
                    AnnotationAnchorStatus(
                        ann, AnnotationResolutionKind.EXACT, ann.spineIndex, ann.blockIndex, ann.startOffset, ann.endOffset,
                    )
                } else {
                    AnnotationAnchorStatus(
                        ann, AnnotationResolutionKind.UNRESOLVED, null, null, ann.startOffset, ann.endOffset, "legacy_missing",
                    )
                }
            }
        }
    }
}

/**
 * Generation-bound chapter annotation state (#215).
 * Ensures rapid chapter switches and stale background loads never paint another chapter's
 * annotations onto a recycled or same-index block (e.g. Chapter A/block 0 -> Chapter B/block 0 -> cold A/block 0).
 */
class ChapterAnnotationState {
    private val lock = Any()
    private var committedBookId: String? = null
    private var committedSpineIndex: Int = -1
    private var committedChapterGen: Long = -1L
    private var committedRefreshGen: Long = -1L
    private var resolvedByBlock: Map<Int, List<ResolvedChapterAnnotation>> = emptyMap()

    fun tryCommit(
        bookId: String,
        spineIndex: Int,
        chapterGen: Long,
        expectedChapterGen: Long,
        refreshGen: Long = 0L,
        expectedRefreshGen: Long = refreshGen,
        resolved: Map<Int, List<ResolvedChapterAnnotation>>,
    ): Boolean = synchronized(lock) {
        if (chapterGen != expectedChapterGen) return false
        if (refreshGen != expectedRefreshGen) return false
        if (chapterGen < committedChapterGen) return false
        if (chapterGen == committedChapterGen && refreshGen < committedRefreshGen) return false
        committedBookId = bookId
        committedSpineIndex = spineIndex
        committedChapterGen = chapterGen
        committedRefreshGen = refreshGen
        resolvedByBlock = resolved
        true
    }

    fun spansForBlock(bookId: String?, spineIndex: Int, blockIndex: Int): List<ResolvedChapterAnnotation> = synchronized(lock) {
        if (bookId == null || bookId != committedBookId || spineIndex != committedSpineIndex) {
            return emptyList()
        }
        resolvedByBlock[blockIndex].orEmpty()
    }

    fun currentChapterKey(): Pair<String?, Int> = synchronized(lock) { committedBookId to committedSpineIndex }

    fun clear() = synchronized(lock) {
        committedBookId = null
        committedSpineIndex = -1
        resolvedByBlock = emptyMap()
    }
}

/**
 * R718: Recovers the full selection quote from a validated [PublicationLocator] when a synced
 * preview quote was truncated at the 512 UTF-16 wire boundary (including surrogate-pair splits).
 */
object AnnotationQuoteRecovery {
    fun recoverFullQuote(
        quote: String,
        startOffset: Int,
        endOffset: Int,
        locatorJson: String?,
    ): String {
        if (startOffset < 0 || endOffset <= startOffset || locatorJson.isNullOrBlank()) return quote
        val expectedLen = endOffset - startOffset
        if (quote.length >= expectedLen) return quote
        val loc = PublicationLocator.fromJson(locatorJson) ?: return quote
        val locQuote = loc.quote ?: return quote
        if (locQuote.length != expectedLen) return quote
        if (loc.startOffset != null && loc.startOffset != startOffset) return quote
        if (loc.endOffset != null && loc.endOffset != endOffset) return quote
        if (quote.isEmpty()) return quote
        if (locQuote.startsWith(quote)) return locQuote
        if (quote.length >= 2 && Character.isHighSurrogate(locQuote[quote.length - 1])) {
            val trimmed = quote.dropLast(1)
            if (trimmed.isNotEmpty() && locQuote.startsWith(trimmed)) return locQuote
        }
        return quote
    }
}

object AnnotationStore {
    internal const val COLUMNS =
        "id, book_id, kind, color_hex, note_text, quote, spine_idx, block_idx, start_offset, end_offset, locator_json, created_at, updated_at"

    internal fun readRow(c: Cursor): BookAnnotation = BookAnnotation(
        c.getLong(0), c.getString(1), AnnotationKind.fromCode(c.getString(2)),
        c.getString(3), c.getString(4), c.getString(5), c.getInt(6), c.getInt(7),
        c.getInt(8), c.getInt(9), c.getString(10), c.getLong(11), c.getLong(12),
    )

    fun createTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS annotations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'HIGHLIGHT',
                color_hex TEXT NOT NULL DEFAULT '#FDE047',
                note_text TEXT NOT NULL DEFAULT '',
                quote TEXT NOT NULL,
                spine_idx INTEGER NOT NULL,
                block_idx INTEGER NOT NULL,
                start_offset INTEGER NOT NULL DEFAULT 0,
                end_offset INTEGER NOT NULL DEFAULT 0,
                locator_json TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ann_book_spine ON annotations(book_id, spine_idx, block_idx)")
    }

    fun insert(db: SQLiteDatabase, ann: BookAnnotation): Long {
        val created = ann.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val updated = ann.updatedAtMs.takeIf { it > 0L } ?: created
        return db.insert("annotations", null, valuesFor(ann, created, updated))
    }

    internal fun valuesFor(
        ann: BookAnnotation,
        createdAtMs: Long = ann.createdAtMs,
        updatedAtMs: Long = ann.updatedAtMs,
    ): ContentValues = ContentValues().apply {
        put("book_id", ann.bookId)
        put("kind", ann.kind.code)
        put("color_hex", ann.colorHex)
        put("note_text", ann.noteText)
        put("quote", ann.quote)
        put("spine_idx", ann.spineIndex)
        put("block_idx", ann.blockIndex)
        put("start_offset", ann.startOffset)
        put("end_offset", ann.endOffset)
        put("locator_json", ann.locatorJson)
        put("created_at", createdAtMs)
        put("updated_at", updatedAtMs)
    }

    fun getById(db: SQLiteDatabase, id: Long): BookAnnotation? =
        query(db, "SELECT $COLUMNS FROM annotations WHERE id=? LIMIT 1", arrayOf(id.toString())).firstOrNull()

    fun update(db: SQLiteDatabase, id: Long, colorHex: String, noteText: String, updatedAtMs: Long = System.currentTimeMillis()) {
        updateReturningCount(db, id, colorHex, noteText, updatedAtMs)
    }

    fun updateReturningCount(
        db: SQLiteDatabase,
        id: Long,
        colorHex: String,
        noteText: String,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Int {
        val kind = if (noteText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
        return db.update("annotations", ContentValues().apply {
            put("kind", kind.code)
            put("color_hex", colorHex)
            put("note_text", noteText)
            put("updated_at", updatedAtMs)
        }, "id=?", arrayOf(id.toString()))
    }

    fun delete(db: SQLiteDatabase, id: Long) { deleteReturningCount(db, id) }
    fun deleteReturningCount(db: SQLiteDatabase, id: Long): Int = db.delete("annotations", "id=?", arrayOf(id.toString()))
    fun clearForBook(db: SQLiteDatabase, bookId: String) { db.delete("annotations", "book_id=?", arrayOf(bookId)) }

    fun listAll(db: SQLiteDatabase): List<BookAnnotation> = query(
        db,
        "SELECT $COLUMNS FROM annotations ORDER BY book_id ASC, spine_idx ASC, block_idx ASC, start_offset ASC, created_at ASC",
        emptyArray(),
    )

    fun listForBook(db: SQLiteDatabase, bookId: String): List<BookAnnotation> = query(
        db,
        "SELECT $COLUMNS FROM annotations WHERE book_id=? ORDER BY spine_idx ASC, block_idx ASC, start_offset ASC, created_at ASC",
        arrayOf(bookId),
    )

    fun listForChapter(db: SQLiteDatabase, bookId: String, spineIndex: Int): List<BookAnnotation> = query(
        db,
        "SELECT $COLUMNS FROM annotations WHERE book_id=? AND spine_idx=? ORDER BY block_idx ASC, start_offset ASC",
        arrayOf(bookId, spineIndex.toString()),
    )

    internal fun unlinkedIdsForBook(db: SQLiteDatabase, bookId: String): Set<Long> = buildSet {
        db.rawQuery(
            "SELECT id FROM annotations WHERE book_id = ? AND sync_owner_scope IS NULL",
            arrayOf(bookId),
        ).use { c -> while (c.moveToNext()) add(c.getLong(0)) }
    }

    private fun query(db: SQLiteDatabase, sql: String, args: Array<String>): List<BookAnnotation> {
        val out = ArrayList<BookAnnotation>()
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(readRow(c))
        }
        return out
    }
}

data class ExportedAnnotationsBundle(
    val schemaVersion: Int,
    val bookTitle: String,
    val bookAuthor: String,
    val contentSha256: String?,
    val annotations: List<BookAnnotation>,
)

object AnnotationExporter {
    const val JSON_SCHEMA_VERSION = 1
    /** Maximum annotations supported in a single standalone versioned JSON bundle (#613). */
    const val MAX_EXPORT_ANNOTATIONS = 10_000
    /** Structural JSON value bound matching [MAX_EXPORT_ANNOTATIONS] with full locators and context. */
    internal const val MAX_JSON_VALUES = 500_000

    private fun isoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    private fun parseIsoUtc(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.parse(raw)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun toMarkdown(bookTitle: String, bookAuthor: String, annotations: List<BookAnnotation>, chapterTitles: Map<Int, String> = emptyMap()): String = buildString {
        append("# ").append(bookTitle.trim()).append('\n')
        if (bookAuthor.isNotBlank()) append('_').append(bookAuthor.trim()).append("_\n")
        append('\n')
        if (annotations.isEmpty()) { append("_No highlights or notes._\n"); return@buildString }
        for (ann in annotations) {
            val unplaced = ann.spineIndex < 0 || ann.blockIndex < 0
            if (unplaced) {
                append("## Unplaced note\n")
            } else {
                val ch = chapterTitles[ann.spineIndex] ?: "Chapter ${ann.spineIndex + 1}"
                append("## ").append(ch).append(" (Block ").append(ann.blockIndex).append(")\n")
            }
            append("- **Type:** ").append(ann.kind.code.lowercase(Locale.US))
            append(" · **Color:** `").append(ann.colorHex).append("` · **Date:** ").append(isoUtc(ann.createdAtMs)).append('\n')
            append("\n> ").append(ann.quote.replace('\n', ' ').trim()).append("\n\n")
            if (ann.noteText.isNotBlank()) append(ann.noteText.trim()).append("\n\n")
        }
    }

    /**
     * Exports portable versioned JSON (`schemaVersion = 1`) with W3C Web Annotation selectors
     * (`TextQuoteSelector` and `TextPositionSelector`) alongside the revision-safe [PublicationLocator].
     */
    fun toVersionedJson(bookTitle: String, bookAuthor: String, contentSha256: String?, annotations: List<BookAnnotation>): String {
        require(annotations.size <= MAX_EXPORT_ANNOTATIONS) {
            "Annotation export exceeds maximum supported count ($MAX_EXPORT_ANNOTATIONS)"
        }
        return buildString {
        append("{\n  \"schemaVersion\": ").append(JSON_SCHEMA_VERSION).append(",\n")
        append("  \"book\": {\n    \"title\": ").append(jStr(bookTitle)).append(",\n    \"author\": ").append(jStr(bookAuthor))
        if (!contentSha256.isNullOrBlank()) append(",\n    \"contentSha256\": ").append(jStr(contentSha256))
        append("\n  },\n  \"annotations\": [")
        annotations.forEachIndexed { idx, ann ->
            val loc = ann.locator()
            val unplaced = ann.spineIndex < 0 || ann.blockIndex < 0
            if (idx > 0) append(',')
            append("\n    {\n      \"kind\": ").append(jStr(ann.kind.code))
            append(",\n      \"color\": ").append(jStr(ann.colorHex))
            append(",\n      \"quote\": ").append(jStr(ann.quote))
            append(",\n      \"note\": ").append(jStr(ann.noteText))
            if (unplaced) append(",\n      \"placement\": \"unplaced\"")
            append(",\n      \"spineIndex\": ").append(if (unplaced) -1 else ann.spineIndex)
            append(",\n      \"blockIndex\": ").append(if (unplaced) -1 else ann.blockIndex)
            append(",\n      \"startOffset\": ").append(if (unplaced) 0 else ann.startOffset)
            append(",\n      \"endOffset\": ").append(if (unplaced) 0 else ann.endOffset)
            append(",\n      \"createdAt\": ").append(jStr(isoUtc(ann.createdAtMs)))
            append(",\n      \"updatedAt\": ").append(jStr(isoUtc(ann.updatedAtMs)))
            append(",\n      \"selectors\": {")
            append("\n        \"textQuote\": { \"type\": \"TextQuoteSelector\", \"exact\": ").append(jStr(ann.quote))
            loc?.prefixContext?.takeIf { it.isNotEmpty() }?.let { append(", \"prefix\": ").append(jStr(it)) }
            loc?.suffixContext?.takeIf { it.isNotEmpty() }?.let { append(", \"suffix\": ").append(jStr(it)) }
            if (unplaced) {
                append(" }")
            } else {
                append(" },")
                append("\n        \"textPosition\": { \"type\": \"TextPositionSelector\", \"start\": ").append(ann.startOffset)
                append(", \"end\": ").append(ann.endOffset).append(" }")
            }
            append("\n      }")
            if (!ann.locatorJson.isNullOrBlank()) append(",\n      \"locator\": ").append(ann.locatorJson)
            append("\n    }")
        }
        if (annotations.isNotEmpty()) append("\n  ")
        append("]\n}\n")
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun fromVersionedJson(rawJson: String, targetBookId: String): ExportedAnnotationsBundle {
        val root = BoundedJson(rawJson, maxValues = MAX_JSON_VALUES).read()
        val version = (root["schemaVersion"] as? Number)?.toInt()
            ?: throw IllegalArgumentException("Missing schemaVersion")
        require(version == JSON_SCHEMA_VERSION) { "Unsupported annotation schemaVersion: $version" }
        val bookObj = root["book"] as? Map<String, Any?> ?: emptyMap()
        val title = (bookObj["title"] as? String).orEmpty()
        val author = (bookObj["author"] as? String).orEmpty()
        val sha = (bookObj["contentSha256"] as? String)?.takeIf { it.isNotBlank() }
        val rawList = root["annotations"] as? List<Any?> ?: emptyList()
        require(rawList.size <= MAX_EXPORT_ANNOTATIONS) {
            "Annotation import exceeds maximum supported count ($MAX_EXPORT_ANNOTATIONS)"
        }
        val out = ArrayList<BookAnnotation>(rawList.size)
        for (item in rawList) {
            val map = item as? Map<String, Any?> ?: continue
            val quote = (map["quote"] as? String).orEmpty()
            val note = (map["note"] as? String).orEmpty()
            val kind = AnnotationKind.fromCode(map["kind"] as? String)
            val color = AnnotationColor.fromHex(map["color"] as? String).hex
            val rawSi = (map["spineIndex"] as? Number)?.toInt() ?: 0
            val rawBi = (map["blockIndex"] as? Number)?.toInt() ?: 0
            val unplaced = map["placement"] == "unplaced" || rawSi < 0 || rawBi < 0
            val si = if (unplaced) -1 else rawSi
            val bi = if (unplaced) -1 else rawBi
            val st = if (unplaced) 0 else (map["startOffset"] as? Number)?.toInt() ?: 0
            val en = if (unplaced) 0 else (map["endOffset"] as? Number)?.toInt() ?: st
            val createdMs = parseIsoUtc(map["createdAt"] as? String)
            val updatedMs = parseIsoUtc(map["updatedAt"] as? String).takeIf { it > 0L } ?: createdMs
            val locMap = map["locator"] as? Map<String, Any?>
            val locatorJson = locMap?.let { rawLoc ->
                val serialized = serializeLocatorMap(rawLoc)
                val parsedLoc = PublicationLocator.fromJson(serialized)
                if (!unplaced && parsedLoc != null && parsedLoc.publicationId != targetBookId) {
                    parsedLoc.copy(publicationId = targetBookId).toJson()
                } else {
                    serialized
                }
            }
            out.add(
                BookAnnotation(
                    id = 0L,
                    bookId = targetBookId,
                    kind = kind,
                    colorHex = color,
                    noteText = note,
                    quote = quote,
                    spineIndex = si,
                    blockIndex = bi,
                    startOffset = st,
                    endOffset = en,
                    locatorJson = locatorJson,
                    createdAtMs = createdMs,
                    updatedAtMs = updatedMs,
                ),
            )
        }
        return ExportedAnnotationsBundle(version, title, author, sha, out)
    }

    private fun serializeLocatorMap(m: Map<String, Any?>): String = buildString {
        append('{')
        var first = true
        for ((k, v) in m) {
            if (v == null) continue
            if (!first) append(',')
            first = false
            append(jStr(k)).append(':')
            when (v) {
                is String -> append(jStr(v))
                is Number -> append(v.toLong())
                is Boolean -> append(v)
                else -> append(jStr(v.toString()))
            }
        }
        append('}')
    }

    private fun jStr(v: String): String = buildString(v.length + 2) {
        append('"')
        for (ch in v) when (ch) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
        }
        append('"')
    }
}
