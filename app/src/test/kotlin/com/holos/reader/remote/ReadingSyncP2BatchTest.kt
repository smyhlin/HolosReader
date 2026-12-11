package com.holos.reader.remote

import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Regression suite for P2 Reading Sync reliability batch:
 * #463, #450, #434, #447, #446, #438, #437, #435.
 */
class ReadingSyncP2BatchTest {

    private class FullScopedMemoryStore : SyncBookStore {
        val books = LinkedHashMap<String, SyncBookRef>()
        val progress = LinkedHashMap<String, Pair<Int, Int>>()
        val posRevsByScope = LinkedHashMap<Pair<String, String>, Long>()
        val seqByScope = LinkedHashMap<String, Long>()
        val genByScope = LinkedHashMap<String, Long>()
        val eventIdByScope = LinkedHashMap<String, String?>()
        val pushAnchorByScope = HashMap<String, Pair<Long, String>>()
        val pausedScopes = HashSet<String>()
        val rebuildingScopes = HashMap<String, Long>()
        val parkedIds = HashSet<String>()
        val archivedIds = HashSet<String>()
        val outbox = ArrayList<SyncOutboxEvent>()
        val deferred = LinkedHashMap<String, ArrayList<SyncRemoteEvent>>()
        val conflicts = ArrayList<SyncConflictRecord>()
        val deletedRevs = LinkedHashMap<Pair<SyncEntityType, String>, Long>()

        // Annotation table simulation supporting both linked (syncId != null) and unlinked (syncId == null) rows.
        data class StoredAnnotation(
            val id: Long,
            val bookId: String,
            var syncId: String?,
            var revision: Long,
            var kind: AnnotationKind,
            var colorHex: String,
            var noteText: String,
            var quote: String,
            var spineIndex: Int,
            var blockIndex: Int,
            var startOffset: Int,
            var endOffset: Int,
            var locatorJson: String?,
            var updatedAtMs: Long,
        )

        var nextAnnId = 1L
        val annotations = ArrayList<StoredAnnotation>()
        val bookmarks = LinkedHashMap<String, Triple<Int, Int, String>>()
        val bookmarkRevs = LinkedHashMap<String, Long>()

        fun insertLocalAnnotation(
            bookId: String,
            syncId: String? = null,
            revision: Long = 0L,
            kind: AnnotationKind = AnnotationKind.NOTE,
            colorHex: String = "#FDE047",
            noteText: String = "Note",
            quote: String = "Quote",
            spineIndex: Int = 0,
            blockIndex: Int = 1,
            startOffset: Int = 0,
            endOffset: Int = 5,
            locatorJson: String? = null,
        ): BookAnnotation {
            val id = nextAnnId++
            annotations.add(
                StoredAnnotation(
                    id, bookId, syncId, revision, kind, colorHex, noteText, quote,
                    spineIndex, blockIndex, startOffset, endOffset, locatorJson, 1000L,
                ),
            )
            return BookAnnotation(
                id = id,
                bookId = bookId,
                kind = kind,
                colorHex = colorHex,
                noteText = noteText,
                quote = quote,
                spineIndex = spineIndex,
                blockIndex = blockIndex,
                startOffset = startOffset,
                endOffset = endOffset,
                createdAtMs = 1000L,
                updatedAtMs = 1000L,
                locatorJson = locatorJson,
            )
        }

        override fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef? =
            books.values.firstOrNull {
                (!bookSha256.isNullOrBlank() && it.contentSha256 == bookSha256) ||
                    it.editionGroupId == editionGroupId
            }

        override fun loadSpine(bookId: String): List<SpineItem> = emptyList()
        override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> = emptyList()

        override fun getLastServerSeq(): Long = getLastServerSeq("default")
        override fun setLastServerSeq(seq: Long) = setLastServerSeq("default", seq)
        override fun getLastServerSeq(logScope: String): Long = seqByScope[logScope] ?: 0L
        override fun setLastServerSeq(logScope: String, seq: Long) {
            seqByScope[logScope] = seq
        }

        override fun getLastServerGeneration(logScope: String): Long? = genByScope[logScope]
        override fun setLastServerGeneration(logScope: String, generation: Long) {
            genByScope[logScope] = generation
        }

        override fun getLastServerEventId(logScope: String): String? = eventIdByScope[logScope]
        override fun setLastServerEventId(logScope: String, eventId: String?) {
            eventIdByScope[logScope] = eventId
        }

        override fun enqueueOutbox(event: SyncOutboxEvent) {
            outbox.removeAll { it.eventId == event.eventId }
            outbox.add(event)
        }

        override fun listOutbox(limit: Int): List<SyncOutboxEvent> = outbox.take(limit)
        override fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
            outbox.filter { it.destinationScope == destinationScope && it.eventId !in parkedIds }.take(limit)

        override fun removeOutbox(eventId: String) {
            outbox.removeAll { it.eventId == eventId }
        }

        override fun markOutboxSubmitted(eventId: String, baseRevision: Long?) {
            val idx = outbox.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) {
                val cur = outbox[idx]
                outbox[idx] = cur.copy(submitted = true, baseRevision = baseRevision ?: cur.baseRevision)
            }
        }

        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean =
            outbox.any { it.entityType == entityType && it.syncId == syncId }

        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String): Boolean =
            outbox.any {
                it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope && it.eventId !in parkedIds
            }

        override fun removeUnsubmittedOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String) {
            outbox.removeAll {
                it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope &&
                    !it.submitted && it.eventId !in parkedIds
            }
        }

        override fun startLogRebuild(logScope: String, archivePending: Boolean, divergent: Boolean): Boolean {
            val pending = listOutbox(256, logScope)
            if (pending.isNotEmpty() && !archivePending) return false
            for (event in pending) parkOutbox(event.eventId)
            rebuildingScopes[logScope] = maxOf(getLastServerSeq(logScope), pushAnchorByScope[logScope]?.first ?: 0L)
            pushAnchorByScope.remove(logScope)
            deferred.remove(logScope)
            setLastServerSeq(logScope, 0L)
            setLastServerEventId(logScope, null)
            posRevsByScope.keys.removeAll { it.first == logScope }
            if (divergent) {
                // The fixture has unscoped note/bookmark rows but must reset their revision
                // baseline as SQLite does, without discarding the displayed contents.
                for (annotation in annotations) annotation.revision = 0L
                bookmarkRevs.clear()
                deletedRevs.clear()
            }
            return true
        }

        override fun rebuildThrough(logScope: String): Long? = rebuildingScopes[logScope]
        override fun finishLogRebuild(logScope: String) {
            rebuildingScopes.remove(logScope)
            archivedIds.addAll(listParkedOutbox(logScope).map { it.eventId })
        }
        override fun parkOutbox(eventId: String) { parkedIds.add(eventId) }
        override fun listParkedOutbox(logScope: String): List<SyncOutboxEvent> =
            outbox.filter { it.destinationScope == logScope && it.eventId in parkedIds && it.eventId !in archivedIds }
        override fun hasParkedOutboxFor(type: SyncEntityType, syncId: String, logScope: String): Boolean =
            listParkedOutbox(logScope).any { it.entityType == type && it.syncId == syncId }

        override fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) {
            val list = deferred.getOrPut(logScope) { ArrayList() }
            list.removeAll { it.serverSeq == event.serverSeq && it.eventId == event.eventId }
            list.add(event)
        }

        override fun listDeferredEventsForScope(logScope: String): List<SyncRemoteEvent> =
            deferred[logScope]?.toList().orEmpty()

        override fun isLegacyCheckpoint(logScope: String): Boolean =
            getLastServerSeq(logScope) > 0L && getLastServerEventId(logScope) == null

        override fun isRecoveryPaused(logScope: String): Boolean = logScope in pausedScopes
        override fun setRecoveryPaused(logScope: String, paused: Boolean) {
            if (paused) pausedScopes.add(logScope) else pausedScopes.remove(logScope)
        }

        override fun getPushAnchor(logScope: String): Pair<Long, String>? = pushAnchorByScope[logScope]
        override fun savePushAnchor(logScope: String, seq: Long, eventId: String) {
            if (seq > maxOf(getLastServerSeq(logScope), pushAnchorByScope[logScope]?.first ?: 0L)) {
                pushAnchorByScope[logScope] = seq to eventId
            }
        }

        override fun listDeferredEventsForBook(
            logScope: String,
            bookSha256: String?,
            editionGroupId: String,
        ): List<SyncRemoteEvent> =
            deferred[logScope].orEmpty().filter {
                (!bookSha256.isNullOrBlank() && it.bookSha256 == bookSha256) ||
                    it.editionGroupId == editionGroupId
            }.sortedBy { it.serverSeq }

        override fun removeDeferredEvent(logScope: String, serverSeq: Long, eventId: String) {
            deferred[logScope]?.removeAll { it.serverSeq == serverSeq && it.eventId == eventId }
        }

        override fun recordConflict(conflict: SyncConflictRecord): Long {
            val id = conflicts.size + 1L
            conflicts.add(conflict.copy(id = id))
            return id
        }

        override fun listUnresolvedConflicts(): List<SyncConflictRecord> = conflicts.filter { !it.resolved }
        override fun markConflictResolved(conflictId: Long) {
            val idx = conflicts.indexOfFirst { it.id == conflictId }
            if (idx >= 0) conflicts[idx] = conflicts[idx].copy(resolved = true)
        }

        override fun getBookProgress(bookId: String): Pair<Int, Int> = progress[bookId] ?: (0 to 0)
        override fun getBookPositionRevision(bookId: String): Long = 0L
        override fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long =
            getPositionRevisionForSyncId(bookId, syncId, "default")

        override fun getPositionRevisionForSyncId(bookId: String, syncId: String, logScope: String): Long =
            posRevsByScope[logScope to syncId] ?: 0L

        override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) = Unit
        override fun updatePositionRevisionForSyncId(
            bookId: String,
            syncId: String,
            revision: Long,
            locatorJson: String?,
        ) = updatePositionRevisionForSyncId(bookId, syncId, revision, locatorJson, "default")

        override fun updatePositionRevisionForSyncId(
            bookId: String,
            syncId: String,
            revision: Long,
            locatorJson: String?,
            logScope: String,
        ) {
            posRevsByScope[logScope to syncId] = revision
        }

        override fun recordDeletedEntityRevision(entityType: SyncEntityType, syncId: String, revision: Long) {
            val prev = deletedRevs[entityType to syncId] ?: 0L
            deletedRevs[entityType to syncId] = maxOf(prev, revision)
        }

        override fun getDeletedEntityRevision(entityType: SyncEntityType, syncId: String): Long =
            deletedRevs[entityType to syncId] ?: 0L

        override fun applyRemotePosition(
            bookId: String,
            spineIndex: Int,
            blockIndex: Int,
            revision: Long,
            locatorJson: String?,
            updatedAtMs: Long,
        ) {
            progress[bookId] = spineIndex to blockIndex
        }

        override fun ensureBookmarkSyncId(bookmarkId: Long): Pair<String, Long> =
            "bm-$bookmarkId" to (bookmarkRevs["bm-$bookmarkId"] ?: 0L)

        override fun getBookmarkRevision(syncId: String): Long = bookmarkRevs[syncId] ?: 0L
        override fun updateBookmarkRevision(syncId: String, revision: Long) {
            bookmarkRevs[syncId] = revision
        }

        override fun upsertSyncedBookmark(
            syncId: String,
            bookId: String,
            chapterIndex: Int,
            blockIndex: Int,
            excerpt: String,
            locatorJson: String?,
            revision: Long,
            createdAtMs: Long,
        ) {
            bookmarks[syncId] = Triple(chapterIndex, blockIndex, excerpt)
            bookmarkRevs[syncId] = revision
        }

        override fun deleteSyncedBookmark(syncId: String) {
            bookmarks.remove(syncId)
        }

        override fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long> {
            val row = annotations.first { it.id == annotationId }
            val sid = row.syncId ?: "ann-$annotationId".also { row.syncId = it }
            return sid to row.revision
        }

        override fun getAnnotationRevision(syncId: String): Long =
            annotations.firstOrNull { it.syncId == syncId }?.revision ?: 0L

        override fun updateAnnotationRevision(syncId: String, revision: Long) {
            annotations.firstOrNull { it.syncId == syncId }?.revision = revision
        }

        override fun hasSyncedAnnotation(syncId: String): Boolean =
            annotations.any { it.syncId == syncId }

        override fun findUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation> =
            annotations.filter { it.bookId == bookId && it.syncId.isNullOrBlank() }.map {
                BookAnnotation(
                    id = it.id,
                    bookId = it.bookId,
                    kind = it.kind,
                    colorHex = it.colorHex,
                    noteText = it.noteText,
                    quote = it.quote,
                    spineIndex = it.spineIndex,
                    blockIndex = it.blockIndex,
                    startOffset = it.startOffset,
                    endOffset = it.endOffset,
                    createdAtMs = 1000L,
                    updatedAtMs = it.updatedAtMs,
                    locatorJson = it.locatorJson,
                )
            }

        override fun bindUnlinkedAnnotation(
            annotationId: Long,
            syncId: String,
            locatorJson: String?,
            revision: Long,
            updatedAtMs: Long,
        ) {
            val row = annotations.first { it.id == annotationId }
            row.syncId = syncId
            row.revision = revision
            if (locatorJson != null) row.locatorJson = locatorJson
            row.updatedAtMs = updatedAtMs
        }

        override fun upsertSyncedAnnotation(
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
        ) {
            val existing = annotations.firstOrNull { it.syncId == syncId }
            if (existing != null) {
                existing.kind = kind
                existing.colorHex = colorHex
                existing.noteText = noteText
                existing.quote = quote
                existing.spineIndex = spineIndex
                existing.blockIndex = blockIndex
                existing.startOffset = startOffset
                existing.endOffset = endOffset
                existing.locatorJson = locatorJson
                existing.revision = revision
                existing.updatedAtMs = updatedAtMs
            } else {
                annotations.add(
                    StoredAnnotation(
                        nextAnnId++, bookId, syncId, revision, kind, colorHex, noteText, quote,
                        spineIndex, blockIndex, startOffset, endOffset, locatorJson, updatedAtMs,
                    ),
                )
            }
        }

        override fun deleteSyncedAnnotation(syncId: String) {
            annotations.removeAll { it.syncId == syncId }
        }
    }

    /** Models the wire log, including immutable applied receipts and after-commit response loss. */
    private class BatchLog : SyncTransport {
        val events = ArrayList<SyncRemoteEvent>()
        val requests = ArrayList<String>()
        var refuseWrites = false
        var loseNextReceipt = false
        var refuseReads = false

        fun append(
            book: SyncBookRef,
            eventId: String,
            deviceId: String,
            type: SyncEntityType,
            syncId: String,
            payload: String,
            op: SyncOp = SyncOp.UPSERT,
        ): SyncRemoteEvent {
            val last = events.lastOrNull { it.entityType == type && it.syncId == syncId }
            return SyncRemoteEvent(
                events.size + 1L, eventId, deviceId, deviceId, type, syncId, book.contentSha256, book.editionGroupId, op,
                (last?.revision ?: 0L) + 1L, 1000L, 1000L, payload,
            ).also { events.add(it) }
        }

        @Suppress("UNCHECKED_CAST")
        override fun pushEvents(bodyJson: String): SyncPushResponse {
            requests.add(bodyJson)
            if (refuseWrites) throw IOException("503 write unavailable")
            val root = SyncWireCodec.parseJsonObject(bodyJson)!!
            val results = (root["events"] as List<Map<String, Any?>>).map { submitted ->
                val id = submitted["eventId"] as String
                val entity = SyncEntityType.fromWire(submitted["entityType"] as String)!!
                val syncId = submitted["syncId"] as String
                val recorded = events.firstOrNull { it.eventId == id }
                if (recorded != null) {
                    SyncPushResultItem(id, entity, syncId, "duplicate", recorded.serverSeq, recorded.revision)
                } else {
                    val latest = events.lastOrNull { it.entityType == entity && it.syncId == syncId }
                    val revision = latest?.revision ?: 0L
                    if ((submitted["baseRevision"] as Number).toLong() == revision) {
                        val accepted = SyncRemoteEvent(
                            events.size + 1L, id, root["deviceId"] as String, root["deviceLabel"] as String,
                            entity, syncId, submitted["bookSha256"] as? String, submitted["editionGroupId"] as String,
                            SyncOp.fromWire(submitted["op"] as String)!!, revision + 1L,
                            (submitted["clientUpdatedAtMs"] as Number).toLong(), 1000L, SyncWireCodec.encodeAny(submitted["payload"]),
                        )
                        events.add(accepted)
                        SyncPushResultItem(id, entity, syncId, "applied", accepted.serverSeq, accepted.revision)
                    } else {
                        val remote = latest?.let {
                            """{"deleted":${it.op == SyncOp.DELETE},"deviceLabel":"${it.deviceLabel}","payload":${it.payloadJson}}"""
                        }
                        SyncPushResultItem(id, entity, syncId, "conflict", latest?.serverSeq ?: 0L, revision, remote)
                    }
                }
            }
            if (loseNextReceipt) {
                loseNextReceipt = false
                throw IOException("timeout after server commit")
            }
            return SyncPushResponse(events.size.toLong(), results)
        }

        override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
            if (refuseReads) throw IOException("503 read unavailable")
            val next = events.filter { it.serverSeq > sinceSeq }
            return SyncPullResponse(sinceSeq, events.size.toLong(), next.size > limit, next.take(limit))
        }
    }

    private fun notePayload(note: String) =
        SyncWireCodec.encodeAnnotationPayload("note", "#FDE047", note, "quote", 0, 1, 0, 5, null)

    // ── #463: Coalesce offline annotation mutations & rebase after submitted retry ───────────

    @Test
    fun r463_coalescesOfflineEditThenEditAndEditThenDeleteWithoutSelfConflict() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "a".repeat(64), "Novel", "Author", 0, 0)
        store.books[book.bookId] = book
        val ann = store.insertLocalAnnotation(book.bookId, syncId = "ann-1", revision = 1L, noteText = "Initial")

        val server = BatchLog()
        server.append(book, "initial", "other", SyncEntityType.ANNOTATION, "ann-1", notePayload("Initial"))
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { server }

        // Queue two offline edits to the same annotation -> coalesced into 1 unsubmitted event with latest text.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "Draft 1"), eventId = "ev-edit-1")
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "Final Draft"), eventId = "ev-edit-2")
        assertEquals(1, store.outbox.size)
        assertEquals("ev-edit-2", store.outbox.single().eventId)

        val res1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, res1.conflicts)
        assertEquals(1, res1.applied)
        assertEquals(2L, store.getAnnotationRevision("ann-1"))
        assertTrue(server.events.last().payloadJson.contains("Final Draft"))

        // Queue offline edit followed by offline delete -> coalesced into a single DELETE.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "Before Delete"), eventId = "ev-edit-3")
        coord.queueAnnotationDelete(book, "ann-1", baseRevision = 2L, eventId = "ev-del-1")
        assertEquals(1, store.outbox.size)
        assertEquals(SyncOp.DELETE, store.outbox.single().op)

        val res2 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, res2.conflicts)
        assertEquals(1, res2.applied)
        assertEquals(3L, store.getDeletedEntityRevision(SyncEntityType.ANNOTATION, "ann-1"))
    }

    @Test
    fun r463_splitsAndRebasesSuccessorAfterSubmittedLostAckWhilePreservingRealConflict() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "b".repeat(64), "Novel", "Author", 0, 0)
        store.books[book.bookId] = book
        val ann = store.insertLocalAnnotation(book.bookId, syncId = "ann-retry", revision = 1L, noteText = "v1")

        val server = BatchLog()
        server.append(book, "initial", "other", SyncEntityType.ANNOTATION, "ann-retry", notePayload("v1"))
        server.loseNextReceipt = true
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { server }

        // 1. First edit is submitted and committed on server (rev 2), but response is lost.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "v2"), eventId = "ev-sub-1")
        val lostAck = coord.syncNow() as SyncRunResult.Offline
        assertTrue(lostAck.reason.contains("timeout"))
        assertTrue(store.outbox.single().submitted)

        // 2. Offline second edit must NOT delete the submitted first event; both sit in outbox.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "v3"), eventId = "ev-new-2")
        assertEquals(2, store.outbox.size)

        // 3. Retry sync: batch 1 replays ev-sub-1 (duplicate -> rev 2), batch 2 rebases ev-new-2 onto rev 2 -> rev 3!
        val restarted = ReaderSyncCoordinator("dev-1", "Phone", store) { server }
        val retry = restarted.syncNow() as SyncRunResult.Synced
        assertEquals(server.requests[0], server.requests[1])
        assertEquals(3, server.requests.size)
        assertTrue(server.events.last().payloadJson.contains("v3"))
        assertEquals(1, retry.duplicates)
        assertEquals(1, retry.applied)
        assertEquals(0, retry.conflicts)
        assertEquals(3L, store.getAnnotationRevision("ann-retry"))

        // 4. Real remote concurrent edit on server (serverRev advances to 4) still triggers a conflict!
        server.append(book, "remote-4", "other", SyncEntityType.ANNOTATION, "ann-retry", notePayload("Concurrent peer edit"))
        restarted.queueAnnotationUpsert(book, ann.copy(noteText = "local-concurrent"), eventId = "ev-conc")
        val conflictRun = restarted.syncNow() as SyncRunResult.Synced
        assertEquals(1, conflictRun.conflicts)
        assertEquals(1, store.listUnresolvedConflicts().size)
    }

    // ── #450: Ignore stale/replayed position revisions on pull ──────────────────────────────

    @Test
    fun r450_ignoresStaleReplayedPositionRevisionsWhileApplyingNewerOnes() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "c".repeat(64), "Book", "Author", 0, 2)
        store.books[book.bookId] = book
        store.progress[book.bookId] = 0 to 2
        val posSyncId = SyncWireCodec.positionSyncId(book.editionGroupId)
        store.updatePositionRevisionForSyncId(book.bookId, posSyncId, 1L, null, "scope-a")

        val server = BatchLog()
        server.append(book, "stale-forward", "other", SyncEntityType.POSITION, posSyncId, """{"spineIndex":0,"blockIndex":9}""")
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }

        // The earlier pull applied rev 1 but did not store its cursor. The reader moved back to
        // block 2 and uploads rev 2. Replaying rev 1 must not jump forward or lower the base.
        coord.queuePositionUpdate(book, 0, 2, eventId = "own-new")
        val res1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res1.applied)
        assertEquals(0, res1.conflicts)
        assertEquals(0 to 2, store.getBookProgress(book.bookId))
        assertEquals(2L, store.getPositionRevisionForSyncId(book.bookId, posSyncId, "scope-a"))
        assertEquals(2L, store.getLastServerSeq("scope-a"))

        server.append(book, "newer-forward", "other", SyncEntityType.POSITION, posSyncId, """{"spineIndex":1,"blockIndex":4}""")
        val res2 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, res2.conflicts)
        assertEquals(1 to 4, store.getBookProgress(book.bookId))

        server.append(book, "newer-backward", "other", SyncEntityType.POSITION, posSyncId, """{"spineIndex":0,"blockIndex":1}""")
        val res3 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res3.conflicts)
        assertEquals(1 to 4, store.getBookProgress(book.bookId))
    }

    // ── #434: Scope acknowledged position revisions per server/owner ────────────────────────

    @Test
    fun r434_scopesPositionRevisionsPerServerAndOwner() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "d".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        val scopeA = ReaderSyncCoordinator.computeLogScope("https://srv.local", "multi-owner-v1", "owner-a")
        val scopeB = ReaderSyncCoordinator.computeLogScope("https://srv.local", "multi-owner-v1", "owner-b")
        val scopeC = ReaderSyncCoordinator.computeLogScope("https://elsewhere.local", "multi-owner-v1", "owner-a")
        val logs = mapOf(scopeA to BatchLog(), scopeB to BatchLog(), scopeC to BatchLog())

        for ((scope, block) in listOf(scopeA to 5, scopeB to 6, scopeC to 7, scopeA to 8)) {
            val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { scope }) { logs.getValue(scope) }
            coord.queuePositionUpdate(book, 0, block)
            assertEquals(1, (coord.syncNow() as SyncRunResult.Synced).applied)
        }
        assertEquals(listOf(1L, 2L), logs.getValue(scopeA).events.map { it.revision })
        assertEquals(1L, logs.getValue(scopeB).events.single().revision)
        assertEquals(1L, logs.getValue(scopeC).events.single().revision)
    }

    // ── #447: Reconcile restored unlinked annotations with remote sync records ──────────────

    @Test
    fun r447_unlinkedRestoredAnnotationIsNeverBoundWithoutOwnerProofOrDeletedByRemoteTombstone() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "e".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        // Restored unlinked local annotation (no syncId / no owner proof).
        val restored = store.insertLocalAnnotation(
            bookId = book.bookId, syncId = null, revision = 0L,
            kind = AnnotationKind.NOTE, colorHex = "#FDE047", noteText = "My restored note",
            quote = "Selected passage", spineIndex = 2, blockIndex = 7, startOffset = 10, endOffset = 26,
        )

        val events = mutableListOf(
            SyncRemoteEvent(
                serverSeq = 1L, eventId = "ev-ann-1", deviceId = "dev-other", deviceLabel = "Other",
                entityType = SyncEntityType.ANNOTATION, syncId = "ann-remote-1",
                bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                op = SyncOp.UPSERT, revision = 3L, clientUpdatedAtMs = 2000L, serverReceivedAtMs = 2000L,
                payloadJson = SyncWireCodec.encodeAnnotationPayload(
                    "note", "#FDE047", "My restored note", "Selected passage", 2, 7, 10, 26, null,
                ),
            ),
        )
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String) = SyncPushResponse(events.size.toLong(), emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(
                since = sinceSeq,
                latestSeq = events.size.toLong(),
                hasMore = false,
                events = events.filter { it.serverSeq > sinceSeq },
            )
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }
        val res = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res.pulled)

        // Unlinked local row must remain untouched (syncId == null); remote row inserted separately.
        assertTrue(store.annotations.any { it.id == restored.id && it.syncId == null })
        assertEquals(1, store.annotations.count { it.syncId == "ann-remote-1" })

        // Subsequent remote tombstone for ann-remote-1 must NEVER delete the unlinked local restored note.
        events.add(
            SyncRemoteEvent(
                serverSeq = 2L, eventId = "ev-ann-del", deviceId = "dev-other", deviceLabel = "Other",
                entityType = SyncEntityType.ANNOTATION, syncId = "ann-remote-1",
                bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                op = SyncOp.DELETE, revision = 4L, clientUpdatedAtMs = 3000L, serverReceivedAtMs = 3000L,
                payloadJson = "{}",
            ),
        )
        coord.syncNow()
        assertTrue(store.annotations.any { it.id == restored.id && it.noteText == "My restored note" && it.syncId == null })
        assertEquals(0, store.annotations.count { it.syncId == "ann-remote-1" })
    }

    // ── #446: Coalesced bounded-backoff retry scheduler ──────────────────────────────────────

    @Test
    fun r446_retrySchedulerCoalescesBacksOffAndResetsOnReconnectOrSuccess() {
        var clock = 10_000L
        val scheduler = SyncRetryScheduler(
            nowMs = { clock },
            initialBackoffMs = 15_000L,
            maxBackoffMs = 60_000L,
            reconnectCooldownMs = 5_000L,
        )

        // First acquire succeeds; concurrent acquire coalesces without launching a parallel run.
        assertTrue(scheduler.tryAcquire(fromReconnect = false))
        assertFalse(scheduler.tryAcquire(fromReconnect = false))
        assertTrue("Clean completion should trigger one coalesced follow-up", scheduler.complete(SyncRunResult.Synced(1, 1, 0, 0, 0, 1L)))

        // Failure triggers bounded backoff.
        assertTrue(scheduler.tryAcquire(fromReconnect = false))
        assertFalse(scheduler.complete(SyncRunResult.Offline("503")))
        clock += 5_000L
        assertFalse("Must stay in backoff before 15s", scheduler.tryAcquire(fromReconnect = false))
        assertEquals(10_000L, scheduler.retryDelayMs(fromReconnect = false))

        // Reconnect bypasses backoff once reconnect cooldown (5s) has elapsed.
        assertTrue("Reconnect after 5s cooldown must retry immediately", scheduler.tryAcquire(fromReconnect = true))
        assertFalse(scheduler.complete(SyncRunResult.Offline("503", pulled = 1, latestSeq = 2L)))

        // Rapid reconnect flap within 5s cooldown is suppressed.
        clock += 2_000L
        assertFalse("Rapid network flap within cooldown must be suppressed", scheduler.tryAcquire(fromReconnect = true))
        assertEquals(3_000L, scheduler.retryDelayMs(fromReconnect = true))

        // After second failure backoff (30s) expires, normal resume retry is allowed and clean sync resets backoff.
        clock += 30_000L
        assertTrue(scheduler.tryAcquire(fromReconnect = false))
        assertFalse(scheduler.complete(SyncRunResult.Synced(1, 1, 0, 0, 0, 3L)))
        assertTrue("Clean sync resets backoff", scheduler.tryAcquire(fromReconnect = false))
    }

    // ── #438: Continue pulling when server rejects writes (503) ──────────────────────────────

    @Test
    fun r438_pullsUnrelatedUpdatesWhenPushFailsAndProtectsPendingLocalEntities() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "f".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val localAnn = store.insertLocalAnnotation(book.bookId, syncId = "ann-pending", revision = 1L, noteText = "Local Edit")
        val server = BatchLog()
        server.append(book, "initial-note", "other", SyncEntityType.ANNOTATION, "ann-pending", notePayload("Original"))
        server.append(
            book, "remote-bookmark", "other", SyncEntityType.BOOKMARK, "bm-remote",
            """{"chapterIndex":1,"blockIndex":3,"excerpt":"Remote BM"}""",
        )
        server.refuseWrites = true
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { server }
        coord.queueAnnotationUpsert(book, localAnn, eventId = "ev-local-pending")

        val partial = coord.syncNow() as SyncRunResult.Offline
        assertTrue(partial.reason.contains("503"))
        assertEquals(2, partial.pulled)
        assertEquals("Remote BM", store.bookmarks["bm-remote"]?.third)
        assertEquals(2L, store.getLastServerSeq("default"))
        assertEquals("Local Edit", store.annotations.single().noteText)
        assertEquals("ev-local-pending", store.outbox.single().eventId)

        server.refuseWrites = false
        val recovered = ReaderSyncCoordinator("dev-1", "Phone", store) { server }
        assertEquals(1, (recovered.syncNow() as SyncRunResult.Synced).applied)
        assertEquals(server.requests[0], server.requests[1])
        assertTrue(store.outbox.isEmpty())
        assertTrue(server.events.last().payloadJson.contains("Local Edit"))
    }

    // ── #437: Detect restored/rolled-back server logs (seq rollback + reused seq + generation) ─

    @Test
    fun r437_detectsRestoredServerLogWhenSeqRollsBackOrReusesSequences() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "1".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val server = BatchLog()
        val other = BatchLog()
        fun appendBookmark(log: BatchLog, id: String, excerpt: String) {
            log.append(book, id, "peer", SyncEntityType.BOOKMARK, id, """{"excerpt":"$excerpt"}""")
        }
        appendBookmark(server, "retained-1", "Retained")
        appendBookmark(server, "old-2", "Before restore 2")
        appendBookmark(server, "old-3", "Before restore 3")
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        assertEquals(3, (coord.syncNow() as SyncRunResult.Synced).pulled)
        assertEquals(0, (coord.syncNow() as SyncRunResult.Synced).pulled)
        assertEquals("old-3", store.getLastServerEventId("scope-a"))

        val otherCoord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-b" }) { other }
        otherCoord.queuePositionUpdate(book, 0, 5)
        assertEquals(1, (otherCoord.syncNow() as SyncRunResult.Synced).applied)

        val submitted = coord.queuePositionUpdate(book, 2, 0, eventId = "ev-local-keep").copy(submitted = true)
        store.enqueueOutbox(submitted)
        server.events.subList(1, 3).clear()
        assertTrue(coord.syncNow() is SyncRunResult.RecoveryRequired)
        appendBookmark(server, "new-2", "After restore 2")
        appendBookmark(server, "new-3", "After restore 3")
        val restarted = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        assertTrue(restarted.syncNow() is SyncRunResult.RecoveryRequired)
        assertFalse(store.bookmarks.containsKey("new-2"))
        assertEquals(listOf(submitted), store.outbox)
        assertEquals("old-3", store.getLastServerEventId("scope-a"))
        assertTrue(server.requests.isEmpty())

        // Confirmed recovery starts from the retained backup and includes both reused sequences
        // without pushing the old submitted attempt or resetting the other owner's revision.
        assertEquals(1, (restarted.recoverLog() as SyncRunResult.Synced).conflicts)
        assertEquals("After restore 2", store.bookmarks["new-2"]?.third)
        assertEquals("After restore 3", store.bookmarks["new-3"]?.third)
        assertEquals("new-3", store.getLastServerEventId("scope-a"))
        assertEquals(listOf(submitted), store.outbox)
        assertTrue(store.listOutbox(1, "scope-a").isEmpty())
        assertTrue(server.requests.isEmpty())

        otherCoord.queuePositionUpdate(book, 0, 6)
        assertEquals(1, (otherCoord.syncNow() as SyncRunResult.Synced).applied)
        assertEquals(2L, other.events.last().revision)
    }

    @Test
    fun r473_divergentReplayRestoresOwnNoteUpsertAndTombstoneWithoutJumpingPosition() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "b".repeat(64), "Novel", "Author", 0, 0)
        store.books[book.bookId] = book
        val server = BatchLog()
        fun note(eventId: String, device: String, id: String, text: String) =
            server.append(book, eventId, device, SyncEntityType.ANNOTATION, id, notePayload(text))
        val coord = ReaderSyncCoordinator("local", "Phone", store) { server }

        note("peer-create", "peer", "edited", "Peer original")
        note("peer-create-deleted", "peer", "deleted", "Later deleted")
        server.append(
            book, "peer-position", "peer", SyncEntityType.POSITION,
            SyncWireCodec.positionSyncId(book.editionGroupId), """{"spineIndex":0,"blockIndex":9}""",
        )
        coord.syncNow() as SyncRunResult.Synced
        store.annotations.first { it.syncId == "edited" }.noteText = "Acknowledged local edit"
        store.deleteSyncedAnnotation("deleted")
        note("own-edit", "local", "edited", "Acknowledged local edit")
        server.append(book, "own-delete", "local", SyncEntityType.ANNOTATION, "deleted", "{}", SyncOp.DELETE)
        val restoredThrough = server.events.size
        val obsolete = server.append(book, "obsolete", "peer", SyncEntityType.BOOKMARK, "obsolete", """{"excerpt":"Obsolete"}""")
        coord.syncNow() as SyncRunResult.Synced
        assertEquals(2L, store.getAnnotationRevision("edited"))
        assertEquals(2L, store.getDeletedEntityRevision(SyncEntityType.ANNOTATION, "deleted"))
        assertEquals(0 to 9, store.getBookProgress(book.bookId))
        store.progress[book.bookId] = 0 to 4

        server.events.remove(obsolete)
        assertTrue(coord.syncNow() is SyncRunResult.RecoveryRequired)
        val result = coord.recoverLog() as SyncRunResult.Synced
        assertEquals(0, result.conflicts)
        assertEquals(restoredThrough.toLong(), result.latestSeq)
        assertEquals("Acknowledged local edit", store.annotations.single().noteText)
        assertEquals(2L, store.getAnnotationRevision("edited"))
        assertEquals(2L, store.getDeletedEntityRevision(SyncEntityType.ANNOTATION, "deleted"))
        assertEquals(0 to 4, store.getBookProgress(book.bookId))
        assertEquals(0, (coord.syncNow() as SyncRunResult.Synced).pulled)

        note("peer-after-recovery", "peer", "edited", "New peer update")
        assertEquals(1, (coord.syncNow() as SyncRunResult.Synced).pulled)
        assertEquals("New peer update", store.annotations.single().noteText)
        assertEquals(3L, store.getAnnotationRevision("edited"))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun r473_rebuildKeepsPendingAndBlockedEditsForReviewAgainstLatestRetainedPayloads() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "c".repeat(64), "Novel", "Author", 0, 0)
        store.books[book.bookId] = book
        val pending = store.insertLocalAnnotation(book.bookId, syncId = "pending", revision = 2L, noteText = "Unsent edit")
        store.insertLocalAnnotation(book.bookId, syncId = "blocked", revision = 2L, noteText = "Blocked edit")
        val server = BatchLog()
        for (id in listOf("pending", "blocked")) {
            server.append(book, "peer-$id", "peer", SyncEntityType.ANNOTATION, id, notePayload("Older $id"))
            server.append(book, "own-$id", "local", SyncEntityType.ANNOTATION, id, notePayload("Retained $id"))
        }
        store.savePullCheckpoint("default", 5L, "missing-anchor")
        val coord = ReaderSyncCoordinator("local", "Phone", store) { server }
        val queued = coord.queueAnnotationUpsert(book, pending, eventId = "local-unsent")
        store.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.ANNOTATION, syncId = "blocked", bookId = book.bookId,
                localJson = """{"op":"upsert","payload":${notePayload("Blocked edit")}}""",
                remoteJson = """{"deleted":false,"payload":${notePayload("Abandoned history")}}""",
                remoteDeviceLabel = "Other", remoteUpdatedAtMs = 1L, serverRevision = 3L,
                destinationScope = "default", blocksPush = true,
            ),
        )

        assertTrue(coord.syncNow() is SyncRunResult.RecoveryRequired)
        assertEquals(2, (coord.recoverLog() as SyncRunResult.Synced).conflicts)
        assertEquals(mapOf("pending" to "Unsent edit", "blocked" to "Blocked edit"),
            store.annotations.associate { it.syncId to it.noteText })
        val review = store.listUnresolvedConflicts().associateBy { it.syncId }
        assertEquals(setOf("pending", "blocked"), review.keys)
        for ((id, conflict) in review) {
            assertEquals(2L, conflict.serverRevision)
            assertTrue(conflict.remoteJson.contains("Retained $id"))
            assertTrue(conflict.blocksPush)
        }
        assertTrue(review.getValue("pending").localJson.contains("Unsent edit"))
        assertTrue(review.getValue("blocked").localJson.contains("Blocked edit"))
        assertEquals(listOf(queued), store.outbox)
        assertEquals(0, (coord.syncNow() as SyncRunResult.Synced).pushed)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun r473_rebuildAcknowledgesRetainedPositionAfterLostReceiptWithoutJumping() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "a".repeat(64), "Novel", "Author", 0, 4)
        store.books[book.bookId] = book
        store.progress[book.bookId] = 0 to 4
        val server = BatchLog()
        val coord = ReaderSyncCoordinator("local", "Phone", store) { server }
        val pending = coord.queuePositionUpdate(book, 0, 4, eventId = "own-position")
        server.loseNextReceipt = true
        assertTrue(coord.syncNow() is SyncRunResult.Offline)

        server.append(
            book, "retained-peer-position", "peer", SyncEntityType.POSITION, pending.syncId,
            """{"spineIndex":0,"blockIndex":9}""",
        )
        val obsolete = server.append(book, "obsolete", "peer", SyncEntityType.BOOKMARK, "obsolete", """{"excerpt":"Obsolete"}""")
        server.refuseWrites = true
        assertTrue(coord.syncNow() is SyncRunResult.Offline)
        assertEquals(obsolete.eventId, store.getLastServerEventId("default"))
        server.events.remove(obsolete)
        server.refuseWrites = false
        assertTrue(coord.syncNow() is SyncRunResult.RecoveryRequired)

        assertEquals(0, (coord.recoverLog() as SyncRunResult.Synced).conflicts)
        assertEquals(0 to 4, store.getBookProgress(book.bookId))
        assertEquals(2L, coord.queuePositionUpdate(book, 0, 5, eventId = "next-position").baseRevision)
    }

    @Test
    fun r473_rebuiltOwnPayloadStillAppliesOnLaterBookImport() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "d".repeat(64), "Novel", "Author", 0, 0)
        val server = BatchLog()
        server.append(book, "peer-note", "peer", SyncEntityType.ANNOTATION, "note", notePayload("Older text"))
        server.append(book, "own-note", "local", SyncEntityType.ANNOTATION, "note", notePayload("Acknowledged edit"))
        store.savePullCheckpoint("default", 3L, "missing-anchor")
        val coord = ReaderSyncCoordinator("local", "Phone", store) { server }

        coord.recoverLog() as SyncRunResult.Synced
        store.books[book.bookId] = book
        coord.reconcileDeferredEventsForBook(book)
        assertEquals("Acknowledged edit", store.annotations.single().noteText)
        assertEquals(2L, store.getAnnotationRevision("note"))
    }

    @Test
    fun r473_ordinaryOwnAnnotationEchoAcknowledgesWithoutOverwritingVisibleText() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "e".repeat(64), "Novel", "Author", 0, 0)
        store.books[book.bookId] = book
        store.insertLocalAnnotation(book.bookId, syncId = "note", noteText = "Newer local text")
        val server = BatchLog()
        server.append(book, "own-note", "local", SyncEntityType.ANNOTATION, "note", notePayload("Previously sent text"))

        val result = ReaderSyncCoordinator("local", "Phone", store) { server }.syncNow() as SyncRunResult.Synced
        assertEquals(0, result.pulled)
        assertEquals("Newer local text", store.annotations.single().noteText)
        assertEquals(1L, store.getAnnotationRevision("note"))
    }

    @Test
    fun r437_normalGenerationIncrementOnAppendDoesNotResetCursor() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "2".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        var serverGen = 10L
        val serverEvents = mutableListOf(
            SyncRemoteEvent(
                1L, "ev-1", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-1",
                book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 1000L, 1000L,
                """{"chapterIndex":0,"blockIndex":1,"excerpt":"First"}""",
            ),
        )
        val requestedSince = ArrayList<Long>()
        val transport = object : SyncTransport {
            override fun syncStatus(): SyncStatusResponse =
                SyncStatusResponse(1, "owner-1", serverEvents.size.toLong(), serverGen, 0, serverEvents.size, 0, 0)
            override fun pushEvents(bodyJson: String) = SyncPushResponse(serverEvents.size.toLong(), emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                requestedSince.add(sinceSeq)
                val next = serverEvents.filter { it.serverSeq > sinceSeq }
                return SyncPullResponse(sinceSeq, serverEvents.size.toLong(), next.size > limit, next.take(limit))
            }
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }
        coord.syncNow()
        assertEquals(1L, store.getLastServerSeq("default"))

        // Normal append increments both latestSeq AND server generation (matching HolosReaderServer).
        serverGen = 11L
        serverEvents.add(
            SyncRemoteEvent(
                2L, "ev-2", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-2",
                book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 2000L, 2000L,
                """{"chapterIndex":0,"blockIndex":2,"excerpt":"Second"}""",
            ),
        )
        val res = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res.pulled)
        assertEquals(2L, store.getLastServerSeq("default"))
        assertEquals(listOf(0L, 0L, 1L), requestedSince)
        assertEquals("Second", store.bookmarks["bm-2"]?.third)
    }

    @Test
    fun r463_successorIsNotRebasedOntoRemoteConflictRevision() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "3".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val ann = store.insertLocalAnnotation(book.bookId, syncId = "ann-c", revision = 1L, noteText = "A2")

        // Queue a submitted edit + an unsubmitted successor for the same annotation.
        store.enqueueOutbox(
            SyncOutboxEvent(
                eventId = "ev-a1", entityType = SyncEntityType.ANNOTATION, syncId = "ann-c",
                bookId = book.bookId, bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                baseRevision = 1L, op = SyncOp.UPSERT,
                payloadJson = SyncWireCodec.encodeAnnotationPayload("note", "#FDE047", "A1", "Q", 0, 1, 0, 5, null),
                clientUpdatedAtMs = 100L, submitted = true,
            ),
        )
        store.enqueueOutbox(
            SyncOutboxEvent(
                eventId = "ev-a2", entityType = SyncEntityType.ANNOTATION, syncId = "ann-c",
                bookId = book.bookId, bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                baseRevision = 1L, op = SyncOp.UPSERT,
                payloadJson = SyncWireCodec.encodeAnnotationPayload("note", "#FDE047", "A2", "Q", 0, 1, 0, 5, null),
                clientUpdatedAtMs = 200L, submitted = false,
            ),
        )

        val pushedIds = ArrayList<String>()
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val root = SyncWireCodec.parseJsonObject(bodyJson)!!
                @Suppress("UNCHECKED_CAST")
                val evs = root["events"] as List<Map<String, Any?>>
                pushedIds.addAll(evs.map { it["eventId"] as String })
                val remoteJson = """{"deleted":false,"deviceLabel":"B","clientUpdatedAtMs":150,"payload":{"kind":"note","colorHex":"#FDE047","noteText":"Remote B","quote":"Q","spineIndex":0,"blockIndex":1,"startOffset":0,"endOffset":5}}"""
                return SyncPushResponse(
                    2L,
                    listOf(
                        SyncPushResultItem(
                            eventId = "ev-a1",
                            entityType = SyncEntityType.ANNOTATION,
                            syncId = "ann-c",
                            status = "conflict",
                            serverSeq = 2L,
                            revision = 2L,
                            serverEntityJson = remoteJson,
                        ),
                    ),
                )
            }
            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(sinceSeq, 2L, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }
        val res = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res.conflicts)
        // Only ev-a1 was pushed; ev-a2 was NOT rebased onto B's rev 2 or pushed to overwrite B!
        assertEquals(listOf("ev-a1"), pushedIds)
        assertTrue(store.outbox.isEmpty())
        assertTrue(store.listUnresolvedConflicts().single().localJson.contains("A2"))
        assertEquals("A2", store.annotations.first { it.syncId == "ann-c" }.noteText)

        val restarted = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }
        restarted.queueAnnotationUpsert(book, ann.copy(noteText = "A3"), eventId = "ev-a3")
        restarted.syncNow()
        assertEquals(listOf("ev-a1"), pushedIds)
        assertTrue(store.listUnresolvedConflicts().single().localJson.contains("A3"))
    }

    @Test
    fun r437_legacyUnanchoredCheckpointNeverPushesAgainstReusedSequence() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "8".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        store.setLastServerSeq("scope-a", 1L)
        val server = BatchLog()
        server.append(book, "reused-1", "other", SyncEntityType.BOOKMARK, "bm-post-restore", "{}")
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        val local = coord.queuePositionUpdate(book, 1, 2)
        assertTrue(coord.syncNow() is SyncRunResult.RecoveryRequired)
        assertEquals(listOf(local), store.outbox)
        assertTrue(server.requests.isEmpty())
        assertEquals(1L, store.getLastServerSeq("scope-a"))
        assertNull(store.getLastServerEventId("scope-a"))
    }

    @Test
    fun r434_cleanLegacyUpgradeUsesAuthenticatedPositionHistoryAsBaseline() {
        val scope = "scope-a"
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "4".repeat(64), "Book", "Author", 0, 3)
        store.books[book.bookId] = book
        store.progress[book.bookId] = 0 to 3
        store.setLastServerSeq(scope, 1L)
        val server = BatchLog()
        val syncId = SyncWireCodec.positionSyncId(book.editionGroupId)
        server.append(book, "verified-history", "other", SyncEntityType.POSITION, syncId, """{"spineIndex":0,"blockIndex":9}""")

        val first = ReaderSyncCoordinator("dev-1", "Phone", store, { scope }) { server }
        assertTrue(first.syncNow() is SyncRunResult.Synced)
        assertEquals(0 to 3, store.getBookProgress(book.bookId))
        val restarted = ReaderSyncCoordinator("dev-1", "Phone", store, { scope }) { server }
        restarted.queuePositionUpdate(book, 0, 5)
        assertEquals(1, (restarted.syncNow() as SyncRunResult.Synced).applied)
        assertEquals(2L, server.events.last().revision)
    }

    @Test
    fun r437_explicitLegacyReviewKeepsSubmittedBytesAndUsesCurrentServerRevisionForApprovedEdit() {
        val scope = "scope-a"
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "2".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        store.setLastServerSeq(scope, 1L)
        val server = BatchLog()
        val syncId = SyncWireCodec.positionSyncId(book.editionGroupId)
        server.append(book, "reused-peer-position", "peer", SyncEntityType.POSITION, syncId, """{"spineIndex":0,"blockIndex":9}""")
        val original = ReaderSyncCoordinator("dev-1", "Phone", store, { scope }) { server }
        val pending = original.queuePositionUpdate(book, 0, 4, eventId = "unproven-original").copy(submitted = true)
        store.enqueueOutbox(pending)

        assertTrue(original.syncNow() is SyncRunResult.RecoveryRequired)
        assertEquals(1, (original.recoverLog() as SyncRunResult.Synced).conflicts)
        assertTrue(server.requests.isEmpty())
        assertEquals(listOf(pending), store.outbox)
        assertTrue(store.listOutbox(1, scope).isEmpty())

        val restarted = ReaderSyncCoordinator("dev-1", "Phone", store, { scope }) { server }
        val conflict = store.listUnresolvedConflicts().single()
        assertTrue(conflict.localJson.contains("\"blockIndex\":4"))
        assertTrue(conflict.remoteJson.contains("\"blockIndex\":9"))
        assertTrue(restarted.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        assertEquals(1, (restarted.syncNow() as SyncRunResult.Synced).applied)
        assertEquals(listOf(pending), store.outbox)
        assertTrue(store.listOutbox(1, scope).isEmpty())
        assertEquals(2L, server.events.last().revision)
        assertTrue(server.events.last().eventId != pending.eventId)
        assertTrue(server.events.last().payloadJson.contains("\"blockIndex\":4"))
    }

    @Test
    fun r437_acknowledgedButUnpulledEventAlsoAnchorsHistoryBeforeNextPush() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "7".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val server = BatchLog()
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        coord.queuePositionUpdate(book, 0, 1, eventId = "own-ack")
        server.refuseReads = true
        assertTrue(coord.syncNow() is SyncRunResult.Offline)
        assertEquals(0L, store.getLastServerSeq("scope-a"))
        assertTrue(store.outbox.isEmpty())
        server.refuseReads = false
        server.events.clear()
        server.append(book, "replacement", "other", SyncEntityType.BOOKMARK, "bm-displaced", "{}")

        val restarted = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        val edit = restarted.queuePositionUpdate(book, 0, 2)
        assertTrue(restarted.syncNow() is SyncRunResult.RecoveryRequired)
        assertEquals(listOf(edit), store.outbox)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun r450_ownDevicePullReestablishesRevisionWithoutChangingSavedPosition() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "6".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val server = BatchLog()
        server.append(
            book, "own-existing", "dev-1", SyncEntityType.POSITION,
            SyncWireCodec.positionSyncId(book.editionGroupId), """{"spineIndex":0,"blockIndex":9}""",
        )
        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        assertTrue(coord.syncNow() is SyncRunResult.Synced)
        assertEquals(0 to 0, store.getBookProgress(book.bookId))
        assertEquals(1L, coord.queuePositionUpdate(book, 0, 3).baseRevision)
        assertEquals(1, (coord.syncNow() as SyncRunResult.Synced).applied)
    }

    @Test
    fun r446_reconnectWaitsForCapabilitiesAndIgnoresDuplicateAndOldNetworkCallbacks() {
        val signal = SyncReconnectSignal()
        assertFalse(signal.changed("wifi", online = false, validated = false))
        assertTrue(signal.changed("wifi", online = true, validated = false))
        assertFalse(signal.changed("wifi", online = true, validated = false))
        assertTrue(signal.changed("wifi", online = true, validated = true))
        assertTrue(signal.changed("mobile", online = true, validated = true))
        signal.lost("wifi")
        assertFalse(signal.changed("mobile", online = true, validated = true))
        signal.lost("mobile")
        assertTrue(signal.changed("wifi", online = true, validated = true))
    }

    @Test
    fun r435_importWhilePendingKeepsRemoteEventUntilLostAckRecovers() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "5".repeat(64), "Book", "Author", 0, 0)
        val server = BatchLog()
        val before = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        val local = store.insertLocalAnnotation(book.bookId, syncId = "ann-pending", noteText = "local edit")
        before.queueAnnotationUpsert(book, local, eventId = "own-lost")
        server.loseNextReceipt = true
        assertTrue(before.syncNow() is SyncRunResult.Offline)
        server.append(book, "peer-after-own", "other", SyncEntityType.ANNOTATION, "ann-pending", notePayload("later peer edit"))
        server.refuseWrites = true
        val partial = before.syncNow() as SyncRunResult.Offline
        assertEquals(1, partial.pulled)
        assertEquals("own-lost", store.outbox.single().eventId)

        store.books[book.bookId] = book
        val offline = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { null }
        assertEquals(0, offline.reconcileDeferredEventsForBook(book))
        assertEquals("local edit", store.annotations.single().noteText)
        assertEquals("peer-after-own", store.listDeferredEventsForScope("scope-a").single().eventId)

        server.refuseWrites = false
        val resumed = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { server }
        assertEquals(1, (resumed.syncNow() as SyncRunResult.Synced).duplicates)
        assertEquals("later peer edit", store.annotations.single().noteText)
        assertTrue(store.listDeferredEventsForScope("scope-a").isEmpty())
    }

    // ── #435: Replay deferred events immediately after importing an EPUB (even offline) ──────

    @Test
    fun r435_replaysDeferredEventsOnBookImportEvenWhileOffline() {
        val store = FullScopedMemoryStore()
        val futureBook = SyncBookRef("b-late", "2".repeat(64), "Late EPUB", "Author", 0, 0)
        val posSyncId = SyncWireCodec.positionSyncId(futureBook.editionGroupId)

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String) = SyncPushResponse(2L, emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(
                since = sinceSeq,
                latestSeq = 2L,
                hasMore = false,
                events = listOf(
                    SyncRemoteEvent(
                        1L, "ev-def-pos", "dev-other", "Other", SyncEntityType.POSITION, posSyncId,
                        futureBook.contentSha256, futureBook.editionGroupId, SyncOp.UPSERT, 1L, 1000L, 1000L,
                        """{"spineIndex":4,"blockIndex":12}""",
                    ),
                    SyncRemoteEvent(
                        2L, "ev-def-bm", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-def-1",
                        futureBook.contentSha256, futureBook.editionGroupId, SyncOp.UPSERT, 1L, 1000L, 1000L,
                        """{"chapterIndex":4,"blockIndex":12,"excerpt":"Deferred BM"}""",
                    ),
                ),
            )
        }

        // Pull while book is not yet imported -> events are durably deferred.
        val onlineCoord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-x" }) { transport }
        onlineCoord.syncNow()
        assertEquals(2, store.listDeferredEventsForBook("scope-x", futureBook.contentSha256, futureBook.editionGroupId).size)

        // Book is imported while offline (transportProvider returns null) -> deferred events replay locally!
        store.books[futureBook.bookId] = futureBook
        val offlineCoord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-x" }) { null }
        val replayed = offlineCoord.reconcileDeferredEventsForBook(futureBook)
        assertEquals(2, replayed)
        assertEquals(4 to 12, store.getBookProgress(futureBook.bookId))
        assertEquals("Deferred BM", store.bookmarks["bm-def-1"]?.third)
        assertTrue(store.listDeferredEventsForBook("scope-x", futureBook.contentSha256, futureBook.editionGroupId).isEmpty())
    }
}
