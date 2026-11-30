package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.concurrent.atomic.AtomicBoolean

data class BookSearchHit(
    val spineIndex: Int,
    val chapterTitle: String,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val snippet: String,
    val locator: PublicationLocator,
)

data class BookSearchProgress(
    val indexedChapters: Int,
    val totalChapters: Int,
    val complete: Boolean,
)

/**
 * Bounded, incremental SQLite full-text book search index (#213, #188).
 *
 * Uses SQLite FTS4 when available on the device, with a transparent LIKE fallback table
 * if FTS4 virtual tables are unavailable. Never loads the full book index into RAM.
 */
object BookSearchIndex {

    const val BATCH_CHAPTERS = 50
    const val DEFAULT_PAGE_SIZE = 40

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
        } catch (_: Exception) {
            // Fallback to book_search_blocks LIKE scan if FTS4 is unavailable
        }
    }

    fun clearBook(db: SQLiteDatabase, bookId: String) {
        db.delete("book_search_meta", "book_id=?", arrayOf(bookId))
        db.delete("book_search_blocks", "book_id=?", arrayOf(bookId))
        try {
            db.delete("book_search_fts", "book_id=?", arrayOf(bookId))
        } catch (_: Exception) {}
    }

    private fun hasFtsTable(db: SQLiteDatabase): Boolean = try {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='book_search_fts'",
            null,
        ).use { it.moveToFirst() }
    } catch (_: Exception) {
        false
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

    /**
     * Incrementally indexes [totalChapters] in bounded SQLite transactions off the UI thread.
     * Supports cancellation via [cancelled] and resumes from the last committed chapter.
     */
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
        val existing = getProgress(db, bookId, contentSha256, parserVersion)
        if (existing != null && existing.complete && existing.totalChapters == totalChapters) {
            onProgress(existing)
            return existing
        }
        val usesFts = hasFtsTable(db)
        var startChapter = existing?.indexedChapters ?: 0
        if (existing == null || existing.totalChapters != totalChapters) {
            clearBook(db, bookId)
            startChapter = 0
        }

        var ch = startChapter
        while (ch < totalChapters && !cancelled.get()) {
            val batchEnd = (ch + BATCH_CHAPTERS).coerceAtMost(totalChapters)
            db.beginTransaction()
            try {
                val blockStmt = db.compileStatement(
                    "INSERT INTO book_search_blocks(book_id, spine_idx, block_idx, norm_text, raw_text) VALUES(?, ?, ?, ?, ?)"
                )
                val ftsStmt = if (usesFts) {
                    db.compileStatement(
                        "INSERT INTO book_search_fts(book_id, spine_idx, block_idx, norm_text) VALUES(?, ?, ?, ?)"
                    )
                } else null
                try {
                    while (ch < batchEnd && !cancelled.get()) {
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
                            if (ftsStmt != null) {
                                ftsStmt.clearBindings()
                                ftsStmt.bindString(1, bookId)
                                ftsStmt.bindLong(2, ch.toLong())
                                ftsStmt.bindLong(3, b.index.toLong())
                                ftsStmt.bindString(4, norm)
                                ftsStmt.executeInsert()
                            }
                        }
                        ch++
                    }
                } finally {
                    blockStmt.close()
                    ftsStmt?.close()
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
                        put("uses_fts", if (usesFts) 1 else 0)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            onProgress(BookSearchProgress(ch, totalChapters, ch >= totalChapters))
        }
        return BookSearchProgress(ch, totalChapters, ch >= totalChapters)
    }

    /**
     * Queries the bounded SQLite index with pagination and maps every match back to its exact
     * original UTF-16 range and [PublicationLocator].
     */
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
        val normQuery = BookSearchNormalizer.normalizeQuery(query, ignoreCombiningAcute)
        if (normQuery.length < 2) return emptyList()

        val hits = ArrayList<BookSearchHit>()
        val usesFts = hasFtsTable(db)
        val ftsTokens = normQuery.split(Regex("\\s+")).filter { it.isNotEmpty() }

        val sql: String
        val args: Array<String>
        if (usesFts && ftsTokens.isNotEmpty()) {
            val matchExpr = ftsTokens.joinToString(" ") { tok ->
                val clean = tok.replace("\"", "").replace("*", "")
                if (clean.isEmpty()) "" else "\"$clean*\""
            }.trim()
            if (matchExpr.isNotEmpty()) {
                sql = """
                    SELECT b.spine_idx, b.block_idx, b.raw_text
                    FROM book_search_fts f
                    JOIN book_search_blocks b
                      ON b.book_id = f.book_id AND b.spine_idx = f.spine_idx AND b.block_idx = f.block_idx
                    WHERE f.book_id = ? AND f.norm_text MATCH ?
                    ORDER BY b.spine_idx ASC, b.block_idx ASC
                    LIMIT ? OFFSET ?
                """.trimIndent()
                args = arrayOf(book.id, matchExpr, limit.toString(), offset.toString())
            } else {
                return emptyList()
            }
        } else {
            sql = """
                SELECT spine_idx, block_idx, raw_text
                FROM book_search_blocks
                WHERE book_id = ? AND norm_text LIKE ?
                ORDER BY spine_idx ASC, block_idx ASC
                LIMIT ? OFFSET ?
            """.trimIndent()
            args = arrayOf(book.id, "%${normQuery.replace("%", "")}%", limit.toString(), offset.toString())
        }

        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext() && hits.size < limit) {
                val spineIdx = c.getInt(0)
                val blockIdx = c.getInt(1)
                val rawText = c.getString(2)
                val ranges = BookSearchNormalizer.findAllMatches(rawText, query, ignoreCombiningAcute, maxMatches = 1)
                val range = ranges.firstOrNull() ?: continue
                val start = range.first
                val end = range.last + 1
                val block = ReaderBlock(blockIdx, BlockType.PARAGRAPH, rawText)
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
        return hits
    }
}
