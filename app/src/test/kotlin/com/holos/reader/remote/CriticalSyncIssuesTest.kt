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
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executor

class CriticalSyncIssuesTest {

    private class PausableExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
        fun drainAll() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class MemoryStore : SyncBookStore {
        val books = LinkedHashMap<String, SyncBookRef>()
        val seqByScope = HashMap<String, Long>()
        val outbox = LinkedHashMap<String, SyncOutboxEvent>()
        val conflicts = ArrayList<SyncConflictRecord>()
        val posRevsBySyncId = HashMap<String, Long>()
        val bookmarkRevs = HashMap<String, Long>()
        val annotationRevs = HashMap<String, Long>()
        val annotations = LinkedHashMap<String, BookAnnotation>()
        val deletedRevs = HashMap<Pair<SyncEntityType, String>, Long>()
        val oversizedAnnBytes = HashMap<String, Int>()
        private var nextConflictId = 1L
        private val bookmarkSyncIds = HashMap<Long, String>()
        private val annotationSyncIds = HashMap<Long, String>()

        override fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef? {
            if (!bookSha256.isNullOrBlank()) {
                books.values.firstOrNull { it.contentSha256.equals(bookSha256, ignoreCase = true) }?.let { return it }
            }
            return books.values.firstOrNull { it.editionGroupId == editionGroupId }
        }

        override fun loadSpine(bookId: String): List<SpineItem> = emptyList()
        override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> = emptyList()
        override fun getLastServerSeq(): Long = seqByScope["default"] ?: 0L
        override fun setLastServerSeq(seq: Long) { seqByScope["default"] = seq }
        override fun getLastServerSeq(logScope: String): Long = seqByScope[logScope] ?: 0L
        override fun setLastServerSeq(logScope: String, seq: Long) { seqByScope[logScope] = seq }
        override fun enqueueOutbox(event: SyncOutboxEvent) { outbox[event.eventId] = event }
        override fun listOutbox(limit: Int): List<SyncOutboxEvent> = outbox.values.take(limit)
        override fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
            outbox.values.filter { it.destinationScope == destinationScope }.take(limit)
        override fun removeOutbox(eventId: String) { outbox.remove(eventId) }
        override fun markOutboxSubmitted(eventId: String, baseRevision: Long?) {
            outbox[eventId]?.let {
                outbox[eventId] = it.copy(submitted = true, baseRevision = baseRevision ?: it.baseRevision)
            }
        }
        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean =
            outbox.values.any { it.entityType == entityType && it.syncId == syncId }
        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String): Boolean =
            outbox.values.any { it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope }

        var failConflictInsert = false
        override fun recordConflict(conflict: SyncConflictRecord): Long {
            if (failConflictInsert) return -1L
            val id = nextConflictId++
            conflicts.add(conflict.copy(id = id))
            return id
        }
        override fun listUnresolvedConflicts(): List<SyncConflictRecord> = conflicts.filter { !it.resolved }
        override fun markConflictResolved(conflictId: Long) {
            val idx = conflicts.indexOfFirst { it.id == conflictId }
            if (idx >= 0) conflicts[idx] = conflicts[idx].copy(resolved = true)
        }

        override fun getBookProgress(bookId: String): Pair<Int, Int> {
            val b = books[bookId] ?: return 0 to 0
            return b.lastChapter to b.lastBlock
        }
        override fun getBookPositionRevision(bookId: String): Long = posRevsBySyncId[bookId] ?: 0L
        override fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long = posRevsBySyncId[syncId] ?: 0L
        override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) { posRevsBySyncId[bookId] = revision }
        override fun updatePositionRevisionForSyncId(bookId: String, syncId: String, revision: Long, locatorJson: String?) {
            posRevsBySyncId[syncId] = revision
        }
        override fun recordDeletedEntityRevision(entityType: SyncEntityType, syncId: String, revision: Long) {
            deletedRevs[entityType to syncId] = maxOf(deletedRevs[entityType to syncId] ?: 0L, revision)
        }
        override fun getDeletedEntityRevision(entityType: SyncEntityType, syncId: String): Long =
            deletedRevs[entityType to syncId] ?: 0L
        override fun applyRemotePosition(bookId: String, spineIndex: Int, blockIndex: Int, revision: Long, locatorJson: String?, updatedAtMs: Long) {
            books[bookId]?.let { books[bookId] = it.copy(lastChapter = spineIndex, lastBlock = blockIndex) }
        }

        override fun ensureBookmarkSyncId(bookmarkId: Long): Pair<String, Long> {
            val id = bookmarkSyncIds.getOrPut(bookmarkId) { "bm-$bookmarkId" }
            return id to (bookmarkRevs[id] ?: 0L)
        }
        override fun getBookmarkRevision(syncId: String): Long = bookmarkRevs[syncId] ?: 0L
        override fun updateBookmarkRevision(syncId: String, revision: Long) { bookmarkRevs[syncId] = revision }
        override fun upsertSyncedBookmark(syncId: String, bookId: String, chapterIndex: Int, blockIndex: Int, excerpt: String, locatorJson: String?, revision: Long, createdAtMs: Long) {
            bookmarkRevs[syncId] = revision
        }
        override fun deleteSyncedBookmark(syncId: String) { bookmarkRevs.remove(syncId) }

        override fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long> {
            val id = annotationSyncIds.getOrPut(annotationId) { "ann-$annotationId" }
            return id to (annotationRevs[id] ?: 0L)
        }
        override fun getAnnotationRevision(syncId: String): Long = annotationRevs[syncId] ?: 0L
        override fun getAnnotationBySyncId(syncId: String): BookAnnotation? = annotations[syncId]
        override fun updateAnnotationRevision(syncId: String, revision: Long) { annotationRevs[syncId] = revision }
        override fun upsertSyncedAnnotation(
            syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String, quote: String,
            spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?, revision: Long, updatedAtMs: Long,
        ) {
            annotations[syncId] = BookAnnotation(
                id = annotations.size + 1L, bookId = bookId, kind = kind, colorHex = colorHex,
                noteText = noteText, quote = quote, spineIndex = spineIndex, blockIndex = blockIndex,
                startOffset = startOffset, endOffset = endOffset, locatorJson = locatorJson,
                createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
            )
            annotationSyncIds[annotations[syncId]!!.id] = syncId
            annotationRevs[syncId] = revision
        }
        override fun deleteSyncedAnnotation(syncId: String) {
            annotations.remove(syncId)
        }
        override fun setAnnotationOversizedBytes(syncId: String, payloadBytes: Int?) {
            if (payloadBytes == null) oversizedAnnBytes.remove(syncId) else oversizedAnnBytes[syncId] = payloadBytes
        }
        override fun getAnnotationOversizedBytes(syncId: String): Int? = oversizedAnnBytes[syncId]
    }

    private class RecordingServerTransport : SyncTransport {
        val pushedBodies = ArrayList<String>()
        var seq = 0L
        private val entities = HashMap<Pair<SyncEntityType, String>, Pair<Long, Map<String, Any?>>>()
        private val log = ArrayList<SyncRemoteEvent>()

        @Suppress("UNCHECKED_CAST")
        override fun pushEvents(bodyJson: String): SyncPushResponse {
            pushedBodies.add(bodyJson)
            val root = SyncWireCodec.parseJsonObject(bodyJson)!!
            val deviceId = root["deviceId"] as String
            val deviceLabel = root["deviceLabel"] as String
            val events = root["events"] as List<Map<String, Any?>>
            val results = ArrayList<SyncPushResultItem>()
            for (ev in events) {
                val eventId = ev["eventId"] as String
                val type = SyncEntityType.fromWire(ev["entityType"] as String)!!
                val syncId = ev["syncId"] as String
                val baseRev = (ev["baseRevision"] as Number).toLong()
                val op = SyncOp.fromWire(ev["op"] as String)!!
                val bookSha = ev["bookSha256"] as? String
                val editionGroup = ev["editionGroupId"] as String
                val ts = (ev["clientUpdatedAtMs"] as Number).toLong()
                val payload = ev["payload"] as? Map<String, Any?> ?: emptyMap()
                val key = type to syncId
                val current = entities[key]
                val currentRev = current?.first ?: 0L
                if (baseRev != currentRev) {
                    val serverEntity = current?.second ?: mapOf("deleted" to false, "payload" to emptyMap<String, Any?>())
                    results.add(
                        SyncPushResultItem(
                            eventId = eventId,
                            entityType = type,
                            syncId = syncId,
                            status = "conflict",
                            serverSeq = seq,
                            revision = currentRev,
                            serverEntityJson = SyncWireCodec.encodeAny(serverEntity),
                        ),
                    )
                    continue
                }
                val nextRev = currentRev + 1L
                seq += 1L
                val entityMap = mapOf(
                    "deviceLabel" to deviceLabel,
                    "clientUpdatedAtMs" to ts,
                    "deleted" to (op == SyncOp.DELETE),
                    "payload" to payload,
                )
                entities[key] = nextRev to entityMap
                log.add(
                    SyncRemoteEvent(
                        serverSeq = seq, eventId = eventId, deviceId = deviceId, deviceLabel = deviceLabel,
                        entityType = type, syncId = syncId, bookSha256 = bookSha, editionGroupId = editionGroup,
                        op = op, revision = nextRev, clientUpdatedAtMs = ts, serverReceivedAtMs = ts,
                        payloadJson = SyncWireCodec.encodeAny(payload),
                    ),
                )
                results.add(SyncPushResultItem(eventId, type, syncId, "applied", seq, nextRev, null))
            }
            return SyncPushResponse(seq, results)
        }

        override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
            val matching = log.filter { it.serverSeq > sinceSeq }.take(limit)
            return SyncPullResponse(sinceSeq, seq, false, matching)
        }
    }

    private fun sampleBook() = SyncBookRef("b1", "sha-book-1", "Книга", "Автор", 0, 0)

    // --- #441: Destination snapshot bound at mutation entry ---

    @Test
    fun r441_queuedMutationsStayBoundToCapturedDestinationWhenSwitchingAccountsOrDisabling() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val scopeA = ReaderSyncCoordinator.computeLogScope("https://sync.example", "multi-owner-v1", "owner-a")
        val scopeB = ReaderSyncCoordinator.computeLogScope("https://sync.example", "multi-owner-v1", "owner-b")
        val transportA = RecordingServerTransport()
        val transportB = RecordingServerTransport()

        var activeScope: String? = scopeA
        val executor = PausableExecutor()
        val bridge = ReaderSyncMutationBridge(
            executor = executor,
            captureDestinationScope = { activeScope },
            withCoordinator = { block ->
                val coord = ReaderSyncCoordinator(
                    deviceId = "dev-1",
                    deviceLabel = "Phone",
                    store = store,
                    logScopeProvider = { activeScope ?: "default" },
                    transportProvider = {
                        when (activeScope) {
                            scopeA -> transportA
                            scopeB -> transportB
                            else -> null
                        }
                    },
                )
                block(coord)
            },
        )

        val ann = BookAnnotation(
            id = 10L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Нотатка акаунта А", quote = "Цитата", spineIndex = 1, blockIndex = 2,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )

        assertTrue(bridge.enqueueAnnotationUpsert(sampleBook(), ann))
        assertTrue(bridge.enqueueBookmarkUpsert(sampleBook(), 20L, 1, 3, "Закладка А"))
        assertTrue(bridge.enqueuePositionUpdate(sampleBook(), 2, 5))
        assertTrue(bridge.enqueueBookmarkDelete(sampleBook(), "bm-old", 1L))
        assertTrue(bridge.enqueueAnnotationDelete(sampleBook(), "ann-old", 1L))

        // Switch to destination B BEFORE the worker executes!
        activeScope = scopeB
        executor.drainAll()

        // Zero traffic to B, and all 5 rows remain scoped strictly to A.
        assertTrue("B must receive zero pushes", transportB.pushedBodies.isEmpty())
        assertEquals(0, store.listOutbox(64, scopeB).size)
        assertEquals(5, store.listOutbox(64, scopeA).size)

        // Disable sync: mutations rejected synchronously and zero traffic sent.
        activeScope = null
        assertFalse(bridge.enqueuePositionUpdate(sampleBook(), 3, 1))
        executor.drainAll()
        assertTrue(transportA.pushedBodies.isEmpty())
        assertTrue(transportB.pushedBodies.isEmpty())

        // Re-select destination A and sync: A receives all 5 queued events.
        activeScope = scopeA
        val coordA = ReaderSyncCoordinator("dev-1", "Phone", store, { scopeA }, { transportA })
        val res = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(5, res.pushed)
        assertEquals(0, store.listOutbox(64, scopeA).size)
        assertTrue(transportB.pushedBodies.isEmpty())
    }

    // --- #439: Conflict presentation and destination-scoped UI resolution ---

    @Test
    fun r439_noteConflictPreservesDestinationScopeAndConvergesAcrossDevices() {
        val server = RecordingServerTransport()
        val scopeA = ReaderSyncCoordinator.computeLogScope("https://sync.example", "multi-owner-v1", "owner-a")
        val scopeB = ReaderSyncCoordinator.computeLogScope("https://sync.example", "multi-owner-v1", "owner-b")
        val transportB = RecordingServerTransport()

        val storeA = MemoryStore().apply { books["b1"] = sampleBook() }
        val storeB = MemoryStore().apply { books["b1"] = sampleBook() }
        val coordA = ReaderSyncCoordinator("dev-a", "Tablet A", storeA, { scopeA }, { server })
        val coordB = ReaderSyncCoordinator("dev-b", "Phone B", storeB, { scopeA }, { server })

        // 1. Seed shared note at rev 1 on both devices.
        val initial = BookAnnotation(
            id = 1L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Початкова нотатка", quote = "Уривок", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        coordA.queueAnnotationUpsert(sampleBook(), initial, destinationScope = scopeA)
        coordA.syncNow()
        coordB.syncNow()
        val syncId = storeB.annotations.keys.single()
        val annOnB = storeB.annotations[syncId]!!

        // 2. Device A edits and commits rev 2.
        coordA.queueAnnotationUpsert(sampleBook(), initial.copy(noteText = "Версія планшета A"), destinationScope = scopeA)
        coordA.syncNow()

        // 3. Device B edits offline against rev 1 -> conflict recorded with destinationScope = scopeA.
        coordB.queueAnnotationUpsert(sampleBook(), annOnB.copy(noteText = "Локальна версія телефона B"), destinationScope = scopeA)
        val syncRes = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(1, syncRes.conflicts)

        val conflict = storeB.listUnresolvedConflicts().single()
        assertEquals(scopeA, conflict.destinationScope)
        val presentation = SyncConflictPresentation.describeAnnotationConflict(conflict)
        assertEquals("Локальна версія телефона B", presentation.localNoteText)
        assertEquals("Версія планшета A", presentation.remoteNoteText)
        assertEquals("Tablet A", presentation.remoteDeviceLabel)
        assertEquals(
            listOf(
                SyncConflictResolution.KEEP_REMOTE,
                SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION,
                SyncConflictResolution.KEEP_BOTH,
            ),
            presentation.availableResolutions,
        )

        // 4. Switch active destination to B before resolving conflict -> retry must stay bound to scopeA!
        var activeScope: String? = scopeB
        val exec = PausableExecutor()
        val bridge = ReaderSyncMutationBridge(
            executor = exec,
            captureDestinationScope = { activeScope },
            withCoordinator = { block ->
                block(
                    ReaderSyncCoordinator(
                        deviceId = "dev-b",
                        deviceLabel = "Phone B",
                        store = storeB,
                        logScopeProvider = { activeScope ?: "default" },
                        transportProvider = { if (activeScope == scopeA) server else transportB },
                    ),
                )
            },
        )
        bridge.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION)
        exec.drainAll()

        assertTrue(storeB.listUnresolvedConflicts().isEmpty())
        assertTrue("Switched destination B must receive zero traffic", transportB.pushedBodies.isEmpty())
        assertEquals(1, storeB.listOutbox(64, scopeA).size)
        assertEquals(0, storeB.listOutbox(64, scopeB).size)

        // 5. Switch back to A -> retry pushes rev 3 and both devices converge on Phone B's chosen edit.
        coordB.syncNow()
        coordA.syncNow()
        assertEquals("Локальна версія телефона B", storeA.annotations[syncId]?.noteText)
        assertEquals("Локальна версія телефона B", storeB.annotations[syncId]?.noteText)
    }

    @Test
    fun r439_editVsDeleteConflictOmitsKeepBothAndPreservesDeleteChoice() {
        val conflict = SyncConflictRecord(
            id = 1L,
            entityType = SyncEntityType.ANNOTATION,
            syncId = "ann-1",
            bookId = "b1",
            localJson = """{"op":"delete","editionGroupId":"work:k|a","payload":{}}""",
            remoteJson = """{"deleted":false,"deviceLabel":"Tablet","payload":{"noteText":"Remote text","quote":"Q"}}""",
            remoteDeviceLabel = "Tablet",
            serverRevision = 2L,
            destinationScope = "scope-a",
        )
        val view = SyncConflictPresentation.describeAnnotationConflict(conflict)
        assertEquals(SyncOp.DELETE, view.localOp)
        assertEquals(
            listOf(SyncConflictResolution.KEEP_REMOTE, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION),
            view.availableResolutions,
        )
    }

    // --- #433: Full annotation text preservation & over-budget guard ---

    @Test
    fun r433_longUkrainianNoteOver8192CharsRoundTripsAcrossColorEditWithoutTruncation() {
        val server = RecordingServerTransport()
        val storeA = MemoryStore().apply { books["b1"] = sampleBook() }
        val storeB = MemoryStore().apply { books["b1"] = sampleBook() }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }, { server })
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }, { server })

        val tailMarker = "ФІНАЛЬНЕ_РЕЧЕННЯ_ЗБЕРЕЖЕНО."
        val longNote = "У".repeat(8260 - tailMarker.length) + tailMarker
        assertEquals(8260, longNote.length)

        val annA = BookAnnotation(
            id = 1L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = longNote, quote = "Цитата", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        coordA.queueAnnotationUpsert(sampleBook(), annA, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        val syncId = storeB.annotations.keys.single()
        val receivedOnB = storeB.annotations[syncId]!!
        assertEquals(longNote, receivedOnB.noteText)

        // Device B changes only the color and syncs back to A.
        coordB.queueAnnotationUpsert(sampleBook(), receivedOnB.copy(colorHex = "#93C5FD"), destinationScope = "s1")
        coordB.syncNow()
        coordA.syncNow()

        assertEquals("#93C5FD", storeA.annotations[syncId]?.colorHex)
        assertEquals(longNote, storeA.annotations[syncId]?.noteText)
        assertTrue(storeA.annotations[syncId]!!.noteText.endsWith(tailMarker))
    }

    @Test
    fun r433_overBudgetNoteIsNotTruncatedOrQueuedAndClearsStatusWhenShortened() {
        val server = RecordingServerTransport()
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }, { server })

        // 20,000 Cyrillic chars = 40,000 UTF-8 bytes > 32,768 server limit.
        val hugeNote = "Я".repeat(20_000)
        val ann = BookAnnotation(
            id = 5L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = hugeNote, quote = "Цитата", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )

        try {
            coord.queueAnnotationUpsert(sampleBook(), ann, destinationScope = "s1")
            fail("Expected SyncPayloadTooLargeException")
        } catch (e: SyncPayloadTooLargeException) {
            assertTrue(e.payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)
        }

        // Outbox must stay empty (no truncated revision published) and oversized status recorded.
        assertTrue(store.listOutbox(64, "s1").isEmpty())
        val syncId = store.ensureAnnotationSyncId(5L).first
        val recordedBytes = store.getAnnotationOversizedBytes(syncId)
        assertNotNull(recordedBytes)
        assertTrue(recordedBytes!! > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)

        // Once shortened to fit, oversized marker clears and event enqueues normally.
        coord.queueAnnotationUpsert(sampleBook(), ann.copy(noteText = "Коротка нотатка"), destinationScope = "s1")
        assertNull(store.getAnnotationOversizedBytes(syncId))
        assertEquals(1, store.listOutbox(64, "s1").size)
    }

    @Test
    fun r433_truncateUtf16SafeNeverSplitsSurrogatePairs() {
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units
        val input = "a".repeat(511) + emoji + "tail"
        val truncated = SyncWireCodec.truncateUtf16Safe(input, 512)
        assertEquals(511, truncated.length)
        assertFalse(Character.isHighSurrogate(truncated.last()))
    }

    @Test
    fun r439_failedConflictInsertDoesNotDropOutboxOrOverwriteLocalAnnotation() {
        val store = MemoryStore().apply {
            books["b1"] = sampleBook()
            failConflictInsert = true
        }
        val ann = BookAnnotation(
            id = 11L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Локальна правка", quote = "Цитата", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        val syncId = store.ensureAnnotationSyncId(11L).first
        store.annotations[syncId] = ann

        val conflictTransport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val root = SyncWireCodec.parseJsonObject(bodyJson)!!
                @Suppress("UNCHECKED_CAST")
                val ev = (root["events"] as List<Map<String, Any?>>).single()
                val remoteEntity = """{"deleted":false,"deviceLabel":"Phone B","clientUpdatedAtMs":500,"payload":{"kind":"note","colorHex":"#93C5FD","noteText":"Remote","quote":"Цитата","spineIndex":0,"blockIndex":0,"startOffset":0,"endOffset":6}}"""
                return SyncPushResponse(
                    results = listOf(
                        SyncPushResultItem(
                            eventId = ev["eventId"] as String,
                            entityType = SyncEntityType.ANNOTATION,
                            syncId = syncId,
                            status = "conflict",
                            serverSeq = 1L,
                            revision = 2L,
                            serverEntityJson = remoteEntity,
                        ),
                    ),
                    latestSeq = 1L,
                )
            }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse =
                SyncPullResponse(sinceSeq = sinceSeq, latestSeq = 1L, hasMore = false, events = emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }, { conflictTransport })
        coord.queueAnnotationUpsert(sampleBook(), ann, destinationScope = "s1")
        val result = coord.syncNow()
        assertTrue(result is SyncRunResult.Offline)
        assertEquals("Локальна правка", store.annotations[syncId]?.noteText)
        assertEquals(1, store.listOutbox(64, "s1").size)
    }

    @Test
    fun r439_doubleResolveConflictIsNoOp() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }, { null })
        val localEnvelope = """{"op":"upsert","editionGroupId":"${sampleBook().editionGroupId}","payload":{"kind":"note","colorHex":"#FDE047","noteText":"Mine","quote":"Q","spineIndex":0,"blockIndex":0,"startOffset":0,"endOffset":1}}"""
        val id = store.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.ANNOTATION, syncId = "ann-dup", bookId = "b1",
                localJson = localEnvelope, remoteJson = "{}", remoteDeviceLabel = "B",
                remoteUpdatedAtMs = 100L, serverRevision = 2L, destinationScope = "s1",
            ),
        )
        val conflict = store.listUnresolvedConflicts().single { it.id == id }
        coord.resolveConflict(conflict, SyncConflictResolution.KEEP_BOTH)
        assertEquals(1, store.listOutbox(64, "s1").size)
        // Second click must not create a duplicate annotation or outbox entry.
        coord.resolveConflict(conflict, SyncConflictResolution.KEEP_BOTH)
        assertEquals(1, store.listOutbox(64, "s1").size)
    }

    @Test
    fun r441_disableSyncBetweenEnqueueAndDrainProducesZeroOutgoingRequests() {
        val exec = PausableExecutor()
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        var activeScope: String? = "scope-A"
        var networkCalls = 0
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse { networkCalls++; error("Should not push") }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse { networkCalls++; error("Should not pull") }
        }
        val coord = ReaderSyncCoordinator.withBindingProvider(
            deviceId = "dev-a", deviceLabel = "A", store = store,
            bindingProvider = { activeScope?.let { SyncTransportBinding(it, transport) } },
        )
        val bridge = ReaderSyncMutationBridge(exec, { activeScope }, { it(coord) })
        assertTrue(bridge.enqueuePositionUpdate(sampleBook(), 1, 2))
        // User disables sync before background executor runs.
        activeScope = null
        exec.drainAll()
        assertEquals(0, networkCalls)
        assertEquals(1, store.listOutbox(64, "scope-A").size)
    }

    @Test
    fun r433_remoteColorUpdateAndTombstoneDoNotOverwriteOversizedLocalNote() {
        val server = RecordingServerTransport()
        val storeA = MemoryStore().apply { books["b1"] = sampleBook() }
        val storeB = MemoryStore().apply { books["b1"] = sampleBook() }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }, { server })
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }, { server })

        val initial = BookAnnotation(
            id = 21L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Initial", quote = "Цитата", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        coordA.queueAnnotationUpsert(sampleBook(), initial, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        val syncId = storeB.annotations.keys.single()
        val hugeNote = "Я".repeat(20_000)
        val oversizedAnn = initial.copy(noteText = hugeNote)
        storeA.annotations[syncId] = oversizedAnn
        try {
            coordA.queueAnnotationUpsert(sampleBook(), oversizedAnn, destinationScope = "s1")
            fail("Expected SyncPayloadTooLargeException")
        } catch (_: SyncPayloadTooLargeException) {
        }

        // Device B performs a color-only update -> Device A pulls and must preserve its full oversized note as a conflict.
        val annOnB = storeB.annotations[syncId]!!
        coordB.queueAnnotationUpsert(sampleBook(), annOnB.copy(colorHex = "#93C5FD"), destinationScope = "s1")
        coordB.syncNow()
        val pullRes1 = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(1, pullRes1.conflicts)
        assertEquals(hugeNote, storeA.annotations[syncId]?.noteText)
        assertTrue(storeA.listUnresolvedConflicts().any { it.syncId == syncId && it.localJson.contains(hugeNote.take(100)) })

        // Device B deletes the annotation -> Device A pulls tombstone and must still preserve its oversized local note.
        coordB.queueAnnotationDelete(sampleBook(), syncId, storeB.getAnnotationRevision(syncId), destinationScope = "s1")
        coordB.syncNow()
        val pullRes2 = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(1, pullRes2.conflicts)
        assertEquals(hugeNote, storeA.annotations[syncId]?.noteText)
    }
}
