package com.holos.reader.remote

import android.content.Context
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.SyncLocalStore
import java.util.concurrent.Executors

/**
 * Production off-main-thread reading-sync trigger & mutation bridge (#332).
 *
 * Guarantees:
 * - Zero outgoing requests when reading sync opt-in is disabled.
 * - All local mutation queueing and network exchange runs off the main thread.
 * - Enqueues destination-scoped outbox events (#357) and reconciles deferred events on import (#337).
 */
object ReaderSyncController {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "holos-reading-sync").apply { isDaemon = true }
    }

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
        if (ReaderServerSettings(appCtx).forSync() == null) {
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
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).forSync() == null) return
        val ref = bookRef(book)
        executor.execute {
            val db = BookDatabase(appCtx)
            try {
                val coord = ReaderSyncCoordinator.forContext(appCtx, db)
                coord.queuePositionUpdate(ref, chapterIndex, blockIndex, locator)
                coord.syncNow()
            } catch (_: Exception) {
            } finally {
                runCatching { db.close() }
            }
        }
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
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).forSync() == null) return
        val ref = bookRef(book)
        executor.execute {
            val db = BookDatabase(appCtx)
            try {
                val coord = ReaderSyncCoordinator.forContext(appCtx, db)
                coord.queueBookmarkUpsert(ref, bookmarkId, chapterIndex, blockIndex, excerpt, locator)
                coord.syncNow()
            } catch (_: Exception) {
            } finally {
                runCatching { db.close() }
            }
        }
    }

    fun onBookmarkDeleted(
        context: Context,
        book: BookRecord,
        syncId: String?,
        baseRevision: Long,
    ) {
        if (syncId.isNullOrBlank()) return
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).forSync() == null) return
        val ref = bookRef(book)
        executor.execute {
            val db = BookDatabase(appCtx)
            try {
                val coord = ReaderSyncCoordinator.forContext(appCtx, db)
                coord.queueBookmarkDelete(ref, syncId, baseRevision)
                coord.syncNow()
            } catch (_: Exception) {
            } finally {
                runCatching { db.close() }
            }
        }
    }

    fun onAnnotationSaved(context: Context, book: BookRecord, annotation: BookAnnotation) {
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).forSync() == null) return
        val ref = bookRef(book)
        executor.execute {
            val db = BookDatabase(appCtx)
            try {
                val coord = ReaderSyncCoordinator.forContext(appCtx, db)
                coord.queueAnnotationUpsert(ref, annotation)
                coord.syncNow()
            } catch (_: Exception) {
            } finally {
                runCatching { db.close() }
            }
        }
    }

    fun onAnnotationDeleted(context: Context, book: BookRecord, annotationId: Long) {
        val appCtx = context.applicationContext
        if (ReaderServerSettings(appCtx).forSync() == null) return
        val ref = bookRef(book)
        val preDb = BookDatabase(appCtx)
        val pair = try {
            runCatching { SyncLocalStore.ensureAnnotationSyncId(preDb.writableDatabase, annotationId) }.getOrNull()
        } finally {
            runCatching { preDb.close() }
        } ?: return
        executor.execute {
            val db = BookDatabase(appCtx)
            try {
                val coord = ReaderSyncCoordinator.forContext(appCtx, db)
                coord.queueAnnotationDelete(ref, pair.first, pair.second)
                coord.syncNow()
            } catch (_: Exception) {
            } finally {
                runCatching { db.close() }
            }
        }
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
