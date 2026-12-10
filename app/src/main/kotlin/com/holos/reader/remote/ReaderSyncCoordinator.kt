package com.holos.reader.remote

import android.content.Context
import android.os.Build
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.LocatorResolution
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import com.holos.reader.epub.SyncLocalStore
import java.io.IOException
import java.util.UUID

data class SyncBookRef(
    val bookId: String,
    val contentSha256: String?,
    val title: String,
    val author: String,
    val lastChapter: Int,
    val lastBlock: Int,
) {
    val editionGroupId: String get() = SyncWireCodec.editionGroupId(title, author)
}

interface SyncTransport {
    fun pushEvents(bodyJson: String): SyncPushResponse
    fun pullEvents(sinceSeq: Long, limit: Int = 100): SyncPullResponse
}

interface SyncBookStore {
    fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef?
    fun loadSpine(bookId: String): List<SpineItem>
    fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock>

    fun getLastServerSeq(): Long
    fun setLastServerSeq(seq: Long)
    fun getLastServerSeq(logScope: String): Long = getLastServerSeq()
    fun setLastServerSeq(logScope: String, seq: Long) = setLastServerSeq(seq)

    fun enqueueOutbox(event: SyncOutboxEvent)
    fun listOutbox(limit: Int = 64): List<SyncOutboxEvent>
    fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
        listOutbox(limit).filter { it.destinationScope == destinationScope }
    fun removeOutbox(eventId: String)
    fun markOutboxSubmitted(eventId: String, baseRevision: Long? = null) = Unit
    fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean
    fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String): Boolean =
        hasPendingOutboxFor(entityType, syncId)

    fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) = Unit
    fun listDeferredEventsForBook(logScope: String, bookSha256: String?, editionGroupId: String): List<SyncRemoteEvent> = emptyList()
    fun removeDeferredEvent(logScope: String, serverSeq: Long, eventId: String) = Unit

    fun recordConflict(conflict: SyncConflictRecord): Long
    fun listUnresolvedConflicts(): List<SyncConflictRecord>
    fun markConflictResolved(conflictId: Long)
    fun isConflictUnresolved(conflictId: Long): Boolean = listUnresolvedConflicts().any { it.id == conflictId }

    fun getBookProgress(bookId: String): Pair<Int, Int>
    fun getBookPositionRevision(bookId: String): Long
    fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long = getBookPositionRevision(bookId)
    fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?)
    fun updatePositionRevisionForSyncId(bookId: String, syncId: String, revision: Long, locatorJson: String?) =
        updatePositionRevision(bookId, revision, locatorJson)
    fun recordDeletedEntityRevision(entityType: SyncEntityType, syncId: String, revision: Long) = Unit
    fun getDeletedEntityRevision(entityType: SyncEntityType, syncId: String): Long = 0L
    fun applyRemotePosition(
        bookId: String,
        spineIndex: Int,
        blockIndex: Int,
        revision: Long,
        locatorJson: String?,
        updatedAtMs: Long,
    )

    fun ensureBookmarkSyncId(bookmarkId: Long): Pair<String, Long>
    fun getBookmarkRevision(syncId: String): Long = 0L
    fun updateBookmarkRevision(syncId: String, revision: Long)
    fun upsertSyncedBookmark(
        syncId: String,
        bookId: String,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locatorJson: String?,
        revision: Long,
        createdAtMs: Long,
    )
    fun deleteSyncedBookmark(syncId: String)

    fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long>
    fun getAnnotationRevision(syncId: String): Long = 0L
    fun updateAnnotationRevision(syncId: String, revision: Long)
    fun upsertSyncedAnnotation(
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
    )
    fun deleteSyncedAnnotation(syncId: String)
    fun setAnnotationOversizedBytes(syncId: String, payloadBytes: Int?) = Unit
    fun getAnnotationOversizedBytes(syncId: String): Int? = null
    fun getAnnotationBySyncId(syncId: String): BookAnnotation? = null
}

internal class ReaderApiSyncTransport(
    private val api: ReaderApiV1,
    private val maySync: () -> Boolean,
) : SyncTransport {
    override fun pushEvents(bodyJson: String): SyncPushResponse =
        api.pushSyncEvents(bodyJson, maySync = maySync)

    override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse =
        api.pullSyncEvents(sinceSeq, limit, maySync = maySync)
}

data class SyncTransportBinding(
    val scope: String,
    val transport: SyncTransport,
)

class SqliteSyncBookStore(private val bookDb: BookDatabase) : SyncBookStore {

    override fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef? {
        val books = bookDb.listBooks()
        if (!bookSha256.isNullOrBlank()) {
            books.firstOrNull { it.contentSha256.equals(bookSha256, ignoreCase = true) }?.let { b ->
                return SyncBookRef(b.id, b.contentSha256, b.title, b.author, b.lastChapterIndex, b.lastBlockIndex)
            }
        }
        return books.firstOrNull { SyncWireCodec.editionGroupId(it.title, it.author) == editionGroupId }?.let { b ->
            SyncBookRef(b.id, b.contentSha256, b.title, b.author, b.lastChapterIndex, b.lastBlockIndex)
        }
    }

    override fun loadSpine(bookId: String): List<SpineItem> =
        bookDb.getAllSpineHrefs(bookId).mapIndexed { idx, href ->
            SpineItem(index = idx, id = "sp$idx", href = href, mediaType = "application/xhtml+xml")
        }

    override fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock> {
        val book = bookDb.getBook(bookId) ?: return emptyList()
        val file = bookDb.getBookFile(book)
        if (!file.exists()) return emptyList()
        val href = bookDb.getAllSpineHrefs(bookId).getOrNull(spineIndex) ?: return emptyList()
        return runCatching {
            java.util.zip.ZipFile(file).use { zip ->
                EpubStreamingParser.parseChapterBlocks(
                    zip,
                    SpineItem(index = spineIndex, id = "sp$spineIndex", href = href, mediaType = "application/xhtml+xml"),
                )
            }
        }.getOrDefault(emptyList())
    }

    override fun getLastServerSeq(): Long = SyncLocalStore.getLastServerSeq(bookDb.readableDatabase)
    override fun setLastServerSeq(seq: Long) = SyncLocalStore.setLastServerSeq(bookDb.writableDatabase, seq)
    override fun getLastServerSeq(logScope: String): Long =
        SyncLocalStore.getLastServerSeq(bookDb.readableDatabase, logScope)
    override fun setLastServerSeq(logScope: String, seq: Long) =
        SyncLocalStore.setLastServerSeq(bookDb.writableDatabase, seq, logScope)

    override fun enqueueOutbox(event: SyncOutboxEvent) = SyncLocalStore.enqueueOutbox(bookDb.writableDatabase, event)
    override fun listOutbox(limit: Int): List<SyncOutboxEvent> = SyncLocalStore.listOutbox(bookDb.readableDatabase, limit)
    override fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
        SyncLocalStore.listOutbox(bookDb.readableDatabase, limit, destinationScope)
        override fun removeOutbox(eventId: String) =
        SyncLocalStore.removeOutbox(bookDb.writableDatabase, eventId)

    override fun markOutboxSubmitted(eventId: String, baseRevision: Long?) =
        SyncLocalStore.markOutboxSubmitted(bookDb.writableDatabase, eventId, baseRevision)
    override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean =
        SyncLocalStore.hasPendingOutboxFor(bookDb.readableDatabase, entityType, syncId)
    override fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String): Boolean =
        SyncLocalStore.hasPendingOutboxFor(bookDb.readableDatabase, entityType, syncId, destinationScope)

    override fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) =
        SyncLocalStore.saveDeferredEvent(bookDb.writableDatabase, logScope, event)
    override fun listDeferredEventsForBook(logScope: String, bookSha256: String?, editionGroupId: String): List<SyncRemoteEvent> =
        SyncLocalStore.listDeferredEventsForBook(bookDb.readableDatabase, logScope, bookSha256, editionGroupId)
    override fun removeDeferredEvent(logScope: String, serverSeq: Long, eventId: String) =
        SyncLocalStore.removeDeferredEvent(bookDb.writableDatabase, logScope, serverSeq, eventId)

    override fun recordConflict(conflict: SyncConflictRecord): Long =
        SyncLocalStore.recordConflict(bookDb.writableDatabase, conflict)
    override fun listUnresolvedConflicts(): List<SyncConflictRecord> =
        SyncLocalStore.listUnresolvedConflicts(bookDb.readableDatabase)
    override fun markConflictResolved(conflictId: Long) =
        SyncLocalStore.markConflictResolved(bookDb.writableDatabase, conflictId)

    override fun isConflictUnresolved(conflictId: Long): Boolean =
        SyncLocalStore.isConflictUnresolved(bookDb.readableDatabase, conflictId)

    override fun getBookProgress(bookId: String): Pair<Int, Int> {
        val b = bookDb.getBook(bookId) ?: return 0 to 0
        return b.lastChapterIndex to b.lastBlockIndex
    }

    override fun getBookPositionRevision(bookId: String): Long =
        SyncLocalStore.getBookPositionSyncRevision(bookDb.readableDatabase, bookId)

    override fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long =
        SyncLocalStore.getPositionRevisionForSyncId(bookDb.readableDatabase, syncId)

    override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) =
        SyncLocalStore.updateBookPositionSyncRevision(bookDb.writableDatabase, bookId, revision, locatorJson)

    override fun updatePositionRevisionForSyncId(
        bookId: String,
        syncId: String,
        revision: Long,
        locatorJson: String?,
    ) = SyncLocalStore.updatePositionRevisionForSyncId(bookDb.writableDatabase, bookId, syncId, revision, locatorJson)

    override fun recordDeletedEntityRevision(entityType: SyncEntityType, syncId: String, revision: Long) =
        SyncLocalStore.recordDeletedEntityRevision(bookDb.writableDatabase, entityType, syncId, revision)

    override fun getDeletedEntityRevision(entityType: SyncEntityType, syncId: String): Long =
        SyncLocalStore.getDeletedEntityRevision(bookDb.readableDatabase, entityType, syncId)

    override fun applyRemotePosition(
        bookId: String,
        spineIndex: Int,
        blockIndex: Int,
        revision: Long,
        locatorJson: String?,
        updatedAtMs: Long,
    ) = SyncLocalStore.applyBookPosition(bookDb.writableDatabase, bookId, spineIndex, blockIndex, revision, locatorJson, updatedAtMs)

    override fun ensureBookmarkSyncId(bookmarkId: Long): Pair<String, Long> =
        SyncLocalStore.ensureBookmarkSyncId(bookDb.writableDatabase, bookmarkId)

    override fun getBookmarkRevision(syncId: String): Long =
        SyncLocalStore.getBookmarkSyncRevision(bookDb.readableDatabase, syncId)

    override fun updateBookmarkRevision(syncId: String, revision: Long) =
        SyncLocalStore.updateBookmarkSyncRevision(bookDb.writableDatabase, syncId, revision)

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
        SyncLocalStore.upsertBookmarkBySyncId(
            bookDb.writableDatabase, syncId, bookId, chapterIndex, blockIndex, excerpt, locatorJson, revision, createdAtMs,
        )
    }

    override fun deleteSyncedBookmark(syncId: String) {
        SyncLocalStore.deleteBookmarkBySyncId(bookDb.writableDatabase, syncId)
    }

    override fun ensureAnnotationSyncId(annotationId: Long): Pair<String, Long> =
        SyncLocalStore.ensureAnnotationSyncId(bookDb.writableDatabase, annotationId)

    override fun getAnnotationRevision(syncId: String): Long =
        SyncLocalStore.getAnnotationSyncRevision(bookDb.readableDatabase, syncId)
    override fun updateAnnotationRevision(syncId: String, revision: Long) =
        SyncLocalStore.updateAnnotationSyncRevision(bookDb.writableDatabase, syncId, revision)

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
        SyncLocalStore.upsertAnnotationBySyncId(
            bookDb.writableDatabase, syncId, bookId, kind, colorHex, noteText, quote,
            spineIndex, blockIndex, startOffset, endOffset, locatorJson, revision, updatedAtMs,
        )
    }

    override fun deleteSyncedAnnotation(syncId: String) {
        SyncLocalStore.deleteAnnotationBySyncId(bookDb.writableDatabase, syncId)
    }
    override fun setAnnotationOversizedBytes(syncId: String, payloadBytes: Int?) {
        SyncLocalStore.setAnnotationOversizedBytes(bookDb.writableDatabase, syncId, payloadBytes)
    }
    override fun getAnnotationOversizedBytes(syncId: String): Int? =
        SyncLocalStore.getAnnotationOversizedBytes(bookDb.readableDatabase, syncId)
    override fun getAnnotationBySyncId(syncId: String): BookAnnotation? =
        SyncLocalStore.getAnnotationBySyncId(bookDb.readableDatabase, syncId)
}

/**
 * Offline-first opt-in sync coordinator (#195 / #27).
 *
 * Guarantees:
 * - When [transportProvider] returns null (sync disabled), zero outgoing requests are issued.
 * - Local writes queue durably in [SyncBookStore] and never block on network access.
 * - Reuses [PublicationLocator] + [PublicationLocatorResolver] for repeated-href and cross-edition anchors.
 * - Never uses client wall-clock auto-win on conflicts; preserves conflicts explicitly.
 */
class ReaderSyncCoordinator(
    private val deviceId: String,
    private val deviceLabel: String,
    private val store: SyncBookStore,
    private val logScopeProvider: () -> String = { "default" },
    private val transportProvider: () -> SyncTransport?,
) {
    private var bindingProvider: (() -> SyncTransportBinding?)? = null

    fun queuePositionUpdate(
        book: SyncBookRef,
        spineIndex: Int,
        blockIndex: Int,
        locator: PublicationLocator? = null,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: logScopeProvider().ifBlank { "default" }
        val group = book.editionGroupId
        val syncId = SyncWireCodec.positionSyncId(group)
        val baseRev = store.getPositionRevisionForSyncId(book.bookId, syncId)
        val payload = SyncWireCodec.encodePositionPayload(spineIndex, blockIndex, locator?.toJson())
        // R369 / R414: Coalesce only unsubmitted local position updates for the same syncId &
        // destination scope; preserve already-submitted events so lost-response retries can recover
        // their server revision via duplicate eventId before the newer checkpoint is pushed.
        val existingPending = store.listOutbox(256, scope)
            .filter { it.entityType == SyncEntityType.POSITION && it.syncId == syncId && !it.submitted }
        for (stale in existingPending) {
            store.removeOutbox(stale.eventId)
        }
        val ev = SyncOutboxEvent(
            eventId = eventId,
            entityType = SyncEntityType.POSITION,
            syncId = syncId,
            bookId = book.bookId,
            bookSha256 = book.contentSha256,
            editionGroupId = group,
            baseRevision = baseRev,
            op = SyncOp.UPSERT,
            payloadJson = payload,
            clientUpdatedAtMs = clientUpdatedAtMs,
            destinationScope = scope,
        )
        store.enqueueOutbox(ev)
        return ev
    }

    fun queueBookmarkUpsert(
        book: SyncBookRef,
        bookmarkId: Long,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locator: PublicationLocator? = null,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: logScopeProvider().ifBlank { "default" }
        val (syncId, baseRev) = store.ensureBookmarkSyncId(bookmarkId)
        val payload = SyncWireCodec.encodeBookmarkPayload(chapterIndex, blockIndex, excerpt, locator?.toJson())
        val ev = SyncOutboxEvent(
            eventId = eventId,
            entityType = SyncEntityType.BOOKMARK,
            syncId = syncId,
            bookId = book.bookId,
            bookSha256 = book.contentSha256,
            editionGroupId = book.editionGroupId,
            baseRevision = baseRev,
            op = SyncOp.UPSERT,
            payloadJson = payload,
            clientUpdatedAtMs = clientUpdatedAtMs,
            destinationScope = scope,
        )
        store.enqueueOutbox(ev)
        return ev
    }

    fun queueBookmarkDelete(
        book: SyncBookRef,
        syncId: String,
        baseRevision: Long,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: logScopeProvider().ifBlank { "default" }
        val ev = SyncOutboxEvent(
            eventId = eventId,
            entityType = SyncEntityType.BOOKMARK,
            syncId = syncId,
            bookId = book.bookId,
            bookSha256 = book.contentSha256,
            editionGroupId = book.editionGroupId,
            baseRevision = baseRevision,
            op = SyncOp.DELETE,
            payloadJson = "{}",
            clientUpdatedAtMs = clientUpdatedAtMs,
            destinationScope = scope,
        )
        store.enqueueOutbox(ev)
        return ev
    }

    fun queueAnnotationUpsert(
        book: SyncBookRef,
        annotation: BookAnnotation,
        locator: PublicationLocator? = annotation.locator(),
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: logScopeProvider().ifBlank { "default" }
        val (syncId, baseRev) = store.ensureAnnotationSyncId(annotation.id)
        val payload = SyncWireCodec.encodeAnnotationPayload(
            kind = annotation.kind.code,
            colorHex = annotation.colorHex,
            noteText = annotation.noteText,
            quote = annotation.quote,
            spineIndex = annotation.spineIndex,
            blockIndex = annotation.blockIndex,
            startOffset = annotation.startOffset,
            endOffset = annotation.endOffset,
            locatorJson = locator?.toJson() ?: annotation.locatorJson,
        )
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        if (payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES) {
            // R433: Never publish a shortened revision as if it contained the complete note.
            val stalePending = store.listOutbox(256, scope)
                .filter { it.entityType == SyncEntityType.ANNOTATION && it.syncId == syncId && !it.submitted }
            for (stale in stalePending) {
                store.removeOutbox(stale.eventId)
            }
            store.setAnnotationOversizedBytes(syncId, payloadBytes)
            throw SyncPayloadTooLargeException(payloadBytes, SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)
        }
        store.setAnnotationOversizedBytes(syncId, null)
        val ev = SyncOutboxEvent(
            eventId = eventId,
            entityType = SyncEntityType.ANNOTATION,
            syncId = syncId,
            bookId = book.bookId,
            bookSha256 = book.contentSha256,
            editionGroupId = book.editionGroupId,
            baseRevision = baseRev,
            op = SyncOp.UPSERT,
            payloadJson = payload,
            clientUpdatedAtMs = clientUpdatedAtMs,
            destinationScope = scope,
        )
        store.enqueueOutbox(ev)
        return ev
    }

    fun queueAnnotationDelete(
        book: SyncBookRef,
        syncId: String,
        baseRevision: Long,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: logScopeProvider().ifBlank { "default" }
        store.setAnnotationOversizedBytes(syncId, null)
        val ev = SyncOutboxEvent(
            eventId = eventId,
            entityType = SyncEntityType.ANNOTATION,
            syncId = syncId,
            bookId = book.bookId,
            bookSha256 = book.contentSha256,
            editionGroupId = book.editionGroupId,
            baseRevision = baseRevision,
            op = SyncOp.DELETE,
            payloadJson = "{}",
            clientUpdatedAtMs = clientUpdatedAtMs,
            destinationScope = scope,
        )
        store.enqueueOutbox(ev)
        return ev
    }

    /**
     * R337: Replay durably deferred sync events for a book imported after an earlier pull.
     */
    fun reconcileDeferredEventsForBook(book: SyncBookRef): Int {
        val activeScope = logScopeProvider().ifBlank { "default" }
        val deferred = store.listDeferredEventsForBook(activeScope, book.contentSha256, book.editionGroupId)
        var replayed = 0
        for (ev in deferred) {
            if (ev.deviceId == deviceId) {
                store.removeDeferredEvent(activeScope, ev.serverSeq, ev.eventId)
                continue
            }
            applyRemoteEvent(ev, activeScope, allowDefer = false)
            store.removeDeferredEvent(activeScope, ev.serverSeq, ev.eventId)
            replayed++
        }
        return replayed
    }

    fun syncNow(expectedScope: String? = null): SyncRunResult {
        val binding = bindingProvider?.invoke()
        val transport = if (bindingProvider != null) {
            binding?.transport ?: return SyncRunResult.Disabled
        } else {
            transportProvider() ?: return SyncRunResult.Disabled
        }
        val activeScope = binding?.scope ?: logScopeProvider().ifBlank { "default" }
        if (expectedScope != null && expectedScope != activeScope) {
            return SyncRunResult.Disabled
        }
        var pushed = 0
        var applied = 0
        var duplicates = 0
        var conflicts = 0
        var pulled = 0
        var latestSeq = store.getLastServerSeq(activeScope)

        fun currentScopeMatches(): Boolean =
            (bindingProvider?.invoke()?.scope ?: logScopeProvider().ifBlank { "default" }) == activeScope

        try {
            // R334 & R357: Pack destination-scoped push batches by BOTH count (64) AND UTF-8 byte budget (262,144).
            val maxPushRequestBytes = 262_144
            while (true) {
                if (!currentScopeMatches()) break
                val candidates = store.listOutbox(64, activeScope)
                if (candidates.isEmpty()) break
                val batch = ArrayList<SyncOutboxEvent>(candidates.size)
                val seenPositionSyncIds = HashSet<String>()
                for (rawEv in candidates) {
                    // R414: If an earlier POSITION for the same syncId is already in this batch
                    // (e.g. a submitted retry awaiting duplicate recovery), flush it first so its
                    // acknowledged revision updates before the successor checkpoint is pushed.
                    if (rawEv.entityType == SyncEntityType.POSITION && !seenPositionSyncIds.add(rawEv.syncId)) {
                        break
                    }
                    val ev = if (rawEv.entityType == SyncEntityType.POSITION && !rawEv.submitted) {
                        val latestRev = store.getPositionRevisionForSyncId(rawEv.bookId, rawEv.syncId)
                        if (latestRev > rawEv.baseRevision) rawEv.copy(baseRevision = latestRev) else rawEv
                    } else rawEv
                    val trial = batch + ev
                    val trialBytes = SyncWireCodec.encodePushBatch(deviceId, deviceLabel, trial)
                        .toByteArray(Charsets.UTF_8).size
                    if (batch.isNotEmpty() && trialBytes > maxPushRequestBytes) {
                        break
                    }
                    batch.add(ev)
                }
                val batchById = batch.associateBy { it.eventId }
                for (ev in batch) {
                    // R429: Persist both the final rebased baseRevision and submitted=true
                    // atomically before the first network attempt so retries replay unchanged.
                    if (!ev.submitted) store.markOutboxSubmitted(ev.eventId, ev.baseRevision)
                }
                val body = SyncWireCodec.encodePushBatch(deviceId, deviceLabel, batch)
                val resp = transport.pushEvents(body)
                pushed += batch.size
                if (resp.latestSeq > latestSeq) latestSeq = resp.latestSeq

                for (res in resp.results) {
                    val orig = batchById[res.eventId] ?: continue
                    when (res.status) {
                        "applied", "duplicate" -> {
                            if (res.status == "applied") applied++ else duplicates++
                            updateLocalRevisionAfterPush(orig, res.revision)
                            store.removeOutbox(orig.eventId)
                        }
                        "conflict" -> {
                            conflicts++
                            handlePushConflict(orig, res)
                            store.removeOutbox(orig.eventId)
                        }
                        else -> {
                            store.removeOutbox(orig.eventId)
                        }
                    }
                }
            }

            var cursor = store.getLastServerSeq(activeScope)
            while (true) {
                if (!currentScopeMatches()) break
                val pull = transport.pullEvents(cursor, 100)
                if (!currentScopeMatches()) break
                var pageMaxSeq = cursor
                for (ev in pull.events) {
                    if (ev.serverSeq > pageMaxSeq) pageMaxSeq = ev.serverSeq
                    if (ev.deviceId == deviceId) continue
                    pulled++
                    val conflictCreated = applyRemoteEvent(ev, activeScope, allowDefer = true)
                    if (conflictCreated) conflicts++
                }
                // R333 & R343: Advance per-source cursor ONLY through events received on this page!
                cursor = pageMaxSeq
                if (!pull.hasMore && pull.latestSeq > cursor) {
                    cursor = pull.latestSeq
                }
                if (currentScopeMatches()) {
                    store.setLastServerSeq(activeScope, cursor)
                }
                latestSeq = maxOf(latestSeq, cursor)
                if (!pull.hasMore || pull.events.isEmpty()) break
            }
        } catch (e: IOException) {
            return SyncRunResult.Offline(e.message ?: "network_error")
        }

        return SyncRunResult.Synced(pushed, applied, duplicates, conflicts, pulled, latestSeq)
    }

    @Suppress("UNCHECKED_CAST")
    fun resolveConflict(conflict: SyncConflictRecord, resolution: SyncConflictResolution, nowMs: Long = System.currentTimeMillis()) {
        if (conflict.id > 0L && !store.isConflictUnresolved(conflict.id)) return
        val targetScope = conflict.destinationScope.takeIf { it.isNotBlank() && it != "default" }
            ?: logScopeProvider().ifBlank { "default" }
        when (conflict.entityType) {
            SyncEntityType.POSITION -> {
                if (resolution == SyncConflictResolution.KEEP_REMOTE) {
                    val remoteMap = SyncWireCodec.parseJsonObject(conflict.remoteJson) ?: emptyMap()
                    val payload = (remoteMap["payload"] as? Map<String, Any?>) ?: remoteMap
                    val resolved = resolveLocatorFromPayload(conflict.bookId, null, payload)
                    store.applyRemotePosition(
                        conflict.bookId, resolved.spineIndex, resolved.blockIndex,
                        conflict.serverRevision, resolved.remappedLocatorJson, conflict.remoteUpdatedAtMs,
                    )
                } else if (resolution == SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION) {
                    val (ch, blk) = store.getBookProgress(conflict.bookId)
                    val localMap = SyncWireCodec.parseJsonObject(conflict.localJson) ?: emptyMap()
                    val locJson = localMap["locatorJson"] as? String
                    val editionGroup = (localMap["editionGroupId"] as? String)
                        ?: conflict.syncId.removePrefix("pos:")
                    store.enqueueOutbox(
                        SyncOutboxEvent(
                            eventId = "ev-" + UUID.randomUUID().toString(),
                            entityType = SyncEntityType.POSITION,
                            syncId = conflict.syncId,
                            bookId = conflict.bookId,
                            bookSha256 = localMap["bookSha256"] as? String,
                            editionGroupId = editionGroup,
                            baseRevision = conflict.serverRevision,
                            op = SyncOp.UPSERT,
                            payloadJson = SyncWireCodec.encodePositionPayload(ch, blk, locJson),
                            clientUpdatedAtMs = nowMs,
                            destinationScope = targetScope,
                        ),
                    )
                }
                store.markConflictResolved(conflict.id)
            }
            SyncEntityType.ANNOTATION -> {
                val localMap = SyncWireCodec.parseJsonObject(conflict.localJson) ?: emptyMap()
                val payload = (localMap["payload"] as? Map<String, Any?>) ?: localMap
                val editionGroup = (localMap["editionGroupId"] as? String).orEmpty().ifBlank { "work:unknown" }
                val bookSha = localMap["bookSha256"] as? String
                when (resolution) {
                    SyncConflictResolution.KEEP_REMOTE -> Unit
                    SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION -> {
                        val localOp = SyncOp.fromWire(localMap["op"] as? String) ?: SyncOp.UPSERT
                        if (localOp == SyncOp.DELETE) {
                            // R345: Preserve DELETE intent when retrying against authoritative serverRevision.
                            store.deleteSyncedAnnotation(conflict.syncId)
                            store.setAnnotationOversizedBytes(conflict.syncId, null)
                            store.enqueueOutbox(
                                SyncOutboxEvent(
                                    eventId = "ev-" + UUID.randomUUID().toString(),
                                    entityType = SyncEntityType.ANNOTATION,
                                    syncId = conflict.syncId,
                                    bookId = conflict.bookId,
                                    bookSha256 = bookSha,
                                    editionGroupId = editionGroup,
                                    baseRevision = conflict.serverRevision,
                                    op = SyncOp.DELETE,
                                    payloadJson = "{}",
                                    clientUpdatedAtMs = nowMs,
                                    destinationScope = targetScope,
                                ),
                            )
                        } else {
                            val resolved = resolveLocatorFromPayload(conflict.bookId, bookSha, payload)
                            val kind = AnnotationKind.fromCode(payload["kind"] as? String)
                            val color = (payload["colorHex"] as? String) ?: "#FDE047"
                            val note = (payload["noteText"] as? String).orEmpty()
                            val quote = (payload["quote"] as? String).orEmpty()
                            val encodedPayload = SyncWireCodec.encodeAnnotationPayload(
                                kind.code, color, note, quote,
                                resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                                resolved.remappedLocatorJson,
                            )
                            val payloadBytes = encodedPayload.toByteArray(Charsets.UTF_8).size
                            store.upsertSyncedAnnotation(
                                conflict.syncId, conflict.bookId, kind, color, note, quote,
                                resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                                resolved.remappedLocatorJson, conflict.serverRevision, nowMs,
                            )
                            if (payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES) {
                                store.setAnnotationOversizedBytes(conflict.syncId, payloadBytes)
                            } else {
                                store.setAnnotationOversizedBytes(conflict.syncId, null)
                                store.enqueueOutbox(
                                    SyncOutboxEvent(
                                        eventId = "ev-" + UUID.randomUUID().toString(),
                                        entityType = SyncEntityType.ANNOTATION,
                                        syncId = conflict.syncId,
                                        bookId = conflict.bookId,
                                        bookSha256 = bookSha,
                                        editionGroupId = editionGroup,
                                        baseRevision = conflict.serverRevision,
                                        op = SyncOp.UPSERT,
                                        payloadJson = encodedPayload,
                                        clientUpdatedAtMs = nowMs,
                                        destinationScope = targetScope,
                                    ),
                                )
                            }
                        }
                    }
                    SyncConflictResolution.KEEP_BOTH -> {
                        val newSyncId = "ann-" + UUID.randomUUID().toString()
                        val resolved = resolveLocatorFromPayload(conflict.bookId, bookSha, payload)
                        val kind = AnnotationKind.fromCode(payload["kind"] as? String)
                        val color = (payload["colorHex"] as? String) ?: "#FDE047"
                        val note = (payload["noteText"] as? String).orEmpty()
                        val quote = (payload["quote"] as? String).orEmpty()
                        val encodedPayload = SyncWireCodec.encodeAnnotationPayload(
                            kind.code, color, note, quote,
                            resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                            resolved.remappedLocatorJson,
                        )
                        val payloadBytes = encodedPayload.toByteArray(Charsets.UTF_8).size
                        store.upsertSyncedAnnotation(
                            newSyncId, conflict.bookId, kind, color, note, quote,
                            resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                            resolved.remappedLocatorJson, 0L, nowMs,
                        )
                        if (payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES) {
                            store.setAnnotationOversizedBytes(newSyncId, payloadBytes)
                        } else {
                            store.setAnnotationOversizedBytes(newSyncId, null)
                            store.enqueueOutbox(
                                SyncOutboxEvent(
                                    eventId = "ev-" + UUID.randomUUID().toString(),
                                    entityType = SyncEntityType.ANNOTATION,
                                    syncId = newSyncId,
                                    bookId = conflict.bookId,
                                    bookSha256 = bookSha,
                                    editionGroupId = editionGroup,
                                    baseRevision = 0L,
                                    op = SyncOp.UPSERT,
                                    payloadJson = encodedPayload,
                                    clientUpdatedAtMs = nowMs,
                                    destinationScope = targetScope,
                                ),
                            )
                        }
                    }
                }
                store.markConflictResolved(conflict.id)
            }
            SyncEntityType.BOOKMARK -> {
                store.markConflictResolved(conflict.id)
            }
        }
    }

    private fun updateLocalRevisionAfterPush(orig: SyncOutboxEvent, newRevision: Long) {
        when (orig.entityType) {
            SyncEntityType.POSITION -> {
                val locJson = (SyncWireCodec.parseJsonObject(orig.payloadJson)?.get("locatorJson") as? String)
                store.updatePositionRevisionForSyncId(orig.bookId, orig.syncId, newRevision, locJson)
            }
            SyncEntityType.BOOKMARK -> {
                if (orig.op == SyncOp.UPSERT) store.updateBookmarkRevision(orig.syncId, newRevision)
                else store.recordDeletedEntityRevision(SyncEntityType.BOOKMARK, orig.syncId, newRevision)
            }
            SyncEntityType.ANNOTATION -> {
                if (orig.op == SyncOp.UPSERT) store.updateAnnotationRevision(orig.syncId, newRevision)
                else store.recordDeletedEntityRevision(SyncEntityType.ANNOTATION, orig.syncId, newRevision)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handlePushConflict(orig: SyncOutboxEvent, res: SyncPushResultItem) {
        val serverEntityMap = res.serverEntityJson?.let { SyncWireCodec.parseJsonObject(it) }
        val remoteDeviceLabel = (serverEntityMap?.get("deviceLabel") as? String).orEmpty()
        val remoteUpdatedAtMs = (serverEntityMap?.get("clientUpdatedAtMs") as? Number)?.toLong() ?: 0L
        val localEnvelope = buildString {
            append("{\"op\":").append(SyncWireCodec.jsonStr(orig.op.wire))
            append(",\"editionGroupId\":").append(SyncWireCodec.jsonStr(orig.editionGroupId))
            if (!orig.bookSha256.isNullOrBlank()) append(",\"bookSha256\":").append(SyncWireCodec.jsonStr(orig.bookSha256))
            append(",\"payload\":").append(orig.payloadJson.ifBlank { "{}" }).append('}')
        }
        val conflictRowId = store.recordConflict(
            SyncConflictRecord(
                entityType = orig.entityType,
                syncId = orig.syncId,
                bookId = orig.bookId,
                localJson = localEnvelope,
                remoteJson = res.serverEntityJson ?: "{}",
                remoteDeviceLabel = remoteDeviceLabel,
                remoteUpdatedAtMs = remoteUpdatedAtMs,
                serverRevision = res.revision,
                destinationScope = orig.destinationScope.ifBlank { "default" },
            ),
        )
        if (conflictRowId < 0L) {
            throw IOException("Failed to persist sync conflict for ${orig.entityType.wire}:${orig.syncId}")
        }
        if (serverEntityMap != null && orig.entityType != SyncEntityType.POSITION) {
            val deleted = serverEntityMap["deleted"] as? Boolean ?: false
            val payload = (serverEntityMap["payload"] as? Map<String, Any?>) ?: emptyMap()
            when (orig.entityType) {
                SyncEntityType.BOOKMARK -> {
                    if (deleted) {
                        store.deleteSyncedBookmark(orig.syncId)
                        store.recordDeletedEntityRevision(SyncEntityType.BOOKMARK, orig.syncId, res.revision)
                    } else applyBookmarkPayload(orig.bookId, orig.bookSha256, orig.syncId, payload, res.revision, remoteUpdatedAtMs)
                }
                SyncEntityType.ANNOTATION -> {
                    if (deleted) {
                        store.deleteSyncedAnnotation(orig.syncId)
                        store.recordDeletedEntityRevision(SyncEntityType.ANNOTATION, orig.syncId, res.revision)
                    } else applyAnnotationPayload(orig.bookId, orig.bookSha256, orig.syncId, payload, res.revision, remoteUpdatedAtMs)
                }
                SyncEntityType.POSITION -> Unit
            }
        }
    }

    private fun applyRemoteEvent(ev: SyncRemoteEvent, logScope: String = "default", allowDefer: Boolean = true): Boolean {
        val book = store.findBookForSync(ev.bookSha256, ev.editionGroupId)
        if (book == null) {
            // R337: Durably defer unmatched events so books imported later catch up without stalling other books.
            if (allowDefer) store.saveDeferredEvent(logScope, ev)
            return false
        }
        val payload = SyncWireCodec.parseJsonObject(ev.payloadJson) ?: emptyMap()

        return when (ev.entityType) {
            SyncEntityType.POSITION -> {
                if (ev.op == SyncOp.DELETE) return false
                val resolved = resolveLocatorFromPayload(book.bookId, book.contentSha256, payload)
                // R360: Never jump reading position to an unresolved or ambiguous cross-edition target.
                if (!resolved.placed) return false
                val (localCh, localBlk) = store.getBookProgress(book.bookId)
                val wouldMoveBackward = resolved.spineIndex < localCh ||
                    (resolved.spineIndex == localCh && resolved.blockIndex < localBlk)
                val hasPending = store.hasPendingOutboxFor(SyncEntityType.POSITION, ev.syncId, logScope)
                if (hasPending || wouldMoveBackward) {
                    val localJson = SyncWireCodec.encodePositionPayload(localCh, localBlk, null)
                    store.recordConflict(
                        SyncConflictRecord(
                            entityType = SyncEntityType.POSITION,
                            syncId = ev.syncId,
                            bookId = book.bookId,
                            localJson = localJson,
                            remoteJson = ev.payloadJson,
                            remoteDeviceLabel = ev.deviceLabel,
                            remoteUpdatedAtMs = ev.clientUpdatedAtMs,
                            serverRevision = ev.revision,
                            destinationScope = logScope.ifBlank { "default" },
                        ),
                    )
                    true
                } else {
                    store.applyRemotePosition(
                        book.bookId, resolved.spineIndex, resolved.blockIndex,
                        ev.revision, resolved.remappedLocatorJson, ev.clientUpdatedAtMs,
                    )
                    store.updatePositionRevisionForSyncId(book.bookId, ev.syncId, ev.revision, resolved.remappedLocatorJson)
                    false
                }
            }
            SyncEntityType.BOOKMARK -> {
                // R398 / R409: Guard against stale revisions using both active row revision and acknowledged tombstone revision.
                val knownRev = maxOf(
                    store.getBookmarkRevision(ev.syncId),
                    store.getDeletedEntityRevision(SyncEntityType.BOOKMARK, ev.syncId),
                )
                if (ev.revision <= knownRev) return false
                if (ev.op == SyncOp.DELETE) {
                    store.deleteSyncedBookmark(ev.syncId)
                    store.recordDeletedEntityRevision(SyncEntityType.BOOKMARK, ev.syncId, ev.revision)
                } else {
                    applyBookmarkPayload(book.bookId, book.contentSha256, ev.syncId, payload, ev.revision, ev.clientUpdatedAtMs)
                }
                false
            }
            SyncEntityType.ANNOTATION -> {
                // R398 / R409: Guard against stale revisions using both active row revision and acknowledged tombstone revision.
                val knownRev = maxOf(
                    store.getAnnotationRevision(ev.syncId),
                    store.getDeletedEntityRevision(SyncEntityType.ANNOTATION, ev.syncId),
                )
                if (ev.revision <= knownRev) return false
                // R433: Never let a remote update or tombstone silently overwrite/delete an oversized local note.
                if (store.getAnnotationOversizedBytes(ev.syncId) != null) {
                    val localAnn = store.getAnnotationBySyncId(ev.syncId)
                    val localPayload = if (localAnn != null) {
                        SyncWireCodec.encodeAnnotationPayload(
                            localAnn.kind.code, localAnn.colorHex, localAnn.noteText, localAnn.quote,
                            localAnn.spineIndex, localAnn.blockIndex, localAnn.startOffset, localAnn.endOffset,
                            localAnn.locatorJson,
                        )
                    } else "{}"
                    val localEnvelope = buildString {
                        append("{\"op\":\"upsert\"")
                        append(",\"editionGroupId\":").append(SyncWireCodec.jsonStr(ev.editionGroupId))
                        if (!book.contentSha256.isNullOrBlank()) append(",\"bookSha256\":").append(SyncWireCodec.jsonStr(book.contentSha256))
                        append(",\"payload\":").append(localPayload).append('}')
                    }
                    val remoteEnvelope = buildString {
                        append("{\"deleted\":").append(ev.op == SyncOp.DELETE)
                        append(",\"deviceLabel\":").append(SyncWireCodec.jsonStr(ev.deviceLabel))
                        append(",\"clientUpdatedAtMs\":").append(ev.clientUpdatedAtMs)
                        append(",\"payload\":").append(ev.payloadJson.ifBlank { "{}" }).append('}')
                    }
                    val rowId = store.recordConflict(
                        SyncConflictRecord(
                            entityType = SyncEntityType.ANNOTATION,
                            syncId = ev.syncId,
                            bookId = book.bookId,
                            localJson = localEnvelope,
                            remoteJson = remoteEnvelope,
                            remoteDeviceLabel = ev.deviceLabel,
                            remoteUpdatedAtMs = ev.clientUpdatedAtMs,
                            serverRevision = ev.revision,
                            destinationScope = logScope.ifBlank { "default" },
                        ),
                    )
                    if (rowId < 0L) {
                        throw IOException("Failed to persist oversized annotation conflict for ${ev.syncId}")
                    }
                    return true
                }
                if (ev.op == SyncOp.DELETE) {
                    store.deleteSyncedAnnotation(ev.syncId)
                    store.recordDeletedEntityRevision(SyncEntityType.ANNOTATION, ev.syncId, ev.revision)
                } else {
                    applyAnnotationPayload(book.bookId, book.contentSha256, ev.syncId, payload, ev.revision, ev.clientUpdatedAtMs)
                }
                false
            }
        }
    }

    private fun applyBookmarkPayload(
        bookId: String,
        bookSha256: String?,
        syncId: String,
        payload: Map<String, Any?>,
        revision: Long,
        createdAtMs: Long,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, payload)
        val excerpt = (payload["excerpt"] as? String).orEmpty()
        store.upsertSyncedBookmark(
            syncId = syncId,
            bookId = bookId,
            chapterIndex = resolved.spineIndex,
            blockIndex = resolved.blockIndex,
            excerpt = excerpt,
            locatorJson = resolved.remappedLocatorJson,
            revision = revision,
            createdAtMs = createdAtMs,
        )
    }

    private fun applyAnnotationPayload(
        bookId: String,
        bookSha256: String?,
        syncId: String,
        payload: Map<String, Any?>,
        revision: Long,
        updatedAtMs: Long,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, payload)
        val kind = AnnotationKind.fromCode(payload["kind"] as? String)
        val colorHex = (payload["colorHex"] as? String) ?: "#FDE047"
        val noteText = (payload["noteText"] as? String).orEmpty()
        val quote = (payload["quote"] as? String).orEmpty()
        store.upsertSyncedAnnotation(
            syncId = syncId,
            bookId = bookId,
            kind = kind,
            colorHex = colorHex,
            noteText = noteText,
            quote = quote,
            spineIndex = resolved.spineIndex,
            blockIndex = resolved.blockIndex,
            startOffset = resolved.startOffset,
            endOffset = resolved.endOffset,
            locatorJson = resolved.remappedLocatorJson,
            revision = revision,
            updatedAtMs = updatedAtMs,
        )
    }

    private data class ResolvedCoords(
        val spineIndex: Int,
        val blockIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val remappedLocatorJson: String?,
        val placed: Boolean = true,
    )

    private fun resolveLocatorFromPayload(
        localBookId: String,
        localBookSha256: String?,
        payload: Map<String, Any?>,
    ): ResolvedCoords {
        val fallbackSpine = ((payload["spineIndex"] as? Number) ?: (payload["chapterIndex"] as? Number))?.toInt() ?: 0
        val fallbackBlock = (payload["blockIndex"] as? Number)?.toInt() ?: 0
        val fallbackStart = (payload["startOffset"] as? Number)?.toInt() ?: 0
        val fallbackEnd = (payload["endOffset"] as? Number)?.toInt() ?: 0
        val rawLocJson = payload["locatorJson"] as? String
        val loc = PublicationLocator.fromJson(rawLocJson)
            ?: return ResolvedCoords(fallbackSpine, fallbackBlock, fallbackStart, fallbackEnd, rawLocJson)

        val spine = store.loadSpine(localBookId)
        if (spine.isEmpty()) {
            val rebound = loc.copy(publicationId = localBookId, contentSha256 = localBookSha256 ?: loc.contentSha256)
            return ResolvedCoords(fallbackSpine, fallbackBlock, fallbackStart, fallbackEnd, rebound.toJson())
        }

        val candidateLoc = loc.copy(publicationId = localBookId)
        val blockCache = HashMap<Int, List<ReaderBlock>>()
        val res = PublicationLocatorResolver.resolve(
            locator = candidateLoc,
            currentPublicationId = localBookId,
            currentContentSha256 = localBookSha256,
            spine = spine,
            chapterBlocksProvider = { idx -> blockCache.getOrPut(idx) { store.loadChapterBlocks(localBookId, idx) } },
        )
        return when (res) {
            is LocatorResolution.Exact -> {
                val updated = candidateLoc.copy(
                    contentSha256 = localBookSha256 ?: loc.contentSha256,
                    spineIndex = res.spineIndex,
                    blockIndex = res.blockIndex,
                    startOffset = res.startOffset,
                    endOffset = res.endOffset,
                )
                ResolvedCoords(res.spineIndex, res.blockIndex, res.startOffset, res.endOffset, updated.toJson())
            }
            is LocatorResolution.Relocated -> {
                val updated = candidateLoc.copy(
                    contentSha256 = localBookSha256 ?: loc.contentSha256,
                    spineIndex = res.spineIndex,
                    blockIndex = res.blockIndex,
                    startOffset = res.startOffset,
                    endOffset = res.endOffset,
                )
                ResolvedCoords(res.spineIndex, res.blockIndex, res.startOffset, res.endOffset, updated.toJson())
            }
            is LocatorResolution.Ambiguous -> {
                // R360: Preserve original source locator and leave unplaced (-1, -1) rather than guessing.
                ResolvedCoords(-1, -1, 0, 0, rawLocJson, placed = false)
            }
            is LocatorResolution.Unresolved -> {
                // R360: Preserve original source locator and leave unplaced (-1, -1) rather than writing sender coordinates.
                ResolvedCoords(-1, -1, 0, 0, rawLocJson, placed = false)
            }
        }
    }

    companion object {
        fun computeLogScope(origin: String, ownerScope: String, ownerId: String? = null): String {
            val scopeTrimmed = ownerScope.trim()
            val ownerPart = ownerId?.trim()?.takeIf { it.isNotEmpty() }
            // R419: Include authenticated ownerId in multi-owner scope keys so accounts on the
            // same origin maintain completely separate checkpoints, outboxes, and deferred logs.
            val raw = when {
                ownerPart != null -> "${origin.trim().lowercase()}|$scopeTrimmed|$ownerPart"
                scopeTrimmed == "multi-owner-v1" -> "${origin.trim().lowercase()}|$scopeTrimmed|unverified-owner"
                else -> "${origin.trim().lowercase()}|$scopeTrimmed"
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            val hex = "0123456789abcdef"
            return buildString(32) {
                for (i in 0 until 16) {
                    val v = digest[i].toInt() and 0xFF
                    append(hex[v ushr 4])
                    append(hex[v and 0x0F])
                }
            }
        }

        fun forContext(context: Context, bookDb: BookDatabase): ReaderSyncCoordinator {
            val settings = ReaderServerSettings(context)
            val deviceId = settings.syncDeviceId()
            val label = "${Build.MODEL} (API ${Build.VERSION.SDK_INT})"
            return withBindingProvider(
                deviceId = deviceId,
                deviceLabel = label,
                store = SqliteSyncBookStore(bookDb),
                bindingProvider = {
                    val (endpoint, scope) = settings.currentSyncBinding() ?: return@withBindingProvider null
                    val api = ReaderApiV1(endpoint.origin, endpoint.token, context.applicationContext, endpoint.confirmedPlainLan)
                    SyncTransportBinding(scope, ReaderApiSyncTransport(api) { settings.isSyncBindingAllowed(endpoint, scope) })
                },
            )
        }

        internal fun withBindingProvider(
            deviceId: String,
            deviceLabel: String,
            store: SyncBookStore,
            bindingProvider: () -> SyncTransportBinding?,
        ): ReaderSyncCoordinator = ReaderSyncCoordinator(
            deviceId = deviceId,
            deviceLabel = deviceLabel,
            store = store,
            logScopeProvider = { bindingProvider()?.scope ?: "default" },
            transportProvider = { bindingProvider()?.transport },
        ).also { it.bindingProvider = bindingProvider }
    }
}
