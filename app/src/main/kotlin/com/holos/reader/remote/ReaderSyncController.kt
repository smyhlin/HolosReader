package com.holos.reader.remote

import android.content.Context
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.SyncLocalStore
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Opening the reader establishes a baseline; only moving the reading position creates a sync mutation. */
internal class ReadingSyncCheckpoint {
    private var chapterIndex = -1
    private var blockIndex = -1

    fun restore(chapterIndex: Int, blockIndex: Int) {
        this.chapterIndex = chapterIndex
        this.blockIndex = blockIndex
    }

    fun moveTo(chapterIndex: Int, blockIndex: Int): Boolean {
        if (this.chapterIndex == chapterIndex && this.blockIndex == blockIndex) return false
        restore(chapterIndex, blockIndex)
        return true
    }
}

/**
 * Testable destination-scoped mutation bridge (#441, #439).
 * Captures the approved destination scope synchronously when an edit is accepted so that
 * switching destinations or disabling sync before the worker executes never reassigns or leaks rows.
 */
internal class ReaderSyncMutationBridge(
    private val executor: Executor,
    private val captureDestinationScope: () -> String?,
    private val withCoordinator: ((ReaderSyncCoordinator) -> Unit) -> Unit,
) {
    fun enqueuePositionUpdate(
        book: SyncBookRef,
        chapterIndex: Int,
        blockIndex: Int,
        locator: PublicationLocator? = null,
        destinationScope: String? = captureDestinationScope(),
    ): Boolean = dispatchMutation(destinationScope) { coord, scope ->
        coord.queuePositionUpdate(book, chapterIndex, blockIndex, locator, destinationScope = scope)
    }

    fun enqueueBookmarkUpsert(
        book: SyncBookRef,
        bookmarkId: Long,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locator: PublicationLocator? = null,
        destinationScope: String? = captureDestinationScope(),
    ): Boolean = dispatchMutation(destinationScope) { coord, scope ->
        coord.queueBookmarkUpsert(book, bookmarkId, chapterIndex, blockIndex, excerpt, locator, destinationScope = scope)
    }

    fun delete(
        book: SyncBookRef,
        entityType: SyncEntityType,
        destinationScope: String? = captureDestinationScope(),
        readIdentity: () -> Pair<String, Long>?,
        deleteLocally: () -> Unit,
    ): Boolean {
        val identity = if (destinationScope != null) readIdentity() else null
        deleteLocally()
        if (identity == null) return false
        val (syncId, revision) = identity
        return dispatchMutation(destinationScope) { coord, scope ->
            when (entityType) {
                SyncEntityType.BOOKMARK -> coord.queueBookmarkDelete(book, syncId, revision, destinationScope = scope)
                SyncEntityType.ANNOTATION -> coord.queueAnnotationDelete(book, syncId, revision, destinationScope = scope)
                SyncEntityType.POSITION -> error("Reading positions cannot be deleted")
            }
        }
    }

    fun enqueueAnnotationUpsert(
        book: SyncBookRef,
        annotation: BookAnnotation,
        destinationScope: String? = captureDestinationScope(),
    ): Boolean = dispatchMutation(destinationScope) { coord, scope ->
        coord.queueAnnotationUpsert(book, annotation, destinationScope = scope)
    }

    fun resolveConflict(
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        if (!conflict.matchesDestination(captureDestinationScope())) {
            onDone?.invoke(false)
            return
        }
        executor.execute {
            var resolved = false
            try {
                withCoordinator { coord ->
                    resolved = coord.resolveConflict(conflict, resolution)
                    if (resolved) coord.syncNow(expectedScope = conflict.destinationScope)
                }
            } catch (_: Exception) {
            }
            onDone?.invoke(resolved)
        }
    }

    private fun dispatchMutation(
        capturedScope: String?,
        enqueue: (ReaderSyncCoordinator, String) -> Unit,
    ): Boolean {
        if (capturedScope == null) return false
        executor.execute {
            try {
                withCoordinator { coord ->
                    enqueue(coord, capturedScope)
                    coord.syncNow(expectedScope = capturedScope)
                }
            } catch (_: Exception) {
            }
        }
        return true
    }
}

/**
 * Production off-main-thread reading-sync trigger & mutation bridge (#332, #441, #439).
 *
 * Guarantees:
 * - Zero outgoing requests when reading sync opt-in is disabled.
 * - All local mutation queueing and network exchange runs off the main thread.
 * - Captures the approved destination scope synchronously before handing work to the executor (#441).
 * - Enqueues destination-scoped outbox events (#357) and reconciles deferred events on import (#337).
 */
object ReaderSyncController {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "holos-reading-sync").apply { isDaemon = true }
    }

    private fun bridge(appCtx: Context): ReaderSyncMutationBridge = ReaderSyncMutationBridge(
        executor = executor,
        captureDestinationScope = { ReaderServerSettings(appCtx).currentSyncDestinationScope() },
        withCoordinator = { block ->
            val db = BookDatabase(appCtx)
            try {
                block(ReaderSyncCoordinator.forContext(appCtx, db))
            } finally {
                runCatching { db.close() }
            }
        },
    )

    private fun bookRef(book: BookRecord): SyncBookRef = SyncBookRef(
        bookId = book.id,
        contentSha256 = book.contentSha256,
        title = book.title,
        author = book.author,
        lastChapter = book.lastChapterIndex,
        lastBlock = book.lastBlockIndex,
    )

    internal fun captureDestinationScope(context: Context): String? =
        ReaderServerSettings(context).currentSyncDestinationScope()

    fun syncAsync(context: Context, onDone: ((SyncRunResult) -> Unit)? = null) {
        val appCtx = context.applicationContext
        val scope = captureDestinationScope(appCtx)
        if (scope == null) {
            onDone?.invoke(SyncRunResult.Disabled)
            return
        }
        executor.execute {
            val db = BookDatabase(appCtx)
            val result = try {
                ReaderSyncCoordinator.forContext(appCtx, db).syncNow(expectedScope = scope)
            } catch (e: Exception) {
                SyncRunResult.Offline(e.message ?: "sync_error")
            } finally {
                runCatching { db.close() }
            }
            onDone?.invoke(result)
        }
    }

    fun onPositionUpdated(
        context: Context,
        book: BookRecord,
        chapterIndex: Int,
        blockIndex: Int,
        destinationScope: String?,
    ) {
        if (destinationScope == null) return
        bridge(context.applicationContext).enqueuePositionUpdate(bookRef(book), chapterIndex, blockIndex, destinationScope = destinationScope)
    }

    fun onBookmarkAdded(
        context: Context,
        book: BookRecord,
        bookmarkId: Long,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locator: PublicationLocator?,
        destinationScope: String?,
    ) {
        if (destinationScope == null) return
        bridge(context.applicationContext).enqueueBookmarkUpsert(
            bookRef(book), bookmarkId, chapterIndex, blockIndex, excerpt, locator, destinationScope,
        )
    }

    fun deleteBookmark(context: Context, db: BookDatabase, book: BookRecord, bookmarkId: Long, destinationScope: String?) {
        bridge(context.applicationContext).delete(
            bookRef(book), SyncEntityType.BOOKMARK, destinationScope,
            readIdentity = { runCatching { SyncLocalStore.ensureBookmarkSyncId(db.writableDatabase, bookmarkId) }.getOrNull() },
            deleteLocally = { db.deleteBookmark(bookmarkId) },
        )
    }

    fun onAnnotationSaved(context: Context, book: BookRecord, annotation: BookAnnotation, destinationScope: String?) {
        if (destinationScope == null) return
        bridge(context.applicationContext).enqueueAnnotationUpsert(bookRef(book), annotation, destinationScope)
    }

    fun deleteAnnotation(context: Context, db: BookDatabase, book: BookRecord, annotationId: Long) {
        bridge(context.applicationContext).delete(
            bookRef(book), SyncEntityType.ANNOTATION,
            readIdentity = { runCatching { SyncLocalStore.ensureAnnotationSyncId(db.writableDatabase, annotationId) }.getOrNull() },
            deleteLocally = { db.deleteAnnotation(annotationId) },
        )
    }

    fun resolveConflictAsync(
        context: Context,
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        bridge(context.applicationContext).resolveConflict(conflict, resolution, onDone)
    }

    fun onBookImported(context: Context, book: BookRecord) {
        val appCtx = context.applicationContext
        val ref = bookRef(book)
        executor.execute {
            val db = BookDatabase(appCtx)
            try {
                val coord = ReaderSyncCoordinator.forContext(appCtx, db)
                coord.reconcileDeferredEventsForBook(ref)
            } catch (_: Exception) {
            } finally {
                runCatching { db.close() }
            }
        }
    }
}
