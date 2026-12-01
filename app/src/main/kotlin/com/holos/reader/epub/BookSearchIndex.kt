package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class BookSearchHit(
    val spineIndex: Int,
    val chapterTitle: String,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val snippet: String,
    val locator: PublicationLocator,
)

data class BookSearchPage(
    val hits: List<BookSearchHit>,
    val nextCursorRowId: Long,
    val hasMore: Boolean,
    val nextCursorCharOffset: Int = -1,
)

data class BookSearchProgress(
    val indexedChapters: Int,
    val totalChapters: Int,
    val complete: Boolean,
    val error: String? = null,
    val missingChapters: Int = 0,
)

/**
 * Bounded, incremental SQLite full-text book search index (#213, #188).
 *
 * Uses a single consistent normalized-substring search semantics with row-ID cursor pagination
 * so verified hits are never hidden behind non-matching token candidates or missed on substrings.
 */
class MissingChapterResourceException(val spineIndex: Int) : RuntimeException("missing_chapter_$spineIndex")

object BookSearchIndex {

    const val BATCH_CHAPTERS = 50
    const val DEFAULT_PAGE_SIZE = 40
    const val INDEX_REVISION = 4
    private const val CANDIDATE_BATCH = 200
    private class BookIndexState {
        val lock = ReentrantLock()
        val generation = AtomicLong()
        val pendingDeletes = AtomicInteger()
    }
    private val bookStates = ConcurrentHashMap<String, BookIndexState>()

    private fun versionKey(parserVersion: Int): Int = parserVersion * 100 + INDEX_REVISION

    private fun stateFor(bookId: String): BookIndexState =
        bookStates.computeIfAbsent(bookId) { BookIndexState() }

    /** Call before opening a SQLite write transaction. All book locks use the same order. */
    internal fun <T> withBooksInvalidated(bookIds: Collection<String>, action: () -> T): T {
        val states = bookIds.toSortedSet().map(::stateFor)
        states.forEach { state ->
            state.pendingDeletes.incrementAndGet()
            state.generation.incrementAndGet()
        }
        states.forEach { it.lock.lock() }
        try {
            return action()
        } finally {
            for (state in states.asReversed()) {
                state.pendingDeletes.decrementAndGet()
                state.lock.unlock()
            }
        }
    }

    fun createTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS book_search_meta (
                book_id TEXT PRIMARY KEY,
                content_sha256 TEXT,
                parser_version INTEGER NOT NULL,
                indexed_chapters INTEGER NOT NULL DEFAULT 0,
                total_chapters INTEGER NOT NULL DEFAULT 0,
                complete INTEGER NOT NULL DEFAULT 0,
                uses_fts INTEGER NOT NULL DEFAULT 1,
                missing_chapters INTEGER NOT NULL DEFAULT 0
            )
        """)
        runCatching { db.execSQL("ALTER TABLE book_search_meta ADD COLUMN missing_chapters INTEGER NOT NULL DEFAULT 0") }
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS book_search_blocks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                spine_idx INTEGER NOT NULL,
                block_idx INTEGER NOT NULL,
                norm_text TEXT NOT NULL,
                raw_text TEXT NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bsb_book_spine ON book_search_blocks(book_id, spine_idx)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bsb_book_id ON book_search_blocks(book_id, id)")
        try {
            db.execSQL("""
                CREATE VIRTUAL TABLE IF NOT EXISTS book_search_fts USING fts4(
                    book_id,
                    spine_idx,
                    block_idx,
                    norm_text,
                    tokenize=unicode61
                )
            """)
        } catch (_: Exception) {}
    }

    fun clearBook(db: SQLiteDatabase, bookId: String) {
        stateFor(bookId).lock.withLock {
            db.beginTransaction()
            try {
                clearBookRows(db, bookId)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** The caller owns the book lock and the write transaction. */
    internal fun clearBookRows(db: SQLiteDatabase, bookId: String) {
        val args = arrayOf(bookId)
        db.delete("book_search_meta", "book_id=?", args)
        db.delete("book_search_blocks", "book_id=?", args)
        try { db.delete("book_search_fts", "book_id=?", args) } catch (_: Exception) {}
    }

    private fun ensureMissingChaptersColumn(db: SQLiteDatabase) {
        if (!db.isReadOnly) {
            runCatching { db.execSQL("ALTER TABLE book_search_meta ADD COLUMN missing_chapters INTEGER NOT NULL DEFAULT 0") }
        }
    }

    fun getProgress(db: SQLiteDatabase, bookId: String, contentSha256: String?, parserVersion: Int): BookSearchProgress? {
        ensureMissingChaptersColumn(db)
        val expectedVersion = versionKey(parserVersion)
        db.rawQuery(
            "SELECT content_sha256, parser_version, indexed_chapters, total_chapters, complete, missing_chapters FROM book_search_meta WHERE book_id=?",
            arrayOf(bookId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            val sha = c.getString(0)
            val pv = c.getInt(1)
            if (pv != expectedVersion || (contentSha256 != null && sha != contentSha256)) return null
            return BookSearchProgress(c.getInt(2), c.getInt(3), c.getInt(4) == 1, missingChapters = c.getInt(5))
        }
    }

    fun indexBookIncremental(
        db: SQLiteDatabase,
        bookId: String,
        contentSha256: String?,
        parserVersion: Int,
        totalChapters: Int,
        cancelled: AtomicBoolean,
        loadChapterBlocks: (Int) -> List<ReaderBlock>,
        isBookCurrent: () -> Boolean = { true },
        onProgress: (BookSearchProgress) -> Unit = {},
    ): BookSearchProgress {
        val state = stateFor(bookId)
        val generation = state.generation.get()
        fun invalidated() = state.pendingDeletes.get() != 0 || state.generation.get() != generation
        state.lock.lock()
        try {
            if (cancelled.get() || invalidated() || !isBookCurrent()) {
                return BookSearchProgress(0, totalChapters, false)
            }
            val existing = getProgress(db, bookId, contentSha256, parserVersion)
            if (existing != null && existing.totalChapters == totalChapters) {
                if (existing.complete) {
                    onProgress(existing)
                    return existing
                }
                if (existing.indexedChapters >= totalChapters && existing.missingChapters > 0) {
                    val incomplete = existing.copy(
                        complete = false,
                        error = "missing_chapters:${existing.missingChapters}",
                    )
                    onProgress(incomplete)
                    return incomplete
                }
            }
            var committedCh = if (existing == null || existing.totalChapters != totalChapters) {
                clearBook(db, bookId)
                0
            } else existing.indexedChapters
            val version = versionKey(parserVersion)

            var missingChapters = if (existing == null || existing.totalChapters != totalChapters) 0 else existing.missingChapters
            while (committedCh < totalChapters && !cancelled.get() && !invalidated()) {
                var ch = committedCh
                val batchEnd = (ch + BATCH_CHAPTERS).coerceAtMost(totalChapters)
                db.beginTransaction()
                try {
                    val blockStmt = db.compileStatement(
                        "INSERT INTO book_search_blocks(book_id, spine_idx, block_idx, norm_text, raw_text) VALUES(?, ?, ?, ?, ?)"
                    )
                    try {
                        while (ch < batchEnd && !cancelled.get() && !invalidated()) {
                            val blocks = try {
                                loadChapterBlocks(ch)
                            } catch (_: MissingChapterResourceException) {
                                missingChapters++
                                emptyList()
                            }
                            if (invalidated()) break
                            for (b in blocks) {
                                if (b.text.isBlank()) continue
                                val norm = BookSearchNormalizer.normalizeWithMapping(b.text, ignoreCombiningAcute = true).text
                                blockStmt.clearBindings()
                                blockStmt.bindString(1, bookId)
                                blockStmt.bindLong(2, ch.toLong())
                                blockStmt.bindLong(3, b.index.toLong())
                                blockStmt.bindString(4, norm)
                                blockStmt.bindString(5, b.text)
                                blockStmt.executeInsert()
                            }
                            ch++
                        }
                    } finally {
                        blockStmt.close()
                    }
                    if (invalidated()) return BookSearchProgress(committedCh, totalChapters, false)
                    val done = ch >= totalChapters && missingChapters == 0
                    db.insertWithOnConflict(
                        "book_search_meta",
                        null,
                        ContentValues().apply {
                            put("book_id", bookId)
                            put("content_sha256", contentSha256)
                            put("parser_version", version)
                            put("indexed_chapters", ch)
                            put("total_chapters", totalChapters)
                            put("complete", if (done) 1 else 0)
                            put("uses_fts", 0)
                            put("missing_chapters", missingChapters)
                        },
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                    if (invalidated()) return BookSearchProgress(committedCh, totalChapters, false)
                    db.setTransactionSuccessful()
                    committedCh = ch
                } catch (e: Exception) {
                    val errProg = BookSearchProgress(committedCh, totalChapters, false, error = e.message ?: "index_error")
                    onProgress(errProg)
                    return errProg
                } finally {
                    db.endTransaction()
                }
                val completeNow = committedCh >= totalChapters && missingChapters == 0
                val missingErr = if (missingChapters > 0 && committedCh >= totalChapters) "missing_chapters:$missingChapters" else null
                onProgress(BookSearchProgress(committedCh, totalChapters, completeNow, error = missingErr, missingChapters = missingChapters))
            }
            val finalComplete = committedCh >= totalChapters && missingChapters == 0
            val finalErr = if (missingChapters > 0 && committedCh >= totalChapters) "missing_chapters:$missingChapters" else null
            return BookSearchProgress(committedCh, totalChapters, finalComplete, error = finalErr, missingChapters = missingChapters)
        } finally {
            state.lock.unlock()
        }
    }

    /**
     * Cursor-paginated exact normalized-substring search over committed SQLite rows.
     * Supports arbitrary substrings (e.g. "oo"), exact phrases (e.g. "foo bar"), and multiple hits per block.
     */
    fun searchPage(
        db: SQLiteDatabase,
        book: BookRecord,
        spine: List<SpineItem>,
        chapterTitles: Map<Int, String>,
        query: String,
        ignoreCombiningAcute: Boolean = true,
        limit: Int = DEFAULT_PAGE_SIZE,
        afterRowId: Long = 0L,
        afterCharOffset: Int = -1,
    ): BookSearchPage {
        val sqlQuery = BookSearchNormalizer.normalizeQuery(query, ignoreCombiningAcute = true)
        if (sqlQuery.length < 2) return BookSearchPage(emptyList(), afterRowId, false, afterCharOffset)

        val escaped = sqlQuery.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val likeArg = "%$escaped%"
        val hits = ArrayList<BookSearchHit>(limit)
        var scanRowId = afterRowId
        var scanCharOffset = afterCharOffset
        var lastHitRowId = afterRowId
        var lastHitCharOffset = afterCharOffset
        var hasMore = false

        while (!hasMore) {
            var fetched = 0
            val includeSameRow = scanCharOffset >= 0
            val sql = if (includeSameRow) {
                "SELECT id, spine_idx, block_idx, raw_text FROM book_search_blocks " +
                    "WHERE book_id = ? AND id >= ? AND norm_text LIKE ? ESCAPE '\\' ORDER BY id ASC LIMIT ?"
            } else {
                "SELECT id, spine_idx, block_idx, raw_text FROM book_search_blocks " +
                    "WHERE book_id = ? AND id > ? AND norm_text LIKE ? ESCAPE '\\' ORDER BY id ASC LIMIT ?"
            }
            db.rawQuery(
                sql,
                arrayOf(book.id, scanRowId.toString(), likeArg, CANDIDATE_BATCH.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    fetched++
                    val rowId = c.getLong(0)
                    val spineIdx = c.getInt(1)
                    val blockIdx = c.getInt(2)
                    val rawText = c.getString(3)
                    val minOffset = if (rowId == scanRowId) scanCharOffset else -1
                    val ranges = BookSearchNormalizer.findAllMatches(rawText, query, ignoreCombiningAcute, maxMatches = Int.MAX_VALUE)
                        .filter { it.first > minOffset }
                    if (ranges.isEmpty()) {
                        scanRowId = rowId
                        scanCharOffset = -1
                        continue
                    }
                    val block = ReaderBlock(blockIdx, BlockType.PARAGRAPH, rawText)
                    for (range in ranges) {
                        if (hits.size >= limit) {
                            hasMore = true
                            break
                        }
                        val start = range.first
                        val end = range.last + 1
                        val locator = PublicationLocatorResolver.capture(
                            publicationId = book.id,
                            contentSha256 = book.contentSha256,
                            spine = spine,
                            spineIndex = spineIdx,
                            blocks = listOf(block),
                            blockIndex = blockIdx,
                            startOffset = start,
                            endOffset = end,
                        )
                        hits.add(
                            BookSearchHit(
                                spineIndex = spineIdx,
                                chapterTitle = chapterTitles[spineIdx] ?: "Розділ ${spineIdx + 1}",
                                blockIndex = blockIdx,
                                startOffset = start,
                                endOffset = end,
                                snippet = BookSearchNormalizer.buildSnippet(rawText, start, end),
                                locator = locator,
                            ),
                        )
                        lastHitRowId = rowId
                        lastHitCharOffset = start
                    }
                    if (hasMore) break
                    scanRowId = rowId
                    scanCharOffset = -1
                }
            }
            if (hasMore || fetched < CANDIDATE_BATCH) break
        }
        val nextRow = if (hits.isNotEmpty()) lastHitRowId else scanRowId
        val nextOff = if (hits.isNotEmpty()) lastHitCharOffset else scanCharOffset
        return BookSearchPage(hits, nextRow, hasMore, nextOff)
    }

    fun search(
        db: SQLiteDatabase,
        book: BookRecord,
        spine: List<SpineItem>,
        chapterTitles: Map<Int, String>,
        query: String,
        ignoreCombiningAcute: Boolean = true,
        limit: Int = DEFAULT_PAGE_SIZE,
        offset: Int = 0,
    ): List<BookSearchHit> {
        val target = offset + limit
        val collected = ArrayList<BookSearchHit>(target)
        var rowId = 0L
        var charOff = -1
        while (collected.size < target) {
            val page = searchPage(db, book, spine, chapterTitles, query, ignoreCombiningAcute, limit = target - collected.size, afterRowId = rowId, afterCharOffset = charOff)
            collected.addAll(page.hits)
            if (!page.hasMore || page.hits.isEmpty()) break
            rowId = page.nextCursorRowId
            charOff = page.nextCursorCharOffset
        }
        return if (offset >= collected.size) emptyList() else collected.subList(offset, minOf(collected.size, target))
    }
}
