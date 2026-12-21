package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.holos.reader.audiobook.AudiobookPlaybackState
import com.holos.reader.audiobook.LocalAudiobookStateStore
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.tts.ReaderPreferences
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Android SQLite + SharedPreferences backing store for [PortableLibraryBackup].
 *
 * Guarantees transactional restore:
 * - All database mutations execute inside a single `SQLiteDatabase.beginTransaction()` block.
 * - Any included EPUB publications are staged and moved to new, immutable filenames before
 *   the SQLite commit. A rollback removes those files without touching the prior library;
 *   superseded files are removed only after commit.
 * - Only allowlisted non-sensitive preferences from [ReaderPreferences] are exported/imported;
 *   `reader_server.xml` (tokens/URLs) and `custom_voices/` are never read or touched.
 */
internal interface RestoreFaultHook {
    fun beforeStagePublication(index: Int, bookId: String) {}
    fun afterStagePublication(index: Int, bookId: String, stagedFile: File) {}
    fun beforeSqliteCommit() {}
    fun afterSqliteCommitBeforePostCommit() {}
    fun afterPostCommitPublication(index: Int, bookId: String, targetFile: File) {}
    fun beforeApplyPreferences() {}

    companion object {
        val NONE = object : RestoreFaultHook {}
    }
}

class SqliteLibraryBackupStore internal constructor(
    private val bookDb: BookDatabase,
    private val prefs: ReaderPreferences,
    private val faultHook: RestoreFaultHook = RestoreFaultHook.NONE,
) : LibraryBackupStore {

    constructor(bookDb: BookDatabase, prefs: ReaderPreferences) : this(bookDb, prefs, RestoreFaultHook.NONE)

    private var prefsCommittedByLastTransaction = false

    override fun snapshotBooks(): List<BackupBookEntry> {
        val books = bookDb.listBooks(searchQuery = "", sortBy = "RECENT", statusFilter = "ALL")
        val audiobookStore = runCatching { LocalAudiobookStateStore(bookDb.applicationContext()) }.getOrNull()
        return books.map { b ->
            val abCp = audiobookStore?.load(b.id)?.let { st ->
                BackupAudiobookCheckpoint(
                    globalPositionMs = st.globalPositionMs,
                    chapterIndex = st.chapterIndex,
                    trackIndex = st.trackIndex,
                    trackLocalMs = st.trackLocalMs,
                    playbackSpeed = st.playbackSpeed,
                    updatedAtMs = st.updatedAtMs,
                    completed = st.completed,
                )
            }
            BackupBookEntry(
                id = b.id,
                contentSha256 = b.contentSha256,
                title = b.importedTitle,
                author = b.importedAuthor,
                description = b.importedDescription,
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
                sourceSha256 = b.sourceSha256,
                sourceCharset = b.sourceCharset?.let { TxtImporter.resolveCanonicalCharset(it) ?: it },
                audiobookCheckpoint = abCp,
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
        return buildList {
            bookDb.readableDatabase.rawQuery(
                "SELECT ${AnnotationStore.COLUMNS}, sync_owner_scope, sync_id, sync_owner_proven FROM annotations " +
                    "ORDER BY book_id, spine_idx, block_idx, start_offset, created_at",
                null,
            ).use { c ->
                val scope = c.getColumnIndexOrThrow("sync_owner_scope")
                val syncId = c.getColumnIndexOrThrow("sync_id")
                val proof = c.getColumnIndexOrThrow("sync_owner_proven")
                while (c.moveToNext()) {
                    val ann = AnnotationStore.readRow(c)
                    add(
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
                            syncIdentity = if (c.getInt(proof) == 1) {
                                BackupAnnotationSyncIdentity.of(c.getString(scope), c.getString(syncId))
                            } else null,
                        ),
                    )
                }
            }
        }
    }

    override fun snapshotReadingActivity(): List<BackupActivityEntry> {
        val db = bookDb.readableDatabase
        val totals = LinkedHashMap<String, Pair<Long, Long>>()
        db.rawQuery(
            "SELECT day_key, seconds, pages FROM reading_activity ORDER BY day_key ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                totals[c.getString(0)] = c.getLong(1).coerceAtLeast(0L) to c.getLong(2).coerceAtLeast(0L)
            }
        }
        val modality = LibraryOrganizationStore.listModalityActivity(db)
        val allDays = (totals.keys + modality.keys).sorted()
        return allDays.map { dayKey ->
            val (totalSec, pages) = totals[dayKey] ?: (0L to 0L)
            val mod = modality[dayKey]
            if (mod != null) {
                val listenSec = mod.second.coerceAtLeast(0L)
                val readSec = maxOf(mod.first.coerceAtLeast(0L), (totalSec - listenSec).coerceAtLeast(0L))
                BackupActivityEntry(
                    dayKey = dayKey,
                    seconds = readSec + listenSec,
                    pages = pages,
                    readingSeconds = readSec,
                    listeningSeconds = listenSec,
                )
            } else {
                BackupActivityEntry(
                    dayKey = dayKey,
                    seconds = totalSec,
                    pages = pages,
                    readingSeconds = totalSec,
                    listeningSeconds = 0L,
                )
            }
        }
    }

    override fun snapshotSafePreferences(): Map<String, Any> = prefs.exportSafePreferences()

    override fun snapshotCollections(): List<LibraryCollection> =
        LibraryOrganizationStore.listCollections(bookDb.readableDatabase)

    override fun snapshotBookCollections(): List<BackupBookCollectionEntry> {
        val booksById = bookDb.listBooks().associateBy { it.id }
        return LibraryOrganizationStore.listAllBookCollectionRows(bookDb.readableDatabase).map { (cid, bid, addedAt) ->
            BackupBookCollectionEntry(
                collectionId = cid,
                bookId = bid,
                bookContentSha256 = booksById[bid]?.contentSha256,
                addedAtMs = addedAt,
            )
        }
    }

    override fun snapshotUserMetadata(): List<BackupUserMetadataEntry> {
        val booksById = bookDb.listBooks().associateBy { it.id }
        return LibraryOrganizationStore.loadAllUserMetadata(bookDb.readableDatabase).values.map { meta ->
            BackupUserMetadataEntry(
                bookId = meta.bookId,
                bookContentSha256 = booksById[meta.bookId]?.contentSha256,
                titleOverride = meta.titleOverride,
                authorOverride = meta.authorOverride,
                descriptionOverride = meta.descriptionOverride,
                seriesName = meta.seriesName,
                seriesIndex = meta.seriesIndex,
                seriesIndexCleared = meta.seriesIndexCleared,
                importedSeriesName = meta.importedSeriesName,
                importedSeriesIndex = meta.importedSeriesIndex,
                updatedAtMs = meta.updatedAtMs,
            )
        }
    }

    override fun snapshotSavedViews(): List<SavedLibraryView> =
        LibraryOrganizationStore.listSavedViews(bookDb.readableDatabase)

    override fun readPublicationBytes(bookId: String): ByteArray? {
        val rec = bookDb.getBook(bookId) ?: return null
        val file = bookDb.getBookFile(rec)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        return file.readBytes()
    }

    override fun openPublicationStream(bookId: String): java.io.InputStream? {
        val rec = bookDb.getBook(bookId) ?: return null
        val file = bookDb.getBookFile(rec)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        return file.inputStream()
    }

    override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
        val db = bookDb.writableDatabase
        val booksDir = bookDb.booksDirectory()
        booksDir.mkdirs()
        prefsCommittedByLastTransaction = false
        recoverPendingRestore(db, booksDir, prefs)

        val genId = UUID.randomUUID().toString().replace("-", "").take(12)
        val stageFiles = ArrayList<File>()
        val createdGenFiles = ArrayList<File>()
        val allocatedNames = HashSet<String>()
        val pendingCoverRepairs = ArrayList<Triple<String, File, ParsedEpubMeta?>>()
        var pendingAudiobookCheckpoints: Pair<Map<String, BackupAudiobookCheckpoint>, Boolean>? = null
        var preTxnBookIds: Set<String> = emptySet()
        var markedSuccessful = false

        db.beginTransaction()
        try {
            ensureStateTable(db)
            val preTxnFileNames = queryReferencedFileNames(db)
            preTxnBookIds = queryAllBookIds(db)
            val txn = SqliteTxn(db, booksDir, genId, stageFiles, createdGenFiles, allocatedNames, pendingCoverRepairs, faultHook)
            block(txn)
            pendingAudiobookCheckpoints = txn.pendingAudiobookCheckpoints

            val postTxnFileNames = queryReferencedFileNames(db)
            val superseded = (preTxnFileNames - postTxnFileNames).sorted()
            val pendingPrefsJson = txn.pendingPrefsJson
            if (superseded.isNotEmpty() || pendingPrefsJson != null) {
                val supersededJson = JSONArray().apply { superseded.forEach { put(it) } }.toString()
                db.insertWithOnConflict(
                    STATE_TABLE, null,
                    ContentValues().apply {
                        put("id", 1)
                        put("generation_id", genId)
                        if (pendingPrefsJson != null) put("pending_prefs_json", pendingPrefsJson) else putNull("pending_prefs_json")
                        put("superseded_files_json", supersededJson)
                        put("updated_at", System.currentTimeMillis())
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            if (createdGenFiles.isNotEmpty()) syncPublicationDirectory(booksDir)
            faultHook.beforeSqliteCommit()
            db.setTransactionSuccessful()
            markedSuccessful = true
        } finally {
            var committed = false
            try {
                db.endTransaction()
                committed = markedSuccessful
            } finally {
                if (!committed) {
                    for (f in stageFiles) runCatching { f.delete() }
                    for (f in createdGenFiles) runCatching { f.delete() }
                }
            }
        }
        faultHook.afterSqliteCommitBeforePostCommit()
        prefsCommittedByLastTransaction = finalizeCommittedRestore(db, booksDir, prefs, faultHook)
        // R880: Idempotently extract embedded covers after commit for verified restored publications.
        for ((bookId, dest, meta) in pendingCoverRepairs) {
            runCatching {
                val current = bookDb.getBook(bookId)
                if (current != null && current.fileName == dest.name && dest.exists()) {
                    bookDb.restoreMissingCover(current, dest, meta)
                }
            }
        }
        // R877: Apply staged audiobook checkpoints only after SQLite commit.
        pendingAudiobookCheckpoints?.let { (checkpoints, replaceMode) ->
            runCatching {
                val abStore = LocalAudiobookStateStore(bookDb.applicationContext())
                if (replaceMode) {
                    val allIds = preTxnBookIds + queryAllBookIds(db)
                    for (id in allIds) {
                        if (id !in checkpoints) abStore.clear(id)
                    }
                }
                for ((bookId, cp) in checkpoints) {
                    val existing = if (replaceMode) null else abStore.load(bookId)
                    if (existing == null || cp.updatedAtMs > existing.updatedAtMs) {
                        abStore.save(
                            AudiobookPlaybackState(
                                bookId = bookId,
                                globalPositionMs = cp.globalPositionMs,
                                chapterIndex = cp.chapterIndex,
                                trackIndex = cp.trackIndex,
                                playbackSpeed = cp.playbackSpeed,
                                updatedAtMs = cp.updatedAtMs,
                                trackLocalMs = cp.trackLocalMs,
                                completed = cp.completed,
                            ),
                            syncCommit = true,
                        )
                    }
                }
            }
        }
    }

    override fun applySafePreferences(prefs: Map<String, Any>) {
        if (prefsCommittedByLastTransaction) {
            prefsCommittedByLastTransaction = false
            return
        }
        faultHook.beforeApplyPreferences()
        this.prefs.applySafePreferences(prefs, synchronous = true)
    }

    private class SqliteTxn(
        private val db: SQLiteDatabase,
        private val booksDir: File,
        private val genId: String,
        private val stageFiles: MutableList<File>,
        private val createdGenFiles: MutableList<File>,
        private val allocatedNames: MutableSet<String>,
        private val pendingCoverRepairs: MutableList<Triple<String, File, ParsedEpubMeta?>>,
        private val faultHook: RestoreFaultHook,
    ) : LibraryBackupTxn {

        var pendingPrefsJson: String? = null
        var pendingAudiobookCheckpoints: Pair<Map<String, BackupAudiobookCheckpoint>, Boolean>? = null
            private set

        override fun clearAllData() {
            db.delete("annotations", null, null)
            db.delete("bookmarks", null, null)
            db.delete("toc", null, null)
            db.delete("spine", null, null)
            db.delete("reading_activity", null, null)
            LibraryOrganizationStore.clearAll(db)
            db.delete("books", null, null)
            runCatching { db.delete("book_search_fts", null, null) }
            runCatching { db.delete("book_search_blocks", null, null) }
            runCatching { db.delete("book_search_meta", null, null) }
        }

        override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? {
            if (!contentSha256.isNullOrBlank()) {
                queryBook("SELECT id, content_sha256, title, author, description, language, file_name, chapter_count, last_chapter, last_block, status, tags, reading_time_sec, added_at, last_read_at, source_sha256, source_charset FROM books WHERE LOWER(content_sha256)=LOWER(?) LIMIT 1", arrayOf(contentSha256))?.let { return it }
            }
            return queryBook("SELECT id, content_sha256, title, author, description, language, file_name, chapter_count, last_chapter, last_block, status, tags, reading_time_sec, added_at, last_read_at, source_sha256, source_charset FROM books WHERE id=? LIMIT 1", arrayOf(id))
        }

        override fun insertBook(entry: BackupBookEntry) {
            db.insertWithOnConflict("books", null, bookValues(entry), SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("spine", "book_id=?", arrayOf(entry.id))
            entry.spineHrefs.forEachIndexed { idx, href ->
                db.insertOrThrow("spine", null, ContentValues().apply {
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
                if (!entry.sourceSha256.isNullOrBlank()) put("source_sha256", entry.sourceSha256)
                entry.sourceCharset?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    put("source_charset", TxtImporter.resolveCanonicalCharset(raw) ?: raw)
                }
            }, "id=?", arrayOf(entry.id))
        }

        override fun hasPublicationFile(bookId: String): Boolean {
            val fileName = db.rawQuery("SELECT file_name FROM books WHERE id=? LIMIT 1", arrayOf(bookId)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: return false
            val f = File(booksDir, fileName)
            return f.exists() && f.isFile && f.length() > 0L
        }

        override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {
            val expectedSha = PortableLibraryBackup.sha256Hex(epubBytes)
            installPublicationStream(bookId, fileName, epubBytes.size.toLong(), expectedSha) {
                epubBytes.inputStream()
            }
        }

        override fun installPublicationStream(
            bookId: String,
            fileName: String,
            expectedSizeBytes: Long,
            expectedSha256: String,
            openStream: () -> java.io.InputStream,
        ) {
            val idx = createdGenFiles.size
            faultHook.beforeStagePublication(idx, bookId)
            val immutableName = allocateImmutableFileName(booksDir, genId, bookId, fileName, allocatedNames)
            val tmp = File(booksDir, "$STAGE_PREFIX$genId-$idx$STAGE_SUFFIX")
            stageFiles.add(tmp)

            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            val streamSha = openStream().use { input ->
                FileOutputStream(tmp).use { fos ->
                    var writtenBytes = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        writtenBytes += n
                        if (writtenBytes > expectedSizeBytes) {
                            throw IOException("Publication stream exceeded expected size for $bookId")
                        }
                        fos.write(buf, 0, n)
                        md.update(buf, 0, n)
                    }
                    val sha = PortableLibraryBackup.digestToHex(md.digest())
                    if (writtenBytes != expectedSizeBytes || !sha.equals(expectedSha256, ignoreCase = true)) {
                        throw IOException("Publication stream verification failed for $bookId")
                    }
                    fos.fd.sync()
                    sha
                }
            }
            if (tmp.length() != expectedSizeBytes || sha256File(tmp, md, buf) != streamSha) {
                throw IOException("Staged publication verification failed for $bookId")
            }
            val dest = File(booksDir, immutableName)
            if (!tmp.renameTo(dest)) {
                throw IOException("Failed to publish staged publication $immutableName")
            }
            createdGenFiles.add(dest)
            faultHook.afterStagePublication(idx, bookId, dest)

            val existingContentSha = db.rawQuery(
                "SELECT content_sha256 FROM books WHERE id=?",
                arrayOf(bookId),
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }

            db.update("books", ContentValues().apply {
                put("file_name", immutableName)
                put("content_sha256", resolveInstalledContentSha256(existingContentSha, streamSha))
            }, "id=?", arrayOf(bookId))

            // Keep the archived spine if the EPUB package cannot be parsed. Database
            // writes are outside that fallback so storage errors abort the restore.
            val meta = runCatching { EpubStreamingParser.parsePackage(dest) }.getOrNull()
            if (meta != null && meta.spine.isNotEmpty()) {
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
                db.update("books", ContentValues().apply {
                    put("chapter_count", meta.spine.size)
                }, "id=?", arrayOf(bookId))
            }
            pendingCoverRepairs.add(Triple(bookId, dest, meta))
        }

        override fun stageSafePreferences(prefs: Map<String, Any>) {
            val safe = PortableLibraryBackup.filterSafePreferences(prefs)
            if (safe.isNotEmpty()) {
                pendingPrefsJson = PortableLibraryBackup.serializeSafePreferencesJson(safe)
            }
        }

        override fun stageAudiobookCheckpoints(checkpoints: Map<String, BackupAudiobookCheckpoint>, replaceMode: Boolean) {
            pendingAudiobookCheckpoints = LinkedHashMap(checkpoints) to replaceMode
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
            db.insertOrThrow("bookmarks", null, ContentValues().apply {
                put("book_id", bookId)
                put("chapter_idx", entry.chapterIndex)
                put("block_idx", entry.blockIndex)
                put("excerpt", PublicationLocatorResolver.safePrefix(entry.excerpt, 120))
                put("created_at", entry.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                if (entry.locatorJson != null) put("locator_json", entry.locatorJson)
            })
        }

        override fun listUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation> = buildList {
            db.rawQuery(
                "SELECT ${AnnotationStore.COLUMNS} FROM annotations WHERE book_id = ? AND sync_owner_scope IS NULL",
                arrayOf(bookId),
            ).use { c -> while (c.moveToNext()) add(AnnotationStore.readRow(c)) }
        }

        override fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation? =
            db.rawQuery(
                "SELECT ${AnnotationStore.COLUMNS} FROM annotations WHERE sync_owner_scope = ? AND sync_id = ?",
                arrayOf(identity.ownerScope, identity.syncId),
            ).use { c -> if (c.moveToFirst()) AnnotationStore.readRow(c) else null }

        override fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity): Boolean =
            SyncLocalStore.getScopedEntityRevision(
                db, SyncEntityType.ANNOTATION, identity.syncId, identity.ownerScope, deletedOnly = true,
            ) > 0L

        override fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?) {
            val values = AnnotationStore.valuesFor(ann)
            if (syncIdentity != null) {
                // The archive supplies a reconciliation key, not a server acknowledgment.
                values.put("sync_owner_scope", syncIdentity.ownerScope)
                values.put("sync_id", syncIdentity.syncId)
            }
            db.insertOrThrow("annotations", null, values)
        }

        override fun updateAnnotation(ann: BookAnnotation) {
            db.update("annotations", AnnotationStore.valuesFor(ann), "id = ?", arrayOf(ann.id.toString()))
        }

        override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {
            upsertReadingActivity(BackupActivityEntry(dayKey, seconds, pages), replace)
        }

        override fun upsertReadingActivity(entry: BackupActivityEntry, replace: Boolean) {
            val existing = if (replace) null else queryActivityEntry(entry.dayKey)
            val merged = PortableLibraryBackup.mergeDailyActivity(existing, entry, replace)
            db.execSQL(
                "INSERT OR IGNORE INTO reading_activity(day_key, seconds, pages) VALUES(?, 0, 0)",
                arrayOf<Any>(merged.dayKey),
            )
            db.execSQL(
                "UPDATE reading_activity SET seconds = ?, pages = ? WHERE day_key = ?",
                arrayOf<Any>(merged.seconds, merged.pages, merged.dayKey),
            )
            if (merged.readingSeconds != null || merged.listeningSeconds != null) {
                db.execSQL(
                    "INSERT OR IGNORE INTO reading_activity_modality(day_key, reading_sec, listening_sec) VALUES(?, 0, 0)",
                    arrayOf<Any>(merged.dayKey),
                )
                db.execSQL(
                    "UPDATE reading_activity_modality SET reading_sec = ?, listening_sec = ? WHERE day_key = ?",
                    arrayOf<Any>(merged.readingSeconds ?: 0L, merged.listeningSeconds ?: 0L, merged.dayKey),
                )
            } else if (replace) {
                db.delete("reading_activity_modality", "day_key = ?", arrayOf(merged.dayKey))
            }
        }

        private fun queryActivityEntry(dayKey: String): BackupActivityEntry? {
            var totalSec: Long? = null
            var pages = 0L
            db.rawQuery(
                "SELECT seconds, pages FROM reading_activity WHERE day_key = ? LIMIT 1",
                arrayOf(dayKey),
            ).use { c ->
                if (c.moveToFirst()) {
                    totalSec = c.getLong(0).coerceAtLeast(0L)
                    pages = c.getLong(1).coerceAtLeast(0L)
                }
            }
            var readSec: Long? = null
            var listenSec: Long? = null
            runCatching {
                db.rawQuery(
                    "SELECT reading_sec, listening_sec FROM reading_activity_modality WHERE day_key = ? LIMIT 1",
                    arrayOf(dayKey),
                ).use { c ->
                    if (c.moveToFirst()) {
                        readSec = c.getLong(0).coerceAtLeast(0L)
                        listenSec = c.getLong(1).coerceAtLeast(0L)
                    }
                }
            }
            if (totalSec == null && readSec == null && listenSec == null) return null
            val resolvedTotal = totalSec ?: ((readSec ?: 0L) + (listenSec ?: 0L))
            return BackupActivityEntry(
                dayKey = dayKey,
                seconds = resolvedTotal,
                pages = pages,
                readingSeconds = readSec,
                listeningSeconds = listenSec,
            )
        }

        override fun listCollections(): List<LibraryCollection> =
            LibraryOrganizationStore.listCollections(db)

        override fun upsertCollection(collection: LibraryCollection) =
            LibraryOrganizationStore.upsertCollection(db, collection)

        override fun addBookToCollection(collectionId: String, bookId: String, addedAtMs: Long) =
            LibraryOrganizationStore.addBooksToCollection(db, collectionId, listOf(bookId), addedAtMs)

        override fun getUserMetadata(bookId: String): BookUserMetadata? =
            LibraryOrganizationStore.getUserMetadata(db, bookId)

        override fun upsertUserMetadata(meta: BookUserMetadata) =
            LibraryOrganizationStore.upsertUserMetadata(db, meta)

        override fun listSavedViews(): List<SavedLibraryView> =
            LibraryOrganizationStore.listSavedViews(db)

        override fun upsertSavedView(view: SavedLibraryView) {
            LibraryOrganizationStore.saveView(db, view)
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
                    sourceSha256 = if (c.isNull(15)) null else c.getString(15),
                    sourceCharset = if (c.isNull(16)) null else c.getString(16),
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
            if (!e.sourceSha256.isNullOrBlank()) put("source_sha256", e.sourceSha256)
            e.sourceCharset?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                put("source_charset", TxtImporter.resolveCanonicalCharset(raw) ?: raw)
            }
        }
    }

    companion object {
        private const val STATE_TABLE = "backup_restore_state"
        private const val STAGE_PREFIX = "restore-"
        private const val STAGE_SUFFIX = ".stage"
        private const val GEN_PREFIX = "pub-"
        private const val GEN_SUFFIX = ".epub"

        private fun ensureStateTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $STATE_TABLE (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    generation_id TEXT NOT NULL,
                    pending_prefs_json TEXT,
                    superseded_files_json TEXT,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }

        private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
            db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1", arrayOf(name)).use { it.moveToFirst() }

        private fun queryAllBookIds(db: SQLiteDatabase): Set<String> {
            val out = HashSet<String>()
            db.rawQuery("SELECT id FROM books", null).use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
            return out
        }

        private fun queryReferencedFileNames(db: SQLiteDatabase): Set<String> {
            val out = HashSet<String>()
            if (!tableExists(db, "books")) return out
            db.rawQuery("SELECT file_name FROM books", null).use { c ->
                while (c.moveToNext()) {
                    val fn = c.getString(0)
                    if (!fn.isNullOrBlank()) out.add(fn)
                }
            }
            return out
        }

        private fun allocateImmutableFileName(
            booksDir: File, genId: String, bookId: String, requestedFileName: String, allocatedNames: MutableSet<String>,
        ): String {
            val rawStem = File(requestedFileName).nameWithoutExtension
                .ifBlank { bookId }.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40).ifBlank { "book" }
            var candidate = "$GEN_PREFIX$genId-$rawStem$GEN_SUFFIX"
            var suffix = 1
            while (candidate in allocatedNames || File(booksDir, candidate).exists()) {
                candidate = "$GEN_PREFIX$genId-$rawStem-$suffix$GEN_SUFFIX"
                suffix++
            }
            allocatedNames.add(candidate)
            return candidate
        }

        private fun sha256File(file: File, md: MessageDigest, buf: ByteArray): String {
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return PortableLibraryBackup.digestToHex(md.digest())
        }

        private fun syncPublicationDirectory(booksDir: File) {
            try {
                val fd = Os.open(booksDir.absolutePath, OsConstants.O_RDONLY, 0)
                try {
                    Os.fsync(fd)
                } finally {
                    Os.close(fd)
                }
            } catch (e: ErrnoException) {
                throw IOException("Failed to sync staged publications", e)
            }
        }

        private data class PendingState(val generationId: String, val pendingPrefsJson: String?, val supersededFiles: List<String>)

        private fun readPendingState(db: SQLiteDatabase): PendingState? {
            if (!tableExists(db, STATE_TABLE)) return null
            return db.rawQuery(
                "SELECT generation_id, pending_prefs_json, superseded_files_json FROM $STATE_TABLE WHERE id = 1 LIMIT 1", null,
            ).use { c ->
                if (!c.moveToFirst()) return@use null
                val genId = c.getString(0)
                val prefsJson = if (c.isNull(1)) null else c.getString(1)
                val supJson = if (c.isNull(2)) null else c.getString(2)
                val superseded = ArrayList<String>()
                if (!supJson.isNullOrBlank()) {
                    runCatching {
                        val arr = JSONArray(supJson)
                        for (i in 0 until arr.length()) {
                            val fn = arr.optString(i)
                            if (fn.isNotBlank()) superseded.add(fn)
                        }
                    }
                }
                PendingState(genId, prefsJson, superseded)
            }
        }

        private fun cleanupOrphanedRestoreFiles(db: SQLiteDatabase, booksDir: File) {
            val entries = booksDir.listFiles() ?: return
            val candidates = entries.filter { f ->
                f.isFile && (
                    (f.name.startsWith(STAGE_PREFIX) && f.name.endsWith(STAGE_SUFFIX)) ||
                        (f.name.startsWith(GEN_PREFIX) && f.name.endsWith(GEN_SUFFIX))
                    )
            }
            if (candidates.isEmpty()) return
            val active = queryReferencedFileNames(db)
            for (f in candidates) {
                if (f.name !in active) runCatching { f.delete() }
            }
        }

        private fun finalizeCommittedRestore(
            db: SQLiteDatabase, booksDir: File, prefs: ReaderPreferences, faultHook: RestoreFaultHook,
        ): Boolean {
            val state = readPendingState(db)
            var appliedPrefs = false
            if (state != null) {
                if (!state.pendingPrefsJson.isNullOrBlank()) {
                    faultHook.beforeApplyPreferences()
                    val parsed = runCatching { PortableLibraryBackup.parseSafePreferencesJson(state.pendingPrefsJson) }.getOrDefault(emptyMap())
                    if (parsed.isNotEmpty()) {
                        prefs.applySafePreferences(parsed, synchronous = true)
                        appliedPrefs = true
                    }
                }
                val active = queryReferencedFileNames(db)
                state.supersededFiles.forEachIndexed { idx, fileName ->
                    val target = File(booksDir, fileName)
                    if (fileName !in active && target.exists() && target.isFile) runCatching { target.delete() }
                    faultHook.afterPostCommitPublication(idx, fileName, target)
                }
                cleanupOrphanedRestoreFiles(db, booksDir)
                db.delete(STATE_TABLE, "id = 1", null)
            } else {
                cleanupOrphanedRestoreFiles(db, booksDir)
            }
            return appliedPrefs
        }

        internal fun recoverPendingRestore(db: SQLiteDatabase, booksDir: File, prefs: ReaderPreferences) {
            if (db.isReadOnly) return
            if (readPendingState(db) != null) {
                finalizeCommittedRestore(db, booksDir, prefs, RestoreFaultHook.NONE)
            } else {
                cleanupOrphanedRestoreFiles(db, booksDir)
            }
        }

        internal fun resolveInstalledContentSha256(
            existingContentSha: String?,
            installedPublicationSha: String,
        ): String {
            val existing = existingContentSha?.trim()?.takeIf { it.isNotEmpty() }
            return existing ?: installedPublicationSha.lowercase(Locale.US)
        }
    }
}
