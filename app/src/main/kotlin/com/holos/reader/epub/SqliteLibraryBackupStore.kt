package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.io.FileOutputStream

/**
 * Android SQLite + SharedPreferences backing store for [PortableLibraryBackup].
 *
 * Guarantees transactional restore:
 * - All database mutations execute inside a single `SQLiteDatabase.beginTransaction()` block.
 * - Any included EPUB publications are written to temporary `.stage` files first and only moved
 *   into `books/` after the SQLite transaction commits; on cancellation or failure all staged
 *   files are deleted and the SQLite transaction rolls back, leaving the prior library intact.
 * - Only allowlisted non-sensitive preferences from [ReaderPreferences] are exported/imported;
 *   `reader_server.xml` (tokens/URLs) and `custom_voices/` are never read or touched.
 */
class SqliteLibraryBackupStore(
    private val bookDb: BookDatabase,
    private val prefs: ReaderPreferences,
) : LibraryBackupStore {

    override fun snapshotBooks(): List<BackupBookEntry> {
        val books = bookDb.listBooks(searchQuery = "", sortBy = "RECENT", statusFilter = "ALL")
        return books.map { b ->
            BackupBookEntry(
                id = b.id,
                contentSha256 = b.contentSha256,
                title = b.title,
                author = b.author,
                description = b.description,
                language = b.language,
                fileName = b.fileName,
                chapterCount = b.chapterCount,
                lastChapterIndex = b.lastChapterIndex,
                lastBlockIndex = b.lastBlockIndex,
                status = b.status,
                tags = b.tags,
                readingTimeSec = b.readingTimeSec,
                addedAtMs = b.addedAtMs,
                lastReadAtMs = b.lastReadAtMs,
                spineHrefs = bookDb.getAllSpineHrefs(b.id),
            )
        }
    }

    override fun snapshotBookmarks(): List<BackupBookmarkEntry> {
        val booksById = bookDb.listBooks().associateBy { it.id }
        val out = ArrayList<BackupBookmarkEntry>()
        for (book in booksById.values) {
            for (bm in bookDb.listBookmarks(book.id)) {
                out.add(
                    BackupBookmarkEntry(
                        bookId = bm.bookId,
                        bookContentSha256 = book.contentSha256,
                        chapterIndex = bm.chapterIndex,
                        blockIndex = bm.blockIndex,
                        excerpt = bm.excerpt,
                        createdAtMs = bm.createdAtMs,
                        locatorJson = bm.locatorJson,
                    ),
                )
            }
        }
        return out
    }

    override fun snapshotAnnotations(): List<BackupAnnotationEntry> {
        val booksById = bookDb.listBooks().associateBy { it.id }
        return AnnotationStore.listAll(bookDb.readableDatabase).map { ann ->
            BackupAnnotationEntry(
                bookId = ann.bookId,
                bookContentSha256 = booksById[ann.bookId]?.contentSha256,
                kind = ann.kind,
                colorHex = ann.colorHex,
                noteText = ann.noteText,
                quote = ann.quote,
                spineIndex = ann.spineIndex,
                blockIndex = ann.blockIndex,
                startOffset = ann.startOffset,
                endOffset = ann.endOffset,
                locatorJson = ann.locatorJson,
                createdAtMs = ann.createdAtMs,
                updatedAtMs = ann.updatedAtMs,
            )
        }
    }

    override fun snapshotReadingActivity(): List<BackupActivityEntry> {
        val out = ArrayList<BackupActivityEntry>()
        bookDb.readableDatabase.rawQuery(
            "SELECT day_key, seconds, pages FROM reading_activity ORDER BY day_key ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BackupActivityEntry(c.getString(0), c.getLong(1), c.getLong(2)))
            }
        }
        return out
    }

    override fun snapshotSafePreferences(): Map<String, Any> = prefs.exportSafePreferences()

    override fun readPublicationBytes(bookId: String): ByteArray? {
        val rec = bookDb.getBook(bookId) ?: return null
        val file = bookDb.getBookFile(rec)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        return file.readBytes()
    }

    override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
        val db = bookDb.writableDatabase
        val booksDir = bookDb.booksDirectory()
        val stagedFiles = ArrayList<Pair<File, File>>()
        var committed = false

        db.beginTransaction()
        try {
            val txn = SqliteTxn(db, booksDir, stagedFiles)
            block(txn)
            db.setTransactionSuccessful()
            committed = true
        } finally {
            db.endTransaction()
            if (!committed) {
                for ((tmp, _) in stagedFiles) runCatching { tmp.delete() }
            }
        }
        for ((tmp, dest) in stagedFiles) {
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
    }

    override fun applySafePreferences(prefs: Map<String, Any>) {
        this.prefs.applySafePreferences(prefs)
    }

    private class SqliteTxn(
        private val db: SQLiteDatabase,
        private val booksDir: File,
        private val stagedFiles: MutableList<Pair<File, File>>,
    ) : LibraryBackupTxn {

        override fun clearAllData() {
            db.delete("annotations", null, null)
            db.delete("bookmarks", null, null)
            db.delete("toc", null, null)
            db.delete("spine", null, null)
            db.delete("reading_activity", null, null)
            db.delete("books", null, null)
        }

        override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? {
            if (!contentSha256.isNullOrBlank()) {
                queryBook("SELECT id, content_sha256, title, author, description, language, file_name, chapter_count, last_chapter, last_block, status, tags, reading_time_sec, added_at, last_read_at FROM books WHERE LOWER(content_sha256)=LOWER(?) LIMIT 1", arrayOf(contentSha256))?.let { return it }
            }
            return queryBook("SELECT id, content_sha256, title, author, description, language, file_name, chapter_count, last_chapter, last_block, status, tags, reading_time_sec, added_at, last_read_at FROM books WHERE id=? LIMIT 1", arrayOf(id))
        }

        override fun insertBook(entry: BackupBookEntry) {
            db.insertWithOnConflict("books", null, bookValues(entry), SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("spine", "book_id=?", arrayOf(entry.id))
            entry.spineHrefs.forEachIndexed { idx, href ->
                db.insert("spine", null, ContentValues().apply {
                    put("book_id", entry.id)
                    put("idx", idx)
                    put("item_id", "s$idx")
                    put("href", href)
                    put("media_type", "application/xhtml+xml")
                    put("linear", 1)
                })
            }
        }

        override fun updateBook(entry: BackupBookEntry) {
            db.update("books", ContentValues().apply {
                put("last_chapter", entry.lastChapterIndex)
                put("last_block", entry.lastBlockIndex)
                put("status", entry.status.code)
                put("tags", entry.tags)
                put("reading_time_sec", entry.readingTimeSec)
                put("last_read_at", entry.lastReadAtMs)
                if (!entry.contentSha256.isNullOrBlank()) put("content_sha256", entry.contentSha256)
            }, "id=?", arrayOf(entry.id))
        }

        override fun hasPublicationFile(bookId: String): Boolean {
            val fileName = db.rawQuery("SELECT file_name FROM books WHERE id=? LIMIT 1", arrayOf(bookId)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: return false
            val f = File(booksDir, fileName)
            return f.exists() && f.length() > 0L
        }

        override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {
            val safeName = File(fileName).name.ifBlank { "$bookId.epub" }
            val tmp = File.createTempFile("restore-", ".stage", booksDir)
            FileOutputStream(tmp).use { it.write(epubBytes) }
            stagedFiles.add(tmp to File(booksDir, safeName))
            runCatching {
                val meta = EpubStreamingParser.parsePackage(tmp)
                if (meta.spine.isNotEmpty()) {
                    db.delete("spine", "book_id=?", arrayOf(bookId))
                    meta.spine.forEach { sp ->
                        db.insert("spine", null, ContentValues().apply {
                            put("book_id", bookId)
                            put("idx", sp.index)
                            put("item_id", sp.id)
                            put("href", sp.href)
                            put("media_type", sp.mediaType)
                            put("linear", if (sp.linear) 1 else 0)
                        })
                    }
                    db.delete("toc", "book_id=?", arrayOf(bookId))
                    meta.toc.forEachIndexed { ord, t ->
                        db.insert("toc", null, ContentValues().apply {
                            put("book_id", bookId)
                            put("ord", ord)
                            put("title", t.title)
                            put("href", t.href)
                            put("spine_idx", t.spineIndex)
                            put("depth", t.depth)
                            if (t.fragment != null) put("fragment", t.fragment)
                        })
                    }
                    db.update("books", ContentValues().apply {
                        put("chapter_count", meta.spine.size)
                    }, "id=?", arrayOf(bookId))
                }
            }
        }

        override fun listBookmarksForBook(bookId: String): List<BackupBookmarkEntry> {
            val out = ArrayList<BackupBookmarkEntry>()
            db.rawQuery(
                "SELECT book_id, chapter_idx, block_idx, excerpt, created_at, locator_json FROM bookmarks WHERE book_id=?",
                arrayOf(bookId),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(BackupBookmarkEntry(c.getString(0), null, c.getInt(1), c.getInt(2), c.getString(3), c.getLong(4), c.getString(5)))
                }
            }
            return out
        }

        override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) {
            db.insert("bookmarks", null, ContentValues().apply {
                put("book_id", bookId)
                put("chapter_idx", entry.chapterIndex)
                put("block_idx", entry.blockIndex)
                put("excerpt", entry.excerpt.take(120))
                put("created_at", entry.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                if (entry.locatorJson != null) put("locator_json", entry.locatorJson)
            })
        }

        override fun listAnnotationsForBook(bookId: String): List<BookAnnotation> =
            AnnotationStore.listForBook(db, bookId)

        override fun insertAnnotation(ann: BookAnnotation): Long =
            AnnotationStore.insert(db, ann)

        override fun updateAnnotation(id: Long, colorHex: String, noteText: String, updatedAtMs: Long) =
            AnnotationStore.update(db, id, colorHex, noteText, updatedAtMs)

        override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {
            db.execSQL(
                "INSERT OR IGNORE INTO reading_activity(day_key, seconds, pages) VALUES(?, 0, 0)",
                arrayOf<Any>(dayKey),
            )
            if (replace) {
                db.execSQL(
                    "UPDATE reading_activity SET seconds = ?, pages = ? WHERE day_key = ?",
                    arrayOf<Any>(seconds, pages, dayKey),
                )
            } else {
                db.execSQL(
                    "UPDATE reading_activity SET seconds = MAX(seconds, ?), pages = MAX(pages, ?) WHERE day_key = ?",
                    arrayOf<Any>(seconds, pages, dayKey),
                )
            }
        }

        private fun queryBook(sql: String, args: Array<String>): BackupBookEntry? {
            db.rawQuery(sql, args).use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getString(0)
                val spine = ArrayList<String>()
                db.rawQuery("SELECT href FROM spine WHERE book_id=? ORDER BY idx ASC", arrayOf(id)).use { sc ->
                    while (sc.moveToNext()) spine.add(sc.getString(0))
                }
                return BackupBookEntry(
                    id = id,
                    contentSha256 = c.getString(1),
                    title = c.getString(2),
                    author = c.getString(3),
                    description = c.getString(4),
                    language = c.getString(5),
                    fileName = c.getString(6),
                    chapterCount = c.getInt(7),
                    lastChapterIndex = c.getInt(8),
                    lastBlockIndex = c.getInt(9),
                    status = ReadingStatus.fromCode(c.getString(10)),
                    tags = c.getString(11),
                    readingTimeSec = c.getLong(12),
                    addedAtMs = c.getLong(13),
                    lastReadAtMs = c.getLong(14),
                    spineHrefs = spine,
                )
            }
        }

        private fun bookValues(e: BackupBookEntry): ContentValues = ContentValues().apply {
            put("id", e.id)
            put("file_name", e.fileName)
            put("title", e.title)
            put("author", e.author)
            put("description", e.description)
            put("language", e.language)
            put("chapter_count", e.chapterCount)
            put("last_chapter", e.lastChapterIndex)
            put("last_block", e.lastBlockIndex)
            put("status", e.status.code)
            put("tags", e.tags)
            put("reading_time_sec", e.readingTimeSec)
            put("added_at", e.addedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            put("last_read_at", e.lastReadAtMs)
            if (!e.contentSha256.isNullOrBlank()) put("content_sha256", e.contentSha256)
        }
    }
}
