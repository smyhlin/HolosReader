package com.holos.reader.remote

import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookmarkRecord
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import com.holos.reader.ui.TocSheetController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.cert.Certificate
import java.util.concurrent.Executor
import javax.net.ssl.HttpsURLConnection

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
        val bookmarks = LinkedHashMap<String, BookmarkRecord>()
        val annotationRevs = HashMap<String, Long>()
        val annotations = LinkedHashMap<String, BookAnnotation>()
        val spines = HashMap<String, List<SpineItem>>()
        val chapterBlocks = HashMap<Pair<String, Int>, List<ReaderBlock>>()
        val deletedRevs = HashMap<Pair<SyncEntityType, String>, Long>()
        val oversizedAnnBytes = HashMap<Pair<String, String>, Int>()
        val oversizedBmBytes = HashMap<Pair<String, String>, Int>()
        val isolatedOutbox = LinkedHashMap<String, SyncOutboxEvent>()
        private var nextConflictId = 1L
        private val bookmarkSyncIds = HashMap<Long, String>()
        val annotationSyncIds = HashMap<Long, String>()

        val pendingRehydration = HashMap<String, MutableSet<String>>()
        override fun listPendingBookRehydrationShas(destinationScope: String): Set<String> =
            pendingRehydration[destinationScope]?.toSet().orEmpty()
        override fun clearPendingBookRehydration(destinationScope: String, contentSha256: String) {
            pendingRehydration[destinationScope]?.remove(contentSha256.lowercase())
        }
        fun queuePendingRehydration(destinationScope: String, contentSha256: String) {
            pendingRehydration.getOrPut(destinationScope) { LinkedHashSet() }.add(contentSha256.lowercase())
        }

        override fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef? {
            if (!bookSha256.isNullOrBlank()) {
                books.values.firstOrNull { it.contentSha256.equals(bookSha256, ignoreCase = true) }?.let { return it }
            }
            return books.values.firstOrNull { SyncWireCodec.editionGroupIdMatches(it.title, it.author, editionGroupId) }
        }

        override fun findBookById(bookId: String): SyncBookRef? = books[bookId]
        override fun findBookIdForScopedEntity(entityType: SyncEntityType, syncId: String, scope: String): String? = when (entityType) {
            SyncEntityType.ANNOTATION -> annotations[syncId]?.bookId
            SyncEntityType.BOOKMARK -> bookmarks[syncId]?.bookId
            SyncEntityType.POSITION -> null
        }

        override fun loadSpine(bookId: String): List<SpineItem> = spines[bookId] ?: emptyList()
        override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> =
            chapterBlocks[bookId to spineIndex] ?: emptyList()
        override fun getLastServerSeq(): Long = seqByScope["default"] ?: 0L
        override fun setLastServerSeq(seq: Long) { seqByScope["default"] = seq }
        override fun getLastServerSeq(logScope: String): Long = seqByScope[logScope] ?: 0L
        override fun setLastServerSeq(logScope: String, seq: Long) { seqByScope[logScope] = seq }
        override fun enqueueOutbox(event: SyncOutboxEvent) { outbox[event.eventId] = event }
        override fun listOutbox(limit: Int): List<SyncOutboxEvent> = outbox.values.take(limit)
        override fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
            outbox.values.filter { it.destinationScope == destinationScope }.take(limit)
        override fun removeOutbox(eventId: String) { outbox.remove(eventId) }
        override fun isolateOversizedOutbox(eventId: String) {
            outbox.remove(eventId)?.let { isolatedOutbox[eventId] = it }
        }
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
        override fun findLatestConflict(entityType: SyncEntityType, syncId: String, destinationScope: String): SyncConflictRecord? =
            conflicts.asSequence().filter { !it.resolved && it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope }
                .maxWithOrNull(compareBy(SyncConflictRecord::serverRevision, SyncConflictRecord::id))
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
            val existingId = bookmarks[syncId]?.id ?: ((bookmarks.values.maxOfOrNull { it.id } ?: 0L) + 1L)
            bookmarks[syncId] = BookmarkRecord(existingId, bookId, chapterIndex, blockIndex, excerpt, createdAtMs, locatorJson)
            bookmarkSyncIds[existingId] = syncId
            bookmarkRevs[syncId] = revision
        }
        override fun deleteSyncedBookmark(syncId: String) {
            bookmarks.remove(syncId)?.let { bookmarkSyncIds.remove(it.id) }
            bookmarkRevs.remove(syncId)
        }

        override fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long> {
            val id = annotationSyncIds.getOrPut(annotationId) { "ann-$annotationId" }
            return id to (annotationRevs[id] ?: 0L)
        }
        override fun getAnnotationRevision(syncId: String): Long = annotationRevs[syncId] ?: 0L
        override fun getAnnotationBySyncId(syncId: String, scope: String): BookAnnotation? = annotations[syncId]
        override fun updateAnnotationRevision(syncId: String, revision: Long) { annotationRevs[syncId] = revision }
        override fun getBoundEntityId(type: SyncEntityType, localId: Long, scope: String): String? = when (type) {
            SyncEntityType.ANNOTATION -> annotationSyncIds[localId]
            SyncEntityType.BOOKMARK -> bookmarkSyncIds[localId]
            SyncEntityType.POSITION -> null
        }
        override fun getAnnotationById(annotationId: Long): BookAnnotation? =
            annotations.values.firstOrNull { it.id == annotationId }
        override fun updateAnnotationById(
            annotationId: Long,
            colorHex: String,
            noteText: String,
            updatedAtMs: Long,
        ): Boolean {
            val entry = annotations.entries.firstOrNull { it.value.id == annotationId } ?: return false
            val kind = if (noteText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
            annotations[entry.key] = entry.value.copy(
                kind = kind,
                colorHex = colorHex,
                noteText = noteText,
                updatedAtMs = updatedAtMs,
            )
            return true
        }
        override fun deleteAnnotationById(annotationId: Long): Boolean {
            val entry = annotations.entries.firstOrNull { it.value.id == annotationId } ?: return false
            annotations.remove(entry.key)
            annotationSyncIds.remove(annotationId)
            return true
        }
        override fun upsertScopedAnnotation(
            scope: String, syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String,
            quote: String, spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?,
            revision: Long, updatedAtMs: Long, createdAtMs: Long,
        ) {
            val existing = annotations[syncId]
            val existingId = existing?.id
                ?: annotationSyncIds.entries.firstOrNull { it.value == syncId }?.key
                ?: ((annotations.values.maxOfOrNull { it.id } ?: 0L) + 1L)
            val resolvedCreated = existing?.createdAtMs ?: createdAtMs.takeIf { it > 0L } ?: updatedAtMs
            annotations[syncId] = BookAnnotation(
                id = existingId, bookId = bookId, kind = kind, colorHex = colorHex,
                noteText = noteText, quote = quote, spineIndex = spineIndex, blockIndex = blockIndex,
                startOffset = startOffset, endOffset = endOffset, locatorJson = locatorJson,
                createdAtMs = resolvedCreated, updatedAtMs = updatedAtMs,
            )
            annotationSyncIds[existingId] = syncId
            annotationRevs[syncId] = revision
        }
        override fun upsertSyncedAnnotation(
            syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String, quote: String,
            spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?, revision: Long, updatedAtMs: Long,
        ) = upsertScopedAnnotation(
            "default", syncId, bookId, kind, colorHex, noteText, quote, spineIndex, blockIndex,
            startOffset, endOffset, locatorJson, revision, updatedAtMs, updatedAtMs,
        )
        override fun deleteSyncedAnnotation(syncId: String) {
            val removed = annotations.remove(syncId)
            if (removed != null) annotationSyncIds.remove(removed.id)
            annotationRevs.remove(syncId)
        }
        override fun setAnnotationOversizedBytes(scope: String, syncId: String, payloadBytes: Int?) {
            val key = scope to syncId
            if (payloadBytes == null) oversizedAnnBytes.remove(key) else oversizedAnnBytes[key] = payloadBytes
        }
        fun getAnnotationOversizedBytes(syncId: String, scope: String): Int? = oversizedAnnBytes[scope to syncId]
        override fun setBookmarkOversizedBytes(scope: String, syncId: String, payloadBytes: Int?) {
            val key = scope to syncId
            if (payloadBytes == null) oversizedBmBytes.remove(key) else oversizedBmBytes[key] = payloadBytes
        }
        fun getBookmarkOversizedBytes(syncId: String, scope: String): Int? = oversizedBmBytes[scope to syncId]
    }

    private class RecordingServerTransport : SyncTransport {
        val pushedBodies = ArrayList<String>()
        var pullRequests = 0
            private set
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
                    val serverEntityJson = current?.second?.let(SyncWireCodec::encodeAny)
                    results.add(
                        SyncPushResultItem(
                            eventId = eventId,
                            entityType = type,
                            syncId = syncId,
                            status = "conflict",
                            serverSeq = seq,
                            revision = currentRev,
                            serverEntityJson = serverEntityJson,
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
            pullRequests++
            val matching = log.filter { it.serverSeq > sinceSeq }
            return SyncPullResponse(sinceSeq, seq, matching.size > limit, matching.take(limit))
        }
    }

    private fun sampleBook() = SyncBookRef("b1", "sha-book-1", "Книга", "Автор", 0, 0)

    private fun mutationBridge(
        executor: Executor,
        store: MemoryStore,
        active: () -> String?,
        transport: (String) -> SyncTransport,
    ): ReaderSyncMutationBridge {
        val origin = ReaderOrigin.parse("https://sync.example")
        fun target(scope: String) = VerifiedSyncDestination(ReaderServerSettings.Endpoint(origin, "fixture-token"), scope, scope)
        fun coordinator(captured: VerifiedSyncDestination) = ReaderSyncCoordinator(
            deviceId = "bridge-device", deviceLabel = "Phone B", store = store,
            logScopeProvider = { captured.scope }, maySync = { captured.matches(active()?.let(::target)) },
            transportProvider = { transport(captured.scope) },
        )
        return ReaderSyncMutationBridge(
            executor, { active()?.let(::target) }, { captured, work -> work(coordinator(captured)) },
            requestSync = { captured -> coordinator(captured).syncNow(expectedScope = captured.scope) },
        )
    }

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
        val bridge = mutationBridge(executor, store, { activeScope }) { if (it == scopeA) transportA else transportB }

        val ann = BookAnnotation(
            id = 10L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Нотатка акаунта А", quote = "Цитата", spineIndex = 1, blockIndex = 2,
            startOffset = 0, endOffset = 6, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )

        assertTrue(bridge.enqueue { it.queueAnnotationUpsert(sampleBook(), ann) })
        assertTrue(bridge.enqueue { it.queueBookmarkUpsert(sampleBook(), 20L, 1, 3, "Закладка А") })
        assertTrue(bridge.enqueue { it.queuePositionUpdate(sampleBook(), 2, 5) })
        assertTrue(bridge.enqueue { it.queueBookmarkDelete(sampleBook(), "bm-old", 1L) })
        assertTrue(bridge.enqueue { it.queueAnnotationDelete(sampleBook(), "ann-old", 1L) })

        // Switch destinations after accepting edits but before their worker is released.
        activeScope = scopeB
        executor.drainAll()

        // Zero traffic to B, and all 5 rows remain scoped strictly to A.
        assertTrue("B must receive zero pushes", transportB.pushedBodies.isEmpty())
        assertEquals("B must receive zero pulls", 0, transportB.pullRequests)
        assertEquals(0, store.listOutbox(64, scopeB).size)
        assertEquals(5, store.listOutbox(64, scopeA).size)

        // Disable sync: mutations rejected synchronously and zero traffic sent.
        activeScope = null
        assertFalse(bridge.enqueue { it.queuePositionUpdate(sampleBook(), 3, 1) })
        executor.drainAll()
        assertTrue(transportA.pushedBodies.isEmpty())
        assertTrue(transportB.pushedBodies.isEmpty())
        assertEquals(0, transportA.pullRequests + transportB.pullRequests)

        // Re-select destination A and sync: A receives all 5 queued events.
        activeScope = scopeA
        val coordA = ReaderSyncCoordinator("dev-1", "Phone", store, { scopeA }) { transportA }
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
        val coordA = ReaderSyncCoordinator("dev-a", "Tablet A", storeA, { scopeA }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "Phone B", storeB, { scopeA }) { server }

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
        val edited = annOnB.copy(noteText = "Локальна версія телефона B")
        storeB.annotations[syncId] = edited
        coordB.queueAnnotationUpsert(sampleBook(), edited, destinationScope = scopeA)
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

        // 4. Lose approval for the original account after opening the conflict, before executing the choice.
        var activeScope: String? = scopeA
        val exec = PausableExecutor()
        val bridge = mutationBridge(exec, storeB, { activeScope }) { if (it == scopeA) server else transportB }
        var resolved: Boolean? = null
        bridge.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION) { resolved = it }
        activeScope = scopeB
        exec.drainAll()

        assertEquals(false, resolved)
        assertEquals(conflict, storeB.listUnresolvedConflicts().single())
        assertEquals("Версія планшета A", storeB.annotations[syncId]?.noteText)
        assertTrue("Switched destination B must receive zero pushes", transportB.pushedBodies.isEmpty())
        assertEquals("Switched destination B must receive zero pulls", 0, transportB.pullRequests)
        assertTrue(storeB.outbox.isEmpty())

        // 5. Restore the original approval, explicitly choose again, and both devices converge.
        activeScope = scopeA
        bridge.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION) { resolved = it }
        exec.drainAll()
        assertEquals(true, resolved)
        assertTrue(storeB.listUnresolvedConflicts().isEmpty())
        assertTrue(storeB.outbox.isEmpty())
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
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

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
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }) { server }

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
        val recordedBytes = store.getAnnotationOversizedBytes(syncId, "s1")
        assertNotNull(recordedBytes)
        assertTrue(recordedBytes!! > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)

        // Once shortened to fit, oversized marker clears and event enqueues normally.
        coord.queueAnnotationUpsert(sampleBook(), ann.copy(noteText = "Коротка нотатка"), destinationScope = "s1")
        assertNull(store.getAnnotationOversizedBytes(syncId, "s1"))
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
                SyncPullResponse(since = sinceSeq, latestSeq = 1L, hasMore = false, events = emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }) { conflictTransport }
        coord.queueAnnotationUpsert(sampleBook(), ann, destinationScope = "s1")
        val result = coord.syncNow()
        assertTrue(result is SyncRunResult.Offline)
        assertEquals("Локальна правка", store.annotations[syncId]?.noteText)
        assertEquals(1, store.listOutbox(64, "s1").size)
    }

    @Test
    fun r439_doubleResolveConflictIsNoOp() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }) { RecordingServerTransport() }
        val localEnvelope = """{"op":"upsert","editionGroupId":"${sampleBook().editionGroupId}","payload":{"kind":"note","colorHex":"#FDE047","noteText":"Mine","quote":"Q","spineIndex":0,"blockIndex":0,"startOffset":0,"endOffset":1}}"""
        val id = store.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.ANNOTATION, syncId = "ann-dup", bookId = "b1",
                localJson = localEnvelope,
                remoteJson = """{"deleted":false,"payload":{"kind":"note","noteText":"Remote"}}""",
                remoteDeviceLabel = "B",
                remoteUpdatedAtMs = 100L, serverRevision = 2L, destinationScope = "s1",
            ),
        )
        val conflict = store.listUnresolvedConflicts().single { it.id == id }
        store.annotations[conflict.syncId] = note("Remote").copy(quote = "")
        assertTrue(coord.resolveConflict(conflict, SyncConflictResolution.KEEP_BOTH))
        assertEquals("Remote", store.annotations.getValue(conflict.syncId).noteText)
        // Second click must not create a duplicate annotation or outbox entry.
        assertFalse(coord.resolveConflict(conflict, SyncConflictResolution.KEEP_BOTH))
        val copy = store.listOutbox(64, "s1").single()
        assertEquals("Mine", store.annotations.getValue(copy.syncId).noteText)
        assertEquals(2, store.annotations.size)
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
        val bridge = mutationBridge(exec, store, { activeScope }) { transport }
        assertTrue(bridge.enqueue { it.queuePositionUpdate(sampleBook(), 1, 2) })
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
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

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

        val (oldUpdate, deletion) = storeA.listUnresolvedConflicts().sortedBy { it.serverRevision }
        assertFalse(coordA.resolveConflict(oldUpdate, SyncConflictResolution.KEEP_REMOTE))
        assertEquals(hugeNote, storeA.annotations[syncId]?.noteText)
        val choice = SyncConflictPresentation.describeAnnotationConflict(deletion)
        assertTrue(choice.remoteDeleted)
        assertTrue(SyncConflictResolution.KEEP_BOTH in choice.availableResolutions)
        assertTrue(coordA.resolveConflict(deletion, SyncConflictResolution.KEEP_BOTH))
        assertNull(storeA.annotations[syncId])
        assertNull(storeA.getAnnotationOversizedBytes(syncId, "s1"))
        assertEquals(deletion.serverRevision, storeA.getDeletedEntityRevision(SyncEntityType.ANNOTATION, syncId))
        val (copyId, copy) = storeA.annotations.entries.single()
        assertEquals(hugeNote, copy.noteText)
        assertTrue(storeA.getAnnotationOversizedBytes(copyId, "s1")!! > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)
        assertTrue(storeA.outbox.isEmpty())
        assertFalse("An older conflict cannot resurrect an accepted deletion",
            coordA.resolveConflict(oldUpdate, SyncConflictResolution.KEEP_REMOTE))
    }

    @Test
    fun r439_unboundLegacyConflictStaysReadOnlyWithAnActiveAccount() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "known-owner" }) { RecordingServerTransport() }
        val local = note("Unsent private edit")
        store.annotations["ann-1"] = local
        store.recordConflict(
            SyncConflictRecord(entityType = SyncEntityType.ANNOTATION, syncId = "ann-1", bookId = "b1",
                localJson = """{"op":"upsert","payload":{"noteText":"Unsent private edit"}}""",
                remoteJson = """{"deleted":true,"payload":{}}""", serverRevision = 2L),
        )
        val conflict = store.listUnresolvedConflicts().single()
        for (choice in SyncConflictResolution.entries) {
            assertFalse(coord.resolveConflict(conflict, choice))
        }
        assertTrue(store.outbox.isEmpty())
        assertEquals(local, store.annotations["ann-1"])
        assertEquals(conflict, store.listUnresolvedConflicts().single())
    }

    @Test
    fun r439_olderConflictCannotOverwriteANewerLocalOnlyEdit() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "known-owner" }) { RecordingServerTransport() }
        val newerEdit = note("New edit made while reading sync was off")
        store.annotations["ann-1"] = newerEdit
        store.recordConflict(
            SyncConflictRecord(entityType = SyncEntityType.ANNOTATION, syncId = "ann-1", bookId = "b1",
                localJson = """{"op":"upsert","payload":{"kind":"note","noteText":"Previous edit","quote":"Q"}}""",
                remoteJson = """{"deleted":false,"payload":{"kind":"note","noteText":"Server edit","quote":"Q"}}""",
                serverRevision = 2L, destinationScope = "known-owner"),
        )
        val displayed = store.listUnresolvedConflicts().single()
        assertFalse(coord.resolveConflict(displayed, SyncConflictResolution.KEEP_BOTH))
        assertEquals(newerEdit, store.annotations.values.single())
        assertEquals(displayed, store.listUnresolvedConflicts().single())
        assertTrue(store.outbox.isEmpty())
    }

    @Test
    fun r439_missingRemoteSnapshotDoesNotOfferOrApplyAnUnknownRemoteVersion() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "known-owner" }) { RecordingServerTransport() }
        val local = note("Unsynced text")
        store.annotations["ann-1"] = local
        store.recordConflict(SyncConflictRecord(
            entityType = SyncEntityType.ANNOTATION, syncId = "ann-1", bookId = "b1",
            localJson = """{"op":"upsert","payload":{"kind":"note","noteText":"Unsynced text","quote":"Q"}}""",
            remoteJson = "{}", serverRevision = 3L, destinationScope = "known-owner", blocksPush = true,
        ))
        val conflict = store.listUnresolvedConflicts().single()
        assertEquals(listOf(SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION), coord.conflictResolutions(conflict))
        assertFalse(coord.resolveConflict(conflict, SyncConflictResolution.KEEP_REMOTE))
        assertFalse(coord.resolveConflict(conflict, SyncConflictResolution.KEEP_BOTH))
        assertEquals(local, store.annotations.getValue("ann-1"))
        assertEquals(conflict, store.listUnresolvedConflicts().single())
    }

    @Test
    fun r433_keepRemoteAndKeepBothApplyDeferredRemoteEditsOrDeletions() {
        for (deleted in listOf(false, true)) {
            for (choice in listOf(SyncConflictResolution.KEEP_REMOTE, SyncConflictResolution.KEEP_BOTH)) {
                val server = RecordingServerTransport()
                val local = MemoryStore().apply { books["b1"] = sampleBook() }
                val other = MemoryStore().apply { books["b1"] = sampleBook() }
                val localSync = ReaderSyncCoordinator("local", "Local", local, { "owner-a" }) { server }
                val otherSync = ReaderSyncCoordinator("other", "Other", other, { "owner-a" }) { server }
                val initial = localSync.queueAnnotationUpsert(sampleBook(), note("Shared text"))
                localSync.syncNow()
                otherSync.syncNow()
                val syncId = initial.syncId
                val fullText = "ї".repeat(20_000) + " unabridged"
                val oversized = note(fullText)
                local.annotations[syncId] = oversized
                assertThrows(SyncPayloadTooLargeException::class.java) {
                    localSync.queueAnnotationUpsert(sampleBook(), oversized)
                }

                if (deleted) {
                    otherSync.queueAnnotationDelete(sampleBook(), syncId, other.getAnnotationRevision(syncId))
                } else {
                    otherSync.queueAnnotationUpsert(sampleBook(), other.annotations.getValue(syncId).copy(noteText = "Server edit"))
                }
                otherSync.syncNow()
                localSync.syncNow()
                assertEquals(fullText, local.annotations.getValue(syncId).noteText)

                val conflict = local.listUnresolvedConflicts().single()
                assertTrue(localSync.resolveConflict(conflict, choice))
                if (deleted) {
                    assertNull(local.annotations[syncId])
                    assertEquals(conflict.serverRevision, local.getDeletedEntityRevision(SyncEntityType.ANNOTATION, syncId))
                } else {
                    assertEquals("Server edit", local.annotations.getValue(syncId).noteText)
                }
                assertNull(local.getAnnotationOversizedBytes(syncId, "owner-a"))
                val copies = local.annotations.filterKeys { it != syncId }
                if (choice == SyncConflictResolution.KEEP_BOTH) {
                    val (copyId, copy) = copies.entries.single()
                    assertEquals(fullText, copy.noteText)
                    assertTrue(local.getAnnotationOversizedBytes(copyId, "owner-a")!! > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)
                } else {
                    assertTrue(copies.isEmpty())
                }
                assertTrue(local.outbox.isEmpty())
                assertTrue(local.listUnresolvedConflicts().isEmpty())
            }
        }
    }

    @Test
    fun r433_submittedShortEditConflictPreservesTheCurrentOversizedNote() {
        val server = RecordingServerTransport()
        var failNextPush = false
        val unreliable = object : SyncTransport by server {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                if (failNextPush) throw IOException("connection lost before delivery")
                return server.pushEvents(bodyJson)
            }
        }
        val local = MemoryStore().apply { books["b1"] = sampleBook() }
        val other = MemoryStore().apply { books["b1"] = sampleBook() }
        val localSync = ReaderSyncCoordinator("local", "Local", local, { "owner-a" }) { unreliable }
        val otherSync = ReaderSyncCoordinator("other", "Other", other, { "owner-a" }) { server }
        val initial = localSync.queueAnnotationUpsert(sampleBook(), note("Shared text"))
        localSync.syncNow()
        otherSync.syncNow()

        failNextPush = true
        localSync.queueAnnotationUpsert(sampleBook(), note("Short edit"))
        assertTrue(localSync.syncNow() is SyncRunResult.Offline)
        failNextPush = false
        val oversized = note("ї".repeat(20_000) + " newest unsent text")
        local.annotations[initial.syncId] = oversized
        assertThrows(SyncPayloadTooLargeException::class.java) {
            localSync.queueAnnotationUpsert(sampleBook(), oversized)
        }
        otherSync.queueAnnotationUpsert(sampleBook(),
            other.annotations.getValue(initial.syncId).copy(noteText = "Concurrent remote edit"))
        otherSync.syncNow()

        localSync.syncNow()
        val conflict = local.listUnresolvedConflicts().single()
        assertEquals(oversized.noteText, SyncConflictPresentation.describeAnnotationConflict(conflict).localNoteText)
        assertEquals(oversized.noteText, local.annotations.getValue(initial.syncId).noteText)
        assertTrue(localSync.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        assertEquals(oversized.noteText, local.annotations.getValue(initial.syncId).noteText)
        assertTrue(local.outbox.isEmpty())
    }

    @Test
    fun r441_revocationDuringRequestSetupPreventsGetAndPostFromConnecting() {
        val origin = ReaderOrigin.parse("https://sync.example")
        for (post in listOf(false, true)) {
            var allowed = true
            var connections = 0
            val api = ReaderApiV1(origin, "fixture-token", connect = { request ->
                // The connection object is configured before any socket operation.
                allowed = false
                object : HttpsURLConnection(request.toURL()) {
                    override fun getOutputStream() = ByteArrayOutputStream().also { connections++ }
                    override fun getResponseCode(): Int { connections++; return 200 }
                    override fun connect() { connections++ }
                    override fun disconnect() = Unit
                    override fun usingProxy(): Boolean = false
                    override fun getCipherSuite(): String = "fixture"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate>? = null
                }
            })
            assertThrows(SyncDestinationChanged::class.java) {
                if (post) api.pushSyncEvents("{}", maySync = { allowed })
                else api.pullSyncEvents(0L, maySync = { allowed })
            }
            assertEquals(0, connections)
        }
    }

    @Test
    fun r441_credentialRotationDuringPushDoesNotConsumeOriginalOutbox() {
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val server = RecordingServerTransport()
        var credential = 1
        val changingTransport = object : SyncTransport by server {
            override fun pushEvents(bodyJson: String): SyncPushResponse =
                server.pushEvents(bodyJson).also { credential++ }
        }
        val coord = ReaderSyncCoordinator.withBindingProvider("dev-a", "A", store) {
            val verified = credential
            SyncTransportBinding("same-owner", changingTransport) { credential == verified }
        }
        val event = coord.queuePositionUpdate(sampleBook(), 1, 2)
        assertEquals(SyncRunResult.Disabled, coord.syncNow(expectedScope = "another-owner"))
        assertTrue(server.pushedBodies.isEmpty())
        assertEquals(SyncRunResult.Disabled, coord.syncNow(expectedScope = "same-owner"))
        assertEquals(event.eventId, store.listOutbox(64, "same-owner").single().eventId)
        assertEquals(0L, store.getPositionRevisionForSyncId(event.bookId, event.syncId))
    }

    @Test
    fun r441_unchangedOpenAndRepeatedLifecycleCheckpointsDoNotReplaceReadingPosition() {
        val checkpoint = ReadingSyncCheckpoint()
        val store = MemoryStore().apply { books["b1"] = sampleBook() }
        val server = RecordingServerTransport()
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "owner-a" }) { server }
        fun checkpointAt(chapter: Int, block: Int) {
            if (checkpoint.moveTo(chapter, block)) {
                coord.queuePositionUpdate(sampleBook(), chapter, block)
                coord.syncNow()
            }
        }
        checkpoint.restore(1, 12)
        repeat(3) { checkpointAt(1, 12) }
        assertTrue(server.pushedBodies.isEmpty())

        checkpointAt(1, 13)
        repeat(3) { checkpointAt(1, 13) }
        assertEquals(1, server.pushedBodies.size)
        checkpointAt(2, 13)
        assertEquals(2, server.pushedBodies.size)
    }

    @Test
    fun r556_oversizedLocalDraftInEditionASurvivesPeerEditAndDeleteFromEditionBWhenBothInstalled() {
        val server = RecordingServerTransport()
        val bookA = SyncBookRef("book-a", "a".repeat(64), "Книга R556", "Автор R556", 0, 0)
        val bookB = SyncBookRef("book-b", "b".repeat(64), "Книга R556", "Автор R556", 0, 0)
        val store1 = MemoryStore().apply {
            books[bookA.bookId] = bookA
            books[bookB.bookId] = bookB
        }
        val store2 = MemoryStore().apply { books[bookB.bookId] = bookB }
        val coord1 = ReaderSyncCoordinator("dev-1", "Phone 1", store1, { "s1" }) { server }
        val coord2 = ReaderSyncCoordinator("dev-2", "Phone 2", store2, { "s1" }) { server }

        val initial = BookAnnotation(
            id = 556L, bookId = bookA.bookId, kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Short", quote = "Passage", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 7, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        coord1.queueAnnotationUpsert(bookA, initial, destinationScope = "s1")
        coord1.syncNow()
        coord2.syncNow()

        val syncId = store2.annotations.keys.single()
        assertEquals(bookB.bookId, store2.annotations[syncId]?.bookId)

        // Phone 1 writes a 34,004-byte oversized local-only draft in edition A.
        val hugeDraft = "ї".repeat(17_000) + "-END"
        val oversizedAnn = initial.copy(noteText = hugeDraft)
        store1.annotations[syncId] = oversizedAnn
        assertThrows(SyncPayloadTooLargeException::class.java) {
            coord1.queueAnnotationUpsert(bookA, oversizedAnn, destinationScope = "s1")
        }
        val expectedOversizedBytes = store1.getAnnotationOversizedBytes(syncId, "s1")!!
        assertTrue(expectedOversizedBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)

        // Phone 2 edits the note in edition B -> Phone 1 pulls.
        val peerNote = store2.annotations[syncId]!!.copy(noteText = "peer")
        coord2.queueAnnotationUpsert(bookB, peerNote, destinationScope = "s1")
        coord2.syncNow()

        val pullEdit = coord1.syncNow() as SyncRunResult.Synced
        assertEquals(1, pullEdit.conflicts)
        assertEquals(bookA.bookId, store1.annotations[syncId]?.bookId)
        assertEquals(hugeDraft, store1.annotations[syncId]?.noteText)
        assertEquals(expectedOversizedBytes, store1.getAnnotationOversizedBytes(syncId, "s1"))
        val editConflict = store1.findLatestConflict(SyncEntityType.ANNOTATION, syncId, "s1")!!
        assertEquals(bookA.bookId, editConflict.bookId)
        assertEquals(2L, editConflict.serverRevision)
        assertTrue(editConflict.localJson.contains(bookA.contentSha256!!))
        assertTrue(editConflict.localJson.contains("-END"))

        // Repeated pull does not discard draft or duplicate the conflict.
        val repeatPull = coord1.syncNow() as SyncRunResult.Synced
        assertEquals(0, repeatPull.conflicts)
        assertEquals(1, store1.listUnresolvedConflicts().size)
        assertEquals(hugeDraft, store1.annotations[syncId]?.noteText)

        // Phone 2 deletes the note in edition B -> Phone 1 pulls.
        coord2.queueAnnotationDelete(bookB, syncId, store2.getAnnotationRevision(syncId), destinationScope = "s1")
        coord2.syncNow()
        val pullDelete = coord1.syncNow() as SyncRunResult.Synced
        assertEquals(1, pullDelete.conflicts)
        assertEquals(bookA.bookId, store1.annotations[syncId]?.bookId)
        assertEquals(hugeDraft, store1.annotations[syncId]?.noteText)
        assertEquals(expectedOversizedBytes, store1.getAnnotationOversizedBytes(syncId, "s1"))
        val deleteConflict = store1.findLatestConflict(SyncEntityType.ANNOTATION, syncId, "s1")!!
        assertEquals(bookA.bookId, deleteConflict.bookId)
        assertEquals(3L, deleteConflict.serverRevision)
        assertTrue(SyncConflictPresentation.describeAnnotationConflict(deleteConflict).remoteDeleted)

        // Shortening the draft to fit the wire limit allows deliberate reconciliation.
        val shortened = oversizedAnn.copy(noteText = "Shortened local draft")
        store1.annotations[syncId] = shortened
        coord1.queueAnnotationUpsert(bookA, shortened, destinationScope = "s1")
        assertNull(store1.getAnnotationOversizedBytes(syncId, "s1"))
        val refreshedConflict = store1.findLatestConflict(SyncEntityType.ANNOTATION, syncId, "s1")!!
        assertTrue(coord1.resolveConflict(refreshedConflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        assertTrue(store1.listUnresolvedConflicts().isEmpty())
        val finalSync = coord1.syncNow() as SyncRunResult.Synced
        assertEquals(1, finalSync.applied)
        assertEquals(0, finalSync.conflicts)
        assertEquals("Shortened local draft", store1.annotations[syncId]?.noteText)
        assertEquals(bookA.bookId, store1.annotations[syncId]?.bookId)
    }

    @Test
    fun r556_oversizedLocalDraftSurvivesPeerDeleteWhenOnlyEditionAInstalled() {
        val server = RecordingServerTransport()
        val bookA = SyncBookRef("book-a", "a".repeat(64), "Книга R556 Single", "Автор R556", 0, 0)
        val bookB = SyncBookRef("book-b", "b".repeat(64), "Книга R556 Single", "Автор R556", 0, 0)
        val store1 = MemoryStore().apply { books[bookA.bookId] = bookA }
        val store2 = MemoryStore().apply { books[bookB.bookId] = bookB }
        val coord1 = ReaderSyncCoordinator("dev-1", "Phone 1", store1, { "s1" }) { server }
        val coord2 = ReaderSyncCoordinator("dev-2", "Phone 2", store2, { "s1" }) { server }

        val initial = BookAnnotation(
            id = 557L, bookId = bookA.bookId, kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Initial", quote = "Passage", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 7, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        coord1.queueAnnotationUpsert(bookA, initial, destinationScope = "s1")
        coord1.syncNow()
        coord2.syncNow()
        val syncId = store2.annotations.keys.single()

        val hugeDraft = "ї".repeat(17_000) + "-END"
        store1.annotations[syncId] = initial.copy(noteText = hugeDraft)
        assertThrows(SyncPayloadTooLargeException::class.java) {
            coord1.queueAnnotationUpsert(bookA, initial.copy(noteText = hugeDraft), destinationScope = "s1")
        }

        coord2.queueAnnotationDelete(bookB, syncId, store2.getAnnotationRevision(syncId), destinationScope = "s1")
        coord2.syncNow()
        val pull = coord1.syncNow() as SyncRunResult.Synced
        assertEquals(1, pull.conflicts)
        assertEquals(bookA.bookId, store1.annotations[syncId]?.bookId)
        assertEquals(hugeDraft, store1.annotations[syncId]?.noteText)
        assertNotNull(store1.getAnnotationOversizedBytes(syncId, "s1"))
    }

    @Test
    fun r556_normalPeerChangeWithoutOversizedDraftStillAppliesAcrossEditions() {
        val server = RecordingServerTransport()
        val bookA = SyncBookRef("book-a", "a".repeat(64), "Книга R556 Normal", "Автор R556", 0, 0)
        val bookB = SyncBookRef("book-b", "b".repeat(64), "Книга R556 Normal", "Автор R556", 0, 0)
        val store1 = MemoryStore().apply {
            books[bookA.bookId] = bookA
            books[bookB.bookId] = bookB
        }
        val store2 = MemoryStore().apply { books[bookB.bookId] = bookB }
        val coord1 = ReaderSyncCoordinator("dev-1", "Phone 1", store1, { "s1" }) { server }
        val coord2 = ReaderSyncCoordinator("dev-2", "Phone 2", store2, { "s1" }) { server }

        val initial = BookAnnotation(
            id = 558L, bookId = bookA.bookId, kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Initial", quote = "Passage", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 7, locatorJson = null, createdAtMs = 100L, updatedAtMs = 100L,
        )
        coord1.queueAnnotationUpsert(bookA, initial, destinationScope = "s1")
        coord1.syncNow()
        coord2.syncNow()
        val syncId = store2.annotations.keys.single()

        coord2.queueAnnotationUpsert(bookB, store2.annotations[syncId]!!.copy(noteText = "peer"), destinationScope = "s1")
        coord2.syncNow()
        val pull = coord1.syncNow() as SyncRunResult.Synced
        assertEquals(0, pull.conflicts)
        assertEquals("peer", store1.annotations[syncId]?.noteText)
    }

    @Test
    fun r580_bookmarkLookupPrefersExactBlockMatchAndStableDistanceTieBreakers() {
        assertTrue(BookDatabase.BOOKMARK_LOOKUP_SQL.contains("ORDER BY ABS(block_idx - ?) ASC, created_at DESC, id DESC LIMIT 1"))

        // Older exact match at block 10 vs newer nearby match at block 12
        val olderAt10NewerAt12 = listOf(
            BookmarkRecord(1L, "b1", 2, 10, "Block ten", 1000L, null),
            BookmarkRecord(2L, "b1", 2, 12, "Block twelve", 2000L, null),
        )
        assertEquals(1L, BookDatabase.selectBookmarkIdForBlock(olderAt10NewerAt12, "b1", 2, 10))
        assertEquals(2L, BookDatabase.selectBookmarkIdForBlock(olderAt10NewerAt12, "b1", 2, 12))
        // Midpoint block 11 has distance 1 to both -> newer timestamp wins
        assertEquals(2L, BookDatabase.selectBookmarkIdForBlock(olderAt10NewerAt12, "b1", 2, 11))

        // Reversed timestamps: exact match still wins at both 10 and 12
        val newerAt10OlderAt12 = listOf(
            BookmarkRecord(1L, "b1", 2, 10, "Block ten", 2000L, null),
            BookmarkRecord(2L, "b1", 2, 12, "Block twelve", 1000L, null),
        )
        assertEquals(1L, BookDatabase.selectBookmarkIdForBlock(newerAt10OlderAt12, "b1", 2, 10))
        assertEquals(2L, BookDatabase.selectBookmarkIdForBlock(newerAt10OlderAt12, "b1", 2, 12))
        assertEquals(1L, BookDatabase.selectBookmarkIdForBlock(newerAt10OlderAt12, "b1", 2, 11))

        // Equal timestamps: exact match wins, midpoint breaks tie deterministically by id DESC
        val equalTimestamps = listOf(
            BookmarkRecord(1L, "b1", 2, 10, "Block ten", 1500L, null),
            BookmarkRecord(2L, "b1", 2, 12, "Block twelve", 1500L, null),
        )
        assertEquals(1L, BookDatabase.selectBookmarkIdForBlock(equalTimestamps, "b1", 2, 10))
        assertEquals(2L, BookDatabase.selectBookmarkIdForBlock(equalTimestamps, "b1", 2, 12))
        assertEquals(2L, BookDatabase.selectBookmarkIdForBlock(equalTimestamps, "b1", 2, 11))

        // Single nearby mark within 3 blocks still matches; beyond 3 blocks does not
        val singleNearby = listOf(BookmarkRecord(2L, "b1", 2, 12, "Block twelve", 2000L, null))
        assertEquals(2L, BookDatabase.selectBookmarkIdForBlock(singleNearby, "b1", 2, 10))
        assertNull(BookDatabase.selectBookmarkIdForBlock(singleNearby, "b1", 2, 8))

        // Chapter boundaries and unplaced bookmarks (-1, -1) never cross-match
        val withOtherChapterAndUnplaced = listOf(
            BookmarkRecord(1L, "b1", 1, 10, "Other chapter", 3000L, null),
            BookmarkRecord(2L, "b1", -1, -1, "Unplaced", 4000L, null),
        )
        assertNull(BookDatabase.selectBookmarkIdForBlock(withOtherChapterAndUnplaced, "b1", 2, 10))
        assertNull(BookDatabase.selectBookmarkIdForBlock(withOtherChapterAndUnplaced, "b1", -1, -1))
    }

    @Test
    fun r580_removingExactBookmarkQueuesTombstoneForThatExactSyncIdOnly() {
        val server = RecordingServerTransport()
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val evA = coordA.queueBookmarkUpsert(book, 1L, 2, 10, "Block ten", clientUpdatedAtMs = 1000L, destinationScope = "s1")
        val evB = coordB.queueBookmarkUpsert(book, 2L, 2, 12, "Block twelve", clientUpdatedAtMs = 2000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()
        coordA.syncNow()

        val localBookmarks = listOf(
            BookmarkRecord(1L, book.bookId, 2, 10, "Block ten", 1000L, null),
            BookmarkRecord(2L, book.bookId, 2, 12, "Block twelve", 2000L, null),
        )
        val selectedPk = BookDatabase.selectBookmarkIdForBlock(localBookmarks, book.bookId, 2, 10)
        assertEquals(1L, selectedPk)

        val deleteEv = coordA.queueBookmarkDelete(book, evA.syncId, storeA.getBookmarkRevision(evA.syncId), destinationScope = "s1")
        assertEquals(evA.syncId, deleteEv.syncId)
        assertEquals(SyncOp.DELETE, deleteEv.op)
        coordA.syncNow()
        coordB.syncNow()

        assertEquals(2L, storeB.getDeletedEntityRevision(SyncEntityType.BOOKMARK, evA.syncId))
        assertEquals(0L, storeB.getDeletedEntityRevision(SyncEntityType.BOOKMARK, evB.syncId))
        assertEquals(1L, storeB.getBookmarkRevision(evB.syncId))
    }

    @Test
    fun r636_unplacedBookmarkDetectionAndBilingualConfirmationMessages() {
        assertTrue(TocSheetController.isUnplacedBookmark(BookmarkRecord(1L, "b1", -1, -1, "Missing passage", 100L, null)))
        assertTrue(TocSheetController.isUnplacedBookmark(BookmarkRecord(2L, "b1", -1, 0, "Missing chapter", 100L, null)))
        assertTrue(TocSheetController.isUnplacedBookmark(BookmarkRecord(3L, "b1", 0, -1, "Missing block", 100L, null)))
        assertFalse(TocSheetController.isUnplacedBookmark(BookmarkRecord(4L, "b1", 0, 0, "Placed passage", 100L, null)))

        val enSyncOn = TocSheetController.bookmarkDeleteConfirmationMessage(english = true, syncEnabled = true, excerpt = "Same excerpt")
        assertTrue(enSyncOn.contains("other synced devices"))
        assertTrue(enSyncOn.contains("Same excerpt"))

        val enSyncOff = TocSheetController.bookmarkDeleteConfirmationMessage(english = true, syncEnabled = false, excerpt = "Same excerpt")
        assertTrue(enSyncOff.contains("only on this device"))

        val ukSyncOn = TocSheetController.bookmarkDeleteConfirmationMessage(english = false, syncEnabled = true, excerpt = "Уривок")
        assertTrue(ukSyncOn.contains("інших синхронізованих пристроях"))
        assertTrue(ukSyncOn.contains("Уривок"))

        val ukSyncOff = TocSheetController.bookmarkDeleteConfirmationMessage(english = false, syncEnabled = false, excerpt = "Уривок")
        assertTrue(ukSyncOff.contains("лише на цьому пристрої"))
    }

    @Test
    fun r636_deletingUnplacedBookmarkByIdQueuesExactTombstoneLeavingIdenticalExcerptUntouched() {
        val server = RecordingServerTransport()
        val bookA = SyncBookRef("book-a", "a".repeat(64), "Книга R636", "Автор R636", 0, 0)
        val bookB = SyncBookRef("book-b", "b".repeat(64), "Книга R636", "Автор R636", 0, 0)
        val storeA = MemoryStore().apply { books[bookA.bookId] = bookA }
        val storeB = MemoryStore().apply { books[bookB.bookId] = bookB }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        // Two bookmarks with identical excerpts synced from A to B (unplaced on B at -1, -1).
        val ev1 = coordA.queueBookmarkUpsert(bookA, 1L, 0, 1, "Identical excerpt", clientUpdatedAtMs = 1000L, destinationScope = "s1")
        val ev2 = coordA.queueBookmarkUpsert(bookA, 2L, 0, 5, "Identical excerpt", clientUpdatedAtMs = 2000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        // Confirming deletion of ID 1 on B queues exactly one tombstone for ev1.syncId only.
        val delEv = coordB.queueBookmarkDelete(bookB, ev1.syncId, storeB.getBookmarkRevision(ev1.syncId), destinationScope = "s1")
        assertEquals(ev1.syncId, delEv.syncId)
        assertEquals(1, storeB.listOutbox(64, "s1").size)
        coordB.syncNow()
        coordA.syncNow()

        assertEquals(2L, storeA.getDeletedEntityRevision(SyncEntityType.BOOKMARK, ev1.syncId))
        assertEquals(0L, storeA.getDeletedEntityRevision(SyncEntityType.BOOKMARK, ev2.syncId))
        assertEquals(1L, storeA.getBookmarkRevision(ev2.syncId))
    }

    @Test
    fun r581_colorOnlyEditPreservesUnseenRemoteTextEditWithoutSilentOverwrite() {
        val server = RecordingServerTransport()
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val initial = note("First").copy(colorHex = "#FDE047", updatedAtMs = 1000L)
        storeA.annotations["ann-1"] = initial
        storeA.annotationSyncIds[1L] = "ann-1"
        coordA.queueAnnotationUpsert(book, initial, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        // Device A opens editor on rev 1 ("First", yellow)
        val baselineA = coordA.captureAnnotationEditBaseline(book, initial, destinationScope = "s1")
        assertEquals(1L, baselineA.baseRevision)

        // Device B edits text to "First plus B" (rev 2) and Device A foreground-syncs while editor is open
        val annOnB = storeB.getAnnotationBySyncId("ann-1", "s1")!!
        val updatedOnB = annOnB.copy(noteText = "First plus B", updatedAtMs = 2000L)
        storeB.annotations["ann-1"] = updatedOnB
        coordB.queueAnnotationUpsert(book, updatedOnB, clientUpdatedAtMs = 2000L, destinationScope = "s1")
        coordB.syncNow()
        coordA.syncNow()
        assertEquals("First plus B", storeA.getAnnotationById(1L)?.noteText)
        assertEquals(2L, storeA.getAnnotationRevision("ann-1"))

        // Device A changes only color to green (#86EFAC), keeping old editor text "First"
        val res = coordA.saveAnnotationEdit(
            book = book,
            baseline = baselineA,
            newColorHex = "#86EFAC",
            newNoteText = "First",
            clientUpdatedAtMs = 3000L,
            destinationScope = "s1",
        )
        assertTrue(res is AnnotationEditResult.Saved)
        val saved = res as AnnotationEditResult.Saved
        assertTrue(saved.mergedRemoteChanges)
        assertEquals("#86EFAC", saved.annotation.colorHex)
        assertEquals("First plus B", saved.annotation.noteText)
        assertEquals(2L, saved.outboxEvent?.baseRevision)

        // Sync back to B: B receives rev 3 with both green color and "First plus B"
        coordA.syncNow()
        coordB.syncNow()
        assertEquals("First plus B", storeB.getAnnotationBySyncId("ann-1", "s1")?.noteText)
        assertEquals("#86EFAC", storeB.getAnnotationBySyncId("ann-1", "s1")?.colorHex)
    }

    @Test
    fun r581_concurrentTextEditSurfacesConflictAndPreservesBothDrafts() {
        val server = RecordingServerTransport()
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val initial = note("First").copy(colorHex = "#FDE047", updatedAtMs = 1000L)
        storeA.annotations["ann-1"] = initial
        storeA.annotationSyncIds[1L] = "ann-1"
        coordA.queueAnnotationUpsert(book, initial, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        val baselineA = coordA.captureAnnotationEditBaseline(book, initial, destinationScope = "s1")

        // Remote edit arrives on Device A while editor is open
        val annOnB = storeB.getAnnotationBySyncId("ann-1", "s1")!!
        val updatedOnB = annOnB.copy(noteText = "First plus B", updatedAtMs = 2000L)
        storeB.annotations["ann-1"] = updatedOnB
        coordB.queueAnnotationUpsert(book, updatedOnB, clientUpdatedAtMs = 2000L, destinationScope = "s1")
        coordB.syncNow()
        coordA.syncNow()

        // Device A saves a conflicting text edit "First plus A"
        val res = coordA.saveAnnotationEdit(
            book = book,
            baseline = baselineA,
            newColorHex = "#FDE047",
            newNoteText = "First plus A",
            clientUpdatedAtMs = 3000L,
            destinationScope = "s1",
        )
        assertTrue(res is AnnotationEditResult.Conflict)
        val conflict = res as AnnotationEditResult.Conflict
        assertEquals(AnnotationEditConflictReason.CONCURRENT_TEXT_EDIT, conflict.reason)
        assertNotNull(conflict.conflictId)
        assertEquals("First plus A", conflict.draftNoteText)
        assertEquals("First plus B", storeA.getAnnotationById(1L)?.noteText)
        assertTrue(storeA.listOutbox(32, "s1").isEmpty())

        val storedConflict = storeA.listUnresolvedConflicts().single()
        assertTrue(storedConflict.localJson.contains("First plus A"))
        assertTrue(storedConflict.remoteJson.contains("First plus B"))
    }

    @Test
    fun r581_remoteDeleteWhileEditingPreservesDraftAsConflict() {
        val server = RecordingServerTransport()
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val initial = note("First").copy(updatedAtMs = 1000L)
        storeA.annotations["ann-1"] = initial
        storeA.annotationSyncIds[1L] = "ann-1"
        coordA.queueAnnotationUpsert(book, initial, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        val baselineA = coordA.captureAnnotationEditBaseline(book, initial, destinationScope = "s1")

        // Device B deletes the annotation and Device A syncs while editor is open
        coordB.queueAnnotationDelete(book, "ann-1", storeB.getAnnotationRevision("ann-1"), destinationScope = "s1")
        coordB.syncNow()
        coordA.syncNow()
        assertNull(storeA.getAnnotationById(1L))

        val res = coordA.saveAnnotationEdit(
            book = book,
            baseline = baselineA,
            newColorHex = "#93C5FD",
            newNoteText = "Long unsaved draft on A",
            clientUpdatedAtMs = 3000L,
            destinationScope = "s1",
        )
        assertTrue(res is AnnotationEditResult.Conflict)
        val conflict = res as AnnotationEditResult.Conflict
        assertEquals(AnnotationEditConflictReason.REMOTE_DELETED, conflict.reason)
        assertEquals("Long unsaved draft on A", conflict.draftNoteText)
        assertNotNull(conflict.conflictId)
        val storedConflict = storeA.listUnresolvedConflicts().single()
        assertTrue(storedConflict.localJson.contains("Long unsaved draft on A"))
        assertTrue(storedConflict.remoteJson.contains("\"deleted\":true"))
    }

    @Test
    fun r581_staleDeleteRefusesToEraseUnseenRemoteEditAndUnchangedBaselineSavesNormally() {
        val server = RecordingServerTransport()
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val initial = note("First").copy(updatedAtMs = 1000L)
        storeA.annotations["ann-1"] = initial
        storeA.annotationSyncIds[1L] = "ann-1"
        coordA.queueAnnotationUpsert(book, initial, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        // Control: unchanged baseline saves cleanly and syncs once with exact baseRevision = 1
        val freshBaseline = coordA.captureAnnotationEditBaseline(book, initial, destinationScope = "s1")
        val saveRes = coordA.saveAnnotationEdit(
            book = book,
            baseline = freshBaseline,
            newColorHex = "#FDE047",
            newNoteText = "First updated cleanly",
            clientUpdatedAtMs = 1500L,
            destinationScope = "s1",
        )
        assertTrue(saveRes is AnnotationEditResult.Saved)
        assertFalse((saveRes as AnnotationEditResult.Saved).mergedRemoteChanges)
        assertEquals(1L, saveRes.outboxEvent?.baseRevision)
        assertEquals(1, storeA.listOutbox(32, "s1").size)
        coordA.syncNow()
        coordB.syncNow()

        // Now capture baseline at rev 2, let B update to rev 3, then A tries stale Delete
        val staleBaseline = coordA.captureAnnotationEditBaseline(book, storeA.getAnnotationById(1L)!!, destinationScope = "s1")
        assertEquals(2L, staleBaseline.baseRevision)

        val annOnB = storeB.getAnnotationBySyncId("ann-1", "s1")!!
        val updatedOnB = annOnB.copy(noteText = "Important unseen edit from B", updatedAtMs = 2500L)
        storeB.annotations["ann-1"] = updatedOnB
        coordB.queueAnnotationUpsert(book, updatedOnB, clientUpdatedAtMs = 2500L, destinationScope = "s1")
        coordB.syncNow()
        coordA.syncNow()

        val deleteRes = coordA.deleteAnnotationEdit(book, staleBaseline, clientUpdatedAtMs = 3000L, destinationScope = "s1")
        assertTrue(deleteRes is AnnotationEditResult.Conflict)
        assertEquals(AnnotationEditConflictReason.STALE_DELETE, (deleteRes as AnnotationEditResult.Conflict).reason)
        assertEquals("Important unseen edit from B", storeA.getAnnotationById(1L)?.noteText)
        assertTrue(storeA.listOutbox(32, "s1").isEmpty())
    }

    @Test
    fun r551_editionGroupAndPositionIdUnifyNfcAndNfdUkrainianMetadataAndPipes() {
        val composedTitle = "Їжак і гай" // U+0407, U+0439
        val decomposedTitle = "І\u0308жак і гаи\u0306" // U+0406 U+0308, U+0438 U+0306
        val caseSpacingTitle = "ЇЖАК  І ГАЙ"
        val author = "Автор"

        val gComposed = SyncWireCodec.editionGroupId(composedTitle, author)
        val gDecomposed = SyncWireCodec.editionGroupId(decomposedTitle, author)
        val gCaseSpace = SyncWireCodec.editionGroupId(caseSpacingTitle, author)
        assertEquals(gComposed, gDecomposed)
        assertEquals(gComposed, gCaseSpace)
        assertEquals(SyncWireCodec.positionSyncId(gComposed), SyncWireCodec.positionSyncId(gDecomposed))
        assertEquals(SyncWireCodec.positionSyncId(gComposed), SyncWireCodec.positionSyncId(gCaseSpace))

        // Literal pipe in metadata with NFC/NFD Ukrainian characters
        val gPipeNfc = SyncWireCodec.editionGroupId("Їжак | гай", "Автор | Ї")
        val gPipeNfd = SyncWireCodec.editionGroupId("І\u0308жак | гаи\u0306", "Автор | І\u0308")
        assertEquals(gPipeNfc, gPipeNfd)
        assertTrue(gPipeNfc.startsWith("work2:"))

        // UTF-8 byte bound retained for very long NFD strings
        val longNfd = ("І\u0308жак і гаи\u0306 ").repeat(40)
        val longNfc = ("Їжак і гай ").repeat(40)
        val gLongNfd = SyncWireCodec.editionGroupId(longNfd, author)
        val gLongNfc = SyncWireCodec.editionGroupId(longNfc, author)
        assertEquals(gLongNfc, gLongNfd)
        assertTrue(gLongNfd.toByteArray(Charsets.UTF_8).size <= 256)

        // Distinct works remain distinct
        assertFalse(gComposed == SyncWireCodec.editionGroupId("Їжак і ліс", author))

        // Legacy NFD editionGroupId matches canonical NFC book metadata
        val legacyNfdGroup = SyncWireCodec.legacyUnnormalizedEditionGroupId(decomposedTitle, author)
        assertFalse(gComposed == legacyNfdGroup)
        assertTrue(SyncWireCodec.editionGroupIdMatches(composedTitle, author, legacyNfdGroup))
        assertTrue(SyncWireCodec.editionGroupIdMatches(decomposedTitle, author, legacyNfdGroup))
    }

    @Test
    fun r551_legacyNfdJournalPositionCompetesWithNfcPositionAndSurfacesReview() {
        val server = RecordingServerTransport()
        val composedTitle = "Їжак і гай"
        val decomposedTitle = "І\u0308жак і гаи\u0306"
        val author = "Автор"
        val book = SyncBookRef("b-nfc", "a".repeat(64), composedTitle, author, 0, 5)
        val store = MemoryStore().apply { books[book.bookId] = book }
        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "s1" }) { server }

        // Establish canonical NFC position at (0, 5), rev 1
        coord.queuePositionUpdate(book, 0, 5, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coord.syncNow()

        // Inject a competing legacy NFD position event at (0, 12) on the server
        val legacyGroup = SyncWireCodec.legacyUnnormalizedEditionGroupId(decomposedTitle, author)
        val legacyPosId = SyncWireCodec.positionSyncId(legacyGroup)
        val legacyPush = SyncWireCodec.encodePushBatch(
            "dev-old",
            "OldReader",
            listOf(
                SyncOutboxEvent(
                    eventId = "ev-legacy-nfd",
                    entityType = SyncEntityType.POSITION,
                    syncId = legacyPosId,
                    bookId = book.bookId,
                    bookSha256 = book.contentSha256,
                    editionGroupId = legacyGroup,
                    baseRevision = 0L,
                    op = SyncOp.UPSERT,
                    payloadJson = SyncWireCodec.encodePositionPayload(0, 12, null),
                    clientUpdatedAtMs = 2000L,
                    destinationScope = "s1",
                ),
            ),
        )
        server.pushEvents(legacyPush)

        // Sync: because canonical NFC history already exists at (0, 5), the competing legacy NFD
        // position at (0, 12) surfaces as a conflict for review instead of silently overwriting.
        coord.syncNow()
        assertEquals(0 to 5, store.getBookProgress(book.bookId))
        val conflict = store.listUnresolvedConflicts().single()
        assertEquals(SyncEntityType.POSITION, conflict.entityType)
        assertEquals(legacyPosId, conflict.syncId)
    }

    @Test
    fun r567_displayTitleAndAuthorOverridesKeepPositionSyncIdAndRevisionStable() {
        val server = RecordingServerTransport()
        val imported = com.holos.reader.epub.BookRecord(
            id = "b-r567",
            title = "Їжак і гай",
            author = "Автор",
            fileName = "book.epub",
            contentSha256 = "c".repeat(64),
            importedTitle = "Їжак і гай",
            importedAuthor = "Автор",
        )
        val titleRenamed = imported.copy(title = "Моя власна назва")
        val authorRenamed = imported.copy(author = "Інший автор")
        val bothRenamed = imported.copy(title = "Моя власна назва", author = "Інший автор")

        val refImported = SyncBookRef.fromBookRecord(imported)
        val refTitle = SyncBookRef.fromBookRecord(titleRenamed)
        val refAuthor = SyncBookRef.fromBookRecord(authorRenamed)
        val refBoth = SyncBookRef.fromBookRecord(bothRenamed)

        assertEquals(refImported.editionGroupId, refTitle.editionGroupId)
        assertEquals(refImported.editionGroupId, refAuthor.editionGroupId)
        assertEquals(refImported.editionGroupId, refBoth.editionGroupId)

        val storeA = MemoryStore().apply { books[refImported.bookId] = refImported }
        val storeB = MemoryStore().apply { books[refBoth.bookId] = refBoth }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        // Push checkpoint 1 with imported metadata, then checkpoint 2 after display title/author rename
        val ev1 = coordA.queuePositionUpdate(refImported, 0, 3, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA.syncNow()
        val ev2 = coordA.queuePositionUpdate(refTitle, 0, 8, clientUpdatedAtMs = 2000L, destinationScope = "s1")
        assertEquals(ev1.syncId, ev2.syncId)
        assertEquals(1L, ev2.baseRevision)
        coordA.syncNow()

        // Device B with both title and author overridden receives the exact same position entity at rev 2
        coordB.syncNow()
        assertEquals(0 to 8, storeB.getBookProgress(refBoth.bookId))
        assertEquals(2L, storeB.getPositionRevisionForSyncId(refBoth.bookId, ev1.syncId, "s1"))
    }

    @Test
    fun r547_crossEditionRepeatedTextUsesFragmentAnchorAndLeavesAmbiguousDuplicateUnplaced() {
        val server = RecordingServerTransport()
        val spine = listOf(com.holos.reader.epub.SpineItem(0, "s0", "Text/ch1.xhtml", "application/xhtml+xml"))
        val bookA = SyncBookRef("book-a", "1".repeat(64), "Repeated Tale", "Author", 0, 0)
        val bookB = SyncBookRef("book-b", "2".repeat(64), "Repeated Tale", "Author", 0, 0)

        val blocksA = listOf(
            com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Intro."),
            com.holos.reader.epub.ReaderBlock(1, com.holos.reader.epub.BlockType.PARAGRAPH, "Second."),
            com.holos.reader.epub.ReaderBlock(2, com.holos.reader.epub.BlockType.PARAGRAPH, "Third."),
            com.holos.reader.epub.ReaderBlock(3, com.holos.reader.epub.BlockType.PARAGRAPH, "Once more.", anchorId = "target"),
        )
        val blocksBWithIds = listOf(
            com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Intro."),
            com.holos.reader.epub.ReaderBlock(1, com.holos.reader.epub.BlockType.PARAGRAPH, "Second."),
            com.holos.reader.epub.ReaderBlock(2, com.holos.reader.epub.BlockType.PARAGRAPH, "Third."),
            com.holos.reader.epub.ReaderBlock(3, com.holos.reader.epub.BlockType.PARAGRAPH, "Once more.", anchorId = "other"),
            com.holos.reader.epub.ReaderBlock(4, com.holos.reader.epub.BlockType.PARAGRAPH, "Once more.", anchorId = "target"),
        )
        val locWithId = com.holos.reader.epub.PublicationLocatorResolver.capture(
            bookA.bookId, bookA.contentSha256, spine, 0, blocksA, 3, 0, "Once more.".length,
        )

        val storeA = MemoryStore().apply {
            books[bookA.bookId] = bookA
            spines[bookA.bookId] = spine
            chapterBlocks[bookA.bookId to 0] = blocksA
        }
        val storeB = MemoryStore().apply {
            books[bookB.bookId] = bookB
            spines[bookB.bookId] = spine
            chapterBlocks[bookB.bookId to 0] = blocksBWithIds
        }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val ann = BookAnnotation(
            id = 1L, bookId = bookA.bookId, kind = AnnotationKind.NOTE, noteText = "Target note",
            quote = "Once more.", spineIndex = 0, blockIndex = 3, startOffset = 0, endOffset = 10,
            locatorJson = locWithId.toJson(),
        )
        val annEv = coordA.queueAnnotationUpsert(bookA, ann, locWithId, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        val bmEv = coordA.queueBookmarkUpsert(bookA, 1L, 0, 3, "Once more.", locWithId, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        // Both note and bookmark resolve to block 4 via fragment #target, NOT block 3 (#other)
        val syncedAnn = storeB.annotations[annEv.syncId]!!
        assertEquals(0, syncedAnn.spineIndex)
        assertEquals(4, syncedAnn.blockIndex)
        val syncedBm = storeB.bookmarks[bmEv.syncId]!!
        assertEquals(0, syncedBm.chapterIndex)
        assertEquals(4, syncedBm.blockIndex)

        // Now remove IDs on both A and B so duplicate paragraphs are equally good matches -> must stay unplaced
        val server2 = RecordingServerTransport()
        val blocksANoId = blocksA.map { it.copy(anchorId = null) }
        val blocksBNoId = blocksBWithIds.map { it.copy(anchorId = null) }
        val locNoId = com.holos.reader.epub.PublicationLocatorResolver.capture(
            bookA.bookId, bookA.contentSha256, spine, 0, blocksANoId, 3, 0, "Once more.".length,
        )
        val storeA2 = MemoryStore().apply {
            books[bookA.bookId] = bookA
            spines[bookA.bookId] = spine
            chapterBlocks[bookA.bookId to 0] = blocksANoId
        }
        val storeB2 = MemoryStore().apply {
            books[bookB.bookId] = bookB
            spines[bookB.bookId] = spine
            chapterBlocks[bookB.bookId to 0] = blocksBNoId
        }
        val coordA2 = ReaderSyncCoordinator("dev-a", "A", storeA2, { "s1" }) { server2 }
        val coordB2 = ReaderSyncCoordinator("dev-b", "B", storeB2, { "s1" }) { server2 }

        val ann2 = ann.copy(locatorJson = locNoId.toJson())
        val annEv2 = coordA2.queueAnnotationUpsert(bookA, ann2, locNoId, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        val bmEv2 = coordA2.queueBookmarkUpsert(bookA, 1L, 0, 3, "Once more.", locNoId, clientUpdatedAtMs = 1000L, destinationScope = "s1")
        coordA2.syncNow()
        coordB2.syncNow()

        assertEquals(-1, storeB2.annotations[annEv2.syncId]!!.spineIndex)
        assertEquals(-1, storeB2.annotations[annEv2.syncId]!!.blockIndex)
        assertEquals(locNoId.toJson(), storeB2.annotations[annEv2.syncId]!!.locatorJson)
        assertEquals(-1, storeB2.bookmarks[bmEv2.syncId]!!.chapterIndex)
        assertEquals(-1, storeB2.bookmarks[bmEv2.syncId]!!.blockIndex)
        assertEquals(locNoId.toJson(), storeB2.bookmarks[bmEv2.syncId]!!.locatorJson)

        // Control: identical SHA-256 edition with duplicate paragraphs still places at exact block 3
        val storeSameSha = MemoryStore().apply {
            books[bookA.bookId] = bookA
            spines[bookA.bookId] = spine
            chapterBlocks[bookA.bookId to 0] = blocksBNoId
        }
        val coordSameSha = ReaderSyncCoordinator("dev-c", "C", storeSameSha, { "s1" }) { server2 }
        coordSameSha.syncNow()
        assertEquals(0, storeSameSha.annotations[annEv2.syncId]!!.spineIndex)
        assertEquals(3, storeSameSha.annotations[annEv2.syncId]!!.blockIndex)
    }

    @Test
    fun r619_crossEditionMissingOrUnreadableLocatorRemainsUnplacedAndPreservesNote() {
        val group = SyncWireCodec.editionGroupId("The Crossing", "Author X")
        val bookA = SyncBookRef("b-a", "a".repeat(64), "The Crossing", "Author X", 0, 0)
        val bookB = SyncBookRef("b-b", "b".repeat(64), "The Crossing", "Author X", 0, 0)

        val server = RecordingServerTransport()
        val annMissing = SyncWireCodec.encodeAnnotationPayload(
            kind = "NOTE", colorHex = "#FDE047", noteText = "Keep my note", quote = "Selected phrase",
            spineIndex = 2, blockIndex = 7, startOffset = 1, endOffset = 9, locatorJson = null,
        )
        server.pushEvents(
            SyncWireCodec.encodePushBatch(
                "dev-a", "A",
                listOf(
                    SyncOutboxEvent(
                        eventId = "ev-619-ann1", entityType = SyncEntityType.ANNOTATION, syncId = "ann-619-missing",
                        bookId = bookA.bookId, bookSha256 = bookA.contentSha256, editionGroupId = group, baseRevision = 0L,
                        op = SyncOp.UPSERT, payloadJson = annMissing, clientUpdatedAtMs = 100L, destinationScope = "s1",
                    ),
                    SyncOutboxEvent(
                        eventId = "ev-619-bm1", entityType = SyncEntityType.BOOKMARK, syncId = "bm-619-missing",
                        bookId = bookA.bookId, bookSha256 = bookA.contentSha256, editionGroupId = group, baseRevision = 0L,
                        op = SyncOp.UPSERT,
                        payloadJson = SyncWireCodec.encodeBookmarkPayload(2, 7, "Saved spot", null),
                        clientUpdatedAtMs = 101L, destinationScope = "s1",
                    ),
                    SyncOutboxEvent(
                        eventId = "ev-619-ann2", entityType = SyncEntityType.ANNOTATION, syncId = "ann-619-corrupt",
                        bookId = bookA.bookId, bookSha256 = bookA.contentSha256, editionGroupId = group, baseRevision = 0L,
                        op = SyncOp.UPSERT,
                        payloadJson = SyncWireCodec.encodeAnnotationPayload(
                            "NOTE", "#FDE047", "Corrupt loc note", "Quote 2", 3, 9, 2, 6, "{not-valid-json",
                        ),
                        clientUpdatedAtMs = 102L, destinationScope = "s1",
                    ),
                    SyncOutboxEvent(
                        eventId = "ev-619-ann3", entityType = SyncEntityType.ANNOTATION, syncId = "ann-619-nosha",
                        bookId = bookA.bookId, bookSha256 = "", editionGroupId = group, baseRevision = 0L,
                        op = SyncOp.UPSERT, payloadJson = annMissing, clientUpdatedAtMs = 103L, destinationScope = "s1",
                    ),
                ),
            ),
        )

        // Device B has a different EPUB edition
        val storeB = MemoryStore().apply { books[bookB.bookId] = bookB }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }
        coordB.syncNow()

        val ann1 = storeB.annotations["ann-619-missing"]!!
        assertEquals(-1, ann1.spineIndex)
        assertEquals(-1, ann1.blockIndex)
        assertEquals(0, ann1.startOffset)
        assertEquals(0, ann1.endOffset)
        assertEquals("Keep my note", ann1.noteText)
        assertEquals("Selected phrase", ann1.quote)

        val bm1 = storeB.bookmarks["bm-619-missing"]!!
        assertEquals(-1, bm1.chapterIndex)
        assertEquals(-1, bm1.blockIndex)
        assertEquals("Saved spot", bm1.excerpt)

        val ann2 = storeB.annotations["ann-619-corrupt"]!!
        assertEquals(-1, ann2.spineIndex)
        assertEquals(-1, ann2.blockIndex)
        assertEquals("{not-valid-json", ann2.locatorJson)
        assertEquals("Corrupt loc note", ann2.noteText)

        val ann3 = storeB.annotations["ann-619-nosha"]!!
        assertEquals(-1, ann3.spineIndex)
        assertEquals(-1, ann3.blockIndex)

        // Subsequent delete still removes the unplaced note cleanly
        server.pushEvents(
            SyncWireCodec.encodePushBatch(
                "dev-a", "A",
                listOf(
                    SyncOutboxEvent(
                        eventId = "ev-619-del", entityType = SyncEntityType.ANNOTATION, syncId = "ann-619-missing",
                        bookId = bookA.bookId, bookSha256 = bookA.contentSha256, editionGroupId = group, baseRevision = 1L,
                        op = SyncOp.DELETE, payloadJson = "{}", clientUpdatedAtMs = 200L, destinationScope = "s1",
                    ),
                ),
            ),
        )
        coordB.syncNow()
        assertNull(storeB.annotations["ann-619-missing"])

        // Control: identical SHA-256 edition still uses numeric fallback coordinates
        val storeSame = MemoryStore().apply { books[bookA.bookId] = bookA }
        val coordSame = ReaderSyncCoordinator("dev-c", "C", storeSame, { "s1" }) { server }
        coordSame.syncNow()
        val sameCorrupt = storeSame.annotations["ann-619-corrupt"]!!
        assertEquals(3, sameCorrupt.spineIndex)
        assertEquals(9, sameCorrupt.blockIndex)
        assertEquals(2, sameCorrupt.startOffset)
        assertEquals(6, sameCorrupt.endOffset)
    }

    @Test
    fun r650_renamedDifferentEditionKeepsSyncedNoteAndBookmarkEditsAndDeletesFlowing() {
        val server = RecordingServerTransport()
        val spine = listOf(com.holos.reader.epub.SpineItem(0, "s0", "Text/ch1.xhtml", "application/xhtml+xml"))
        val blocks = listOf(com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Shared sentence."))
        val bookA = SyncBookRef("book-a", "a".repeat(64), "Original Title", "Author", 0, 0)
        val bookB = SyncBookRef("book-b", "b".repeat(64), "Original Title", "Author", 0, 0)
        val locA = com.holos.reader.epub.PublicationLocatorResolver.capture(
            bookA.bookId, bookA.contentSha256, spine, 0, blocks, 0, 0, "Shared sentence.".length,
        )

        val storeA = MemoryStore().apply {
            books[bookA.bookId] = bookA
            spines[bookA.bookId] = spine
            chapterBlocks[bookA.bookId to 0] = blocks
        }
        val storeB = MemoryStore().apply {
            books[bookB.bookId] = bookB
            spines[bookB.bookId] = spine
            chapterBlocks[bookB.bookId to 0] = blocks
        }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        // 1. Initial sync binds note and bookmark to bookB across differing EPUB SHAs.
        val ann = BookAnnotation(
            id = 1L, bookId = bookA.bookId, kind = AnnotationKind.NOTE, noteText = "Initial note",
            quote = "Shared sentence.", spineIndex = 0, blockIndex = 0, startOffset = 0, endOffset = 16,
            locatorJson = locA.toJson(),
        )
        val annEv = coordA.queueAnnotationUpsert(bookA, ann, locA, clientUpdatedAtMs = 100L, destinationScope = "s1")
        val bmEv = coordA.queueBookmarkUpsert(bookA, 1L, 0, 0, "Shared sentence.", locA, clientUpdatedAtMs = 100L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()
        assertEquals("Initial note", storeB.annotations[annEv.syncId]?.noteText)
        assertNotNull(storeB.bookmarks[bmEv.syncId])

        // 2. Rename bookB so its editionGroupId no longer matches bookA (and SHAs already differ).
        storeB.books[bookB.bookId] = bookB.copy(title = "Completely Renamed Local Edition")

        // 3. Device A edits the note and deletes the bookmark; an unseen note from A is also pushed.
        coordA.queueAnnotationUpsert(bookA, ann.copy(noteText = "Updated after rename"), locA, clientUpdatedAtMs = 200L, destinationScope = "s1")
        coordA.queueBookmarkDelete(bookA, bmEv.syncId, 1L, clientUpdatedAtMs = 200L, destinationScope = "s1")
        val unseenAnn = ann.copy(id = 2L, noteText = "Brand new unseen note")
        val unseenEv = coordA.queueAnnotationUpsert(bookA, unseenAnn, locA, clientUpdatedAtMs = 200L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()

        // Already-bound note edit and bookmark deletion still apply on bookB.
        assertEquals("Updated after rename", storeB.annotations[annEv.syncId]?.noteText)
        assertNull(storeB.bookmarks[bmEv.syncId])
        // Genuinely unseen note for the unmatched edition remains deferred.
        assertNull(storeB.annotations[unseenEv.syncId])

        // 4. Subsequent note delete also applies cleanly on bookB.
        coordA.queueAnnotationDelete(bookA, annEv.syncId, 2L, clientUpdatedAtMs = 300L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()
        assertNull(storeB.annotations[annEv.syncId])
    }

    @Test
    fun r582_backwardPositionConflictAppearsInGlobalReviewAndResolvesBothWays() {
        val server = RecordingServerTransport()
        val book = sampleBook().copy(lastChapter = 0, lastBlock = 12)
        val storeA = MemoryStore().apply { books[book.bookId] = book.copy(lastChapter = 0, lastBlock = 4) }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "Tablet A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "Phone B", storeB, { "s1" }) { server }

        // Device A pushes an earlier position (block 4) while Device B is already at block 12.
        coordA.queuePositionUpdate(storeA.books[book.bookId]!!, 0, 4, clientUpdatedAtMs = 100L, destinationScope = "s1")
        coordA.syncNow()
        val res = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(1, res.conflicts)

        val unresolved = storeB.listUnresolvedConflicts()
        assertEquals(1, unresolved.size)
        val posConflict = unresolved.single()
        assertEquals(SyncEntityType.POSITION, posConflict.entityType)
        assertFalse(posConflict.blocksPush)

        // Global review (bookId == null) surfaces the backward position conflict;
        // book-scoped annotation review (bookId != null) remains note-only.
        val globalVisible = SyncConflictPresentation.filterReviewableConflicts(unresolved, bookId = null)
        assertEquals(listOf(posConflict), globalVisible)
        assertTrue(SyncConflictPresentation.filterReviewableConflicts(unresolved, bookId = book.bookId).isEmpty())

        // Superseded older position conflict for the same entity is deduplicated to the latest only.
        val older = posConflict.copy(id = posConflict.id - 1L, serverRevision = 0L)
        val deduped = SyncConflictPresentation.filterReviewableConflicts(listOf(older, posConflict), bookId = null)
        assertEquals(listOf(posConflict), deduped)

        // Branch 1: KEEP_REMOTE moves local progress to block 4 and clears the conflict.
        assertTrue(coordB.resolveConflict(posConflict, SyncConflictResolution.KEEP_REMOTE))
        assertEquals(0 to 4, storeB.getBookProgress(book.bookId))
        assertTrue(SyncConflictPresentation.filterReviewableConflicts(storeB.listUnresolvedConflicts(), bookId = null).isEmpty())

        // Branch 2: Fresh backward conflict resolved with KEEP_LOCAL_AS_NEW_REVISION keeps block 12
        // and pushes against the remote revision so Device A advances to block 12.
        val server2 = RecordingServerTransport()
        val storeA2 = MemoryStore().apply { books[book.bookId] = book.copy(lastChapter = 0, lastBlock = 4) }
        val storeB2 = MemoryStore().apply { books[book.bookId] = book }
        val coordA2 = ReaderSyncCoordinator("dev-a", "Tablet A", storeA2, { "s1" }) { server2 }
        val coordB2 = ReaderSyncCoordinator("dev-b", "Phone B", storeB2, { "s1" }) { server2 }
        coordA2.queuePositionUpdate(storeA2.books[book.bookId]!!, 0, 4, clientUpdatedAtMs = 100L, destinationScope = "s1")
        coordA2.syncNow()
        coordB2.syncNow()
        val posConflict2 = SyncConflictPresentation.filterReviewableConflicts(storeB2.listUnresolvedConflicts(), bookId = null).single()
        assertTrue(coordB2.resolveConflict(posConflict2, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        assertEquals(0 to 12, storeB2.getBookProgress(book.bookId))
        coordB2.syncNow()
        coordA2.syncNow()
        assertEquals(0 to 12, storeA2.getBookProgress(book.bookId))
    }

    @Test
    fun r635_offlineCreatedAndEditedNotePreservesOriginalCreatedAtAcrossSync() {
        val server = RecordingServerTransport()
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        val t1 = 1_767_225_600_000L
        val t2 = 1_767_312_000_000L
        val t3 = 1_767_398_400_000L

        // Device A creates a note offline at T1 and edits it offline at T2 before first sync.
        val created = BookAnnotation(
            id = 1L, bookId = book.bookId, kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Draft v1", quote = "Excerpt", spineIndex = 0, blockIndex = 1,
            startOffset = 0, endOffset = 7, locatorJson = null, createdAtMs = t1, updatedAtMs = t1,
        )
        val ev1 = coordA.queueAnnotationUpsert(book, created, clientUpdatedAtMs = t1, destinationScope = "s1")
        val edited = created.copy(noteText = "Edited offline v2", updatedAtMs = t2)
        coordA.queueAnnotationUpsert(book, edited, clientUpdatedAtMs = t2, destinationScope = "s1")

        // Coalesced outbox still carries createdAtMs = T1 and clientUpdatedAtMs = T2.
        coordA.syncNow()
        coordB.syncNow()

        val syncedOnB = storeB.annotations[ev1.syncId]!!
        assertEquals("Edited offline v2", syncedOnB.noteText)
        assertEquals(t1, syncedOnB.createdAtMs)
        assertEquals(t2, syncedOnB.updatedAtMs)

        // Subsequent edit at T3 updates updatedAtMs while keeping createdAtMs = T1.
        coordA.queueAnnotationUpsert(book, edited.copy(noteText = "Edited v3", updatedAtMs = t3), clientUpdatedAtMs = t3, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()
        val updatedOnB = storeB.annotations[ev1.syncId]!!
        assertEquals("Edited v3", updatedOnB.noteText)
        assertEquals(t1, updatedOnB.createdAtMs)
        assertEquals(t3, updatedOnB.updatedAtMs)

        // Legacy payload without createdAtMs still imports cleanly using updatedAtMs fallback.
        val legacyPayload = SyncWireCodec.encodeAnnotationPayload(
            "NOTE", "#FDE047", "Legacy note", "Q", 0, 2, 0, 1, null, createdAtMs = null,
        )
        assertFalse(legacyPayload.contains("createdAtMs"))
        server.pushEvents(
            SyncWireCodec.encodePushBatch(
                "dev-legacy", "Old",
                listOf(
                    SyncOutboxEvent(
                        eventId = "ev-635-legacy", entityType = SyncEntityType.ANNOTATION, syncId = "ann-635-legacy",
                        bookId = book.bookId, bookSha256 = book.contentSha256, editionGroupId = book.editionGroupId,
                        baseRevision = 0L, op = SyncOp.UPSERT, payloadJson = legacyPayload,
                        clientUpdatedAtMs = t2, destinationScope = "s1",
                    ),
                ),
            ),
        )
        coordB.syncNow()
        val legacyOnB = storeB.annotations["ann-635-legacy"]!!
        assertEquals(t2, legacyOnB.createdAtMs)
        assertEquals(t2, legacyOnB.updatedAtMs)

        // Payload byte limit includes createdAtMs field.
        val withCreated = SyncWireCodec.encodeAnnotationPayload(
            "NOTE", "#FDE047", "a", "Q", 0, 0, 0, 1, null, createdAtMs = t1,
        )
        val withoutCreated = SyncWireCodec.encodeAnnotationPayload(
            "NOTE", "#FDE047", "a", "Q", 0, 0, 0, 1, null, createdAtMs = null,
        )
        assertTrue(withCreated.toByteArray(Charsets.UTF_8).size > withoutCreated.toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun r600_idleLifecycleCheckpointPreservesForegroundSyncedPositionWhileDeliberateMoveSaves() {
        val server = RecordingServerTransport()
        val book = sampleBook().copy(lastChapter = 0, lastBlock = 2)
        val storeA = MemoryStore().apply { books[book.bookId] = book.copy(lastChapter = 0, lastBlock = 20) }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "s1" }) { server }

        // 1. Reader opens at (0, 2) and establishes its checkpoint.
        val checkpoint = ReadingSyncCheckpoint()
        checkpoint.restore(0, 2)

        // 2. While ReaderActivity sits idle at (0, 2), Device A syncs forward to (0, 20) and B pulls it.
        coordA.queuePositionUpdate(storeA.books[book.bookId]!!, 0, 20, clientUpdatedAtMs = 100L, destinationScope = "s1")
        coordA.syncNow()
        coordB.syncNow()
        assertEquals(0 to 20, storeB.getBookProgress(book.bookId))

        // 3. Idle onPause/onStop checkpoints at (0, 2) classify as RECORD_TIME_ONLY (no stale coord write or sync).
        assertEquals(PositionSaveAction.RECORD_TIME_ONLY, checkpoint.classifySave(0, 2))
        assertEquals(PositionSaveAction.RECORD_TIME_ONLY, checkpoint.classifySave(0, 2))
        assertEquals(0 to 20, storeB.getBookProgress(book.bookId))
        assertTrue(storeB.outbox.isEmpty())

        // 4. Deliberate navigation (either backward to (0, 1) or forward to (0, 9)) classifies as SAVE_AND_SYNC
        //    and pushes against the accepted remote revision.
        assertEquals(PositionSaveAction.SAVE_AND_SYNC, checkpoint.classifySave(0, 1))
        coordB.queuePositionUpdate(storeB.books[book.bookId]!!, 0, 1, clientUpdatedAtMs = 200L, destinationScope = "s1")
        assertEquals(1, storeB.outbox.size)
        assertEquals(1L, storeB.outbox.values.single().baseRevision)

        // 5. Subsequent idle checkpoint at (0, 1) is again RECORD_TIME_ONLY.
        assertEquals(PositionSaveAction.RECORD_TIME_ONLY, checkpoint.classifySave(0, 1))
        assertEquals(PositionSaveAction.SAVE_AND_SYNC, checkpoint.classifySave(0, 9))
    }

    @Test
    fun r655_restoreQueuedNotesAndBookmarksAfterOfflineRemoveAndReimport() {
        val server = RecordingServerTransport()
        val sha = "a".repeat(64)
        val book = sampleBook().copy(bookId = "b1", contentSha256 = sha)
        val store = MemoryStore().apply {
            books[book.bookId] = book
            spines[book.bookId] = listOf(SpineItem(0, "sp0", "ch0.xhtml", "application/xhtml+xml"))
            chapterBlocks[book.bookId to 0] = listOf(ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Перший абзац для синхронізації."))
        }
        var failPush = false
        val flakeyTransport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                if (failPush) throw IOException("offline during push")
                return server.pushEvents(bodyJson)
            }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = server.pullEvents(sinceSeq, limit)
            override fun verifiedOwnerMatches(): Boolean = true
        }
        val coord = ReaderSyncCoordinator("dev-a", "Phone", store, { "s1" }) { flakeyTransport }

        // 1. Completed initial sync at seq 1 (position update)
        coord.queuePositionUpdate(book, 0, 0, clientUpdatedAtMs = 100L, destinationScope = "s1")
        assertTrue(coord.syncNow() is SyncRunResult.Synced)
        assertEquals(1L, store.getLastServerSeq("s1"))

        // 2. Offline: create note + bookmark so both reach local outbox
        val localNote = BookAnnotation(
            id = 10L, bookId = book.bookId, kind = AnnotationKind.NOTE, colorHex = "#FDE047",
            noteText = "Офлайн нотатка", quote = "Перший абзац", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 12, createdAtMs = 200L, updatedAtMs = 200L,
        )
        val localBm = BookmarkRecord(
            id = 20L, bookId = book.bookId, chapterIndex = 0, blockIndex = 0,
            excerpt = "Закладка офлайн", createdAtMs = 210L,
        )
        store.annotations["ann-10"] = localNote
        store.annotationSyncIds[10L] = "ann-10"
        store.bookmarks["bm-20"] = localBm
        store.ensureBookmarkSyncId(20L)
        coord.queueAnnotationUpsert(book, localNote, destinationScope = "s1")
        coord.queueBookmarkUpsert(book, localBm.id, localBm.chapterIndex, localBm.blockIndex, localBm.excerpt, destinationScope = "s1")
        assertEquals(2, store.outbox.size)

        // 3. Remove book from Library (rows cleared, outbox survives) and re-import identical EPUB
        store.books.remove(book.bookId)
        store.annotations.clear()
        store.bookmarks.clear()
        val reimported = book.copy(bookId = "b1-reimported")
        store.books[reimported.bookId] = reimported
        store.spines[reimported.bookId] = listOf(SpineItem(0, "sp0", "ch0.xhtml", "application/xhtml+xml"))
        store.chapterBlocks[reimported.bookId to 0] = listOf(ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Перший абзац для синхронізації."))
        store.queuePendingRehydration("s1", sha)

        // 4. Failed push must leave pending rehydration marker intact for retry
        failPush = true
        val offlineRes = coord.syncNow()
        assertTrue(offlineRes is SyncRunResult.Offline)
        assertEquals(setOf(sha), store.listPendingBookRehydrationShas("s1"))
        assertEquals(2, store.outbox.size)

        // 5. Reconnect and sync twice -> both items restored once with original sync IDs and rev 1
        failPush = false
        val sync1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(2, sync1.applied)
        assertEquals(3L, sync1.latestSeq)
        assertTrue(store.outbox.isEmpty())
        assertTrue(store.listPendingBookRehydrationShas("s1").isEmpty())
        assertEquals(1, store.annotations.size)
        assertEquals(1, store.bookmarks.size)
        assertEquals(reimported.bookId, store.annotations["ann-10"]?.bookId)
        assertEquals("Офлайн нотатка", store.annotations["ann-10"]?.noteText)
        assertEquals(1L, store.annotationRevs["ann-10"])
        assertEquals(reimported.bookId, store.bookmarks["bm-20"]?.bookId)
        assertEquals("Закладка офлайн", store.bookmarks["bm-20"]?.excerpt)
        assertEquals(1L, store.bookmarkRevs["bm-20"])

        val sync2 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, sync2.pulled)
        assertEquals(1, store.annotations.size)
        assertEquals(1, store.bookmarks.size)

        // 6. A later tombstone from another device wins on subsequent re-import
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val coordB = ReaderSyncCoordinator("dev-b", "Tablet", storeB, { "s1" }) { server }
        coordB.syncNow()
        coordB.queueAnnotationDelete(book, syncId = "ann-10", baseRevision = 1L, destinationScope = "s1")
        coordB.syncNow()

        store.annotations.clear()
        store.bookmarks.clear()
        store.queuePendingRehydration("s1", sha)
        coord.syncNow()
        assertFalse(store.annotations.containsKey("ann-10"))
        assertTrue(store.bookmarks.containsKey("bm-20"))
    }

    @Test
    fun r656_reimportRestoresNotesAndBookmarksAcrossLegacyDecomposedAndNfcUnicodeEditionGroups() {
        val server = RecordingServerTransport()
        val senderSha = "1".repeat(64)
        val receiverSha = "2".repeat(64)
        val nfdTitle = "І\u0308жак"   // decomposed Ї
        val nfdAuthor = "Киі\u0308в"  // decomposed ї in author
        val nfcTitle = "Їжак"
        val nfcAuthor = "Київ"
        val legacyGroup = SyncWireCodec.legacyUnnormalizedEditionGroupId(nfdTitle, nfdAuthor)

        // Seed server history directly with legacy decomposed editionGroupId (simulating pre-#551 sender)
        val spine = listOf(SpineItem(0, "sp0", "ch0.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Унікальний текст для якоря."))
        val locWithAnchor = com.holos.reader.epub.PublicationLocatorResolver.capture(
            "sender-1", senderSha, spine, 0, blocks, 0, 0, 16,
        )!!.toJson()
        val notePayload = SyncWireCodec.encodeAnnotationPayload(
            "NOTE", "#FDE047", "Нотатка з іншого видання", "Унікальний текст",
            0, 0, 0, 16, locWithAnchor, createdAtMs = 300L,
        )
        val unplacedBmPayload = SyncWireCodec.encodeBookmarkPayload(
            99, 99, "Неіснуючий розділ", null,
        )
        server.pushEvents(
            """{"deviceId":"legacy-dev","deviceLabel":"Legacy","events":[""" +
                """{"eventId":"ev-n1","entityType":"annotation","syncId":"ann-nfd","bookSha256":"$senderSha","editionGroupId":"$legacyGroup","baseRevision":0,"op":"upsert","clientUpdatedAtMs":300,"payload":$notePayload},""" +
                """{"eventId":"ev-b1","entityType":"bookmark","syncId":"bm-nfd","bookSha256":"$senderSha","editionGroupId":"$legacyGroup","baseRevision":0,"op":"upsert","clientUpdatedAtMs":310,"payload":$unplacedBmPayload}""" +
                """]}""",
        )

        val receiverBook = SyncBookRef("rec-1", receiverSha, nfcTitle, nfcAuthor, 0, 0)
        val store = MemoryStore().apply {
            books[receiverBook.bookId] = receiverBook
            spines[receiverBook.bookId] = listOf(SpineItem(0, "sp0", "ch0.xhtml", "application/xhtml+xml"))
            chapterBlocks[receiverBook.bookId to 0] = listOf(ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Унікальний текст для якоря."))
        }
        val coord = ReaderSyncCoordinator("dev-r", "Receiver", store, { "s1" }) { server }

        // 1. Normal sync matches legacy decomposed group
        assertTrue(coord.syncNow() is SyncRunResult.Synced)
        assertEquals(1, store.annotations.size)
        assertEquals(1, store.bookmarks.size)

        // 2. Remove receiver book, re-import identical EPUB, mark pending rehydration, sync twice
        store.books.remove(receiverBook.bookId)
        store.annotations.clear()
        store.bookmarks.clear()
        val reimported = receiverBook.copy(bookId = "rec-2")
        store.books[reimported.bookId] = reimported
        store.spines[reimported.bookId] = listOf(SpineItem(0, "sp0", "ch0.xhtml", "application/xhtml+xml"))
        store.chapterBlocks[reimported.bookId to 0] = listOf(ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Унікальний текст для якоря."))
        store.queuePendingRehydration("s1", receiverSha)

        assertTrue(coord.syncNow() is SyncRunResult.Synced)
        assertTrue(coord.syncNow() is SyncRunResult.Synced)
        assertTrue(store.listPendingBookRehydrationShas("s1").isEmpty())
        assertEquals(1, store.annotations.size)
        assertEquals(1, store.bookmarks.size)
        val restoredNote = store.annotations["ann-nfd"]!!
        assertEquals(reimported.bookId, restoredNote.bookId)
        assertEquals(0, restoredNote.spineIndex)
        assertEquals(0, restoredNote.blockIndex)
        // Unresolvable bookmark locator stays unplaced (-1, -1)
        val restoredBm = store.bookmarks["bm-nfd"]!!
        assertEquals(reimported.bookId, restoredBm.bookId)
        assertEquals(-1, restoredBm.chapterIndex)
        assertEquals(-1, restoredBm.blockIndex)

        // 3. Unrelated work never acquires these records
        val otherBook = SyncBookRef("other-1", "3".repeat(64), "Інша книга", "Інший автор", 0, 0)
        val otherStore = MemoryStore().apply {
            books[otherBook.bookId] = otherBook
            queuePendingRehydration("s1", otherBook.contentSha256!!)
        }
        val otherCoord = ReaderSyncCoordinator("dev-o", "Other", otherStore, { "s1" }) { server }
        otherCoord.syncNow()
        assertTrue(otherStore.annotations.isEmpty())
        assertTrue(otherStore.bookmarks.isEmpty())
    }

    private class StrictPayloadLimitServer(
        private val maxPayloadBytes: Int = SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES,
    ) : SyncTransport {
        private val inner = RecordingServerTransport()
        private val seenEventIds = HashSet<String>()
        val pushedBodies = ArrayList<String>()
        val appliedEventIds = ArrayList<String>()
        val rejectedBodies = ArrayList<String>()

        @Suppress("UNCHECKED_CAST")
        override fun pushEvents(bodyJson: String): SyncPushResponse {
            val root = SyncWireCodec.parseJsonObject(bodyJson)!!
            val events = root["events"] as List<Map<String, Any?>>
            for (ev in events) {
                val payload = ev["payload"] as? Map<String, Any?> ?: emptyMap()
                val encoded = SyncWireCodec.encodeAny(payload)
                if (encoded.toByteArray(Charsets.UTF_8).size > maxPayloadBytes) {
                    rejectedBodies.add(bodyJson)
                    throw ReaderApiException(ReaderApiProblem.SERVER, 400, errorCode = "payload_too_large")
                }
            }
            val resp = inner.pushEvents(bodyJson)
            pushedBodies.add(bodyJson)
            for (ev in events) {
                val eid = ev["eventId"] as String
                if (seenEventIds.add(eid)) appliedEventIds.add(eid)
            }
            return resp
        }

        override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = inner.pullEvents(sinceSeq, limit)
    }

    private fun strictPayloadLimitServer(
        maxPayloadBytes: Int = SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES,
    ): StrictPayloadLimitServer = StrictPayloadLimitServer(maxPayloadBytes)

    private fun locatorSizedToExactPayloadBytes(
        targetBytes: Int,
        anchorFiller: String,
        quote: String = "Text",
        includeAnchor: Boolean = true,
        hrefPrefix: String = "ch0.xhtml",
    ): com.holos.reader.epub.PublicationLocator {
        val base = com.holos.reader.epub.PublicationLocator(
            publicationId = "b1",
            contentSha256 = "a".repeat(64),
            spineIndex = 0,
            spineHref = hrefPrefix,
            hrefOccurrence = 0,
            blockIndex = 0,
            anchorId = if (includeAnchor) "" else null,
            startOffset = 0,
            endOffset = quote.length,
            quote = quote,
            prefixContext = "pre ",
            suffixContext = " suf",
        )
        val baseBytes = SyncWireCodec.encodeBookmarkPayload(0, 0, quote, base.toJson()).toByteArray(Charsets.UTF_8).size
        val delta = targetBytes - baseBytes
        require(delta >= 0) { "targetBytes=$targetBytes smaller than base=$baseBytes" }
        // Each copy of anchorFiller is JSON-escaped inside locatorJson, then JSON-escaped again
        // inside encodeBookmarkPayload's locatorJson string field.
        val innerEscaped = SyncWireCodec.jsonStr(anchorFiller).drop(1).dropLast(1)
        val doubleEscaped = SyncWireCodec.jsonStr(innerEscaped).drop(1).dropLast(1)
        val unitBytes = doubleEscaped.toByteArray(Charsets.UTF_8).size
        val repeatCount = if (unitBytes > 0) delta / unitBytes else 0
        val padBytes = delta - repeatCount * unitBytes
        val added = anchorFiller.repeat(repeatCount) + "z".repeat(padBytes)
        val result = if (includeAnchor) {
            base.copy(anchorId = added)
        } else {
            base.copy(spineHref = hrefPrefix + added)
        }
        val actual = SyncWireCodec.encodeBookmarkPayload(0, 0, quote, result.toJson()).toByteArray(Charsets.UTF_8).size
        check(actual == targetBytes) { "Expected exact $targetBytes bytes for filler=$anchorFiller, got $actual" }
        return result
    }

    @Test
    fun r691_bookmarkPayloadExact32768And32769ByteBoundariesWithMultibyteAndEscaping() {
        val patterns = listOf(
            "ascii" to "a",
            "cyrillic_2byte" to "ї",
            "cjk_3byte" to "中",
            "emoji_4byte" to "\uD83D\uDE00",
            "escaped_quote_backslash" to "\"\\",
            "escaped_newline_ctrl" to "\n\u0007",
        )
        for ((name, filler) in patterns) {
            val exact = locatorSizedToExactPayloadBytes(32_768, filler, quote = "Текст \"1\"")
            val exactWire = SyncWireCodec.encodeBookmarkPayloadForWire(0, 0, "Текст \"1\"", exact)
            assertEquals("$name: exact 32768 must fit", 32_768, exactWire.toByteArray(Charsets.UTF_8).size)
            val exactParsed = com.holos.reader.epub.PublicationLocator.fromJson(
                SyncWireCodec.parseJsonObject(exactWire)!!["locatorJson"] as String,
            )!!
            assertEquals("$name: exact 32768 keeps anchorId", exact.anchorId, exactParsed.anchorId)

            val overByOne = locatorSizedToExactPayloadBytes(32_769, filler, quote = "Текст \"1\"")
            val rawOverBytes = SyncWireCodec.encodeBookmarkPayload(0, 0, "Текст \"1\"", overByOne.toJson())
                .toByteArray(Charsets.UTF_8).size
            assertEquals("$name: raw fixture must be 32769 bytes", 32_769, rawOverBytes)
            val overWire = SyncWireCodec.encodeBookmarkPayloadForWire(0, 0, "Текст \"1\"", overByOne)
            assertTrue("$name: 32769 drops optional frag to fit", SyncWireCodec.isPayloadWithinServerLimit(overWire))
            val overParsed = com.holos.reader.epub.PublicationLocator.fromJson(
                SyncWireCodec.parseJsonObject(overWire)!!["locatorJson"] as String,
            )!!
            assertNull("$name: dropped optional frag", overParsed.anchorId)
            assertEquals("$name: quote context retained", "Текст \"1\"", overParsed.quote)
            assertEquals("$name: prefix context retained", "pre ", overParsed.prefixContext)
            assertEquals("$name: suffix context retained", " suf", overParsed.suffixContext)

            // Same 32,768 vs 32,769 check when anchorId is absent (cannot shrink further)
            val noFragExact = locatorSizedToExactPayloadBytes(32_768, filler, quote = "Text", includeAnchor = false)
            val noFragExactWire = SyncWireCodec.encodeBookmarkPayloadForWire(0, 0, "Text", noFragExact)
            assertEquals("$name noFrag: exact 32768 fits", 32_768, noFragExactWire.toByteArray(Charsets.UTF_8).size)

            val noFragOver = locatorSizedToExactPayloadBytes(32_769, filler, quote = "Text", includeAnchor = false)
            val noFragOverWire = SyncWireCodec.encodeBookmarkPayloadForWire(0, 0, "Text", noFragOver)
            assertEquals("$name noFrag: 32769 stays oversized", 32_769, noFragOverWire.toByteArray(Charsets.UTF_8).size)
        }
    }

    @Test
    fun r691_longIdBookmarkDoesNotBlockPositionOrNoteAndSyncsWithoutFragment() {
        val spine = listOf(SpineItem(0, "sp0", "ch0.xhtml", "application/xhtml+xml"))
        val longId = "a".repeat(32_768)
        val shortId = "b".repeat(16)
        val blocks = listOf(
            ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Text", anchorId = longId),
            ReaderBlock(1, com.holos.reader.epub.BlockType.PARAGRAPH, "Control", anchorId = shortId),
        )
        val book = sampleBook()
        val storeA = MemoryStore().apply {
            books[book.bookId] = book
            spines[book.bookId] = spine
            chapterBlocks[book.bookId to 0] = blocks
        }
        val storeB = MemoryStore().apply {
            books[book.bookId] = book
            spines[book.bookId] = spine
            chapterBlocks[book.bookId to 0] = blocks
        }
        var online = false
        val server = strictPayloadLimitServer()
        val coordA = ReaderSyncCoordinator("dev-a", "Phone A", storeA, { "s1" }) { if (online) server else null }
        val coordB = ReaderSyncCoordinator("dev-b", "Phone B", storeB, { "s1" }) { server }

        val longLoc = com.holos.reader.epub.PublicationLocatorResolver.capture(
            book.bookId, book.contentSha256, spine, 0, blocks, 0, 0, 4,
        )
        val shortLoc = com.holos.reader.epub.PublicationLocatorResolver.capture(
            book.bookId, book.contentSha256, spine, 0, blocks, 1, 0, 7,
        )
        assertEquals(longId, longLoc.anchorId)
        assertEquals(shortId, shortLoc.anchorId)
        // Confirm the raw encoded payload matches the issue report (> 32,768 bytes)
        assertTrue(
            SyncWireCodec.encodeBookmarkPayload(0, 0, "Text", longLoc.toJson()).toByteArray(Charsets.UTF_8).size > 32_768,
        )

        // Persist full local bookmarks untouched
        storeA.upsertScopedBookmark("s1", "bm-1", book.bookId, 0, 0, "Text", longLoc.toJson(), 0L, 1_000L)
        storeA.upsertScopedBookmark("s1", "bm-2", book.bookId, 0, 1, "Control", shortLoc.toJson(), 0L, 1_100L)

        // Queue bookmark (long ID), control bookmark (16-letter ID), position, and note offline
        coordA.queueBookmarkUpsert(book, 1L, 0, 0, "Text", longLoc, clientUpdatedAtMs = 1_000L, eventId = "ev-bm-long")
        coordA.queueBookmarkUpsert(book, 2L, 0, 1, "Control", shortLoc, clientUpdatedAtMs = 1_100L, eventId = "ev-bm-short")
        coordA.queuePositionUpdate(book, 0, 1, shortLoc, clientUpdatedAtMs = 1_200L, eventId = "ev-pos")
        val ann = note("Hello note")
        storeA.annotations["ann-1"] = ann
        storeA.annotationSyncIds[ann.id] = "ann-1"
        coordA.queueAnnotationUpsert(book, ann, clientUpdatedAtMs = 1_300L, eventId = "ev-note")

        // Local long-ID bookmark still keeps its full 32,768-letter anchorId
        assertEquals(
            longId,
            com.holos.reader.epub.PublicationLocator.fromJson(storeA.bookmarks["bm-1"]!!.locatorJson)!!.anchorId,
        )

        // Reconnect and sync twice
        online = true
        val first = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(4, first.applied)
        assertEquals(0, first.conflicts)
        assertTrue(storeA.outbox.isEmpty())
        assertTrue(storeA.isolatedOutbox.isEmpty())

        val second = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(0, second.pushed)
        assertEquals(0, second.applied)
        assertEquals(4, server.appliedEventIds.size)

        // Device B receives position, note, and both bookmarks exactly once
        val pullB = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(4, pullB.pulled)
        assertEquals(0 to 1, storeB.getBookProgress(book.bookId))
        assertEquals("Hello note", storeB.annotations["ann-1"]?.noteText)

        val peerLongBm = storeB.bookmarks["bm-1"]!!
        assertEquals(0, peerLongBm.chapterIndex)
        assertEquals(0, peerLongBm.blockIndex)
        val peerLongLoc = com.holos.reader.epub.PublicationLocator.fromJson(peerLongBm.locatorJson)!!
        assertNull("Wire copy drops oversized optional frag", peerLongLoc.anchorId)
        assertEquals("Text", peerLongLoc.quote)

        val peerShortBm = storeB.bookmarks["bm-2"]!!
        assertEquals(0, peerShortBm.chapterIndex)
        assertEquals(1, peerShortBm.blockIndex)
        assertEquals(shortId, com.holos.reader.epub.PublicationLocator.fromJson(peerShortBm.locatorJson)!!.anchorId)
    }

    @Test
    fun r691_stillOversizedBookmarkWithoutFragmentStaysRecoverableWithoutBlocking() {
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val server = strictPayloadLimitServer()
        val coordA = ReaderSyncCoordinator("dev-a", "Phone A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "Phone B", storeB, { "s1" }) { server }

        val oversizedNoFrag = locatorSizedToExactPayloadBytes(32_769, "ї", quote = "Text", includeAnchor = false)
        storeA.upsertScopedBookmark("s1", "bm-1", book.bookId, 0, 0, "Text", oversizedNoFrag.toJson(), 0L, 1_000L)

        assertThrows(SyncPayloadTooLargeException::class.java) {
            coordA.queueBookmarkUpsert(book, 1L, 0, 0, "Text", oversizedNoFrag, clientUpdatedAtMs = 1_000L)
        }
        assertTrue(storeA.outbox.isEmpty())
        assertEquals(32_769, storeA.getBookmarkOversizedBytes("bm-1", "s1"))
        // Local bookmark locator is completely preserved
        assertEquals(oversizedNoFrag.toJson(), storeA.bookmarks["bm-1"]!!.locatorJson)

        // Unrelated edits still sync cleanly
        coordA.queuePositionUpdate(book, 0, 3, clientUpdatedAtMs = 1_100L, eventId = "ev-pos")
        val ann = note("Still syncs")
        storeA.annotations["ann-1"] = ann
        storeA.annotationSyncIds[ann.id] = "ann-1"
        coordA.queueAnnotationUpsert(book, ann, clientUpdatedAtMs = 1_200L, eventId = "ev-note")

        val res = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(2, res.applied)
        assertTrue(storeA.outbox.isEmpty())
        val pullB = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(2, pullB.pulled)
        assertEquals(0 to 3, storeB.getBookProgress(book.bookId))
        assertEquals("Still syncs", storeB.annotations["ann-1"]?.noteText)

        // Deleting the bookmark clears the oversized marker
        coordA.queueBookmarkDelete(book, "bm-1", 0L, clientUpdatedAtMs = 1_300L, eventId = "ev-del")
        assertNull(storeA.getBookmarkOversizedBytes("bm-1", "s1"))
    }

    @Test
    fun r691_legacySubmittedOversizedRowIsolatedWithoutRewriteOrStarvation() {
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val storeB = MemoryStore().apply { books[book.bookId] = book }
        val server = strictPayloadLimitServer()
        val coordA = ReaderSyncCoordinator("dev-a", "Phone A", storeA, { "s1" }) { server }
        val coordB = ReaderSyncCoordinator("dev-b", "Phone B", storeB, { "s1" }) { server }

        // Seed 64 legacy submitted oversized rows to also verify batch selection never starves row #65+
        val seededPayloads = LinkedHashMap<String, String>()
        for (i in 1..64) {
            val loc = com.holos.reader.epub.PublicationLocator(
                publicationId = book.bookId,
                contentSha256 = book.contentSha256,
                spineIndex = 0,
                spineHref = "ch0.xhtml",
                blockIndex = 0,
                anchorId = "a".repeat(32_768),
                startOffset = 0,
                endOffset = 4,
                quote = "Text",
            )
            val payload = SyncWireCodec.encodeBookmarkPayload(0, 0, "Text", loc.toJson())
            val eventId = "ev-legacy-$i"
            val syncId = "bm-$i"
            seededPayloads[eventId] = payload
            storeA.upsertScopedBookmark("s1", syncId, book.bookId, 0, 0, "Text", loc.toJson(), 0L, 900L + i)
            storeA.enqueueOutbox(
                SyncOutboxEvent(
                    eventId = eventId,
                    entityType = SyncEntityType.BOOKMARK,
                    syncId = syncId,
                    bookId = book.bookId,
                    bookSha256 = book.contentSha256,
                    editionGroupId = book.editionGroupId,
                    baseRevision = 0L,
                    op = SyncOp.UPSERT,
                    payloadJson = payload,
                    clientUpdatedAtMs = 900L + i,
                    destinationScope = "s1",
                    submitted = true,
                ),
            )
        }
        // Valid edits queued after the 64 oversized submitted rows
        coordA.queuePositionUpdate(book, 0, 2, clientUpdatedAtMs = 2_000L, eventId = "ev-pos")
        val ann = note("After legacy oversized rows")
        storeA.annotations["ann-1"] = ann
        storeA.annotationSyncIds[ann.id] = "ann-1"
        coordA.queueAnnotationUpsert(book, ann, clientUpdatedAtMs = 2_100L, eventId = "ev-note")

        val first = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(2, first.applied)
        assertTrue(server.rejectedBodies.isEmpty())
        assertTrue(storeA.outbox.isEmpty())
        assertEquals(64, storeA.isolatedOutbox.size)

        // Every submitted oversized row must remain untouched byte-for-byte under its original eventId
        for ((eventId, originalPayload) in seededPayloads) {
            val isolated = storeA.isolatedOutbox[eventId]!!
            assertEquals(eventId, isolated.eventId)
            assertTrue(isolated.submitted)
            assertEquals(originalPayload, isolated.payloadJson)
            assertEquals(originalPayload.toByteArray(Charsets.UTF_8).size, storeA.getBookmarkOversizedBytes(isolated.syncId, "s1"))
        }
        // Local bookmarks retain their full 32,768-letter anchors
        assertEquals(
            "a".repeat(32_768),
            com.holos.reader.epub.PublicationLocator.fromJson(storeA.bookmarks["bm-1"]!!.locatorJson)!!.anchorId,
        )

        // Second sync makes zero duplicate writes
        val second = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(0, second.pushed)
        assertEquals(0, second.applied)
        assertEquals(2, server.appliedEventIds.size)

        // Peer receives unrelated position and note exactly once
        val pullB = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(2, pullB.pulled)
        assertEquals(0 to 2, storeB.getBookProgress(book.bookId))
        assertEquals("After legacy oversized rows", storeB.annotations["ann-1"]?.noteText)
    }

    @Test
    fun r691_aggregateRequestLimitRemainsIndependentOfPerEventLimit() {
        val book = sampleBook()
        val storeA = MemoryStore().apply { books[book.bookId] = book }
        val server = strictPayloadLimitServer()
        val coordA = ReaderSyncCoordinator("dev-a", "Phone A", storeA, { "s1" }) { server }

        for (i in 1..12) {
            val ann = note("x".repeat(24_000) + "-$i")
            val syncId = "ann-$i"
            storeA.annotations[syncId] = ann
            storeA.annotationSyncIds[i.toLong()] = syncId
            coordA.queueAnnotationUpsert(book, ann.copy(id = i.toLong()), clientUpdatedAtMs = 1_000L + i, eventId = "ev-agg-$i")
        }
        val res = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(12, res.applied)
        assertTrue("Expected >1 batch for ~288 KiB total", server.pushedBodies.size > 1)
        for (body in server.pushedBodies) {
            assertTrue(body.toByteArray(Charsets.UTF_8).size <= 262_144)
        }
    }

    @Test
    fun r691_preparePushBatchTerminatesEvenIfStoreCannotIsolateOversizedRows() {
        val book = sampleBook()
        val baseStore = MemoryStore().apply { books[book.bookId] = book }
        // Wrap a store whose isolateOversizedOutbox/parkOutbox is a no-op (mirrors minimal fakes).
        val nonIsolatingStore = object : SyncBookStore by baseStore {
            override fun parkOutbox(eventId: String) = Unit
            override fun isolateOversizedOutbox(eventId: String) = Unit
        }
        val server = strictPayloadLimitServer()
        val coord = ReaderSyncCoordinator("dev-a", "Phone A", nonIsolatingStore, { "s1" }) { server }

        val hugePayload = """{"noteText":"${"x".repeat(40_000)}"}"""
        baseStore.enqueueOutbox(
            SyncOutboxEvent(
                eventId = "ev-stuck-1",
                entityType = SyncEntityType.ANNOTATION,
                syncId = "ann-stuck-1",
                bookId = book.bookId,
                bookSha256 = book.contentSha256,
                editionGroupId = book.editionGroupId,
                baseRevision = 0L,
                op = SyncOp.UPSERT,
                payloadJson = hugePayload,
                clientUpdatedAtMs = 1_000L,
                destinationScope = "s1",
                submitted = true,
            ),
        )
        coord.queuePositionUpdate(book, 0, 1, clientUpdatedAtMs = 1_100L, eventId = "ev-pos-ok")

        val res = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, res.applied)
        assertTrue(server.rejectedBodies.isEmpty())
        assertEquals(hugePayload, baseStore.outbox["ev-stuck-1"]?.payloadJson)
        assertEquals(hugePayload.toByteArray(Charsets.UTF_8).size, baseStore.getAnnotationOversizedBytes("ann-stuck-1", "s1"))
    }

    private fun note(text: String) = BookAnnotation(
        id = 1L, bookId = "b1", kind = AnnotationKind.NOTE, noteText = text,
        quote = "Q", spineIndex = 0, blockIndex = 0, startOffset = 0, endOffset = 1,
    )

    @Test
    fun r682_matchesLegacyWork2AfterUkrainianNfcNormalization() {
        val decomposedTitle = "І\u0308жак | гай"
        val decomposedAuthor = "Автор | І\u0308"
        val composedTitle = "Їжак | гай"
        val composedAuthor = "Автор | Ї"
        val rawIncoming = "work2:${decomposedTitle.length}:$decomposedTitle|${decomposedAuthor.length}:$decomposedAuthor"
        assertTrue(SyncWireCodec.editionGroupIdMatches(composedTitle, composedAuthor, rawIncoming))
        // Truncated / malformed framing must be rejected
        assertFalse(SyncWireCodec.editionGroupIdMatches(composedTitle, composedAuthor, "work2:99:$decomposedTitle|1:a"))
        assertFalse(SyncWireCodec.editionGroupIdMatches(composedTitle, composedAuthor, rawIncoming + "extra"))
    }
}
