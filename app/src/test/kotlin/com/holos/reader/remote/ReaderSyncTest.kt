package com.holos.reader.remote

import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class ReaderSyncTest {
    private companion object {
        const val POSITION_SCOPE = "position-owner"
    }

    @Test
    fun unicodeDeviceLabelsFitServerByteLimitWithoutChangingPendingEvents() {
        val event = SyncOutboxEvent(
            "ev-label", SyncEntityType.ANNOTATION, "ann-label", "book", "a".repeat(64),
            "work:book|author", 7, SyncOp.UPSERT, """{"noteText":"Тест"}""", 1234L,
        )
        val exact = "К".repeat(59) + "A (API 35)"
        val supplementary = "\uD801\uDC00"
        for ((input, expected) in listOf(
            "Test phone (API 35)" to "Test phone (API 35)",
            "a".repeat(129) to "a".repeat(128),
            exact to exact,
            "К".repeat(60) + " (API 35)" to "К".repeat(60) + " (API 35",
            "a".repeat(124) + supplementary + "x" to "a".repeat(124) + supplementary,
            "a".repeat(125) + supplementary to "a".repeat(125),
            "Test\nphone\u007f" to "Test phone ",
        )) {
            val batch = SyncWireCodec.encodePushBatch("test-device", input, listOf(event))
            val root = checkNotNull(SyncWireCodec.parseJsonObject(batch))
            assertEquals(expected, root["deviceLabel"])
            val sent = (root["events"] as List<*>).single() as Map<*, *>
            assertEquals(event.eventId, sent["eventId"])
            assertEquals(event.baseRevision, (sent["baseRevision"] as Number).toLong())
            assertEquals(SyncWireCodec.parseJsonObject(event.payloadJson), sent["payload"])
        }
    }

    /** In-memory reference server mirroring HolosReaderServer /v1/sync endpoints. */
    private class InMemorySyncServer {
        val requestCount = AtomicInteger(0)
        var failAfterCommitOnce = false

        private var latestSeq = 0L
        private val entities = LinkedHashMap<String, MutableMap<String, Any?>>()
        private val events = ArrayList<SyncRemoteEvent>()
        private val applied = HashMap<String, SyncPushResultItem>()

        fun push(bodyJson: String): SyncPushResponse {
            requestCount.incrementAndGet()
            @Suppress("UNCHECKED_CAST")
            val root = SyncWireCodec.parseJsonObject(bodyJson)!!
            val deviceId = root["deviceId"] as String
            val deviceLabel = (root["deviceLabel"] as? String).orEmpty()
            @Suppress("UNCHECKED_CAST")
            val rawEvents = root["events"] as List<Map<String, Any?>>
            val results = ArrayList<SyncPushResultItem>()

            for (ev in rawEvents) {
                val eventId = ev["eventId"] as String
                val entityType = SyncEntityType.fromWire(ev["entityType"] as String)!!
                val syncId = ev["syncId"] as String
                val op = SyncOp.fromWire(ev["op"] as String)!!
                val baseRev = (ev["baseRevision"] as Number).toLong()
                val bookSha = ev["bookSha256"] as? String
                val editionGroupId = ev["editionGroupId"] as String
                val clientMs = (ev["clientUpdatedAtMs"] as Number).toLong()
                @Suppress("UNCHECKED_CAST")
                val payload = (ev["payload"] as? Map<String, Any?>) ?: emptyMap()
                val payloadJson = SyncWireCodec.encodeAny(payload)

                val prev = applied[eventId]
                if (prev != null) {
                    results.add(prev.copy(status = "duplicate"))
                    continue
                }

                val key = "${entityType.wire}:$syncId"
                val cur = entities[key]
                val curRev = (cur?.get("revision") as? Number)?.toLong() ?: 0L

                if (baseRev == curRev) {
                    val newRev = curRev + 1L
                    val seq = ++latestSeq
                    val record = linkedMapOf<String, Any?>(
                        "entityType" to entityType.wire,
                        "syncId" to syncId,
                        "bookSha256" to (bookSha ?: ""),
                        "editionGroupId" to editionGroupId,
                        "revision" to newRev,
                        "deleted" to (op == SyncOp.DELETE),
                        "deviceId" to deviceId,
                        "deviceLabel" to deviceLabel,
                        "clientUpdatedAtMs" to clientMs,
                        "lastServerSeq" to seq,
                        "payload" to payload,
                    )
                    entities[key] = record
                    events.add(
                        SyncRemoteEvent(
                            seq, eventId, deviceId, deviceLabel, entityType, syncId,
                            bookSha, editionGroupId, op, newRev, clientMs, clientMs, payloadJson,
                        ),
                    )
                    val r = SyncPushResultItem(eventId, entityType, syncId, "applied", seq, newRev, null)
                    applied[eventId] = r
                    results.add(r)
                } else {
                    val serverEntityJson = cur?.let { SyncWireCodec.encodeAny(it) }
                    val r = SyncPushResultItem(
                        eventId, entityType, syncId, "conflict",
                        (cur?.get("lastServerSeq") as? Number)?.toLong() ?: 0L,
                        curRev,
                        serverEntityJson,
                    )
                    applied[eventId] = r
                    results.add(r)
                }
            }

            if (failAfterCommitOnce) {
                failAfterCommitOnce = false
                throw IOException("simulated lost HTTP response after server commit")
            }
            return SyncPushResponse(latestSeq, results)
        }

        fun pull(sinceSeq: Long, limit: Int): SyncPullResponse {
            requestCount.incrementAndGet()
            val matching = events.filter { it.serverSeq > sinceSeq }
            val page = matching.take(limit)
            return SyncPullResponse(sinceSeq, latestSeq, matching.size > page.size, page)
        }

        fun transport(): SyncTransport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse = push(bodyJson)
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = pull(sinceSeq, limit)
        }
    }

    /** In-memory SyncBookStore for fast deterministic JVM tests. */
    private class FakeSyncBookStore : SyncBookStore {
        val books = LinkedHashMap<String, SyncBookRef>()
        val spines = HashMap<String, List<SpineItem>>()
        val chapters = HashMap<Pair<String, Int>, List<ReaderBlock>>()
        var lastSeq = 0L
        val outbox = LinkedHashMap<String, SyncOutboxEvent>()
        private val deferred = LinkedHashMap<Pair<String, Long>, SyncRemoteEvent>()
        val conflicts = ArrayList<SyncConflictRecord>()
        private var nextConflictId = 1L
        val posRevs = HashMap<String, Long>()
        val scopedPosRevs = HashMap<Pair<String, String>, Long>()
        val bookmarks = LinkedHashMap<String, Triple<Int, Int, String>>() // syncId -> (ch, blk, excerpt)
        val bookmarkRevs = HashMap<String, Long>()
        val annotations = LinkedHashMap<String, BookAnnotation>() // syncId -> ann
        val annotationRevs = HashMap<String, Long>()
        val annIdToSyncId = HashMap<Long, String>()
        val tombstoneRevs = HashMap<Pair<SyncEntityType, String>, Long>()

        fun addBook(ref: SyncBookRef, spine: List<SpineItem>, chapterMap: Map<Int, List<ReaderBlock>>) {
            books[ref.bookId] = ref
            spines[ref.bookId] = spine
            chapterMap.forEach { (idx, blocks) -> chapters[ref.bookId to idx] = blocks }
        }

        override fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef? {
            if (!bookSha256.isNullOrBlank()) {
                books.values.firstOrNull { it.contentSha256.equals(bookSha256, ignoreCase = true) }?.let { return it }
            }
            return books.values.firstOrNull { it.editionGroupId == editionGroupId }
        }

        override fun loadSpine(bookId: String): List<SpineItem> = spines[bookId].orEmpty()
        override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> = chapters[bookId to spineIndex].orEmpty()
        override fun getLastServerSeq(): Long = lastSeq
        override fun setLastServerSeq(seq: Long) { lastSeq = seq }
        override fun enqueueOutbox(event: SyncOutboxEvent) { outbox[event.eventId] = event }
        override fun listOutbox(limit: Int): List<SyncOutboxEvent> = outbox.values.take(limit)
        override fun removeOutbox(eventId: String) { outbox.remove(eventId) }
        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean =
            outbox.values.any { it.entityType == entityType && it.syncId == syncId }
        override fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) {
            deferred[logScope to event.serverSeq] = event
        }
        override fun listDeferredEventsForScope(logScope: String): List<SyncRemoteEvent> =
            deferred.filterKeys { it.first == logScope }.values.toList()
        override fun listDeferredEventsForBook(logScope: String, bookSha256: String?, editionGroupId: String): List<SyncRemoteEvent> =
            listDeferredEventsForScope(logScope).filter { it.bookSha256 == bookSha256 || it.editionGroupId == editionGroupId }
        override fun removeDeferredEvent(logScope: String, serverSeq: Long, eventId: String) {
            deferred.remove(logScope to serverSeq)
        }
        override fun recordConflict(conflict: SyncConflictRecord): Long {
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
        override fun getBookPositionRevision(bookId: String): Long = posRevs[bookId] ?: 0L
        override fun getPositionRevisionForSyncId(bookId: String, syncId: String, logScope: String): Long =
            scopedPosRevs[logScope to syncId] ?: 0L
        override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) { posRevs[bookId] = revision }
        override fun updatePositionRevisionForSyncId(bookId: String, syncId: String, revision: Long, locatorJson: String?, logScope: String) {
            posRevs[bookId] = revision
            scopedPosRevs[logScope to syncId] = maxOf(scopedPosRevs[logScope to syncId] ?: 0L, revision)
        }
        override fun applyRemotePosition(bookId: String, spineIndex: Int, blockIndex: Int, revision: Long, locatorJson: String?, updatedAtMs: Long) {
            books[bookId]?.let { books[bookId] = it.copy(lastChapter = spineIndex, lastBlock = blockIndex) }
            posRevs[bookId] = revision
        }
        override fun ensureBookmarkSyncId(bookmarkId: Long): Pair<String, Long> = "bm-$bookmarkId" to (bookmarkRevs["bm-$bookmarkId"] ?: 0L)
        override fun updateBookmarkRevision(syncId: String, revision: Long) { bookmarkRevs[syncId] = revision }
        override fun upsertSyncedBookmark(syncId: String, bookId: String, chapterIndex: Int, blockIndex: Int, excerpt: String, locatorJson: String?, revision: Long, createdAtMs: Long) {
            bookmarks[syncId] = Triple(chapterIndex, blockIndex, excerpt)
            bookmarkRevs[syncId] = revision
        }
        override fun deleteSyncedBookmark(syncId: String) { bookmarks.remove(syncId) }
        override fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long> {
            val sid = annIdToSyncId.getOrPut(annotationId) { "ann-$annotationId" }
            return sid to (annotationRevs[sid] ?: 0L)
        }
        override fun getAnnotationRevision(syncId: String): Long = annotationRevs[syncId] ?: 0L
        override fun getAnnotationBySyncId(syncId: String, scope: String): BookAnnotation? = annotations[syncId]
        override fun getDeletedEntityRevision(entityType: SyncEntityType, syncId: String): Long =
            tombstoneRevs[entityType to syncId] ?: 0L

        override fun recordDeletedEntityRevision(entityType: SyncEntityType, syncId: String, revision: Long) {
            tombstoneRevs[entityType to syncId] = revision
        }

        override fun updateAnnotationRevision(syncId: String, revision: Long) { annotationRevs[syncId] = revision }
        override fun upsertSyncedAnnotation(
            syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String, quote: String,
            spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?, revision: Long, updatedAtMs: Long,
        ) {
            val id = annotations[syncId]?.id ?: syncId.hashCode().toLong()
            annIdToSyncId[id] = syncId
            annotations[syncId] = BookAnnotation(
                id = id, bookId = bookId, kind = kind, colorHex = colorHex,
                noteText = noteText, quote = quote, spineIndex = spineIndex, blockIndex = blockIndex,
                startOffset = startOffset, endOffset = endOffset, locatorJson = locatorJson,
                createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
            )
            annotationRevs[syncId] = revision
        }
        override fun deleteSyncedAnnotation(syncId: String) {
            annotations.remove(syncId)
            annotationRevs.remove(syncId)
        }
    }

    @Test
    fun syncOffIssuesZeroOutgoingRequests() {
        val server = InMemorySyncServer()
        val store = FakeSyncBookStore()
        val book = SyncBookRef("b1", "a".repeat(64), "Test Book", "Author", 0, 0)
        store.addBook(book, emptyList(), emptyMap())

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { null }
        coord.queuePositionUpdate(book, 1, 3)

        val result = coord.syncNow()
        assertEquals(SyncRunResult.Disabled, result)
        assertEquals(0, server.requestCount.get())
        assertEquals(1, store.outbox.size)
    }

    @Test
    fun lostResponseRetryIsIdempotentAndDoesNotDuplicateEvents() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val book = SyncBookRef("b1", "a".repeat(64), "Shared Work", "Author", 0, 0)
        storeA.addBook(book, emptyList(), emptyMap())

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA) { server.transport() }
        coordA.queuePositionUpdate(book, 2, 5, eventId = "ev-lost-resp-1")

        // Server commits, then drops response -> client treats as offline & keeps outbox item.
        server.failAfterCommitOnce = true
        val first = coordA.syncNow()
        assertTrue(first is SyncRunResult.Offline)
        assertEquals(1, storeA.outbox.size)

        // Retry with same eventId -> server returns duplicate, outbox clears cleanly, seq stays 1.
        val second = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(1, second.duplicates)
        assertEquals(0, second.applied)
        assertEquals(1L, second.latestSeq)
        assertTrue(storeA.outbox.isEmpty())
    }

    @Test
    fun offlineEditVsDeleteConflictResistsWallClockSkewInBothReconnectOrders() {
        // Order 1: B deletes first, then A reconnects with +24h skewed offline edit.
        run {
            val server = InMemorySyncServer()
            val storeA = FakeSyncBookStore()
            val storeB = FakeSyncBookStore()
            val bookA = SyncBookRef("ba", "a".repeat(64), "Conflict Book", "Author", 0, 0)
            val bookB = SyncBookRef("bb", "a".repeat(64), "Conflict Book", "Author", 0, 0)
            storeA.addBook(bookA, emptyList(), emptyMap())
            storeB.addBook(bookB, emptyList(), emptyMap())
            val coordA = ReaderSyncCoordinator("dev-a", "A", storeA) { server.transport() }
            val coordB = ReaderSyncCoordinator("dev-b", "B", storeB) { server.transport() }

            // A creates note at rev 1, B pulls it.
            val ann1 = BookAnnotation(id = 10L, bookId = "ba", kind = AnnotationKind.NOTE, noteText = "Original", quote = "Quote", spineIndex = 0, blockIndex = 1, startOffset = 0, endOffset = 5)
            storeA.annotations["ann-10"] = ann1
            coordA.queueAnnotationUpsert(bookA, ann1, clientUpdatedAtMs = 1_700_000_000_000L)
            coordA.syncNow()
            coordB.syncNow()
            assertEquals("Original", storeB.annotations["ann-10"]?.noteText)

            // Offline divergence: both changes are based on rev 1, regardless of clock skew.
            val bBase = storeB.getAnnotationRevision("ann-10")
            storeB.deleteSyncedAnnotation("ann-10")
            val deleted = coordB.queueAnnotationDelete(bookB, "ann-10", baseRevision = bBase, clientUpdatedAtMs = 1_700_000_001_000L)
            val edited = ann1.copy(noteText = "A offline +24h")
            storeA.annotations["ann-10"] = edited
            val edit = coordA.queueAnnotationUpsert(bookA, edited, clientUpdatedAtMs = 1_700_086_400_000L)
            assertEquals(1L, deleted.baseRevision)
            assertEquals(1L, edit.baseRevision)

            // B reconnects first -> delete commits at rev 2.
            val bSync = coordB.syncNow() as SyncRunResult.Synced
            assertEquals(1, bSync.applied)

            // A reconnects second -> conflict detected (no wall-clock auto-win), tombstone stays authoritative, A's edit preserved in conflicts!
            val aSync = coordA.syncNow() as SyncRunResult.Synced
            assertEquals(1, aSync.conflicts)
            assertFalse(storeA.annotations.containsKey("ann-10"))
            val conflict = storeA.listUnresolvedConflicts().single()
            assertEquals(2L, conflict.serverRevision)
            assertTrue(conflict.localJson.contains("A offline +24h"))
            assertTrue(SyncConflictPresentation.describeAnnotationConflict(conflict).remoteDeleted)
            assertEquals(2L, storeA.getDeletedEntityRevision(SyncEntityType.ANNOTATION, "ann-10"))
        }

        // Order 2: A reconnects first (rev 2), then B reconnects with delete (baseRevision=1) -> conflict detected on B!
        run {
            val server = InMemorySyncServer()
            val storeA = FakeSyncBookStore()
            val storeB = FakeSyncBookStore()
            val bookA = SyncBookRef("ba", "a".repeat(64), "Conflict Book", "Author", 0, 0)
            val bookB = SyncBookRef("bb", "a".repeat(64), "Conflict Book", "Author", 0, 0)
            storeA.addBook(bookA, emptyList(), emptyMap())
            storeB.addBook(bookB, emptyList(), emptyMap())
            val coordA = ReaderSyncCoordinator("dev-a", "A", storeA) { server.transport() }
            val coordB = ReaderSyncCoordinator("dev-b", "B", storeB) { server.transport() }

            val ann1 = BookAnnotation(id = 10L, bookId = "ba", kind = AnnotationKind.NOTE, noteText = "Original", quote = "Quote", spineIndex = 0, blockIndex = 1, startOffset = 0, endOffset = 5)
            storeA.annotations["ann-10"] = ann1
            coordA.queueAnnotationUpsert(bookA, ann1, clientUpdatedAtMs = 1_700_000_000_000L)
            coordA.syncNow()
            coordB.syncNow()

            // Offline divergence: A edits (skewed -24h past clock!), B deletes (+24h future clock!).
            val edited = ann1.copy(noteText = "A offline -24h")
            storeA.annotations["ann-10"] = edited
            val edit = coordA.queueAnnotationUpsert(bookA, edited, clientUpdatedAtMs = 1_699_913_600_000L)
            val bBase = storeB.getAnnotationRevision("ann-10")
            storeB.deleteSyncedAnnotation("ann-10")
            val deleted = coordB.queueAnnotationDelete(bookB, "ann-10", baseRevision = bBase, clientUpdatedAtMs = 1_700_086_400_000L)
            assertEquals(1L, edit.baseRevision)
            assertEquals(1L, deleted.baseRevision)

            // A reconnects first -> commits at rev 2.
            val aSync = coordA.syncNow() as SyncRunResult.Synced
            assertEquals(1, aSync.applied)

            // B reconnects second -> conflict detected regardless of B's +24h clock; A's rev 2 note is preserved on B!
            val bSync = coordB.syncNow() as SyncRunResult.Synced
            assertEquals(1, bSync.conflicts)
            assertEquals("A offline -24h", storeB.annotations["ann-10"]?.noteText)
            val conflict = storeB.listUnresolvedConflicts().single()
            assertEquals(2L, conflict.serverRevision)
            val versions = SyncConflictPresentation.describeAnnotationConflict(conflict)
            assertEquals(SyncOp.DELETE, versions.localOp)
            assertEquals("A offline -24h", versions.remoteNoteText)
        }
    }

    @Test
    fun backwardRemotePositionCreatesConflictInsteadOfAutoJumpingBackward() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()
        val bookA = SyncBookRef("ba", "a".repeat(64), "Progress Book", "Author", lastChapter = 1, lastBlock = 2)
        val bookB = SyncBookRef("bb", "a".repeat(64), "Progress Book", "Author", lastChapter = 3, lastBlock = 10)
        storeA.addBook(bookA, emptyList(), emptyMap())
        storeB.addBook(bookB, emptyList(), emptyMap())

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { "verified-owner" }) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { "verified-owner" }) { server.transport() }

        coordA.queuePositionUpdate(bookA, spineIndex = 1, blockIndex = 2, clientUpdatedAtMs = 1_700_086_400_000L)
        coordA.syncNow()

        // B is at (3, 10) and pulls A's earlier position (1, 2) -> must NOT jump backward; must record conflict!
        val bSync = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(1, bSync.conflicts)
        assertEquals(3 to 10, storeB.getBookProgress("bb"))
        val conflict = storeB.listUnresolvedConflicts().single()
        assertEquals(SyncEntityType.POSITION, conflict.entityType)

        // Explicitly accepting remote resolves conflict and moves B to (1, 2).
        assertEquals("verified-owner", conflict.destinationScope)
        assertTrue(coordB.resolveConflict(conflict, SyncConflictResolution.KEEP_REMOTE))
        assertEquals(1 to 2, storeB.getBookProgress("bb"))
        assertTrue(storeB.listUnresolvedConflicts().isEmpty())
    }

    private class PositionEditions(
        destinationBlock: Int = 1,
        sourceSha: String? = "a".repeat(64),
        exactEpub: Boolean = false,
        repeatPassage: Boolean = false,
    ) {
        private val server = InMemorySyncServer()
        private val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()
        val source = SyncBookRef("edition-a", sourceSha, "Shared Novel", "Author", 2, 3)
        val destination = source.copy(
            bookId = "edition-b",
            contentSha256 = if (exactEpub) sourceSha?.uppercase() else "b".repeat(64),
            lastChapter = 0,
            lastBlock = destinationBlock,
        )
        private val passage = "The ferry vanished on the far side of the river."
        private val sourceSpine = List(3) { SpineItem(it, "s$it", "chapter-$it.xhtml", "application/xhtml+xml") }
        private val sourceBlocks = List(4) { ReaderBlock(it, BlockType.PARAGRAPH, if (it == 3) passage else "Source paragraph $it") }
        val locator = requireNotNull(
            PublicationLocatorResolver.capturePosition(source.bookId, source.contentSha256, sourceSpine, 2, sourceBlocks[3]),
        )
        private val destinationBlocks = List(10) {
            ReaderBlock(it, BlockType.PARAGRAPH, if (it == 8 || (repeatPassage && it == 3)) passage else "Different paragraph $it")
        }
        private val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { POSITION_SCOPE }) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { POSITION_SCOPE }) { server.transport() }

        init {
            storeA.addBook(source, sourceSpine, mapOf(2 to sourceBlocks))
            if (exactEpub) {
                storeB.addBook(destination, sourceSpine, mapOf(2 to sourceBlocks))
            } else {
                val destinationSpine = listOf(
                    sourceSpine[2].copy(index = 0),
                    sourceSpine[1],
                    SpineItem(2, "s0", "unrelated.xhtml", "application/xhtml+xml"),
                )
                val unrelated = List(4) { ReaderBlock(it, BlockType.PARAGRAPH, "Unrelated chapter paragraph $it") }
                storeB.addBook(destination, destinationSpine, mapOf(0 to destinationBlocks, 2 to unrelated))
            }
        }

        fun push(locatorJson: String? = locator.toJson()) {
            val event = coordA.queuePositionUpdate(source, 2, 3)
            storeA.enqueueOutbox(event.copy(payloadJson = SyncWireCodec.encodePositionPayload(2, 3, locatorJson)))
            assertEquals(1, (coordA.syncNow() as SyncRunResult.Synced).applied)
        }

        fun destinationProgress() = storeB.getBookProgress(destination.bookId)
    }

    @Test
    fun exactEpubUsesLegacyNumericPositionWithoutLocator() {
        val fixture = PositionEditions(exactEpub = true)
        fixture.push(locatorJson = null)

        fixture.coordB.syncNow() as SyncRunResult.Synced

        assertEquals(2 to 3, fixture.destinationProgress())
    }

    @Test
    fun crossEditionPositionUsesVerifiedTextInsteadOfSourceIndices() {
        val fixture = PositionEditions()
        fixture.push()

        fixture.coordB.syncNow() as SyncRunResult.Synced

        assertEquals(0 to 8, fixture.destinationProgress())
    }

    @Test
    fun unverifiedPositionsRemainDeferredAcrossReplayAndCanApplyToAnExactEpub() {
        for (locatorKind in listOf("missing", "malformed", "no quote", "no matching text", "ambiguous")) {
            val fixture = PositionEditions(repeatPassage = locatorKind == "ambiguous")
            val locator = fixture.locator
            val locatorJson = when (locatorKind) {
                "missing" -> null
                "malformed" -> locator.toJson().replace(",\"si\":", "\"si\":")
                "no quote" -> locator.copy(
                    publicationId = fixture.destination.bookId,
                    contentSha256 = fixture.destination.contentSha256,
                    quote = "",
                    endOffset = 0,
                ).toJson()
                "no matching text" -> locator.copy(
                    quote = "Missing passage",
                    endOffset = "Missing passage".length,
                ).toJson()
                "ambiguous" -> locator.toJson()
                else -> error(locatorKind)
            }
            fixture.push(locatorJson)

            fixture.coordB.syncNow() as SyncRunResult.Synced
            fixture.coordB.syncNow() as SyncRunResult.Synced

            assertEquals(locatorKind, 0 to 1, fixture.destinationProgress())
            assertEquals(locatorKind, 0L, fixture.storeB.getBookPositionRevision(fixture.destination.bookId))
            val imported = fixture.source.copy(bookId = "exact-import", lastChapter = 0, lastBlock = 0)
            fixture.storeB.addBook(imported, emptyList(), emptyMap())
            assertEquals(locatorKind, 1, fixture.coordB.reconcileDeferredEventsForBook(imported))
            assertEquals(locatorKind, 2 to 3, fixture.storeB.getBookProgress(imported.bookId))
            assertEquals(locatorKind, 0 to 1, fixture.destinationProgress())
        }
    }

    @Test
    fun backwardConflictComparesRelocatedPositionAndExplicitApprovalUsesThatPlacement() {
        val fixture = PositionEditions(destinationBlock = 9)
        fixture.push()

        val pulled = fixture.coordB.syncNow() as SyncRunResult.Synced

        // Source (2, 3) looks forward from (0, 9), but the text matches local (0, 8).
        assertEquals(1, pulled.conflicts)
        assertEquals(0 to 9, fixture.destinationProgress())
        val conflict = fixture.storeB.listUnresolvedConflicts().single()
        assertTrue(fixture.coordB.resolveConflict(conflict, SyncConflictResolution.KEEP_REMOTE))
        assertEquals(0 to 8, fixture.destinationProgress())
    }

    @Test
    fun pushConflictCannotApproveUnplacedPositionUsingLocalDigest() {
        val fixture = PositionEditions()
        fixture.push(locatorJson = null)
        fixture.coordB.queuePositionUpdate(fixture.destination, 0, 1)

        val pulled = fixture.coordB.syncNow() as SyncRunResult.Synced

        assertEquals(1, pulled.conflicts)
        val conflict = fixture.storeB.listUnresolvedConflicts().single()
        assertEquals(listOf(SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION), fixture.coordB.conflictResolutions(conflict))
        assertFalse(fixture.coordB.resolveConflict(conflict, SyncConflictResolution.KEEP_REMOTE))
        assertEquals(0 to 1, fixture.destinationProgress())
    }

    @Test
    fun locatorDigestCannotReplaceMissingEventDigest() {
        val fixture = PositionEditions(sourceSha = null)
        fixture.push(
            fixture.locator.copy(
                publicationId = fixture.destination.bookId,
                contentSha256 = fixture.destination.contentSha256,
                quote = "",
                endOffset = 0,
            ).toJson(),
        )

        fixture.coordB.syncNow() as SyncRunResult.Synced

        assertEquals(0 to 1, fixture.destinationProgress())
    }

    @Test
    fun unverifiedLegacyConflictCannotUseLocalDigestAsRemoteProvenance() {
        val fixture = PositionEditions()
        val destination = fixture.destination
        fixture.storeB.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.POSITION,
                syncId = SyncWireCodec.positionSyncId(destination.editionGroupId),
                bookId = destination.bookId,
                localJson = """{"bookSha256":"${destination.contentSha256}","editionGroupId":"${destination.editionGroupId}","payload":{"spineIndex":0,"blockIndex":1}}""",
                remoteJson = """{"deleted":false,"payload":{"spineIndex":0,"blockIndex":3}}""",
                serverRevision = 1L,
                destinationScope = POSITION_SCOPE,
            ),
        )

        val conflict = fixture.storeB.listUnresolvedConflicts().single()
        assertEquals(listOf(SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION), fixture.coordB.conflictResolutions(conflict))
        assertFalse(fixture.coordB.resolveConflict(conflict, SyncConflictResolution.KEEP_REMOTE))
        assertEquals(0 to 1, fixture.destinationProgress())
    }

    @Test
    fun readingPositionCaptureKeepsAUnicodeSafeBoundedQuoteOnTheCurrentSpineOccurrence() {
        val spine = List(3) { SpineItem(it, "s$it", "repeat.xhtml", "application/xhtml+xml") }
        val text = "x".repeat(127) + "\uD83E\uDDED" + "z".repeat(12_000)
        val block = ReaderBlock(5, BlockType.PARAGRAPH, text)
        val captured = requireNotNull(PublicationLocatorResolver.capturePosition("book", null, spine, 2, block))

        assertEquals(2, captured.hrefOccurrence)
        assertEquals(5, captured.blockIndex)
        assertEquals(text.substring(0, 127), captured.quote)
        assertEquals(text.substring(127, 175), captured.suffixContext)
        assertEquals(captured, PublicationLocator.fromJson(captured.toJson()))
    }

    @Test
    fun crossEditionSyncPreservesRepeatedSpineHrefOccurrence() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()

        val sharedBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Shared interlude heading."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Repeated interlude body with occurrence-sensitive bookmark anchor."),
        )
        // Edition 1 on A: spine [ch0.xhtml, shared.xhtml (occ=0), shared.xhtml (occ=1)]
        val spineA = listOf(
            SpineItem(0, "s0", "ch0.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "shared.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s2", "shared.xhtml", "application/xhtml+xml"),
        )
        val bookA = SyncBookRef("book-ed1", "1".repeat(64), "Repeated Href Novel", "C12 Author", 0, 0)
        storeA.addBook(bookA, spineA, mapOf(0 to listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Ch0")), 1 to sharedBlocks, 2 to sharedBlocks))

        // Edition 2 on B (different SHA, same title/author, shifted spine!):
        // spine [ch0.xhtml, intro.xhtml, shared.xhtml (occ=0), shared.xhtml (occ=1)]
        val spineB = listOf(
            SpineItem(0, "s0", "ch0.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "intro.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s2", "shared.xhtml", "application/xhtml+xml"),
            SpineItem(3, "s3", "shared.xhtml", "application/xhtml+xml"),
        )
        val bookB = SyncBookRef("book-ed2", "2".repeat(64), "Repeated Href Novel", "C12 Author", 0, 0)
        storeB.addBook(bookB, spineB, mapOf(0 to listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Ch0")), 1 to listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Intro")), 2 to sharedBlocks, 3 to sharedBlocks))

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB) { server.transport() }

        // A captures locator on spine=2 (shared.xhtml, hrefOccurrence=1), block=1.
        val locA = PublicationLocatorResolver.capture(
            publicationId = bookA.bookId,
            contentSha256 = bookA.contentSha256,
            spine = spineA,
            spineIndex = 2,
            blocks = sharedBlocks,
            blockIndex = 1,
            startOffset = 0,
            endOffset = 23,
        )
        assertEquals(1, locA.hrefOccurrence)

        val ann = BookAnnotation(
            id = 42L,
            bookId = bookA.bookId,
            kind = AnnotationKind.NOTE,
            noteText = "Second occurrence note",
            quote = locA.quote,
            spineIndex = 2,
            blockIndex = 1,
            startOffset = 0,
            endOffset = 23,
            locatorJson = locA.toJson(),
        )
        coordA.queueAnnotationUpsert(bookA, ann, locA)
        coordA.syncNow()

        // B pulls -> must relocate from spine 2 to spine 3 (NOT spine 2 which is occ=0!)
        coordB.syncNow()
        val syncedOnB = storeB.annotations["ann-42"]
        assertNotNull(syncedOnB)
        assertEquals("Second occurrence note", syncedOnB!!.noteText)
        assertEquals(3, syncedOnB.spineIndex)
        assertEquals(1, syncedOnB.blockIndex)
        assertEquals(1, syncedOnB.locator()?.hrefOccurrence)
    }

    @Test
    fun backwardConflictKeepLocalIncludesVerifiedLocatorForCrossEditionRelocation() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()
        val storeC = FakeSyncBookStore()

        val earlyPassage = "The ferry vanished on the far side of the river."
        val laterPassage = "The harbor beacon flickered twice through the fog."
        val spineA = List(3) { SpineItem(it, "s$it", "ch-$it.xhtml", "application/xhtml+xml") }
        val blocksA2 = List(13) { idx ->
            val text = when (idx) {
                3 -> earlyPassage
                11 -> laterPassage
                else -> "Edition A paragraph $idx"
            }
            ReaderBlock(idx, BlockType.PARAGRAPH, text)
        }
        val spineB = List(3) { SpineItem(it, "b$it", "ch-${2 - it}.xhtml", "application/xhtml+xml") }
        val blocksB0 = List(10) { idx ->
            val text = when (idx) {
                8 -> earlyPassage
                9 -> laterPassage
                else -> "Edition B paragraph $idx"
            }
            ReaderBlock(idx, BlockType.PARAGRAPH, text)
        }

        val bookA = SyncBookRef("ed-a", "a".repeat(64), "Beacon Novel", "Author", 2, 3)
        val bookB = SyncBookRef("ed-b", "b".repeat(64), "Beacon Novel", "Author", 0, 9)
        val bookC = SyncBookRef("ed-c", "b".repeat(64), "Beacon Novel", "Author", 0, 5)
        storeA.addBook(bookA, spineA, mapOf(2 to blocksA2))
        storeB.addBook(bookB, spineB, mapOf(0 to blocksB0))
        storeC.addBook(bookC, spineB, mapOf(0 to blocksB0))

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { POSITION_SCOPE }) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { POSITION_SCOPE }) { server.transport() }
        val coordC = ReaderSyncCoordinator("dev-c", "C", storeC, { POSITION_SCOPE }) { server.transport() }

        val locA = PublicationLocatorResolver.capturePosition(bookA.bookId, bookA.contentSha256, spineA, 2, blocksA2[3])
        coordA.queuePositionUpdate(bookA, 2, 3, locA)
        assertEquals(1, (coordA.syncNow() as SyncRunResult.Synced).applied)

        // B at (0, 9) pulls A's (2, 3) -> relocates to (0, 8), creates backward conflict with local locator for (0, 9).
        val pulledB = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(1, pulledB.conflicts)
        assertEquals(0 to 9, storeB.getBookProgress(bookB.bookId))
        val conflict = storeB.listUnresolvedConflicts().single()
        val localPayload = (SyncWireCodec.parseJsonObject(conflict.localJson)?.get("payload") as? Map<*, *>)!!
        val savedLocator = PublicationLocator.fromJson(localPayload["locatorJson"] as? String)
        assertNotNull(savedLocator)
        assertEquals(laterPassage, savedLocator!!.quote)

        // Keep Local queues one revision with B's exact SHA and verified locator, then A relocates to (2, 11).
        assertTrue(coordB.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        val queued = storeB.outbox.values.single()
        assertEquals(1L, queued.baseRevision)
        assertEquals(bookB.contentSha256, queued.bookSha256)
        assertTrue(queued.payloadJson.contains("locatorJson"))

        assertEquals(1, (coordB.syncNow() as SyncRunResult.Synced).applied)
        coordA.syncNow()
        assertEquals(2 to 11, storeA.getBookProgress(bookA.bookId))

        // Same-edition control C also moves to (0, 9).
        coordC.syncNow()
        assertEquals(0 to 9, storeC.getBookProgress(bookC.bookId))
    }

    @Test
    fun legacyBackwardConflictWithoutLocatorRecapturesOnlyForMatchingEdition() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()

        val laterPassage = "The harbor beacon flickered twice through the fog."
        val spineA = List(3) { SpineItem(it, "s$it", "ch-$it.xhtml", "application/xhtml+xml") }
        val blocksA2 = List(13) { ReaderBlock(it, BlockType.PARAGRAPH, if (it == 11) laterPassage else "A $it") }
        val spineB = List(1) { SpineItem(0, "b0", "ch-2.xhtml", "application/xhtml+xml") }
        val blocksB0 = List(10) { ReaderBlock(it, BlockType.PARAGRAPH, if (it == 9) laterPassage else "B $it") }

        val bookA = SyncBookRef("ed-a", "a".repeat(64), "Beacon Legacy", "Author", 0, 0)
        val bookB = SyncBookRef("ed-b", "b".repeat(64), "Beacon Legacy", "Author", 0, 9)
        storeA.addBook(bookA, spineA, mapOf(2 to blocksA2))
        storeB.addBook(bookB, spineB, mapOf(0 to blocksB0))

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { POSITION_SCOPE }) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { POSITION_SCOPE }) { server.transport() }

        // Seed revision 1 on Server from A so Keep Local has baseRevision 1.
        coordA.queuePositionUpdate(bookA, 0, 1)
        assertEquals(1, (coordA.syncNow() as SyncRunResult.Synced).applied)

        val syncId = SyncWireCodec.positionSyncId(bookB.editionGroupId)
        val matchingId = storeB.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.POSITION,
                syncId = syncId,
                bookId = bookB.bookId,
                localJson = """{"op":"upsert","editionGroupId":"${bookB.editionGroupId}","bookSha256":"${bookB.contentSha256}","payload":{"spineIndex":0,"blockIndex":9}}""",
                remoteJson = """{"deleted":false,"bookSha256":"${bookA.contentSha256}","payload":{"spineIndex":0,"blockIndex":1}}""",
                serverRevision = 1L,
                destinationScope = POSITION_SCOPE,
            ),
        )
        val matchingConflict = storeB.listUnresolvedConflicts().single { it.id == matchingId }
        assertTrue(coordB.resolveConflict(matchingConflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        val queued = storeB.outbox.values.single()
        assertTrue(queued.payloadJson.contains(laterPassage))
        assertEquals(1, (coordB.syncNow() as SyncRunResult.Synced).applied)

        coordA.syncNow()
        assertEquals(2 to 11, storeA.getBookProgress(bookA.bookId))

        // Negative guard: if conflict's local bookSha256 belongs to a different edition ("c"...),
        // resolution must NOT recapture a locator from bookB or overwrite bookSha256 with bookB's SHA.
        val mismatchedId = storeB.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.POSITION,
                syncId = syncId,
                bookId = bookB.bookId,
                localJson = """{"op":"upsert","editionGroupId":"${bookB.editionGroupId}","bookSha256":"${"c".repeat(64)}","payload":{"spineIndex":0,"blockIndex":9}}""",
                remoteJson = """{"deleted":false,"bookSha256":"${bookA.contentSha256}","payload":{"spineIndex":0,"blockIndex":1}}""",
                serverRevision = 2L,
                destinationScope = POSITION_SCOPE,
            ),
        )
        val mismatchedConflict = storeB.listUnresolvedConflicts().single { it.id == mismatchedId }
        assertTrue(coordB.resolveConflict(mismatchedConflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        val mismatchedQueued = storeB.outbox.values.single()
        assertEquals("c".repeat(64), mismatchedQueued.bookSha256)
        assertFalse(mismatchedQueued.payloadJson.contains("locatorJson"))
    }

    @Test
    fun backwardConflictKeepLocalWithoutTrustworthyPassageDefersOnAlternateEdition() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()
        val storeC = FakeSyncBookStore()

        val earlyPassage = "The ferry vanished on the far side of the river."
        val spineA = List(3) { SpineItem(it, "s$it", "ch-$it.xhtml", "application/xhtml+xml") }
        val blocksA2 = List(10) { ReaderBlock(it, BlockType.PARAGRAPH, if (it == 3) earlyPassage else "Edition A $it") }
        val spineB = List(1) { SpineItem(0, "b0", "ch-2.xhtml", "application/xhtml+xml") }
        // Block 9 on B is blank -> no trustworthy locator can be produced.
        val blocksB0 = List(10) { ReaderBlock(it, BlockType.PARAGRAPH, when (it) { 8 -> earlyPassage; 9 -> "   "; else -> "B $it" }) }

        val bookA = SyncBookRef("ed-a", "a".repeat(64), "Unlocatable Novel", "Author", 2, 3)
        val bookB = SyncBookRef("ed-b", "b".repeat(64), "Unlocatable Novel", "Author", 0, 9)
        val bookC = SyncBookRef("ed-c", "b".repeat(64), "Unlocatable Novel", "Author", 0, 4)
        storeA.addBook(bookA, spineA, mapOf(2 to blocksA2))
        storeB.addBook(bookB, spineB, mapOf(0 to blocksB0))
        storeC.addBook(bookC, spineB, mapOf(0 to blocksB0))

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { POSITION_SCOPE }) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { POSITION_SCOPE }) { server.transport() }
        val coordC = ReaderSyncCoordinator("dev-c", "C", storeC, { POSITION_SCOPE }) { server.transport() }

        val locA = PublicationLocatorResolver.capturePosition(bookA.bookId, bookA.contentSha256, spineA, 2, blocksA2[3])
        coordA.queuePositionUpdate(bookA, 2, 3, locA)
        coordA.syncNow()

        assertEquals(1, (coordB.syncNow() as SyncRunResult.Synced).conflicts)
        val conflict = storeB.listUnresolvedConflicts().single()
        assertTrue(coordB.resolveConflict(conflict, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))
        assertFalse(storeB.outbox.values.single().payloadJson.contains("locatorJson"))
        assertEquals(1, (coordB.syncNow() as SyncRunResult.Synced).applied)

        // Alternate edition A must keep (2, 3) rather than trusting B's (0, 9) coordinates.
        coordA.syncNow()
        assertEquals(2 to 3, storeA.getBookProgress(bookA.bookId))

        // Same-edition C moves cleanly to (0, 9).
        coordC.syncNow()
        assertEquals(0 to 9, storeC.getBookProgress(bookC.bookId))
    }

    @Test
    fun pipeInTitleOrAuthorProducesDistinctWorkIdentitiesWhilePreservingUnaffectedIds() {
        val g1 = SyncWireCodec.editionGroupId("Harbor|Log", "Mira")
        val g2 = SyncWireCodec.editionGroupId("Harbor", "Log|Mira")
        val g3 = SyncWireCodec.editionGroupId("Harbor", "Mira")
        assertTrue(g1 != g2)
        assertTrue(g1 != g3)
        assertTrue(g2 != g3)

        val p1 = SyncWireCodec.positionSyncId(g1)
        val p2 = SyncWireCodec.positionSyncId(g2)
        val p3 = SyncWireCodec.positionSyncId(g3)
        assertTrue(p1 != p2 && p1 != p3 && p2 != p3)

        // Matching across normalized editions of the same piped work.
        assertEquals(g1, SyncWireCodec.editionGroupId("  Harbor|Log ", "MIRA"))
        assertEquals(p1, SyncWireCodec.positionSyncId(SyncWireCodec.editionGroupId("harbor|log", "  mira  ")))

        // Unaffected metadata preserves exact legacy format.
        assertEquals("work:dune|frank herbert", SyncWireCodec.editionGroupId("Dune", "Frank Herbert"))
        assertEquals("work:harbor|mira", g3)
        assertEquals("work:work2:3:foo|bar", SyncWireCodec.editionGroupId("work2:3:foo", "bar"))

        // Long Unicode metadata with pipe and surrogate pairs stays <= 256 UTF-8 bytes and distinct.
        val longTitleA = "А".repeat(115) + "\uD83E\uDDED|Б"
        val longAuthorA = "В"
        val longTitleB = "А".repeat(115) + "\uD83E\uDDED"
        val longAuthorB = "Б|В"
        val lgA = SyncWireCodec.editionGroupId(longTitleA, longAuthorA)
        val lgB = SyncWireCodec.editionGroupId(longTitleB, longAuthorB)
        assertTrue(lgA.toByteArray(Charsets.UTF_8).size <= 256)
        assertTrue(lgB.toByteArray(Charsets.UTF_8).size <= 256)
        assertTrue(lgA != lgB)
        assertTrue(SyncWireCodec.positionSyncId(lgA) != SyncWireCodec.positionSyncId(lgB))
        assertFalse(Character.isHighSurrogate(lgA.substringBefore('#').last()))
        assertFalse(Character.isHighSurrogate(lgB.substringBefore('#').last()))
    }

    @Test
    fun booksWithPipeInMetadataMaintainIndependentRevisionsAcrossOneAndTwoDevices() {
        val server = InMemorySyncServer()
        val storeA = FakeSyncBookStore()
        val storeB = FakeSyncBookStore()

        val book1A = SyncBookRef("b1-a", "1".repeat(64), "Harbor|Log", "Mira", 0, 0)
        val book2A = SyncBookRef("b2-a", "2".repeat(64), "Harbor", "Log|Mira", 0, 0)
        val book1B = SyncBookRef("b1-b", "1".repeat(64), "Harbor|Log", "Mira", 0, 0)
        val book2B = SyncBookRef("b2-b", "2".repeat(64), "Harbor", "Log|Mira", 0, 0)

        // Alternate edition of Book 1 on B (same piped metadata, different SHA) with shared passage.
        val passage = "At dawn the harbor log noted clear water."
        val spine1 = listOf(SpineItem(0, "s0", "ch0.xhtml", "application/xhtml+xml"))
        val blocks1A = List(10) { ReaderBlock(it, BlockType.PARAGRAPH, if (it == 8) passage else "A $it") }
        val blocks1BAlt = List(12) { ReaderBlock(it, BlockType.PARAGRAPH, if (it == 11) passage else "Alt $it") }
        val book1BAlt = SyncBookRef("b1-b-alt", "3".repeat(64), "  Harbor|Log ", "MIRA", 0, 0)

        storeA.addBook(book1A, spine1, mapOf(0 to blocks1A))
        storeA.addBook(book2A, emptyList(), emptyMap())
        storeB.addBook(book1B, spine1, mapOf(0 to blocks1A))
        storeB.addBook(book2B, emptyList(), emptyMap())

        // Seed an ambiguous legacy revision under the pre-#484 collided ID; neither book may copy it.
        val legacyCollidedSyncId = SyncWireCodec.positionSyncId("work:harbor|log|mira")
        storeA.scopedPosRevs[POSITION_SCOPE to legacyCollidedSyncId] = 9L
        storeB.scopedPosRevs[POSITION_SCOPE to legacyCollidedSyncId] = 9L

        val coordA = ReaderSyncCoordinator("dev-a", "A", storeA, { POSITION_SCOPE }) { server.transport() }
        val coordB = ReaderSyncCoordinator("dev-b", "B", storeB, { POSITION_SCOPE }) { server.transport() }

        // Book 1 first write starts at baseRevision 0 -> rev 1; Book 2 first write on B also starts at baseRevision 0 -> rev 1.
        val ev1 = coordA.queuePositionUpdate(
            book1A, 0, 8,
            PublicationLocatorResolver.capturePosition(book1A.bookId, book1A.contentSha256, spine1, 0, blocks1A[8]),
        )
        assertEquals(0L, ev1.baseRevision)
        assertEquals(1, (coordA.syncNow() as SyncRunResult.Synced).applied)
        assertEquals(1L, storeA.getPositionRevisionForSyncId(book1A.bookId, ev1.syncId, POSITION_SCOPE))

        val ev2 = coordB.queuePositionUpdate(book2B, 0, 3)
        assertEquals(0L, ev2.baseRevision)
        assertTrue(ev1.syncId != ev2.syncId)
        val bSync = coordB.syncNow() as SyncRunResult.Synced
        assertEquals(1, bSync.applied)
        assertEquals(0, bSync.conflicts)
        assertEquals(1L, storeB.getPositionRevisionForSyncId(book2B.bookId, ev2.syncId, POSITION_SCOPE))

        // Pull on A receives Book 2 without touching Book 1, then advances Book 1 to rev 2 and Book 2 to rev 2 on same device.
        coordA.syncNow()
        assertEquals(0 to 3, storeA.getBookProgress(book2A.bookId))
        assertEquals(0 to 0, storeA.getBookProgress(book1A.bookId))
        assertEquals(1L, storeA.getPositionRevisionForSyncId(book2A.bookId, ev2.syncId, POSITION_SCOPE))

        val ev1Next = coordA.queuePositionUpdate(book1A, 0, 9)
        val ev2Next = coordA.queuePositionUpdate(book2A, 0, 7)
        assertEquals(1L, ev1Next.baseRevision)
        assertEquals(1L, ev2Next.baseRevision)
        val aNext = coordA.syncNow() as SyncRunResult.Synced
        assertEquals(2, aNext.applied)
        assertEquals(0, aNext.conflicts)

        coordB.syncNow()
        assertEquals(0 to 9, storeB.getBookProgress(book1B.bookId))
        assertEquals(0 to 7, storeB.getBookProgress(book2B.bookId))

        // Alternate edition of Book 1 (same piped metadata, different SHA) relocates to block 11 from Book 1's rev 1 locator.
        val storeAlt = FakeSyncBookStore()
        storeAlt.addBook(book1BAlt, spine1, mapOf(0 to blocks1BAlt))
        val coordAlt = ReaderSyncCoordinator("dev-alt", "Alt", storeAlt, { POSITION_SCOPE }) { server.transport() }
        // Only replay seq 1 (Book 1's anchored checkpoint at block 8) by resetting seq to 0 and checking first event applies.
        storeAlt.lastSeq = 0L
        coordAlt.syncNow()
        assertEquals(0 to 11, storeAlt.getBookProgress(book1BAlt.bookId))
    }
}
