package com.holos.reader.epub

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.holos.reader.remote.SyncConflictRecord
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncOp
import com.holos.reader.remote.SyncOutboxEvent
import com.holos.reader.remote.SyncRemoteEvent
import com.holos.reader.remote.SyncWireCodec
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
                created_at_ms INTEGER NOT NULL,
                destination_scope TEXT NOT NULL DEFAULT 'default'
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
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_scoped_entity_revisions (
                log_scope TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL,
                revision INTEGER NOT NULL,
                deleted INTEGER NOT NULL,
                PRIMARY KEY (log_scope, entity_type, sync_id)
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_removed_books (
                book_sha256 TEXT PRIMARY KEY,
                removed_at_ms INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_pending_rehydration (
                log_scope TEXT NOT NULL,
                book_sha256 TEXT NOT NULL,
                PRIMARY KEY (log_scope, book_sha256)
            )
        """)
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
        if ("sync_owner_scope" !in bmCols) db.execSQL("ALTER TABLE bookmarks ADD COLUMN sync_owner_scope TEXT")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_bm_sync_owner ON bookmarks(sync_owner_scope, sync_id)")

        val annCols = cols("annotations")
        if ("sync_id" !in annCols) db.execSQL("ALTER TABLE annotations ADD COLUMN sync_id TEXT")
        if ("sync_revision" !in annCols) db.execSQL("ALTER TABLE annotations ADD COLUMN sync_revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ann_sync_id ON annotations(sync_id)")
        if ("sync_owner_scope" !in annCols) db.execSQL("ALTER TABLE annotations ADD COLUMN sync_owner_scope TEXT")
        if ("sync_owner_proven" !in annCols) db.execSQL("ALTER TABLE annotations ADD COLUMN sync_owner_proven INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_ann_sync_owner ON annotations(sync_owner_scope, sync_id)")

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
        if (outboxCols.isNotEmpty() && "parked_for_recovery" !in outboxCols) {
            db.execSQL("ALTER TABLE sync_outbox ADD COLUMN parked_for_recovery INTEGER NOT NULL DEFAULT 0")
        }
        if (outboxCols.isNotEmpty()) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_outbox_scope ON sync_outbox(destination_scope, parked_for_recovery)")
        }
        val conflictCols = cols("sync_conflicts")
        if (conflictCols.isNotEmpty() && "destination_scope" !in conflictCols) {
            db.execSQL("ALTER TABLE sync_conflicts ADD COLUMN destination_scope TEXT NOT NULL DEFAULT 'default'")
        }
        if (conflictCols.isNotEmpty() && "blocks_push" !in conflictCols) {
            db.execSQL("ALTER TABLE sync_conflicts ADD COLUMN blocks_push INTEGER NOT NULL DEFAULT 0")
        }
        if (conflictCols.isNotEmpty()) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_conflicts_scope ON sync_conflicts(destination_scope, entity_type, sync_id, resolved, blocks_push)")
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

    internal fun <T> inTransaction(db: SQLiteDatabase, block: () -> T): T {
        if (db.inTransaction()) return block()
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    fun savePullCheckpoint(db: SQLiteDatabase, logScope: String, seq: Long, eventId: String) {
        inTransaction(db) {
            setLastServerSeq(db, seq, logScope)
            setLastServerEventId(db, eventId, logScope)
        }
    }

    fun getPushAnchor(db: SQLiteDatabase, logScope: String): Pair<Long, String>? {
        val value = getState(db, "last_own_event:$logScope") ?: return null
        val sep = value.indexOf(':')
        if (sep <= 0) return null
        return (value.substring(0, sep).toLongOrNull() ?: return null) to value.substring(sep + 1)
    }

    fun savePushAnchor(db: SQLiteDatabase, logScope: String, seq: Long, eventId: String) {
        if (seq > maxOf(getLastServerSeq(db, logScope), getPushAnchor(db, logScope)?.first ?: 0L)) {
            setState(db, "last_own_event:$logScope", "$seq:$eventId")
        }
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
        db.insertOrThrow("sync_outbox", null, cv)
    }

    internal fun rebaseUnsubmittedOutbox(db: SQLiteDatabase, eventId: String, baseRevision: Long) {
        db.update(
            "sync_outbox", ContentValues().apply { put("base_revision", baseRevision) },
            "event_id = ? AND submitted = 0", arrayOf(eventId),
        )
    }

    fun markOutboxSubmitted(db: SQLiteDatabase, eventId: String, baseRevision: Long? = null) {
        val cv = ContentValues().apply {
            put("submitted", 1)
            if (baseRevision != null) put("base_revision", baseRevision)
        }
        db.update("sync_outbox", cv, "event_id = ?", arrayOf(eventId))
    }

    fun listOutbox(db: SQLiteDatabase, limit: Int = 64, destinationScope: String = "default"): List<SyncOutboxEvent> =
        listOutboxRows(
            db, "destination_scope = ? AND parked_for_recovery = 0",
            arrayOf(destinationScope.ifBlank { "default" }), limit.coerceIn(1, 256),
        )

    internal fun parkOutbox(db: SQLiteDatabase, eventId: String) {
        db.execSQL("UPDATE sync_outbox SET parked_for_recovery = 1 WHERE event_id = ?", arrayOf(eventId))
    }

    /** Isolates an oversized outbox row from batch selection without altering its ID or bytes (#691). */
    internal fun isolateOversizedOutbox(db: SQLiteDatabase, eventId: String) {
        db.execSQL("UPDATE sync_outbox SET parked_for_recovery = 3 WHERE event_id = ?", arrayOf(eventId))
    }

    internal fun listIsolatedOversizedOutbox(db: SQLiteDatabase, scope: String): List<SyncOutboxEvent> =
        listOutboxRows(db, "destination_scope = ? AND parked_for_recovery = 3", arrayOf(scope))

    internal fun listParkedOutbox(db: SQLiteDatabase, scope: String): List<SyncOutboxEvent> =
        listOutboxRows(db, "destination_scope = ? AND parked_for_recovery = 1", arrayOf(scope))

    internal fun hasParkedOutboxFor(db: SQLiteDatabase, type: SyncEntityType, syncId: String, scope: String): Boolean =
        db.rawQuery(
            """SELECT 1 FROM sync_outbox WHERE destination_scope = ? AND parked_for_recovery = 1
               AND entity_type = ? AND sync_id = ? LIMIT 1""",
            arrayOf(scope, type.wire, syncId),
        ).use { it.moveToFirst() }

    internal fun rebuildThrough(db: SQLiteDatabase, scope: String): Long? =
        getState(db, "log_rebuild_through:$scope")?.toLongOrNull()

    internal fun startLogRebuild(
        db: SQLiteDatabase,
        scope: String,
        archivePending: Boolean,
        divergent: Boolean = false,
    ): Boolean = inTransaction(db) {
        val cursor = getLastServerSeq(db, scope)
        if (!divergent && !hasUnverifiedBaseline(db, scope)) return@inTransaction false
        val historicalThrough = maxOf(cursor, getPushAnchor(db, scope)?.first ?: 0L, rebuildThrough(db, scope) ?: 0L)
        if (!archivePending && listOutbox(db, 1, scope).isNotEmpty()) return@inTransaction false

        if (archivePending) {
            db.execSQL(
                "UPDATE sync_outbox SET parked_for_recovery = 1 WHERE destination_scope = ? AND parked_for_recovery = 0",
                arrayOf(scope),
            )
        }
        // Old deferred rows may belong to an abandoned history. The authenticated full replay
        // below is the only source for the new revisions, cursor, and missing/pending events.
        db.delete("sync_scoped_position_revisions", "log_scope = ?", arrayOf(scope))
        db.delete("sync_scoped_entity_revisions", "log_scope = ?", arrayOf(scope))
        if (divergent) {
            db.execSQL("UPDATE annotations SET sync_revision = 0, sync_owner_proven = 0 WHERE sync_owner_scope = ?", arrayOf(scope))
            db.execSQL("UPDATE bookmarks SET sync_revision = 0 WHERE sync_owner_scope = ?", arrayOf(scope))
        }
        db.delete("sync_deferred_events", "log_scope = ?", arrayOf(scope))
        db.delete("sync_state", "key = ?", arrayOf("last_own_event:$scope"))
        setLastServerSeq(db, 0L, scope)
        setLastServerEventId(db, null, scope)
        setState(db, "log_rebuild_through:$scope", historicalThrough.toString())
        true
    }

    internal fun finishLogRebuild(db: SQLiteDatabase, scope: String) {
        db.execSQL(
            "UPDATE sync_outbox SET parked_for_recovery = 2 WHERE destination_scope = ? AND parked_for_recovery = 1",
            arrayOf(scope),
        )
        db.delete("sync_state", "key = ?", arrayOf("log_rebuild_through:$scope"))
    }

    private fun listOutboxRows(
        db: SQLiteDatabase,
        filter: String,
        args: Array<String>,
        limit: Int = -1,
    ): List<SyncOutboxEvent> {
        val out = ArrayList<SyncOutboxEvent>()
        db.rawQuery(
            """
            SELECT event_id, entity_type, sync_id, book_id, book_sha256, edition_group_id,
                   base_revision, op, payload_json, client_updated_at_ms, created_at_ms, destination_scope, submitted
            FROM sync_outbox
            WHERE $filter
            ORDER BY rowid ASC
            LIMIT $limit
            """.trimIndent(),
            args,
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

    internal fun outboxForEntity(db: SQLiteDatabase, event: SyncOutboxEvent): List<SyncOutboxEvent> =
        listOutboxRows(
            db,
            "destination_scope = ? AND entity_type = ? AND sync_id = ? AND parked_for_recovery = 0",
            arrayOf(event.destinationScope, event.entityType.wire, event.syncId),
        )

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
            "entity_type = ? AND sync_id = ? AND destination_scope = ? AND submitted = 0 AND parked_for_recovery = 0",
            arrayOf(entityType.wire, syncId, scope),
        )
    }

    internal fun hasUnverifiedBaseline(db: SQLiteDatabase, scope: String): Boolean {
        if (rebuildThrough(db, scope) != null || getLastServerEventId(db, scope) != null) return false
        if (getLastServerSeq(db, scope) > 0L) return true
        if (getPushAnchor(db, scope) != null) return false
        // An upgraded device may have stored a positive base after a push whose cursor
        // was still zero. The revision alone does not authenticate that history either.
        return db.rawQuery(
            """SELECT 1 FROM sync_outbox WHERE destination_scope = ? AND parked_for_recovery = 0
               AND base_revision > 0 LIMIT 1""",
            arrayOf(scope),
        ).use { it.moveToFirst() }
    }

    internal fun requiresReadingSync(db: SQLiteDatabase, scope: String): Boolean =
        listOutbox(db, 1, scope).isNotEmpty() || rebuildThrough(db, scope) != null ||
            hasUnverifiedBaseline(db, scope) || hasPendingBookRehydration(db, scope)

    private fun ensureRehydrationTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_removed_books (
                book_sha256 TEXT PRIMARY KEY,
                removed_at_ms INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sync_pending_rehydration (
                log_scope TEXT NOT NULL,
                book_sha256 TEXT NOT NULL,
                PRIMARY KEY (log_scope, book_sha256)
            )
        """)
    }

    internal fun markBooksRemovedForSync(
        db: SQLiteDatabase,
        shas: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        ensureRehydrationTables(db)
        for (raw in shas) {
            val sha = raw.trim().lowercase(java.util.Locale.ROOT)
            if (sha.isEmpty()) continue
            db.execSQL(
                "INSERT OR REPLACE INTO sync_removed_books(book_sha256, removed_at_ms) VALUES (?, ?)",
                arrayOf<Any>(sha, nowMs),
            )
        }
    }

    internal fun resolveBookConflicts(db: SQLiteDatabase, bookId: String) {
        db.execSQL("UPDATE sync_conflicts SET resolved = 1 WHERE book_id = ? AND resolved = 0", arrayOf(bookId))
    }

    internal fun onBookImportedCheckRehydrate(db: SQLiteDatabase, bookSha256: String) {
        val sha = bookSha256.trim().lowercase(java.util.Locale.ROOT)
        if (sha.isEmpty()) return
        ensureRehydrationTables(db)
        inTransaction(db) {
            val wasRemoved = db.rawQuery(
                "SELECT 1 FROM sync_removed_books WHERE book_sha256 = ? LIMIT 1",
                arrayOf(sha),
            ).use { it.moveToFirst() }
            if (!wasRemoved) return@inTransaction
            db.rawQuery(
                "SELECT key, value FROM sync_state WHERE key = 'last_server_seq' OR key LIKE 'last_server_seq:%'",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val seq = c.getString(1)?.toLongOrNull() ?: 0L
                    if (seq <= 0L) continue
                    val key = c.getString(0)
                    val scope = if (key == "last_server_seq") "default" else key.removePrefix("last_server_seq:")
                    if (scope.isNotBlank()) {
                        db.execSQL(
                            "INSERT OR IGNORE INTO sync_pending_rehydration(log_scope, book_sha256) VALUES (?, ?)",
                            arrayOf<Any>(scope, sha),
                        )
                    }
                }
            }
            // R660: Also schedule restoration for scopes with pending annotation/bookmark outbox
            // writes for this exact SHA even before the first positive sync checkpoint exists.
            db.rawQuery(
                """SELECT DISTINCT destination_scope FROM sync_outbox
                   WHERE LOWER(TRIM(COALESCE(book_sha256, ''))) = ?
                     AND entity_type IN (?, ?)
                     AND parked_for_recovery = 0""",
                arrayOf(sha, SyncEntityType.ANNOTATION.wire, SyncEntityType.BOOKMARK.wire),
            ).use { c ->
                while (c.moveToNext()) {
                    val scope = c.getString(0)?.trim().orEmpty()
                    if (scope.isNotBlank()) {
                        db.execSQL(
                            "INSERT OR IGNORE INTO sync_pending_rehydration(log_scope, book_sha256) VALUES (?, ?)",
                            arrayOf<Any>(scope, sha),
                        )
                    }
                }
            }
            // R665: Also schedule restoration for scopes with a positive last_own_event:<scope>
            // push anchor even when the first pull never succeeded (absent/zero pull checkpoint).
            db.rawQuery(
                "SELECT key, value FROM sync_state WHERE key LIKE 'last_own_event:%'",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0) ?: continue
                    val value = c.getString(1) ?: continue
                    val seq = value.substringBefore(':').toLongOrNull() ?: 0L
                    if (seq <= 0L) continue
                    val scope = key.removePrefix("last_own_event:").trim()
                    if (scope.isNotBlank()) {
                        db.execSQL(
                            "INSERT OR IGNORE INTO sync_pending_rehydration(log_scope, book_sha256) VALUES (?, ?)",
                            arrayOf<Any>(scope, sha),
                        )
                    }
                }
            }
            db.delete("sync_removed_books", "book_sha256 = ?", arrayOf(sha))
        }
    }

    internal fun listPendingBookRehydrationShas(db: SQLiteDatabase, logScope: String): Set<String> {
        ensureRehydrationTables(db)
        val out = LinkedHashSet<String>()
        db.rawQuery(
            "SELECT book_sha256 FROM sync_pending_rehydration WHERE log_scope = ?",
            arrayOf(logScope),
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    internal fun hasPendingBookRehydration(db: SQLiteDatabase, logScope: String): Boolean {
        ensureRehydrationTables(db)
        return db.rawQuery(
            "SELECT 1 FROM sync_pending_rehydration WHERE log_scope = ? LIMIT 1",
            arrayOf(logScope),
        ).use { it.moveToFirst() }
    }

    internal fun clearPendingBookRehydration(db: SQLiteDatabase, logScope: String, bookSha256: String) {
        val sha = bookSha256.trim().lowercase(java.util.Locale.ROOT)
        if (sha.isEmpty()) return
        ensureRehydrationTables(db)
        db.delete("sync_pending_rehydration", "log_scope = ? AND book_sha256 = ?", arrayOf(logScope, sha))
    }

    fun hasPendingOutboxFor(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        destinationScope: String = "default",
    ): Boolean {
        val scope = destinationScope.ifBlank { "default" }
        db.rawQuery(
            """SELECT 1 FROM sync_outbox WHERE entity_type = ? AND sync_id = ? AND destination_scope = ?
               AND parked_for_recovery = 0 LIMIT 1""",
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
        db.insertWithOnConflict("sync_deferred_events", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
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
            put("destination_scope", conflict.destinationScope.ifBlank { "default" })
            put("blocks_push", if (conflict.blocksPush) 1 else 0)
        }
        return db.insertOrThrow("sync_conflicts", null, cv)
    }

    private const val CONFLICT_COLUMNS = """
        id, entity_type, sync_id, book_id, local_json, remote_json, remote_device_label,
        remote_updated_at_ms, server_revision, resolved, created_at_ms, destination_scope, blocks_push
    """

    private fun Cursor.readConflict(): SyncConflictRecord? {
        val type = SyncEntityType.fromWire(getString(1)) ?: return null
        return SyncConflictRecord(
            id = getLong(0),
            entityType = type,
            syncId = getString(2),
            bookId = getString(3),
            localJson = getString(4),
            remoteJson = getString(5),
            remoteDeviceLabel = getString(6),
            remoteUpdatedAtMs = getLong(7),
            serverRevision = getLong(8),
            resolved = getInt(9) != 0,
            createdAtMs = getLong(10),
            destinationScope = getString(11)?.ifBlank { "default" } ?: "default",
            blocksPush = getInt(12) != 0,
        )
    }

    fun listUnresolvedConflicts(db: SQLiteDatabase): List<SyncConflictRecord> {
        val out = ArrayList<SyncConflictRecord>()
        db.rawQuery(
            "SELECT $CONFLICT_COLUMNS FROM sync_conflicts WHERE resolved = 0 ORDER BY created_at_ms ASC, id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) c.readConflict()?.let(out::add)
        }
        return out
    }

    fun updateConflictLocalIntent(db: SQLiteDatabase, conflictId: Long, localJson: String) {
        db.update(
            "sync_conflicts", ContentValues().apply { put("local_json", localJson) },
            "id = ? AND resolved = 0", arrayOf(conflictId.toString()),
        )
    }

    fun blockingConflictId(db: SQLiteDatabase, entityType: SyncEntityType, syncId: String, scope: String): Long? =
        db.rawQuery(
            """SELECT id FROM sync_conflicts WHERE destination_scope = ? AND entity_type = ?
               AND sync_id = ? AND resolved = 0 AND blocks_push = 1 ORDER BY server_revision DESC, id DESC LIMIT 1""",
            arrayOf(scope, entityType.wire, syncId),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    internal fun findUnresolvedConflict(db: SQLiteDatabase, conflictId: Long): SyncConflictRecord? =
        db.rawQuery(
            "SELECT $CONFLICT_COLUMNS FROM sync_conflicts WHERE id = ? AND resolved = 0",
            arrayOf(conflictId.toString()),
        ).use { c -> if (c.moveToFirst()) c.readConflict() else null }

    internal fun findLatestConflict(
        db: SQLiteDatabase, entityType: SyncEntityType, syncId: String, destinationScope: String,
    ): SyncConflictRecord? =
        db.rawQuery(
            """
            SELECT $CONFLICT_COLUMNS FROM sync_conflicts
            WHERE entity_type = ? AND sync_id = ? AND destination_scope = ? AND resolved = 0
            ORDER BY server_revision DESC, id DESC LIMIT 1
            """.trimIndent(),
            arrayOf(entityType.wire, syncId, destinationScope),
        ).use { c -> if (c.moveToFirst()) c.readConflict() else null }

    fun markConflictResolved(db: SQLiteDatabase, conflictId: Long) {
        val cv = ContentValues().apply { put("resolved", 1) }
        check(db.update("sync_conflicts", cv, "id = ? AND resolved = 0", arrayOf(conflictId.toString())) == 1)
    }

    internal fun setAnnotationOversizedBytes(db: SQLiteDatabase, scope: String, syncId: String, payloadBytes: Int?) {
        val key = "oversized_ann:$scope:$syncId"
        if (payloadBytes == null) {
            db.delete("sync_state", "key = ?", arrayOf(key))
        } else {
            setState(db, key, payloadBytes.toString())
        }
    }

    internal fun getAnnotationOversizedBytes(db: SQLiteDatabase, scope: String, syncId: String): Int? =
        getState(db, "oversized_ann:$scope:$syncId")?.toIntOrNull()

    internal fun setBookmarkOversizedBytes(db: SQLiteDatabase, scope: String, syncId: String, payloadBytes: Int?) {
        val key = "oversized_bm:$scope:$syncId"
        if (payloadBytes == null) {
            db.delete("sync_state", "key = ?", arrayOf(key))
        } else {
            setState(db, key, payloadBytes.toString())
        }
    }

    internal fun getBookmarkOversizedBytes(db: SQLiteDatabase, scope: String, syncId: String): Int? =
        getState(db, "oversized_bm:$scope:$syncId")?.toIntOrNull()

    internal fun getOversizedBookmarkIdsForBook(
        db: SQLiteDatabase,
        bookId: String,
        scope: String? = null,
    ): Set<Long> {
        val out = HashSet<Long>()
        val scopeFilter = if (scope.isNullOrBlank()) "" else " AND b.sync_owner_scope = ?"
        val args = if (scope.isNullOrBlank()) arrayOf(bookId) else arrayOf(bookId, scope)
        db.rawQuery(
            """
            SELECT b.id FROM bookmarks b
            INNER JOIN sync_state s
              ON s.key = ('oversized_bm:' || b.sync_owner_scope || ':' || b.sync_id)
            WHERE b.book_id = ? AND b.sync_owner_scope IS NOT NULL AND b.sync_id IS NOT NULL$scopeFilter
            """.trimIndent(),
            args,
        ).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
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
            "SELECT sync_revision FROM bookmarks WHERE sync_id = ? AND sync_owner_scope IS NULL LIMIT 1",
            arrayOf(syncId),
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun updateBookmarkSyncRevision(db: SQLiteDatabase, syncId: String, revision: Long) {
        val cv = ContentValues().apply { put("sync_revision", revision) }
        db.update("bookmarks", cv, "sync_id = ? AND sync_owner_scope IS NULL", arrayOf(syncId))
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
        ownerScope: String? = null,
    ): Long {
        db.rawQuery("SELECT id FROM bookmarks WHERE ${bindingFilter(ownerScope)} LIMIT 1", bindingArgs(syncId, ownerScope)).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("book_id", bookId)
                    put("chapter_idx", chapterIndex)
                    put("block_idx", blockIndex)
                    put("excerpt", PublicationLocatorResolver.safePrefix(excerpt, 256))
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
            put("excerpt", PublicationLocatorResolver.safePrefix(excerpt, 256))
            put("created_at", createdAtMs)
            put("locator_json", locatorJson)
            put("sync_id", syncId)
            put("sync_revision", revision)
            put("sync_owner_scope", ownerScope)
        }
        return db.insertOrThrow("bookmarks", null, cv)
    }

    fun deleteBookmarkBySyncId(db: SQLiteDatabase, syncId: String, ownerScope: String? = null): Int =
        db.delete("bookmarks", bindingFilter(ownerScope), bindingArgs(syncId, ownerScope))

    internal fun hasBookmarkBySyncId(db: SQLiteDatabase, syncId: String, scope: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM bookmarks WHERE ${bindingFilter(scope)} LIMIT 1",
            bindingArgs(syncId, scope),
        ).use { it.moveToFirst() }

    internal fun findBookIdBySyncId(
        db: SQLiteDatabase,
        type: SyncEntityType,
        syncId: String,
        scope: String,
    ): String? {
        val table = when (type) {
            SyncEntityType.ANNOTATION -> "annotations"
            SyncEntityType.BOOKMARK -> "bookmarks"
            SyncEntityType.POSITION -> return null
        }
        return db.rawQuery(
            "SELECT book_id FROM $table WHERE ${bindingFilter(scope)} LIMIT 1",
            bindingArgs(syncId, scope),
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    }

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
            "SELECT sync_revision FROM annotations WHERE sync_id = ? AND sync_owner_scope IS NULL LIMIT 1",
            arrayOf(syncId),
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }
    fun updateAnnotationSyncRevision(db: SQLiteDatabase, syncId: String, revision: Long) {
        val cv = ContentValues().apply { put("sync_revision", revision) }
        db.update("annotations", cv, "sync_id = ? AND sync_owner_scope IS NULL", arrayOf(syncId))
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
        ownerScope: String? = null,
        createdAtMs: Long = updatedAtMs,
    ): Long {
        db.rawQuery("SELECT id FROM annotations WHERE ${bindingFilter(ownerScope)} LIMIT 1", bindingArgs(syncId, ownerScope)).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("book_id", bookId)
                    put("kind", kind.code)
                    put("color_hex", colorHex)
                    put("note_text", noteText)
                    put("quote", AnnotationQuoteRecovery.recoverFullQuote(quote, startOffset, endOffset, locatorJson))
                    put("spine_idx", spineIndex)
                    put("block_idx", blockIndex)
                    put("start_offset", startOffset)
                    put("end_offset", endOffset)
                    put("locator_json", locatorJson)
                    put("updated_at", updatedAtMs)
                    put("sync_revision", revision)
                    if (ownerScope != null && revision > 0L) put("sync_owner_proven", 1)
                }
                db.update("annotations", cv, "id = ?", arrayOf(id.toString()))
                return id
            }
        }
        val cv = ContentValues().apply {
            put("book_id", bookId)
            put("kind", kind.code)
            put("color_hex", colorHex)
            put("note_text", noteText)
            put("quote", AnnotationQuoteRecovery.recoverFullQuote(quote, startOffset, endOffset, locatorJson))
            put("spine_idx", spineIndex)
            put("block_idx", blockIndex)
            put("start_offset", startOffset)
            put("end_offset", endOffset)
            put("locator_json", locatorJson)
            put("created_at", createdAtMs.takeIf { it > 0L } ?: updatedAtMs)
            put("updated_at", updatedAtMs)
            put("sync_id", syncId)
            put("sync_revision", revision)
            put("sync_owner_scope", ownerScope)
            if (ownerScope != null && revision > 0L) put("sync_owner_proven", 1)
        }
        return db.insertOrThrow("annotations", null, cv)
    }

    fun deleteAnnotationBySyncId(db: SQLiteDatabase, syncId: String, ownerScope: String? = null): Int =
        db.delete("annotations", bindingFilter(ownerScope), bindingArgs(syncId, ownerScope))

    internal fun getAnnotationBySyncId(db: SQLiteDatabase, syncId: String, scope: String): BookAnnotation? {
        db.rawQuery(
            """
            SELECT id, book_id, kind, color_hex, note_text, quote, spine_idx, block_idx,
                   start_offset, end_offset, locator_json, created_at, updated_at
            FROM annotations WHERE ${bindingFilter(scope)} LIMIT 1
            """.trimIndent(),
            bindingArgs(syncId, scope),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return BookAnnotation(
                id = c.getLong(0),
                bookId = c.getString(1),
                kind = AnnotationKind.fromCode(c.getString(2)),
                colorHex = c.getString(3),
                noteText = c.getString(4),
                quote = AnnotationQuoteRecovery.recoverFullQuote(c.getString(5), c.getInt(8), c.getInt(9), if (c.isNull(10)) null else c.getString(10)),
                spineIndex = c.getInt(6),
                blockIndex = c.getInt(7),
                startOffset = c.getInt(8),
                endOffset = c.getInt(9),
                locatorJson = if (c.isNull(10)) null else c.getString(10),
                createdAtMs = c.getLong(11),
                updatedAtMs = c.getLong(12),
            )
        }
    }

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

    // Legacy unscoped revisions have no owner proof, even if only one cursor presently exists.
    fun getPositionRevisionForSyncId(db: SQLiteDatabase, syncId: String, logScope: String = "default"): Long =
        db.rawQuery(
            "SELECT revision FROM sync_scoped_position_revisions WHERE log_scope = ? AND sync_id = ?",
            arrayOf(logScope, syncId),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    fun updatePositionRevisionForSyncId(
        db: SQLiteDatabase,
        bookId: String,
        syncId: String,
        revision: Long,
        locatorJson: String?,
        logScope: String = "default",
    ) {
        updateBookPositionSyncRevision(db, bookId, revision, locatorJson)
        recordScopedPositionRevision(db, syncId, revision, logScope)
    }

    fun recordScopedPositionRevision(db: SQLiteDatabase, syncId: String, revision: Long, logScope: String) {
        db.execSQL(
            "INSERT OR IGNORE INTO sync_scoped_position_revisions(log_scope, sync_id, revision) VALUES (?, ?, ?)",
            arrayOf<Any>(logScope, syncId, revision),
        )
        db.execSQL(
            "UPDATE sync_scoped_position_revisions SET revision = ? WHERE log_scope = ? AND sync_id = ? AND revision < ?",
            arrayOf<Any>(revision, logScope, syncId, revision),
        )
    }

    fun getScopedEntityRevision(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        logScope: String,
        deletedOnly: Boolean = false,
    ): Long {
        val filter = if (deletedOnly) " AND deleted = 1" else ""
        return db.rawQuery(
            "SELECT revision FROM sync_scoped_entity_revisions WHERE log_scope = ? AND entity_type = ? AND sync_id = ?$filter",
            arrayOf(logScope, entityType.wire, syncId),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    internal fun isScopedEntityTombstoned(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        logScope: String,
        minRevision: Long,
    ): Boolean = db.rawQuery(
        """SELECT 1 FROM sync_scoped_entity_revisions
           WHERE log_scope = ? AND entity_type = ? AND sync_id = ? AND deleted = 1 AND revision >= ?
           LIMIT 1""",
        arrayOf(logScope, entityType.wire, syncId, minRevision.toString()),
    ).use { it.moveToFirst() }

    fun acknowledgeScopedRow(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        scope: String,
        revision: Long,
    ) {
        val cv = ContentValues().apply {
            put("sync_revision", revision)
            if (entityType == SyncEntityType.ANNOTATION) put("sync_owner_proven", 1)
        }
        db.update(
            tableFor(entityType), cv, "sync_owner_scope = ? AND sync_id = ? AND sync_revision <= ?",
            arrayOf(scope, syncId, revision.toString()),
        )
    }

    fun recordScopedEntityRevision(
        db: SQLiteDatabase,
        entityType: SyncEntityType,
        syncId: String,
        logScope: String,
        revision: Long,
        deleted: Boolean,
    ) {
        val tombstone = if (deleted) 1 else 0
        db.execSQL(
            """INSERT OR IGNORE INTO sync_scoped_entity_revisions(log_scope, entity_type, sync_id, revision, deleted)
               VALUES (?, ?, ?, ?, ?)""",
            arrayOf<Any>(logScope, entityType.wire, syncId, revision, tombstone),
        )
        db.execSQL(
            """UPDATE sync_scoped_entity_revisions SET revision = ?, deleted = ?
               WHERE log_scope = ? AND entity_type = ? AND sync_id = ? AND revision < ?""",
            arrayOf<Any>(revision, tombstone, logScope, entityType.wire, syncId, revision),
        )
    }

    private fun tableFor(entityType: SyncEntityType): String = when (entityType) {
        SyncEntityType.ANNOTATION -> "annotations"
        SyncEntityType.BOOKMARK -> "bookmarks"
        SyncEntityType.POSITION -> error("Positions have no local sync binding")
    }

    /** On a local edit only, bind an unlinked row under a fresh ID. Never bind a legacy ID by guessing its owner. */
    fun ensureScopedEntityId(db: SQLiteDatabase, entityType: SyncEntityType, id: Long, scope: String): String? {
        val table = tableFor(entityType)
        val proof = if (entityType == SyncEntityType.ANNOTATION) "sync_owner_proven" else "1"
        db.rawQuery("SELECT sync_id, sync_owner_scope, $proof FROM $table WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            val owner = c.getString(1)
            if (owner != null) {
                val syncId = c.getString(0) ?: return null
                return syncId.takeIf {
                    owner == scope && canEditBinding(db, entityType, syncId, scope, c.getInt(2) == 1)
                }
            }
            // Legacy linked rows are not proof of a binding. Keep those rows local.
            if (!c.getString(0).isNullOrBlank()) return null
        }
        val prefix = if (entityType == SyncEntityType.ANNOTATION) "ann-" else "bm-"
        val syncId = prefix + UUID.randomUUID().toString()
        val updated = db.update(
            table,
            ContentValues().apply {
                put("sync_id", syncId)
                put("sync_owner_scope", scope)
                put("sync_revision", 0)
            },
            "id = ? AND sync_owner_scope IS NULL AND (sync_id IS NULL OR sync_id = '')",
            arrayOf(id.toString()),
        )
        return syncId.takeIf { updated == 1 }
    }

    fun getBoundEntityId(db: SQLiteDatabase, entityType: SyncEntityType, id: Long, scope: String): String? {
        val proof = if (entityType == SyncEntityType.ANNOTATION) "sync_owner_proven" else "1"
        return db.rawQuery(
            "SELECT sync_id, $proof FROM ${tableFor(entityType)} WHERE id = ? AND sync_owner_scope = ?",
            arrayOf(id.toString(), scope),
        ).use { c ->
            if (!c.moveToFirst()) return null
            val syncId = c.getString(0) ?: return null
            syncId.takeIf { canEditBinding(db, entityType, syncId, scope, c.getInt(1) == 1) }
        }
    }

    private fun canEditBinding(db: SQLiteDatabase, type: SyncEntityType, syncId: String, scope: String, proven: Boolean): Boolean =
        proven || hasPendingOutboxFor(db, type, syncId, scope) || blockingConflictId(db, type, syncId, scope) != null ||
            (type == SyncEntityType.ANNOTATION && getAnnotationOversizedBytes(db, scope, syncId) != null) ||
            (type == SyncEntityType.BOOKMARK && getBookmarkOversizedBytes(db, scope, syncId) != null) ||
            (rebuildThrough(db, scope) != null && hasParkedOutboxFor(db, type, syncId, scope))

    private fun bindingFilter(ownerScope: String?): String =
        if (ownerScope == null) "sync_id = ? AND sync_owner_scope IS NULL" else "sync_id = ? AND sync_owner_scope = ?"

    private fun bindingArgs(syncId: String, ownerScope: String?): Array<String> =
        if (ownerScope == null) arrayOf(syncId) else arrayOf(syncId, ownerScope)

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
