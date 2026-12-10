package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.holos.reader.remote.SyncConflictRecord
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncOp
import com.holos.reader.remote.SyncOutboxEvent
import com.holos.reader.remote.SyncRemoteEvent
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
                created_at_ms INTEGER NOT NULL,
                destination_scope TEXT NOT NULL DEFAULT 'default',
                submitted INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_outbox_created ON sync_outbox(created_at_ms)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_deferred_events (
                log_scope TEXT NOT NULL,
                server_seq INTEGER NOT NULL,
                event_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                device_label TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                book_sha256 TEXT,
                edition_group_id TEXT NOT NULL,
                op TEXT NOT NULL,
                revision INTEGER NOT NULL,
                client_updated_at_ms INTEGER NOT NULL,
                server_received_at_ms INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                PRIMARY KEY (log_scope, server_seq, event_id)
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_deferred_edition ON sync_deferred_events(log_scope, edition_group_id)")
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
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_entity_revisions (
                entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                revision INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (entity_type, sync_id)
            )
        """)
        ensureScopedPositionRevisionsTable(db)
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

        val outboxCols = cols("sync_outbox")
        if (outboxCols.isNotEmpty() && "destination_scope" !in outboxCols) {
            db.execSQL("ALTER TABLE sync_outbox ADD COLUMN destination_scope TEXT NOT NULL DEFAULT 'default'")
        }
        if (outboxCols.isNotEmpty() && "submitted" !in outboxCols) {
            db.execSQL("ALTER TABLE sync_outbox ADD COLUMN submitted INTEGER NOT NULL DEFAULT 0")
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

    private fun seqKey(logScope: String): String =
        if (logScope == "default" || logScope.isBlank()) "last_server_seq" else "last_server_seq:$logScope"

    fun getLastServerSeq(db: SQLiteDatabase, logScope: String = "default"): Long =
        getState(db, seqKey(logScope))?.toLongOrNull() ?: 0L

    fun setLastServerSeq(db: SQLiteDatabase, seq: Long, logScope: String = "default") {
        setState(db, seqKey(logScope), seq.coerceAtLeast(0L).toString())
    }

    private fun genKey(logScope: String): String =
        if (logScope == "default" || logScope.isBlank()) "last_server_gen" else "last_server_gen:$logScope"

    fun getLastServerGeneration(db: SQLiteDatabase, logScope: String = "default"): Long? =
        getState(db, genKey(logScope))?.toLongOrNull()

    fun setLastServerGeneration(db: SQLiteDatabase, generation: Long, logScope: String = "default") {
        setState(db, genKey(logScope), generation.toString())
    }

    private fun eventIdKey(logScope: String): String =
        if (logScope == "default" || logScope.isBlank()) "last_server_event_id" else "last_server_event_id:$logScope"

    fun getLastServerEventId(db: SQLiteDatabase, logScope: String = "default"): String? =
        getState(db, eventIdKey(logScope))?.takeIf { it.isNotBlank() }

    fun setLastServerEventId(db: SQLiteDatabase, eventId: String?, logScope: String = "default") {
        setState(db, eventIdKey(logScope), eventId.orEmpty())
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
            put("destination_scope", event.destinationScope.ifBlank { "default" })
            put("submitted", if (event.submitted) 1 else 0)
        }
        db.insertWithOnConflict("sync_outbox", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun markOutboxSubmitted(db: SQLiteDatabase, eventId: String, baseRevision: Long? = null) {
        val cv = ContentValues().apply {
            put("submitted", 1)
            if (baseRevision != null) put("base_revision", baseRevision)
        }
        db.update("sync_outbox", cv, "event_id = ?", arrayOf(eventId))
    }

    fun listOutbox(db: SQLiteDatabase, limit: Int = 64, destinationScope: String = "default"): List<SyncOutboxEvent> {
        val out = ArrayList<SyncOutboxEvent>()
        val scope = destinationScope.ifBlank { "default" }
        db.rawQuery(
            """
            SELECT event_id, entity_type, sync_id, book_id, book_sha256, edition_group_id,
                   base_revision, op, payload_json, client_updated_at_ms, created_at_ms, destination_scope, submitted
            FROM sync_outbox
            WHERE destination_scope = ?
            ORDER BY created_at_ms ASC, rowid ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(scope, limit.coerceIn(1, 256).toString()),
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
                        destinationScope = c.getString(11) ?: "default",
                        submitted = c.getInt(12) != 0,
                    ),
                )
            }
        }
        return out
    }

    fun removeOutbox(db: SQLiteDatabase, eventId: String) {
        db.delete("sync_outbox", "event_id = ?", arrayOf(eventId))
    }

    fun removeUnsubmittedOutboxFor(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        destinationScope: String = "default",
    ) {
        val scope = destinationScope.ifBlank { "default" }
        db.delete(
            "sync_outbox",
            "entity_type = ? AND sync_id = ? AND destination_scope = ? AND submitted = 0",
            arrayOf(entityType.wire, syncId, scope),
        )
    }

    fun hasPendingOutboxFor(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        destinationScope: String = "default",
    ): Boolean {
        val scope = destinationScope.ifBlank { "default" }
        db.rawQuery(
            "SELECT 1 FROM sync_outbox WHERE entity_type = ? AND sync_id = ? AND destination_scope = ? LIMIT 1",
            arrayOf(entityType.wire, syncId, scope),
        ).use { c -> return c.moveToFirst() }
    }

    fun saveDeferredEvent(db: SQLiteDatabase, logScope: String, event: SyncRemoteEvent) {
        val cv = ContentValues().apply {
            put("log_scope", logScope.ifBlank { "default" })
            put("server_seq", event.serverSeq)
            put("event_id", event.eventId)
            put("device_id", event.deviceId)
            put("device_label", event.deviceLabel)
            put("entity_type", event.entityType.wire)
            put("sync_id", event.syncId)
            put("book_sha256", event.bookSha256)
            put("edition_group_id", event.editionGroupId)
            put("op", event.op.wire)
            put("revision", event.revision)
            put("client_updated_at_ms", event.clientUpdatedAtMs)
            put("server_received_at_ms", event.serverReceivedAtMs)
            put("payload_json", event.payloadJson)
        }
        db.insertWithOnConflict("sync_deferred_events", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listDeferredEventsForBook(
        db: SQLiteDatabase,
        logScope: String,
        bookSha256: String?,
        editionGroupId: String,
    ): List<SyncRemoteEvent> {
        val out = ArrayList<SyncRemoteEvent>()
        val scope = logScope.ifBlank { "default" }
        val sql = if (!bookSha256.isNullOrBlank()) {
            """
            SELECT server_seq, event_id, device_id, device_label, entity_type, sync_id,
                   book_sha256, edition_group_id, op, revision, client_updated_at_ms, server_received_at_ms, payload_json
            FROM sync_deferred_events
            WHERE log_scope = ? AND (LOWER(book_sha256) = LOWER(?) OR edition_group_id = ?)
            ORDER BY server_seq ASC
            """.trimIndent()
        } else {
            """
            SELECT server_seq, event_id, device_id, device_label, entity_type, sync_id,
                   book_sha256, edition_group_id, op, revision, client_updated_at_ms, server_received_at_ms, payload_json
            FROM sync_deferred_events
            WHERE log_scope = ? AND edition_group_id = ?
            ORDER BY server_seq ASC
            """.trimIndent()
        }
        val args = if (!bookSha256.isNullOrBlank()) arrayOf(scope, bookSha256, editionGroupId) else arrayOf(scope, editionGroupId)
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val type = SyncEntityType.fromWire(c.getString(4)) ?: continue
                val op = SyncOp.fromWire(c.getString(8)) ?: continue
                out.add(
                    SyncRemoteEvent(
                        serverSeq = c.getLong(0),
                        eventId = c.getString(1),
                        deviceId = c.getString(2),
                        deviceLabel = c.getString(3),
                        entityType = type,
                        syncId = c.getString(5),
                        bookSha256 = if (c.isNull(6)) null else c.getString(6),
                        editionGroupId = c.getString(7),
                        op = op,
                        revision = c.getLong(9),
                        clientUpdatedAtMs = c.getLong(10),
                        serverReceivedAtMs = c.getLong(11),
                        payloadJson = c.getString(12),
                    ),
                )
            }
        }
        return out
    }

    fun listDeferredEventsForScope(db: SQLiteDatabase, logScope: String): List<SyncRemoteEvent> {
        val out = ArrayList<SyncRemoteEvent>()
        val scope = logScope.ifBlank { "default" }
        db.rawQuery(
            """
            SELECT server_seq, event_id, device_id, device_label, entity_type, sync_id,
                   book_sha256, edition_group_id, op, revision, client_updated_at_ms, server_received_at_ms, payload_json
            FROM sync_deferred_events
            WHERE log_scope = ?
            ORDER BY server_seq ASC
            """.trimIndent(),
            arrayOf(scope),
        ).use { c ->
            while (c.moveToNext()) {
                val type = SyncEntityType.fromWire(c.getString(4)) ?: continue
                val op = SyncOp.fromWire(c.getString(8)) ?: continue
                out.add(
                    SyncRemoteEvent(
                        serverSeq = c.getLong(0),
                        eventId = c.getString(1),
                        deviceId = c.getString(2),
                        deviceLabel = c.getString(3),
                        entityType = type,
                        syncId = c.getString(5),
                        bookSha256 = if (c.isNull(6)) null else c.getString(6),
                        editionGroupId = c.getString(7),
                        op = op,
                        revision = c.getLong(9),
                        clientUpdatedAtMs = c.getLong(10),
                        serverReceivedAtMs = c.getLong(11),
                        payloadJson = c.getString(12),
                    ),
                )
            }
        }
        return out
    }

    fun resetScopeRevisionsOnRollback(db: SQLiteDatabase, logScope: String) {
        val scope = logScope.ifBlank { "default" }
        ensureScopedPositionRevisionsTable(db)
        ensureEntityRevisionsTable(db)
        db.delete("sync_scoped_position_revisions", "log_scope = ?", arrayOf(scope))
        db.delete("sync_deferred_events", "log_scope = ?", arrayOf(scope))
        db.execSQL("UPDATE annotations SET sync_revision = 0 WHERE sync_id IS NOT NULL AND sync_id != ''")
        db.execSQL("UPDATE bookmarks SET sync_revision = 0 WHERE sync_id IS NOT NULL AND sync_id != ''")
        db.delete("sync_entity_revisions", null, null)
    }

    fun removeDeferredEvent(db: SQLiteDatabase, logScope: String, serverSeq: Long, eventId: String) {
        db.delete(
            "sync_deferred_events",
            "log_scope = ? AND server_seq = ? AND event_id = ?",
            arrayOf(logScope.ifBlank { "default" }, serverSeq.toString(), eventId),
        )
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
        val boundedNote = noteText.take(8192)
        val boundedQuote = quote.take(512)
        db.rawQuery("SELECT id FROM annotations WHERE sync_id = ? LIMIT 1", arrayOf(syncId)).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("book_id", bookId)
                    put("kind", kind.code)
                    put("color_hex", colorHex)
                    put("note_text", boundedNote)
                    put("quote", boundedQuote)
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

    private fun ensureEntityRevisionsTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_entity_revisions (
                entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                revision INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (entity_type, sync_id)
            )
        """)
    }

    private fun ensureScopedPositionRevisionsTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_scoped_position_revisions (
                log_scope TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                revision INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (log_scope, sync_id)
            )
        """)
    }

    /**
     * R408 & R434: Returns the acknowledged revision for the exact wire position [syncId] within
     * [logScope], or 0 if this (logScope, syncId) pair has never been acknowledged.
     * Legacy unscoped rows in sync_entity_revisions are consulted only for the default scope so
     * switching servers or owners never inherits another account's revision.
     */
    fun getPositionRevisionForSyncId(
        db: SQLiteDatabase,
        syncId: String,
        logScope: String = "default",
    ): Long {
        ensureScopedPositionRevisionsTable(db)
        val scope = logScope.ifBlank { "default" }
        db.rawQuery(
            "SELECT revision FROM sync_scoped_position_revisions WHERE log_scope = ? AND sync_id = ?",
            arrayOf(scope, syncId),
        ).use { c -> if (c.moveToFirst()) return c.getLong(0) }
        if (scope != "default") {
            // Allow one-time legacy fallback only if this scope is the sole pre-upgrade cursor.
            val hasScopeCursor = getLastServerSeq(db, scope) > 0L
            val distinctScopes = db.rawQuery(
                "SELECT COUNT(*) FROM sync_meta WHERE key LIKE 'last_server_seq:%'",
                null,
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            if (!hasScopeCursor || distinctScopes > 1L) return 0L
        }
        ensureEntityRevisionsTable(db)
        return db.rawQuery(
            "SELECT revision FROM sync_entity_revisions WHERE entity_type = ? AND sync_id = ?",
            arrayOf(SyncEntityType.POSITION.wire, syncId),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    fun updatePositionRevisionForSyncId(
        db: SQLiteDatabase,
        bookId: String,
        syncId: String,
        revision: Long,
        locatorJson: String?,
        logScope: String = "default",
    ) {
        ensureScopedPositionRevisionsTable(db)
        updateBookPositionSyncRevision(db, bookId, revision, locatorJson)
        val scope = logScope.ifBlank { "default" }
        val cv = ContentValues().apply {
            put("log_scope", scope)
            put("sync_id", syncId)
            put("revision", revision)
        }
        db.insertWithOnConflict("sync_scoped_position_revisions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (scope == "default") {
            ensureEntityRevisionsTable(db)
            val legacyCv = ContentValues().apply {
                put("entity_type", SyncEntityType.POSITION.wire)
                put("sync_id", syncId)
                put("revision", revision)
                put("deleted", 0)
            }
            db.insertWithOnConflict("sync_entity_revisions", null, legacyCv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    /**
     * R409: Durably records the acknowledged deletion revision for [syncId] independently of the
     * physically deleted bookmark/annotation row so replayed older upserts cannot resurrect it.
     */
    fun recordDeletedEntityRevision(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        revision: Long,
    ) {
        ensureEntityRevisionsTable(db)
        val existing = getDeletedEntityRevision(db, entityType, syncId)
        val effective = maxOf(existing, revision)
        val cv = ContentValues().apply {
            put("entity_type", entityType.wire)
            put("sync_id", syncId)
            put("revision", effective)
            put("deleted", 1)
        }
        db.insertWithOnConflict("sync_entity_revisions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getDeletedEntityRevision(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
    ): Long {
        ensureEntityRevisionsTable(db)
        return db.rawQuery(
            "SELECT revision FROM sync_entity_revisions WHERE entity_type = ? AND sync_id = ? AND deleted = 1",
            arrayOf(entityType.wire, syncId),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }
}
