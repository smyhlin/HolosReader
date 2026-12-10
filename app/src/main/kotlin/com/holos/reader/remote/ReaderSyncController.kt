package com.holos.reader.remote

import android.content.Context
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.SyncLocalStore
import java.util.concurrent.Executor
import java.util.concurrent.Executors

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
    ): Boolean = dispatchMutation { coord, scope ->
        coord.queuePositionUpdate(book, chapterIndex, blockIndex, locator, destinationScope = scope)
    }

    fun enqueueBookmarkUpsert(
        book: SyncBookRef,
        bookmarkId: Long,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locator: PublicationLocator? = null,
    ): Boolean = dispatchMutation { coord, scope ->
        coord.queueBookmarkUpsert(book, bookmarkId, chapterIndex, blockIndex, excerpt, locator, destinationScope = scope)
    }

    fun enqueueBookmarkDelete(
        book: SyncBookRef,
        syncId: String,
        baseRevision: Long,
    ): Boolean = dispatchMutation { coord, scope ->
        coord.queueBookmarkDelete(book, syncId, baseRevision, destinationScope = scope)
    }

    fun enqueueAnnotationUpsert(
        book: SyncBookRef,
        annotation: BookAnnotation,
    ): Boolean = dispatchMutation { coord, scope ->
        coord.queueAnnotationUpsert(book, annotation, destinationScope = scope)
    }

    fun enqueueAnnotationDelete(
        book: SyncBookRef,
        syncId: String,
        baseRevision: Long,
    ): Boolean = dispatchMutation { coord, scope ->
        coord.queueAnnotationDelete(book, syncId, baseRevision, destinationScope = scope)
    }

    fun resolveConflict(
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        onDone: ((SyncRunResult?) -> Unit)? = null,
    ) {
        executor.execute {
            var result: SyncRunResult? = null
            try {
                withCoordinator { coord ->
                    coord.resolveConflict(conflict, resolution)
                    val targetScope = conflict.destinationScope.takeIf { it.isNotBlank() && it != "default" }
                    if (targetScope != null && captureDestinationScope() == targetScope) {
                        result = coord.syncNow(expectedScope = targetScope)
                    }
                }
            } catch (e: Exception) {
                result = SyncRunResult.Offline(e.message ?: "conflict_resolve_error")
            }
            onDone?.invoke(result)
        }
    }

    private fun dispatchMutation(enqueue: (ReaderSyncCoordinator, String) -> Unit): Boolean {
        val capturedScope = captureDestinationScope() ?: return false
        executor.execute {
            try {
                withCoordinator { coord ->
                    enqueue(coord, capturedScope)
                    if (captureDestinationScope() == capturedScope) {
                        coord.syncNow(expectedScope = capturedScope)
                    }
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

    fun syncAsync(context: Context, onDone: ((SyncRunResult) -> Unit)? = null) {
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).currentSyncDestinationScope() == null) {
            onDone?.invoke(SyncRunResult.Disabled)
            return
        }
        executor.execute {
            val db = BookDatabase(appCtx)
            val result = try {
                ReaderSyncCoordinator.forContext(appCtx, db).syncNow()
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
        locator: PublicationLocator? = null,
    ) {
        bridge(context.applicationContext).enqueuePositionUpdate(bookRef(book), chapterIndex, blockIndex, locator)
    }

    fun onBookmarkAdded(
        context: Context,
        book: BookRecord,
        bookmarkId: Long,
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locator: PublicationLocator? = null,
    ) {
        bridge(context.applicationContext).enqueueBookmarkUpsert(bookRef(book), bookmarkId, chapterIndex, blockIndex, excerpt, locator)
    }

    fun onBookmarkDeleted(
        context: Context,
        book: BookRecord,
        syncId: String?,
        baseRevision: Long,
    ) {
        if (syncId.isNullOrBlank()) return
        bridge(context.applicationContext).enqueueBookmarkDelete(bookRef(book), syncId, baseRevision)
    }

    fun onAnnotationSaved(context: Context, book: BookRecord, annotation: BookAnnotation) {
        bridge(context.applicationContext).enqueueAnnotationUpsert(bookRef(book), annotation)
    }

    fun onAnnotationDeleted(context: Context, book: BookRecord, annotationId: Long) {
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).currentSyncDestinationScope() == null) return
        val ref = bookRef(book)
        val preDb = BookDatabase(appCtx)
        val pair = try {
            runCatching { SyncLocalStore.ensureAnnotationSyncId(preDb.writableDatabase, annotationId) }.getOrNull()
        } finally {
            runCatching { preDb.close() }
        } ?: return
        bridge(appCtx).enqueueAnnotationDelete(ref, pair.first, pair.second)
    }

    fun resolveConflictAsync(
        context: Context,
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        onDone: ((SyncRunResult?) -> Unit)? = null,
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
