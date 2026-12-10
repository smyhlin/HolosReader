package com.holos.reader.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.SyncLocalStore
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Coalescing, bounded-backoff retry gate for automatic reading-sync outbox flushes (#446).
 */
internal class SyncRetryScheduler(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val initialBackoffMs: Long = 15_000L,
    private val maxBackoffMs: Long = 300_000L,
    private val reconnectCooldownMs: Long = 5_000L,
) {
    private var inFlight = false
    private var rerunPending = false
    private var consecutiveFailures = 0
    private var nextAllowedAtMs = 0L
    private var lastAttemptAtMs = 0L

    @Synchronized
    fun tryAcquire(fromReconnect: Boolean = false): Boolean {
        val now = nowMs()
        if (inFlight) {
            rerunPending = true
            return false
        }
        if (fromReconnect) {
            if (lastAttemptAtMs > 0L && now - lastAttemptAtMs < reconnectCooldownMs) {
                return false
            }
        } else if (now < nextAllowedAtMs) {
            return false
        }
        inFlight = true
        rerunPending = false
        lastAttemptAtMs = now
        return true
    }

    @Synchronized
    fun complete(result: SyncRunResult): Boolean {
        inFlight = false
        val now = nowMs()
        val failed = result is SyncRunResult.Offline
        if (failed) {
            consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(8)
            val shift = (consecutiveFailures - 1).coerceIn(0, 6)
            val delay = (initialBackoffMs shl shift).coerceAtMost(maxBackoffMs)
            nextAllowedAtMs = now + delay
            rerunPending = false
            return false
        }
        consecutiveFailures = 0
        nextAllowedAtMs = 0L
        val shouldRerun = rerunPending
        rerunPending = false
        return shouldRerun
    }

    @Synchronized
    fun retryDelayMs(fromReconnect: Boolean = false): Long? {
        val now = nowMs()
        if (inFlight) return null
        val target = if (fromReconnect) {
            if (lastAttemptAtMs > 0L) lastAttemptAtMs + reconnectCooldownMs else 0L
        } else {
            nextAllowedAtMs
        }
        val delay = target - now
        return if (delay > 0L) delay else null
    }

    @Synchronized
    fun reset() {
        inFlight = false
        rerunPending = false
        consecutiveFailures = 0
        nextAllowedAtMs = 0L
        lastAttemptAtMs = 0L
    }
}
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

    private val retryScheduler = SyncRetryScheduler()
    private val retryTimer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "holos-sync-retry-timer").apply { isDaemon = true }
    }
    private val retryTimerLock = Any()
    private var scheduledRetry: ScheduledFuture<*>? = null

    private fun scheduleDelayedRetry(appCtx: Context, delayMs: Long) {
        if (delayMs <= 0L) return
        synchronized(retryTimerLock) {
            val existing = scheduledRetry
            if (existing != null && !existing.isDone) return
            scheduledRetry = retryTimer.schedule({
                synchronized(retryTimerLock) { scheduledRetry = null }
                retryPendingIfOnline(appCtx, fromReconnect = false)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    /**
     * R446: Coalesced, bounded-backoff retry for queued outbox items on resume or reconnect.
     * Emits zero traffic when sync is disabled, offline, or the active scope has no pending outbox.
     */
    fun retryPendingIfOnline(context: Context, fromReconnect: Boolean = false) {
        val appCtx = context.applicationContext
        val settings = ReaderServerSettings(appCtx)
        val ep = settings.forSync() ?: return
        if (!isOnline(appCtx)) return
        if (!retryScheduler.tryAcquire(fromReconnect)) {
            retryScheduler.retryDelayMs(fromReconnect)?.let { scheduleDelayedRetry(appCtx, it) }
            return
        }
        val syncCap = settings.overview()?.sync
        val activeScope = ReaderSyncCoordinator.computeLogScope(
            ep.origin.address,
            syncCap?.ownerScope ?: "default",
            syncCap?.ownerId,
        )
        executor.execute {
            val db = BookDatabase(appCtx)
            val result = try {
                val hasPending = SyncLocalStore.listOutbox(db.readableDatabase, 1, activeScope).isNotEmpty()
                if (!hasPending) {
                    SyncRunResult.Disabled
                } else {
                    ReaderSyncCoordinator.forContext(appCtx, db).syncNow()
                }
            } catch (e: Exception) {
                SyncRunResult.Offline(e.message ?: "sync_error")
            } finally {
                runCatching { db.close() }
            }
            if (retryScheduler.complete(result)) {
                retryPendingIfOnline(appCtx, fromReconnect = false)
            } else if (result is SyncRunResult.Offline) {
                retryScheduler.retryDelayMs(fromReconnect = false)?.let { scheduleDelayedRetry(appCtx, it) }
            }
        }
    }

    fun registerNetworkRetryCallback(context: Context): Any? {
        val appCtx = context.applicationContext
        val cm = runCatching {
            appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                retryPendingIfOnline(appCtx, fromReconnect = true)
            }
        }
        return runCatching {
            cm.registerDefaultNetworkCallback(cb)
            cb
        }.getOrNull()
    }

    fun unregisterNetworkRetryCallback(context: Context, handle: Any?) {
        val cb = handle as? ConnectivityManager.NetworkCallback ?: return
        val appCtx = context.applicationContext
        runCatching {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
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
