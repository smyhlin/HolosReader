package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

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
)

data class BookSearchProgress(
    val indexedChapters: Int,
    val totalChapters: Int,
    val complete: Boolean,
    val error: String? = null,
)

/**
 * Bounded, incremental SQLite full-text book search index (#213, #188).
 *
 * Uses a single consistent normalized-substring search semantics with row-ID cursor pagination
 * so verified hits are never hidden behind non-matching token candidates or missed on substrings.
 */
object BookSearchIndex {

    const val BATCH_CHAPTERS = 50
    const val DEFAULT_PAGE_SIZE = 40
    private const val CANDIDATE_BATCH = 200
    private val bookLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun lockFor(bookId: String): ReentrantLock =
        bookLocks.computeIfAbsent(bookId) { ReentrantLock() }

    fun createTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS book_search_meta (
                book_id TEXT PRIMARY KEY,
                content_sha256 TEXT,
                parser_version INTEGER NOT NULL,
                indexed_chapters INTEGER NOT NULL DEFAULT 0,
                total_chapters INTEGER NOT NULL DEFAULT 0,
                complete INTEGER NOT NULL DEFAULT 0,
                uses_fts INTEGER NOT NULL DEFAULT 1
            )
        """)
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
        db.delete("book_search_meta", "book_id=?", arrayOf(bookId))
        db.delete("book_search_blocks", "book_id=?", arrayOf(bookId))
        try { db.delete("book_search_fts", "book_id=?", arrayOf(bookId)) } catch (_: Exception) {}
    }

    fun getProgress(db: SQLiteDatabase, bookId: String, contentSha256: String?, parserVersion: Int): BookSearchProgress? {
        db.rawQuery(
            "SELECT content_sha256, parser_version, indexed_chapters, total_chapters, complete FROM book_search_meta WHERE book_id=?",
            arrayOf(bookId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            val sha = c.getString(0)
            val pv = c.getInt(1)
            if (pv != parserVersion || (contentSha256 != null && sha != contentSha256)) return null
            return BookSearchProgress(c.getInt(2), c.getInt(3), c.getInt(4) == 1)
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
        onProgress: (BookSearchProgress) -> Unit = {},
    ): BookSearchProgress {
        val lock = lockFor(bookId)
        lock.lock()
        try {
            val existing = getProgress(db, bookId, contentSha256, parserVersion)
            if (existing != null && existing.complete && existing.totalChapters == totalChapters) {
                onProgress(existing)
                return existing
            }
            var ch = if (existing == null || existing.totalChapters != totalChapters) {
                clearBook(db, bookId)
                0
            } else existing.indexedChapters

            while (ch < totalChapters && !cancelled.get()) {
                val batchEnd = (ch + BATCH_CHAPTERS).coerceAtMost(totalChapters)
                db.beginTransaction()
                try {
                    val blockStmt = db.compileStatement(
                        "INSERT INTO book_search_blocks(book_id, spine_idx, block_idx, norm_text, raw_text) VALUES(?, ?, ?, ?, ?)"
                    )
                    try {
                        while (ch < batchEnd && !cancelled.get()) {
                            // Propagate chapter load errors rather than silently advancing progress over unreadable chapters.
                            val blocks = loadChapterBlocks(ch)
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
                    val done = ch >= totalChapters
                    db.insertWithOnConflict(
                        "book_search_meta",
                        null,
                        ContentValues().apply {
                            put("book_id", bookId)
                            put("content_sha256", contentSha256)
                            put("parser_version", parserVersion)
                            put("indexed_chapters", ch)
                            put("total_chapters", totalChapters)
                            put("complete", if (done) 1 else 0)
                            put("uses_fts", 0)
                        },
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                    db.setTransactionSuccessful()
                } catch (e: Exception) {
                    val errProg = BookSearchProgress(ch, totalChapters, false, error = e.message ?: "index_error")
                    onProgress(errProg)
                    return errProg
                } finally {
                    db.endTransaction()
                }
                onProgress(BookSearchProgress(ch, totalChapters, ch >= totalChapters))
            }
            return BookSearchProgress(ch, totalChapters, ch >= totalChapters)
        } finally {
            lock.unlock()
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
    ): BookSearchPage {
        val normQuery = BookSearchNormalizer.normalizeQuery(query, ignoreCombiningAcute)
        if (normQuery.length < 2) return BookSearchPage(emptyList(), afterRowId, false)

        val escaped = normQuery.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val likeArg = "%$escaped%"
        val hits = ArrayList<BookSearchHit>(limit)
        var cursorId = afterRowId
        var hasMore = false

        while (hits.size < limit) {
            var fetched = 0
            db.rawQuery(
                "SELECT id, spine_idx, block_idx, raw_text FROM book_search_blocks " +
                    "WHERE book_id = ? AND id > ? AND norm_text LIKE ? ESCAPE '\\' " +
                    "ORDER BY id ASC LIMIT ?",
                arrayOf(book.id, cursorId.toString(), likeArg, CANDIDATE_BATCH.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    fetched++
                    val rowId = c.getLong(0)
                    val spineIdx = c.getInt(1)
                    val blockIdx = c.getInt(2)
                    val rawText = c.getString(3)
                    val ranges = BookSearchNormalizer.findAllMatches(rawText, query, ignoreCombiningAcute, maxMatches = 8)
                    if (ranges.isEmpty()) {
                        cursorId = rowId
                        continue
                    }
                    if (hits.size >= limit) {
                        hasMore = true
                        break
                    }
                    cursorId = rowId
                    val block = ReaderBlock(blockIdx, BlockType.PARAGRAPH, rawText)
                    for (range in ranges) {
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
                    }
                }
            }
            if (hasMore || fetched < CANDIDATE_BATCH) break
        }
        return BookSearchPage(hits, cursorId, hasMore)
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
    ): List<BookSearchHit> = searchPage(db, book, spine, chapterTitles, query, ignoreCombiningAcute, limit, afterRowId = 0L).hits
}
