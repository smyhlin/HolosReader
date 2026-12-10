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
    fun verifiedOwnerMatches(): Boolean = true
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
    fun <T> inTransaction(block: () -> T): T = block()
    fun savePullCheckpoint(logScope: String, seq: Long, eventId: String) {
        setLastServerSeq(logScope, seq)
        setLastServerEventId(logScope, eventId)
    }
    fun getPushAnchor(logScope: String): Pair<Long, String>? = null
    fun savePushAnchor(logScope: String, seq: Long, eventId: String) = Unit
    fun isLegacyCheckpoint(logScope: String): Boolean = false
    fun isRecoveryPaused(logScope: String): Boolean = false
    fun setRecoveryPaused(logScope: String, paused: Boolean) = Unit
    fun rebuildThrough(logScope: String): Long? = null
    fun startLogRebuild(logScope: String, archivePending: Boolean, divergent: Boolean = false): Boolean = false
    fun finishLogRebuild(logScope: String) = Unit
    fun listParkedOutbox(logScope: String): List<SyncOutboxEvent> = emptyList()
    fun parkOutbox(eventId: String) = Unit
    fun hasParkedOutboxFor(type: SyncEntityType, syncId: String, logScope: String): Boolean = false

    fun outboxForEntity(event: SyncOutboxEvent): List<SyncOutboxEvent> =
        listOutbox(256, event.destinationScope).filter { it.entityType == event.entityType && it.syncId == event.syncId }
    fun rebaseUnsubmittedOutbox(event: SyncOutboxEvent, revision: Long) {
        removeOutbox(event.eventId)
        enqueueOutbox(event.copy(baseRevision = revision))
    }
    fun blockingConflictId(type: SyncEntityType, syncId: String, scope: String): Long? =
        listUnresolvedConflicts().firstOrNull {
            it.blocksPush && it.destinationScope == scope && it.entityType == type && it.syncId == syncId
        }?.id
    fun updateConflictLocalIntent(conflictId: Long, localJson: String) {
        val conflict = listUnresolvedConflicts().firstOrNull { it.id == conflictId } ?: return
        markConflictResolved(conflictId)
        recordConflict(conflict.copy(id = 0L, localJson = localJson))
    }

    fun ensureScopedEntityId(type: SyncEntityType, localId: Long, scope: String): String? =
        when (type) {
            SyncEntityType.ANNOTATION -> ensureAnnotationSyncId(localId).first
            SyncEntityType.BOOKMARK -> ensureBookmarkSyncId(localId).first
            SyncEntityType.POSITION -> error("Positions have no local sync binding")
        }

    fun getEntityRevision(type: SyncEntityType, bookId: String, syncId: String, scope: String): Long =
        when (type) {
            SyncEntityType.POSITION -> getPositionRevisionForSyncId(bookId, syncId, scope)
            SyncEntityType.ANNOTATION -> maxOf(getAnnotationRevision(syncId), getDeletedEntityRevision(type, syncId))
            SyncEntityType.BOOKMARK -> maxOf(getBookmarkRevision(syncId), getDeletedEntityRevision(type, syncId))
        }

    fun recordEntityRevision(
        type: SyncEntityType,
        bookId: String?,
        syncId: String,
        scope: String,
        revision: Long,
        op: SyncOp,
    ) {
        if (revision <= getEntityRevision(type, bookId.orEmpty(), syncId, scope)) return
        if (op == SyncOp.DELETE) {
            recordDeletedEntityRevision(type, syncId, revision)
        } else when (type) {
            SyncEntityType.POSITION -> bookId?.let { updatePositionRevisionForSyncId(it, syncId, revision, null, scope) }
            SyncEntityType.ANNOTATION -> updateAnnotationRevision(syncId, revision)
            SyncEntityType.BOOKMARK -> updateBookmarkRevision(syncId, revision)
        }
    }

    fun deleteScopedEntity(type: SyncEntityType, syncId: String, scope: String) {
        when (type) {
            SyncEntityType.ANNOTATION -> deleteSyncedAnnotation(syncId)
            SyncEntityType.BOOKMARK -> deleteSyncedBookmark(syncId)
            SyncEntityType.POSITION -> Unit
        }
    }

    fun upsertScopedBookmark(
        scope: String, syncId: String, bookId: String, chapterIndex: Int, blockIndex: Int, excerpt: String,
        locatorJson: String?, revision: Long, createdAtMs: Long,
    ) = upsertSyncedBookmark(syncId, bookId, chapterIndex, blockIndex, excerpt, locatorJson, revision, createdAtMs)

    fun upsertScopedAnnotation(
        scope: String, syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String,
        quote: String, spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?,
        revision: Long, updatedAtMs: Long,
    ) = upsertSyncedAnnotation(
        syncId, bookId, kind, colorHex, noteText, quote, spineIndex, blockIndex, startOffset, endOffset,
        locatorJson, revision, updatedAtMs,
    )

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
    private val expectedOwner: String,
    private val maySync: () -> Boolean,
) : SyncTransport {
    override fun pushEvents(bodyJson: String): SyncPushResponse =
        api.pushSyncEvents(bodyJson, maySync = maySync)

    override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse =
        api.pullSyncEvents(sinceSeq, limit, maySync = maySync)

    override fun verifiedOwnerMatches(): Boolean = api.syncStatus(maySync = maySync).ownerId == expectedOwner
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
    override fun <T> inTransaction(block: () -> T): T = SyncLocalStore.inTransaction(bookDb.writableDatabase, block)
    override fun savePullCheckpoint(logScope: String, seq: Long, eventId: String) =
        SyncLocalStore.savePullCheckpoint(bookDb.writableDatabase, logScope, seq, eventId)
    override fun getPushAnchor(logScope: String): Pair<Long, String>? =
        SyncLocalStore.getPushAnchor(bookDb.readableDatabase, logScope)
    override fun savePushAnchor(logScope: String, seq: Long, eventId: String) =
        SyncLocalStore.savePushAnchor(bookDb.writableDatabase, logScope, seq, eventId)
    override fun isLegacyCheckpoint(logScope: String): Boolean =
        SyncLocalStore.hasUnverifiedBaseline(bookDb.readableDatabase, logScope)
    override fun isRecoveryPaused(logScope: String): Boolean =
        SyncLocalStore.getState(bookDb.readableDatabase, "log_recovery:$logScope") == "1"
    override fun setRecoveryPaused(logScope: String, paused: Boolean) {
        if (paused != isRecoveryPaused(logScope)) {
            SyncLocalStore.setState(bookDb.writableDatabase, "log_recovery:$logScope", if (paused) "1" else "0")
        }
    }

    override fun rebuildThrough(logScope: String): Long? =
        SyncLocalStore.rebuildThrough(bookDb.readableDatabase, logScope)
    override fun startLogRebuild(logScope: String, archivePending: Boolean, divergent: Boolean): Boolean =
        SyncLocalStore.startLogRebuild(bookDb.writableDatabase, logScope, archivePending, divergent)
    override fun finishLogRebuild(logScope: String) =
        SyncLocalStore.finishLogRebuild(bookDb.writableDatabase, logScope)
    override fun listParkedOutbox(logScope: String): List<SyncOutboxEvent> =
        SyncLocalStore.listParkedOutbox(bookDb.readableDatabase, logScope)
    override fun parkOutbox(eventId: String) =
        SyncLocalStore.parkOutbox(bookDb.writableDatabase, eventId)
    override fun hasParkedOutboxFor(type: SyncEntityType, syncId: String, logScope: String): Boolean =
        SyncLocalStore.hasParkedOutboxFor(bookDb.readableDatabase, type, syncId, logScope)

    override fun outboxForEntity(event: SyncOutboxEvent): List<SyncOutboxEvent> =
        SyncLocalStore.outboxForEntity(bookDb.readableDatabase, event)
    override fun rebaseUnsubmittedOutbox(event: SyncOutboxEvent, revision: Long) =
        SyncLocalStore.rebaseUnsubmittedOutbox(bookDb.writableDatabase, event.eventId, revision)
    override fun blockingConflictId(type: SyncEntityType, syncId: String, scope: String): Long? =
        SyncLocalStore.blockingConflictId(bookDb.readableDatabase, type, syncId, scope)
    override fun updateConflictLocalIntent(conflictId: Long, localJson: String) =
        SyncLocalStore.updateConflictLocalIntent(bookDb.writableDatabase, conflictId, localJson)

    override fun ensureScopedEntityId(type: SyncEntityType, localId: Long, scope: String): String? =
        SyncLocalStore.ensureScopedEntityId(bookDb.writableDatabase, type, localId, scope)
    override fun getEntityRevision(type: SyncEntityType, bookId: String, syncId: String, scope: String): Long =
        if (type == SyncEntityType.POSITION) getPositionRevisionForSyncId(bookId, syncId, scope)
        else SyncLocalStore.getScopedEntityRevision(bookDb.readableDatabase, type, syncId, scope)

    override fun recordEntityRevision(
        type: SyncEntityType,
        bookId: String?,
        syncId: String,
        scope: String,
        revision: Long,
        op: SyncOp,
    ) {
        val db = bookDb.writableDatabase
        if (type == SyncEntityType.POSITION) {
            SyncLocalStore.recordScopedPositionRevision(db, syncId, revision, scope)
        } else {
            if (revision < SyncLocalStore.getScopedEntityRevision(db, type, syncId, scope)) return
            SyncLocalStore.recordScopedEntityRevision(db, type, syncId, scope, revision, op == SyncOp.DELETE)
            if (op == SyncOp.UPSERT) SyncLocalStore.acknowledgeScopedRow(db, type, syncId, scope, revision)
        }
    }

    override fun deleteScopedEntity(type: SyncEntityType, syncId: String, scope: String) {
        val db = bookDb.writableDatabase
        when (type) {
            SyncEntityType.ANNOTATION -> SyncLocalStore.deleteAnnotationBySyncId(db, syncId, scope)
            SyncEntityType.BOOKMARK -> SyncLocalStore.deleteBookmarkBySyncId(db, syncId, scope)
            SyncEntityType.POSITION -> Unit
        }
    }

    override fun upsertScopedBookmark(
        scope: String, syncId: String, bookId: String, chapterIndex: Int, blockIndex: Int, excerpt: String,
        locatorJson: String?, revision: Long, createdAtMs: Long,
    ) {
        SyncLocalStore.upsertBookmarkBySyncId(
            bookDb.writableDatabase, syncId, bookId, chapterIndex, blockIndex, excerpt, locatorJson, revision, createdAtMs, scope,
        )
    }

    override fun upsertScopedAnnotation(
        scope: String, syncId: String, bookId: String, kind: AnnotationKind, colorHex: String, noteText: String,
        quote: String, spineIndex: Int, blockIndex: Int, startOffset: Int, endOffset: Int, locatorJson: String?,
        revision: Long, updatedAtMs: Long,
    ) {
        SyncLocalStore.upsertAnnotationBySyncId(
            bookDb.writableDatabase, syncId, bookId, kind, colorHex, noteText, quote, spineIndex, blockIndex, startOffset,
            endOffset, locatorJson, revision, updatedAtMs, scope,
        )
    }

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
    private val maySync: () -> Boolean = { true },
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
        return queueEvent(ev)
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
    ): SyncOutboxEvent = store.inTransaction {
        val scope = logScopeProvider().ifBlank { "default" }
        val syncId = store.ensureScopedEntityId(SyncEntityType.BOOKMARK, bookmarkId, scope)
            ?: throw IllegalStateException("Bookmark is not bound to this reading-sync destination")
        val baseRev = store.getEntityRevision(SyncEntityType.BOOKMARK, book.bookId, syncId, scope)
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
        queueEvent(ev)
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
        return queueEvent(ev)
    }

    fun queueAnnotationUpsert(
        book: SyncBookRef,
        annotation: BookAnnotation,
        locator: PublicationLocator? = annotation.locator(),
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
    ): SyncOutboxEvent = store.inTransaction {
        val scope = logScopeProvider().ifBlank { "default" }
        val syncId = store.ensureScopedEntityId(SyncEntityType.ANNOTATION, annotation.id, scope)
            ?: throw IllegalStateException("Annotation is not bound to this reading-sync destination")
        val baseRev = store.getEntityRevision(SyncEntityType.ANNOTATION, book.bookId, syncId, scope)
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
        queueEvent(ev)
    }

    fun queueAnnotationDelete(
        book: SyncBookRef,
        syncId: String,
        baseRevision: Long,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
    ): SyncOutboxEvent {
        val scope = logScopeProvider().ifBlank { "default" }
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
        return queueEvent(ev)
    }

    private fun queueEvent(event: SyncOutboxEvent): SyncOutboxEvent = store.inTransaction {
        val blocker = store.blockingConflictId(event.entityType, event.syncId, event.destinationScope)
        if (blocker != null) {
            store.updateConflictLocalIntent(blocker, localEnvelope(event))
        } else {
            // Only unsubmitted writes may be replaced. A submitted event must retain its wire bytes.
            store.removeUnsubmittedOutboxFor(event.entityType, event.syncId, event.destinationScope)
            store.enqueueOutbox(event)
            if (store.rebuildThrough(event.destinationScope) != null) store.parkOutbox(event.eventId)
        }
        event
    }

    /**
     * R337: Replay durably deferred sync events for a book imported after an earlier pull.
     */
    fun reconcileDeferredEventsForBook(book: SyncBookRef): Int {
        val scope = logScopeProvider().ifBlank { "default" }
        if (!scopeIsActive(scope) || store.isLegacyCheckpoint(scope) ||
            store.isRecoveryPaused(scope) || store.rebuildThrough(scope) != null
        ) return 0
        return replayDeferred(scope, store.listDeferredEventsForBook(scope, book.contentSha256, book.editionGroupId)).first
    }

    fun syncNow(): SyncRunResult = syncNow(archiveLegacyPending = false)

    internal fun recoverLog(): SyncRunResult = syncNow(archiveLegacyPending = true)

    private fun syncNow(archiveLegacyPending: Boolean, mayRebuildDivergent: Boolean = archiveLegacyPending): SyncRunResult {
        val transport = transportProvider() ?: return SyncRunResult.Disabled
        val scope = logScopeProvider().ifBlank { "default" }
        var cursor = store.getLastServerSeq(scope)
        var latestSeq = cursor
        var pushed = 0
        var applied = 0
        var duplicates = 0
        var conflicts = 0
        var pulled = 0
        var pushError: String? = null

        try {
            if (!transport.verifiedOwnerMatches()) {
                return SyncRunResult.RecoveryRequired(
                    "The server no longer identifies this reading-sync account. Verify the server and sign in again. Pending changes remain on this device.",
                )
            }
        } catch (e: IOException) {
            return SyncRunResult.Offline(e.message ?: "Could not verify the reading-sync account", latestSeq = latestSeq)
        }
        if (!scopeIsActive(scope)) return SyncRunResult.Disabled

        // An old sequence alone doesn't identify a history. A complete authenticated replay
        // establishes the new baseline, and any writes with unverifiable bases require review.
        if (store.isLegacyCheckpoint(scope)) {
            if (!store.startLogRebuild(scope, archiveLegacyPending)) {
                return SyncRunResult.RecoveryRequired(
                    "Reading sync needs to verify its history. Open Narration server → Recover reading sync " +
                        "to download the current history and review your pending changes before sending them.",
                )
            }
            cursor = 0L
            latestSeq = 0L
        }
        val historicalThrough = store.rebuildThrough(scope)
        try {
            val pullAnchor = store.getLastServerEventId(scope)?.let { cursor to it }
            val pushAnchor = store.getPushAnchor(scope)?.takeIf { it.first > cursor }
            for ((seq, eventId) in listOfNotNull(pullAnchor, pushAnchor)) {
                val page = transport.pullEvents(seq - 1L, 1)
                if (!scopeIsActive(scope)) return SyncRunResult.Disabled
                if (page.latestSeq < seq || page.events.none { it.serverSeq == seq && it.eventId == eventId }) {
                    if (mayRebuildDivergent && store.startLogRebuild(scope, archivePending = true, divergent = true)) {
                        return syncNow(archiveLegacyPending = true, mayRebuildDivergent = false)
                    }
                    return rolledBack(scope)
                }
            }
        } catch (e: IOException) {
            return SyncRunResult.Offline(e.message ?: "Could not verify the reading-sync log", latestSeq = latestSeq)
        }
        if (mayRebuildDivergent && store.isRecoveryPaused(scope) &&
            store.startLogRebuild(scope, archivePending = true, divergent = true)
        ) return syncNow(archiveLegacyPending = true, mayRebuildDivergent = false)
        store.setRecoveryPaused(scope, false)

        try {
            while (!archiveLegacyPending && historicalThrough == null && scopeIsActive(scope)) {
                val (batch, body) = preparePushBatch(scope) ?: break
                val resp = transport.pushEvents(body)
                if (!scopeIsActive(scope)) return SyncRunResult.Disabled
                pushed += batch.size
                latestSeq = maxOf(latestSeq, resp.latestSeq)

                val byId = resp.results.associateBy { it.eventId }
                var incomplete = false
                for (event in batch) {
                    val result = byId[event.eventId]
                    if (result == null || result.entityType != event.entityType || result.syncId != event.syncId) {
                        incomplete = true
                        continue
                    }
                    when (result.status) {
                        "applied", "duplicate" -> {
                            if (result.serverSeq <= 0L || result.revision != event.baseRevision + 1L) {
                                incomplete = true
                                continue
                            }
                            store.inTransaction {
                                acknowledgePush(event, result)
                            }
                            if (result.status == "applied") applied++ else duplicates++
                        }
                        "conflict" -> {
                            val reviewRecorded = store.inTransaction {
                                val chain = store.outboxForEntity(event)
                                if (chain.any { it.eventId != event.eventId && it.submitted }) return@inTransaction false
                                val latest = chain.lastOrNull() ?: event
                                handlePushConflict(latest, result, preserveVisibleLocal = latest.eventId != event.eventId)
                                for (pending in chain) store.removeOutbox(pending.eventId)
                                true
                            }
                            if (!reviewRecorded) {
                                store.setRecoveryPaused(scope, true)
                                return SyncRunResult.RecoveryRequired(
                                    "Several previously submitted changes need review. " +
                                        "Open Narration server → Recover reading sync; the original attempts remain saved.",
                                )
                            }
                            conflicts++
                        }
                        else -> incomplete = true
                    }
                }
                if (incomplete) throw IOException("Reading-sync server did not acknowledge every submitted event")
            }
        } catch (e: IOException) {
            pushError = e.message ?: "Could not send reading-sync edits"
        }

        val recoveryConflicts = if (historicalThrough != null) {
            store.listUnresolvedConflicts().filter { it.destinationScope == scope }.groupBy { it.entityType to it.syncId }
        } else emptyMap()

        try {
            while (scopeIsActive(scope)) {
                val pull = transport.pullEvents(cursor, 100)
                if (!scopeIsActive(scope)) return SyncRunResult.Disabled
                val outstandingAnchor = store.getPushAnchor(scope)?.takeIf { it.first > cursor }
                if (pull.latestSeq < maxOf(cursor, outstandingAnchor?.first ?: 0L)) return rolledBack(scope)
                val events = pull.events.filter { it.serverSeq > cursor }
                if (outstandingAnchor != null && events.any { it.serverSeq >= outstandingAnchor.first } &&
                    events.none { it.serverSeq == outstandingAnchor.first && it.eventId == outstandingAnchor.second }
                ) return rolledBack(scope)
                if (historicalThrough != null && events.withIndex().any { (i, ev) -> ev.serverSeq != cursor + i + 1L }) {
                    throw IOException("Reading-sync history was incomplete")
                }
                val anchor = events.lastOrNull()
                if (anchor == null) {
                    if (historicalThrough != null && (pull.hasMore || pull.latestSeq != cursor)) {
                        throw IOException("Reading-sync history was incomplete")
                    }
                    break
                }
                store.inTransaction {
                    for (ev in events) {
                        if (historicalThrough != null && ((ev.entityType to ev.syncId) in recoveryConflicts ||
                                store.hasParkedOutboxFor(ev.entityType, ev.syncId, scope))
                        ) {
                            store.saveDeferredEvent(scope, ev)
                        } else if (ev.deviceId == deviceId ||
                            (historicalThrough != null && ev.serverSeq <= historicalThrough && ev.entityType == SyncEntityType.POSITION)
                        ) {
                            // Learn acknowledged revisions without replaying the reader's own edits
                            // or moving the current reading position during a historical rebuild.
                            val book = store.findBookForSync(ev.bookSha256, ev.editionGroupId)
                            store.recordEntityRevision(ev.entityType, book?.bookId, ev.syncId, scope, ev.revision, ev.op)
                        } else {
                            pulled++
                            val outcome = applyRemoteEvent(ev, scope)
                            if (outcome == RemoteOutcome.CONFLICT) conflicts++
                            if (outcome == RemoteOutcome.DEFERRED) store.saveDeferredEvent(scope, ev)
                        }
                    }
                    store.savePullCheckpoint(scope, anchor.serverSeq, anchor.eventId)
                }
                cursor = anchor.serverSeq
                latestSeq = maxOf(latestSeq, cursor)
                if (!pull.hasMore) {
                    if (historicalThrough != null && cursor != pull.latestSeq) throw IOException("Reading-sync history was incomplete")
                    break
                }
            }
        } catch (e: IOException) {
            if (historicalThrough == null && scopeIsActive(scope)) {
                conflicts += replayDeferred(scope, store.listDeferredEventsForScope(scope)).second
            }
            return SyncRunResult.Offline(pushError ?: e.message ?: "Could not pull reading-sync edits", pulled, conflicts, latestSeq)
        }
        if (!scopeIsActive(scope)) return SyncRunResult.Disabled
        if (historicalThrough != null) {
            conflicts += finishRebuild(scope, recoveryConflicts)
        }
        conflicts += replayDeferred(scope, store.listDeferredEventsForScope(scope)).second
        if (pushError != null) return SyncRunResult.Offline(pushError, pulled, conflicts, latestSeq)
        return SyncRunResult.Synced(pushed, applied, duplicates, conflicts, pulled, latestSeq)
    }

    private fun preparePushBatch(scope: String): Pair<List<SyncOutboxEvent>, String>? = store.inTransaction {
        val candidates = store.listOutbox(64, scope)
        if (candidates.isEmpty()) return@inTransaction null

        val batch = ArrayList<SyncOutboxEvent>(candidates.size)
        val seen = HashSet<Pair<SyncEntityType, String>>()
        val prefix = SyncWireCodec.pushBatchPrefix(deviceId, deviceLabel)
        val body = StringBuilder(prefix)
        var bytes = prefix.toByteArray(Charsets.UTF_8).size + 2 // closing ]}
        for (event in candidates) {
            if (store.blockingConflictId(event.entityType, event.syncId, scope) != null) continue
            if (!seen.add(event.entityType to event.syncId)) continue
            val wire = SyncWireCodec.encodePushEvent(event)
            val eventBytes = wire.toByteArray(Charsets.UTF_8).size + if (batch.isEmpty()) 0 else 1
            if (bytes + eventBytes > 262_144) {
                if (batch.isEmpty()) throw IOException("A queued reading-sync edit exceeds the request size limit")
                break
            }
            if (batch.isNotEmpty()) body.append(',')
            body.append(wire)
            bytes += eventBytes
            batch.add(event)
            // Mark selected events submitted before releasing the transaction. A concurrent
            // local delete must either replace an unsent edit or follow this immutable attempt.
            if (!event.submitted) store.markOutboxSubmitted(event.eventId, event.baseRevision)
        }
        if (batch.isEmpty()) null else batch to body.append("]}").toString()
    }

    private fun finishRebuild(
        scope: String,
        recoveryConflicts: Map<Pair<SyncEntityType, String>, List<SyncConflictRecord>>,
    ): Int = store.inTransaction {
        var conflicts = 0
        val parked = store.listParkedOutbox(scope).groupBy { it.entityType to it.syncId }
        val recoveryKeys = parked.keys + recoveryConflicts.keys
        if (recoveryKeys.isNotEmpty()) {
            val byEntity = store.listDeferredEventsForScope(scope).groupBy { it.entityType to it.syncId }
            for (key in recoveryKeys) {
                val history = byEntity[key].orEmpty()
                val latest = parked[key]?.lastOrNull()
                val previous = recoveryConflicts[key].orEmpty()
                val remote = history.lastOrNull()
                val receipt = latest?.takeIf { it.submitted }?.let { submitted ->
                    history.firstOrNull {
                        it.eventId == submitted.eventId && it.deviceId == deviceId && it.op == submitted.op &&
                            it.revision == submitted.baseRevision + 1L &&
                            SyncWireCodec.parseJsonObject(it.payloadJson) == SyncWireCodec.parseJsonObject(submitted.payloadJson)
                    }
                }
                if (receipt != null && latest != null && previous.isEmpty()) {
                    store.recordEntityRevision(receipt.entityType, latest.bookId, receipt.syncId, scope, receipt.revision, receipt.op)
                    for (ev in history) {
                        if (ev.serverSeq <= receipt.serverSeq) store.removeDeferredEvent(scope, ev.serverSeq, ev.eventId)
                    }
                    continue
                }

                val remoteJson = remote?.let {
                    """{"deleted":${it.op == SyncOp.DELETE},"deviceLabel":${SyncWireCodec.jsonStr(it.deviceLabel)},"clientUpdatedAtMs":${it.clientUpdatedAtMs},"payload":${it.payloadJson}}"""
                } ?: "{}"
                val conflict = previous.lastOrNull()
                for (row in previous) store.markConflictResolved(row.id)
                store.recordConflict(
                    SyncConflictRecord(
                        entityType = key.first,
                        syncId = key.second,
                        bookId = latest?.bookId ?: requireNotNull(conflict).bookId,
                        localJson = latest?.let(::localEnvelope) ?: requireNotNull(conflict).localJson,
                        remoteJson = remoteJson,
                        remoteDeviceLabel = remote?.deviceLabel.orEmpty(),
                        remoteUpdatedAtMs = remote?.clientUpdatedAtMs ?: 0L,
                        serverRevision = remote?.revision ?: 0L,
                        destinationScope = scope,
                        blocksPush = true,
                    ),
                )
                conflicts++
            }
        }
        store.finishLogRebuild(scope)
        conflicts
    }

    private fun scopeIsActive(scope: String): Boolean = maySync() && logScopeProvider().ifBlank { "default" } == scope

    private fun rolledBack(scope: String): SyncRunResult.RecoveryRequired {
        store.setRecoveryPaused(scope, true)
        return SyncRunResult.RecoveryRequired(
            "The reading-sync server history changed. Sync is paused to protect local edits. " +
                "Reconnect to the original server history, or open Narration server → Recover reading sync to review your changes against the current history.",
        )
    }

    private fun replayDeferred(scope: String, events: List<SyncRemoteEvent>): Pair<Int, Int> {
        var replayed = 0
        var conflicts = 0
        for (ev in events) {
            if (!scopeIsActive(scope)) break
            store.inTransaction {
                val outcome = if (ev.deviceId == deviceId) RemoteOutcome.HANDLED else applyRemoteEvent(ev, scope)
                if (outcome != RemoteOutcome.DEFERRED) {
                    store.removeDeferredEvent(scope, ev.serverSeq, ev.eventId)
                    replayed++
                    if (outcome == RemoteOutcome.CONFLICT) conflicts++
                }
            }
        }
        return replayed to conflicts
    }

    private fun acknowledgePush(event: SyncOutboxEvent, result: SyncPushResultItem) {
        val scope = event.destinationScope
        if (event.entityType == SyncEntityType.POSITION &&
            result.revision > store.getPositionRevisionForSyncId(event.bookId, event.syncId, scope)
        ) {
            val locator = SyncWireCodec.parseJsonObject(event.payloadJson)?.get("locatorJson") as? String
            store.updatePositionRevisionForSyncId(event.bookId, event.syncId, result.revision, locator, scope)
        } else {
            store.recordEntityRevision(event.entityType, event.bookId, event.syncId, scope, result.revision, event.op)
        }
        // Transfer the causal base to the very next queued write, atomically with acknowledging
        // our predecessor. A revision learned from pull or a conflict is never a causal rebase.
        val chain = store.outboxForEntity(event)
        val predecessorIndex = chain.indexOfFirst { it.eventId == event.eventId }
        val successor = if (predecessorIndex >= 0) chain.getOrNull(predecessorIndex + 1) else null
        if (successor != null && !successor.submitted && successor.baseRevision == event.baseRevision) {
            store.rebaseUnsubmittedOutbox(successor, result.revision)
        }
        store.savePushAnchor(scope, result.serverSeq, event.eventId)
        store.removeOutbox(event.eventId)
    }

    @Suppress("UNCHECKED_CAST")
    fun resolveConflict(conflict: SyncConflictRecord, resolution: SyncConflictResolution, nowMs: Long = System.currentTimeMillis()) {
        val scope = logScopeProvider().ifBlank { "default" }
        if (conflict.destinationScope != scope || !scopeIsActive(scope) || store.isRecoveryPaused(scope) ||
            store.isLegacyCheckpoint(scope) || store.rebuildThrough(scope) != null
        ) return
        store.inTransaction {
            val current = store.listUnresolvedConflicts().firstOrNull { it.id == conflict.id && it.destinationScope == scope }
                ?: return@inTransaction
            val local = SyncWireCodec.parseJsonObject(current.localJson) ?: emptyMap()
            val localOp = SyncOp.fromWire(local["op"] as? String) ?: SyncOp.UPSERT
            val localPayload = (local["payload"] as? Map<String, Any?>) ?: local
            val bookSha = local["bookSha256"] as? String
            val edition = (local["editionGroupId"] as? String) ?: current.syncId.removePrefix("pos:")
            val remote = SyncWireCodec.parseJsonObject(current.remoteJson) ?: emptyMap()
            val remoteOp = if (remote["deleted"] == true) SyncOp.DELETE else SyncOp.UPSERT
            val remotePayload = (remote["payload"] as? Map<String, Any?>) ?: remote

            val keepBoth = resolution == SyncConflictResolution.KEEP_BOTH &&
                current.entityType == SyncEntityType.ANNOTATION && localOp == SyncOp.UPSERT
            if (resolution == SyncConflictResolution.KEEP_BOTH && !keepBoth) return@inTransaction
            if (resolution == SyncConflictResolution.KEEP_REMOTE || keepBoth) {
                if (remote.isNotEmpty()) {
                    applyEntityPayload(
                        current.entityType, current.bookId, bookSha, current.syncId, scope,
                        remoteOp, remotePayload, current.serverRevision, current.remoteUpdatedAtMs,
                    )
                } else if (current.serverRevision == 0L) {
                    store.deleteScopedEntity(current.entityType, current.syncId, scope)
                }
            }
            if (resolution == SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION || keepBoth) {
                val syncId = if (keepBoth) "ann-" + UUID.randomUUID().toString() else current.syncId
                val base = if (keepBoth) 0L else current.serverRevision
                if (current.entityType != SyncEntityType.POSITION) {
                    applyEntityPayload(current.entityType, current.bookId, bookSha, syncId, scope, localOp, localPayload, base, nowMs)
                }
                val payloadJson = if (localOp == SyncOp.DELETE) "{}" else SyncWireCodec.encodeAny(localPayload)
                store.enqueueOutbox(
                    SyncOutboxEvent(
                        eventId = "ev-" + UUID.randomUUID().toString(), entityType = current.entityType, syncId = syncId,
                        bookId = current.bookId, bookSha256 = bookSha, editionGroupId = edition, baseRevision = base,
                        op = localOp, payloadJson = payloadJson, clientUpdatedAtMs = nowMs, destinationScope = scope,
                    ),
                )
            }
            store.markConflictResolved(current.id)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handlePushConflict(orig: SyncOutboxEvent, res: SyncPushResultItem, preserveVisibleLocal: Boolean) {
        val remote = res.serverEntityJson?.let(SyncWireCodec::parseJsonObject)
        val remoteUpdatedAtMs = (remote?.get("clientUpdatedAtMs") as? Number)?.toLong() ?: 0L
        store.recordConflict(
            SyncConflictRecord(
                entityType = orig.entityType,
                syncId = orig.syncId,
                bookId = orig.bookId,
                localJson = localEnvelope(orig),
                remoteJson = res.serverEntityJson ?: "{}",
                remoteDeviceLabel = (remote?.get("deviceLabel") as? String).orEmpty(),
                remoteUpdatedAtMs = remoteUpdatedAtMs,
                serverRevision = res.revision,
                destinationScope = orig.destinationScope,
                blocksPush = true,
            ),
        )
        if (!preserveVisibleLocal && !remote.isNullOrEmpty() && orig.entityType != SyncEntityType.POSITION) {
            val op = if (remote["deleted"] == true) SyncOp.DELETE else SyncOp.UPSERT
            val payload = (remote["payload"] as? Map<String, Any?>) ?: emptyMap()
            applyEntityPayload(
                orig.entityType, orig.bookId, orig.bookSha256, orig.syncId, orig.destinationScope,
                op, payload, res.revision, remoteUpdatedAtMs,
            )
        }
    }

    private fun applyRemoteEvent(ev: SyncRemoteEvent, scope: String): RemoteOutcome {
        val book = store.findBookForSync(ev.bookSha256, ev.editionGroupId) ?: return RemoteOutcome.DEFERRED
        // #450: Ignore earlier/equal revisions before comparing coordinates or recording conflicts.
        if (ev.revision <= store.getEntityRevision(ev.entityType, book.bookId, ev.syncId, scope)) return RemoteOutcome.HANDLED
        if (store.hasPendingOutboxFor(ev.entityType, ev.syncId, scope) ||
            store.blockingConflictId(ev.entityType, ev.syncId, scope) != null
        ) return RemoteOutcome.DEFERRED

        val payload = SyncWireCodec.parseJsonObject(ev.payloadJson) ?: emptyMap()
        if (ev.entityType == SyncEntityType.POSITION && ev.op == SyncOp.UPSERT) {
            val resolved = resolveLocatorFromPayload(book.bookId, book.contentSha256, payload)
            if (!resolved.placed) return RemoteOutcome.HANDLED
            val (ch, blk) = store.getBookProgress(book.bookId)
            if (resolved.spineIndex < ch || (resolved.spineIndex == ch && resolved.blockIndex < blk)) {
                val local = SyncWireCodec.encodePositionPayload(ch, blk, null)
                store.recordConflict(
                    SyncConflictRecord(
                        entityType = ev.entityType,
                        syncId = ev.syncId,
                        bookId = book.bookId,
                        localJson = localEnvelope(ev.op, ev.editionGroupId, ev.bookSha256, local),
                        remoteJson = ev.payloadJson,
                        remoteDeviceLabel = ev.deviceLabel,
                        remoteUpdatedAtMs = ev.clientUpdatedAtMs,
                        serverRevision = ev.revision,
                        destinationScope = scope,
                    ),
                )
                return RemoteOutcome.CONFLICT
            }
            applyPosition(book.bookId, ev.syncId, scope, resolved, ev.revision, ev.clientUpdatedAtMs)
        } else {
            applyEntityPayload(
                ev.entityType, book.bookId, book.contentSha256, ev.syncId, scope, ev.op, payload, ev.revision, ev.clientUpdatedAtMs,
            )
        }
        return RemoteOutcome.HANDLED
    }

    private enum class RemoteOutcome { HANDLED, DEFERRED, CONFLICT }

    private fun localEnvelope(event: SyncOutboxEvent): String =
        localEnvelope(event.op, event.editionGroupId, event.bookSha256, event.payloadJson)

    private fun localEnvelope(op: SyncOp, editionGroupId: String, bookSha256: String?, payloadJson: String): String = buildString {
        append("{\"op\":").append(SyncWireCodec.jsonStr(op.wire))
        append(",\"editionGroupId\":").append(SyncWireCodec.jsonStr(editionGroupId))
        if (!bookSha256.isNullOrBlank()) append(",\"bookSha256\":").append(SyncWireCodec.jsonStr(bookSha256))
        append(",\"payload\":").append(payloadJson).append('}')
    }

    private fun applyPosition(bookId: String, syncId: String, scope: String, coords: ResolvedCoords, revision: Long, updatedAtMs: Long) {
        store.applyRemotePosition(bookId, coords.spineIndex, coords.blockIndex, revision, coords.remappedLocatorJson, updatedAtMs)
        store.updatePositionRevisionForSyncId(bookId, syncId, revision, coords.remappedLocatorJson, scope)
    }

    private fun applyEntityPayload(
        type: SyncEntityType, bookId: String, bookSha: String?, syncId: String, scope: String, op: SyncOp,
        payload: Map<String, Any?>, revision: Long, updatedAtMs: Long,
    ) {
        if (type == SyncEntityType.POSITION) {
            if (op == SyncOp.UPSERT) {
                val coords = resolveLocatorFromPayload(bookId, bookSha, payload)
                if (coords.placed) applyPosition(bookId, syncId, scope, coords, revision, updatedAtMs)
            }
            return
        }
        if (op == SyncOp.DELETE) {
            store.deleteScopedEntity(type, syncId, scope)
        } else when (type) {
            SyncEntityType.ANNOTATION -> applyAnnotationPayload(bookId, bookSha, syncId, scope, payload, revision, updatedAtMs)
            SyncEntityType.BOOKMARK -> applyBookmarkPayload(bookId, bookSha, syncId, scope, payload, revision, updatedAtMs)
            SyncEntityType.POSITION -> Unit
        }
        if (revision > 0L) store.recordEntityRevision(type, bookId, syncId, scope, revision, op)
    }

    private fun applyBookmarkPayload(
        bookId: String,
        bookSha256: String?,
        syncId: String,
        scope: String,
        payload: Map<String, Any?>,
        revision: Long,
        createdAtMs: Long,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, payload)
        val excerpt = (payload["excerpt"] as? String).orEmpty()
        store.upsertScopedBookmark(
            scope = scope,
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
        scope: String,
        payload: Map<String, Any?>,
        revision: Long,
        updatedAtMs: Long,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, payload)
        val kind = AnnotationKind.fromCode(payload["kind"] as? String)
        val colorHex = (payload["colorHex"] as? String) ?: "#FDE047"
        val noteText = (payload["noteText"] as? String).orEmpty()
        val quote = (payload["quote"] as? String).orEmpty()
        store.upsertScopedAnnotation(
            scope = scope,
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

        fun forContext(context: Context, bookDb: BookDatabase): ReaderSyncCoordinator =
            forContext(context, bookDb, verifiedDestination(context))

        internal fun verifiedDestination(context: Context): VerifiedSyncDestination? {
            val overview = ReaderServerSettings(context).overview()?.takeIf { it.isSyncActive } ?: return null
            val endpoint = overview.endpoint
            val cap = overview.sync ?: return null
            if (endpoint.token.isNullOrBlank() || (cap.ownerScope == "multi-owner-v1" && cap.ownerId.isNullOrBlank())) return null
            return VerifiedSyncDestination(
                endpoint,
                computeLogScope(endpoint.origin.address, cap.ownerScope, cap.ownerId),
                cap.ownerId ?: cap.ownerScope,
            )
        }

        internal fun forContext(
            context: Context,
            bookDb: BookDatabase,
            target: VerifiedSyncDestination?,
            mayRun: () -> Boolean = { true },
        ): ReaderSyncCoordinator {
            val settings = ReaderServerSettings(context)
            val current = { target != null && mayRun() && target.matches(verifiedDestination(context)) }
            return ReaderSyncCoordinator(
                deviceId = settings.syncDeviceId(),
                deviceLabel = "${Build.MODEL} (API ${Build.VERSION.SDK_INT})",
                store = SqliteSyncBookStore(bookDb),
                logScopeProvider = { target?.scope ?: "default" },
                maySync = current,
                transportProvider = {
                    if (target == null || !current()) return@ReaderSyncCoordinator null
                    val endpoint = target.endpoint
                    val api = ReaderApiV1(endpoint.origin, endpoint.token, context.applicationContext, endpoint.confirmedPlainLan)
                    ReaderApiSyncTransport(api, target.ownerId, current)
                },
            )
        }
    }
}

internal class VerifiedSyncDestination(
    val endpoint: ReaderServerSettings.Endpoint,
    val scope: String,
    val ownerId: String,
) {
    fun matches(other: VerifiedSyncDestination?): Boolean =
        other != null && scope == other.scope && endpoint.origin.address == other.endpoint.origin.address &&
            endpoint.token == other.endpoint.token && endpoint.confirmedPlainLan == other.endpoint.confirmedPlainLan
}
