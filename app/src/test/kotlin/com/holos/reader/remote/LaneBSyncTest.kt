package com.holos.reader.remote

import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class LaneBSyncTest {

    private class MemoryStore : SyncBookStore {
        val books = LinkedHashMap<String, SyncBookRef>()
        var lastSeq = 0L
        val outbox = LinkedHashMap<String, SyncOutboxEvent>()
        val conflicts = ArrayList<SyncConflictRecord>()
        private var nextConflictId = 1L
        val posRevs = HashMap<String, Long>()
        val bookmarks = LinkedHashMap<String, Triple<Int, Int, String>>()
        val bookmarkRevs = HashMap<String, Long>()
        val annotations = LinkedHashMap<String, BookAnnotation>()
        val annotationRevs = HashMap<String, Long>()

        override fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef? {
            if (!bookSha256.isNullOrBlank()) {
                books.values.firstOrNull { it.contentSha256.equals(bookSha256, ignoreCase = true) }?.let { return it }
            }
            return books.values.firstOrNull { it.editionGroupId == editionGroupId }
        }

        override fun loadSpine(bookId: String): List<SpineItem> = emptyList()
        override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> = emptyList()
        override fun getLastServerSeq(): Long = lastSeq
        override fun setLastServerSeq(seq: Long) { lastSeq = seq }
        override fun enqueueOutbox(event: SyncOutboxEvent) { outbox[event.eventId] = event }
        override fun listOutbox(limit: Int): List<SyncOutboxEvent> = outbox.values.take(limit)
        override fun removeOutbox(eventId: String) { outbox.remove(eventId) }
        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean =
            outbox.values.any { it.entityType == entityType && it.syncId == syncId }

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
        override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) { posRevs[bookId] = revision }
        override fun applyRemotePosition(bookId: String, spineIndex: Int, blockIndex: Int, revision: Long, locatorJson: String?, updatedAtMs: Long) {
            books[bookId]?.let { books[bookId] = it.copy(lastChapter = spineIndex, lastBlock = blockIndex) }
            posRevs[bookId] = revision
        }

        override fun ensureBookmarkSyncId(bookmarkId: Long): Pair<String, Long> =
            "bm-$bookmarkId" to (bookmarkRevs["bm-$bookmarkId"] ?: 0L)

        override fun getBookmarkRevision(syncId: String): Long = bookmarkRevs[syncId] ?: 0L
        override fun updateBookmarkRevision(syncId: String, revision: Long) { bookmarkRevs[syncId] = revision }
        override fun upsertSyncedBookmark(syncId: String, bookId: String, chapterIndex: Int, blockIndex: Int, excerpt: String, locatorJson: String?, revision: Long, createdAtMs: Long) {
            bookmarks[syncId] = Triple(chapterIndex, blockIndex, excerpt)
            bookmarkRevs[syncId] = revision
        }

        override fun deleteSyncedBookmark(syncId: String) { bookmarks.remove(syncId) }
        override fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long> =
            "ann-$annotationId" to (annotationRevs["ann-$annotationId"] ?: 0L)

        override fun getAnnotationRevision(syncId: String): Long = annotationRevs[syncId] ?: 0L
        override fun updateAnnotationRevision(syncId: String, revision: Long) { annotationRevs[syncId] = revision }
        override fun upsertSyncedAnnotation(
            syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String, quote: String,
            spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?, revision: Long, updatedAtMs: Long,
        ) {
            annotations[syncId] = BookAnnotation(
                id = syncId.hashCode().toLong(), bookId = bookId, kind = kind, colorHex = colorHex,
                noteText = noteText, quote = quote, spineIndex = spineIndex, blockIndex = blockIndex,
                startOffset = startOffset, endOffset = endOffset, locatorJson = locatorJson,
                createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
            )
            annotationRevs[syncId] = revision
        }

        override fun deleteSyncedAnnotation(syncId: String) { annotations.remove(syncId) }
    }

    @Test
    fun r333_pullCursorDoesNotJumpPastUnconsumedPages() {
        val store = MemoryStore()
        val book = SyncBookRef("b1", "a".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        var calls = 0
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse = SyncPushResponse(0L, emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                calls++
                if (calls == 3) throw java.io.IOException("connection dropped mid-pull")
                val nextSeq = sinceSeq + 1L
                return SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 500L,
                    hasMore = nextSeq < 500L,
                    events = listOf(
                        SyncRemoteEvent(
                            serverSeq = nextSeq,
                            eventId = "ev-$nextSeq",
                            deviceId = "dev-other",
                            deviceLabel = "Other",
                            entityType = SyncEntityType.POSITION,
                            syncId = SyncWireCodec.positionSyncId(book.editionGroupId),
                            bookSha256 = book.contentSha256,
                            editionGroupId = book.editionGroupId,
                            op = SyncOp.UPSERT,
                            revision = nextSeq,
                            clientUpdatedAtMs = 1000L + nextSeq,
                            serverReceivedAtMs = 1000L + nextSeq,
                            payloadJson = """{"spineIndex":0,"blockIndex":$nextSeq}""",
                        ),
                    ),
                )
            }
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val result = coord.syncNow()
        assertTrue(result is SyncRunResult.Offline)
        // Must have stopped at the last actually consumed page event (2), NOT jumped to latestSeq = 500!
        assertEquals(2L, store.lastSeq)
    }

    @Test
    fun r345_resolveConflictKeepLocalPreservesDeleteOp() {
        val store = MemoryStore()
        val book = SyncBookRef("b1", "b".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        val localJson = SyncWireCodec.encodeAny(
            linkedMapOf(
                "op" to SyncOp.DELETE.wire,
                "editionGroupId" to book.editionGroupId,
                "bookSha256" to book.contentSha256,
                "payload" to emptyMap<String, Any?>(),
            ),
        )
        val conflict = SyncConflictRecord(
            id = 0L,
            entityType = SyncEntityType.ANNOTATION,
            syncId = "ann-1",
            bookId = book.bookId,
            localJson = localJson,
            remoteJson = """{"revision":2,"deleted":false,"payload":{"noteText":"edited remotely"}}""",
            serverRevision = 2L,
            createdAtMs = 1000L,
            resolved = false,
            destinationScope = "verified-owner",
        )
        val conflictId = store.recordConflict(conflict)
        val saved = store.listUnresolvedConflicts().single { it.id == conflictId }

        val coord = ReaderSyncCoordinator("dev-a", "A", store, { "verified-owner" }) {
            object : SyncTransport {
                override fun pushEvents(bodyJson: String): SyncPushResponse = error("Resolving must not send")
                override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = error("Resolving must not send")
            }
        }
        assertTrue(coord.resolveConflict(saved, SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION))

        val queued = store.outbox.values.single()
        assertEquals(SyncOp.DELETE, queued.op)
        assertEquals(2L, queued.baseRevision)
        assertEquals("ann-1", queued.syncId)
    }

    @Test
    fun r368_and_r370_ukrainianAndLongMetadataProduceValidAsciiSyncIdsAndBoundedEditionGroupIds() {
        val longTitle = "Українська назва книги ".repeat(20)
        val longAuthor = "Тарас Григорович Шевченко ".repeat(10)
        val editionId = SyncWireCodec.editionGroupId(longTitle, longAuthor)

        assertTrue(
            "editionGroupId UTF-8 byte length must be <= 256, was ${editionId.toByteArray(StandardCharsets.UTF_8).size}",
            editionId.toByteArray(StandardCharsets.UTF_8).size <= 256,
        )

        val posSyncId = SyncWireCodec.positionSyncId(editionId)
        assertTrue("positionSyncId must be <= 128 chars, was ${posSyncId.length}", posSyncId.length <= 128)
        assertTrue(
            "positionSyncId must be pure printable ASCII without spaces: $posSyncId",
            posSyncId.all { it.code in 0x21..0x7E },
        )
        assertTrue(posSyncId.startsWith("pos:sha256:"))

        // Legacy pure-ASCII token editionGroupId remains backward-compatible, while strings with spaces/pipes hash safely.
        assertEquals("pos:isbn:9780441172719", SyncWireCodec.positionSyncId("isbn:9780441172719"))
        val pipedEdition = SyncWireCodec.editionGroupId("Dune", "Frank Herbert")
        val pipedPosId = SyncWireCodec.positionSyncId(pipedEdition)
        assertTrue(pipedPosId.startsWith("pos:sha256:"))
        assertTrue(pipedPosId.all { it.code in 0x21..0x7E })
    }

    @Test
    fun r369_offlinePositionUpdatesCoalescePendingOutboxEvents() {
        val store = MemoryStore()
        val book = SyncBookRef("b1", "c".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { null }
        coord.queuePositionUpdate(book, 0, 1, eventId = "ev-1")
        coord.queuePositionUpdate(book, 0, 2, eventId = "ev-2")
        coord.queuePositionUpdate(book, 1, 5, eventId = "ev-3")

        assertEquals(1, store.outbox.size)
        val remaining = store.outbox.values.single()
        assertEquals("ev-3", remaining.eventId)
        assertTrue(remaining.payloadJson.contains("\"blockIndex\":5"))
    }

    @Test
    fun r398_staleRemoteBookmarkAndAnnotationEventsDoNotOverwriteNewerLocalRevision() {
        val store = MemoryStore()
        val book = SyncBookRef("b1", "d".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        store.upsertSyncedBookmark("bm-1", book.bookId, 3, 9, "Latest", null, revision = 5L, createdAtMs = 5000L)
        store.upsertSyncedAnnotation(
            "ann-1", book.bookId, AnnotationKind.NOTE, "#FFF", "Latest note", "quote",
            3, 9, 0, 5, null, revision = 5L, updatedAtMs = 5000L,
        )

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse = SyncPushResponse(0L, emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = SyncPullResponse(
                since = sinceSeq,
                latestSeq = 2L,
                hasMore = false,
                events = listOf(
                    SyncRemoteEvent(
                        serverSeq = 1L,
                        eventId = "ev-stale-bm",
                        deviceId = "dev-other",
                        deviceLabel = "Other",
                        entityType = SyncEntityType.BOOKMARK,
                        syncId = "bm-1",
                        bookSha256 = book.contentSha256,
                        editionGroupId = book.editionGroupId,
                        op = SyncOp.UPSERT,
                        revision = 3L,
                        clientUpdatedAtMs = 3000L,
                        serverReceivedAtMs = 3000L,
                        payloadJson = """{"chapterIndex":1,"blockIndex":1,"excerpt":"Stale"}""",
                    ),
                    SyncRemoteEvent(
                        serverSeq = 2L,
                        eventId = "ev-stale-ann",
                        deviceId = "dev-other",
                        deviceLabel = "Other",
                        entityType = SyncEntityType.ANNOTATION,
                        syncId = "ann-1",
                        bookSha256 = book.contentSha256,
                        editionGroupId = book.editionGroupId,
                        op = SyncOp.DELETE,
                        revision = 5L,
                        clientUpdatedAtMs = 4000L,
                        serverReceivedAtMs = 4000L,
                        payloadJson = """{}""",
                    ),
                ),
            )
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val res = coord.syncNow()
        assertTrue(res is SyncRunResult.Synced)
        assertEquals("Latest", store.bookmarks["bm-1"]?.third)
        assertEquals(5L, store.bookmarkRevs["bm-1"])
        assertNotNull(store.annotations["ann-1"])
        assertEquals("Latest note", store.annotations["ann-1"]?.noteText)
    }

    @Test
    fun r334_pushSplitsBatchesByUtf8ByteBudget() {
        val store = MemoryStore()
        val book = SyncBookRef("b1", "e".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book

        // Queue 14 valid annotations (~28 KiB each <= 32 KiB per-event limit, ~392 KiB total),
        // which exceeds the 256 KiB aggregate push batch cap.
        val bigNote = "x".repeat(28_000)
        for (i in 1..14) {
            store.enqueueOutbox(
                SyncOutboxEvent(
                    eventId = "ev-big-$i",
                    entityType = SyncEntityType.ANNOTATION,
                    syncId = "ann-big-$i",
                    bookId = book.bookId,
                    bookSha256 = book.contentSha256,
                    editionGroupId = book.editionGroupId,
                    op = SyncOp.UPSERT,
                    baseRevision = 0L,
                    payloadJson = """{"noteText":"$bigNote"}""",
                    clientUpdatedAtMs = 1000L + i,
                    createdAtMs = 1000L + i,
                ),
            )
        }

        val pushPayloadBytes = ArrayList<Int>()
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val bytes = bodyJson.toByteArray(StandardCharsets.UTF_8).size
                pushPayloadBytes.add(bytes)
                @Suppress("UNCHECKED_CAST")
                val root = SyncWireCodec.parseJsonObject(bodyJson)!!
                @Suppress("UNCHECKED_CAST")
                val events = root["events"] as List<Map<String, Any?>>
                val results = events.mapIndexed { idx, ev ->
                    SyncPushResultItem(
                        eventId = ev["eventId"] as String,
                        entityType = SyncEntityType.fromWire(ev["entityType"] as String)!!,
                        syncId = ev["syncId"] as String,
                        status = "applied",
                        serverSeq = (idx + 1).toLong(),
                        revision = 1L,
                        serverEntityJson = null,
                    )
                }
                return SyncPushResponse(results.size.toLong(), results)
            }

            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse =
                SyncPullResponse(sinceSeq, sinceSeq, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val result = coord.syncNow()
        assertTrue(result is SyncRunResult.Synced)
        assertTrue("Expected >= 2 split push batches, got ${pushPayloadBytes.size}", pushPayloadBytes.size >= 2)
        assertTrue(
            "Every push request must stay well below 512 KiB, max was ${pushPayloadBytes.maxOrNull()}",
            pushPayloadBytes.all { it <= 300_000 },
        )
        assertTrue(store.outbox.isEmpty())
    }
}
