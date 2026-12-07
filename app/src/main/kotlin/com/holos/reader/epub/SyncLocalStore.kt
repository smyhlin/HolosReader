package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.holos.reader.remote.SyncConflictRecord
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncOp
import com.holos.reader.remote.SyncOutboxEvent
import java.util.UUID

/**
 * Local SQLite persistence for opt-in cross-device sync (#195 / #27).
 * Strictly compatible with Android 10 / SQLite 3.22 (no UPSERT ON CONFLICT DO UPDATE).
 */
object SyncLocalStore {

    fun createTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_state (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_outbox (
                event_id TEXT PRIMARY KEY,
                entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                book_id TEXT NOT NULL,
                book_sha256 TEXT,
                edition_group_id TEXT NOT NULL,
                base_revision INTEGER NOT NULL DEFAULT 0,
                op TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                client_updated_at_ms INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_outbox_created ON sync_outbox(created_at_ms)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_conflicts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                book_id TEXT NOT NULL,
                local_json TEXT NOT NULL,
                remote_json TEXT NOT NULL,
                remote_device_label TEXT NOT NULL DEFAULT '',
                remote_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                server_revision INTEGER NOT NULL DEFAULT 0,
                resolved INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_conflicts_open ON sync_conflicts(resolved, created_at_ms)")
        ensureColumns(db)
    }

    fun ensureColumns(db: SQLiteDatabase) {
        fun cols(table: String): Set<String> {
            val out = HashSet<String>()
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                while (c.moveToNext()) out.add(c.getString(1))
            }
            return out
        }
        val bmCols = cols("bookmarks")
        if ("sync_id" !in bmCols) db.execSQL("ALTER TABLE bookmarks ADD COLUMN sync_id TEXT")
        if ("sync_revision" !in bmCols) db.execSQL("ALTER TABLE bookmarks ADD COLUMN sync_revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bm_sync_id ON bookmarks(sync_id)")

        val annCols = cols("annotations")
        if ("sync_id" !in annCols) db.execSQL("ALTER TABLE annotations ADD COLUMN sync_id TEXT")
        if ("sync_revision" !in annCols) db.execSQL("ALTER TABLE annotations ADD COLUMN sync_revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ann_sync_id ON annotations(sync_id)")

        val bookCols = cols("books")
        if ("sync_position_revision" !in bookCols) {
            db.execSQL("ALTER TABLE books ADD COLUMN sync_position_revision INTEGER NOT NULL DEFAULT 0")
        }
        if ("sync_position_locator_json" !in bookCols) {
            db.execSQL("ALTER TABLE books ADD COLUMN sync_position_locator_json TEXT")
        }
    }

    fun getState(db: SQLiteDatabase, key: String): String? {
        db.rawQuery("SELECT value FROM sync_state WHERE key = ? LIMIT 1", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setState(db: SQLiteDatabase, key: String, value: String) {
        db.execSQL("INSERT OR IGNORE INTO sync_state(key, value) VALUES(?, ?)", arrayOf<Any>(key, value))
        db.execSQL("UPDATE sync_state SET value = ? WHERE key = ?", arrayOf<Any>(value, key))
    }

    fun getLastServerSeq(db: SQLiteDatabase): Long =
        getState(db, "last_server_seq")?.toLongOrNull() ?: 0L

    fun setLastServerSeq(db: SQLiteDatabase, seq: Long) {
        setState(db, "last_server_seq", seq.coerceAtLeast(0L).toString())
    }

    fun enqueueOutbox(db: SQLiteDatabase, event: SyncOutboxEvent) {
        val cv = ContentValues().apply {
            put("event_id", event.eventId)
            put("entity_type", event.entityType.wire)
            put("sync_id", event.syncId)
            put("book_id", event.bookId)
            put("book_sha256", event.bookSha256)
            put("edition_group_id", event.editionGroupId)
            put("base_revision", event.baseRevision)
            put("op", event.op.wire)
            put("payload_json", event.payloadJson)
            put("client_updated_at_ms", event.clientUpdatedAtMs)
            put("created_at_ms", event.createdAtMs)
        }
        db.insertWithOnConflict("sync_outbox", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listOutbox(db: SQLiteDatabase, limit: Int = 64): List<SyncOutboxEvent> {
        val out = ArrayList<SyncOutboxEvent>()
        db.rawQuery(
            """
            SELECT event_id, entity_type, sync_id, book_id, book_sha256, edition_group_id,
                   base_revision, op, payload_json, client_updated_at_ms, created_at_ms
            FROM sync_outbox
            ORDER BY created_at_ms ASC, rowid ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.coerceIn(1, 256).toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val type = SyncEntityType.fromWire(c.getString(1)) ?: continue
                val op = SyncOp.fromWire(c.getString(7)) ?: continue
                out.add(
                    SyncOutboxEvent(
                        eventId = c.getString(0),
                        entityType = type,
                        syncId = c.getString(2),
                        bookId = c.getString(3),
                        bookSha256 = if (c.isNull(4)) null else c.getString(4),
                        editionGroupId = c.getString(5),
                        baseRevision = c.getLong(6),
                        op = op,
                        payloadJson = c.getString(8),
                        clientUpdatedAtMs = c.getLong(9),
                        createdAtMs = c.getLong(10),
                    ),
                )
            }
        }
        return out
    }

    fun removeOutbox(db: SQLiteDatabase, eventId: String) {
        db.delete("sync_outbox", "event_id = ?", arrayOf(eventId))
    }

    fun hasPendingOutboxFor(db: SQLiteDatabase, entityType: SyncEntityType, syncId: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM sync_outbox WHERE entity_type = ? AND sync_id = ? LIMIT 1",
            arrayOf(entityType.wire, syncId),
        ).use { c -> return c.moveToFirst() }
    }

    fun recordConflict(db: SQLiteDatabase, conflict: SyncConflictRecord): Long {
        val cv = ContentValues().apply {
            put("entity_type", conflict.entityType.wire)
            put("sync_id", conflict.syncId)
            put("book_id", conflict.bookId)
            put("local_json", conflict.localJson)
            put("remote_json", conflict.remoteJson)
            put("remote_device_label", conflict.remoteDeviceLabel)
            put("remote_updated_at_ms", conflict.remoteUpdatedAtMs)
            put("server_revision", conflict.serverRevision)
            put("resolved", if (conflict.resolved) 1 else 0)
            put("created_at_ms", conflict.createdAtMs)
        }
        return db.insert("sync_conflicts", null, cv)
    }

    fun listUnresolvedConflicts(db: SQLiteDatabase): List<SyncConflictRecord> {
        val out = ArrayList<SyncConflictRecord>()
        db.rawQuery(
            """
            SELECT id, entity_type, sync_id, book_id, local_json, remote_json,
                   remote_device_label, remote_updated_at_ms, server_revision, resolved, created_at_ms
            FROM sync_conflicts
            WHERE resolved = 0
            ORDER BY created_at_ms ASC, id ASC
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val type = SyncEntityType.fromWire(c.getString(1)) ?: continue
                out.add(
                    SyncConflictRecord(
                        id = c.getLong(0),
                        entityType = type,
                        syncId = c.getString(2),
                        bookId = c.getString(3),
                        localJson = c.getString(4),
                        remoteJson = c.getString(5),
                        remoteDeviceLabel = c.getString(6),
                        remoteUpdatedAtMs = c.getLong(7),
                        serverRevision = c.getLong(8),
                        resolved = c.getInt(9) != 0,
                        createdAtMs = c.getLong(10),
                    ),
                )
            }
        }
        return out
    }

    fun markConflictResolved(db: SQLiteDatabase, conflictId: Long) {
        val cv = ContentValues().apply { put("resolved", 1) }
        db.update("sync_conflicts", cv, "id = ?", arrayOf(conflictId.toString()))
    }

    fun ensureBookmarkSyncId(db: SQLiteDatabase, bookmarkId: Long): Pair<String, Long> {
        db.rawQuery(
            "SELECT sync_id, sync_revision FROM bookmarks WHERE id = ? LIMIT 1",
            arrayOf(bookmarkId.toString()),
        ).use { c ->
            if (!c.moveToFirst()) error("Bookmark $bookmarkId not found")
            val existing = if (c.isNull(0)) null else c.getString(0)
            val rev = c.getLong(1)
            if (!existing.isNullOrBlank()) return existing to rev
            val assigned = "bm-" + UUID.randomUUID().toString()
            val cv = ContentValues().apply { put("sync_id", assigned) }
            db.update("bookmarks", cv, "id = ?", arrayOf(bookmarkId.toString()))
            return assigned to rev
        }
    }

    fun getBookmarkSyncRevision(db: SQLiteDatabase, syncId: String): Long {
        db.rawQuery(
            "SELECT sync_revision FROM bookmarks WHERE sync_id = ? LIMIT 1",
            arrayOf(syncId),
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun updateBookmarkSyncRevision(db: SQLiteDatabase, syncId: String, revision: Long) {
        val cv = ContentValues().apply { put("sync_revision", revision) }
        db.update("bookmarks", cv, "sync_id = ?", arrayOf(syncId))
    }

    fun upsertBookmarkBySyncId(
        db: SQLiteDatabase,
        syncId: String,
        bookId: String,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locatorJson: String?,
        revision: Long,
        createdAtMs: Long,
    ): Long {
        db.rawQuery("SELECT id FROM bookmarks WHERE sync_id = ? LIMIT 1", arrayOf(syncId)).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("book_id", bookId)
                    put("chapter_idx", chapterIndex)
                    put("block_idx", blockIndex)
                    put("excerpt", excerpt.take(256))
                    put("locator_json", locatorJson)
                    put("sync_revision", revision)
                }
                db.update("bookmarks", cv, "id = ?", arrayOf(id.toString()))
                return id
            }
        }
        val cv = ContentValues().apply {
            put("book_id", bookId)
            put("chapter_idx", chapterIndex)
            put("block_idx", blockIndex)
            put("excerpt", excerpt.take(256))
            put("created_at", createdAtMs)
            put("locator_json", locatorJson)
            put("sync_id", syncId)
            put("sync_revision", revision)
        }
        return db.insert("bookmarks", null, cv)
    }

    fun deleteBookmarkBySyncId(db: SQLiteDatabase, syncId: String): Int =
        db.delete("bookmarks", "sync_id = ?", arrayOf(syncId))

    fun ensureAnnotationSyncId(db: SQLiteDatabase, annotationId: Long): Pair<String, Long> {
        db.rawQuery(
            "SELECT sync_id, sync_revision FROM annotations WHERE id = ? LIMIT 1",
            arrayOf(annotationId.toString()),
        ).use { c ->
            if (!c.moveToFirst()) error("Annotation $annotationId not found")
            val existing = if (c.isNull(0)) null else c.getString(0)
            val rev = c.getLong(1)
            if (!existing.isNullOrBlank()) return existing to rev
            val assigned = "ann-" + UUID.randomUUID().toString()
            val cv = ContentValues().apply { put("sync_id", assigned) }
            db.update("annotations", cv, "id = ?", arrayOf(annotationId.toString()))
            return assigned to rev
        }
    }

    fun getAnnotationSyncRevision(db: SQLiteDatabase, syncId: String): Long {
        db.rawQuery(
            "SELECT sync_revision FROM annotations WHERE sync_id = ? LIMIT 1",
            arrayOf(syncId),
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }
    fun updateAnnotationSyncRevision(db: SQLiteDatabase, syncId: String, revision: Long) {
        val cv = ContentValues().apply { put("sync_revision", revision) }
        db.update("annotations", cv, "sync_id = ?", arrayOf(syncId))
    }

    fun upsertAnnotationBySyncId(
        db: SQLiteDatabase,
        syncId: String,
        bookId: String,
        kind: AnnotationKind,
        colorHex: String,
        noteText: String,
        quote: String,
        spineIndex: Int,
        blockIndex: Int,
        startOffset: Int,
        endOffset: Int,
        locatorJson: String?,
        revision: Long,
        updatedAtMs: Long,
    ): Long {
        db.rawQuery("SELECT id FROM annotations WHERE sync_id = ? LIMIT 1", arrayOf(syncId)).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("book_id", bookId)
                    put("kind", kind.code)
                    put("color_hex", colorHex)
                    put("note_text", noteText.take(8192))
                    put("quote", quote.take(512))
                    put("spine_idx", spineIndex)
                    put("block_idx", blockIndex)
                    put("start_offset", startOffset)
                    put("end_offset", endOffset)
                    put("locator_json", locatorJson)
                    put("updated_at", updatedAtMs)
                    put("sync_revision", revision)
                }
                db.update("annotations", cv, "id = ?", arrayOf(id.toString()))
                return id
            }
        }
        val cv = ContentValues().apply {
            put("book_id", bookId)
            put("kind", kind.code)
            put("color_hex", colorHex)
            put("note_text", noteText.take(8192))
            put("quote", quote.take(512))
            put("spine_idx", spineIndex)
            put("block_idx", blockIndex)
            put("start_offset", startOffset)
            put("end_offset", endOffset)
            put("locator_json", locatorJson)
            put("created_at", updatedAtMs)
            put("updated_at", updatedAtMs)
            put("sync_id", syncId)
            put("sync_revision", revision)
        }
        return db.insert("annotations", null, cv)
    }

    fun deleteAnnotationBySyncId(db: SQLiteDatabase, syncId: String): Int =
        db.delete("annotations", "sync_id = ?", arrayOf(syncId))

    fun getBookPositionSyncRevision(db: SQLiteDatabase, bookId: String): Long {
        db.rawQuery(
            "SELECT sync_position_revision FROM books WHERE id = ? LIMIT 1",
            arrayOf(bookId),
        ).use { c -> return if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    fun updateBookPositionSyncRevision(db: SQLiteDatabase, bookId: String, revision: Long, locatorJson: String?) {
        val cv = ContentValues().apply {
            put("sync_position_revision", revision)
            if (locatorJson != null) put("sync_position_locator_json", locatorJson)
        }
        db.update("books", cv, "id = ?", arrayOf(bookId))
    }

    fun applyBookPosition(
        db: SQLiteDatabase,
        bookId: String,
        chapterIndex: Int,
        blockIndex: Int,
        revision: Long,
        locatorJson: String?,
        updatedAtMs: Long,
    ) {
        val cv = ContentValues().apply {
            put("last_chapter", chapterIndex.coerceAtLeast(0))
            put("last_block", blockIndex.coerceAtLeast(0))
            put("sync_position_revision", revision)
            if (locatorJson != null) put("sync_position_locator_json", locatorJson)
            if (updatedAtMs > 0L) put("last_read_at", updatedAtMs)
        }
        db.update("books", cv, "id = ?", arrayOf(bookId))
    }
}
