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
    fun syncStatus(): SyncStatusResponse? = null
}

interface SyncBookStore {
    fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef?
    fun loadSpine(bookId: String): List<SpineItem>
    fun loadChapterBlocks(bookId: String, spineIndex: Int): List<ReaderBlock>

    fun getLastServerSeq(): Long
    fun setLastServerSeq(seq: Long)
    fun getLastServerSeq(logScope: String): Long = getLastServerSeq()
    fun setLastServerSeq(logScope: String, seq: Long) = setLastServerSeq(seq)
    fun getLastServerGeneration(logScope: String): Long? = null
    fun setLastServerGeneration(logScope: String, generation: Long) = Unit
    fun getLastServerEventId(logScope: String): String? = null
    fun setLastServerEventId(logScope: String, eventId: String?) = Unit

    fun enqueueOutbox(event: SyncOutboxEvent)
    fun listOutbox(limit: Int = 64): List<SyncOutboxEvent>
    fun listOutbox(limit: Int, destinationScope: String): List<SyncOutboxEvent> =
        listOutbox(limit).filter { it.destinationScope == destinationScope }
    fun removeOutbox(eventId: String)
    fun removeUnsubmittedOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String) {
        for (stale in listOutbox(256, destinationScope).filter { it.entityType == entityType && it.syncId == syncId && !it.submitted }) {
            removeOutbox(stale.eventId)
        }
    }
    fun markOutboxSubmitted(eventId: String, baseRevision: Long? = null) = Unit
    fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String): Boolean
    fun hasPendingOutboxFor(entityType: SyncEntityType, syncId: String, destinationScope: String): Boolean =
        hasPendingOutboxFor(entityType, syncId)

    fun saveDeferredEvent(logScope: String, event: SyncRemoteEvent) = Unit
    fun listDeferredEventsForBook(logScope: String, bookSha256: String?, editionGroupId: String): List<SyncRemoteEvent> = emptyList()
    fun removeDeferredEvent(logScope: String, serverSeq: Long, eventId: String) = Unit
    fun listDeferredEventsForScope(logScope: String): List<SyncRemoteEvent> = emptyList()
    fun resetScopeRevisionsOnRollback(logScope: String) = Unit

    fun recordConflict(conflict: SyncConflictRecord): Long
    fun listUnresolvedConflicts(): List<SyncConflictRecord>
    fun markConflictResolved(conflictId: Long)

    fun getBookProgress(bookId: String): Pair<Int, Int>
    fun getBookPositionRevision(bookId: String): Long
    fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long = getBookPositionRevision(bookId)
    fun getPositionRevisionForSyncId(bookId: String, syncId: String, logScope: String): Long =
        getPositionRevisionForSyncId(bookId, syncId)
    fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?)
    fun updatePositionRevisionForSyncId(bookId: String, syncId: String, revision: Long, locatorJson: String?) =
        updatePositionRevision(bookId, revision, locatorJson)
    fun updatePositionRevisionForSyncId(
        bookId: String,
        syncId: String,
        revision: Long,
        locatorJson: String?,
        logScope: String,
    ) = updatePositionRevisionForSyncId(bookId, syncId, revision, locatorJson)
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
    fun hasSyncedAnnotation(syncId: String): Boolean = getAnnotationRevision(syncId) > 0L
    fun findUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation> = emptyList()
    fun bindUnlinkedAnnotation(
        annotationId: Long,
        syncId: String,
        locatorJson: String?,
        revision: Long,
        updatedAtMs: Long,
    ) = Unit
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
}

internal class ReaderApiSyncTransport(
    private val api: ReaderApiV1,
    private val maySync: () -> Boolean,
) : SyncTransport {
    override fun pushEvents(bodyJson: String): SyncPushResponse =
        api.pushSyncEvents(bodyJson, maySync = maySync)

    override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse =
        api.pullSyncEvents(sinceSeq, limit, maySync = maySync)

    override fun syncStatus(): SyncStatusResponse? =
        runCatching { api.syncStatus(maySync = maySync) }.getOrNull()
}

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
    override fun getLastServerGeneration(logScope: String): Long? =
        SyncLocalStore.getLastServerGeneration(bookDb.readableDatabase, logScope)
    override fun setLastServerGeneration(logScope: String, generation: Long) =
        SyncLocalStore.setLastServerGeneration(bookDb.writableDatabase, generation, logScope)
    override fun getLastServerEventId(logScope: String): String? =
        SyncLocalStore.getLastServerEventId(bookDb.readableDatabase, logScope)
    override fun setLastServerEventId(logScope: String, eventId: String?) =
        SyncLocalStore.setLastServerEventId(bookDb.writableDatabase, eventId, logScope)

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
    override fun listDeferredEventsForScope(logScope: String): List<SyncRemoteEvent> =
        SyncLocalStore.listDeferredEventsForScope(bookDb.readableDatabase, logScope)
    override fun resetScopeRevisionsOnRollback(logScope: String) =
        SyncLocalStore.resetScopeRevisionsOnRollback(bookDb.writableDatabase, logScope)

    override fun recordConflict(conflict: SyncConflictRecord): Long =
        SyncLocalStore.recordConflict(bookDb.writableDatabase, conflict)
    override fun listUnresolvedConflicts(): List<SyncConflictRecord> =
        SyncLocalStore.listUnresolvedConflicts(bookDb.readableDatabase)
    override fun markConflictResolved(conflictId: Long) =
        SyncLocalStore.markConflictResolved(bookDb.writableDatabase, conflictId)

    override fun getBookProgress(bookId: String): Pair<Int, Int> {
        val b = bookDb.getBook(bookId) ?: return 0 to 0
        return b.lastChapterIndex to b.lastBlockIndex
    }

    override fun getBookPositionRevision(bookId: String): Long =
        SyncLocalStore.getBookPositionSyncRevision(bookDb.readableDatabase, bookId)

    override fun getPositionRevisionForSyncId(bookId: String, syncId: String): Long =
        SyncLocalStore.getPositionRevisionForSyncId(bookDb.readableDatabase, syncId)

    override fun getPositionRevisionForSyncId(bookId: String, syncId: String, logScope: String): Long =
        SyncLocalStore.getPositionRevisionForSyncId(bookDb.readableDatabase, syncId, logScope)

    override fun updatePositionRevision(bookId: String, revision: Long, locatorJson: String?) =
        SyncLocalStore.updateBookPositionSyncRevision(bookDb.writableDatabase, bookId, revision, locatorJson)

    override fun updatePositionRevisionForSyncId(
        bookId: String,
        syncId: String,
        revision: Long,
        locatorJson: String?,
    ) = SyncLocalStore.updatePositionRevisionForSyncId(bookDb.writableDatabase, bookId, syncId, revision, locatorJson)

    override fun updatePositionRevisionForSyncId(
        bookId: String,
        syncId: String,
        revision: Long,
        locatorJson: String?,
        logScope: String,
    ) = SyncLocalStore.updatePositionRevisionForSyncId(bookDb.writableDatabase, bookId, syncId, revision, locatorJson, logScope)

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
    fun queuePositionUpdate(
        book: SyncBookRef,
        spineIndex: Int,
        blockIndex: Int,
        locator: PublicationLocator? = null,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
    ): SyncOutboxEvent {
        val scope = logScopeProvider().ifBlank { "default" }
        val group = book.editionGroupId
        val syncId = SyncWireCodec.positionSyncId(group)
        val baseRev = store.getPositionRevisionForSyncId(book.bookId, syncId, scope)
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
    ): SyncOutboxEvent {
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
            destinationScope = logScopeProvider().ifBlank { "default" },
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
    ): SyncOutboxEvent {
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
            destinationScope = logScopeProvider().ifBlank { "default" },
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
    ): SyncOutboxEvent {
        val scope = logScopeProvider().ifBlank { "default" }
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
        // R463: Atomically coalesce all unsubmitted local annotation mutations for the same
        // syncId & destination scope while preserving any already-submitted event verbatim.
        store.removeUnsubmittedOutboxFor(SyncEntityType.ANNOTATION, syncId, scope)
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
    ): SyncOutboxEvent {
        val scope = logScopeProvider().ifBlank { "default" }
        // R463: Atomically replace all unsubmitted annotation edits/deletes for the same syncId &
        // scope while keeping any already-submitted event intact for duplicate recovery.
        store.removeUnsubmittedOutboxFor(SyncEntityType.ANNOTATION, syncId, scope)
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

    fun syncNow(): SyncRunResult {
        val transport = transportProvider() ?: return SyncRunResult.Disabled
        val activeScope = logScopeProvider().ifBlank { "default" }
        var pushed = 0
        var applied = 0
        var duplicates = 0
        var conflicts = 0
        var pulled = 0
        var latestSeq = store.getLastServerSeq(activeScope)
        var pushError: String? = null
        val pushedRevisions = HashMap<Pair<SyncEntityType, String>, Long>()
        val conflictedEntities = HashSet<Pair<SyncEntityType, String>>()

        // R437: Check server latestSeq BEFORE pushing so a rolled-back server resets this scope's
        // cursor & stale revisions before outbox events are pushed.
        // Note: server `generation` increments on every normal event, so never reset on generation change alone.
        var preflightStatus: SyncServerStatus? = null
        var rollbackResetDone = false
        val initialCursor = store.getLastServerSeq(activeScope)
        if (initialCursor > 0L) {
            preflightStatus = runCatching { transport.syncStatus() }.getOrNull()
            if (preflightStatus != null && preflightStatus.latestSeq < initialCursor) {
                rollbackResetDone = true
                if (logScopeProvider().ifBlank { "default" } == activeScope) {
                    store.setLastServerSeq(activeScope, 0L)
                    store.setLastServerEventId(activeScope, null)
                    store.resetScopeRevisionsOnRollback(activeScope)
                }
            }
        }

        // R438: Isolate push and pull failures so a transient server write failure still allows
        // pulling committed remote updates while preserving pending outbox entries.
        try {
            // R334 & R357: Pack destination-scoped push batches by BOTH count (64) AND UTF-8 byte budget (262,144).
            val maxPushRequestBytes = 262_144
            while (true) {
                if (logScopeProvider().ifBlank { "default" } != activeScope) break
                val candidates = store.listOutbox(64, activeScope)
                    .filter { (it.entityType to it.syncId) !in conflictedEntities }
                if (candidates.isEmpty()) break
                val batch = ArrayList<SyncOutboxEvent>(candidates.size)
                val seenEntityKeys = HashSet<Pair<SyncEntityType, String>>()
                for (rawEv in candidates) {
                    // R414 & R463: If an earlier mutation for the same (entityType, syncId) is
                    // already in this batch (e.g. a submitted retry awaiting duplicate recovery),
                    // flush it first so its acknowledged revision updates before the successor pushes.
                    val entityKey = rawEv.entityType to rawEv.syncId
                    if (!seenEntityKeys.add(entityKey)) {
                        break
                    }
                    val ev = if (!rawEv.submitted) {
                        val ownCausalRev = pushedRevisions[entityKey] ?: 0L
                        val latestRev = when (rawEv.entityType) {
                            SyncEntityType.POSITION -> maxOf(
                                ownCausalRev,
                                store.getPositionRevisionForSyncId(rawEv.bookId, rawEv.syncId, activeScope),
                            )
                            SyncEntityType.ANNOTATION -> maxOf(
                                ownCausalRev,
                                store.getAnnotationRevision(rawEv.syncId),
                                store.getDeletedEntityRevision(SyncEntityType.ANNOTATION, rawEv.syncId),
                            )
                            SyncEntityType.BOOKMARK -> maxOf(
                                ownCausalRev,
                                store.getBookmarkRevision(rawEv.syncId),
                                store.getDeletedEntityRevision(SyncEntityType.BOOKMARK, rawEv.syncId),
                            )
                        }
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

                var progressed = 0
                for (res in resp.results) {
                    val orig = batchById[res.eventId] ?: continue
                    when (res.status) {
                        "applied", "duplicate" -> {
                            if (res.status == "applied") applied++ else duplicates++
                            pushedRevisions[orig.entityType to orig.syncId] = res.revision
                            updateLocalRevisionAfterPush(orig, res.revision)
                            store.removeOutbox(orig.eventId)
                            progressed++
                        }
                        "conflict" -> {
                            conflicts++
                            conflictedEntities.add(orig.entityType to orig.syncId)
                            handlePushConflict(orig, res)
                            store.removeOutbox(orig.eventId)
                            progressed++
                        }
                        else -> {
                            store.removeOutbox(orig.eventId)
                            progressed++
                        }
                    }
                }
                if (progressed == 0) break
            }
        } catch (e: IOException) {
            pushError = e.message ?: "network_error"
        }

        try {
            var cursor = store.getLastServerSeq(activeScope)
            var savedEventId = store.getLastServerEventId(activeScope)
            val status = preflightStatus ?: transport.syncStatus()
            if (!rollbackResetDone && status != null && cursor > 0L && status.latestSeq < cursor) {
                cursor = 0L
                savedEventId = null
                rollbackResetDone = true
                if (logScopeProvider().ifBlank { "default" } == activeScope) {
                    store.setLastServerSeq(activeScope, 0L)
                    store.setLastServerEventId(activeScope, null)
                    store.resetScopeRevisionsOnRollback(activeScope)
                }
            }

            var firstPage = true
            while (true) {
                if (logScopeProvider().ifBlank { "default" } != activeScope) break
                val checkingAnchor = firstPage && !rollbackResetDone && cursor > 0L && savedEventId != null
                val requestSince = if (checkingAnchor) (cursor - 1L).coerceAtLeast(0L) else cursor
                val pull = transport.pullEvents(requestSince, 100)
                if (logScopeProvider().ifBlank { "default" } != activeScope) break
                firstPage = false

                // R437: Detect restored/rolled-back server logs via either latestSeq < cursor or
                // a missing/mismatched eventId at the previously observed cursor sequence.
                if (!rollbackResetDone && cursor > 0L) {
                    val seqRolledBack = pull.latestSeq < cursor
                    val anchorDiverged = checkingAnchor &&
                        pull.events.none { it.serverSeq == cursor && it.eventId == savedEventId }
                    if (seqRolledBack || anchorDiverged) {
                        cursor = 0L
                        savedEventId = null
                        rollbackResetDone = true
                        if (logScopeProvider().ifBlank { "default" } == activeScope) {
                            store.setLastServerSeq(activeScope, 0L)
                            store.setLastServerEventId(activeScope, null)
                            store.resetScopeRevisionsOnRollback(activeScope)
                        }
                        continue
                    }
                }

                var pageMaxSeq = cursor
                var pageMaxEventId = savedEventId
                for (ev in pull.events) {
                    if (checkingAnchor && ev.serverSeq <= cursor) {
                        continue
                    }
                    if (ev.serverSeq > pageMaxSeq) {
                        pageMaxSeq = ev.serverSeq
                        pageMaxEventId = ev.eventId
                    }
                    if (ev.deviceId == deviceId) continue
                    pulled++
                    val conflictCreated = applyRemoteEvent(ev, activeScope, allowDefer = true)
                    if (conflictCreated) conflicts++
                }
                // R333 & R343: Advance per-source cursor ONLY through events received on this page!
                cursor = pageMaxSeq
                if (!pull.hasMore && pull.latestSeq > cursor) {
                    cursor = pull.latestSeq
                    pageMaxEventId = null
                }
                savedEventId = pageMaxEventId
                if (logScopeProvider().ifBlank { "default" } == activeScope) {
                    store.setLastServerSeq(activeScope, cursor)
                    store.setLastServerEventId(activeScope, savedEventId)
                }
                latestSeq = maxOf(latestSeq, cursor)
                if (!pull.hasMore || pull.events.isEmpty()) break
            }
            if (status != null && logScopeProvider().ifBlank { "default" } == activeScope) {
                store.setLastServerGeneration(activeScope, status.generation)
            }
            // R435 & R438: Catch-up replay of deferred events for already-available books whose
            // entities no longer have pending local outbox mutations.
            if (logScopeProvider().ifBlank { "default" } == activeScope) {
                for (deferredEv in store.listDeferredEventsForScope(activeScope)) {
                    if (deferredEv.deviceId == deviceId) {
                        store.removeDeferredEvent(activeScope, deferredEv.serverSeq, deferredEv.eventId)
                        continue
                    }
                    if (store.findBookForSync(deferredEv.bookSha256, deferredEv.editionGroupId) == null) continue
                    if (store.hasPendingOutboxFor(deferredEv.entityType, deferredEv.syncId, activeScope)) continue
                    val conflictCreated = applyRemoteEvent(deferredEv, activeScope, allowDefer = false)
                    if (conflictCreated) conflicts++
                    store.removeDeferredEvent(activeScope, deferredEv.serverSeq, deferredEv.eventId)
                }
            }
        } catch (e: IOException) {
            return SyncRunResult.Offline(e.message ?: pushError ?: "network_error", pulled, conflicts, latestSeq)
        }

        if (pushError != null) {
            return SyncRunResult.Offline(pushError, pulled, conflicts, latestSeq)
        }
        return SyncRunResult.Synced(pushed, applied, duplicates, conflicts, pulled, latestSeq)
    }

    @Suppress("UNCHECKED_CAST")
    fun resolveConflict(conflict: SyncConflictRecord, resolution: SyncConflictResolution, nowMs: Long = System.currentTimeMillis()) {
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
                    store.updatePositionRevisionForSyncId(
                        conflict.bookId,
                        conflict.syncId,
                        conflict.serverRevision,
                        resolved.remappedLocatorJson,
                        targetScope,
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
                                ),
                            )
                        } else {
                            val resolved = resolveLocatorFromPayload(conflict.bookId, bookSha, payload)
                            val kind = AnnotationKind.fromCode(payload["kind"] as? String)
                            val color = (payload["colorHex"] as? String) ?: "#FDE047"
                            val note = (payload["noteText"] as? String).orEmpty()
                            val quote = (payload["quote"] as? String).orEmpty()
                            store.upsertSyncedAnnotation(
                                conflict.syncId, conflict.bookId, kind, color, note, quote,
                                resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                                resolved.remappedLocatorJson, conflict.serverRevision, nowMs,
                            )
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
                                    payloadJson = SyncWireCodec.encodeAnnotationPayload(
                                        kind.code, color, note, quote,
                                        resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                                        resolved.remappedLocatorJson,
                                    ),
                                    clientUpdatedAtMs = nowMs,
                                ),
                            )
                        }
                    }
                    SyncConflictResolution.KEEP_BOTH -> {
                        val newSyncId = "ann-" + UUID.randomUUID().toString()
                        val resolved = resolveLocatorFromPayload(conflict.bookId, bookSha, payload)
                        val kind = AnnotationKind.fromCode(payload["kind"] as? String)
                        val color = (payload["colorHex"] as? String) ?: "#FDE047"
                        val note = (payload["noteText"] as? String).orEmpty()
                        val quote = (payload["quote"] as? String).orEmpty()
                        store.upsertSyncedAnnotation(
                            newSyncId, conflict.bookId, kind, color, note, quote,
                            resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                            resolved.remappedLocatorJson, 0L, nowMs,
                        )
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
                                payloadJson = SyncWireCodec.encodeAnnotationPayload(
                                    kind.code, color, note, quote,
                                    resolved.spineIndex, resolved.blockIndex, resolved.startOffset, resolved.endOffset,
                                    resolved.remappedLocatorJson,
                                ),
                                clientUpdatedAtMs = nowMs,
                            ),
                        )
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
                store.updatePositionRevisionForSyncId(
                    orig.bookId, orig.syncId, newRevision, locJson, orig.destinationScope,
                )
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
        store.recordConflict(
            SyncConflictRecord(
                entityType = orig.entityType,
                syncId = orig.syncId,
                bookId = orig.bookId,
                localJson = localEnvelope,
                remoteJson = res.serverEntityJson ?: "{}",
                remoteDeviceLabel = remoteDeviceLabel,
                remoteUpdatedAtMs = remoteUpdatedAtMs,
                serverRevision = res.revision,
            ),
        )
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
                // R450: Ignore stale or already-acknowledged position revisions for this scope
                // before comparing coordinates or recording conflicts.
                val knownRev = store.getPositionRevisionForSyncId(book.bookId, ev.syncId, logScope)
                if (ev.revision <= knownRev) return false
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
                        ),
                    )
                    true
                } else {
                    store.applyRemotePosition(
                        book.bookId, resolved.spineIndex, resolved.blockIndex,
                        ev.revision, resolved.remappedLocatorJson, ev.clientUpdatedAtMs,
                    )
                    store.updatePositionRevisionForSyncId(
                        book.bookId, ev.syncId, ev.revision, resolved.remappedLocatorJson, logScope,
                    )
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
                // R438: Preserve local pending outbox writes and defer newer remote event for catch-up replay.
                if (store.hasPendingOutboxFor(SyncEntityType.BOOKMARK, ev.syncId, logScope)) {
                    if (allowDefer) store.saveDeferredEvent(logScope, ev)
                    return false
                }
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
                // R438 / R463: Preserve local pending outbox writes and defer newer remote event for catch-up replay.
                if (store.hasPendingOutboxFor(SyncEntityType.ANNOTATION, ev.syncId, logScope)) {
                    if (allowDefer) store.saveDeferredEvent(logScope, ev)
                    return false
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
            return ReaderSyncCoordinator(
                deviceId = deviceId,
                deviceLabel = label,
                store = SqliteSyncBookStore(bookDb),
                logScopeProvider = {
                    val ep = settings.forSync() ?: return@ReaderSyncCoordinator "default"
                    val syncCap = settings.overview()?.sync
                    computeLogScope(
                        ep.origin.address,
                        syncCap?.ownerScope ?: "default",
                        syncCap?.ownerId,
                    )
                },
                transportProvider = {
                    val endpoint = settings.forSync() ?: return@ReaderSyncCoordinator null
                    val api = ReaderApiV1(endpoint.origin, endpoint.token, context.applicationContext, endpoint.confirmedPlainLan)
                    ReaderApiSyncTransport(api) { settings.isSyncAllowed(endpoint) }
                },
            )
        }
    }
}
