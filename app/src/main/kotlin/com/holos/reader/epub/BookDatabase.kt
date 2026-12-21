package com.holos.reader.epub

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.DocumentsContract
import com.holos.reader.web.WebArticle
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipOutputStream

/**
 * Local-first SQLite library & 6,000+ chapter index:
 * - Instant O(1) chapter lookup & searchable TOC across 6,000+ chapters
 * - Supports importing single `.epub`, whole directories (`ACTION_OPEN_DOCUMENT_TREE`), and pasted text
 * - Tracks local reading status, tags, bookmarks, and reading time statistics (no cloud/sync bloat)
 */
class BookDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION,
) {
    private val appCtx = context.applicationContext
    private val booksDir = File(appCtx.filesDir, "books").apply { mkdirs() }
    private val coversDir = File(appCtx.filesDir, "covers").apply { mkdirs() }
    internal var onBookImportedCallback: (Context, BookRecord) -> Unit =
        com.holos.reader.remote.ReaderSyncController::onBookImported
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        try { db.enableWriteAheadLogging() } catch (_: Exception) {}
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            SqliteLibraryBackupStore.recoverPendingRestore(
                db = db,
                booksDir = booksDir,
                prefs = com.holos.reader.tts.ReaderPreferences(appCtx),
            )
            SerialEpubReplacer.recoverPendingReplaces(booksDir) { bookId ->
                readBookFileName(db, bookId)
            }
        }
    }

    private fun readBookFileName(db: SQLiteDatabase, bookId: String): String? =
        db.rawQuery("SELECT file_name FROM books WHERE id=?", arrayOf(bookId)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE books (
                id TEXT PRIMARY KEY,
                file_name TEXT NOT NULL,
                title TEXT NOT NULL,
                author TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                language TEXT NOT NULL,
                cover_file TEXT,
                chapter_count INTEGER NOT NULL,
                last_chapter INTEGER NOT NULL DEFAULT 0,
                last_block INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'UNREAD',
                tags TEXT NOT NULL DEFAULT '',
                reading_time_sec INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL,
                last_read_at INTEGER NOT NULL DEFAULT 0,
                content_sha256 TEXT,
                web_content_sha256 TEXT,
                parser_version INTEGER NOT NULL DEFAULT 1,
                source_sha256 TEXT,
                source_charset TEXT
            )
        """)
        db.execSQL("""
            CREATE TABLE spine (
                book_id TEXT NOT NULL,
                idx INTEGER NOT NULL,
                item_id TEXT NOT NULL,
                href TEXT NOT NULL,
                media_type TEXT NOT NULL,
                linear INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY (book_id, idx)
            )
        """)
        db.execSQL("""
            CREATE TABLE toc (
                book_id TEXT NOT NULL,
                ord INTEGER NOT NULL,
                title TEXT NOT NULL,
                href TEXT NOT NULL,
                spine_idx INTEGER NOT NULL,
                depth INTEGER NOT NULL DEFAULT 0,
                fragment TEXT,
                PRIMARY KEY (book_id, ord)
            )
        """)
        db.execSQL("CREATE INDEX idx_toc_spine ON toc(book_id, spine_idx)")
        db.execSQL("CREATE INDEX idx_books_sha256 ON books(content_sha256)")
        db.execSQL("CREATE INDEX idx_books_web_content ON books(web_content_sha256)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_books_recent ON books(MAX(last_read_at, added_at))")
        db.execSQL("""
            CREATE TABLE bookmarks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                chapter_idx INTEGER NOT NULL,
                block_idx INTEGER NOT NULL,
                excerpt TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                locator_json TEXT
            )
        """)
        db.execSQL("CREATE INDEX idx_bm_book ON bookmarks(book_id)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS reading_activity (
                day_key TEXT PRIMARY KEY,
                seconds INTEGER NOT NULL DEFAULT 0,
                pages INTEGER NOT NULL DEFAULT 0
            )
        """)
        BookSearchIndex.createTables(db)
        AnnotationStore.createTables(db)
        LibraryOrganizationStore.createTables(db)
        com.holos.reader.dictionary.VocabularyStore.createTables(db)
        com.holos.reader.glossary.GlossaryStore.createTables(db)
        SyncLocalStore.createTables(db)
    }

    private fun existingColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        return cols
    }

    private fun ensureBookColumn(db: SQLiteDatabase, cols: MutableSet<String>, name: String, ddl: String) {
        if (name !in cols) {
            db.execSQL("ALTER TABLE books ADD COLUMN $name $ddl")
            cols.add(name)
        }
    }

    private fun upsertReadingActivity(db: SQLiteDatabase, dayKey: String, addSec: Long, addPages: Long) {
        // Stock Android 10 (API 29) ships SQLite 3.22.0 which does NOT support UPSERT (ON CONFLICT DO UPDATE).
        db.execSQL(
            "INSERT OR IGNORE INTO reading_activity(day_key, seconds, pages) VALUES(?, 0, 0)",
            arrayOf<Any>(dayKey),
        )
        db.execSQL(
            "UPDATE reading_activity SET seconds = seconds + ?, pages = pages + ? WHERE day_key = ?",
            arrayOf<Any>(addSec, addPages, dayKey),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        val bookCols = existingColumns(db, "books").toMutableSet()
        if (oldVersion < 2) {
            ensureBookColumn(db, bookCols, "description", "TEXT NOT NULL DEFAULT ''")
            ensureBookColumn(db, bookCols, "status", "TEXT NOT NULL DEFAULT 'UNREAD'")
            ensureBookColumn(db, bookCols, "tags", "TEXT NOT NULL DEFAULT ''")
            ensureBookColumn(db, bookCols, "reading_time_sec", "INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS reading_activity (
                    day_key TEXT PRIMARY KEY,
                    seconds INTEGER NOT NULL DEFAULT 0,
                    pages INTEGER NOT NULL DEFAULT 0
                )
            """)
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            db.rawQuery("SELECT reading_time_sec, last_read_at, last_chapter FROM books WHERE reading_time_sec > 0", null).use { c ->
                while (c.moveToNext()) {
                    val sec = c.getLong(0)
                    val ts = c.getLong(1).takeIf { it > 0L } ?: System.currentTimeMillis()
                    val pages = c.getInt(2).coerceAtLeast(1).toLong()
                    val dayKey = fmt.format(Date(ts))
                    upsertReadingActivity(db, dayKey, sec, pages)
                }
            }
        }
        if (oldVersion < 4) {
            ensureBookColumn(db, bookCols, "content_sha256", "TEXT")
            ensureBookColumn(db, bookCols, "parser_version", "INTEGER NOT NULL DEFAULT 1")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_books_sha256 ON books(content_sha256)")
        }
        if (oldVersion < 5) {
            val spineCols = existingColumns(db, "spine")
            if ("linear" !in spineCols) {
                db.execSQL("ALTER TABLE spine ADD COLUMN linear INTEGER NOT NULL DEFAULT 1")
            }
            val tocCols = existingColumns(db, "toc")
            if ("fragment" !in tocCols) {
                db.execSQL("ALTER TABLE toc ADD COLUMN fragment TEXT")
            }
        }
        if (oldVersion < 6) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_books_recent ON books(MAX(last_read_at, added_at))")
        }
        if (oldVersion < 7) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_books_sha256 ON books(content_sha256)")
        }
        if (oldVersion < 8) {
            ensureBookColumn(db, bookCols, "web_content_sha256", "TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_books_web_content ON books(web_content_sha256)")
        }
        if (oldVersion < 9) {
            val bmCols = existingColumns(db, "bookmarks")
            if ("locator_json" !in bmCols) {
                db.execSQL("ALTER TABLE bookmarks ADD COLUMN locator_json TEXT")
            }
        }
        if (oldVersion < 10) {
            BookSearchIndex.createTables(db)
        }
        if (oldVersion < 11) {
            AnnotationStore.createTables(db)
        }
        if (oldVersion < 12) {
            ensureBookColumn(db, bookCols, "source_sha256", "TEXT")
            ensureBookColumn(db, bookCols, "source_charset", "TEXT")
        }
        if (oldVersion < 13) {
            // Purely additive tables (collections, book_collections, book_user_metadata, saved_views)
            LibraryOrganizationStore.createTables(db)
        }
        if (oldVersion < 14) {
            // Purely additive tables (vocabulary_entries, glossary_entries, glossary_facts) (#194, #198)
            com.holos.reader.dictionary.VocabularyStore.createTables(db)
            com.holos.reader.glossary.GlossaryStore.createTables(db)
        }
        if (oldVersion < 15) {
            // Purely additive opt-in cross-device sync tables (#195)
            SyncLocalStore.createTables(db)
        }
        if (oldVersion < 16) {
            // Purely additive spoilerless X-Ray evidence & derived mention cache tables
            com.holos.reader.glossary.GlossaryStore.createTables(db)
        }
        if (oldVersion in 15..17) {
            // Adds the v18 scoped revisions and provenance, including the v17 conflict
            // and outbox columns through createTables' in-place column migration.
            SyncLocalStore.createTables(db)
        }
        if (oldVersion < 19) {
            // Purely additive vocabulary_entries.example column (#642), preserving existing cards and review history.
            com.holos.reader.dictionary.VocabularyStore.createTables(db)
        }
    }

    internal fun booksDirectory(): File = booksDir
    internal fun applicationContext(): Context = appCtx

    fun createBackupStore(prefs: com.holos.reader.tts.ReaderPreferences): LibraryBackupStore =
        SqliteLibraryBackupStore(this, prefs)

    fun getBookFile(record: BookRecord): File = File(booksDir, record.fileName)

    fun getCoverFile(record: BookRecord): File? =
        record.coverFileName?.let { File(coversDir, it) }?.takeIf { it.exists() }

    fun isDetached(record: BookRecord): Boolean = !getBookFile(record).exists()

    fun exportBookEpub(record: BookRecord, targetUri: Uri) {
        val src = getBookFile(record)
        require(src.exists() && src.length() > 0L) { "Файл книги відсутній на пристрої" }
        appCtx.contentResolver.openOutputStream(targetUri)?.use { out ->
            src.inputStream().use { input -> input.copyTo(out, 1 shl 16) }
        } ?: throw IllegalStateException("Не вдалося відкрити файл для експорту")
    }

    class TxtRelinkEncodingMismatchException(
        val bookId: String,
        message: String,
    ) : IllegalArgumentException(message)

    fun relinkBookFile(
        bookId: String,
        uri: Uri,
        confirmedLegacy: Boolean = false,
        charsetOverride: String? = null,
    ): BookRecord {
        val preExisting = getBook(bookId) ?: throw IllegalArgumentException("Книгу не знайдено")
        check(isDetached(preExisting)) { "Файл книги вже доступний" }
        val effectiveCharset = charsetOverride ?: preExisting.sourceCharset
        val mimeType = runCatching { appCtx.contentResolver.getType(uri) }.getOrNull()
        val displayName = queryUriDisplayName(uri) ?: uri.lastPathSegment
        val stagedRaw = File.createTempFile("relink-raw-", ".part", booksDir)
        val stagedPackaged = File.createTempFile("relink-pkg-", ".part", booksDir)
        try {
            val rawSha256 = copyUriBoundedWithSha256(uri, stagedRaw)
            val prepared = BookImportRegistry.prepareStagedFile(
                stagedRawFile = stagedRaw,
                rawSha256 = rawSha256,
                displayName = displayName,
                packagedEpubTarget = stagedPackaged,
                mimeType = mimeType,
                charsetOverride = effectiveCharset,
            )
            val staged = prepared.epubFile
            val sha256 = prepared.contentSha256
            return synchronized(importIndexLock) {
                val existing = getBook(bookId) ?: throw IllegalArgumentException("Книгу не знайдено")
                check(isDetached(existing)) { "Файл книги вже доступний" }
                val originalHash = existing.contentSha256
                if (!originalHash.isNullOrBlank()) {
                    val matchesDerived = originalHash.equals(sha256, ignoreCase = true)
                    val matchesLegacyRawTxt = existing.sourceCharset.isNullOrBlank() &&
                        prepared.format == BookImportRegistry.Format.TXT &&
                        originalHash.equals(prepared.sourceSha256, ignoreCase = true)
                    if (!matchesDerived && !matchesLegacyRawTxt) {
                        if (prepared.format == BookImportRegistry.Format.TXT &&
                            existing.sourceCharset.isNullOrBlank() &&
                            charsetOverride == null
                        ) {
                            throw TxtRelinkEncodingMismatchException(
                                bookId = bookId,
                                message = "Обраний TXT-файл не збігається з оригінальною книгою (SHA-256 mismatch). " +
                                    "Якщо файл було імпортовано в іншому кодуванні, оберіть кодування вручну.",
                            )
                        }
                        throw IllegalArgumentException(
                            "Обраний файл не збігається з оригінальною книгою (SHA-256 mismatch)",
                        )
                    }
                }
                val meta = EpubStreamingParser.parsePackage(staged)
                require(meta.spine.isNotEmpty()) { "Книга не містить жодного розділу" }
                if (originalHash.isNullOrBlank()) {
                    require(meta.spine.map { it.href } == getAllSpineHrefs(bookId)) {
                        "Шляхи та порядок розділів не збігаються зі збереженою книгою (spine mismatch)"
                    }
                    require(confirmedLegacy) {
                        "Для книги без SHA-256 підтвердьте, що вибрали оригінальний файл (confirmation required)"
                    }
                }
                checkImportCancelled()
                val dest = getBookFile(existing)
                val db = writableDatabase
                db.beginTransaction()
                var installed = false
                var successful = false
                var committed = false
                try {
                    check(db.update(
                        "books",
                        ContentValues().apply {
                            put("content_sha256", sha256)
                            put("source_sha256", prepared.sourceSha256)
                            put("source_charset", prepared.sourceCharset)
                        },
                        "id=?",
                        arrayOf(bookId),
                    ) == 1) { "Не вдалося оновити запис книги" }
                    // R879: Rebuild spine and TOC navigation when locating a detached EPUB.
                    replaceSpineAndToc(db, bookId, meta)
                    checkImportCancelled()
                    check(staged.renameTo(dest)) { "Не вдалося прив’язати файл книги" }
                    installed = true
                    checkImportCancelled()
                    db.setTransactionSuccessful()
                    successful = true
                } finally {
                    try {
                        db.endTransaction()
                        committed = successful
                    } finally {
                        if (installed && !committed) dest.delete()
                    }
                }
                restoreMissingCover(
                    existing.copy(
                        contentSha256 = sha256,
                        sourceSha256 = prepared.sourceSha256,
                        sourceCharset = prepared.sourceCharset,
                    ),
                    dest,
                    meta,
                )
            }
        } finally {
            stagedRaw.delete()
            stagedPackaged.delete()
        }
    }

    private fun queryUriDisplayName(uri: Uri): String? = try {
        appCtx.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) {
        null
    }

    private fun copyUriBoundedWithSha256(uri: Uri, target: File): String =
        appCtx.contentResolver.openInputStream(uri)?.use { copyEpubBoundedWithSha256(it, target) }
            ?: throw IllegalArgumentException("Не вдалося відкрити файл EPUB")

    private fun checkImportCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Import cancelled")
    }

    private fun copyEpubBoundedWithSha256(input: java.io.InputStream, target: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        val buf = ByteArray(1 shl 16)
        FileOutputStream(target).use { output ->
            while (true) {
                checkImportCancelled()
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                totalBytes += n
                if (totalBytes > MAX_IMPORT_BYTES) {
                    throw IllegalArgumentException("Файл EPUB перевищує ліміт 512 МБ")
                }
                md.update(buf, 0, n)
                output.write(buf, 0, n)
            }
            output.fd.sync()
        }
        require(totalBytes > 0L) { "Порожній файл EPUB" }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        file.inputStream().use { input ->
            while (true) {
                checkImportCancelled()
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal enum class ImportStatus { CREATED, REATTACHED, DUPLICATE }

    internal data class ImportedBook(val book: BookRecord, val status: ImportStatus)

    internal class BatchImportResult {
        var cancelled = false
        val processed: Int get() = added + reattached + duplicates + failed
        var added = 0
            private set
        var reattached = 0
            private set
        var duplicates = 0
            private set
        var failed = 0
            private set
        val failureDetails = mutableListOf<String>()

        fun record(status: ImportStatus) {
            when (status) {
                ImportStatus.CREATED -> added++
                ImportStatus.REATTACHED -> reattached++
                ImportStatus.DUPLICATE -> duplicates++
            }
        }

        fun recordFailure(name: String, error: Exception) {
            failed++
            if (failureDetails.size < 20) {
                val reason = error.localizedMessage?.lineSequence()?.firstOrNull()?.take(180)
                failureDetails.add(listOfNotNull(name.take(160), reason?.takeIf { it.isNotBlank() }).joinToString(": "))
            }
        }
    }

    fun importFromUri(
        uri: Uri,
        displayName: String?,
        charsetOverride: String? = null,
        mimeType: String? = null,
    ): BookRecord =
        importUri(uri, displayName, charsetOverride, mimeType).book

    internal fun importFromUriWithStatus(
        uri: Uri,
        displayName: String?,
        charsetOverride: String? = null,
        mimeType: String? = null,
    ): ImportedBook =
        importUri(uri, displayName, charsetOverride, mimeType)

    internal fun stageUriToTempFile(uri: Uri): Pair<File, String> {
        val stagedRaw = File.createTempFile("preview-raw-", ".part", booksDir)
        return try {
            val rawSha256 = copyUriBoundedWithSha256(uri, stagedRaw)
            stagedRaw to rawSha256
        } catch (t: Throwable) {
            stagedRaw.delete()
            throw t
        }
    }

    internal fun importStagedRawFile(
        stagedRaw: File,
        rawSha256: String,
        displayName: String?,
        mimeType: String? = null,
        charsetOverride: String? = null,
    ): ImportedBook {
        val id = UUID.randomUUID().toString().substring(0, 12)
        val safeName = "$id.epub"
        val stagedPackaged = File(booksDir, "$safeName.part")
        val prepared = try {
            checkImportCancelled()
            BookImportRegistry.prepareStagedFile(
                stagedRawFile = stagedRaw,
                rawSha256 = rawSha256,
                displayName = displayName,
                packagedEpubTarget = stagedPackaged,
                mimeType = mimeType,
                charsetOverride = charsetOverride,
            )
        } catch (t: Throwable) {
            stagedRaw.delete()
            stagedPackaged.delete()
            throw t
        }
        if (prepared.ownsEpubFile) {
            stagedRaw.delete()
        } else {
            stagedPackaged.delete()
        }
        return indexLocalEpubFile(
            id = id,
            safeName = safeName,
            stagedFile = prepared.epubFile,
            displayName = displayName,
            sha256 = prepared.contentSha256,
            sourceSha256 = prepared.sourceSha256,
            sourceCharset = prepared.sourceCharset,
        )
    }

    internal fun importHtmlFileWithDirectory(
        htmlFile: File,
        rootDir: File = htmlFile.parentFile ?: htmlFile,
        displayName: String? = htmlFile.name,
        options: HtmlImporter.HtmlImportOptions = HtmlImporter.HtmlImportOptions(),
    ): BookRecord = stageImport(
        displayName = displayName,
        htmlResourceResolver = FileDirectoryResourceResolver(rootDir = rootDir, baseDir = htmlFile.parentFile ?: rootDir),
        htmlOptions = options,
    ) { target ->
        htmlFile.inputStream().use { copyEpubBoundedWithSha256(it, target) }
    }.book

    internal fun importBatchFile(
        uri: Uri,
        displayName: String?,
        result: BatchImportResult,
        htmlResourceResolver: HtmlResourceResolver = HtmlResourceResolver.NONE,
    ) {
        try {
            result.record(importUri(uri, displayName, htmlResourceResolver = htmlResourceResolver).status)
        } catch (_: InterruptedIOException) {
            result.cancelled = true
        } catch (error: Exception) {
            result.recordFailure(displayName ?: uri.lastPathSegment ?: "EPUB", error)
        }
    }

    private fun importUri(
        uri: Uri,
        displayName: String?,
        charsetOverride: String? = null,
        mimeType: String? = null,
        htmlResourceResolver: HtmlResourceResolver = HtmlResourceResolver.NONE,
    ): ImportedBook {
        val resolvedMime = mimeType ?: runCatching { appCtx.contentResolver.getType(uri) }.getOrNull()
        return stageImport(
            displayName = displayName,
            mimeType = resolvedMime,
            charsetOverride = charsetOverride,
            htmlResourceResolver = htmlResourceResolver,
        ) { copyUriBoundedWithSha256(uri, it) }
    }

    internal fun importAcquiredEpub(input: java.io.InputStream, displayName: String?): BookRecord =
        importAcquiredEpubWithStatus(input, displayName).book

    internal fun importAcquiredEpubWithStatus(input: java.io.InputStream, displayName: String?): ImportedBook =
        stageImport(displayName) {
            val sha256 = copyEpubBoundedWithSha256(input, it)
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("EPUB acquisition cancelled")
            sha256
        }

    private fun stageImport(
        displayName: String?,
        mimeType: String? = null,
        charsetOverride: String? = null,
        htmlResourceResolver: HtmlResourceResolver = HtmlResourceResolver.NONE,
        htmlOptions: HtmlImporter.HtmlImportOptions = HtmlImporter.HtmlImportOptions(),
        copy: (File) -> String,
    ): ImportedBook {
        val id = UUID.randomUUID().toString().substring(0, 12)
        val safeName = "$id.epub"
        val stagedRaw = File(booksDir, "$id.raw.part")
        val stagedPackaged = File(booksDir, "$safeName.part")
        val rawSha256 = try {
            copy(stagedRaw)
        } catch (t: Throwable) {
            stagedRaw.delete()
            throw t
        }
        val prepared = try {
            checkImportCancelled()
            BookImportRegistry.prepareStagedFile(
                stagedRawFile = stagedRaw,
                rawSha256 = rawSha256,
                displayName = displayName,
                packagedEpubTarget = stagedPackaged,
                mimeType = mimeType,
                charsetOverride = charsetOverride,
                htmlResourceResolver = htmlResourceResolver,
                htmlOptions = htmlOptions,
            )
        } catch (t: Throwable) {
            stagedRaw.delete()
            stagedPackaged.delete()
            throw t
        }
        if (prepared.ownsEpubFile) {
            stagedRaw.delete()
        } else {
            stagedPackaged.delete()
        }
        return indexLocalEpubFile(
            id = id,
            safeName = safeName,
            stagedFile = prepared.epubFile,
            displayName = displayName,
            sha256 = prepared.contentSha256,
            sourceSha256 = prepared.sourceSha256,
            sourceCharset = prepared.sourceCharset,
        )
    }

    /**
     * Batch-imports all `.epub` files from a user-selected directory (ACTION_OPEN_DOCUMENT_TREE).
     */
    internal fun importFromDirectoryTree(treeUri: Uri, onProgress: (Int, String?) -> Unit = { _, _ -> }): BatchImportResult {
        val result = BatchImportResult()
        try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            importDirectoryRecursive(treeUri, rootDocId, rootDocId, emptyList(), 0, result, onProgress)
        } catch (_: InterruptedIOException) {
            result.cancelled = true
        } catch (error: Exception) {
            result.recordFailure(treeUri.lastPathSegment ?: "EPUB", error)
        }
        return result
    }

    private fun importDirectoryRecursive(
        treeUri: Uri,
        rootDocId: String,
        parentDocId: String,
        currentDirSegments: List<String>,
        depth: Int,
        result: BatchImportResult,
        onProgress: (Int, String?) -> Unit,
    ) {
        checkImportCancelled()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val cursor = appCtx.contentResolver.query(childrenUri, cols, null, null, null)
            ?: throw java.io.IOException("Document provider returned no directory listing")
        cursor.use { c ->
            while (c.moveToNext()) {
                checkImportCancelled()
                val childId = c.getString(0)
                val name = c.getString(1) ?: childId
                val mime = c.getString(2) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    try {
                        check(depth < 6) { "Maximum folder depth reached" }
                        importDirectoryRecursive(treeUri, rootDocId, childId, currentDirSegments + name, depth + 1, result, onProgress)
                    } catch (error: InterruptedIOException) {
                        throw error
                    } catch (error: Exception) {
                        result.recordFailure(name, error)
                    }
                } else if (BookImportRegistry.isSupportedFolderImportFile(name, mime)) {
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    val htmlResolver = SafHtmlResourceResolver(
                        contentResolver = appCtx.contentResolver,
                        treeUri = treeUri,
                        rootDocId = rootDocId,
                        currentDirSegments = currentDirSegments,
                    )
                    onProgress(result.processed, name)
                    importBatchFile(fileUri, name, result, htmlResourceResolver = htmlResolver)
                    checkImportCancelled()
                    onProgress(result.processed, name)
                }
            }
        }
    }

    /**
     * Converts pasted plain text into a valid local EPUB 3 file so it works seamlessly with
     * ReaderActivity, HolosTTS, bookmarks, and Offline Audio.
     */
    fun importFromPastedText(title: String, bodyText: String): BookRecord {
        val id = UUID.randomUUID().toString().substring(0, 12)
        val safeName = "$id.epub"
        val cleanTitle = title.trim().ifEmpty { "Вставлений текст" }
        val staged = File(booksDir, "$safeName.part")
        try {
            checkImportCancelled()
            buildSingleChapterEpub(staged, cleanTitle, bodyText)
            val sha256 = computeFileSha256(staged)
            return indexLocalEpubFile(id, safeName, staged, cleanTitle, sha256).book
        } finally {
            staged.delete()
        }
    }

    internal fun importReviewedArticle(
        article: WebArticle,
        title: String,
        selected: List<WebArticle.Block>,
        deduplicate: Boolean = true,
    ): Pair<BookRecord, Boolean> {
        require(title.isNotBlank() && title.length <= 400 && selected.isNotEmpty())
        val markup = buildString {
            var listTag: String? = null
            for (block in selected) {
                checkImportCancelled()
                val next = when (block.kind) {
                    WebArticle.Kind.ORDERED_ITEM -> "ol"
                    WebArticle.Kind.UNORDERED_ITEM -> "ul"
                    else -> null
                }
                if (listTag != next) {
                    listTag?.let { append("</").append(it).append('>') }
                    next?.let { append('<').append(it).append('>') }
                    listTag = next
                }
                val tag = block.kind.tag
                append('<').append(tag).append('>').append(xmlText(block.text)).append("</").append(tag).append('>')
            }
            listTag?.let { append("</").append(it).append('>') }
        }
        val content = MessageDigest.getInstance("SHA-256").digest(markup.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val id = UUID.randomUUID().toString().take(12)
        val name = "$id.epub"
        val staged = File(booksDir, "$name.part")
        try {
            writeSingleChapterEpub(staged, title, markup, article.source.host, article.language,
                article.source.toASCIIString())
            val imported = indexLocalEpubFile(
                id,
                name,
                staged,
                title,
                computeFileSha256(staged),
                content,
                deduplicate = deduplicate,
            )
            return imported.book to (imported.status == ImportStatus.DUPLICATE)
        } finally {
            staged.delete()
        }
    }

    /**
     * Replaces an existing serial chapter EPUB in-place only after explicit user confirmation,
     * preserving book ID, annotations, and manual bookmarks while updating title/content hashes.
     */
    internal fun replaceReviewedArticle(
        bookId: String,
        article: WebArticle,
        title: String,
        selected: List<WebArticle.Block>,
    ): BookRecord {
        require(title.isNotBlank() && title.length <= 400 && selected.isNotEmpty())
        val markup = buildString {
            var listTag: String? = null
            for (block in selected) {
                checkImportCancelled()
                val next = when (block.kind) {
                    WebArticle.Kind.ORDERED_ITEM -> "ol"
                    WebArticle.Kind.UNORDERED_ITEM -> "ul"
                    else -> null
                }
                if (listTag != next) {
                    listTag?.let { append("</").append(it).append('>') }
                    next?.let { append('<').append(it).append('>') }
                    listTag = next
                }
                val tag = block.kind.tag
                append('<').append(tag).append('>').append(xmlText(block.text)).append("</").append(tag).append('>')
            }
            listTag?.let { append("</").append(it).append('>') }
        }
        val contentDigest = MessageDigest.getInstance("SHA-256").digest(markup.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val staged = File.createTempFile("serial-replace-", ".part", booksDir)
        try {
            writeSingleChapterEpub(
                staged, title, markup, article.source.host, article.language,
                article.source.toASCIIString(),
            )
            val fileSha256 = computeFileSha256(staged)
            return synchronized(importIndexLock) {
                val existing = getBook(bookId)
                    ?: return@synchronized importReviewedArticle(article, title, selected).first
                val db = writableDatabase
                SerialEpubReplacer.replaceAtomically(
                    booksDir = booksDir,
                    bookId = bookId,
                    oldFileName = existing.fileName,
                    oldSha256 = existing.contentSha256.orEmpty(),
                    stagedFile = staged,
                    newSha256 = fileSha256,
                    checkCancelled = { checkImportCancelled() },
                    commitDbUpdate = { newFileName ->
                        db.beginTransaction()
                        try {
                            checkImportCancelled()
                            val booksUpdated = db.update(
                                "books",
                                ContentValues().apply {
                                    put("file_name", newFileName)
                                    put("title", title)
                                    put("content_sha256", fileSha256)
                                    put("web_content_sha256", contentDigest)
                                },
                                "id=?",
                                arrayOf(bookId),
                            )
                            check(booksUpdated == 1) { "Unable to update chapter row in books table" }
                            db.update(
                                "toc",
                                ContentValues().apply { put("title", title) },
                                "book_id=? AND ord=0",
                                arrayOf(bookId),
                            )
                            db.setTransactionSuccessful()
                        } finally {
                            db.endTransaction()
                        }
                    },
                    readCurrentDbFileName = { id -> readBookFileName(db, id) },
                )
                getBook(bookId) ?: existing
            }
        } finally {
            staged.delete()
        }
    }

    private fun findAllBySha256(sha256: String): List<BookRecord> {
        val out = ArrayList<BookRecord>()
        readableDatabase.rawQuery(
            "SELECT id FROM books WHERE content_sha256=?",
            arrayOf(sha256),
        ).use { c ->
            while (c.moveToNext()) {
                getBook(c.getString(0))?.let { out.add(it) }
            }
        }
        return out
    }

    /**
     * Libraries from before schema 4 have no content digests. Recover a matching identity at
     * import time, when the candidate length and SHA-256 are already known.
     */
    private fun findLegacyEpubMatch(sha256: String, bytes: Long): BookRecord? {
        val db = writableDatabase
        val id = db.rawQuery(
            "SELECT id, file_name FROM books WHERE content_sha256 IS NULL OR content_sha256='' " +
                "ORDER BY last_read_at DESC, added_at ASC, id ASC",
            null,
        ).use { cursor ->
            var match: String? = null
            while (cursor.moveToNext()) {
                checkImportCancelled()
                val name = cursor.getString(1)
                if (name != File(name).name) continue
                val file = File(booksDir, name)
                if (!file.isFile || file.length() != bytes) continue
                val digest = try {
                    computeFileSha256(file)
                } catch (cancelled: InterruptedIOException) {
                    throw cancelled
                } catch (_: IOException) {
                    continue
                }
                if (digest == sha256) {
                    match = cursor.getString(0)
                    break
                }
            }
            match
        } ?: return null
        checkImportCancelled()
        db.update(
            "books",
            ContentValues().apply { put("content_sha256", sha256) },
            "id=? AND (content_sha256 IS NULL OR content_sha256='')",
            arrayOf(id),
        )
        return getBook(id)
    }

    internal fun restoreMissingCover(book: BookRecord, epubFile: File, parsed: ParsedEpubMeta? = null): BookRecord {
        if (getCoverFile(book) != null) return book
        val meta = parsed ?: try {
            EpubStreamingParser.parsePackage(epubFile)
        } catch (_: Exception) {
            return book
        }
        val coverName = storeCover(book.id, epubFile, meta.coverEntryPath) ?: return book
        writableDatabase.update(
            "books",
            ContentValues().apply { put("cover_file", coverName) },
            "id=?",
            arrayOf(book.id),
        )
        return book.copy(coverFileName = coverName)
    }

    private fun storeCover(bookId: String, epubFile: File, entryPath: String?): String? {
        if (entryPath == null) return null
        var staged: File? = null
        return try {
            val bytes = ZipFile(epubFile).use { EpubStreamingParser.extractEntryBytes(it, entryPath) }
            if (bytes == null || bytes.isEmpty()) return null
            val rawExt = entryPath.substringAfterLast('.', "jpg").lowercase()
            val ext = if (rawExt in setOf("jpg", "jpeg", "png", "webp", "gif")) rawExt else "jpg"
            val coverName = "$bookId.$ext"
            staged = File.createTempFile("cover-", ".part", coversDir)
            staged.writeBytes(bytes)
            if (staged.renameTo(File(coversDir, coverName))) coverName else null
        } catch (_: Exception) {
            null
        } finally {
            staged?.delete()
        }
    }

    private fun indexLocalEpubFile(
        id: String,
        safeName: String,
        stagedFile: File,
        displayName: String?,
        sha256: String,
        webContent: String? = null,
        sourceSha256: String? = null,
        sourceCharset: String? = null,
        deduplicate: Boolean = true,
    ): ImportedBook = synchronized(importIndexLock) {
        val imported = try {
            checkImportCancelled()
            indexStagedEpub(
                id,
                safeName,
                stagedFile,
                displayName,
                sha256,
                webContent,
                sourceSha256,
                sourceCharset,
                deduplicate = deduplicate,
            )
        } finally {
            stagedFile.delete()
        }
        // R435 / R497: Replay deferred events and mark previously removed editions for rehydration.
        if (imported.status == ImportStatus.CREATED || imported.status == ImportStatus.REATTACHED) {
            imported.book.contentSha256?.let { sha ->
                runCatching { SyncLocalStore.onBookImportedCheckRehydrate(writableDatabase, sha) }
            }
            runCatching { onBookImportedCallback(appCtx, imported.book) }
        }
        imported
    }

    private fun indexStagedEpub(
        id: String,
        safeName: String,
        stagedFile: File,
        displayName: String?,
        sha256: String,
        webContent: String?,
        sourceSha256: String?,
        sourceCharset: String?,
        deduplicate: Boolean = true,
    ): ImportedBook {
        if (deduplicate) {
            if (webContent != null) {
                val ids = readableDatabase.rawQuery(
                    "SELECT id FROM books WHERE web_content_sha256=? ORDER BY added_at ASC, id ASC", arrayOf(webContent),
                ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
                ids.asSequence().mapNotNull(::getBook).firstOrNull { !isDetached(it) }?.let {
                    return ImportedBook(it, ImportStatus.DUPLICATE)
                }
            }
            val matches = findAllBySha256(sha256)
            val attached = matches.firstOrNull { !isDetached(it) } ?: findLegacyEpubMatch(sha256, stagedFile.length())
            attached?.let { healthy ->
                stagedFile.delete()
                // R880: Repair missing covers even when cover_file is null (e.g. after portable backup restore).
                val book = restoreMissingCover(healthy, getBookFile(healthy))
                return ImportedBook(book, ImportStatus.DUPLICATE)
            }
            matches.firstOrNull { isDetached(it) }?.let { detached ->
                checkImportCancelled()
                val meta = try {
                    EpubStreamingParser.parsePackage(stagedFile).also {
                        require(it.spine.isNotEmpty()) { "EPUB не містить жодного розділу" }
                    }
                } catch (e: Exception) {
                    stagedFile.delete()
                    throw e
                }
                val dest = getBookFile(detached)
                dest.parentFile?.mkdirs()
                val db = writableDatabase
                db.beginTransaction()
                var installed = false
                var successful = false
                var committed = false
                try {
                    // R879: Commit rebuilt spine + TOC atomically with reattaching the EPUB file.
                    replaceSpineAndToc(db, detached.id, meta)
                    checkImportCancelled()
                    check(stagedFile.renameTo(dest)) { "Не вдалося відновити файл книги" }
                    installed = true
                    checkImportCancelled()
                    db.setTransactionSuccessful()
                    successful = true
                } finally {
                    try {
                        db.endTransaction()
                        committed = successful
                    } finally {
                        if (installed && !committed) dest.delete()
                    }
                }
                val refreshed = getBook(detached.id) ?: detached.copy(chapterCount = meta.spine.size)
                return ImportedBook(restoreMissingCover(refreshed, dest, meta), ImportStatus.REATTACHED)
            }
        }

        val meta = try {
            EpubStreamingParser.parsePackage(stagedFile).also {
                require(it.spine.isNotEmpty()) { "EPUB не містить жодного розділу" }
            }
        } catch (e: Exception) {
            stagedFile.delete()
            throw e
        }

        checkImportCancelled()
        // Open the transaction before creating permanent artifacts. A locked/full database
        // must never leave a half-imported book behind.
        val db = writableDatabase
        db.beginTransaction()
        var coverName: String? = null
        val destFile = File(booksDir, safeName)
        var successful = false
        var committed = false
        return try {
            checkImportCancelled()
            coverName = storeCover(id, stagedFile, meta.coverEntryPath)
            val fallbackTitle = BookImportRegistry.stripKnownExtension(displayName)?.takeIf { it.isNotBlank() }
            val resolvedTitle = meta.title.ifBlank { fallbackTitle ?: "Без назви" }

            val record = BookRecord(
                id = id,
                fileName = safeName,
                title = resolvedTitle,
                author = meta.author,
                description = meta.description.take(280),
                language = meta.language,
                coverFileName = coverName,
                chapterCount = meta.spine.size,
                status = ReadingStatus.UNREAD,
                addedAtMs = System.currentTimeMillis(),
                contentSha256 = sha256,
                parserVersion = CURRENT_PARSER_VERSION,
                sourceSha256 = sourceSha256,
                sourceCharset = sourceCharset,
                importedTitle = resolvedTitle,
                importedAuthor = meta.author,
                importedDescription = meta.description.take(280),
                seriesName = meta.seriesName,
                seriesIndex = meta.seriesIndex,
                importedSeriesName = meta.seriesName,
                importedSeriesIndex = meta.seriesIndex,
            )
            db.insertOrThrow("books", null, ContentValues().apply {
                put("id", record.id)
                put("file_name", record.fileName)
                put("title", record.title)
                put("author", record.author)
                put("description", record.description)
                put("language", record.language)
                put("cover_file", record.coverFileName)
                put("chapter_count", record.chapterCount)
                put("last_chapter", 0)
                put("last_block", 0)
                put("status", record.status.code)
                put("tags", "")
                put("reading_time_sec", 0L)
                put("added_at", record.addedAtMs)
                put("last_read_at", 0L)
                put("content_sha256", record.contentSha256)
                put("web_content_sha256", webContent)
                put("parser_version", record.parserVersion)
                put("source_sha256", record.sourceSha256)
                put("source_charset", record.sourceCharset)
            })
            if (meta.seriesName != null || meta.seriesIndex != null) {
                LibraryOrganizationStore.recordImportedSeries(
                    db = db,
                    bookId = record.id,
                    importedSeriesName = meta.seriesName,
                    importedSeriesIndex = meta.seriesIndex,
                    nowMs = record.addedAtMs,
                )
            }

            db.compileStatement("INSERT INTO spine(book_id, idx, item_id, href, media_type, linear) VALUES(?,?,?,?,?,?)").use { spineStmt ->
                for (s in meta.spine) {
                    checkImportCancelled()
                    spineStmt.clearBindings()
                    spineStmt.bindString(1, record.id)
                    spineStmt.bindLong(2, s.index.toLong())
                    spineStmt.bindString(3, s.id)
                    spineStmt.bindString(4, s.href)
                    spineStmt.bindString(5, s.mediaType)
                    spineStmt.bindLong(6, if (s.linear) 1L else 0L)
                    spineStmt.executeInsert()
                }
            }
            db.compileStatement("INSERT INTO toc(book_id, ord, title, href, spine_idx, depth, fragment) VALUES(?,?,?,?,?,?,?)").use { tocStmt ->
                meta.toc.forEachIndexed { ord, t ->
                    checkImportCancelled()
                    tocStmt.clearBindings()
                    tocStmt.bindString(1, record.id)
                    tocStmt.bindLong(2, ord.toLong())
                    tocStmt.bindString(3, if (t.generatedTitle) "" else t.title)
                    tocStmt.bindString(4, t.href)
                    tocStmt.bindLong(5, t.spineIndex.toLong())
                    tocStmt.bindLong(6, t.depth.toLong())
                    if (t.fragment != null) tocStmt.bindString(7, t.fragment) else tocStmt.bindNull(7)
                    tocStmt.executeInsert()
                }
            }
            checkImportCancelled()
            check(stagedFile.renameTo(destFile)) { "Не вдалося зберегти файл EPUB" }
            checkImportCancelled()
            db.setTransactionSuccessful()
            successful = true
            ImportedBook(record, ImportStatus.CREATED)
        } finally {
            try {
                db.endTransaction()
                committed = successful
            } finally {
                if (!committed) {
                    destFile.delete()
                    coverName?.let { File(coversDir, it).delete() }
                }
            }
        }
    }

    private fun hydrateBookRecord(
        c: android.database.Cursor,
        userMeta: BookUserMetadata?,
        collectionIds: List<String>,
    ): BookRecord {
        val importedTitle = c.getString(2)
        val importedAuthor = c.getString(3)
        val importedDescription = c.getString(4)
        return BookRecord(
            id = c.getString(0),
            fileName = c.getString(1),
            title = userMeta?.effectiveTitle(importedTitle) ?: importedTitle,
            author = userMeta?.effectiveAuthor(importedAuthor) ?: importedAuthor,
            description = userMeta?.effectiveDescription(importedDescription) ?: importedDescription,
            language = c.getString(5),
            coverFileName = if (c.isNull(6)) null else c.getString(6),
            chapterCount = c.getInt(7),
            lastChapterIndex = c.getInt(8),
            lastBlockIndex = c.getInt(9),
            status = ReadingStatus.fromCode(c.getString(10)),
            tags = c.getString(11),
            readingTimeSec = c.getLong(12),
            addedAtMs = c.getLong(13),
            lastReadAtMs = c.getLong(14),
            contentSha256 = if (c.isNull(15)) null else c.getString(15),
            parserVersion = c.getInt(16),
            sourceSha256 = if (c.columnCount > 17 && !c.isNull(17)) c.getString(17) else null,
            sourceCharset = if (c.columnCount > 18 && !c.isNull(18)) c.getString(18) else null,
            importedTitle = importedTitle,
            importedAuthor = importedAuthor,
            importedDescription = importedDescription,
            seriesName = userMeta?.effectiveSeriesName(),
            seriesIndex = userMeta?.effectiveSeriesIndex(),
            importedSeriesName = userMeta?.importedSeriesName,
            importedSeriesIndex = userMeta?.importedSeriesIndex,
            hasUserMetadataEdits = userMeta?.hasUserEdits() == true,
            collectionIds = collectionIds,
        )
    }

    fun listBooks(
        searchQuery: String = "",
        sortBy: String = "RECENT",
        statusFilter: String = "ALL",
        collectionId: String? = null,
        seriesFilter: String? = null,
    ): List<BookRecord> {
        val db = readableDatabase
        val userMetaMap = LibraryOrganizationStore.loadAllUserMetadata(db)
        val collectionsMap = LibraryOrganizationStore.loadAllBookCollections(db)
        val raw = mutableListOf<BookRecord>()
        db.rawQuery(
            "SELECT id,file_name,title,author,description,language,cover_file,chapter_count," +
                "last_chapter,last_block,status,tags,reading_time_sec,added_at,last_read_at,content_sha256,parser_version," +
                "source_sha256,source_charset " +
                "FROM books",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                raw.add(hydrateBookRecord(c, userMetaMap[id], collectionsMap[id].orEmpty()))
            }
        }
        return LibrarySortAndFilter.filterAndSort(
            raw,
            LibraryQuerySpec(
                searchQuery = searchQuery,
                sortBy = sortBy,
                statusFilter = statusFilter,
                collectionId = collectionId,
                seriesFilter = seriesFilter,
            ),
        )
    }

    fun getBook(bookId: String): BookRecord? {
        val db = readableDatabase
        val userMeta = LibraryOrganizationStore.getUserMetadata(db, bookId)
        val colIds = LibraryOrganizationStore.listCollectionIdsForBook(db, bookId)
        db.rawQuery(
            "SELECT id,file_name,title,author,description,language,cover_file,chapter_count," +
                "last_chapter,last_block,status,tags,reading_time_sec,added_at,last_read_at,content_sha256,parser_version," +
                "source_sha256,source_charset " +
                "FROM books WHERE id=? LIMIT 1",
            arrayOf(bookId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return hydrateBookRecord(c, userMeta, colIds)
        }
    }

    /**
     * Refreshes ONLY imported metadata from the book's EPUB package while keeping all
     * user-edited metadata (`book_user_metadata`) intact by stable `book_id`.
     */
    fun refreshImportedMetadata(bookId: String): BookRecord? {
        val existing = getBook(bookId) ?: return null
        val file = getBookFile(existing)
        if (!file.exists() || !file.isFile) return existing
        val meta = EpubStreamingParser.parsePackage(file)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(
                "books",
                ContentValues().apply {
                    if (meta.title.isNotBlank()) put("title", meta.title)
                    if (meta.author.isNotBlank()) put("author", meta.author)
                    put("description", meta.description.take(280))
                    if (meta.language.isNotBlank()) put("language", meta.language)
                },
                "id=?",
                arrayOf(bookId),
            )
            LibraryOrganizationStore.recordImportedSeries(
                db = db,
                bookId = bookId,
                importedSeriesName = meta.seriesName,
                importedSeriesIndex = meta.seriesIndex,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return getBook(bookId)
    }

    fun getAllSpineHrefs(bookId: String): List<String> {
        val out = ArrayList<String>(256)
        readableDatabase.rawQuery(
            "SELECT href FROM spine WHERE book_id=? ORDER BY idx ASC",
            arrayOf(bookId)
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun getAllSpineItems(bookId: String): List<SpineItem> {
        val out = ArrayList<SpineItem>(256)
        readableDatabase.rawQuery(
            "SELECT idx, item_id, href, media_type, linear FROM spine WHERE book_id=? ORDER BY idx ASC",
            arrayOf(bookId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(SpineItem(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0))
            }
        }
        return out
    }

    fun getSpineItem(bookId: String, index: Int): SpineItem? {
        readableDatabase.rawQuery(
            "SELECT idx, item_id, href, media_type, linear FROM spine WHERE book_id=? AND idx=?",
            arrayOf(bookId, index.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            return SpineItem(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), linear = c.getInt(4) != 0)
        }
    }

    fun findNextLinearChapter(bookId: String, currentIndex: Int, delta: Int): Int? {
        val sql = when {
            delta > 0 -> "SELECT idx FROM spine WHERE book_id=? AND idx>? AND linear=1 ORDER BY idx ASC LIMIT 1"
            delta < 0 -> "SELECT idx FROM spine WHERE book_id=? AND idx<? AND linear=1 ORDER BY idx DESC LIMIT 1"
            else -> return null
        }
        return readableDatabase.rawQuery(sql, arrayOf(bookId, currentIndex.toString())).use {
            if (it.moveToFirst()) it.getInt(0) else null
        }
    }

    /**
     * Older indexes stored fallback labels as ordinary titles. Reparse the local package and
     * require every indexed row to match its generated counterpart before changing any title.
     * This touches the TOC label only and leaves navigation, progress and audio identities intact.
     */
    /** R879: Shared transactional spine + TOC index replacement for import, locate, and repair. */
    private fun replaceSpineAndToc(db: SQLiteDatabase, bookId: String, meta: ParsedEpubMeta) {
        db.delete("spine", "book_id=?", arrayOf(bookId))
        meta.spine.forEach { sp ->
            db.insertOrThrow("spine", null, ContentValues().apply {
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
            db.insertOrThrow("toc", null, ContentValues().apply {
                put("book_id", bookId)
                put("ord", ord)
                put("title", t.title)
                put("href", t.href)
                put("spine_idx", t.spineIndex)
                put("depth", t.depth)
                if (t.fragment != null) put("fragment", t.fragment)
            })
        }
        db.update(
            "books",
            ContentValues().apply {
                put("chapter_count", meta.spine.size)
                put("parser_version", CURRENT_PARSER_VERSION)
            },
            "id=?",
            arrayOf(bookId),
        )
    }

    internal fun reconcileTocTitles(book: BookRecord) {
        val hasTocRows = readableDatabase.rawQuery(
            "SELECT 1 FROM toc WHERE book_id=? LIMIT 1",
            arrayOf(book.id),
        ).use { it.moveToFirst() }
        if (book.parserVersion >= CURRENT_PARSER_VERSION && hasTocRows) return
        synchronized(importIndexLock) {
            val latest = getBook(book.id) ?: return
            if (isDetached(latest)) return
            val db = writableDatabase
            val latestHasToc = db.rawQuery(
                "SELECT 1 FROM toc WHERE book_id=? LIMIT 1",
                arrayOf(latest.id),
            ).use { it.moveToFirst() }
            if (!latestHasToc) {
                val meta = runCatching { EpubStreamingParser.parsePackage(getBookFile(latest)) }.getOrNull()
                if (meta != null && meta.spine.isNotEmpty() && meta.toc.isNotEmpty()) {
                    db.beginTransaction()
                    try {
                        replaceSpineAndToc(db, latest.id, meta)
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    return
                }
            }
            if (latest.parserVersion >= CURRENT_PARSER_VERSION) return
            val mightBeGenerated = db.rawQuery(
                "SELECT 1 FROM toc WHERE book_id=? AND ord=0 AND title='Розділ 1' AND spine_idx=0 AND depth=0",
                arrayOf(latest.id),
            ).use { it.moveToFirst() }
            val generated = if (mightBeGenerated) {
                val toc = EpubStreamingParser.parsePackage(getBookFile(latest)).toc
                toc.takeIf { it.isNotEmpty() && it.all(TocEntry::generatedTitle) }.orEmpty()
            } else emptyList()
            val matches = generated.isNotEmpty() && db.rawQuery(
                "SELECT title, href, spine_idx, depth, fragment, ord FROM toc WHERE book_id=? ORDER BY ord",
                arrayOf(latest.id),
            ).use { rows ->
                generated.all { entry ->
                    rows.moveToNext() && rows.getString(0) == entry.title && rows.getString(1) == entry.href &&
                        rows.getInt(2) == entry.spineIndex && rows.getInt(3) == entry.depth && rows.isNull(4) &&
                        rows.getInt(5) == entry.spineIndex
                } && !rows.moveToNext()
            }
            db.beginTransaction()
            try {
                if (matches) {
                    db.update("toc", ContentValues().apply { put("title", "") }, "book_id=?", arrayOf(latest.id))
                }
                db.update("books", ContentValues().apply { put("parser_version", CURRENT_PARSER_VERSION) },
                    "id=?", arrayOf(latest.id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Return the indexed chapter title verbatim; the reader localizes a missing title. */
    fun getChapterTitle(bookId: String, spineIdx: Int): String? {
        readableDatabase.rawQuery(
            "SELECT title FROM toc WHERE book_id=? AND spine_idx=? ORDER BY ord ASC LIMIT 1",
            arrayOf(bookId, spineIdx.toString())
        ).use { c ->
            if (c.moveToFirst()) return c.getString(0).takeIf(String::isNotEmpty)
        }
        return null
    }

    fun queryToc(bookId: String, filter: String = "", generatedPrefix: String = "Розділ "): List<TocEntry> {
        val out = ArrayList<TocEntry>(256)
        val displayTitle = "CASE WHEN t.title='' THEN ? || (t.spine_idx + 1) ELSE t.title END"
        val query = """
            SELECT $displayTitle, t.href, t.spine_idx, t.depth, t.fragment, s.href, t.title=''
            FROM toc t
            LEFT JOIN spine s ON s.book_id=t.book_id AND s.idx=t.spine_idx
            WHERE t.book_id=?
        """.trimIndent()
        val sql = if (filter.isBlank()) "$query ORDER BY t.ord ASC"
            else "$query AND ($displayTitle) LIKE ? ESCAPE '\\' ORDER BY t.ord ASC"
        val args = if (filter.isBlank()) arrayOf(generatedPrefix, bookId)
            else arrayOf(generatedPrefix, bookId, generatedPrefix, "%${escapeLike(filter.trim())}%")
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val fullHref = c.getString(1)
                val storedFragment = c.getString(4)
                val spineHref = c.getString(5)
                // Pre-v5 rows stored both pieces in href. Match the entire path before reading the suffix.
                val fragment = storedFragment ?: spineHref?.let { path ->
                    val prefix = "$path#"
                    fullHref.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeIf { it.isNotBlank() }
                }
                out.add(TocEntry(c.getString(0), fullHref, c.getInt(2), c.getInt(3), fragment = fragment, generatedTitle = c.getInt(6) != 0))
            }
        }
        return out
    }

    fun updateProgress(
        bookId: String,
        chapterIndex: Int,
        blockIndex: Int,
        addSeconds: Long = 0L,
        reachedEnd: Boolean = false,
        event: com.holos.reader.tts.ProgressEvent = com.holos.reader.tts.ProgressEvent.CONSUMED_READING,
        recordedAtMs: Long = System.currentTimeMillis(),
        modality: com.holos.reader.tts.ActivityModality? = null,
        addReadingSeconds: Long? = null,
        addListeningSeconds: Long? = null,
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var prevStatus = ReadingStatus.UNREAD
            var prevChap = 0
            var prevBlock = 0
            var found = false
            db.rawQuery(
                "SELECT status, last_chapter, last_block FROM books WHERE id=? LIMIT 1",
                arrayOf(bookId),
            ).use { c ->
                if (c.moveToFirst()) {
                    found = true
                    prevStatus = ReadingStatus.fromCode(c.getString(0))
                    prevChap = c.getInt(1)
                    prevBlock = c.getInt(2)
                }
            }
            if (!found) return

            val newStatus = when {
                prevStatus == ReadingStatus.FINISHED -> ReadingStatus.FINISHED
                reachedEnd -> ReadingStatus.FINISHED
                else -> ReadingStatus.READING
            }
            val hasExplicitSplit = addReadingSeconds != null || addListeningSeconds != null
            val safeReadSec: Long
            val safeListenSec: Long
            val safeAddSec: Long
            if (hasExplicitSplit) {
                safeReadSec = (addReadingSeconds ?: 0L).coerceAtLeast(0L)
                safeListenSec = (addListeningSeconds ?: 0L).coerceAtLeast(0L)
                safeAddSec = safeReadSec + safeListenSec
            } else {
                safeAddSec = addSeconds.coerceAtLeast(0L)
                val resolvedModality = modality ?: if (event == com.holos.reader.tts.ProgressEvent.AUDIO_CHAPTER_COMPLETE) {
                    com.holos.reader.tts.ActivityModality.LISTENING
                } else {
                    com.holos.reader.tts.ActivityModality.READING
                }
                safeReadSec = if (resolvedModality == com.holos.reader.tts.ActivityModality.READING) safeAddSec else 0L
                safeListenSec = if (resolvedModality == com.holos.reader.tts.ActivityModality.LISTENING) safeAddSec else 0L
            }
            val now = recordedAtMs
            db.execSQL(
                "UPDATE books SET last_chapter=?, last_block=?, status=?, reading_time_sec = reading_time_sec + ?, last_read_at=? WHERE id=?",
                arrayOf<Any>(chapterIndex, blockIndex, newStatus.code, safeAddSec, now, bookId),
            )
            val pagesDelta = com.holos.reader.tts.ReadingProgressPolicy.computePagesDelta(
                event = event,
                prevChapter = prevChap,
                prevBlock = prevBlock,
                newChapter = chapterIndex,
                newBlock = blockIndex,
            )
            if (safeAddSec > 0L || pagesDelta > 0L) {
                val dayKey = com.holos.reader.tts.LocalDayKeyResolver.dayKeyForInstant(now)
                upsertReadingActivity(db, dayKey, safeAddSec, pagesDelta)
                if (safeReadSec > 0L || safeListenSec > 0L) {
                    LibraryOrganizationStore.upsertModalityActivity(
                        db = db,
                        dayKey = dayKey,
                        addReadingSec = safeReadSec,
                        addListeningSec = safeListenSec,
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Records reading time and status without modifying `last_chapter`, `last_block`, or
     * [pendingPositions] (#600), so idle lifecycle checkpoints cannot overwrite a newer
     * foreground-synced reading position.
     */
    fun recordReadingTime(
        bookId: String,
        addSeconds: Long = 0L,
        reachedEnd: Boolean = false,
        markOpened: Boolean = false,
        recordedAtMs: Long = System.currentTimeMillis(),
        addReadingSeconds: Long? = null,
        addListeningSeconds: Long? = null,
    ) {
        val safeReadSec = (addReadingSeconds ?: addSeconds).coerceAtLeast(0L)
        val safeListenSec = (addListeningSeconds ?: 0L).coerceAtLeast(0L)
        val safeAddSec = if (addReadingSeconds != null || addListeningSeconds != null) {
            safeReadSec + safeListenSec
        } else {
            addSeconds.coerceAtLeast(0L)
        }
        if (safeAddSec == 0L && !reachedEnd && !markOpened) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            var prevStatus = ReadingStatus.UNREAD
            var found = false
            db.rawQuery("SELECT status FROM books WHERE id=? LIMIT 1", arrayOf(bookId)).use { c ->
                if (c.moveToFirst()) {
                    found = true
                    prevStatus = ReadingStatus.fromCode(c.getString(0))
                }
            }
            if (!found) return
            val newStatus = when {
                prevStatus == ReadingStatus.FINISHED -> ReadingStatus.FINISHED
                reachedEnd -> ReadingStatus.FINISHED
                markOpened || safeAddSec > 0L -> ReadingStatus.READING
                else -> prevStatus
            }
            db.execSQL(
                "UPDATE books SET status=?, reading_time_sec = reading_time_sec + ?, last_read_at = MAX(last_read_at, ?) WHERE id=?",
                arrayOf<Any>(newStatus.code, safeAddSec, recordedAtMs, bookId),
            )
            if (safeAddSec > 0L) {
                val dayKey = com.holos.reader.tts.LocalDayKeyResolver.dayKeyForInstant(recordedAtMs)
                upsertReadingActivity(db, dayKey, safeReadSec, safeListenSec)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Queues reading-time accounting without touching stored coordinates or [pendingPositions] (#600). */
    fun enqueueReadingTime(
        bookId: String,
        addSeconds: Long = 0L,
        reachedEnd: Boolean = false,
        markOpened: Boolean = false,
        addReadingSeconds: Long? = null,
        addListeningSeconds: Long? = null,
    ) {
        val safeReadSec = (addReadingSeconds ?: addSeconds).coerceAtLeast(0L)
        val safeListenSec = (addListeningSeconds ?: 0L).coerceAtLeast(0L)
        val safeAddSec = if (addReadingSeconds != null || addListeningSeconds != null) {
            safeReadSec + safeListenSec
        } else {
            addSeconds.coerceAtLeast(0L)
        }
        if (safeAddSec == 0L && !reachedEnd && !markOpened) return
        val now = System.currentTimeMillis()
        progressExecutor.execute {
            try {
                recordReadingTime(
                    bookId = bookId,
                    addSeconds = safeAddSec,
                    reachedEnd = reachedEnd,
                    markOpened = markOpened,
                    recordedAtMs = now,
                    addReadingSeconds = addReadingSeconds,
                    addListeningSeconds = addListeningSeconds,
                )
            } catch (error: android.database.sqlite.SQLiteException) {
                android.util.Log.w("BookDatabase", "Reading time write failed", error)
            }
        }
    }

    /** Queue progress in event order: navigation, consumption and completion have distinct accounting. */
    fun enqueueProgress(
        bookId: String,
        chapterIndex: Int,
        blockIndex: Int,
        addSeconds: Long = 0L,
        reachedEnd: Boolean = false,
        event: com.holos.reader.tts.ProgressEvent = com.holos.reader.tts.ProgressEvent.CONSUMED_READING,
        addReadingSeconds: Long? = null,
        addListeningSeconds: Long? = null,
    ) {
        synchronized(progressLock) {
            val position = PendingPosition(chapterIndex, blockIndex, System.currentTimeMillis())
            pendingPositions[bookId] = position
            progressExecutor.execute {
                try {
                    updateProgress(
                        bookId = bookId,
                        chapterIndex = chapterIndex,
                        blockIndex = blockIndex,
                        addSeconds = addSeconds,
                        reachedEnd = reachedEnd,
                        event = event,
                        recordedAtMs = position.recordedAtMs,
                        addReadingSeconds = addReadingSeconds,
                        addListeningSeconds = addListeningSeconds,
                    )
                } catch (error: android.database.sqlite.SQLiteException) {
                    android.util.Log.w("BookDatabase", "Progress write failed", error)
                } finally {
                    synchronized(progressLock) {
                        if (pendingPositions[bookId] === position) pendingPositions.remove(bookId)
                    }
                }
            }
        }
    }

    fun getBookForReader(bookId: String): BookRecord? {
        val pending = synchronized(progressLock) { pendingPositions[bookId] }
        val book = getBook(bookId) ?: return null
        return if (pending != null && pending.recordedAtMs >= book.lastReadAtMs) {
            book.copy(
                lastChapterIndex = pending.chapter,
                lastBlockIndex = pending.block,
                lastReadAtMs = pending.recordedAtMs,
            )
        } else book
    }

    fun updateStatus(bookIds: Collection<String>, status: ReadingStatus) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in bookIds) {
                db.update("books", ContentValues().apply { put("status", status.code) }, "id=?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateTags(bookIds: Collection<String>, tags: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in bookIds) {
                db.update("books", ContentValues().apply { put("tags", tags.trim()) }, "id=?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Transactionally unions normalized comma-separated [tagsToAdd] into each selected book's
     * existing tags without overwriting or clearing prior tags (#628). Empty, whitespace-only,
     * or comma-only inputs perform no writes and return 0.
     */
    fun addTags(bookIds: Collection<String>, tagsToAdd: String): Int {
        if (bookIds.isEmpty() || LibraryTagUtils.parseTags(tagsToAdd).isEmpty()) return 0
        val db = writableDatabase
        var updatedCount = 0
        db.beginTransaction()
        try {
            for (id in bookIds.distinct()) {
                val existing = db.rawQuery("SELECT tags FROM books WHERE id=? LIMIT 1", arrayOf(id)).use { c ->
                    if (c.moveToFirst()) c.getString(0).orEmpty() else null
                } ?: continue
                val merged = LibraryTagUtils.mergeAddedTags(existing, tagsToAdd) ?: continue
                if (merged != existing) {
                    db.update("books", ContentValues().apply { put("tags", merged) }, "id=?", arrayOf(id))
                    updatedCount++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return updatedCount
    }

    fun getReadingStats(): ReadingStats {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), " +
                "SUM(CASE WHEN status='READING' THEN 1 ELSE 0 END), " +
                "SUM(CASE WHEN status='FINISHED' THEN 1 ELSE 0 END), " +
                "COALESCE(SUM(reading_time_sec), 0), " +
                "COALESCE(SUM(CASE WHEN status='FINISHED' THEN chapter_count ELSE last_chapter END), 0) " +
                "FROM books",
            null
        ).use { c ->
            if (!c.moveToFirst()) return ReadingStats(0, 0, 0, 0L, 0)
            return ReadingStats(
                totalBooks = c.getInt(0),
                readingBooks = c.getInt(1),
                finishedBooks = c.getInt(2),
                totalReadingSec = c.getLong(3),
                totalChaptersRead = c.getInt(4),
            )
        }
    }

    fun getDailyActivity(): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        readableDatabase.rawQuery("SELECT day_key, seconds FROM reading_activity ORDER BY day_key ASC", null).use { c ->
            while (c.moveToNext()) {
                out[c.getString(0)] = c.getLong(1)
            }
        }
        return out
    }

    fun getDailyActivityRecords(): List<com.holos.reader.tts.DailyActivityRecord> {
        val db = readableDatabase
        val modalityMap = LibraryOrganizationStore.listModalityActivity(db)
        val out = ArrayList<com.holos.reader.tts.DailyActivityRecord>()
        db.rawQuery("SELECT day_key, seconds, pages FROM reading_activity ORDER BY day_key ASC", null).use { c ->
            while (c.moveToNext()) {
                val dayKey = c.getString(0)
                val totalSec = c.getLong(1)
                val pages = c.getLong(2)
                val mod = modalityMap[dayKey]
                val readSec = mod?.first ?: totalSec
                val listenSec = mod?.second ?: 0L
                val adjustedRead = if (readSec + listenSec < totalSec) totalSec - listenSec else readSec
                out.add(com.holos.reader.tts.DailyActivityRecord(dayKey, adjustedRead.coerceAtLeast(0L), listenSec.coerceAtLeast(0L), pages))
            }
        }
        return out
    }

    fun getTotalPagesRead(): Long {
        var activityPages = 0L
        readableDatabase.rawQuery("SELECT COALESCE(SUM(pages), 0) FROM reading_activity", null).use { c ->
            if (c.moveToFirst()) activityPages = c.getLong(0)
        }
        val chapters = getReadingStats().totalChaptersRead.toLong()
        return maxOf(activityPages, chapters)
    }

    fun findDuplicateBook(title: String, author: String, chapterCount: Int): BookRecord? {
        readableDatabase.rawQuery(
            "SELECT id FROM books WHERE LOWER(title)=LOWER(?) AND LOWER(author)=LOWER(?) AND chapter_count=? LIMIT 1",
            arrayOf(title.trim(), author.trim(), chapterCount.toString())
        ).use { c ->
            if (c.moveToFirst()) return getBook(c.getString(0))
        }
        return null
    }

    fun findBookmarkId(bookId: String, chapterIndex: Int, blockIndex: Int): Long? {
        if (chapterIndex < 0 || blockIndex < 0) return null
        val blk = blockIndex.toString()
        readableDatabase.rawQuery(
            BOOKMARK_LOOKUP_SQL,
            arrayOf(bookId, chapterIndex.toString(), blk, blk)
        ).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return null
    }

    fun deleteBookmark(bookmarkId: Long) {
        writableDatabase.delete("bookmarks", "id=?", arrayOf(bookmarkId.toString()))
    }

    enum class AudiobookBookmarkInsertResult { SAVED, ALREADY_EXISTS, FAILED }

    fun addAudiobookBookmark(
        bookId: String,
        locator: com.holos.reader.audiobook.AudiobookBookmarkLocator,
        excerpt: String,
        locatorJson: String,
    ): AudiobookBookmarkInsertResult {
        val db = writableDatabase
        val posSec = (locator.positionMs / 1000L).toInt().coerceAtLeast(0)
        return try {
            db.beginTransaction()
            try {
                db.rawQuery(
                    "SELECT chapter_idx, block_idx, locator_json FROM bookmarks WHERE book_id=?",
                    arrayOf(bookId),
                ).use { c ->
                    while (c.moveToNext()) {
                        val existingChapter = c.getInt(0)
                        val existingBlock = c.getInt(1)
                        val existingJson = c.getString(2)
                        val parsed = com.holos.reader.audiobook.AudiobookManifestJson.parseBookmarkLocator(existingJson)
                        val same = if (parsed != null) {
                            parsed.trackIndex == locator.trackIndex &&
                                if (parsed.trackLocalMs >= 0L && locator.trackLocalMs >= 0L) {
                                    parsed.trackLocalMs == locator.trackLocalMs
                                } else {
                                    parsed.positionMs == locator.positionMs
                                }
                        } else {
                            existingChapter == locator.chapterIndex && existingBlock == posSec
                        }
                        if (same) return AudiobookBookmarkInsertResult.ALREADY_EXISTS
                    }
                }
                val rowId = db.insert("bookmarks", null, ContentValues().apply {
                    put("book_id", bookId)
                    put("chapter_idx", locator.chapterIndex)
                    put("block_idx", posSec)
                    put("excerpt", PublicationLocatorResolver.safePrefix(excerpt, 120))
                    put("created_at", System.currentTimeMillis())
                    put("locator_json", locatorJson)
                })
                if (rowId < 0L) return AudiobookBookmarkInsertResult.FAILED
                db.setTransactionSuccessful()
                AudiobookBookmarkInsertResult.SAVED
            } finally {
                db.endTransaction()
            }
        } catch (_: Throwable) {
            AudiobookBookmarkInsertResult.FAILED
        }
    }

    fun addBookmark(
        bookId: String,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locatorJson: String? = null,
    ) {
        if (findBookmarkId(bookId, chapterIndex, blockIndex) != null) return
        writableDatabase.insert("bookmarks", null, ContentValues().apply {
            put("book_id", bookId)
            put("chapter_idx", chapterIndex)
            put("block_idx", blockIndex)
            put("excerpt", PublicationLocatorResolver.safePrefix(excerpt, 120))
            put("created_at", System.currentTimeMillis())
            if (locatorJson != null) put("locator_json", locatorJson)
        })
    }

    fun listBookmarks(bookId: String): List<BookmarkRecord> {
        val out = mutableListOf<BookmarkRecord>()
        readableDatabase.rawQuery(
            "SELECT id, book_id, chapter_idx, block_idx, excerpt, created_at, locator_json FROM bookmarks WHERE book_id=? ORDER BY created_at DESC",
            arrayOf(bookId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BookmarkRecord(c.getLong(0), c.getString(1), c.getInt(2), c.getInt(3), c.getString(4), c.getLong(5), c.getString(6)))
            }
        }
        return out
    }

    fun deleteBooks(bookIds: Collection<String>) = synchronized(importIndexLock) {
        val records = bookIds.mapNotNull { getBook(it) }
        val db = writableDatabase
        val deletedIds = (records.map { it.id } + bookIds).distinct()
        com.holos.reader.remote.RemoteSaveService.withBooksDeleted(deletedIds) { markDeleted ->
            BookSearchIndex.withBooksInvalidated(bookIds) {
                db.beginTransaction()
                try {
                    for (id in bookIds) {
                        db.delete("bookmarks", "book_id=?", arrayOf(id))
                        BookSearchIndex.clearBookRows(db, id)
                        AnnotationStore.clearForBook(db, id)
                        LibraryOrganizationStore.clearForBook(db, id)
                        com.holos.reader.dictionary.VocabularyStore.clearForBook(db, id)
                        com.holos.reader.glossary.GlossaryStore.clearForBook(db, id)
                        SyncLocalStore.resolveBookConflicts(db, id)
                        db.delete("toc", "book_id=?", arrayOf(id))
                        db.delete("spine", "book_id=?", arrayOf(id))
                        db.delete("books", "id=?", arrayOf(id))
                    }
                    SyncLocalStore.markBooksRemovedForSync(db, records.mapNotNull { it.contentSha256 })
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            // DB deletion committed: cancel/suppress matching Save Audio and delete offline files
            // while still holding the per-book publish/delete lock (#803).
            markDeleted()
            val offlineDir = File(appCtx.filesDir, "offline_chapters")
            for (rec in records) {
                getBookFile(rec).delete()
                getCoverFile(rec)?.delete()
                offlineDir.listFiles { f -> f.name.startsWith("${rec.id}_") }?.forEach { it.delete() }
                com.holos.reader.tts.MediaOverlayPlaybackController.clearBookCache(appCtx, rec.id)
            }
            for (id in bookIds) {
                com.holos.reader.tts.MediaOverlayPlaybackController.clearBookCache(appCtx, id)
            }
        }
        if (bookIds.isNotEmpty() && appCtx.getDatabasePath("reader_feeds.db").exists()) {
            runCatching {
                com.holos.reader.web.FeedStore(appCtx).use { store ->
                    store.clearSavedBindingsForBooks(bookIds)
                }
            }
        }
    }

    /**
     * Returns IDs of books that currently exist in the library database and have a live EPUB file
     * on disk, used to reconcile orphaned serial feed bindings (#644).
     */
    fun getInstalledBookIds(): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT id, file_name FROM books", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val fileName = c.getString(1)
                if (File(booksDir, fileName).isFile) out.add(id)
            }
        }
        return out
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private data class PendingPosition(val chapter: Int, val block: Int, val recordedAtMs: Long)

    fun addAnnotation(ann: BookAnnotation): Long = AnnotationStore.insert(writableDatabase, ann)
    fun getAnnotation(id: Long): BookAnnotation? = AnnotationStore.getById(readableDatabase, id)
    fun updateAnnotation(id: Long, colorHex: String, noteText: String) = AnnotationStore.update(writableDatabase, id, colorHex, noteText)
    fun deleteAnnotation(id: Long) = AnnotationStore.delete(writableDatabase, id)
    fun listAnnotations(bookId: String): List<BookAnnotation> = AnnotationStore.listForBook(readableDatabase, bookId)
    fun listChapterAnnotations(bookId: String, spineIndex: Int): List<BookAnnotation> = AnnotationStore.listForChapter(readableDatabase, bookId, spineIndex)

    // --- Offline Vocabulary (#194) ---

    fun saveVocabularyEntry(entry: com.holos.reader.dictionary.VocabularyEntry): Long =
        com.holos.reader.dictionary.VocabularyStore.saveOrUpdate(writableDatabase, entry)

    fun listVocabularyForBook(bookId: String): List<com.holos.reader.dictionary.VocabularyEntry> =
        com.holos.reader.dictionary.VocabularyStore.listForBook(readableDatabase, bookId)

    fun listAllVocabulary(): List<com.holos.reader.dictionary.VocabularyEntry> =
        com.holos.reader.dictionary.VocabularyStore.listAll(readableDatabase)

    fun markVocabularyReviewed(id: Long, mastered: Boolean? = null) =
        com.holos.reader.dictionary.VocabularyStore.markReviewed(writableDatabase, id, mastered)

    fun deleteVocabularyEntry(id: Long) =
        com.holos.reader.dictionary.VocabularyStore.delete(writableDatabase, id)

    // --- Spoiler-Aware Per-Edition Glossary (#198) ---

    fun addGlossaryEntry(entry: com.holos.reader.glossary.GlossaryEntry): Long =
        com.holos.reader.glossary.GlossaryStore.insertEntry(writableDatabase, entry)

    fun updateGlossaryAliases(entryId: Long, aliases: List<String>) =
        com.holos.reader.glossary.GlossaryStore.updateAliases(writableDatabase, entryId, aliases)

    fun addGlossaryFact(fact: com.holos.reader.glossary.GlossaryFact): Long =
        com.holos.reader.glossary.GlossaryStore.insertFact(writableDatabase, fact)

    fun deleteGlossaryEntry(entryId: Long) =
        com.holos.reader.glossary.GlossaryStore.deleteEntry(writableDatabase, entryId)

    fun listGlossaryEntries(bookId: String, editionKey: String): List<com.holos.reader.glossary.GlossaryEntry> =
        com.holos.reader.glossary.GlossaryStore.listEntriesForEdition(readableDatabase, bookId, editionKey)

    fun listGlossaryFacts(bookId: String, editionKey: String): Map<Long, List<com.holos.reader.glossary.GlossaryFact>> =
        com.holos.reader.glossary.GlossaryStore.listFactsForEdition(readableDatabase, bookId, editionKey)

    fun addGlossaryEntryAtomic(
        entry: com.holos.reader.glossary.GlossaryEntry,
        initialFact: com.holos.reader.glossary.GlossaryFact? = null,
        aliasEvidences: List<com.holos.reader.glossary.GlossaryAliasEvidence> = emptyList(),
        metadataEvidences: List<com.holos.reader.glossary.GlossaryMetadataEvidence> = emptyList(),
    ): Long = com.holos.reader.glossary.GlossaryStore.insertEntryAtomic(
        writableDatabase, entry, initialFact, aliasEvidences, metadataEvidences,
    )

    fun linkGlossaryAliasEvidence(evidence: com.holos.reader.glossary.GlossaryAliasEvidence): Long =
        com.holos.reader.glossary.GlossaryStore.linkAliasEvidence(writableDatabase, evidence)

    fun deleteGlossaryAliasEvidence(evidenceId: Long): Int =
        com.holos.reader.glossary.GlossaryStore.deleteAliasEvidence(writableDatabase, evidenceId)

    fun listGlossaryAliasEvidence(
        bookId: String,
        editionKey: String,
    ): Map<Long, List<com.holos.reader.glossary.GlossaryAliasEvidence>> =
        com.holos.reader.glossary.GlossaryStore.listAliasEvidenceForEdition(readableDatabase, bookId, editionKey)

    fun addGlossaryMetadataEvidence(evidence: com.holos.reader.glossary.GlossaryMetadataEvidence): Long =
        com.holos.reader.glossary.GlossaryStore.insertMetadataEvidence(writableDatabase, evidence)

    fun listGlossaryMetadataEvidence(
        bookId: String,
        editionKey: String,
    ): Map<Long, List<com.holos.reader.glossary.GlossaryMetadataEvidence>> =
        com.holos.reader.glossary.GlossaryStore.listMetadataEvidenceForEdition(readableDatabase, bookId, editionKey)

    fun isXRayChapterIndexed(bookId: String, editionKey: String, parserVersion: Int, spineIndex: Int): Boolean =
        com.holos.reader.glossary.GlossaryStore.isChapterIndexed(readableDatabase, bookId, editionKey, parserVersion, spineIndex)

    fun indexXRayChapter(
        bookId: String,
        editionKey: String,
        parserVersion: Int,
        spineIndex: Int,
        blocks: List<com.holos.reader.glossary.XRayBlockText>,
        spineHref: String = "",
        hrefOccurrence: Int = 0,
        contentSha256: String? = null,
        isCancelled: () -> Boolean = { false },
    ): Boolean = com.holos.reader.glossary.GlossaryStore.indexChapterMentions(
        writableDatabase, bookId, editionKey, parserVersion, spineIndex, blocks, spineHref, hrefOccurrence, contentSha256, isCancelled,
    )

    fun listXRayMentionsUpToSpine(
        bookId: String,
        editionKey: String,
        parserVersion: Int,
        maxSpineIndex: Int,
    ): List<com.holos.reader.glossary.XRayMention> =
        com.holos.reader.glossary.GlossaryStore.listMentionsUpToSpine(readableDatabase, bookId, editionKey, parserVersion, maxSpineIndex)

    fun invalidateXRayCache(bookId: String, editionKey: String? = null) =
        com.holos.reader.glossary.GlossaryStore.invalidateDerivedIndex(writableDatabase, bookId, editionKey)

    // --- Collections, Series, User Metadata & Saved Views (#191) ---

    fun createCollection(name: String): LibraryCollection =
        LibraryOrganizationStore.createCollection(writableDatabase, name)

    fun renameCollection(collectionId: String, newName: String): Boolean =
        LibraryOrganizationStore.renameCollection(writableDatabase, collectionId, newName)

    fun deleteCollection(collectionId: String): Boolean =
        LibraryOrganizationStore.deleteCollection(writableDatabase, collectionId)

    fun listCollections(): List<LibraryCollection> =
        LibraryOrganizationStore.listCollections(readableDatabase)

    fun getCollection(collectionId: String): LibraryCollection? =
        LibraryOrganizationStore.getCollection(readableDatabase, collectionId)

    fun getCollectionBookCounts(): Map<String, Int> =
        LibraryOrganizationStore.getCollectionBookCounts(readableDatabase)

    fun addBooksToCollection(collectionId: String, bookIds: Collection<String>) =
        LibraryOrganizationStore.addBooksToCollection(writableDatabase, collectionId, bookIds)

    fun removeBooksFromCollection(collectionId: String, bookIds: Collection<String>) =
        LibraryOrganizationStore.removeBooksFromCollection(writableDatabase, collectionId, bookIds)

    fun setBookCollections(bookId: String, collectionIds: Collection<String>) =
        LibraryOrganizationStore.setBookCollections(writableDatabase, bookId, collectionIds)

    fun listCollectionIdsForBook(bookId: String): List<String> =
        LibraryOrganizationStore.listCollectionIdsForBook(readableDatabase, bookId)

    fun getUserMetadata(bookId: String): BookUserMetadata? =
        LibraryOrganizationStore.getUserMetadata(readableDatabase, bookId)

    fun updateBookUserMetadata(
        bookId: String,
        titleOverride: String?,
        authorOverride: String?,
        descriptionOverride: String?,
        seriesName: String?,
        seriesIndex: Double?,
        seriesIndexCleared: Boolean = false,
    ) = LibraryOrganizationStore.updateUserEdits(
        db = writableDatabase,
        bookId = bookId,
        titleOverride = titleOverride,
        authorOverride = authorOverride,
        descriptionOverride = descriptionOverride,
        seriesName = seriesName,
        seriesIndex = seriesIndex,
        seriesIndexCleared = seriesIndexCleared,
    )

    fun updateBulkSeries(bookIds: Collection<String>, seriesName: String?, clearSeriesIndex: Boolean = false) =
        LibraryOrganizationStore.updateBulkSeries(writableDatabase, bookIds, seriesName, clearSeriesIndex)

    fun clearBookUserMetadata(bookId: String) =
        LibraryOrganizationStore.clearUserEdits(writableDatabase, bookId)

    fun listDistinctSeries(): List<String> =
        listBooks().mapNotNull { it.seriesName?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedWith(UkrainianCollation)

    fun saveLibraryView(view: SavedLibraryView): SavedLibraryView =
        LibraryOrganizationStore.saveView(writableDatabase, view)

    fun deleteSavedView(viewId: String): Boolean =
        LibraryOrganizationStore.deleteSavedView(writableDatabase, viewId)

    fun listSavedViews(): List<SavedLibraryView> =
        LibraryOrganizationStore.listSavedViews(readableDatabase)

    companion object {
        private val progressExecutor = Executors.newSingleThreadExecutor { work ->
            Thread(work, "HolosProgress").apply { isDaemon = true }
        }
        private val progressLock = Any()
        private val pendingPositions = HashMap<String, PendingPosition>()
        private val RE_BLANK_LINES = Regex("\r?\n+")
        private const val DB_NAME = "holos_reader.db"
        private const val DB_VERSION = 19
        private const val MAX_IMPORT_BYTES = 512L * 1024L * 1024L
        const val CURRENT_PARSER_VERSION = 4
        private val importIndexLock = Any()
        internal const val BOOKMARK_NEARBY_BLOCK_DISTANCE = 3
        internal const val BOOKMARK_LOOKUP_SQL =
            "SELECT id FROM bookmarks WHERE book_id=? AND chapter_idx=? AND block_idx >= 0 AND ABS(block_idx - ?) <= 3 ORDER BY ABS(block_idx - ?) ASC, created_at DESC, id DESC LIMIT 1"

        internal fun selectBookmarkIdForBlock(
            bookmarks: List<BookmarkRecord>,
            bookId: String,
            chapterIndex: Int,
            blockIndex: Int,
        ): Long? {
            if (chapterIndex < 0 || blockIndex < 0) return null
            return bookmarks.asSequence()
                .filter {
                    it.bookId == bookId &&
                        it.chapterIndex == chapterIndex &&
                        it.blockIndex >= 0 &&
                        kotlin.math.abs(it.blockIndex - blockIndex) <= BOOKMARK_NEARBY_BLOCK_DISTANCE
                }
                .sortedWith(
                    compareBy<BookmarkRecord> { kotlin.math.abs(it.blockIndex - blockIndex) }
                        .thenByDescending { it.createdAtMs }
                        .thenByDescending { it.id }
                )
                .firstOrNull()
                ?.id
        }

        private fun xmlText(value: String): String = buildString {
            value.codePoints().forEachOrdered { code ->
                when (code) {
                    '&'.code -> append("&amp;")
                    '<'.code -> append("&lt;")
                    '>'.code -> append("&gt;")
                    9, 10, 13, in 0x20..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> appendCodePoint(code)
                }
            }
        }

        fun buildSingleChapterEpub(outFile: File, title: String, bodyText: String) {
            val paragraphs = bodyText.split(RE_BLANK_LINES).map(String::trim).filter(String::isNotEmpty)
                .joinToString("\n") { "<p>${xmlText(it)}</p>" }
            writeSingleChapterEpub(outFile, title, paragraphs, "Локальний текст", "uk")
        }

        private fun writeSingleChapterEpub(
            outFile: File,
            title: String,
            markup: String,
            creator: String,
            language: String,
            source: String? = null,
        ) {
            val escapedTitle = xmlText(title)
            val sourceMetadata = source?.let { "<dc:source>${xmlText(it)}</dc:source>" }.orEmpty()
            val chHtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>$escapedTitle</title></head>
<body><h1>$escapedTitle</h1>$markup</body></html>"""
            val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:${UUID.randomUUID()}</dc:identifier>
    <dc:title>$escapedTitle</dc:title>
    <dc:creator>${xmlText(creator)}</dc:creator>
    <dc:language>${xmlText(language)}</dc:language>
    $sourceMetadata
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="ch1"/></spine>
</package>"""
            val nav = """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">$escapedTitle</a></li></ol></nav></body></html>"""

            ZipOutputStream(FileOutputStream(outFile)).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                }
                zos.putNextEntry(mimeEntry)
                zos.write(mimeBytes)
                zos.closeEntry()
                put("META-INF/container.xml", """<container version="1.0"><rootfiles><rootfile full-path="OEBPS/package.opf"/></rootfiles></container>""")
                put("OEBPS/package.opf", opf)
                put("OEBPS/nav.xhtml", nav)
                put("OEBPS/ch1.xhtml", chHtml)
            }
        }
    }
}
