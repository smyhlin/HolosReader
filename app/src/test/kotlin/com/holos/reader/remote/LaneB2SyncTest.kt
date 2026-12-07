package com.holos.reader.remote

import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneB2SyncTest {

    private class ScopedMemoryStore : SyncBookStore {
        val books = LinkedHashMap<String, SyncBookRef>()
        val spines = HashMap<String, List<SpineItem>>()
        val chapters = HashMap<Pair<String, Int>, List<ReaderBlock>>()
        val seqByScope = HashMap<String, Long>()
        val outbox = LinkedHashMap<String, SyncOutboxEvent>()
        val deferred = ArrayList<Pair<String, SyncRemoteEvent>>()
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

        override fun loadSpine(bookId: String): List<SpineItem> = spines[bookId].orEmpty()
        override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> = chapters[bookId to spineIndex].orEmpty()
        override fun getLastServerSeq(): Long = seqByScope["default"] ?: 0L
        override fun setLastServerSeq(seq: Long) { seqByScope["default"] = seq }
        override fun getLastServerSeq(logScope: String): Long = seqByScope[logScope] ?: 0L
        override fun setLastServerSeq(logScope: String, seq: Long) { seqByScope[logScope] = seq }
        override fun enqueueOutbox(event: SyncOutboxEvent) { outbox[event.eventId] = event }
        override fun listOutbox(limit: Int): List<SyncOutboxEvent> = outbox.values.take(limit)
        override fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
            outbox.values.filter { it.destinationScope == destinationScope }.take(limit)
        override fun removeOutbox(eventId: String) { outbox.remove(eventId) }
        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean =
            outbox.values.any { it.entityType == entityType && it.syncId == syncId }
        override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String): Boolean =
            outbox.values.any { it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope }

        override fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) {
            if (deferred.none { it.first == logScope && it.second.serverSeq == event.serverSeq && it.second.eventId == event.eventId }) {
                deferred.add(logScope to event)
            }
        }

        override fun listDeferredEventsForBook(logScope: String, bookSha256: String?, editionGroupId: String): List<SyncRemoteEvent> =
            deferred.filter { (scope, ev) ->
                scope == logScope && (
                    (!bookSha256.isNullOrBlank() && ev.bookSha256.equals(bookSha256, ignoreCase = true)) ||
                        ev.editionGroupId == editionGroupId
                    )
            }.map { it.second }.sortedBy { it.serverSeq }

        override fun removeDeferredEvent(logScope: String, serverSeq: Long, eventId: String) {
            deferred.removeAll { it.first == logScope && it.second.serverSeq == serverSeq && it.second.eventId == eventId }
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
    fun r337_deferredEventsForLateImportedBookReplayInOrderIncludingTombstones() {
        val store = ScopedMemoryStore()
        val installed = SyncBookRef("b-installed", "1".repeat(64), "Installed", "Auth", 0, 0)
        val lateBook = SyncBookRef("b-late", "2".repeat(64), "Late Book", "Auth", 0, 0)
        store.books[installed.bookId] = installed

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse = SyncPushResponse(0L, emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                if (sinceSeq >= 4L) return SyncPullResponse(sinceSeq, 4L, false, emptyList())
                return SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 4L,
                    hasMore = false,
                    events = listOf(
                        SyncRemoteEvent(1L, "e1", "dev-other", "Other", SyncEntityType.ANNOTATION, "ann-keep",
                            lateBook.contentSha256, lateBook.editionGroupId, SyncOp.UPSERT, 1L, 100L, 100L,
                            """{"kind":"note","noteText":"Keep me","quote":"q1","spineIndex":0,"blockIndex":1}"""),
                        SyncRemoteEvent(2L, "e2", "dev-other", "Other", SyncEntityType.ANNOTATION, "ann-del",
                            lateBook.contentSha256, lateBook.editionGroupId, SyncOp.UPSERT, 1L, 200L, 200L,
                            """{"kind":"note","noteText":"To delete","quote":"q2","spineIndex":0,"blockIndex":2}"""),
                        SyncRemoteEvent(3L, "e3", "dev-other", "Other", SyncEntityType.ANNOTATION, "ann-del",
                            lateBook.contentSha256, lateBook.editionGroupId, SyncOp.DELETE, 2L, 300L, 300L, "{}"),
                        SyncRemoteEvent(4L, "e4", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-inst",
                            installed.contentSha256, installed.editionGroupId, SyncOp.UPSERT, 1L, 400L, 400L,
                            """{"chapterIndex":1,"blockIndex":2,"excerpt":"Ready"}"""),
                    ),
                )
            }
        }

        val coord = ReaderSyncCoordinator("dev-b", "B", store, { "scope-a" }) { transport }
        val res = coord.syncNow()
        assertTrue(res is SyncRunResult.Synced)
        // Installed book applied immediately; lateBook events durably deferred; cursor advanced cleanly to 4.
        assertEquals("Ready", store.bookmarks["bm-inst"]?.third)
        assertEquals(4L, store.getLastServerSeq("scope-a"))
        assertEquals(3, store.deferred.size)

        // Now import lateBook and reconcile deferred events: ann-keep appears, ann-del stays deleted!
        store.books[lateBook.bookId] = lateBook
        val replayed = coord.reconcileDeferredEventsForBook(lateBook)
        assertEquals(3, replayed)
        assertEquals("Keep me", store.annotations["ann-keep"]?.noteText)
        assertNull(store.annotations["ann-del"])
        assertTrue(store.deferred.isEmpty())
    }

    @Test
    fun r343_and_r357_separateCheckpointsAndOutboxIsolationAcrossServers() {
        val store = ScopedMemoryStore()
        val book = SyncBookRef("b1", "3".repeat(64), "Book", "Auth", 0, 0)
        store.books[book.bookId] = book

        var activeScope = ReaderSyncCoordinator.computeLogScope("https://server-a.example", "owner-1")
        val scopeA = activeScope
        val scopeB = ReaderSyncCoordinator.computeLogScope("https://server-b.example", "owner-1")

        val pushedToA = ArrayList<String>()
        val pushedToB = ArrayList<String>()
        val pullSinceB = ArrayList<Long>()

        val transportA = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                pushedToA.add(bodyJson)
                @Suppress("UNCHECKED_CAST")
                val evs = (SyncWireCodec.parseJsonObject(bodyJson)!!["events"] as List<Map<String, Any?>>)
                return SyncPushResponse(100L, evs.map {
                    SyncPushResultItem(it["eventId"] as String, SyncEntityType.POSITION, it["syncId"] as String, "applied", 100L, 1L, null)
                })
            }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse =
                SyncPullResponse(sinceSeq, 100L, false, emptyList())
        }
        val transportB = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                pushedToB.add(bodyJson)
                return SyncPushResponse(2L, emptyList())
            }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                pullSinceB.add(sinceSeq)
                val evs = if (sinceSeq == 0L) listOf(
                    SyncRemoteEvent(2L, "ev-b-2", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-from-b",
                        book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 500L, 500L,
                        """{"chapterIndex":0,"blockIndex":4,"excerpt":"From B"}"""),
                ) else emptyList()
                return SyncPullResponse(sinceSeq, 2L, false, evs)
            }
        }

        var activeTransport: SyncTransport = transportA
        val coord = ReaderSyncCoordinator("dev-1", "D1", store, { activeScope }) { activeTransport }

        // 1. Sync on A to reach checkpoint 100, then queue an offline edit bound to A.
        coord.syncNow()
        assertEquals(100L, store.getLastServerSeq(scopeA))
        coord.queuePositionUpdate(book, 2, 7, eventId = "ev-only-for-a")

        // 2. Switch to Server B: B must pull from since=0 (NOT 100!) and receive ZERO outbox events from A!
        activeScope = scopeB
        activeTransport = transportB
        coord.syncNow()
        assertEquals(listOf(0L), pullSinceB)
        assertTrue("Server B must receive zero events queued for Server A", pushedToB.isEmpty())
        assertEquals("From B", store.bookmarks["bm-from-b"]?.third)
        assertEquals(2L, store.getLastServerSeq(scopeB))
        assertEquals(100L, store.getLastServerSeq(scopeA))

        // 3. Switch back to Server A: A receives its queued event exactly once with original eventId!
        activeScope = scopeA
        activeTransport = transportA
        coord.syncNow()
        assertEquals(1, pushedToA.size)
        assertTrue(pushedToA.single().contains("ev-only-for-a"))
    }

    @Test
    fun r360_unresolvedCrossEditionLocatorLeavesAnnotationUnplacedWithOriginalLocator() {
        val store = ScopedMemoryStore()
        // Edition A has 2 occurrences of shared.xhtml; Edition B dropped the 2nd occurrence.
        val spineA = listOf(
            SpineItem(0, "s0", "cover.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "shared.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s2", "shared.xhtml", "application/xhtml+xml"),
        )
        val blocksA = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Repeated passage text in edition A."))
        val locOnSecondOcc = PublicationLocatorResolver.capture(
            publicationId = "book-a",
            contentSha256 = "a".repeat(64),
            spine = spineA,
            spineIndex = 2,
            blocks = blocksA,
            blockIndex = 0,
            startOffset = 0,
            endOffset = 16,
        )

        val bookB = SyncBookRef("book-b", "b".repeat(64), "Shared Work", "Auth", 0, 0)
        store.books[bookB.bookId] = bookB
        store.spines[bookB.bookId] = listOf(
            SpineItem(0, "s0", "cover.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "shared.xhtml", "application/xhtml+xml"),
        )
        store.chapters[bookB.bookId to 1] = blocksA

        val annPayload = SyncWireCodec.encodeAnnotationPayload(
            kind = AnnotationKind.NOTE.code,
            colorHex = "#FDE047",
            noteText = "Note on 2nd occurrence",
            quote = "Repeated passage",
            spineIndex = 2,
            blockIndex = 0,
            startOffset = 0,
            endOffset = 16,
            locatorJson = locOnSecondOcc.toJson(),
        )
        val posPayload = SyncWireCodec.encodePositionPayload(2, 0, locOnSecondOcc.toJson())

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse = SyncPushResponse(0L, emptyList())
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = SyncPullResponse(
                since = sinceSeq,
                latestSeq = 2L,
                hasMore = false,
                events = listOf(
                    SyncRemoteEvent(1L, "ev-ann-x", "dev-a", "A", SyncEntityType.ANNOTATION, "ann-x",
                        "a".repeat(64), bookB.editionGroupId, SyncOp.UPSERT, 1L, 100L, 100L, annPayload),
                    SyncRemoteEvent(2L, "ev-pos-x", "dev-a", "A", SyncEntityType.POSITION, SyncWireCodec.positionSyncId(bookB.editionGroupId),
                        "a".repeat(64), bookB.editionGroupId, SyncOp.UPSERT, 1L, 101L, 101L, posPayload),
                ),
            )
        }

        val coord = ReaderSyncCoordinator("dev-b", "B", store) { transport }
        coord.syncNow()

        val savedAnn = store.annotations["ann-x"]
        assertNotNull(savedAnn)
        // Must remain unplaced (-1, -1) with original edition A locatorJson intact!
        assertEquals(-1, savedAnn!!.spineIndex)
        assertEquals(-1, savedAnn.blockIndex)
        assertEquals(locOnSecondOcc.toJson(), savedAnn.locatorJson)
        // Reading position must NOT have jumped to an unverified target!
        assertEquals(0 to 0, store.getBookProgress(bookB.bookId))
    }
}
