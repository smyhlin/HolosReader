package com.holos.reader.web

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.net.URI

internal data class FeedRef(val sourceId: Long, val key: String)

internal data class FeedSource(
    val id: Long,
    val url: URI,
    val title: String,
    val checkedAt: Long,
    val error: String?,
    val etag: String?,
    val modified: String?,
    val unread: Int,
    val revisedCount: Int = 0,
    val activeQueueCount: Int = 0,
    val pacingMs: Long = SerialAcquisitionPlanner.DEFAULT_PACING_MS,
)

internal data class CachedFeedEntry(
    val ref: FeedRef,
    val source: URI,
    val url: URI?,
    val title: String,
    val summary: String,
    val seen: Boolean,
    val saved: Boolean,
    val failed: Boolean,
    val chapterOrder: Int = 0,
    val externalId: String? = null,
    val previousTitle: String? = null,
    val status: SerialChapterStatus = when {
        failed -> SerialChapterStatus.FAILED
        saved -> SerialChapterStatus.SAVED
        seen -> SerialChapterStatus.SEEN
        else -> SerialChapterStatus.NEW
    },
    val removedFromFeed: Boolean = false,
    val remoteEditionDigest: String? = null,
    val savedEditionDigest: String? = null,
    val savedBookId: String? = null,
    val savedBookOwned: Boolean = true,
    val savedTitle: String? = null,
    val savedTextSnapshot: String? = null,
    val publishedAt: Long? = null,
    val updatedAt: Long? = null,
)

internal class FeedStore(
    context: Context,
    dbName: String = "reader_feeds.db",
) : SQLiteOpenHelper(context.applicationContext, dbName, null, DB_VERSION), SerialQueueBackend {

    companion object {
        private const val DB_VERSION = 3
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE sources (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                url TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                checked_at INTEGER NOT NULL,
                error TEXT,
                etag TEXT,
                modified TEXT,
                backoff_until INTEGER NOT NULL DEFAULT 0,
                last_fetch_at INTEGER NOT NULL DEFAULT 0,
                pacing_ms INTEGER NOT NULL DEFAULT 1000
            )
        """)
        db.execSQL("""
            CREATE TABLE entries (
                source_id INTEGER NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
                entry_key TEXT NOT NULL,
                url TEXT,
                title TEXT NOT NULL,
                summary TEXT NOT NULL,
                body TEXT,
                html INTEGER NOT NULL,
                language TEXT NOT NULL,
                refreshed INTEGER NOT NULL,
                rank INTEGER NOT NULL,
                seen INTEGER NOT NULL DEFAULT 0,
                saved INTEGER NOT NULL DEFAULT 0,
                failed INTEGER NOT NULL DEFAULT 0,
                external_id TEXT,
                canonical_url TEXT,
                chapter_order INTEGER NOT NULL DEFAULT 0,
                published_at INTEGER,
                updated_at INTEGER,
                remote_edition_digest TEXT,
                saved_edition_digest TEXT,
                saved_book_id TEXT,
                saved_book_owned INTEGER NOT NULL DEFAULT 1,
                saved_title TEXT,
                saved_text_snapshot TEXT,
                previous_title TEXT,
                chapter_status TEXT NOT NULL DEFAULT 'NEW',
                removed_from_feed INTEGER NOT NULL DEFAULT 0,
                first_seen_at INTEGER NOT NULL DEFAULT 0,
                last_seen_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (source_id, entry_key)
            )
        """)
        db.execSQL("CREATE INDEX feed_entry_order ON entries(source_id, chapter_order ASC, entry_key ASC)")
        createQueueTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addColumnIfMissing(db, "sources", "backoff_until", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "sources", "last_fetch_at", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "sources", "pacing_ms", "INTEGER NOT NULL DEFAULT 1000")

            addColumnIfMissing(db, "entries", "external_id", "TEXT")
            addColumnIfMissing(db, "entries", "canonical_url", "TEXT")
            addColumnIfMissing(db, "entries", "chapter_order", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "entries", "published_at", "INTEGER")
            addColumnIfMissing(db, "entries", "updated_at", "INTEGER")
            addColumnIfMissing(db, "entries", "remote_edition_digest", "TEXT")
            addColumnIfMissing(db, "entries", "saved_edition_digest", "TEXT")
            addColumnIfMissing(db, "entries", "saved_book_id", "TEXT")
            addColumnIfMissing(db, "entries", "saved_title", "TEXT")
            addColumnIfMissing(db, "entries", "saved_text_snapshot", "TEXT")
            addColumnIfMissing(db, "entries", "previous_title", "TEXT")
            addColumnIfMissing(db, "entries", "chapter_status", "TEXT NOT NULL DEFAULT 'NEW'")
            addColumnIfMissing(db, "entries", "removed_from_feed", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "entries", "first_seen_at", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "entries", "last_seen_at", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE entries SET chapter_order = rank WHERE chapter_order = 0")
            db.execSQL("UPDATE entries SET canonical_url = url WHERE canonical_url IS NULL AND url IS NOT NULL")
            db.execSQL("""
                UPDATE entries SET chapter_status = CASE
                    WHEN failed != 0 THEN 'FAILED'
                    WHEN saved != 0 THEN 'SAVED'
                    WHEN seen != 0 THEN 'SEEN'
                    ELSE 'NEW'
                END
            """)
            db.execSQL("CREATE INDEX IF NOT EXISTS feed_entry_chapter_order ON entries(source_id, chapter_order ASC, entry_key ASC)")
            createQueueTable(db)
        }
        if (oldVersion < 3) {
            addColumnIfMissing(db, "entries", "saved_book_owned", "INTEGER NOT NULL DEFAULT 1")
        }
    }

    private fun createQueueTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS download_queue (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id INTEGER NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
                entry_key TEXT NOT NULL,
                status TEXT NOT NULL,
                replace_existing INTEGER NOT NULL DEFAULT 0,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                next_attempt_at INTEGER NOT NULL DEFAULT 0,
                retry_after_ms INTEGER,
                last_error TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                UNIQUE(source_id, entry_key)
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_download_queue_status ON download_queue(status, next_attempt_at ASC, id ASC)")
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, spec: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(1).equals(column, ignoreCase = true)) {
                    found = true
                    break
                }
            }
            found
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $spec")
        }
    }

    fun sources(): List<FeedSource> = readableDatabase.rawQuery("""
        SELECT id, url, title, checked_at, error, etag, modified,
            (SELECT COUNT(*) FROM entries WHERE source_id=sources.id AND seen=0 AND removed_from_feed=0),
            (SELECT COUNT(*) FROM entries WHERE source_id=sources.id AND chapter_status IN ('REVISED', 'RENAMED') AND saved=1),
            (SELECT COUNT(*) FROM download_queue WHERE source_id=sources.id AND status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')),
            pacing_ms
        FROM sources ORDER BY title COLLATE NOCASE, id
    """, null).use { rows ->
        buildList {
            while (rows.moveToNext()) add(FeedSource(
                id = rows.getLong(0),
                url = URI(rows.getString(1)),
                title = rows.getString(2),
                checkedAt = rows.getLong(3),
                error = rows.getString(4),
                etag = rows.getString(5),
                modified = rows.getString(6),
                unread = rows.getInt(7),
                revisedCount = rows.getInt(8),
                activeQueueCount = rows.getInt(9),
                pacingMs = rows.getLong(10).coerceAtLeast(0L),
            ))
        }
    }

    fun sourceById(sourceId: Long): FeedSource? = sources().firstOrNull { it.id == sourceId }

    fun entries(source: FeedSource, limit: Int = WebFeeds.MAX_ENTRIES): List<CachedFeedEntry> = readableDatabase.rawQuery("""
        SELECT entry_key, url, title, summary, seen, saved, failed,
               chapter_order, external_id, previous_title, chapter_status,
               removed_from_feed, remote_edition_digest, saved_edition_digest,
               saved_book_id, saved_title, saved_text_snapshot, published_at, updated_at,
               saved_book_owned
        FROM entries WHERE source_id=?
        ORDER BY chapter_order ASC, entry_key ASC LIMIT ?
    """, arrayOf(source.id.toString(), limit.toString())).use { rows ->
        buildList {
            while (rows.moveToNext()) add(readCachedEntry(source.id, source.url, rows))
        }
    }

    fun entry(ref: FeedRef): CachedFeedEntry? {
        val source = sourceById(ref.sourceId) ?: return null
        return readableDatabase.rawQuery("""
            SELECT entry_key, url, title, summary, seen, saved, failed,
                   chapter_order, external_id, previous_title, chapter_status,
                   removed_from_feed, remote_edition_digest, saved_edition_digest,
                   saved_book_id, saved_title, saved_text_snapshot, published_at, updated_at,
                   saved_book_owned
            FROM entries WHERE source_id=? AND entry_key=?
        """, ref.args()).use { rows ->
            if (rows.moveToFirst()) readCachedEntry(source.id, source.url, rows) else null
        }
    }

    private fun readCachedEntry(sourceId: Long, sourceUrl: URI, rows: android.database.Cursor): CachedFeedEntry {
        val seen = rows.getInt(4) != 0
        val saved = rows.getInt(5) != 0
        val failed = rows.getInt(6) != 0
        val statusStr = rows.getString(10)
        val status = runCatching { SerialChapterStatus.valueOf(statusStr) }.getOrElse {
            when {
                failed -> SerialChapterStatus.FAILED
                saved -> SerialChapterStatus.SAVED
                seen -> SerialChapterStatus.SEEN
                else -> SerialChapterStatus.NEW
            }
        }
        return CachedFeedEntry(
            ref = FeedRef(sourceId, rows.getString(0)),
            source = sourceUrl,
            url = rows.getString(1)?.let(::URI),
            title = rows.getString(2),
            summary = rows.getString(3),
            seen = seen,
            saved = saved,
            failed = failed,
            chapterOrder = rows.getInt(7),
            externalId = rows.getString(8),
            previousTitle = rows.getString(9),
            status = status,
            removedFromFeed = rows.getInt(11) != 0,
            remoteEditionDigest = rows.getString(12),
            savedEditionDigest = rows.getString(13),
            savedBookId = rows.getString(14),
            savedBookOwned = rows.getInt(19) != 0,
            savedTitle = rows.getString(15),
            savedTextSnapshot = rows.getString(16),
            publishedAt = if (rows.isNull(17)) null else rows.getLong(17),
            updatedAt = if (rows.isNull(18)) null else rows.getLong(18),
        )
    }

    fun add(source: URI, page: FeedPage): SerialRefreshSummary {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val url = source.normalize().toASCIIString()
            val existing = db.rawQuery("SELECT id FROM sources WHERE url=?", arrayOf(url)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            val now = System.currentTimeMillis()
            val id = existing ?: db.insertOrThrow("sources", null, sourceValues(page, now).apply { put("url", url) })
            if (existing != null) db.update("sources", sourceValues(page, now), "id=?", arrayOf(id.toString()))
            val summary = saveReconciledEntries(db, id, page, now)
            db.setTransactionSuccessful()
            return summary
        } finally {
            db.endTransaction()
        }
    }

    fun refreshed(source: FeedSource, page: FeedPage?): SerialRefreshSummary? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val values = page?.let { sourceValues(it, now) } ?: ContentValues().apply {
                put("checked_at", now)
                putNull("error")
            }
            val summary = if (db.update("sources", values, "id=?", arrayOf(source.id.toString())) != 0 && page != null) {
                saveReconciledEntries(db, source.id, page, now)
            } else {
                null
            }
            db.setTransactionSuccessful()
            return summary
        } finally {
            db.endTransaction()
        }
    }

    fun refreshFailed(source: FeedSource, error: WebProblem) {
        writableDatabase.update("sources", ContentValues().apply {
            put("checked_at", System.currentTimeMillis())
            put("error", error.name)
        }, "id=?", arrayOf(source.id.toString()))
    }

    fun remove(source: FeedSource) {
        writableDatabase.delete("sources", "id=?", arrayOf(source.id.toString()))
    }

    fun setSourcePacingMs(sourceId: Long, pacingMs: Long) {
        writableDatabase.update("sources", ContentValues().apply {
            put("pacing_ms", pacingMs.coerceAtLeast(0L))
        }, "id=?", arrayOf(sourceId.toString()))
    }

    fun article(entry: CachedFeedEntry): WebArticle? = readableDatabase.rawQuery(
        "SELECT body, html, language, title FROM entries WHERE source_id=? AND entry_key=?", entry.ref.args(),
    ).use { rows ->
        if (!rows.moveToFirst()) return null
        val body = rows.getString(0) ?: return null
        WebArticles.fromFeed(entry.url ?: entry.source, rows.getString(3), rows.getString(2), body, rows.getInt(1) != 0)
    }

    fun seen(ref: FeedRef) = updateEntry(ref, ContentValues().apply {
        put("seen", 1)
    })

    fun saved(ref: FeedRef) = updateEntry(ref, ContentValues().apply {
        put("saved", 1)
        put("failed", 0)
        put("seen", 1)
        put("chapter_status", SerialChapterStatus.SAVED.name)
    })

    fun savedWithBook(
        ref: FeedRef,
        bookId: String,
        editionDigest: String,
        title: String,
        textSnapshot: String,
        exclusiveOwner: Boolean = true,
    ) {
        val db = writableDatabase
        val keepOwned = if (exclusiveOwner) {
            true
        } else {
            db.rawQuery(
                "SELECT saved_book_id, saved_book_owned FROM entries WHERE source_id=? AND entry_key=?",
                ref.args(),
            ).use { c ->
                c.moveToFirst() && c.getString(0) == bookId && c.getInt(1) != 0
            }
        }
        updateEntry(ref, ContentValues().apply {
            put("saved", 1)
            put("failed", 0)
            put("seen", 1)
            put("saved_book_id", bookId)
            put("saved_book_owned", if (keepOwned) 1 else 0)
            put("saved_edition_digest", editionDigest)
            put("saved_title", title)
            put("saved_text_snapshot", textSnapshot.take(32_000))
            put("previous_title", null as String?)
            put("chapter_status", SerialChapterStatus.SAVED.name)
        })
    }

    /**
     * Re-verifies across all feed sources whether [ref] is the exclusive owner of [bookId] (#638).
     * Returns false when the book was deduplicated against an independently imported article or
     * another feed entry also references [bookId].
     */
    fun isExclusiveBookOwner(ref: FeedRef, bookId: String): Boolean {
        if (bookId.isBlank()) return false
        val db = readableDatabase
        val bindings = db.rawQuery(
            "SELECT source_id, entry_key, saved_book_id, saved_book_owned FROM entries WHERE saved_book_id=?",
            arrayOf(bookId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        SerialBookBinding(
                            sourceId = c.getLong(0),
                            entryKey = c.getString(1),
                            savedBookId = c.getString(2),
                            savedBookOwned = c.getInt(3) != 0,
                        ),
                    )
                }
            }
        }
        return SerialChapterOwnership.canReplaceInPlace(ref.sourceId, ref.key, bookId, bindings)
    }

    /**
     * Clears Saved bindings for feed entries pointing to deleted book IDs (#644).
     * Preserves `seen`, source metadata, and other saved entries; does not enqueue any download.
     */
    fun clearSavedBindingsForBooks(bookIds: Collection<String>): Int {
        val targetIds = bookIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (targetIds.isEmpty()) return 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            var cleared = 0
            for (bookId in targetIds) {
                cleared += clearBindingsMatching(db, "saved_book_id=?", arrayOf(bookId))
            }
            db.setTransactionSuccessful()
            return cleared
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Reconciles orphaned Saved bindings whose `saved_book_id` is absent from [installedBookIds]
     * (e.g., if a book was deleted outside FeedStore or its EPUB was removed) without auto-downloading (#644).
     */
    fun reconcileOrphanedBookBindings(installedBookIds: Set<String>): Int {
        val db = writableDatabase
        val orphanedBookIds = db.rawQuery(
            "SELECT DISTINCT saved_book_id FROM entries WHERE saved_book_id IS NOT NULL AND saved_book_id != ''",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    if (!id.isNullOrBlank() && id !in installedBookIds) add(id)
                }
            }
        }
        if (orphanedBookIds.isEmpty()) return 0
        return clearSavedBindingsForBooks(orphanedBookIds)
    }

    private fun clearBindingsMatching(db: SQLiteDatabase, whereClause: String, whereArgs: Array<String>): Int {
        val rows = db.rawQuery(
            "SELECT source_id, entry_key, seen, failed, removed_from_feed FROM entries WHERE $whereClause",
            whereArgs,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        RowBindingState(
                            sourceId = c.getLong(0),
                            entryKey = c.getString(1),
                            seen = c.getInt(2) != 0,
                            failed = c.getInt(3) != 0,
                            removedFromFeed = c.getInt(4) != 0,
                        ),
                    )
                }
            }
        }
        var updated = 0
        for (row in rows) {
            val status = SerialReconciler.recomputeUnsavedStatus(
                removedFromFeed = row.removedFromFeed,
                failed = row.failed,
                seen = row.seen,
            )
            updated += db.update(
                "entries",
                ContentValues().apply {
                    put("saved", 0)
                    putNull("saved_book_id")
                    put("saved_book_owned", 0)
                    putNull("saved_edition_digest")
                    putNull("saved_title")
                    putNull("saved_text_snapshot")
                    putNull("previous_title")
                    put("chapter_status", status.name)
                },
                "source_id=? AND entry_key=?",
                arrayOf(row.sourceId.toString(), row.entryKey),
            )
        }
        return updated
    }

    private data class RowBindingState(
        val sourceId: Long,
        val entryKey: String,
        val seen: Boolean,
        val failed: Boolean,
        val removedFromFeed: Boolean,
    )

    fun failed(ref: FeedRef) = updateEntry(ref, ContentValues().apply {
        put("failed", 1)
        put("chapter_status", SerialChapterStatus.FAILED.name)
    })

    fun planAcquisition(
        source: FeedSource,
        selectedKeys: Set<String>? = null,
        maxQueueSize: Int = SerialAcquisitionPlanner.DEFAULT_MAX_QUEUE_SIZE,
    ): AcquisitionPlan {
        val db = readableDatabase
        val chapters = loadSerialChapters(db, source.id)
        val activeKeys = HashSet<String>()
        val pausedOfflineKeys = HashSet<String>()
        db.rawQuery(
            "SELECT entry_key, status FROM download_queue WHERE source_id=? AND status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')",
            arrayOf(source.id.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val status = c.getString(1)
                if (status == SerialQueueStatus.PAUSED_OFFLINE.name) {
                    pausedOfflineKeys.add(key)
                } else {
                    activeKeys.add(key)
                }
            }
        }
        return SerialAcquisitionPlanner.buildPlan(
            chapters = chapters,
            selectedKeys = selectedKeys,
            existingActiveQueueSize = activeCount(),
            maxQueueSize = maxQueueSize,
            pacingIntervalMs = source.pacingMs,
            activeSourceKeys = activeKeys,
            pausedOfflineSourceKeys = pausedOfflineKeys,
        )
    }

    fun chapterRevisionDiff(entry: CachedFeedEntry, candidateArticle: WebArticle? = null): ChapterRevisionDiff {
        val oldTitle = entry.savedTitle ?: entry.previousTitle ?: entry.title
        val newTitle = candidateArticle?.title ?: entry.title
        val oldText = entry.savedTextSnapshot.orEmpty()
        val newText = candidateArticle?.let { ChapterRevisionDiffer.snapshotFromArticle(it) }
            ?: article(entry)?.let { ChapterRevisionDiffer.snapshotFromArticle(it) }
            ?: entry.summary
        val newDigest = entry.remoteEditionDigest ?: computeEditionDigest(newTitle, entry.summary, newText, entry.updatedAt)
        return ChapterRevisionDiffer.diff(
            oldTitle = oldTitle,
            newTitle = newTitle,
            oldText = oldText,
            newText = newText,
            oldDigest = entry.savedEditionDigest,
            newDigest = newDigest,
        )
    }

    // ---- SerialQueueBackend implementation ----

    override fun recoverInterrupted(nowMs: Long): Int {
        return writableDatabase.update(
            "download_queue",
            ContentValues().apply {
                put("status", SerialQueueStatus.QUEUED.name)
                put("updated_at", nowMs)
            },
            "status=?",
            arrayOf(SerialQueueStatus.RUNNING.name),
        )
    }

    fun recoverInterruptedQueue(): Int = recoverInterrupted(System.currentTimeMillis())

    override fun activeCount(): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM download_queue WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')",
        null,
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    override fun enqueue(
        sourceId: Long,
        entryKeys: List<String>,
        replaceExisting: Boolean,
        maxQueueSize: Int,
        nowMs: Long,
    ): EnqueueResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var currentActive = db.rawQuery(
                "SELECT COUNT(*) FROM download_queue WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')",
                null,
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            var enqueued = 0
            var skippedActive = 0
            var deferred = 0

            for (key in entryKeys.distinct()) {
                val existingStatus = db.rawQuery(
                    "SELECT status FROM download_queue WHERE source_id=? AND entry_key=?",
                    arrayOf(sourceId.toString(), key),
                ).use { if (it.moveToFirst()) it.getString(0) else null }

                if (existingStatus in setOf("QUEUED", "RUNNING", "WAITING_RETRY")) {
                    skippedActive++
                    continue
                }
                if (existingStatus == "PAUSED_OFFLINE") {
                    db.update(
                        "download_queue",
                        ContentValues().apply {
                            put("status", SerialQueueStatus.QUEUED.name)
                            put("replace_existing", if (replaceExisting) 1 else 0)
                            put("next_attempt_at", nowMs)
                            put("updated_at", nowMs)
                        },
                        "source_id=? AND entry_key=?",
                        arrayOf(sourceId.toString(), key),
                    )
                    enqueued++
                    continue
                }
                if (currentActive >= maxQueueSize) {
                    deferred++
                    continue
                }
                val values = ContentValues().apply {
                    put("source_id", sourceId)
                    put("entry_key", key)
                    put("status", SerialQueueStatus.QUEUED.name)
                    put("replace_existing", if (replaceExisting) 1 else 0)
                    put("attempt_count", 0)
                    put("next_attempt_at", nowMs)
                    putNull("retry_after_ms")
                    putNull("last_error")
                    put("updated_at", nowMs)
                }
                if (existingStatus != null) {
                    db.update("download_queue", values, "source_id=? AND entry_key=?", arrayOf(sourceId.toString(), key))
                } else {
                    values.put("created_at", nowMs)
                    db.insertOrThrow("download_queue", null, values)
                }
                currentActive++
                enqueued++
            }
            db.setTransactionSuccessful()
            return EnqueueResult(enqueued, skippedActive, deferred)
        } finally {
            db.endTransaction()
        }
    }

    override fun nextRunnableItem(nowMs: Long): SerialQueueItem? = readableDatabase.rawQuery("""
        SELECT q.id, q.source_id, q.entry_key, COALESCE(e.title, q.entry_key),
               q.status, q.replace_existing, q.attempt_count, q.next_attempt_at, q.retry_after_ms, q.last_error
        FROM download_queue q
        LEFT JOIN entries e ON e.source_id = q.source_id AND e.entry_key = q.entry_key
        LEFT JOIN sources s ON s.id = q.source_id
        WHERE q.status IN ('QUEUED', 'WAITING_RETRY')
          AND q.next_attempt_at <= ?
          AND COALESCE(s.backoff_until, 0) <= ?
        ORDER BY q.id ASC
        LIMIT 1
    """, arrayOf(nowMs.toString(), nowMs.toString())).use { rows ->
        if (rows.moveToFirst()) readQueueItem(rows) else null
    }

    override fun earliestPendingWakeupMs(): Long? = readableDatabase.rawQuery("""
        SELECT MIN(MAX(q.next_attempt_at, COALESCE(s.backoff_until, 0)))
        FROM download_queue q
        LEFT JOIN sources s ON s.id = q.source_id
        WHERE q.status IN ('QUEUED', 'WAITING_RETRY')
    """, null).use { rows ->
        if (rows.moveToFirst() && !rows.isNull(0)) rows.getLong(0) else null
    }

    override fun sourceNextAllowedAt(sourceId: Long): Long = readableDatabase.rawQuery(
        "SELECT backoff_until FROM sources WHERE id=?",
        arrayOf(sourceId.toString()),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    override fun updateSourceNextAllowedAt(sourceId: Long, nextAllowedAtMs: Long) {
        writableDatabase.execSQL(
            "UPDATE sources SET backoff_until = MAX(COALESCE(backoff_until, 0), ?) WHERE id=?",
            arrayOf(nextAllowedAtMs, sourceId),
        )
    }

    override fun markRunning(itemId: Long, nowMs: Long): Boolean = writableDatabase.update(
        "download_queue",
        ContentValues().apply {
            put("status", SerialQueueStatus.RUNNING.name)
            put("updated_at", nowMs)
        },
        "id=? AND status IN ('QUEUED', 'WAITING_RETRY')",
        arrayOf(itemId.toString()),
    ) == 1

    override fun markCompleted(itemId: Long, nowMs: Long) {
        writableDatabase.update(
            "download_queue",
            ContentValues().apply {
                put("status", SerialQueueStatus.COMPLETED.name)
                putNull("last_error")
                putNull("retry_after_ms")
                put("updated_at", nowMs)
            },
            "id=?",
            arrayOf(itemId.toString()),
        )
    }

    override fun markWaitingRetry(itemId: Long, nextAttemptAt: Long, retryAfterMs: Long?, error: String, nowMs: Long) {
        writableDatabase.execSQL(
            """
            UPDATE download_queue
            SET status='WAITING_RETRY', attempt_count=attempt_count+1, next_attempt_at=?, retry_after_ms=?, last_error=?, updated_at=?
            WHERE id=?
            """,
            arrayOf<Any?>(nextAttemptAt, retryAfterMs, error, nowMs, itemId),
        )
    }

    override fun markPausedOffline(itemId: Long, error: String, nowMs: Long) {
        writableDatabase.update(
            "download_queue",
            ContentValues().apply {
                put("status", SerialQueueStatus.PAUSED_OFFLINE.name)
                put("last_error", error)
                put("updated_at", nowMs)
            },
            "id=?",
            arrayOf(itemId.toString()),
        )
    }

    override fun markFailed(itemId: Long, error: String, nowMs: Long) {
        writableDatabase.update(
            "download_queue",
            ContentValues().apply {
                put("status", SerialQueueStatus.FAILED.name)
                put("last_error", error)
                put("updated_at", nowMs)
            },
            "id=?",
            arrayOf(itemId.toString()),
        )
    }

    override fun cancelItem(itemId: Long, nowMs: Long): Boolean = writableDatabase.update(
        "download_queue",
        ContentValues().apply {
            put("status", SerialQueueStatus.CANCELLED.name)
            put("updated_at", nowMs)
        },
        "id=? AND status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')",
        arrayOf(itemId.toString()),
    ) == 1

    override fun cancelSource(sourceId: Long, nowMs: Long): Int = writableDatabase.update(
        "download_queue",
        ContentValues().apply {
            put("status", SerialQueueStatus.CANCELLED.name)
            put("updated_at", nowMs)
        },
        "source_id=? AND status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')",
        arrayOf(sourceId.toString()),
    )

    override fun cancelAll(nowMs: Long): Int = writableDatabase.update(
        "download_queue",
        ContentValues().apply {
            put("status", SerialQueueStatus.CANCELLED.name)
            put("updated_at", nowMs)
        },
        "status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'PAUSED_OFFLINE')",
        null,
    )

    fun resumePausedOffline(sourceId: Long? = null, nowMs: Long = System.currentTimeMillis()): Int {
        val where = if (sourceId != null) "source_id=? AND status='PAUSED_OFFLINE'" else "status='PAUSED_OFFLINE'"
        val args = if (sourceId != null) arrayOf(sourceId.toString()) else null
        return writableDatabase.update(
            "download_queue",
            ContentValues().apply {
                put("status", SerialQueueStatus.QUEUED.name)
                put("next_attempt_at", nowMs)
                put("updated_at", nowMs)
            },
            where,
            args,
        )
    }

    override fun listItems(sourceId: Long?): List<SerialQueueItem> {
        val sql = buildString {
            append("""
                SELECT q.id, q.source_id, q.entry_key, COALESCE(e.title, q.entry_key),
                       q.status, q.replace_existing, q.attempt_count, q.next_attempt_at, q.retry_after_ms, q.last_error
                FROM download_queue q
                LEFT JOIN entries e ON e.source_id = q.source_id AND e.entry_key = q.entry_key
            """)
            if (sourceId != null) append(" WHERE q.source_id=?")
            append(" ORDER BY q.id ASC LIMIT 500")
        }
        val args = sourceId?.let { arrayOf(it.toString()) }
        return readableDatabase.rawQuery(sql, args).use { rows ->
            buildList {
                while (rows.moveToNext()) add(readQueueItem(rows))
            }
        }
    }

    private fun readQueueItem(rows: android.database.Cursor): SerialQueueItem = SerialQueueItem(
        id = rows.getLong(0),
        sourceId = rows.getLong(1),
        entryKey = rows.getString(2),
        title = rows.getString(3),
        status = runCatching { SerialQueueStatus.valueOf(rows.getString(4)) }.getOrDefault(SerialQueueStatus.FAILED),
        replaceExisting = rows.getInt(5) != 0,
        attemptCount = rows.getInt(6),
        nextAttemptAt = rows.getLong(7),
        retryAfterMs = if (rows.isNull(8)) null else rows.getLong(8),
        lastError = rows.getString(9),
    )

    private fun updateEntry(ref: FeedRef, values: ContentValues) {
        writableDatabase.update("entries", values, "source_id=? AND entry_key=?", ref.args())
    }

    private fun FeedRef.args() = arrayOf(sourceId.toString(), key)

    private fun sourceValues(page: FeedPage, now: Long) = ContentValues().apply {
        put("title", page.title)
        put("checked_at", now)
        putNull("error")
        put("etag", page.etag)
        put("modified", page.modified)
    }

    private fun loadSerialChapters(db: SQLiteDatabase, sourceId: Long): List<SerialChapterRecord> = db.rawQuery("""
        SELECT entry_key, external_id, canonical_url, url, chapter_order, title, previous_title,
               summary, body, html, language, published_at, updated_at,
               remote_edition_digest, saved_edition_digest, saved_book_id, saved_title,
               saved_text_snapshot, chapter_status, seen, saved, failed, removed_from_feed,
               first_seen_at, last_seen_at
        FROM entries WHERE source_id=?
        ORDER BY chapter_order ASC, entry_key ASC
    """, arrayOf(sourceId.toString())).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val urlStr = rows.getString(2) ?: rows.getString(3)
                val seen = rows.getInt(19) != 0
                val saved = rows.getInt(20) != 0
                val failed = rows.getInt(21) != 0
                val status = runCatching { SerialChapterStatus.valueOf(rows.getString(18)) }.getOrElse {
                    when {
                        failed -> SerialChapterStatus.FAILED
                        saved -> SerialChapterStatus.SAVED
                        seen -> SerialChapterStatus.SEEN
                        else -> SerialChapterStatus.NEW
                    }
                }
                val title = rows.getString(5)
                val summary = rows.getString(7)
                val body = rows.getString(8)
                val updatedAt = if (rows.isNull(12)) null else rows.getLong(12)
                add(SerialChapterRecord(
                    entryKey = rows.getString(0),
                    externalId = rows.getString(1),
                    canonicalUrl = urlStr?.let(::URI),
                    chapterOrder = rows.getInt(4),
                    title = title,
                    previousTitle = rows.getString(6),
                    summary = summary,
                    body = body,
                    html = rows.getInt(9) != 0,
                    language = rows.getString(10),
                    publishedAt = if (rows.isNull(11)) null else rows.getLong(11),
                    updatedAt = updatedAt,
                    remoteEditionDigest = rows.getString(13) ?: computeEditionDigest(title, summary, body, updatedAt),
                    savedEditionDigest = rows.getString(14),
                    savedBookId = rows.getString(15),
                    savedTitle = rows.getString(16),
                    savedTextSnapshot = rows.getString(17),
                    status = status,
                    seen = seen,
                    saved = saved,
                    failed = failed,
                    removedFromFeed = rows.getInt(22) != 0,
                    firstSeenAt = rows.getLong(23),
                    lastSeenAt = rows.getLong(24),
                ))
            }
        }
    }

    private fun saveReconciledEntries(db: SQLiteDatabase, id: Long, page: FeedPage, now: Long): SerialRefreshSummary {
        val existing = loadSerialChapters(db, id)
        val reconciled = SerialReconciler.reconcile(existing, page.entries, now, page.duplicateCount)
        for (chapter in reconciled.chapters) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val values = ContentValues().apply {
                put("url", chapter.canonicalUrl?.toASCIIString())
                put("canonical_url", chapter.canonicalUrl?.normalize()?.toASCIIString())
                put("external_id", chapter.externalId)
                put("title", chapter.title)
                put("previous_title", chapter.previousTitle)
                put("summary", chapter.summary)
                if (chapter.body != null) put("body", chapter.body) else putNull("body")
                put("html", if (chapter.html) 1 else 0)
                put("language", chapter.language)
                put("refreshed", now)
                put("rank", chapter.chapterOrder)
                put("chapter_order", chapter.chapterOrder)
                if (chapter.publishedAt != null) put("published_at", chapter.publishedAt) else putNull("published_at")
                if (chapter.updatedAt != null) put("updated_at", chapter.updatedAt) else putNull("updated_at")
                put("remote_edition_digest", chapter.remoteEditionDigest)
                put("chapter_status", chapter.status.name)
                put("removed_from_feed", if (chapter.removedFromFeed) 1 else 0)
                put("first_seen_at", chapter.firstSeenAt)
                put("last_seen_at", chapter.lastSeenAt)
            }
            if (db.update("entries", values, "source_id=? AND entry_key=?", arrayOf(id.toString(), chapter.entryKey)) == 0) {
                values.put("source_id", id)
                values.put("entry_key", chapter.entryKey)
                values.put("seen", if (chapter.seen) 1 else 0)
                values.put("saved", if (chapter.saved) 1 else 0)
                values.put("failed", if (chapter.failed) 1 else 0)
                values.put("saved_edition_digest", chapter.savedEditionDigest)
                values.put("saved_book_id", chapter.savedBookId)
                values.put("saved_title", chapter.savedTitle)
                values.put("saved_text_snapshot", chapter.savedTextSnapshot)
                db.insertOrThrow("entries", null, values)
            }
        }
        return reconciled.summary
    }
}
