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
            outbox.filter { it.destinationScope == destinationScope }.take(limit)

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
            outbox.any { it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope }

        override fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) {
            val list = deferred.getOrPut(logScope) { ArrayList() }
            list.removeAll { it.serverSeq == event.serverSeq && it.eventId == event.eventId }
            list.add(event)
        }

        override fun listDeferredEventsForScope(logScope: String): List<SyncRemoteEvent> =
            deferred[logScope]?.toList().orEmpty()

        override fun resetScopeRevisionsOnRollback(logScope: String) {
            posRevsByScope.keys.removeAll { it.first == logScope }
            deferred.remove(logScope)
            annotations.forEach { if (!it.syncId.isNullOrBlank()) it.revision = 0L }
            bookmarkRevs.keys.forEach { bookmarkRevs[it] = 0L }
            deletedRevs.clear()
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

    // ── #463: Coalesce offline annotation mutations & rebase after submitted retry ───────────

    @Test
    fun r463_coalescesOfflineEditThenEditAndEditThenDeleteWithoutSelfConflict() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "a".repeat(64), "Novel", "Author", 0, 0)
        store.books[book.bookId] = book
        val ann = store.insertLocalAnnotation(book.bookId, syncId = "ann-1", revision = 1L, noteText = "Initial")

        val pushedBatches = ArrayList<List<Map<String, Any?>>>()
        var serverRev = 1L
        val transport = object : SyncTransport {
            @Suppress("UNCHECKED_CAST")
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val evs = SyncWireCodec.parseJsonObject(bodyJson)!!["events"] as List<Map<String, Any?>>
                pushedBatches.add(evs)
                val results = evs.map { ev ->
                    val base = (ev["baseRevision"] as Number).toLong()
                    if (base == serverRev) {
                        serverRev++
                        SyncPushResultItem(
                            ev["eventId"] as String, SyncEntityType.ANNOTATION, ev["syncId"] as String,
                            "applied", serverRev, serverRev, null,
                        )
                    } else {
                        SyncPushResultItem(
                            ev["eventId"] as String, SyncEntityType.ANNOTATION, ev["syncId"] as String,
                            "conflict", serverRev, serverRev, """{"revision":$serverRev,"deleted":false,"payload":{"noteText":"srv"}}""",
                        )
                    }
                }
                return SyncPushResponse(serverRev, results)
            }

            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(sinceSeq, serverRev, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }

        // Queue two offline edits to the same annotation -> coalesced into 1 unsubmitted event with latest text.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "Draft 1"), eventId = "ev-edit-1")
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "Final Draft"), eventId = "ev-edit-2")
        assertEquals(1, store.outbox.size)
        assertEquals("ev-edit-2", store.outbox.single().eventId)

        val res1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, res1.conflicts)
        assertEquals(1, res1.applied)
        assertEquals(2L, store.getAnnotationRevision("ann-1"))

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

        var serverRev = 1L
        val seenEventIds = HashMap<String, Long>()
        var failNextPushAfterApply = true
        val batchSizes = ArrayList<Int>()

        val transport = object : SyncTransport {
            @Suppress("UNCHECKED_CAST")
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val evs = SyncWireCodec.parseJsonObject(bodyJson)!!["events"] as List<Map<String, Any?>>
                batchSizes.add(evs.size)
                val results = evs.map { ev ->
                    val eid = ev["eventId"] as String
                    val base = (ev["baseRevision"] as Number).toLong()
                    val existing = seenEventIds[eid]
                    when {
                        existing != null -> SyncPushResultItem(
                            eid, SyncEntityType.ANNOTATION, ev["syncId"] as String, "duplicate", existing, existing, null,
                        )
                        base == serverRev -> {
                            serverRev++
                            seenEventIds[eid] = serverRev
                            SyncPushResultItem(
                                eid, SyncEntityType.ANNOTATION, ev["syncId"] as String, "applied", serverRev, serverRev, null,
                            )
                        }
                        else -> SyncPushResultItem(
                            eid, SyncEntityType.ANNOTATION, ev["syncId"] as String, "conflict", serverRev, serverRev,
                            """{"revision":$serverRev,"deleted":false,"payload":{"noteText":"remote"}}""",
                        )
                    }
                }
                if (failNextPushAfterApply) {
                    failNextPushAfterApply = false
                    throw IOException("timeout after server commit")
                }
                return SyncPushResponse(serverRev, results)
            }

            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(sinceSeq, serverRev, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }

        // 1. First edit is submitted and committed on server (rev 2), but response is lost.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "v2"), eventId = "ev-sub-1")
        val lostAck = coord.syncNow() as SyncRunResult.Offline
        assertTrue(lostAck.reason.contains("timeout"))
        assertTrue(store.outbox.single().submitted)

        // 2. Offline second edit must NOT delete the submitted first event; both sit in outbox.
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "v3"), eventId = "ev-new-2")
        assertEquals(2, store.outbox.size)

        // 3. Retry sync: batch 1 replays ev-sub-1 (duplicate -> rev 2), batch 2 rebases ev-new-2 onto rev 2 -> rev 3!
        batchSizes.clear()
        val retry = coord.syncNow() as SyncRunResult.Synced
        assertEquals(listOf(1, 1), batchSizes)
        assertEquals(1, retry.duplicates)
        assertEquals(1, retry.applied)
        assertEquals(0, retry.conflicts)
        assertEquals(3L, store.getAnnotationRevision("ann-retry"))

        // 4. Real remote concurrent edit on server (serverRev advances to 4) still triggers a conflict!
        serverRev = 4L
        coord.queueAnnotationUpsert(book, ann.copy(noteText = "local-concurrent"), eventId = "ev-conc")
        val conflictRun = coord.syncNow() as SyncRunResult.Synced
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
        store.updatePositionRevisionForSyncId(book.bookId, posSyncId, 2L, null, "scope-a")

        var phase = 1
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String) = SyncPushResponse(3L, emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = when (phase) {
                1 -> SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 1L,
                    hasMore = false,
                    events = listOf(
                        SyncRemoteEvent(
                            serverSeq = 1L, eventId = "ev-stale-1", deviceId = "dev-other", deviceLabel = "Tablet",
                            entityType = SyncEntityType.POSITION, syncId = posSyncId,
                            bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                            op = SyncOp.UPSERT, revision = 1L, clientUpdatedAtMs = 500L, serverReceivedAtMs = 500L,
                            payloadJson = """{"spineIndex":0,"blockIndex":9}""",
                        ),
                    ),
                )
                2 -> SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 3L,
                    hasMore = false,
                    events = listOf(
                        SyncRemoteEvent(
                            serverSeq = 3L, eventId = "ev-newer-forward", deviceId = "dev-other", deviceLabel = "Tablet",
                            entityType = SyncEntityType.POSITION, syncId = posSyncId,
                            bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                            op = SyncOp.UPSERT, revision = 3L, clientUpdatedAtMs = 900L, serverReceivedAtMs = 900L,
                            payloadJson = """{"spineIndex":1,"blockIndex":4}""",
                        ),
                    ),
                )
                else -> SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 4L,
                    hasMore = false,
                    events = listOf(
                        SyncRemoteEvent(
                            serverSeq = 4L, eventId = "ev-newer-backward", deviceId = "dev-other", deviceLabel = "Tablet",
                            entityType = SyncEntityType.POSITION, syncId = posSyncId,
                            bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                            op = SyncOp.UPSERT, revision = 4L, clientUpdatedAtMs = 1200L, serverReceivedAtMs = 1200L,
                            payloadJson = """{"spineIndex":0,"blockIndex":1}""",
                        ),
                    ),
                )
            }
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { "scope-a" }) { transport }

        // Phase 1: stale rev 1 (even though block 9 > local block 2!) must be ignored, cursor still advances to 1.
        val res1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, res1.conflicts)
        assertEquals(0 to 2, store.getBookProgress(book.bookId))
        assertEquals(2L, store.getPositionRevisionForSyncId(book.bookId, posSyncId, "scope-a"))
        assertEquals(1L, store.getLastServerSeq("scope-a"))

        // Phase 2: genuinely newer forward rev 3 applies cleanly.
        phase = 2
        val res2 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, res2.conflicts)
        assertEquals(1 to 4, store.getBookProgress(book.bookId))
        assertEquals(3L, store.getPositionRevisionForSyncId(book.bookId, posSyncId, "scope-a"))

        // Phase 3: genuinely newer backward rev 4 still triggers conflict policy.
        phase = 3
        val res3 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res3.conflicts)
        assertEquals(1, store.listUnresolvedConflicts().size)
    }

    // ── #434: Scope acknowledged position revisions per server/owner ────────────────────────

    @Test
    fun r434_scopesPositionRevisionsPerServerAndOwner() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "d".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        val scopeA = ReaderSyncCoordinator.computeLogScope("https://srv.local", "multi-owner-v1", "owner-a")
        val scopeB = ReaderSyncCoordinator.computeLogScope("https://srv.local", "multi-owner-v1", "owner-b")
        var activeScope = scopeA

        val pushedBasesByScope = HashMap<String, MutableList<Long>>()
        val serverRevByScope = hashMapOf(scopeA to 0L, scopeB to 0L)

        val transport = object : SyncTransport {
            @Suppress("UNCHECKED_CAST")
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val evs = SyncWireCodec.parseJsonObject(bodyJson)!!["events"] as List<Map<String, Any?>>
                val curRev = serverRevByScope[activeScope] ?: 0L
                val results = evs.map { ev ->
                    val base = (ev["baseRevision"] as Number).toLong()
                    pushedBasesByScope.getOrPut(activeScope) { ArrayList() }.add(base)
                    if (base == curRev) {
                        val next = curRev + 1L
                        serverRevByScope[activeScope] = next
                        SyncPushResultItem(
                            ev["eventId"] as String, SyncEntityType.POSITION, ev["syncId"] as String,
                            "applied", next, next, null,
                        )
                    } else {
                        SyncPushResultItem(
                            ev["eventId"] as String, SyncEntityType.POSITION, ev["syncId"] as String,
                            "conflict", curRev, curRev, "{}",
                        )
                    }
                }
                return SyncPushResponse(serverRevByScope[activeScope] ?: 0L, results)
            }

            override fun pullEvents(sinceSeq: Long, limit: Int) =
                SyncPullResponse(sinceSeq, serverRevByScope[activeScope] ?: 0L, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store, { activeScope }) { transport }

        // 1. Sync on owner A -> baseRev 0 -> acked rev 1.
        coord.queuePositionUpdate(book, 0, 5)
        val a1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, a1.conflicts)
        assertEquals(listOf(0L), pushedBasesByScope[scopeA])

        // 2. Switch to empty owner B -> must start at baseRev 0 (NOT owner A's rev 1!).
        activeScope = scopeB
        coord.queuePositionUpdate(book, 0, 6)
        val b1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, b1.conflicts)
        assertEquals(listOf(0L), pushedBasesByScope[scopeB])

        // 3. Switch back to owner A -> resumes owner A's rev 1!
        activeScope = scopeA
        coord.queuePositionUpdate(book, 1, 0)
        val a2 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, a2.conflicts)
        assertEquals(listOf(0L, 1L), pushedBasesByScope[scopeA])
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

        // Reconnect bypasses backoff once reconnect cooldown (5s) has elapsed.
        assertTrue("Reconnect after 5s cooldown must retry immediately", scheduler.tryAcquire(fromReconnect = true))
        assertFalse(scheduler.complete(SyncRunResult.Offline("503", pulled = 1, latestSeq = 2L)))

        // Rapid reconnect flap within 5s cooldown is suppressed.
        clock += 2_000L
        assertFalse("Rapid network flap within cooldown must be suppressed", scheduler.tryAcquire(fromReconnect = true))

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

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                throw IOException("HTTP 503 Service Unavailable")
            }

            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(
                since = sinceSeq,
                latestSeq = 2L,
                hasMore = false,
                events = listOf(
                    // Unrelated bookmark must still be applied.
                    SyncRemoteEvent(
                        serverSeq = 1L, eventId = "ev-bm-1", deviceId = "dev-other", deviceLabel = "Other",
                        entityType = SyncEntityType.BOOKMARK, syncId = "bm-remote",
                        bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                        op = SyncOp.UPSERT, revision = 1L, clientUpdatedAtMs = 1000L, serverReceivedAtMs = 1000L,
                        payloadJson = """{"chapterIndex":1,"blockIndex":3,"excerpt":"Remote BM"}""",
                    ),
                    // Concurrent remote edit to the annotation we have pending in outbox must NOT overwrite local row.
                    SyncRemoteEvent(
                        serverSeq = 2L, eventId = "ev-ann-remote", deviceId = "dev-other", deviceLabel = "Other",
                        entityType = SyncEntityType.ANNOTATION, syncId = "ann-pending",
                        bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                        op = SyncOp.UPSERT, revision = 2L, clientUpdatedAtMs = 1100L, serverReceivedAtMs = 1100L,
                        payloadJson = SyncWireCodec.encodeAnnotationPayload(
                            "note", "#FDE047", "Remote Overwrite", "Quote", 0, 1, 0, 5, null,
                        ),
                    ),
                ),
            )
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }
        coord.queueAnnotationUpsert(book, localAnn, eventId = "ev-local-pending")

        val res = coord.syncNow() as SyncRunResult.Offline
        assertTrue("reason must signal write failure", res.reason.contains("503"))
        assertEquals(2, res.pulled)
        assertEquals(1, store.outbox.size) // Pending outbox item preserved!
        assertEquals("Remote BM", store.bookmarks["bm-remote"]?.third)
        assertEquals(2L, store.getLastServerSeq("default"))
        // Pending local annotation was NOT overwritten by the remote pull.
        assertEquals("Local Edit", store.annotations.first { it.syncId == "ann-pending" }.noteText)
        assertEquals(1L, store.getAnnotationRevision("ann-pending"))
    }

    // ── #437: Detect restored/rolled-back server logs (seq rollback + reused seq + generation) ─

    @Test
    fun r437_detectsRestoredServerLogWhenSeqRollsBackOrReusesSequences() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "1".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        val serverEvents = ArrayList<SyncRemoteEvent>()
        var serverLatest = 0L
        var failPush = false

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                if (failPush) throw IOException("503 during restore")
                return SyncPushResponse(serverLatest, emptyList())
            }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                val matching = serverEvents.filter { it.serverSeq > sinceSeq }
                return SyncPullResponse(sinceSeq, serverLatest, false, matching)
            }
        }

        val coord = ReaderSyncCoordinator("dev-1", "Phone", store) { transport }

        // 1. Initial sync advances cursor to seq 3 with eventId "ev-orig-3".
        serverEvents.add(
            SyncRemoteEvent(
                3L, "ev-orig-3", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-orig",
                book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 1000L, 1000L,
                """{"chapterIndex":0,"blockIndex":1,"excerpt":"Original"}""",
            ),
        )
        serverLatest = 3L
        val initial = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, initial.pulled)
        assertEquals(3L, store.getLastServerSeq("default"))
        assertEquals("ev-orig-3", store.getLastServerEventId("default"))

        // 2. Intact server re-sync must NOT double-count or re-apply anchor event.
        val noop = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, noop.pulled)

        // 3. Server restores an older backup AND advances to seq 3 again with DIFFERENT eventIds (reused sequences!).
        serverEvents.clear()
        serverEvents.add(
            SyncRemoteEvent(
                2L, "ev-post-restore-2", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-restored-2",
                book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 2000L, 2000L,
                """{"chapterIndex":1,"blockIndex":2,"excerpt":"Post-Restore 2"}""",
            ),
        )
        serverEvents.add(
            SyncRemoteEvent(
                3L, "ev-post-restore-3", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-restored-3",
                book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 2100L, 2100L,
                """{"chapterIndex":1,"blockIndex":5,"excerpt":"Post-Restore 3"}""",
            ),
        )
        serverLatest = 3L

        // Queue a local outbox event while push is temporarily unavailable; rollback reset must preserve it.
        failPush = true
        coord.queuePositionUpdate(book, 2, 0, eventId = "ev-local-keep")
        val afterRestore = coord.syncNow() as SyncRunResult.Offline
        assertEquals(2, afterRestore.pulled)
        assertEquals(1, store.outbox.size)
        assertEquals("ev-local-keep", store.outbox.single().eventId)
        assertEquals("Post-Restore 2", store.bookmarks["bm-restored-2"]?.third)
        assertEquals("Post-Restore 3", store.bookmarks["bm-restored-3"]?.third)
        assertEquals("ev-post-restore-3", store.getLastServerEventId("default"))
        store.outbox.clear()
        failPush = false
        // 4. Server restores to an even older backup where latestSeq < savedCursor (1 < 3).
        serverEvents.clear()
        serverEvents.add(
            SyncRemoteEvent(
                1L, "ev-older-1", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-older-1",
                book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 3000L, 3000L,
                """{"chapterIndex":2,"blockIndex":1,"excerpt":"Older 1"}""",
            ),
        )
        serverLatest = 1L
        val afterRollback = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, afterRollback.pulled)
        assertEquals("Older 1", store.bookmarks["bm-older-1"]?.third)
        assertEquals(1L, store.getLastServerSeq("default"))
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
                return SyncPullResponse(sinceSeq, serverEvents.size.toLong(), false, serverEvents.filter { it.serverSeq > sinceSeq })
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
        // Must only request anchor (sinceSeq=0 for cursor=1) once, NOT reset cursor to 0 and re-pull ev-1.
        assertEquals("Second", store.bookmarks["bm-2"]?.third)
    }

    @Test
    fun r463_successorIsNotRebasedOntoRemoteConflictRevision() {
        val store = FullScopedMemoryStore()
        val book = SyncBookRef("b1", "3".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val ann = store.insertLocalAnnotation(book.bookId, syncId = "ann-c", revision = 1L, noteText = "A1")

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
        assertEquals(1, store.outbox.size)
        assertEquals("ev-a2", store.outbox.single().eventId)
        assertEquals(1L, store.outbox.single().baseRevision)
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
