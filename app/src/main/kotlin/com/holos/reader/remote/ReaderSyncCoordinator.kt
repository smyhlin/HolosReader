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
    fun removeUnsubmittedOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String) {
        for (event in listOutbox(256, destinationScope)) {
            if (event.entityType == entityType && event.syncId == syncId && !event.submitted) removeOutbox(event.eventId)
        }
    }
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
    fun findUnresolvedConflict(conflictId: Long): SyncConflictRecord? =
        listUnresolvedConflicts().firstOrNull { it.id == conflictId }
    fun findLatestConflict(entityType: SyncEntityType, syncId: String, destinationScope: String): SyncConflictRecord? =
        listUnresolvedConflicts().asSequence()
            .filter { it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope }
            .maxWithOrNull(compareBy(SyncConflictRecord::serverRevision, SyncConflictRecord::id))
    fun <T> inTransaction(action: () -> T): T = action()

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
    val isCurrent: (() -> Boolean)? = null,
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
    override fun removeUnsubmittedOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String) =
        SyncLocalStore.removeUnsubmittedOutboxFor(bookDb.writableDatabase, entityType, syncId, destinationScope)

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

    override fun findUnresolvedConflict(conflictId: Long): SyncConflictRecord? =
        SyncLocalStore.findUnresolvedConflict(bookDb.readableDatabase, conflictId)
    override fun findLatestConflict(entityType: SyncEntityType, syncId: String, destinationScope: String): SyncConflictRecord? =
        SyncLocalStore.findLatestConflict(bookDb.readableDatabase, entityType, syncId, destinationScope)
    override fun <T> inTransaction(action: () -> T): T =
        SyncLocalStore.inTransaction(bookDb.writableDatabase, action)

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

    private fun activeBinding(): SyncTransportBinding? {
        val provider = bindingProvider
        if (provider != null) return provider()
        val scope = logScopeProvider().ifBlank { "default" }
        val transport = transportProvider() ?: return null
        return SyncTransportBinding(scope, transport) {
            logScopeProvider().ifBlank { "default" } == scope && transportProvider() != null
        }
    }

    private fun SyncTransportBinding.stillCurrent(): Boolean =
        isCurrent?.invoke() ?: (bindingProvider?.invoke()?.scope == scope)

    private fun <T> SyncTransportBinding.withApprovedWrite(action: () -> T): T =
        store.inTransaction {
            if (!stillCurrent()) throw SyncDestinationChanged()
            val result = action()
            if (!stillCurrent()) throw SyncDestinationChanged()
            result
        }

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
        store.inTransaction {
            store.removeUnsubmittedOutboxFor(SyncEntityType.POSITION, syncId, scope)
            store.enqueueOutbox(ev)
        }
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
        val payload = encodeAnnotation(annotation, locator?.toJson() ?: annotation.locatorJson)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        if (payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES) {
            // R433: Never publish a shortened revision as if it contained the complete note.
            store.inTransaction {
                val latest = store.findLatestConflict(SyncEntityType.ANNOTATION, syncId, scope)
                if (latest != null && !latest.resolved && latest.serverRevision >= baseRev) {
                    persistConflict(latest.copy(
                        id = 0L,
                        localJson = localConflictJson(SyncOp.UPSERT, book.editionGroupId, book.contentSha256, payload),
                        createdAtMs = clientUpdatedAtMs,
                    ), latest)
                }
                store.removeUnsubmittedOutboxFor(SyncEntityType.ANNOTATION, syncId, scope)
                store.setAnnotationOversizedBytes(syncId, payloadBytes)
            }
            throw SyncPayloadTooLargeException(payloadBytes, SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES)
        }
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
        store.inTransaction {
            store.setAnnotationOversizedBytes(syncId, null)
            store.enqueueOutbox(ev)
        }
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
        store.inTransaction {
            store.setAnnotationOversizedBytes(syncId, null)
            store.enqueueOutbox(ev)
        }
        return ev
    }

    /**
     * R337: Replay durably deferred sync events for a book imported after an earlier pull.
     */
    fun reconcileDeferredEventsForBook(book: SyncBookRef): Int {
        val binding = activeBinding() ?: return 0
        val deferred = store.listDeferredEventsForBook(binding.scope, book.contentSha256, book.editionGroupId)
        var replayed = 0
        for (ev in deferred) {
            binding.withApprovedWrite {
                if (ev.deviceId != deviceId) applyRemoteEvent(ev, binding.scope, allowDefer = false)
                store.removeDeferredEvent(binding.scope, ev.serverSeq, ev.eventId)
            }
            if (ev.deviceId != deviceId) replayed++
        }
        return replayed
    }

    fun syncNow(expectedScope: String? = null): SyncRunResult {
        val binding = activeBinding() ?: return SyncRunResult.Disabled
        val transport = binding.transport
        val activeScope = binding.scope
        if (expectedScope != null && expectedScope != activeScope) return SyncRunResult.Disabled
        var pushed = 0
        var applied = 0
        var duplicates = 0
        var conflicts = 0
        var pulled = 0
        var latestSeq = store.getLastServerSeq(activeScope)

        try {
            // R334 & R357: Pack destination-scoped push batches by BOTH count (64) AND UTF-8 byte budget (262,144).
            val maxPushRequestBytes = 262_144
            while (true) {
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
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
                binding.withApprovedWrite {
                    for (ev in batch) {
                        // Freeze the wire revision before the first attempt so retries replay unchanged.
                        if (!ev.submitted) store.markOutboxSubmitted(ev.eventId, ev.baseRevision)
                    }
                }
                val body = SyncWireCodec.encodePushBatch(deviceId, deviceLabel, batch)
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
                val resp = transport.pushEvents(body)
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
                pushed += batch.size
                if (resp.latestSeq > latestSeq) latestSeq = resp.latestSeq

                for (res in resp.results) {
                    val orig = batchById[res.eventId] ?: continue
                    if (orig.entityType != res.entityType || orig.syncId != res.syncId) {
                        throw IOException("Mismatched sync push receipt")
                    }
                    binding.withApprovedWrite {
                        when (res.status) {
                            "applied", "duplicate" -> updateLocalRevisionAfterPush(orig, res.revision)
                            "conflict" -> handlePushConflict(orig, res)
                            else -> throw IOException("Unexpected sync push outcome: ${res.status}")
                        }
                        store.removeOutbox(orig.eventId)
                    }
                    when (res.status) {
                        "applied" -> applied++
                        "duplicate" -> duplicates++
                        "conflict" -> conflicts++
                    }
                }
            }

            var cursor = store.getLastServerSeq(activeScope)
            while (true) {
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
                val pull = transport.pullEvents(cursor, 100)
                binding.withApprovedWrite {
                    var pageMaxSeq = cursor
                    for (ev in pull.events) {
                        if (ev.serverSeq > pageMaxSeq) pageMaxSeq = ev.serverSeq
                        if (ev.deviceId == deviceId) continue
                        pulled++
                        if (applyRemoteEvent(ev, activeScope, allowDefer = true)) conflicts++
                    }
                    // Only acknowledge events this page actually covered, atomically with the local writes.
                    if (!pull.hasMore) pageMaxSeq = maxOf(pageMaxSeq, pull.latestSeq)
                    if (pageMaxSeq > cursor) store.setLastServerSeq(activeScope, pageMaxSeq)
                    cursor = pageMaxSeq
                }
                latestSeq = maxOf(latestSeq, cursor)
                if (!pull.hasMore || pull.events.isEmpty()) break
            }
        } catch (_: SyncDestinationChanged) {
            return SyncRunResult.Disabled
        } catch (e: IOException) {
            return if (binding.stillCurrent()) SyncRunResult.Offline(e.message ?: "network_error") else SyncRunResult.Disabled
        }

        return SyncRunResult.Synced(pushed, applied, duplicates, conflicts, pulled, latestSeq)
    }

    @Suppress("UNCHECKED_CAST")
    fun resolveConflict(
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val binding = activeBinding() ?: return false
        if (!conflict.matchesDestination(binding.scope)) return false
        return try {
            binding.withApprovedWrite {
                val saved = store.findUnresolvedConflict(conflict.id) ?: return@withApprovedWrite false
                if (!saved.matchesDestination(binding.scope)) return@withApprovedWrite false
                val latest = store.findLatestConflict(saved.entityType, saved.syncId, saved.destinationScope)
                if (latest?.id != saved.id || knownRevision(saved.entityType, saved.bookId, saved.syncId) > saved.serverRevision) {
                    return@withApprovedWrite false
                }
                val local = SyncWireCodec.parseJsonObject(saved.localJson) ?: return@withApprovedWrite false
                val localPayload = (local["payload"] as? Map<String, Any?>) ?: local
                val localOp = SyncOp.fromWire(local["op"] as? String) ?: SyncOp.UPSERT
                val bookSha = local["bookSha256"] as? String
                val editionGroup = local["editionGroupId"] as? String ?: saved.syncId.removePrefix("pos:")
                fun enqueue(syncId: String, revision: Long, op: SyncOp, payload: String) {
                    store.enqueueOutbox(
                        SyncOutboxEvent(
                            eventId = "ev-" + UUID.randomUUID().toString(),
                            entityType = saved.entityType,
                            syncId = syncId,
                            bookId = saved.bookId,
                            bookSha256 = bookSha,
                            editionGroupId = editionGroup,
                            baseRevision = revision,
                            op = op,
                            payloadJson = payload,
                            clientUpdatedAtMs = nowMs,
                            destinationScope = saved.destinationScope,
                        ),
                    )
                }
                when (saved.entityType) {
                    SyncEntityType.POSITION -> {
                        if (resolution == SyncConflictResolution.KEEP_BOTH) return@withApprovedWrite false
                        if (resolution == SyncConflictResolution.KEEP_REMOTE) {
                            val remote = SyncWireCodec.parseJsonObject(saved.remoteJson) ?: return@withApprovedWrite false
                            val payload = (remote["payload"] as? Map<String, Any?>) ?: remote
                            if (payload.isEmpty()) return@withApprovedWrite false
                            val placed = resolveLocatorFromPayload(saved.bookId, bookSha, payload)
                            if (!placed.placed) return@withApprovedWrite false
                            store.applyRemotePosition(
                                saved.bookId, placed.spineIndex, placed.blockIndex,
                                saved.serverRevision, placed.remappedLocatorJson, saved.remoteUpdatedAtMs,
                            )
                            store.updatePositionRevisionForSyncId(saved.bookId, saved.syncId, saved.serverRevision, placed.remappedLocatorJson)
                        } else {
                            val (chapter, block) = store.getBookProgress(saved.bookId)
                            enqueue(saved.syncId, saved.serverRevision, SyncOp.UPSERT,
                                SyncWireCodec.encodePositionPayload(chapter, block, localPayload["locatorJson"] as? String))
                        }
                    }
                    SyncEntityType.ANNOTATION -> {
                        if (store.hasPendingOutboxFor(saved.entityType, saved.syncId, saved.destinationScope)) {
                            return@withApprovedWrite false
                        }
                        val remote = SyncWireCodec.parseJsonObject(saved.remoteJson) ?: return@withApprovedWrite false
                        val remoteDeleted = remote["deleted"] as? Boolean
                        val remotePayload = remote["payload"] as? Map<String, Any?>
                        val current = store.getAnnotationBySyncId(saved.syncId)
                        val matchesLocal = if (localOp == SyncOp.DELETE) current == null else current?.matchesNote(localPayload) == true
                        val matchesRemote = when (remoteDeleted) {
                            true -> current == null
                            false -> remotePayload != null && current?.matchesNote(remotePayload) == true
                            null -> false
                        }
                        if ((current != null && current.bookId != saved.bookId) || (!matchesLocal && !matchesRemote)) {
                            return@withApprovedWrite false
                        }
                        if (resolution == SyncConflictResolution.KEEP_BOTH && localOp == SyncOp.DELETE) {
                            return@withApprovedWrite false
                        }
                        if (resolution != SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION) {
                            if (remoteDeleted == null || remotePayload == null) return@withApprovedWrite false
                            applyRemoteAnnotation(saved.bookId, bookSha, saved.syncId, remoteDeleted, remotePayload,
                                saved.serverRevision, saved.remoteUpdatedAtMs)
                        }
                        if (resolution != SyncConflictResolution.KEEP_REMOTE) {
                            val copy = resolution == SyncConflictResolution.KEEP_BOTH
                            val syncId = if (copy) "ann-" + UUID.randomUUID().toString() else saved.syncId
                            val baseRevision = if (copy) 0L else saved.serverRevision
                            if (localOp == SyncOp.DELETE) {
                                applyRemoteAnnotation(saved.bookId, bookSha, syncId, true, emptyMap(), baseRevision, nowMs)
                                enqueue(syncId, baseRevision, SyncOp.DELETE, "{}")
                            } else {
                                applyAnnotationPayload(saved.bookId, bookSha, syncId, localPayload, baseRevision, nowMs) { payload ->
                                    val bytes = payload.toByteArray(Charsets.UTF_8).size
                                    val fits = bytes <= SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES
                                    store.setAnnotationOversizedBytes(syncId, if (fits) null else bytes)
                                    if (fits) enqueue(syncId, baseRevision, SyncOp.UPSERT, payload)
                                }
                            }
                        }
                    }
                    SyncEntityType.BOOKMARK -> Unit
                }
                store.markConflictResolved(saved.id)
                true
            }
        } catch (_: SyncDestinationChanged) {
            false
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
        val remote = res.serverEntityJson?.let {
            SyncWireCodec.parseJsonObject(it) ?: throw IOException("Invalid sync conflict snapshot")
        }
        val remoteDeviceLabel = (remote?.get("deviceLabel") as? String).orEmpty()
        val remoteUpdatedAtMs = (remote?.get("clientUpdatedAtMs") as? Number)?.toLong() ?: 0L
        val oversized = if (orig.entityType == SyncEntityType.ANNOTATION) oversizedAnnotationPayload(orig.bookId, orig.syncId) else null
        val saved = SyncConflictRecord(
            entityType = orig.entityType,
            syncId = orig.syncId,
            bookId = orig.bookId,
            localJson = localConflictJson(if (oversized == null) orig.op else SyncOp.UPSERT,
                orig.editionGroupId, orig.bookSha256, oversized ?: orig.payloadJson),
            remoteJson = res.serverEntityJson ?: "{}",
            remoteDeviceLabel = remoteDeviceLabel,
            remoteUpdatedAtMs = remoteUpdatedAtMs,
            serverRevision = res.revision,
            destinationScope = orig.destinationScope,
        )
        val latest = store.findLatestConflict(saved.entityType, saved.syncId, saved.destinationScope)
        if (!persistConflict(saved, latest) || oversized != null || remote == null || orig.entityType == SyncEntityType.POSITION ||
            res.revision < maxOf(
                latest?.serverRevision ?: 0L, knownRevision(orig.entityType, orig.bookId, orig.syncId),
            )
        ) return
        val deleted = remote["deleted"] as? Boolean ?: throw IOException("Missing sync conflict deletion state")
        val payload = remote["payload"] as? Map<String, Any?> ?: throw IOException("Missing sync conflict payload")
        when (orig.entityType) {
            SyncEntityType.BOOKMARK -> {
                if (deleted) {
                    store.deleteSyncedBookmark(orig.syncId)
                    store.recordDeletedEntityRevision(orig.entityType, orig.syncId, res.revision)
                } else applyBookmarkPayload(orig.bookId, orig.bookSha256, orig.syncId, payload, res.revision, remoteUpdatedAtMs)
            }
            SyncEntityType.ANNOTATION ->
                applyRemoteAnnotation(orig.bookId, orig.bookSha256, orig.syncId, deleted, payload, res.revision, remoteUpdatedAtMs)
            SyncEntityType.POSITION -> Unit
        }
    }

    private fun knownRevision(type: SyncEntityType, bookId: String, syncId: String): Long = when (type) {
        SyncEntityType.POSITION -> store.getPositionRevisionForSyncId(bookId, syncId)
        SyncEntityType.BOOKMARK -> maxOf(store.getBookmarkRevision(syncId), store.getDeletedEntityRevision(type, syncId))
        SyncEntityType.ANNOTATION -> maxOf(store.getAnnotationRevision(syncId), store.getDeletedEntityRevision(type, syncId))
    }

    private fun persistConflict(
        conflict: SyncConflictRecord,
        latest: SyncConflictRecord? = store.findLatestConflict(conflict.entityType, conflict.syncId, conflict.destinationScope),
    ): Boolean {
        if (latest != null && !latest.resolved && latest.serverRevision == conflict.serverRevision &&
            latest.localJson == conflict.localJson
        ) return false
        if (store.recordConflict(conflict) <= 0L) {
            throw IOException("Failed to persist sync conflict for ${conflict.entityType.wire}:${conflict.syncId}")
        }
        return true
    }

    private fun localConflictJson(op: SyncOp, editionGroupId: String, bookSha: String?, payload: String): String = buildString {
        append("{\"op\":").append(SyncWireCodec.jsonStr(op.wire))
        append(",\"editionGroupId\":").append(SyncWireCodec.jsonStr(editionGroupId))
        if (!bookSha.isNullOrBlank()) append(",\"bookSha256\":").append(SyncWireCodec.jsonStr(bookSha))
        append(",\"payload\":").append(payload).append('}')
    }

    private fun encodeAnnotation(annotation: BookAnnotation, locatorJson: String? = annotation.locatorJson): String =
        SyncWireCodec.encodeAnnotationPayload(
            annotation.kind.code, annotation.colorHex, annotation.noteText, annotation.quote,
            annotation.spineIndex, annotation.blockIndex, annotation.startOffset, annotation.endOffset, locatorJson,
        )

    private fun oversizedAnnotationPayload(bookId: String, syncId: String): String? {
        val current = store.getAnnotationBySyncId(syncId)?.takeIf { it.bookId == bookId } ?: return null
        val payload = encodeAnnotation(current)
        return payload.takeUnless(SyncWireCodec::isPayloadWithinServerLimit)
    }

    private fun BookAnnotation.matchesNote(payload: Map<String, Any?>): Boolean =
        kind == AnnotationKind.fromCode(payload["kind"] as? String) &&
            colorHex == ((payload["colorHex"] as? String) ?: "#FDE047") &&
            noteText == (payload["noteText"] as? String).orEmpty() &&
            SyncWireCodec.truncateUtf16Safe(quote, 512) ==
                SyncWireCodec.truncateUtf16Safe((payload["quote"] as? String).orEmpty(), 512)

    private fun applyRemoteEvent(ev: SyncRemoteEvent, logScope: String, allowDefer: Boolean): Boolean {
        val book = store.findBookForSync(ev.bookSha256, ev.editionGroupId)
        if (book == null) {
            // R337: Durably defer unmatched events so books imported later catch up without stalling other books.
            if (allowDefer) store.saveDeferredEvent(logScope, ev)
            return false
        }
        val payload = SyncWireCodec.parseJsonObject(ev.payloadJson) ?: throw IOException("Invalid sync event payload")

        return when (ev.entityType) {
            SyncEntityType.POSITION -> {
                if (ev.op == SyncOp.DELETE || ev.revision <= knownRevision(ev.entityType, book.bookId, ev.syncId)) return false
                val resolved = resolveLocatorFromPayload(book.bookId, book.contentSha256, payload)
                // R360: Never jump reading position to an unresolved or ambiguous cross-edition target.
                if (!resolved.placed) return false
                val (localCh, localBlk) = store.getBookProgress(book.bookId)
                val wouldMoveBackward = resolved.spineIndex < localCh ||
                    (resolved.spineIndex == localCh && resolved.blockIndex < localBlk)
                val hasPending = store.hasPendingOutboxFor(SyncEntityType.POSITION, ev.syncId, logScope)
                if (hasPending || wouldMoveBackward) {
                    return persistConflict(
                        SyncConflictRecord(
                            entityType = SyncEntityType.POSITION,
                            syncId = ev.syncId,
                            bookId = book.bookId,
                            localJson = localConflictJson(SyncOp.UPSERT, ev.editionGroupId, book.contentSha256,
                                SyncWireCodec.encodePositionPayload(localCh, localBlk, null)),
                            remoteJson = ev.payloadJson,
                            remoteDeviceLabel = ev.deviceLabel,
                            remoteUpdatedAtMs = ev.clientUpdatedAtMs,
                            serverRevision = ev.revision,
                            destinationScope = logScope.ifBlank { "default" },
                        ),
                    )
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
                val knownRev = knownRevision(ev.entityType, book.bookId, ev.syncId)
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
                if (ev.revision <= knownRevision(ev.entityType, book.bookId, ev.syncId)) return false
                val oversized = oversizedAnnotationPayload(book.bookId, ev.syncId)
                if (oversized != null) {
                    val latest = store.findLatestConflict(ev.entityType, ev.syncId, logScope)
                    if (latest != null && ev.revision <= latest.serverRevision) return false
                    return persistConflict(
                        SyncConflictRecord(
                            entityType = ev.entityType,
                            syncId = ev.syncId,
                            bookId = book.bookId,
                            localJson = localConflictJson(SyncOp.UPSERT, ev.editionGroupId, book.contentSha256, oversized),
                            remoteJson = """{"deleted":${ev.op == SyncOp.DELETE},"payload":${ev.payloadJson}}""",
                            remoteDeviceLabel = ev.deviceLabel,
                            remoteUpdatedAtMs = ev.clientUpdatedAtMs,
                            serverRevision = ev.revision,
                            destinationScope = logScope,
                        ), latest,
                    )
                }
                applyRemoteAnnotation(book.bookId, book.contentSha256, ev.syncId, ev.op == SyncOp.DELETE,
                    payload, ev.revision, ev.clientUpdatedAtMs)
                false
            }
        }
    }

    private fun applyRemoteAnnotation(
        bookId: String, bookSha: String?, syncId: String, deleted: Boolean,
        payload: Map<String, Any?>, revision: Long, updatedAtMs: Long,
    ) {
        if (deleted) {
            store.deleteSyncedAnnotation(syncId)
            store.recordDeletedEntityRevision(SyncEntityType.ANNOTATION, syncId, revision)
        } else {
            applyAnnotationPayload(bookId, bookSha, syncId, payload, revision, updatedAtMs)
        }
        store.setAnnotationOversizedBytes(syncId, null)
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
        onLocalPayload: ((String) -> Unit)? = null,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, payload)
        val kind = AnnotationKind.fromCode(payload["kind"] as? String)
        val color = (payload["colorHex"] as? String) ?: "#FDE047"
        val note = (payload["noteText"] as? String).orEmpty()
        val quote = (payload["quote"] as? String).orEmpty()
        store.upsertSyncedAnnotation(
            syncId, bookId, kind, color, note, quote,
            resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
            resolved.remappedLocatorJson, revision, updatedAtMs,
        )
        if (onLocalPayload != null) {
            onLocalPayload(SyncWireCodec.encodeAnnotationPayload(
                kind.code, color, note, quote, resolved.spineIndex, resolved.blockIndex,
                resolved.startOffset, resolved.endOffset, resolved.remappedLocatorJson,
            ))
        }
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
                    val isCurrent = { settings.isSyncBindingAllowed(endpoint, scope) }
                    SyncTransportBinding(scope, ReaderApiSyncTransport(api, isCurrent), isCurrent)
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
