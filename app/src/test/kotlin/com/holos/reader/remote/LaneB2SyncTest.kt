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
        val posRevsBySyncId = HashMap<String, Long>()
        val deletedRevs = HashMap<Pair<SyncEntityType, String>, Long>()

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
        override fun markOutboxSubmitted(eventId: String, baseRevision: Long?) {
            outbox[eventId]?.let {
                outbox[eventId] = it.copy(
                    submitted = true,
                    baseRevision = baseRevision ?: it.baseRevision,
                )
            }
        }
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
        override fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long = posRevsBySyncId[syncId] ?: 0L
        override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) { posRevs[bookId] = revision }
        override fun updatePositionRevisionForSyncId(bookId: String, syncId: String, revision: Long, locatorJson: String?) {
            posRevs[bookId] = revision
            posRevsBySyncId[syncId] = revision
        }
        override fun recordDeletedEntityRevision(entityType: SyncEntityType, syncId: String, revision: Long) {
            val key = entityType to syncId
            deletedRevs[key] = maxOf(deletedRevs[key] ?: 0L, revision)
        }
        override fun getDeletedEntityRevision(entityType: SyncEntityType, syncId: String): Long =
            deletedRevs[entityType to syncId] ?: 0L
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
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                val anchor = SyncRemoteEvent(
                    100L, "ev-a-100", "dev-other", "Other", SyncEntityType.BOOKMARK, "bm-from-a",
                    book.contentSha256, book.editionGroupId, SyncOp.UPSERT, 1L, 100L, 100L, "{}",
                )
                return SyncPullResponse(sinceSeq, 100L, false, if (sinceSeq < 100L) listOf(anchor) else emptyList())
            }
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

    @Test
    fun r408_positionRevisionBoundToWireSyncIdAvoidsFalseUpgradeConflict() {
        val store = ScopedMemoryStore()
        val asciiBook = SyncBookRef("b-ascii", "1".repeat(64), "The Time Machine", "H. G. Wells", 2, 5)
        val ukBook = SyncBookRef("b-uk", "2".repeat(64), "Тіні забутих предків", "Михайло Коцюбинський", 1, 3)
        store.books[asciiBook.bookId] = asciiBook
        store.books[ukBook.bookId] = ukBook
        // Simulate pre-PR#406 acknowledged positive revisions stored on the book row (under old pos:work:... IDs)
        store.posRevs[asciiBook.bookId] = 4L
        store.posRevs[ukBook.bookId] = 2L

        // Server has no prior record under the new pos:sha256:... keys (revision 0)
        val serverRevBySyncId = HashMap<String, Long>()
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val parsed = SyncWireCodec.parseJsonObject(bodyJson)!!
                val events = parsed["events"] as List<*>
                val results = events.map { raw ->
                    val m = raw as Map<*, *>
                    val evId = m["eventId"] as String
                    val syncId = m["syncId"] as String
                    val baseRev = (m["baseRevision"] as Number).toLong()
                    val cur = serverRevBySyncId[syncId] ?: 0L
                    if (baseRev != cur) {
                        SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "conflict", 0L, cur, null)
                    } else {
                        val next = cur + 1L
                        serverRevBySyncId[syncId] = next
                        SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "applied", next, next, null)
                    }
                }
                return SyncPushResponse(results.size.toLong(), results)
            }
            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(sinceSeq, sinceSeq, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val evAscii = coord.queuePositionUpdate(asciiBook, 3, 1)
        val evUk = coord.queuePositionUpdate(ukBook, 2, 0)
        // New wire syncIds must start cleanly at baseRevision 0 instead of reusing legacy book-row revisions
        assertEquals(0L, evAscii.baseRevision)
        assertEquals(0L, evUk.baseRevision)

        val summary1 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(2, summary1.applied)
        assertEquals(0, summary1.conflicts)

        // Subsequent update for the same new syncId must carry baseRevision = 1
        val evAscii2 = coord.queuePositionUpdate(asciiBook, 4, 0)
        assertEquals(1L, evAscii2.baseRevision)
        val summary2 = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, summary2.applied)
        assertEquals(0, summary2.conflicts)
    }

    @Test
    fun r409_acknowledgedNoteDeletionSurvivesReplayedOlderEdit() {
        val store = ScopedMemoryStore()
        val book = SyncBookRef("b-1", "3".repeat(64), "Book", "Author", 0, 0)
        store.books[book.bookId] = book
        val syncId = "ann-del-1"

        // Device A pushes DELETE against server revision 2 -> Server acknowledges tombstone at revision 3.
        // Then Device A pulls from checkpoint 1, replaying Device B's older rev 2 UPSERT and A's own rev 3 DELETE.
        val bOldUpsertPayload = SyncWireCodec.encodeAnnotationPayload(
            kind = AnnotationKind.NOTE.code,
            colorHex = "#FDE047",
            noteText = "Old edit from B at rev 2",
            quote = "Some quote",
            spineIndex = 0,
            blockIndex = 1,
            startOffset = 0,
            endOffset = 10,
            locatorJson = null,
        )
        val bNewerUpsertPayload = SyncWireCodec.encodeAnnotationPayload(
            kind = AnnotationKind.NOTE.code,
            colorHex = "#FDE047",
            noteText = "Genuinely newer edit at rev 4",
            quote = "Some quote",
            spineIndex = 0,
            blockIndex = 1,
            startOffset = 0,
            endOffset = 10,
            locatorJson = null,
        )
        var pullPhase = 1
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val parsed = SyncWireCodec.parseJsonObject(bodyJson)!!
                val events = parsed["events"] as List<*>
                val results = events.map { raw ->
                    val m = raw as Map<*, *>
                    SyncPushResultItem(m["eventId"] as String, SyncEntityType.ANNOTATION, syncId, "applied", 3L, 3L, null)
                }
                return SyncPushResponse(3L, results)
            }
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = when (pullPhase) {
                1 -> SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 3L,
                    hasMore = false,
                    events = listOf(
                        SyncRemoteEvent(2L, "ev-b-2", "dev-b", "B", SyncEntityType.ANNOTATION, syncId,
                            book.contentSha256!!, book.editionGroupId, SyncOp.UPSERT, 2L, 200L, 200L, bOldUpsertPayload),
                        SyncRemoteEvent(3L, "ev-a-3", "dev-a", "A", SyncEntityType.ANNOTATION, syncId,
                            book.contentSha256!!, book.editionGroupId, SyncOp.DELETE, 3L, 300L, 300L, "{}"),
                    ),
                )
                else -> SyncPullResponse(
                    since = sinceSeq,
                    latestSeq = 4L,
                    hasMore = false,
                    events = listOf(
                        SyncRemoteEvent(4L, "ev-b-4", "dev-b", "B", SyncEntityType.ANNOTATION, syncId,
                            book.contentSha256!!, book.editionGroupId, SyncOp.UPSERT, 4L, 400L, 400L, bNewerUpsertPayload),
                    ),
                )
            }
        }

        store.setLastServerSeq("default", 1L)
        store.enqueueOutbox(
            SyncOutboxEvent(
                eventId = "ev-a-3",
                entityType = SyncEntityType.ANNOTATION,
                syncId = syncId,
                bookId = book.bookId,
                bookSha256 = book.contentSha256,
                editionGroupId = book.editionGroupId,
                baseRevision = 2L,
                op = SyncOp.DELETE,
                payloadJson = "{}",
                clientUpdatedAtMs = 300L,
                destinationScope = "default",
            ),
        )

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val summary = coord.syncNow() as SyncRunResult.Synced
        assertEquals(1, summary.applied)
        // Replayed rev 2 UPSERT from B must NOT resurrect the note deleted at rev 3!
        assertEquals(null, store.annotations[syncId])
        assertEquals(3L, store.getDeletedEntityRevision(SyncEntityType.ANNOTATION, syncId))
        assertEquals(3L, store.getLastServerSeq("default"))

        // Genuinely newer rev 4 UPSERT must still be processed cleanly
        pullPhase = 2
        coord.syncNow()
        assertEquals("Genuinely newer edit at rev 4", store.annotations[syncId]?.noteText)
    }

    @Test
    fun r414_preservesSubmittedPositionEventAcrossLostResponseAndNewerCheckpoint() {
        val store = ScopedMemoryStore()
        val book = SyncBookRef("b-414", "4".repeat(64), "Novel", "Author", 1, 5)
        store.books[book.bookId] = book

        // Simulated server that tracks eventId deduplication & entity revision
        val committedByEventId = HashMap<String, Long>()
        val serverRevBySyncId = HashMap<String, Long>()
        var dropFirstResponseAfterCommit = true
        val pushedEvents = mutableListOf<Pair<String, Long>>() // (eventId, baseRevision)

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val parsed = SyncWireCodec.parseJsonObject(bodyJson)!!
                val events = parsed["events"] as List<*>
                val results = events.map { raw ->
                    val m = raw as Map<*, *>
                    val evId = m["eventId"] as String
                    val syncId = m["syncId"] as String
                    val baseRev = (m["baseRevision"] as Number).toLong()
                    pushedEvents.add(evId to baseRev)
                    val prevRev = committedByEventId[evId]
                    if (prevRev != null) {
                        SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "duplicate", prevRev, prevRev, null)
                    } else {
                        val cur = serverRevBySyncId[syncId] ?: 0L
                        if (baseRev != cur) {
                            SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "conflict", cur, cur, null)
                        } else {
                            val next = cur + 1L
                            serverRevBySyncId[syncId] = next
                            committedByEventId[evId] = next
                            SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "applied", next, next, null)
                        }
                    }
                }
                if (dropFirstResponseAfterCommit) {
                    dropFirstResponseAfterCommit = false
                    throw java.io.IOException("Simulated lost HTTP response after server commit")
                }
                return SyncPushResponse(results.maxOf { it.revision }, results)
            }
            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(sinceSeq, sinceSeq, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val ev1 = coord.queuePositionUpdate(book, 1, 5, eventId = "ev-pos-1")
        assertEquals(0L, ev1.baseRevision)

        // First sync: server commits rev 1, then response is lost
        val firstRun = coord.syncNow()
        assertTrue(firstRun is SyncRunResult.Offline)
        assertTrue(store.outbox["ev-pos-1"]?.submitted == true)

        // User keeps reading to ch 4, blk 7 before next sync: must NOT delete submitted ev-pos-1!
        coord.queuePositionUpdate(book, 4, 7, eventId = "ev-pos-2")
        assertTrue(store.outbox.containsKey("ev-pos-1"))
        assertTrue(store.outbox.containsKey("ev-pos-2"))

        // Second sync recovers ev-pos-1 as duplicate(rev=1), then pushes ev-pos-2 with refreshed baseRevision=1 -> rev 2!
        val secondRun = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, secondRun.conflicts)
        assertEquals(1, secondRun.duplicates)
        assertEquals(1, secondRun.applied)
        assertTrue(store.outbox.isEmpty())
        assertEquals(2L, serverRevBySyncId[ev1.syncId])
        assertEquals(listOf("ev-pos-1" to 0L, "ev-pos-1" to 0L, "ev-pos-2" to 1L), pushedEvents)
    }

    @Test
    fun r419_separatesMultiOwnerAccountsOnSameServerOrigin() {
        val origin = "https://shared.example.test"
        val capA = ReaderSyncCapability(1, "/v1/sync", "multi-owner-v1", 64, 262144, ownerId = "owner-alice")
        val capB = ReaderSyncCapability(1, "/v1/sync", "multi-owner-v1", 64, 262144, ownerId = "owner-bob")
        // Encode/decode round-trip preserves ownerId
        assertEquals(capA, ReaderSyncCapability.decode(capA.encode()))
        assertEquals(capB, ReaderSyncCapability.decode(capB.encode()))

        val scopeA = ReaderSyncCoordinator.computeLogScope(origin, capA.ownerScope, capA.ownerId)
        val scopeB = ReaderSyncCoordinator.computeLogScope(origin, capB.ownerScope, capB.ownerId)
        val scopeLegacyNoOwner = ReaderSyncCoordinator.computeLogScope(origin, "multi-owner-v1", null)
        assertTrue(scopeA != scopeB)
        assertTrue(scopeA != scopeLegacyNoOwner)
        assertTrue(scopeB != scopeLegacyNoOwner)

        val store = ScopedMemoryStore()
        store.setLastServerSeq(scopeA, 5L)
        // Switching to account B on the same origin starts at seq 0, never reusing A's seq 5!
        assertEquals(0L, store.getLastServerSeq(scopeB))
        assertEquals(5L, store.getLastServerSeq(scopeA))
    }

    @Test
    fun r429_persistsRebasedPositionBaseRevisionBeforeFirstSubmitSoRetrySucceeds() {
        val store = ScopedMemoryStore()
        val book = SyncBookRef("b-429", "9".repeat(64), "Novel 429", "Author", 1, 0)
        store.books[book.bookId] = book

        val committedByEventId = HashMap<String, Long>()
        val serverRevBySyncId = HashMap<String, Long>()
        val attempts = mutableListOf<Pair<String, Long>>()
        var failEventAOnceAfterCommit = true
        var failEventBOnceBeforeCommit = true

        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse {
                val parsed = SyncWireCodec.parseJsonObject(bodyJson)!!
                val events = parsed["events"] as List<*>
                val results = events.map { raw ->
                    val m = raw as Map<*, *>
                    val evId = m["eventId"] as String
                    val syncId = m["syncId"] as String
                    val baseRev = (m["baseRevision"] as Number).toLong()
                    attempts.add(evId to baseRev)
                    if (evId == "ev-b" && failEventBOnceBeforeCommit) {
                        failEventBOnceBeforeCommit = false
                        throw java.io.IOException("Interrupted before server committed B")
                    }
                    val prev = committedByEventId[evId]
                    if (prev != null) {
                        SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "duplicate", prev, prev, null)
                    } else {
                        val cur = serverRevBySyncId[syncId] ?: 0L
                        if (baseRev != cur) {
                            SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "conflict", cur, cur, null)
                        } else {
                            val next = cur + 1L
                            serverRevBySyncId[syncId] = next
                            committedByEventId[evId] = next
                            SyncPushResultItem(evId, SyncEntityType.POSITION, syncId, "applied", next, next, null)
                        }
                    }
                }
                if (failEventAOnceAfterCommit) {
                    failEventAOnceAfterCommit = false
                    throw java.io.IOException("Lost response after server committed A")
                }
                return SyncPushResponse(results.maxOf { it.revision }, results)
            }
            override fun pullEvents(sinceSeq: Long, limit: Int) = SyncPullResponse(sinceSeq, sinceSeq, false, emptyList())
        }

        val coord = ReaderSyncCoordinator("dev-a", "A", store) { transport }
        val evA = coord.queuePositionUpdate(book, 1, 2, eventId = "ev-a")
        // 1. A commits on server at rev 1, response lost
        assertTrue(coord.syncNow() is SyncRunResult.Offline)
        // 2. User advances to B while A is unacknowledged (B initially queued with baseRevision=0)
        coord.queuePositionUpdate(book, 3, 4, eventId = "ev-b")
        // 3. Next sync recovers A (duplicate rev 1), rebases B to baseRevision=1, persists it, then B's first send fails before commit!
        assertTrue(coord.syncNow() is SyncRunResult.Offline)
        assertEquals(1L, store.outbox["ev-b"]?.baseRevision)
        assertEquals(true, store.outbox["ev-b"]?.submitted)

        // 4. Retry (simulating restart reloading from durable outbox) replays B with persisted baseRevision=1 -> applied at rev 2!
        val finalRes = coord.syncNow() as SyncRunResult.Synced
        assertEquals(0, finalRes.conflicts)
        assertEquals(1, finalRes.applied)
        assertEquals(2L, serverRevBySyncId[evA.syncId])
        assertEquals(listOf("ev-a" to 0L, "ev-a" to 0L, "ev-b" to 1L, "ev-b" to 1L), attempts)
    }
}
