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
import java.math.BigDecimal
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

    companion object {
        /**
         * Derive the sync work reference from imported EPUB metadata rather than local display
         * overrides so renaming a book in Library -> Edit Metadata never forks its position ID.
         */
        fun fromBookRecord(book: com.holos.reader.epub.BookRecord): SyncBookRef = SyncBookRef(
            bookId = book.id,
            contentSha256 = book.contentSha256,
            title = book.importedTitle.ifBlank { book.title },
            author = book.importedAuthor.ifBlank { book.author },
            lastChapter = book.lastChapterIndex,
            lastBlock = book.lastBlockIndex,
        )
    }
}

interface SyncTransport {
    fun pushEvents(bodyJson: String): SyncPushResponse
    fun pullEvents(sinceSeq: Long, limit: Int = 100): SyncPullResponse
    fun syncStatus(): SyncStatusResponse? = null
    fun verifiedOwnerMatches(): Boolean = true
}

interface SyncBookStore {
    fun findBookForSync(bookSha256: String?, editionGroupId: String): SyncBookRef?
    fun findBookById(bookId: String): SyncBookRef? = null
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
    fun isolateOversizedOutbox(eventId: String) = parkOutbox(eventId)
    fun hasParkedOutboxFor(type: SyncEntityType, syncId: String, logScope: String): Boolean = false

    fun outboxForEntity(event: SyncOutboxEvent): List<SyncOutboxEvent> =
        listOutbox(256, event.destinationScope).filter { it.entityType == event.entityType && it.syncId == event.syncId }
    fun rebaseUnsubmittedOutbox(event: SyncOutboxEvent, revision: Long) {
        removeOutbox(event.eventId)
        enqueueOutbox(event.copy(baseRevision = revision))
    }
    fun blockingConflictId(type: SyncEntityType, syncId: String, scope: String): Long? =
        listUnresolvedConflicts().asSequence().filter {
            it.blocksPush && it.destinationScope == scope && it.entityType == type && it.syncId == syncId
        }.maxWithOrNull(compareBy(SyncConflictRecord::serverRevision, SyncConflictRecord::id))?.id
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
        revision: Long, updatedAtMs: Long, createdAtMs: Long = updatedAtMs,
    ) = upsertSyncedAnnotation(
        syncId, bookId, kind, colorHex, noteText, quote, spineIndex, blockIndex, startOffset, endOffset,
        locatorJson, revision, updatedAtMs,
    )

    fun recordConflict(conflict: SyncConflictRecord): Long
    fun listUnresolvedConflicts(): List<SyncConflictRecord>
    fun markConflictResolved(conflictId: Long)
    fun findUnresolvedConflict(conflictId: Long): SyncConflictRecord? =
        listUnresolvedConflicts().firstOrNull { it.id == conflictId }
    fun findLatestConflict(entityType: SyncEntityType, syncId: String, destinationScope: String): SyncConflictRecord? =
        listUnresolvedConflicts().asSequence()
            .filter { it.entityType == entityType && it.syncId == syncId && it.destinationScope == destinationScope }
            .maxWithOrNull(compareBy(SyncConflictRecord::serverRevision, SyncConflictRecord::id))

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
    fun setAnnotationOversizedBytes(scope: String, syncId: String, payloadBytes: Int?) = Unit
    fun setBookmarkOversizedBytes(scope: String, syncId: String, payloadBytes: Int?) = Unit
    fun getAnnotationBySyncId(syncId: String, scope: String): BookAnnotation? = null
    fun findBookIdForScopedEntity(entityType: SyncEntityType, syncId: String, scope: String): String? = null
    fun getBoundEntityId(type: SyncEntityType, localId: Long, scope: String): String? = null
    fun getAnnotationById(annotationId: Long): BookAnnotation? = null
    fun updateAnnotationById(
        annotationId: Long,
        colorHex: String,
        noteText: String,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Boolean = false
    fun deleteAnnotationById(annotationId: Long): Boolean = false
    fun hasScopedEntity(entityType: SyncEntityType, syncId: String, scope: String): Boolean = when (entityType) {
        SyncEntityType.ANNOTATION -> getAnnotationBySyncId(syncId, scope) != null
        SyncEntityType.BOOKMARK -> false
        SyncEntityType.POSITION -> false
    }
    fun isEntityTombstoned(entityType: SyncEntityType, syncId: String, scope: String, minRevision: Long): Boolean =
        getDeletedEntityRevision(entityType, syncId) >= minRevision
    fun listPendingBookRehydrationShas(logScope: String): Set<String> = emptySet()
    fun clearPendingBookRehydration(logScope: String, bookSha256: String) = Unit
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
                return SyncBookRef.fromBookRecord(b)
            }
        }
        books.firstOrNull { b ->
            SyncWireCodec.editionGroupIdMatches(
                b.importedTitle.ifBlank { b.title },
                b.importedAuthor.ifBlank { b.author },
                editionGroupId,
            )
        }?.let { b ->
            return SyncBookRef.fromBookRecord(b)
        }
        return books.firstOrNull { SyncWireCodec.editionGroupIdMatches(it.title, it.author, editionGroupId) }?.let { b ->
            SyncBookRef.fromBookRecord(b)
        }
    }

    override fun findBookById(bookId: String): SyncBookRef? = bookDb.getBook(bookId)?.let { b ->
        SyncBookRef.fromBookRecord(b)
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
    override fun isolateOversizedOutbox(eventId: String) =
        SyncLocalStore.isolateOversizedOutbox(bookDb.writableDatabase, eventId)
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
    override fun getBoundEntityId(type: SyncEntityType, localId: Long, scope: String): String? =
        SyncLocalStore.getBoundEntityId(bookDb.readableDatabase, type, localId, scope)
    override fun getAnnotationById(annotationId: Long): BookAnnotation? =
        com.holos.reader.epub.AnnotationStore.getById(bookDb.readableDatabase, annotationId)
    override fun updateAnnotationById(
        annotationId: Long,
        colorHex: String,
        noteText: String,
        updatedAtMs: Long,
    ): Boolean = com.holos.reader.epub.AnnotationStore.updateReturningCount(
        bookDb.writableDatabase, annotationId, colorHex, noteText, updatedAtMs,
    ) > 0
    override fun deleteAnnotationById(annotationId: Long): Boolean =
        com.holos.reader.epub.AnnotationStore.deleteReturningCount(bookDb.writableDatabase, annotationId) > 0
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
        revision: Long, updatedAtMs: Long, createdAtMs: Long,
    ) {
        SyncLocalStore.upsertAnnotationBySyncId(
            bookDb.writableDatabase, syncId, bookId, kind, colorHex, noteText, quote, spineIndex, blockIndex, startOffset,
            endOffset, locatorJson, revision, updatedAtMs, scope, createdAtMs,
        )
    }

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
    override fun setAnnotationOversizedBytes(scope: String, syncId: String, payloadBytes: Int?) =
        SyncLocalStore.setAnnotationOversizedBytes(bookDb.writableDatabase, scope, syncId, payloadBytes)
    override fun setBookmarkOversizedBytes(scope: String, syncId: String, payloadBytes: Int?) =
        SyncLocalStore.setBookmarkOversizedBytes(bookDb.writableDatabase, scope, syncId, payloadBytes)
    override fun getAnnotationBySyncId(syncId: String, scope: String): BookAnnotation? =
        SyncLocalStore.getAnnotationBySyncId(bookDb.readableDatabase, syncId, scope)

    override fun findBookIdForScopedEntity(entityType: SyncEntityType, syncId: String, scope: String): String? =
        SyncLocalStore.findBookIdBySyncId(bookDb.readableDatabase, entityType, syncId, scope)

    override fun hasScopedEntity(entityType: SyncEntityType, syncId: String, scope: String): Boolean = when (entityType) {
        SyncEntityType.ANNOTATION -> getAnnotationBySyncId(syncId, scope) != null
        SyncEntityType.BOOKMARK -> SyncLocalStore.hasBookmarkBySyncId(bookDb.readableDatabase, syncId, scope)
        SyncEntityType.POSITION -> false
    }

    override fun isEntityTombstoned(entityType: SyncEntityType, syncId: String, scope: String, minRevision: Long): Boolean =
        SyncLocalStore.isScopedEntityTombstoned(bookDb.readableDatabase, entityType, syncId, scope, minRevision) ||
            SyncLocalStore.getDeletedEntityRevision(bookDb.readableDatabase, entityType, syncId) >= minRevision

    override fun listPendingBookRehydrationShas(logScope: String): Set<String> =
        SyncLocalStore.listPendingBookRehydrationShas(bookDb.readableDatabase, logScope)

    override fun clearPendingBookRehydration(logScope: String, bookSha256: String) =
        SyncLocalStore.clearPendingBookRehydration(bookDb.writableDatabase, logScope, bookSha256)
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
    private var bindingProvider: (() -> SyncTransportBinding?)? = null

    private fun queueScope(): String = bindingProvider?.invoke()?.scope ?: logScopeProvider().ifBlank { "default" }

    private fun activeBinding(): SyncTransportBinding? {
        bindingProvider?.let { return it() }
        val scope = queueScope()
        if (!scopeIsActive(scope)) return null
        val transport = transportProvider() ?: return null
        return SyncTransportBinding(scope, transport) { scopeIsActive(scope) }
    }

    private fun SyncTransportBinding.stillCurrent(): Boolean =
        isCurrent?.invoke() ?: (bindingProvider?.invoke()?.scope == scope)

    private fun <T> approvedWrite(isCurrent: () -> Boolean, action: () -> T): T =
        store.inTransaction {
            if (!isCurrent()) throw SyncDestinationChanged()
            val result = action()
            if (!isCurrent()) throw SyncDestinationChanged()
            result
        }

    private fun <T> SyncTransportBinding.withApprovedWrite(action: () -> T): T = approvedWrite({ stillCurrent() }, action)

    fun queuePositionUpdate(
        book: SyncBookRef,
        spineIndex: Int,
        blockIndex: Int,
        locator: PublicationLocator? = null,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: queueScope()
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
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: queueScope()
        val payload = SyncWireCodec.encodeBookmarkPayloadForWire(chapterIndex, blockIndex, excerpt, locator)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        val oversized = payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES
        val ev = store.inTransaction {
            val syncId = store.ensureScopedEntityId(SyncEntityType.BOOKMARK, bookmarkId, scope)
                ?: throw IllegalStateException("Bookmark is not bound to this reading-sync destination")
            val baseRev = store.getEntityRevision(SyncEntityType.BOOKMARK, book.bookId, syncId, scope)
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
            store.setBookmarkOversizedBytes(scope, syncId, payloadBytes.takeIf { oversized })
            if (oversized) {
                // Retain any submitted attempt byte-for-byte; do not publish a truncated bookmark.
                val blocker = store.blockingConflictId(ev.entityType, syncId, scope)
                if (blocker != null) store.updateConflictLocalIntent(blocker, localEnvelope(ev))
                store.removeUnsubmittedOutboxFor(ev.entityType, syncId, scope)
                ev
            } else {
                queueEvent(ev)
            }
        }
        if (oversized) throw SyncPayloadTooLargeException(payloadBytes)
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
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: queueScope()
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
        return store.inTransaction {
            store.setBookmarkOversizedBytes(scope, syncId, null)
            queueEvent(ev)
        }
    }

    fun queueAnnotationUpsert(
        book: SyncBookRef,
        annotation: BookAnnotation,
        locator: PublicationLocator? = annotation.locator(),
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): SyncOutboxEvent {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: queueScope()
        val payload = encodeAnnotation(annotation, locator?.toJson() ?: annotation.locatorJson)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        val oversized = payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES
        val ev = store.inTransaction {
            val syncId = store.ensureScopedEntityId(SyncEntityType.ANNOTATION, annotation.id, scope)
                ?: throw IllegalStateException("Annotation is not bound to this reading-sync destination")
            val baseRev = store.getEntityRevision(SyncEntityType.ANNOTATION, book.bookId, syncId, scope)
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
            store.setAnnotationOversizedBytes(scope, syncId, payloadBytes.takeIf { oversized })
            if (oversized) {
                // Retain any submitted attempt byte-for-byte; do not publish a shortened edit.
                val blocker = store.blockingConflictId(ev.entityType, syncId, scope)
                if (blocker != null) store.updateConflictLocalIntent(blocker, localEnvelope(ev))
                store.removeUnsubmittedOutboxFor(ev.entityType, syncId, scope)
                ev
            } else {
                queueEvent(ev)
            }
        }
        if (oversized) throw SyncPayloadTooLargeException(payloadBytes)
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
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: queueScope()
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
        return store.inTransaction {
            store.setAnnotationOversizedBytes(scope, syncId, null)
            queueEvent(ev)
        }
    }

    /**
     * Capture the exact annotation row and scoped sync revision shown when the editor opens.
     */
    fun captureAnnotationEditBaseline(
        book: SyncBookRef,
        annotation: BookAnnotation,
        destinationScope: String? = null,
    ): AnnotationEditBaseline {
        val scope = destinationScope?.takeIf { it.isNotBlank() } ?: queueScope()
        return store.inTransaction {
            val current = store.getAnnotationById(annotation.id) ?: annotation
            val syncId = store.getBoundEntityId(SyncEntityType.ANNOTATION, current.id, scope)
            val baseRev = if (syncId != null) {
                store.getEntityRevision(SyncEntityType.ANNOTATION, book.bookId, syncId, scope)
            } else {
                0L
            }
            AnnotationEditBaseline(
                annotation = current,
                syncId = syncId,
                baseRevision = baseRev,
                destinationScope = scope,
            )
        }
    }

    /**
     * Transactionally validate the editor baseline, apply only edited fields (merging cleanly
     * when an unseen remote update touched only a disjoint field), and queue the sync outbox
     * event bound to the verified revision in the same transaction. Overlapping edits or a
     * remote deletion are never silently overwritten; they surface a conflict preserving both
     * versions for user review.
     */
    fun saveAnnotationEdit(
        book: SyncBookRef,
        baseline: AnnotationEditBaseline,
        newColorHex: String,
        newNoteText: String,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): AnnotationEditResult {
        val colorChanged = newColorHex != baseline.annotation.colorHex
        val textChanged = newNoteText != baseline.annotation.noteText
        if (!colorChanged && !textChanged) {
            return AnnotationEditResult.Saved(baseline.annotation)
        }
        val scope = baseline.destinationScope?.takeIf { it.isNotBlank() }
            ?: destinationScope?.takeIf { it.isNotBlank() }
            ?: queueScope()
        return store.inTransaction {
            val current = store.getAnnotationById(baseline.annotation.id)
            val currentSyncId = current?.let { store.getBoundEntityId(SyncEntityType.ANNOTATION, it.id, scope) }
                ?: baseline.syncId
            val currentRev = if (currentSyncId != null) {
                store.getEntityRevision(SyncEntityType.ANNOTATION, book.bookId, currentSyncId, scope)
            } else {
                0L
            }
            if (current == null) {
                val draftKind = if (newNoteText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
                val draftAnn = baseline.annotation.copy(
                    kind = draftKind,
                    colorHex = newColorHex,
                    noteText = newNoteText,
                    updatedAtMs = clientUpdatedAtMs,
                )
                val draftPayload = encodeAnnotation(draftAnn)
                val conflictId = currentSyncId?.let { sid ->
                    recordLocalEditConflict(
                        book = book,
                        scope = scope,
                        syncId = sid,
                        serverRevision = maxOf(currentRev, baseline.baseRevision),
                        localJson = localEnvelope(SyncOp.UPSERT, book.editionGroupId, book.contentSha256, draftPayload),
                        remoteJson = remoteStateEnvelope(
                            deleted = true,
                            bookSha256 = book.contentSha256,
                            payloadJson = "{}",
                            updatedAtMs = clientUpdatedAtMs,
                        ),
                    )
                }
                return@inTransaction AnnotationEditResult.Conflict(
                    reason = AnnotationEditConflictReason.REMOTE_DELETED,
                    currentAnnotation = null,
                    currentRevision = currentRev,
                    conflictId = conflictId,
                    draftColorHex = newColorHex,
                    draftNoteText = newNoteText,
                )
            }

            val remoteColorChanged = current.colorHex != baseline.annotation.colorHex
            val remoteTextChanged = current.noteText != baseline.annotation.noteText
            val revisionChanged = currentSyncId != null && currentRev != baseline.baseRevision
            val contentChanged = remoteColorChanged || remoteTextChanged || current.updatedAtMs != baseline.annotation.updatedAtMs

            val canMergeDisjoint = (colorChanged && !textChanged && !remoteColorChanged) ||
                (textChanged && !colorChanged && !remoteTextChanged)

            if ((revisionChanged || contentChanged) && !canMergeDisjoint) {
                val reason = if (textChanged && (remoteTextChanged || revisionChanged)) {
                    AnnotationEditConflictReason.CONCURRENT_TEXT_EDIT
                } else {
                    AnnotationEditConflictReason.CONCURRENT_COLOR_EDIT
                }
                val draftColor = if (colorChanged) newColorHex else current.colorHex
                val draftText = if (textChanged) newNoteText else current.noteText
                val draftKind = if (draftText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
                val draftAnn = current.copy(
                    kind = draftKind,
                    colorHex = draftColor,
                    noteText = draftText,
                    updatedAtMs = clientUpdatedAtMs,
                )
                val draftPayload = encodeAnnotation(draftAnn)
                val remotePayload = encodeAnnotation(current)
                val conflictId = currentSyncId?.let { sid ->
                    recordLocalEditConflict(
                        book = book,
                        scope = scope,
                        syncId = sid,
                        serverRevision = maxOf(currentRev, baseline.baseRevision),
                        localJson = localEnvelope(SyncOp.UPSERT, book.editionGroupId, book.contentSha256, draftPayload),
                        remoteJson = remoteStateEnvelope(
                            deleted = false,
                            bookSha256 = book.contentSha256,
                            payloadJson = remotePayload,
                            updatedAtMs = current.updatedAtMs,
                        ),
                    )
                }
                return@inTransaction AnnotationEditResult.Conflict(
                    reason = reason,
                    currentAnnotation = current,
                    currentRevision = currentRev,
                    conflictId = conflictId,
                    draftColorHex = draftColor,
                    draftNoteText = draftText,
                )
            }

            val mergedRemote = revisionChanged || contentChanged
            val finalColor = if (colorChanged) newColorHex else current.colorHex
            val finalText = if (textChanged) newNoteText else current.noteText
            val finalKind = if (finalText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
            if (!store.updateAnnotationById(current.id, finalColor, finalText, clientUpdatedAtMs)) {
                return@inTransaction AnnotationEditResult.Conflict(
                    reason = AnnotationEditConflictReason.REMOTE_DELETED,
                    currentAnnotation = null,
                    currentRevision = currentRev,
                    conflictId = null,
                    draftColorHex = finalColor,
                    draftNoteText = finalText,
                )
            }
            val updated = current.copy(
                kind = finalKind,
                colorHex = finalColor,
                noteText = finalText,
                updatedAtMs = clientUpdatedAtMs,
            )
            val payload = encodeAnnotation(updated)
            val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
            val oversized = payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES
            val syncId = store.ensureScopedEntityId(SyncEntityType.ANNOTATION, updated.id, scope)
            val outboxEvent = if (syncId != null) {
                val verifiedBaseRev = if (mergedRemote) currentRev else baseline.baseRevision
                val ev = SyncOutboxEvent(
                    eventId = eventId,
                    entityType = SyncEntityType.ANNOTATION,
                    syncId = syncId,
                    bookId = book.bookId,
                    bookSha256 = book.contentSha256,
                    editionGroupId = book.editionGroupId,
                    baseRevision = verifiedBaseRev,
                    op = SyncOp.UPSERT,
                    payloadJson = payload,
                    clientUpdatedAtMs = clientUpdatedAtMs,
                    destinationScope = scope,
                )
                store.setAnnotationOversizedBytes(scope, syncId, payloadBytes.takeIf { oversized })
                if (oversized) {
                    val blocker = store.blockingConflictId(ev.entityType, syncId, scope)
                    if (blocker != null) store.updateConflictLocalIntent(blocker, localEnvelope(ev))
                    store.removeUnsubmittedOutboxFor(ev.entityType, syncId, scope)
                    null
                } else {
                    queueEvent(ev)
                }
            } else {
                null
            }
            AnnotationEditResult.Saved(
                annotation = updated,
                mergedRemoteChanges = mergedRemote,
                outboxEvent = outboxEvent,
                payloadTooLargeBytes = payloadBytes.takeIf { oversized },
            )
        }
    }

    /**
     * Transactionally validate the editor baseline before deleting an annotation so a stale
     * Delete action cannot silently erase an unseen remote or concurrent edit.
     */
    fun deleteAnnotationEdit(
        book: SyncBookRef,
        baseline: AnnotationEditBaseline,
        clientUpdatedAtMs: Long = System.currentTimeMillis(),
        eventId: String = "ev-" + UUID.randomUUID().toString(),
        destinationScope: String? = null,
    ): AnnotationEditResult {
        val scope = baseline.destinationScope?.takeIf { it.isNotBlank() }
            ?: destinationScope?.takeIf { it.isNotBlank() }
            ?: queueScope()
        return store.inTransaction {
            val current = store.getAnnotationById(baseline.annotation.id)
                ?: return@inTransaction AnnotationEditResult.Deleted(outboxEvent = null)
            val currentSyncId = store.getBoundEntityId(SyncEntityType.ANNOTATION, current.id, scope)
                ?: baseline.syncId
            val currentRev = if (currentSyncId != null) {
                store.getEntityRevision(SyncEntityType.ANNOTATION, book.bookId, currentSyncId, scope)
            } else {
                0L
            }
            val changed = (currentSyncId != null && currentRev != baseline.baseRevision) ||
                current.colorHex != baseline.annotation.colorHex ||
                current.noteText != baseline.annotation.noteText ||
                current.updatedAtMs != baseline.annotation.updatedAtMs
            if (changed) {
                val remotePayload = encodeAnnotation(current)
                val conflictId = currentSyncId?.let { sid ->
                    recordLocalEditConflict(
                        book = book,
                        scope = scope,
                        syncId = sid,
                        serverRevision = maxOf(currentRev, baseline.baseRevision),
                        localJson = localEnvelope(SyncOp.DELETE, book.editionGroupId, book.contentSha256, "{}"),
                        remoteJson = remoteStateEnvelope(
                            deleted = false,
                            bookSha256 = book.contentSha256,
                            payloadJson = remotePayload,
                            updatedAtMs = current.updatedAtMs,
                        ),
                    )
                }
                return@inTransaction AnnotationEditResult.Conflict(
                    reason = AnnotationEditConflictReason.STALE_DELETE,
                    currentAnnotation = current,
                    currentRevision = currentRev,
                    conflictId = conflictId,
                )
            }
            val outboxEvent = if (currentSyncId != null) {
                store.setAnnotationOversizedBytes(scope, currentSyncId, null)
                queueEvent(
                    SyncOutboxEvent(
                        eventId = eventId,
                        entityType = SyncEntityType.ANNOTATION,
                        syncId = currentSyncId,
                        bookId = book.bookId,
                        bookSha256 = book.contentSha256,
                        editionGroupId = book.editionGroupId,
                        baseRevision = baseline.baseRevision,
                        op = SyncOp.DELETE,
                        payloadJson = "{}",
                        clientUpdatedAtMs = clientUpdatedAtMs,
                        destinationScope = scope,
                    ),
                )
            } else {
                null
            }
            store.deleteAnnotationById(current.id)
            AnnotationEditResult.Deleted(outboxEvent = outboxEvent)
        }
    }

    private fun recordLocalEditConflict(
        book: SyncBookRef,
        scope: String,
        syncId: String,
        serverRevision: Long,
        localJson: String,
        remoteJson: String,
    ): Long {
        val existingId = store.blockingConflictId(SyncEntityType.ANNOTATION, syncId, scope)
        if (existingId != null) {
            store.markConflictResolved(existingId)
        }
        return store.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.ANNOTATION,
                syncId = syncId,
                bookId = book.bookId,
                destinationScope = scope,
                serverRevision = serverRevision,
                localJson = localJson,
                remoteJson = remoteJson,
                blocksPush = true,
            ),
        )
    }

    private fun remoteStateEnvelope(
        deleted: Boolean,
        bookSha256: String?,
        payloadJson: String,
        updatedAtMs: Long,
    ): String = buildString {
        append("{\"deleted\":").append(deleted)
        append(",\"deviceLabel\":\"\"")
        append(",\"clientUpdatedAtMs\":").append(updatedAtMs)
        if (!bookSha256.isNullOrBlank()) append(",\"bookSha256\":").append(SyncWireCodec.jsonStr(bookSha256))
        append(",\"payload\":").append(payloadJson).append('}')
    }

    private fun queueEvent(event: SyncOutboxEvent): SyncOutboxEvent = store.inTransaction {
        val blocker = store.blockingConflictId(event.entityType, event.syncId, event.destinationScope)
        if (blocker != null) {
            store.updateConflictLocalIntent(blocker, localEnvelope(event))
            event
        } else {
            // Only unsubmitted writes may be replaced. A submitted event must retain its wire bytes.
            // R492: Preserve any higher reviewed base revision (e.g., an unsubmitted Keep Local
            // resolution) when coalescing newer checkpoints/edits for the same entity.
            val existingBase = store.outboxForEntity(event).maxOfOrNull { it.baseRevision } ?: 0L
            val queued = if (existingBase > event.baseRevision) event.copy(baseRevision = existingBase) else event
            store.removeUnsubmittedOutboxFor(queued.entityType, queued.syncId, queued.destinationScope)
            store.enqueueOutbox(queued)
            if (store.rebuildThrough(queued.destinationScope) != null) store.parkOutbox(queued.eventId)
            queued
        }
    }

    /**
     * R337: Replay durably deferred sync events for a book imported after an earlier pull.
     */
    fun reconcileDeferredEventsForBook(book: SyncBookRef): Int {
        val scope = queueScope()
        val isCurrent = { scopeIsActive(scope) }
        if (!isCurrent() || store.isLegacyCheckpoint(scope) ||
            store.isRecoveryPaused(scope) || store.rebuildThrough(scope) != null
        ) return 0
        return try {
            replayDeferred(scope, store.listDeferredEventsForBook(scope, book.contentSha256, book.editionGroupId), isCurrent).first
        } catch (_: SyncDestinationChanged) {
            0
        }
    }

    fun syncNow(expectedScope: String? = null): SyncRunResult = syncWithBinding(expectedScope, archiveLegacyPending = false)

    internal fun recoverLog(): SyncRunResult = syncWithBinding(null, archiveLegacyPending = true)

    private fun syncWithBinding(expectedScope: String?, archiveLegacyPending: Boolean): SyncRunResult {
        val binding = activeBinding() ?: return SyncRunResult.Disabled
        if ((expectedScope != null && binding.scope != expectedScope) || !binding.stillCurrent()) return SyncRunResult.Disabled
        return try {
            syncBound(binding, archiveLegacyPending)
        } catch (_: SyncDestinationChanged) {
            SyncRunResult.Disabled
        }
    }

    private fun syncBound(
        binding: SyncTransportBinding,
        archiveLegacyPending: Boolean,
        mayRebuildDivergent: Boolean = archiveLegacyPending,
    ): SyncRunResult {
        val (scope, transport) = binding
        var cursor = store.getLastServerSeq(scope)
        var latestSeq = cursor
        var pushed = 0
        var applied = 0
        var duplicates = 0
        var conflicts = 0
        var pulled = 0
        var pushError: String? = null
        var writeBlocked = false

        try {
            val ownerMatches = transport.verifiedOwnerMatches()
            if (!binding.stillCurrent()) return SyncRunResult.Disabled
            if (!ownerMatches) {
                return SyncRunResult.RecoveryRequired(
                    "The server no longer identifies this reading-sync account. Verify the server and sign in again. Pending changes remain on this device.",
                )
            }
        } catch (_: SyncDestinationChanged) {
            return SyncRunResult.Disabled
        } catch (e: IOException) {
            if (!binding.stillCurrent()) return SyncRunResult.Disabled
            return SyncRunResult.Offline(e.message ?: "Could not verify the reading-sync account", latestSeq = latestSeq)
        }
        if (!binding.stillCurrent()) return SyncRunResult.Disabled

        // An old sequence alone doesn't identify a history. A complete authenticated replay
        // establishes the new baseline, and any writes with unverifiable bases require review.
        if (store.isLegacyCheckpoint(scope)) {
            if (!binding.withApprovedWrite { store.startLogRebuild(scope, archiveLegacyPending) }) {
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
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
                if (page.latestSeq < seq || page.events.none { it.serverSeq == seq && it.eventId == eventId }) {
                    if (mayRebuildDivergent && binding.withApprovedWrite { store.startLogRebuild(scope, archivePending = true, divergent = true) }) {
                        return syncBound(binding, archiveLegacyPending = true, mayRebuildDivergent = false)
                    }
                    return rolledBack(binding)
                }
            }
        } catch (e: IOException) {
            if (e is SyncDestinationChanged || !binding.stillCurrent()) return SyncRunResult.Disabled
            return SyncRunResult.Offline(e.message ?: "Could not verify the reading-sync log", latestSeq = latestSeq)
        }
        if (mayRebuildDivergent && store.isRecoveryPaused(scope) &&
            binding.withApprovedWrite { store.startLogRebuild(scope, archivePending = true, divergent = true) }
        ) return syncBound(binding, archiveLegacyPending = true, mayRebuildDivergent = false)
        binding.withApprovedWrite { store.setRecoveryPaused(scope, false) }

        try {
            while (!archiveLegacyPending && historicalThrough == null && binding.stillCurrent()) {
                val (batch, body) = preparePushBatch(binding) ?: break
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
                val resp = transport.pushEvents(body)
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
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
                            binding.withApprovedWrite {
                                acknowledgePush(event, result)
                            }
                            if (result.status == "applied") applied++ else duplicates++
                        }
                        "conflict" -> {
                            val reviewRecorded = binding.withApprovedWrite {
                                val chain = store.outboxForEntity(event)
                                if (chain.any { it.eventId != event.eventId && it.submitted }) return@withApprovedWrite false
                                val latest = chain.lastOrNull() ?: event
                                handlePushConflict(latest, result, preserveVisibleLocal = latest.eventId != event.eventId)
                                for (pending in chain) store.removeOutbox(pending.eventId)
                                true
                            }
                            if (!reviewRecorded) {
                                binding.withApprovedWrite { store.setRecoveryPaused(scope, true) }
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
            if (e is SyncDestinationChanged || !binding.stillCurrent()) return SyncRunResult.Disabled
            if (e is ReaderApiException && e.problem == ReaderApiProblem.SYNC_STORAGE_FULL) {
                // Leave submitted events intact. The next attempt must use the same IDs and bytes.
                writeBlocked = true
            } else {
                pushError = e.message ?: "Could not send reading-sync edits"
            }
        }

        val recoveryConflicts = if (historicalThrough != null) {
            store.listUnresolvedConflicts().filter { it.destinationScope == scope }.groupBy { it.entityType to it.syncId }
        } else emptyMap()

        try {
            while (binding.stillCurrent()) {
                val pull = transport.pullEvents(cursor, 100)
                if (!binding.stillCurrent()) return SyncRunResult.Disabled
                val outstandingAnchor = store.getPushAnchor(scope)?.takeIf { it.first > cursor }
                if (pull.latestSeq < maxOf(cursor, outstandingAnchor?.first ?: 0L)) return rolledBack(binding)
                val events = pull.events.filter { it.serverSeq > cursor }
                if (outstandingAnchor != null && events.any { it.serverSeq >= outstandingAnchor.first } &&
                    events.none { it.serverSeq == outstandingAnchor.first && it.eventId == outstandingAnchor.second }
                ) return rolledBack(binding)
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
                binding.withApprovedWrite {
                    for (ev in events) {
                        if (historicalThrough != null && ((ev.entityType to ev.syncId) in recoveryConflicts ||
                                store.hasParkedOutboxFor(ev.entityType, ev.syncId, scope))
                        ) {
                            store.saveDeferredEvent(scope, ev)
                        } else if ((ev.deviceId == deviceId &&
                                (historicalThrough == null || ev.entityType == SyncEntityType.POSITION)) ||
                            (historicalThrough != null && ev.serverSeq <= historicalThrough && ev.entityType == SyncEntityType.POSITION)
                        ) {
                            // Ordinary own echoes only acknowledge edits. A rebuilt baseline needs
                            // their entity payloads too, but must not replay historical positions.
                            val book = resolveBookForRemoteEvent(ev, scope)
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
            // R655: Run pending book restoration AFTER the pull loop advances `cursor` past any
            // writes acknowledged in this sync, and clear markers only when push succeeded cleanly.
            if (historicalThrough == null && cursor > 0L && binding.stillCurrent()) {
                val pendingShas = store.listPendingBookRehydrationShas(scope)
                if (pendingShas.isNotEmpty()) {
                    pulled += rehydrateRemovedBooks(
                        binding,
                        cursor,
                        pendingShas,
                        clearMarkers = pushError == null && !writeBlocked,
                    )
                    if (!binding.stillCurrent()) return SyncRunResult.Disabled
                }
            }
        } catch (e: IOException) {
            if (e is SyncDestinationChanged || !binding.stillCurrent()) return SyncRunResult.Disabled
            if (historicalThrough == null && binding.stillCurrent()) {
                conflicts += replayDeferred(scope, store.listDeferredEventsForScope(scope)) { binding.stillCurrent() }.second
            }
            return SyncRunResult.Offline(pushError ?: e.message ?: "Could not pull reading-sync edits", pulled, conflicts, latestSeq)
        }
        if (!binding.stillCurrent()) return SyncRunResult.Disabled
        if (historicalThrough != null) {
            conflicts += finishRebuild(binding, historicalThrough, recoveryConflicts)
        }
        conflicts += replayDeferred(scope, store.listDeferredEventsForScope(scope)) { binding.stillCurrent() }.second
        if (writeBlocked) return SyncRunResult.WriteBlocked(pulled, conflicts, latestSeq)
        if (pushError != null) return SyncRunResult.Offline(pushError, pulled, conflicts, latestSeq)
        return SyncRunResult.Synced(pushed, applied, duplicates, conflicts, pulled, latestSeq)
    }

    private fun preparePushBatch(binding: SyncTransportBinding): Pair<List<SyncOutboxEvent>, String>? = binding.withApprovedWrite {
        val scope = binding.scope
        val seenOversizedIds = HashSet<String>()
        while (true) {
            val candidates = store.listOutbox(64, scope)
            if (candidates.isEmpty()) return@withApprovedWrite null

            val batch = ArrayList<SyncOutboxEvent>(candidates.size)
            val seen = HashSet<Pair<SyncEntityType, String>>()
            val prefix = SyncWireCodec.pushBatchPrefix(deviceId, deviceLabel)
            val body = StringBuilder(prefix)
            var bytes = prefix.toByteArray(Charsets.UTF_8).size + 2 // closing ]}
            var isolatedAny = false
            for (event in candidates) {
                if (event.eventId in seenOversizedIds) continue
                if (store.blockingConflictId(event.entityType, event.syncId, scope) != null) continue
                // R824: Isolate persisted outbox rows with control characters in editionGroupId
                // and re-queue the intent under a sanitized printable ID with a fresh eventId.
                if (SyncWireCodec.hasControlChars(event.editionGroupId)) {
                    val sanitizedEdition = SyncWireCodec.sanitizePersistedEditionGroupId(event.editionGroupId)
                    val sanitizedSyncId = if (event.entityType == SyncEntityType.POSITION &&
                        event.syncId == SyncWireCodec.positionSyncId(event.editionGroupId)
                    ) {
                        SyncWireCodec.positionSyncId(sanitizedEdition)
                    } else {
                        event.syncId
                    }
                    if (event.submitted) store.isolateOversizedOutbox(event.eventId)
                    else store.removeOutbox(event.eventId)
                    store.enqueueOutbox(
                        event.copy(
                            eventId = UUID.randomUUID().toString(),
                            syncId = sanitizedSyncId,
                            editionGroupId = sanitizedEdition,
                            submitted = false,
                        ),
                    )
                    if (seenOversizedIds.add(event.eventId)) isolatedAny = true
                    continue
                }
                // R691: Isolate oversized per-event payloads (including legacy submitted rows)
                // without altering bytes under an existing eventId or blocking later valid edits.
                val payloadBytes = event.payloadJson.toByteArray(Charsets.UTF_8).size
                if (payloadBytes > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES) {
                    when (event.entityType) {
                        SyncEntityType.BOOKMARK -> store.setBookmarkOversizedBytes(scope, event.syncId, payloadBytes)
                        SyncEntityType.ANNOTATION -> store.setAnnotationOversizedBytes(scope, event.syncId, payloadBytes)
                        SyncEntityType.POSITION -> Unit
                    }
                    store.isolateOversizedOutbox(event.eventId)
                    if (seenOversizedIds.add(event.eventId)) isolatedAny = true
                    continue
                }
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
            if (batch.isNotEmpty()) return@withApprovedWrite batch to body.append("]}").toString()
            if (!isolatedAny) return@withApprovedWrite null
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun rehydrateRemovedBooks(
        binding: SyncTransportBinding,
        cursor: Long,
        pendingShas: Set<String>,
        clearMarkers: Boolean = true,
    ): Int {
        val scope = binding.scope
        val transport = binding.transport
        val pendingBooks = pendingShas.mapNotNull { sha ->
            store.findBookForSync(sha, "")?.takeIf { it.contentSha256.equals(sha, ignoreCase = true) }
        }
        if (pendingBooks.isEmpty()) {
            if (clearMarkers) {
                binding.withApprovedWrite {
                    for (sha in pendingShas) store.clearPendingBookRehydration(scope, sha)
                }
            }
            return 0
        }

        val latestByEntity = LinkedHashMap<Pair<SyncEntityType, String>, SyncRemoteEvent>()
        val matchedExactShas = HashMap<Pair<SyncEntityType, String>, MutableSet<String>>()
        var scanSeq = 0L
        while (scanSeq < cursor) {
            if (!binding.stillCurrent()) return 0
            val page = transport.pullEvents(scanSeq, 100)
            if (!binding.stillCurrent()) return 0
            val events = page.events.filter { it.serverSeq > scanSeq && it.serverSeq <= cursor }
            if (events.isEmpty()) break
            for (ev in events) {
                if (ev.entityType == SyncEntityType.POSITION) continue
                val key = ev.entityType to ev.syncId
                val matchesAny = pendingBooks.any { b ->
                    (!ev.bookSha256.isNullOrBlank() && ev.bookSha256.equals(b.contentSha256, ignoreCase = true)) ||
                        SyncWireCodec.editionGroupIdMatches(b.title, b.author, ev.editionGroupId)
                }
                if (!matchesAny) continue
                for (b in pendingBooks) {
                    if (!ev.bookSha256.isNullOrBlank() && ev.bookSha256.equals(b.contentSha256, ignoreCase = true)) {
                        matchedExactShas.getOrPut(key) { HashSet() }.add(b.contentSha256!!.lowercase())
                    }
                }
                val prev = latestByEntity[key]
                if (prev == null || ev.revision > prev.revision ||
                    (ev.revision == prev.revision && ev.serverSeq > prev.serverSeq)
                ) {
                    latestByEntity[key] = ev
                }
            }
            val lastSeq = events.last().serverSeq
            if (lastSeq >= cursor || !page.hasMore) break
            scanSeq = lastSeq
        }

        var restored = 0
        binding.withApprovedWrite {
            for ((key, ev) in latestByEntity) {
                val (type, syncId) = key
                if (store.hasPendingOutboxFor(type, syncId, scope) ||
                    store.blockingConflictId(type, syncId, scope) != null ||
                    store.hasScopedEntity(type, syncId, scope)
                ) continue

                val exactMatches = matchedExactShas[key].orEmpty()
                val targetBook = pendingBooks.firstOrNull {
                    !ev.bookSha256.isNullOrBlank() && ev.bookSha256.equals(it.contentSha256, ignoreCase = true)
                } ?: run {
                    val routed = store.findBookForSync(ev.bookSha256, ev.editionGroupId)
                    pendingBooks.firstOrNull { it.bookId == routed?.bookId }
                } ?: pendingBooks.firstOrNull {
                    it.contentSha256?.lowercase() in exactMatches
                } ?: continue

                val knownRev = store.getEntityRevision(type, targetBook.bookId, syncId, scope)
                if (ev.revision < knownRev) continue
                if (store.isEntityTombstoned(type, syncId, scope, ev.revision)) continue

                if (ev.op == SyncOp.DELETE) {
                    if (ev.revision > knownRev) {
                        store.recordEntityRevision(type, targetBook.bookId, syncId, scope, ev.revision, SyncOp.DELETE)
                    }
                } else {
                    val payload = SyncWireCodec.parseJsonObject(ev.payloadJson)
                        ?: throw IOException("Invalid reading-sync event payload")
                    applyEntityPayload(
                        type, targetBook.bookId, targetBook.contentSha256, ev.bookSha256, syncId, scope,
                        SyncOp.UPSERT, payload, ev.revision, ev.clientUpdatedAtMs,
                    )
                    restored++
                }
            }
            if (clearMarkers) {
                for (sha in pendingShas) store.clearPendingBookRehydration(scope, sha)
            }
        }
        return restored
    }

    private fun finishRebuild(
        binding: SyncTransportBinding,
        historicalThrough: Long,
        recoveryConflicts: Map<Pair<SyncEntityType, String>, List<SyncConflictRecord>>,
    ): Int = binding.withApprovedWrite {
        val scope = binding.scope
        var conflicts = 0
        val parked = store.listParkedOutbox(scope).groupBy { it.entityType to it.syncId }
        // R495: Re-read current unresolved conflicts inside the commit transaction so any local
        // edit/delete performed while recovery was pulling history is never overwritten.
        val currentConflicts = store.listUnresolvedConflicts()
            .filter { it.destinationScope == scope }
            .groupBy { it.entityType to it.syncId }
        val recoveryKeys = parked.keys + currentConflicts.keys
        if (recoveryKeys.isNotEmpty()) {
            val byEntity = store.listDeferredEventsForScope(scope).groupBy { it.entityType to it.syncId }
            for (key in recoveryKeys) {
                val history = byEntity[key].orEmpty()
                val latest = parked[key]?.lastOrNull()
                val previous = currentConflicts[key].orEmpty()
                val remote = history.lastOrNull()
                val receipt = latest?.takeIf { it.submitted }?.let { submitted ->
                    history.firstOrNull {
                        it.eventId == submitted.eventId && it.deviceId == deviceId && it.op == submitted.op &&
                            it.revision == submitted.baseRevision + 1L &&
                            SyncWireCodec.parseJsonObject(it.payloadJson) == SyncWireCodec.parseJsonObject(submitted.payloadJson)
                    }
                }
                if (receipt != null && previous.isEmpty()) {
                    store.recordEntityRevision(receipt.entityType, latest.bookId, receipt.syncId, scope, receipt.revision, receipt.op)
                    for (ev in history) {
                        if (ev.serverSeq <= receipt.serverSeq) {
                            store.removeDeferredEvent(scope, ev.serverSeq, ev.eventId)
                        } else if (ev.entityType == SyncEntityType.POSITION && ev.serverSeq <= historicalThrough) {
                            store.recordEntityRevision(ev.entityType, latest.bookId, ev.syncId, scope, ev.revision, ev.op)
                            store.removeDeferredEvent(scope, ev.serverSeq, ev.eventId)
                        }
                    }
                    continue
                }

                val remoteJson = remote?.let(::remoteEnvelope) ?: SyncConflictRecord.CONFIRMED_ABSENCE
                val conflict = previous.lastOrNull()
                val bookId = latest?.bookId ?: requireNotNull(conflict).bookId
                val localJson = latest?.let(::localEnvelope) ?: requireNotNull(conflict).localJson
                val oversized = if (key.first == SyncEntityType.ANNOTATION) {
                    val intent = SyncWireCodec.parseJsonObject(localJson)
                    if (intent?.get("op") != SyncOp.DELETE.wire) {
                        findOversizedLocalAnnotation(
                            syncId = key.second,
                            scope = scope,
                            fallbackEditionGroupId = intent?.get("editionGroupId") as? String,
                            fallbackBookSha256 = intent?.get("bookSha256") as? String,
                        )
                    } else null
                } else null
                val resolvedBookId = oversized?.bookId ?: bookId
                val fullLocalJson = if (oversized != null && oversized.editionGroupId.isNotBlank()) {
                    localEnvelope(SyncOp.UPSERT, oversized.editionGroupId, oversized.bookSha256, oversized.payloadJson)
                } else localJson
                for (row in previous) store.markConflictResolved(row.id)
                persistConflict(
                    SyncConflictRecord(
                        entityType = key.first,
                        syncId = key.second,
                        bookId = resolvedBookId,
                        localJson = fullLocalJson,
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
        for (sha in store.listPendingBookRehydrationShas(scope)) {
            if (store.findBookForSync(sha, "")?.contentSha256.equals(sha, ignoreCase = true)) {
                store.clearPendingBookRehydration(scope, sha)
            }
        }
        store.finishLogRebuild(scope)
        conflicts
    }

    private fun scopeIsActive(scope: String): Boolean = maySync() && queueScope() == scope

    private fun rolledBack(binding: SyncTransportBinding): SyncRunResult.RecoveryRequired {
        binding.withApprovedWrite { store.setRecoveryPaused(binding.scope, true) }
        return SyncRunResult.RecoveryRequired(
            "The reading-sync server history changed. Sync is paused to protect local edits. " +
                "Reconnect to the original server history, or open Narration server → Recover reading sync to review your changes against the current history.",
        )
    }

    private fun replayDeferred(scope: String, events: List<SyncRemoteEvent>, isCurrent: () -> Boolean): Pair<Int, Int> {
        var replayed = 0
        var conflicts = 0
        for (ev in events) {
            approvedWrite(isCurrent) {
                // Ordinary own echoes are never deferred. Same-device annotations and
                // bookmarks here came from an authenticated rebuild, even on later import.
                val outcome = if (ev.deviceId == deviceId && ev.entityType == SyncEntityType.POSITION) {
                    RemoteOutcome.HANDLED
                } else applyRemoteEvent(ev, scope)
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
        if (successor != null && !successor.submitted && successor.baseRevision <= event.baseRevision) {
            store.rebaseUnsubmittedOutbox(successor, result.revision)
        }
        store.savePushAnchor(scope, result.serverSeq, event.eventId)
        store.removeOutbox(event.eventId)
    }

    internal fun conflictResolutions(conflict: SyncConflictRecord): List<SyncConflictResolution> {
        val binding = activeBinding() ?: return emptyList()
        return resolutionPlan(conflict, binding)?.choices.orEmpty()
    }

    /** R836: Resolves the verified local destination for a reading-position conflict. */
    internal fun positionConflictDisplayInfo(conflict: SyncConflictRecord): SyncPositionConflictDisplayInfo? {
        if (conflict.entityType != SyncEntityType.POSITION) return null
        val binding = activeBinding() ?: return null
        val plan = resolutionPlan(conflict, binding) ?: return null
        val pos = plan.remotePosition ?: return null
        val remoteSha = plan.remote?.bookSha?.takeIf { it.isNotBlank() }
        val localSha = plan.bookSha?.takeIf { it.isNotBlank() }
        val isDifferentEdition = remoteSha != null && localSha != null && !remoteSha.equals(localSha, ignoreCase = true)
        return SyncPositionConflictDisplayInfo(
            resolvedSpineIndex = pos.spineIndex,
            resolvedBlockIndex = pos.blockIndex,
            isDifferentEdition = isDifferentEdition,
        )
    }

    fun resolveConflict(
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val binding = activeBinding() ?: return false
        if (!conflict.matchesDestination(binding.scope)) return false
        return try {
            binding.withApprovedWrite {
                val plan = resolutionPlan(conflict, binding) ?: return@withApprovedWrite false
                if (resolution !in plan.choices) return@withApprovedWrite false
                val scope = binding.scope
                val type = conflict.entityType
                val keepBoth = resolution == SyncConflictResolution.KEEP_BOTH
                if (resolution == SyncConflictResolution.KEEP_REMOTE || keepBoth) {
                    val remote = requireNotNull(plan.remote)
                    if (type == SyncEntityType.POSITION) {
                        plan.remotePosition?.let { position ->
                            applyPosition(conflict.bookId, conflict.syncId, scope, position, conflict.serverRevision, conflict.remoteUpdatedAtMs)
                        }
                    } else {
                        val remoteSha = SyncWireCodec.parseJsonObject(conflict.remoteJson)?.get("bookSha256") as? String
                        applyEntityPayload(
                            type, conflict.bookId, plan.bookSha, remoteSha, conflict.syncId, scope,
                            remote.op, remote.payload, conflict.serverRevision, conflict.remoteUpdatedAtMs,
                        )
                    }
                    if (type == SyncEntityType.ANNOTATION) store.setAnnotationOversizedBytes(scope, conflict.syncId, null)
                    if (type == SyncEntityType.BOOKMARK) store.setBookmarkOversizedBytes(scope, conflict.syncId, null)
                }
                if (resolution != SyncConflictResolution.KEEP_REMOTE) {
                    val syncId = if (keepBoth) "ann-" + UUID.randomUUID().toString() else conflict.syncId
                    val base = if (keepBoth) 0L else conflict.serverRevision
                    if (type != SyncEntityType.POSITION) {
                        applyEntityPayload(type, conflict.bookId, plan.bookSha, plan.bookSha, syncId, scope, plan.localOp, plan.localPayload, base, nowMs)
                    }
                    val payloadJson = if (plan.localOp == SyncOp.DELETE) "{}" else SyncWireCodec.encodeAny(plan.localPayload)
                    val oversized = if ((type == SyncEntityType.ANNOTATION || type == SyncEntityType.BOOKMARK) && plan.localOp == SyncOp.UPSERT) {
                        payloadJson.toByteArray(Charsets.UTF_8).size.takeIf { it > SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES }
                    } else null
                    if (type == SyncEntityType.ANNOTATION) store.setAnnotationOversizedBytes(scope, syncId, oversized)
                    if (type == SyncEntityType.BOOKMARK) store.setBookmarkOversizedBytes(scope, syncId, oversized)
                    if (oversized == null) {
                        store.enqueueOutbox(
                            SyncOutboxEvent(
                                eventId = "ev-" + UUID.randomUUID().toString(), entityType = type, syncId = syncId,
                                bookId = conflict.bookId, bookSha256 = plan.bookSha, editionGroupId = plan.editionGroup, baseRevision = base,
                                op = plan.localOp, payloadJson = payloadJson, clientUpdatedAtMs = nowMs, destinationScope = scope,
                            ),
                        )
                    }
                }
                // Older cards for this entity cannot be used to undo this choice.
                for (row in store.listUnresolvedConflicts()) {
                    if (row.destinationScope == scope && row.entityType == type && row.syncId == conflict.syncId) {
                        store.markConflictResolved(row.id)
                    }
                }
                true
            }
        } catch (_: SyncDestinationChanged) {
            false
        }
    }

    private data class ConflictVersion(val op: SyncOp, val payload: Map<String, Any?>, val bookSha: String? = null)

    private data class ResolutionPlan(
        val localOp: SyncOp,
        val localPayload: Map<String, Any?>,
        val remote: ConflictVersion?,
        val remotePosition: ResolvedPosition?,
        val bookSha: String?,
        val editionGroup: String,
        val choices: List<SyncConflictResolution>,
    )

    @Suppress("UNCHECKED_CAST")
    private fun resolutionPlan(conflict: SyncConflictRecord, binding: SyncTransportBinding): ResolutionPlan? {
        val scope = binding.scope
        if (!conflict.matchesDestination(scope) || !binding.stillCurrent() || store.isRecoveryPaused(scope) ||
            store.isLegacyCheckpoint(scope) || store.rebuildThrough(scope) != null
        ) return null
        val saved = store.findUnresolvedConflict(conflict.id) ?: return null
        // The row may have changed in place while the dialog was open (e.g. a newer edit).
        if (saved != conflict || store.findLatestConflict(saved.entityType, saved.syncId, scope)?.id != saved.id ||
            store.getEntityRevision(saved.entityType, saved.bookId, saved.syncId, scope) > saved.serverRevision ||
            store.hasPendingOutboxFor(saved.entityType, saved.syncId, scope)
        ) return null
        val local = SyncWireCodec.parseJsonObject(saved.localJson) ?: return null
        val localOp = SyncOp.fromWire(local["op"] as? String) ?: SyncOp.UPSERT
        val localPayload = (local["payload"] as? Map<String, Any?>) ?: local
        if (localOp == SyncOp.UPSERT && saved.entityType == SyncEntityType.ANNOTATION && !hasNotePayload(localPayload)) return null
        val bookSha = local["bookSha256"] as? String
        val edition = local["editionGroupId"] as? String ?: saved.syncId.removePrefix("pos:")
        val remote = remoteVersion(saved)
        if (saved.entityType == SyncEntityType.ANNOTATION) {
            val current = store.getAnnotationBySyncId(saved.syncId, scope)
            fun matches(version: ConflictVersion): Boolean = if (version.op == SyncOp.DELETE) {
                current == null
            } else {
                current?.matchesNote(saved.bookId, bookSha, version.payload, version.bookSha) == true
            }
            if (!matches(ConflictVersion(localOp, localPayload, bookSha)) && (remote == null || !matches(remote))) return null
        }
        val isPosition = saved.entityType == SyncEntityType.POSITION
        val positionBook = if (isPosition) {
            store.findBookForSync(bookSha, edition)?.takeIf { it.bookId == saved.bookId }
                ?: bookSha?.let { store.findBookForSync(null, edition)?.takeIf { it.bookId == saved.bookId } }
        } else null
        val remotePosition = if (positionBook != null && remote?.op == SyncOp.UPSERT) {
            resolvePosition(positionBook, remote.bookSha, remote.payload)
        } else null
        val canKeepRemote = remote != null && (!isPosition || remotePosition != null ||
            (remote.op == SyncOp.DELETE && saved.serverRevision == 0L))
        val choices = buildList {
            if (canKeepRemote) add(SyncConflictResolution.KEEP_REMOTE)
            add(SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION)
            if (canKeepRemote && saved.entityType == SyncEntityType.ANNOTATION && localOp == SyncOp.UPSERT &&
                saved.serverRevision > 0L
            ) add(SyncConflictResolution.KEEP_BOTH)
        }
        val sameEditionBook = positionBook?.takeIf {
            (bookSha == null && it.contentSha256 == null) ||
                (!bookSha.isNullOrBlank() && bookSha.equals(it.contentSha256, ignoreCase = true))
        }
        val resolvedLocalPayload = if (isPosition && localOp == SyncOp.UPSERT) {
            verifiedLocalPositionPayload(localPayload, bookSha, sameEditionBook)
        } else localPayload
        val localBookSha = if (isPosition) sameEditionBook?.contentSha256 ?: bookSha else bookSha
        return ResolutionPlan(localOp, resolvedLocalPayload, remote, remotePosition, localBookSha, edition, choices)
    }

    @Suppress("UNCHECKED_CAST")
    private fun remoteVersion(conflict: SyncConflictRecord): ConflictVersion? {
        val remote = SyncWireCodec.parseJsonObject(conflict.remoteJson) ?: return null
        val deleted = remote["deleted"] as? Boolean
        val payload = remote["payload"] as? Map<String, Any?>
        if (deleted != null && payload != null && (deleted || conflict.entityType != SyncEntityType.ANNOTATION || hasNotePayload(payload))) {
            return ConflictVersion(if (deleted) SyncOp.DELETE else SyncOp.UPSERT, payload, remote["bookSha256"] as? String)
        }
        if (conflict.entityType == SyncEntityType.POSITION && remote["blockIndex"] is Number) {
            return ConflictVersion(SyncOp.UPSERT, remote)
        }
        // History recovery reviewed an authenticated log with no entry for this entity.
        if (conflict.hasConfirmedRemoteAbsence) {
            return ConflictVersion(SyncOp.DELETE, emptyMap())
        }
        return null
    }

    private fun hasNotePayload(payload: Map<String, Any?>): Boolean =
        payload["noteText"] is String || payload["quote"] is String

    private fun BookAnnotation.matchesNote(
        bookId: String,
        bookSha: String?,
        payload: Map<String, Any?>,
        sourceBookSha: String? = bookSha,
    ): Boolean {
        if (this.bookId != bookId || kind != AnnotationKind.fromCode(payload["kind"] as? String) ||
            colorHex != ((payload["colorHex"] as? String) ?: "#FDE047") ||
            noteText != (payload["noteText"] as? String).orEmpty() ||
            SyncWireCodec.truncateUtf16Safe(quote, 512) !=
            SyncWireCodec.truncateUtf16Safe((payload["quote"] as? String).orEmpty(), 512)
        ) return false
        val sameCoords = (payload["spineIndex"] as? Number)?.toInt()?.let { it == spineIndex } != false &&
            (payload["blockIndex"] as? Number)?.toInt()?.let { it == blockIndex } != false &&
            (payload["startOffset"] as? Number)?.toInt()?.let { it == startOffset } != false &&
            (payload["endOffset"] as? Number)?.toInt()?.let { it == endOffset } != false
        if (sameCoords) return true
        val coords = resolveLocatorFromPayload(bookId, bookSha, sourceBookSha, payload)
        return coords.spineIndex == spineIndex && coords.blockIndex == blockIndex &&
            coords.startOffset == startOffset && coords.endOffset == endOffset
    }

    private fun encodeAnnotation(annotation: BookAnnotation, locatorJson: String? = annotation.locatorJson): String =
        SyncWireCodec.encodeAnnotationPayload(
            annotation.kind.code, annotation.colorHex, annotation.noteText, annotation.quote,
            annotation.spineIndex, annotation.blockIndex, annotation.startOffset, annotation.endOffset, locatorJson,
            createdAtMs = annotation.createdAtMs.takeIf { it > 0L },
        )

    private data class OversizedLocalAnnotation(
        val annotation: BookAnnotation,
        val payloadJson: String,
        val bookId: String,
        val bookSha256: String?,
        val editionGroupId: String,
    )

    private fun findOversizedLocalAnnotation(
        syncId: String,
        scope: String,
        fallbackBook: SyncBookRef? = null,
        fallbackEditionGroupId: String? = null,
        fallbackBookSha256: String? = null,
    ): OversizedLocalAnnotation? {
        val current = store.getAnnotationBySyncId(syncId, scope) ?: return null
        val payload = encodeAnnotation(current).takeUnless(SyncWireCodec::isPayloadWithinServerLimit) ?: return null
        val locatorSha = current.locator()?.contentSha256
        val localBook = if (fallbackBook != null && fallbackBook.bookId == current.bookId) {
            fallbackBook
        } else {
            store.findBookById(current.bookId)
                ?: store.findBookForSync(locatorSha, fallbackEditionGroupId ?: fallbackBook?.editionGroupId.orEmpty())
                    ?.takeIf { it.bookId == current.bookId }
        }
        val bookSha = localBook?.contentSha256
            ?: locatorSha
            ?: fallbackBookSha256.takeIf { fallbackBook == null || fallbackBook.bookId == current.bookId }
        val editionGroup = localBook?.editionGroupId
            ?: fallbackEditionGroupId
            ?: fallbackBook?.editionGroupId
            ?: ""
        return OversizedLocalAnnotation(
            annotation = current,
            payloadJson = payload,
            bookId = current.bookId,
            bookSha256 = bookSha,
            editionGroupId = editionGroup,
        )
    }

    private fun persistConflict(conflict: SyncConflictRecord) {
        if (store.recordConflict(conflict) <= 0L) throw IOException("Failed to persist reading-sync conflict")
    }

    private fun handlePushConflict(orig: SyncOutboxEvent, res: SyncPushResultItem, preserveVisibleLocal: Boolean) {
        val remote = res.serverEntityJson?.let {
            SyncWireCodec.parseJsonObject(it) ?: throw IOException("Invalid reading-sync conflict snapshot")
        }
        val remoteUpdatedAtMs = (remote?.get("clientUpdatedAtMs") as? Number)?.toLong() ?: 0L
        val oversized = if (orig.entityType == SyncEntityType.ANNOTATION && orig.op == SyncOp.UPSERT) {
            findOversizedLocalAnnotation(
                syncId = orig.syncId,
                scope = orig.destinationScope,
                fallbackEditionGroupId = orig.editionGroupId,
                fallbackBookSha256 = orig.bookSha256,
            )
        } else null
        val conflict = SyncConflictRecord(
            entityType = orig.entityType,
            syncId = orig.syncId,
            bookId = oversized?.bookId ?: orig.bookId,
            localJson = if (oversized == null) localEnvelope(orig) else localEnvelope(orig.op, oversized.editionGroupId, oversized.bookSha256, oversized.payloadJson),
            remoteJson = res.serverEntityJson ?: "{}",
            remoteDeviceLabel = (remote?.get("deviceLabel") as? String).orEmpty(),
            remoteUpdatedAtMs = remoteUpdatedAtMs,
            serverRevision = res.revision,
            destinationScope = orig.destinationScope,
            blocksPush = true,
        )
        persistConflict(conflict)
        val scope = orig.destinationScope
        val version = remoteVersion(conflict) ?: return
        if (preserveVisibleLocal || oversized != null || orig.entityType == SyncEntityType.POSITION ||
            res.revision < store.getEntityRevision(orig.entityType, orig.bookId, orig.syncId, scope)
        ) return
        if (orig.entityType == SyncEntityType.ANNOTATION) {
            val current = store.getAnnotationBySyncId(orig.syncId, scope)
            if (current != null) {
                val queuedPayload = SyncWireCodec.parseJsonObject(orig.payloadJson) ?: return
                if (orig.op == SyncOp.DELETE || !current.matchesNote(orig.bookId, orig.bookSha256, queuedPayload)) return
            }
        }
        val remoteBookSha = remote?.get("bookSha256") as? String
        applyEntityPayload(orig.entityType, orig.bookId, orig.bookSha256, remoteBookSha, orig.syncId, scope,
            version.op, version.payload, res.revision, remoteUpdatedAtMs)
        if (orig.entityType == SyncEntityType.ANNOTATION) store.setAnnotationOversizedBytes(scope, orig.syncId, null)
    }

    private fun resolveBookForRemoteEvent(ev: SyncRemoteEvent, scope: String): SyncBookRef? {
        // R650: Prefer an already-bound local book for this (entityType, syncId, scope) before
        // falling back to SHA/edition-group lookup so edits and deletions keep flowing even if
        // a different EPUB edition was renamed locally.
        if (ev.entityType != SyncEntityType.POSITION) {
            store.findBookIdForScopedEntity(ev.entityType, ev.syncId, scope)
                ?.let(store::findBookById)
                ?.let { return it }
        }
        return store.findBookForSync(ev.bookSha256, ev.editionGroupId)
    }

    private fun applyRemoteEvent(ev: SyncRemoteEvent, scope: String): RemoteOutcome {
        val book = resolveBookForRemoteEvent(ev, scope) ?: return RemoteOutcome.DEFERRED
        // #450: Ignore earlier/equal revisions before comparing coordinates or recording conflicts.
        if (ev.revision <= store.getEntityRevision(ev.entityType, book.bookId, ev.syncId, scope)) return RemoteOutcome.HANDLED
        if (store.hasPendingOutboxFor(ev.entityType, ev.syncId, scope)) return RemoteOutcome.DEFERRED
        val payload = SyncWireCodec.parseJsonObject(ev.payloadJson) ?: throw IOException("Invalid reading-sync event payload")
        val blocker = store.blockingConflictId(ev.entityType, ev.syncId, scope)?.let(store::findUnresolvedConflict)
        if (blocker != null) {
            if (ev.revision < blocker.serverRevision || (ev.revision == blocker.serverRevision && remoteVersion(blocker) != null)) {
                return RemoteOutcome.HANDLED
            }
            // Refresh the review against the newer committed revision, without discarding local intent.
            val updated = blocker.copy(
                id = 0L, remoteJson = remoteEnvelope(ev), remoteDeviceLabel = ev.deviceLabel,
                remoteUpdatedAtMs = ev.clientUpdatedAtMs, serverRevision = ev.revision,
            )
            persistConflict(updated)
            if (ev.entityType == SyncEntityType.ANNOTATION) {
                val current = store.getAnnotationBySyncId(ev.syncId, scope)
                // R488: Resolve the existing in-scope annotation's local book (which may belong to
                // another installed edition of the same work than ev.bookSha256).
                val targetBookId = current?.bookId ?: blocker.bookId
                val blockerSha = SyncWireCodec.parseJsonObject(blocker.localJson)?.get("bookSha256") as? String
                val targetBook = if (targetBookId == book.bookId) {
                    book
                } else {
                    store.findBookById(targetBookId)
                        ?: store.findBookForSync(blockerSha, ev.editionGroupId)?.takeIf { it.bookId == targetBookId }
                }
                val targetSha = targetBook?.contentSha256 ?: blockerSha
                val previous = remoteVersion(blocker)
                val wasShowingRemote = previous != null && when (previous.op) {
                    SyncOp.UPSERT -> current != null && current.matchesNote(targetBookId, targetSha, previous.payload, previous.bookSha) &&
                        SyncWireCodec.isPayloadWithinServerLimit(encodeAnnotation(current))
                    SyncOp.DELETE -> current == null && SyncWireCodec.parseJsonObject(blocker.localJson)?.get("op") != SyncOp.DELETE.wire
                }
                if (wasShowingRemote) {
                    applyEntityPayload(ev.entityType, targetBookId, targetSha, ev.bookSha256, ev.syncId, scope,
                        ev.op, payload, ev.revision, ev.clientUpdatedAtMs)
                }
            }
            return RemoteOutcome.CONFLICT
        }
        if (ev.entityType == SyncEntityType.ANNOTATION) {
            val oversized = findOversizedLocalAnnotation(
                syncId = ev.syncId,
                scope = scope,
                fallbackBook = book,
                fallbackEditionGroupId = ev.editionGroupId,
            )
            if (oversized != null) {
                store.setAnnotationOversizedBytes(scope, ev.syncId, oversized.payloadJson.toByteArray(Charsets.UTF_8).size)
                persistConflict(SyncConflictRecord(
                    entityType = ev.entityType,
                    syncId = ev.syncId,
                    bookId = oversized.bookId,
                    localJson = localEnvelope(SyncOp.UPSERT, oversized.editionGroupId, oversized.bookSha256, oversized.payloadJson),
                    remoteJson = remoteEnvelope(ev), remoteDeviceLabel = ev.deviceLabel,
                    remoteUpdatedAtMs = ev.clientUpdatedAtMs, serverRevision = ev.revision,
                    destinationScope = scope, blocksPush = true,
                ))
                return RemoteOutcome.CONFLICT
            }
            store.setAnnotationOversizedBytes(scope, ev.syncId, null)
        }
        if (ev.entityType == SyncEntityType.POSITION && ev.op == SyncOp.UPSERT) {
            val canonicalPosId = SyncWireCodec.positionSyncId(book.editionGroupId)
            if (ev.syncId != canonicalPosId &&
                store.hasPendingOutboxFor(SyncEntityType.POSITION, canonicalPosId, scope)
            ) {
                return RemoteOutcome.DEFERRED
            }
            val resolved = resolvePosition(book, ev.bookSha256, payload) ?: return RemoteOutcome.DEFERRED
            val latest = store.findLatestConflict(ev.entityType, ev.syncId, scope)
            if (latest != null && ev.revision <= latest.serverRevision) return RemoteOutcome.HANDLED
            val (ch, blk) = store.getBookProgress(book.bookId)
            val competingLegacyHistory = ev.syncId != canonicalPosId &&
                store.getEntityRevision(SyncEntityType.POSITION, book.bookId, canonicalPosId, scope) > 0L &&
                (resolved.spineIndex != ch || resolved.blockIndex != blk)
            if (competingLegacyHistory ||
                resolved.spineIndex < ch || (resolved.spineIndex == ch && resolved.blockIndex < blk)
            ) {
                val locator = capturePositionLocator(book, ch, blk)
                val local = SyncWireCodec.encodePositionPayload(ch, blk, locator?.toJson())
                persistConflict(SyncConflictRecord(
                    entityType = ev.entityType,
                    syncId = ev.syncId,
                    bookId = book.bookId,
                    localJson = localEnvelope(ev.op, ev.editionGroupId, book.contentSha256, local),
                    remoteJson = remoteEnvelope(ev),
                    remoteDeviceLabel = ev.deviceLabel,
                    remoteUpdatedAtMs = ev.clientUpdatedAtMs,
                    serverRevision = ev.revision,
                    destinationScope = scope,
                ))
                return RemoteOutcome.CONFLICT
            }
            applyPosition(book.bookId, ev.syncId, scope, resolved, ev.revision, ev.clientUpdatedAtMs)
            // R837: Retire strictly older non-blocking POSITION conflicts superseded by this applied revision.
            for (c in store.listUnresolvedConflicts()) {
                if (c.entityType == SyncEntityType.POSITION &&
                    !c.blocksPush &&
                    c.bookId == book.bookId &&
                    c.syncId == ev.syncId &&
                    c.destinationScope == scope &&
                    c.serverRevision < ev.revision
                ) {
                    store.markConflictResolved(c.id)
                }
            }
        } else {
            applyEntityPayload(
                ev.entityType, book.bookId, book.contentSha256, ev.bookSha256, ev.syncId, scope, ev.op, payload, ev.revision, ev.clientUpdatedAtMs,
            )
        }
        return RemoteOutcome.HANDLED
    }

    private fun remoteEnvelope(ev: SyncRemoteEvent): String = buildString {
        append("{\"deleted\":").append(ev.op == SyncOp.DELETE)
        append(",\"deviceLabel\":").append(SyncWireCodec.jsonStr(ev.deviceLabel))
        append(",\"clientUpdatedAtMs\":").append(ev.clientUpdatedAtMs)
        if (!ev.bookSha256.isNullOrBlank()) append(",\"bookSha256\":").append(SyncWireCodec.jsonStr(ev.bookSha256))
        append(",\"payload\":").append(ev.payloadJson).append('}')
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

    private fun capturePositionLocator(book: SyncBookRef, spineIndex: Int, blockIndex: Int): PublicationLocator? {
        val spine = store.loadSpine(book.bookId)
        if (spineIndex !in spine.indices) return null
        val blocks = store.loadChapterBlocks(book.bookId, spineIndex)
        val block = blocks.firstOrNull { it.index == blockIndex } ?: return null
        return PublicationLocatorResolver.capturePosition(
            book.bookId, book.contentSha256, spine, spineIndex, block,
        )
    }

    private fun verifiedLocalPositionPayload(
        localPayload: Map<String, Any?>,
        bookSha: String?,
        sameEditionBook: SyncBookRef?,
    ): Map<String, Any?> {
        val ch = positionIndex(localPayload["spineIndex"] ?: localPayload["chapterIndex"]) ?: return localPayload
        val blk = positionIndex(localPayload["blockIndex"]) ?: return localPayload
        val existingLoc = PublicationLocator.fromJson(localPayload["locatorJson"] as? String)?.takeIf { loc ->
            loc.schemaVersion == PublicationLocator.CURRENT_SCHEMA_VERSION &&
                loc.publicationId.isNotBlank() && loc.spineHref.isNotBlank() &&
                loc.spineIndex == ch && loc.blockIndex == blk && loc.hrefOccurrence >= 0 &&
                loc.startOffset >= 0 && loc.endOffset > loc.startOffset &&
                loc.endOffset - loc.startOffset == loc.quote.length && loc.quote.isNotBlank() &&
                (loc.contentSha256.isNullOrBlank() || bookSha.isNullOrBlank() ||
                    loc.contentSha256.equals(bookSha, ignoreCase = true)) &&
                run {
                    val book = sameEditionBook ?: return@run true
                    val spine = store.loadSpine(book.bookId)
                    if (spine.isNotEmpty() && spine.getOrNull(ch)?.href != loc.spineHref) return@run false
                    val blocks = store.loadChapterBlocks(book.bookId, ch)
                    if (blocks.isEmpty()) return@run true
                    val block = blocks.firstOrNull { it.index == blk } ?: return@run false
                    loc.endOffset <= block.text.length &&
                        block.text.substring(loc.startOffset, loc.endOffset) == loc.quote
                }
        }
        if (existingLoc != null) return localPayload
        val recaptured = sameEditionBook?.let { capturePositionLocator(it, ch, blk) }
        return if (recaptured != null) {
            localPayload.toMutableMap().apply { put("locatorJson", recaptured.toJson()) }
        } else if ("locatorJson" in localPayload) {
            localPayload.toMutableMap().apply { remove("locatorJson") }
        } else localPayload
    }

    private data class ResolvedPosition(val spineIndex: Int, val blockIndex: Int, val locatorJson: String?)

    private fun resolvePosition(book: SyncBookRef, sourceSha: String?, payload: Map<String, Any?>): ResolvedPosition? {
        val loc = PublicationLocator.fromJson(payload["locatorJson"] as? String)
        if (!sourceSha.isNullOrBlank() && sourceSha.equals(book.contentSha256, ignoreCase = true)) {
            val spineIndex = positionIndex(payload["spineIndex"] ?: payload["chapterIndex"]) ?: return null
            val blockIndex = positionIndex(payload["blockIndex"]) ?: return null
            val locatorJson = loc?.takeIf {
                it.spineIndex == spineIndex && it.blockIndex == blockIndex &&
                    (it.contentSha256.isNullOrBlank() || it.contentSha256.equals(sourceSha, ignoreCase = true))
            }?.copy(publicationId = book.bookId, contentSha256 = book.contentSha256)?.toJson()
            return ResolvedPosition(spineIndex, blockIndex, locatorJson)
        }

        // The event SHA, not the locator's self-reported SHA or book ID, proves identical EPUB bytes.
        // With no such proof, the locator must independently match the local text.
        loc ?: return null
        val result = PublicationLocatorResolver.resolveTextAnchor(loc, store.loadSpine(book.bookId)) {
            store.loadChapterBlocks(book.bookId, it)
        }
        if (result !is LocatorResolution.Relocated) return null
        val relocated = loc.copy(
            publicationId = book.bookId,
            contentSha256 = book.contentSha256,
            spineIndex = result.spineIndex,
            blockIndex = result.blockIndex,
            startOffset = result.startOffset,
            endOffset = result.endOffset,
        )
        return ResolvedPosition(result.spineIndex, result.blockIndex, relocated.toJson())
    }

    private fun positionIndex(value: Any?): Int? = try {
        (value as? BigDecimal)?.intValueExact()?.takeIf { it >= 0 }
    } catch (_: ArithmeticException) {
        null
    }

    private fun applyPosition(bookId: String, syncId: String, scope: String, coords: ResolvedPosition, revision: Long, updatedAtMs: Long) {
        store.applyRemotePosition(bookId, coords.spineIndex, coords.blockIndex, revision, coords.locatorJson, updatedAtMs)
        store.updatePositionRevisionForSyncId(bookId, syncId, revision, coords.locatorJson, scope)
    }

    private fun applyEntityPayload(
        type: SyncEntityType, bookId: String, bookSha: String?, sourceBookSha: String?, syncId: String, scope: String, op: SyncOp,
        payload: Map<String, Any?>, revision: Long, updatedAtMs: Long,
    ) {
        if (type == SyncEntityType.POSITION) return
        if (op == SyncOp.DELETE) {
            store.deleteScopedEntity(type, syncId, scope)
        } else when (type) {
            SyncEntityType.ANNOTATION -> applyAnnotationPayload(bookId, bookSha, sourceBookSha, syncId, scope, payload, revision, updatedAtMs)
            SyncEntityType.BOOKMARK -> applyBookmarkPayload(bookId, bookSha, sourceBookSha, syncId, scope, payload, revision, updatedAtMs)
            SyncEntityType.POSITION -> Unit
        }
        if (revision > 0L) store.recordEntityRevision(type, bookId, syncId, scope, revision, op)
    }

    private fun applyBookmarkPayload(
        bookId: String,
        bookSha256: String?,
        sourceBookSha256: String?,
        syncId: String,
        scope: String,
        payload: Map<String, Any?>,
        revision: Long,
        createdAtMs: Long,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, sourceBookSha256, payload)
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
        ReaderSyncController.notifyAnnotationsChanged(setOf(bookId))
        store.setBookmarkOversizedBytes(scope, syncId, null)
    }

    private fun applyAnnotationPayload(
        bookId: String,
        bookSha256: String?,
        sourceBookSha256: String?,
        syncId: String,
        scope: String,
        payload: Map<String, Any?>,
        revision: Long,
        updatedAtMs: Long,
    ) {
        val resolved = resolveLocatorFromPayload(bookId, bookSha256, sourceBookSha256, payload)
        val kind = AnnotationKind.fromCode(payload["kind"] as? String)
        val color = (payload["colorHex"] as? String) ?: "#FDE047"
        val note = (payload["noteText"] as? String).orEmpty()
        val quote = (payload["quote"] as? String).orEmpty()
        val createdAtMs = (payload["createdAtMs"] as? Number)?.toLong()?.takeIf { it > 0L } ?: updatedAtMs
        store.upsertScopedAnnotation(
            scope = scope,
            syncId = syncId,
            bookId = bookId,
            kind = kind,
            colorHex = color,
            noteText = note,
            quote = quote,
            spineIndex = resolved.spineIndex,
            blockIndex = resolved.blockIndex,
            startOffset = resolved.startOffset,
            endOffset = resolved.endOffset,
            locatorJson = resolved.remappedLocatorJson,
            revision = revision,
            updatedAtMs = updatedAtMs,
            createdAtMs = createdAtMs,
        )
    }

    private data class ResolvedCoords(
        val spineIndex: Int,
        val blockIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val remappedLocatorJson: String?,
    )

    private fun resolveLocatorFromPayload(
        localBookId: String,
        localBookSha256: String?,
        sourceBookSha256: String?,
        payload: Map<String, Any?>,
    ): ResolvedCoords {
        val fallbackSpine = ((payload["spineIndex"] as? Number) ?: (payload["chapterIndex"] as? Number))?.toInt() ?: 0
        val fallbackBlock = (payload["blockIndex"] as? Number)?.toInt() ?: 0
        val fallbackStart = (payload["startOffset"] as? Number)?.toInt() ?: 0
        val fallbackEnd = (payload["endOffset"] as? Number)?.toInt() ?: 0
        val rawLocJson = payload["locatorJson"] as? String
        val sameEdition = !sourceBookSha256.isNullOrBlank() &&
            !localBookSha256.isNullOrBlank() &&
            sourceBookSha256.equals(localBookSha256, ignoreCase = true)
        val loc = PublicationLocator.fromJson(rawLocJson)
            ?: return if (sameEdition) {
                ResolvedCoords(fallbackSpine, fallbackBlock, fallbackStart, fallbackEnd, rawLocJson)
            } else {
                // R619: Without a matching EPUB SHA-256 and a valid portable locator, never
                // place a note/bookmark at raw foreign spine/block/offset coordinates.
                ResolvedCoords(-1, -1, 0, 0, rawLocJson)
            }

        val spine = store.loadSpine(localBookId)
        if (spine.isEmpty()) {
            if (!sameEdition) {
                return ResolvedCoords(-1, -1, 0, 0, rawLocJson)
            }
            val rebound = loc.copy(publicationId = localBookId, contentSha256 = localBookSha256 ?: loc.contentSha256)
            return ResolvedCoords(fallbackSpine, fallbackBlock, fallbackStart, fallbackEnd, rebound.toJson())
        }

        val blockCache = HashMap<Int, List<ReaderBlock>>()
        val res = if (sameEdition) {
            val candidateLoc = loc.copy(publicationId = localBookId)
            PublicationLocatorResolver.resolve(
                locator = candidateLoc,
                currentPublicationId = localBookId,
                currentContentSha256 = localBookSha256,
                spine = spine,
                chapterBlocksProvider = { idx -> blockCache.getOrPut(idx) { store.loadChapterBlocks(localBookId, idx) } },
            )
        } else {
            // R547: Event SHA does not prove identical EPUB bytes; verify via text-anchor/fragment
            // before rebinding the destination publication identity.
            PublicationLocatorResolver.resolveTextAnchor(
                locator = loc,
                spine = spine,
                chapterBlocksProvider = { idx -> blockCache.getOrPut(idx) { store.loadChapterBlocks(localBookId, idx) } },
            )
        }
        return when (res) {
            is LocatorResolution.Exact -> {
                val updated = loc.copy(
                    publicationId = localBookId,
                    contentSha256 = localBookSha256 ?: loc.contentSha256,
                    spineIndex = res.spineIndex,
                    blockIndex = res.blockIndex,
                    startOffset = res.startOffset,
                    endOffset = res.endOffset,
                )
                ResolvedCoords(res.spineIndex, res.blockIndex, res.startOffset, res.endOffset, updated.toJson())
            }
            is LocatorResolution.Relocated -> {
                val updated = loc.copy(
                    publicationId = localBookId,
                    contentSha256 = localBookSha256 ?: loc.contentSha256,
                    spineIndex = res.spineIndex,
                    blockIndex = res.blockIndex,
                    startOffset = res.startOffset,
                    endOffset = res.endOffset,
                )
                ResolvedCoords(res.spineIndex, res.blockIndex, res.startOffset, res.endOffset, updated.toJson())
            }
            is LocatorResolution.Ambiguous, is LocatorResolution.Unresolved -> {
                // R360: Preserve the original locator and leave the annotation or bookmark unplaced.
                ResolvedCoords(-1, -1, 0, 0, rawLocJson)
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

internal class VerifiedSyncDestination(
    val endpoint: ReaderServerSettings.Endpoint,
    val scope: String,
    val ownerId: String,
) {
    fun matches(other: VerifiedSyncDestination?): Boolean =
        other != null && scope == other.scope && ownerId == other.ownerId && endpoint.origin.address == other.endpoint.origin.address &&
            endpoint.token == other.endpoint.token && endpoint.confirmedPlainLan == other.endpoint.confirmedPlainLan
}
