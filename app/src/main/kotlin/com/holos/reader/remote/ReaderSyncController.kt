package com.holos.reader.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.SyncLocalStore
import com.holos.reader.ui.AppStrings
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Outcome of evaluating a reader progress save against the last committed viewport position (#600). */
internal enum class PositionSaveAction {
    /** Viewport did not move since open or last save: only flush reading time / status without overwriting stored coordinates. */
    RECORD_TIME_ONLY,
    /** User or playback moved to a new position: persist coordinates and queue a sync update. */
    SAVE_AND_SYNC,
}

/** Opening the reader establishes a baseline; only moving the reading position mutates stored/synced coordinates. */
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

    fun classifySave(chapterIndex: Int, blockIndex: Int): PositionSaveAction =
        if (moveTo(chapterIndex, blockIndex)) PositionSaveAction.SAVE_AND_SYNC
        else PositionSaveAction.RECORD_TIME_ONLY
}

/**
 */
/** Carries the verified target captured at acceptance through queued work, including credential changes. */
internal class ReaderSyncMutationBridge(
    private val executor: Executor,
    private val captureDestination: () -> VerifiedSyncDestination?,
    private val withCoordinator: (VerifiedSyncDestination, (ReaderSyncCoordinator) -> Unit) -> Unit,
    private val requestSync: (VerifiedSyncDestination) -> Unit,
) {
    fun enqueue(mutation: (ReaderSyncCoordinator) -> Unit): Boolean {
        val target = captureDestination() ?: return false
        enqueueTo(target, mutation)
        return true
    }

    fun enqueueTo(target: VerifiedSyncDestination, mutation: (ReaderSyncCoordinator) -> Unit) {
        executor.execute {
            try {
                withCoordinator(target, mutation)
            } catch (_: SyncPayloadTooLargeException) {
                // The complete note and its local-only state are already durable.
            } catch (e: Exception) {
                Log.w("ReaderSync", "Could not queue reading-sync edit (${e.javaClass.simpleName})")
                return@execute
            }
            requestSync(target)
        }
    }

    fun resolveConflict(conflict: SyncConflictRecord, resolution: SyncConflictResolution, onDone: (Boolean) -> Unit) {
        val target = captureDestination()
        if (target == null || !conflict.matchesDestination(target.scope)) {
            onDone(false)
            return
        }
        executor.execute {
            var resolved = false
            try {
                withCoordinator(target) { coord -> resolved = coord.resolveConflict(conflict, resolution) }
            } catch (e: Exception) {
                Log.w("ReaderSync", "Could not resolve reading-sync conflict (${e.javaClass.simpleName})")
            }
            if (resolved) requestSync(target)
            onDone(resolved)
        }
    }
}

/**
 * Coalescing, bounded-backoff retry gate for foreground reading sync.
 */
internal class SyncRetryScheduler(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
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
        val shouldRerun = rerunPending && result !is SyncRunResult.WriteBlocked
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
/** Foreground refresh and mutation retries share one session per approved destination. */
internal class ForegroundReadingSync(
    private val executor: Executor,
    private val retryTimer: ScheduledExecutorService,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val createCoordinator: (Context, BookDatabase, VerifiedSyncDestination, () -> Boolean) -> ReaderSyncCoordinator =
        { context, db, target, mayRun -> ReaderSyncCoordinator.forContext(context, db, target, mayRun) },
) {
    private enum class Trigger { Pending, Foreground, Reconnect }

    private val foregroundLock = Any()
    private val foreground = HashSet<ForegroundListener>()
    private val writeStatusListeners = HashSet<() -> Unit>()
    private var retrySession: RetrySession? = null
    private var writeBlockedTarget: VerifiedSyncDestination? = null

    fun isWriteBlocked(context: Context): Boolean {
        val target = ReaderSyncCoordinator.verifiedDestination(context) ?: return false
        return synchronized(foregroundLock) { target.matches(writeBlockedTarget) }
    }

    fun observeWriteStatus(listener: () -> Unit): () -> Unit {
        synchronized(foregroundLock) { writeStatusListeners.add(listener) }
        return { synchronized(foregroundLock) { writeStatusListeners.remove(listener) } }
    }

    /** Returns true only when capacity was newly reported for this destination. */
    fun recordWriteStatus(target: VerifiedSyncDestination, result: SyncRunResult): Boolean = synchronized(foregroundLock) {
        val wasBlocked = target.matches(writeBlockedTarget)
        val newlyBlocked = result is SyncRunResult.WriteBlocked && !wasBlocked
        val newlyUnblocked = result is SyncRunResult.Synced && wasBlocked
        if (!newlyBlocked && !newlyUnblocked) return@synchronized false
        writeBlockedTarget = target.takeIf { newlyBlocked }
        if (writeStatusListeners.isNotEmpty()) {
            Handler(Looper.getMainLooper()).post {
                val listeners = synchronized(foregroundLock) { writeStatusListeners.toList() }
                listeners.forEach { it() }
            }
        }
        newlyBlocked
    }

    private class RetrySession(val target: VerifiedSyncDestination, nowMs: () -> Long) {
        val scheduler = SyncRetryScheduler(nowMs)
        var requested = Trigger.Pending
        var refreshing = false
        var timer: ScheduledFuture<*>? = null
        var timerTicket: Any? = null
        var reportedRecovery: String? = null
    }

    internal inner class ForegroundListener(
        val manager: ConnectivityManager?,
        private val appCtx: Context,
    ) : ConnectivityManager.NetworkCallback() {
        private val signal = SyncReconnectSignal().apply {
            // Registration reports the already-connected default network too. Let onResume
            // handle this initial refresh, reserving the callback for a change in readiness.
            runCatching {
                val network = manager?.activeNetwork ?: return@runCatching
                val caps = manager.getNetworkCapabilities(network) ?: return@runCatching
                readCapabilities(network, caps)
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            networkReadinessChanged(
                network, capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            )
        }

        private fun SyncReconnectSignal.readCapabilities(network: Network, caps: NetworkCapabilities) {
            changed(
                network, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            )
        }

        internal fun networkReadinessChanged(network: Any, online: Boolean, validated: Boolean) {
            if (!signal.changed(network, online, validated)) return
            val target = ReaderSyncCoordinator.verifiedDestination(appCtx) ?: return
            requestRetry(appCtx, target, Trigger.Reconnect, observedOnline = true, listener = this)
        }

        override fun onLost(network: Network) = signal.lost(network)
    }

    private fun scheduleDelayedRetry(appCtx: Context, session: RetrySession, delayMs: Long) {
        synchronized(foregroundLock) {
            if (retrySession !== session) return
            val existing = session.timer
            if (existing != null && !existing.isDone && existing.getDelay(TimeUnit.MILLISECONDS) <= delayMs) return
            existing?.cancel(false)
            val ticket = Any()
            session.timerTicket = ticket
            session.timer = retryTimer.schedule({
                synchronized(foregroundLock) {
                    if (session.timerTicket !== ticket) return@schedule
                    session.timer = null
                    session.timerTicket = null
                }
                requestRetry(appCtx, session.target, expected = session)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        cm.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(false)

    /**
     * R446: Resume retries only for the currently verified foreground destination. A delayed
     * retry cannot follow a saved endpoint, token, or owner change to a different destination.
     */
    fun retryPendingIfOnline(context: Context, fromReconnect: Boolean = false) {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx) ?: return
        requestRetry(appCtx, target, if (fromReconnect) Trigger.Reconnect else Trigger.Foreground)
    }

    fun requestPending(appCtx: Context, target: VerifiedSyncDestination) = requestRetry(appCtx, target)

    private fun requestRetry(
        appCtx: Context,
        target: VerifiedSyncDestination,
        trigger: Trigger = Trigger.Pending,
        observedOnline: Boolean = false,
        expected: RetrySession? = null,
        listener: ForegroundListener? = null,
    ) {
        if (!target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx))) return
        if (!observedOnline && !isOnline(appCtx)) return
        val (session, pullIfIdle) = synchronized(foregroundLock) {
            if (foreground.isEmpty() || (listener != null && listener !in foreground) ||
                (expected != null && retrySession !== expected)
            ) return
            val current = retrySession
            val session = if (current != null && target.matches(current.target)) current else {
                current?.timer?.cancel(false)
                RetrySession(target, nowMs).also { retrySession = it }
            }
            if (trigger == Trigger.Foreground && session.refreshing) return
            // An outbox retry must not replace a queued foreground refresh (or vice versa).
            session.requested = maxOf(session.requested, trigger)
            // While storage is full, local edits keep queuing without repeatedly trying to send.
            // Real foreground/reconnect refreshes still retry and pull.
            if (session.requested == Trigger.Pending && target.matches(writeBlockedTarget)) return
            val fromReconnect = session.requested == Trigger.Reconnect
            if (!session.scheduler.tryAcquire(fromReconnect)) {
                session.scheduler.retryDelayMs(fromReconnect)?.let { scheduleDelayedRetry(appCtx, session, it) }
                return
            }
            session.timer?.cancel(false)
            session.timer = null
            session.timerTicket = null
            session.refreshing = session.requested != Trigger.Pending
            session.requested = Trigger.Pending
            session to session.refreshing
        }
        executor.execute {
            val mayRun = { synchronized(foregroundLock) { retrySession === session && foreground.isNotEmpty() } }
            val result = runSyncTask(appCtx) { db ->
                if (!mayRun() || !target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx)) ||
                    (!pullIfIdle && !SyncLocalStore.requiresReadingSync(db.readableDatabase, target.scope))
                ) SyncRunResult.Disabled else createCoordinator(appCtx, db, target, mayRun).syncNow()
            }
            val newlyWriteBlocked = recordWriteStatus(target, result)
            val again = synchronized(foregroundLock) {
                session.refreshing = false
                session.scheduler.complete(result) ||
                    (result is SyncRunResult.WriteBlocked && session.requested != Trigger.Pending)
            }
            if (newlyWriteBlocked) {
                showWriteBlockedNotice(appCtx, target) { mayRun() && isWriteBlocked(appCtx) }
            } else if (result is SyncRunResult.RecoveryRequired && session.reportedRecovery != result.reason && mayRun()) {
                session.reportedRecovery = result.reason
                showSyncNotice(appCtx, target, result.reason, mayRun)
            } else if (result is SyncRunResult.Synced) {
                session.reportedRecovery = null
            }
            if (again) {
                requestRetry(appCtx, target, expected = session)
            } else if (result is SyncRunResult.Offline) {
                // An idle refresh is a one-shot. A normal retry can still flush writes or
                // resume a rebuild after backoff without turning idle sync into polling.
                session.scheduler.retryDelayMs()?.let { scheduleDelayedRetry(appCtx, session, it) }
            }
        }
    }

    fun registerNetworkRetryCallback(context: Context): ForegroundListener {
        val appCtx = context.applicationContext
        val manager = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val listener = ForegroundListener(manager, appCtx)
        synchronized(foregroundLock) { foreground.add(listener) }
        runCatching { manager?.registerDefaultNetworkCallback(listener) }
        return listener
    }

    fun unregisterNetworkRetryCallback(handle: Any?) {
        val listener = handle as? ForegroundListener ?: return
        synchronized(foregroundLock) {
            foreground.remove(listener)
            if (foreground.isEmpty()) {
                retrySession?.timer?.cancel(false)
                retrySession = null
            }
        }
        runCatching { listener.manager?.unregisterNetworkCallback(listener) }
    }
}

internal fun readingSyncWriteBlockedMessage(context: Context): String = AppStrings.t(
    context,
    "На сервері вичерпано ліміт сховища синхронізації для цього облікового запису. " +
        "Вхідні зміни можна отримувати, а ненадіслані залишаються на пристрої. " +
        "Попросіть адміністратора сервера відновити можливість запису без видалення історії синхронізації, " +
        "а потім натисніть «Синхронізувати зараз».",
    "This account has reached its reading-sync storage limit on the server. " +
        "Incoming changes can still download; unsent edits stay on this device. " +
        "Ask the server administrator to restore write capacity without deleting sync history, then tap Sync now.",
)

private fun showWriteBlockedNotice(appCtx: Context, target: VerifiedSyncDestination, mayShow: () -> Boolean) =
    showSyncNotice(appCtx, target, AppStrings.t(
        appCtx,
        "Сховище синхронізації заповнено. Див. «Сервер озвучення».",
        "Sync storage full. See Narration server.",
    ), mayShow)

private fun showSyncNotice(appCtx: Context, target: VerifiedSyncDestination, message: String, mayShow: () -> Boolean) {
    Handler(Looper.getMainLooper()).post {
        if (mayShow() && target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx))) {
            Toast.makeText(appCtx, message, Toast.LENGTH_LONG).show()
        }
    }
}

private fun runSyncTask(appCtx: Context, block: (BookDatabase) -> SyncRunResult): SyncRunResult = try {
    BookDatabase(appCtx).use(block)
} catch (e: Exception) {
    SyncRunResult.Offline(e.message ?: "Reading sync could not finish")
}

/**
 * Production off-main-thread reading-sync trigger & mutation bridge (#332).
 *
 * Guarantees:
 * - Zero outgoing requests when reading sync opt-in is disabled.
 * - All local mutation queueing and network exchange runs off the main thread.
 * - Captures the approved destination scope synchronously before handing work to the executor (#441).
 * - Enqueues destination-scoped outbox events (#357) and reconciles deferred events on import (#337).
 */
object ReaderSyncController {
    private val annotationChangeListeners = java.util.concurrent.CopyOnWriteArraySet<(Set<String>) -> Unit>()
    private val annotationChangeGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    fun currentAnnotationSyncGeneration(): Long = annotationChangeGeneration.get()

    fun addAnnotationChangeListener(listener: (Set<String>) -> Unit) {
        annotationChangeListeners.add(listener)
    }

    fun removeAnnotationChangeListener(listener: (Set<String>) -> Unit) {
        annotationChangeListeners.remove(listener)
    }

    internal fun notifyAnnotationsChanged(bookIds: Set<String>) {
        if (bookIds.isEmpty()) return
        annotationChangeGeneration.incrementAndGet()
        annotationChangeListeners.forEach { runCatching { it(bookIds) } }
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "holos-reading-sync").apply { isDaemon = true }
    }
    private val foregroundSync = ForegroundReadingSync(
        executor,
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "holos-sync-retry-timer").apply { isDaemon = true }
        },
    )

    fun retryPendingIfOnline(context: Context, fromReconnect: Boolean = false) =
        foregroundSync.retryPendingIfOnline(context, fromReconnect)

    fun registerNetworkRetryCallback(context: Context): Any =
        foregroundSync.registerNetworkRetryCallback(context)

    fun unregisterNetworkRetryCallback(handle: Any?) =
        foregroundSync.unregisterNetworkRetryCallback(handle)

    internal fun isWriteBlocked(context: Context): Boolean = foregroundSync.isWriteBlocked(context)

    internal fun observeWriteStatus(listener: () -> Unit): () -> Unit = foregroundSync.observeWriteStatus(listener)

    private fun bookRef(book: BookRecord): SyncBookRef = SyncBookRef.fromBookRecord(book)

    private fun bridge(appCtx: Context): ReaderSyncMutationBridge = ReaderSyncMutationBridge(
        executor = executor,
        captureDestination = { ReaderSyncCoordinator.verifiedDestination(appCtx) },
        withCoordinator = { target, action ->
            BookDatabase(appCtx).use { db -> action(ReaderSyncCoordinator.forContext(appCtx, db, target)) }
        },
        requestSync = { target -> foregroundSync.requestPending(appCtx, target) },
    )

    fun syncAsync(context: Context, onDone: ((SyncRunResult) -> Unit)? = null) {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx)
        if (target == null) {
            onDone?.invoke(SyncRunResult.Disabled)
            return
        }
        executor.execute {
            val result = runSyncTask(appCtx) { db -> ReaderSyncCoordinator.forContext(appCtx, db, target).syncNow() }
            if (!target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx))) {
                onDone?.invoke(SyncRunResult.Disabled)
                return@execute
            }
            val newlyWriteBlocked = foregroundSync.recordWriteStatus(target, result)
            if (onDone != null) {
                onDone(result)
            } else if (result is SyncRunResult.RecoveryRequired) {
                showSyncNotice(appCtx, target, result.reason) { true }
            } else if (newlyWriteBlocked) {
                showWriteBlockedNotice(appCtx, target) { isWriteBlocked(appCtx) }
            }
        }
    }

    internal fun recoverReadingSync(
        context: Context,
        onDone: (SyncRunResult, List<SyncConflictRecord>) -> Unit,
    ) {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx)
        if (target == null) {
            onDone(SyncRunResult.Disabled, emptyList())
            return
        }
        executor.execute {
            var conflicts = emptyList<SyncConflictRecord>()
            val result = runSyncTask(appCtx) { db ->
                val coordinator = ReaderSyncCoordinator.forContext(appCtx, db, target)
                coordinator.recoverLog().also {
                    if (it is SyncRunResult.Synced && target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx))) {
                        conflicts = SyncLocalStore.listUnresolvedConflicts(db.readableDatabase).filter { row ->
                            row.destinationScope == target.scope && row.blocksPush
                        }
                    }
                }
            }
            Handler(Looper.getMainLooper()).post {
                if (target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx))) onDone(result, conflicts)
                else onDone(SyncRunResult.Disabled, emptyList())
            }
        }
    }

    internal fun conflictResolutions(
        context: Context,
        db: BookDatabase,
        conflict: SyncConflictRecord,
    ): List<SyncConflictResolution> {
        val target = ReaderSyncCoordinator.verifiedDestination(context) ?: return emptyList()
        return ReaderSyncCoordinator.forContext(context, db, target).conflictResolutions(conflict)
    }

    internal fun positionConflictDisplayInfo(
        context: Context,
        db: BookDatabase,
        conflict: SyncConflictRecord,
    ): SyncPositionConflictDisplayInfo? {
        val target = ReaderSyncCoordinator.verifiedDestination(context) ?: return null
        return ReaderSyncCoordinator.forContext(context, db, target).positionConflictDisplayInfo(conflict)
    }

    internal fun annotationConflict(context: Context, db: BookDatabase, annotation: BookAnnotation): SyncAnnotationConflictView? {
        val target = ReaderSyncCoordinator.verifiedDestination(context) ?: return null
        val sqlite = db.readableDatabase
        val syncId = SyncLocalStore.getBoundEntityId(sqlite, SyncEntityType.ANNOTATION, annotation.id, target.scope) ?: return null
        val conflict = SyncLocalStore.findLatestConflict(sqlite, SyncEntityType.ANNOTATION, syncId, target.scope)
            ?.takeIf { !it.resolved && it.bookId == annotation.bookId } ?: return null
        val choices = ReaderSyncCoordinator.forContext(context, db, target).conflictResolutions(conflict)
        return SyncConflictPresentation.describeAnnotationConflict(conflict).copy(availableResolutions = choices)
    }

    fun resolveConflictAsync(
        context: Context,
        conflict: SyncConflictRecord,
        resolution: SyncConflictResolution,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        bridge(context.applicationContext).resolveConflict(conflict, resolution) { resolved ->
            if (onDone != null) Handler(Looper.getMainLooper()).post { onDone(resolved) }
        }
    }

    fun onPositionUpdated(
        context: Context,
        book: BookRecord,
        chapterIndex: Int,
        blockIndex: Int,
        locator: PublicationLocator? = null,
    ) = onPositionUpdated(context, book, chapterIndex, blockIndex) { locator }

    internal fun onPositionUpdated(
        context: Context,
        book: BookRecord,
        chapterIndex: Int,
        blockIndex: Int,
        captureLocator: () -> PublicationLocator?,
    ) {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx) ?: return
        val locator = captureLocator()
        val ref = bookRef(book)
        bridge(appCtx).enqueueTo(target) { coord -> coord.queuePositionUpdate(ref, chapterIndex, blockIndex, locator) }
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
        val ref = bookRef(book)
        bridge(context.applicationContext).enqueue { coord ->
            coord.queueBookmarkUpsert(ref, bookmarkId, chapterIndex, blockIndex, excerpt, locator)
        }
    }

    private val deletion = Deletion(foregroundSync::requestPending)

    fun deleteBookmark(context: Context, db: BookDatabase, book: BookRecord, bookmarkId: Long) =
        deletion.deleteBookmark(context, db, book, bookmarkId)

    fun onAnnotationSaved(context: Context, book: BookRecord, annotation: BookAnnotation) {
        val ref = bookRef(book)
        bridge(context.applicationContext).enqueue { coord -> coord.queueAnnotationUpsert(ref, annotation) }
    }

    fun captureAnnotationEditBaseline(
        context: Context,
        db: BookDatabase,
        book: BookRecord,
        annotation: BookAnnotation,
    ): AnnotationEditBaseline {
        val target = ReaderSyncCoordinator.verifiedDestination(context)
        if (target == null) {
            val current = db.getAnnotation(annotation.id) ?: annotation
            return AnnotationEditBaseline(
                annotation = current,
                syncId = null,
                baseRevision = 0L,
                destinationScope = null,
            )
        }
        val coord = ReaderSyncCoordinator.forContext(context.applicationContext, db, target)
        return coord.captureAnnotationEditBaseline(bookRef(book), annotation, target.scope)
    }

    fun saveAnnotationEdit(
        context: Context,
        db: BookDatabase,
        book: BookRecord,
        baseline: AnnotationEditBaseline,
        newColorHex: String,
        newNoteText: String,
    ): AnnotationEditResult {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx)
        if (target == null) {
            val colorChanged = newColorHex != baseline.annotation.colorHex
            val textChanged = newNoteText != baseline.annotation.noteText
            if (!colorChanged && !textChanged) return AnnotationEditResult.Saved(baseline.annotation)
            val sqlite = db.writableDatabase
            return SyncLocalStore.inTransaction(sqlite) {
                val current = com.holos.reader.epub.AnnotationStore.getById(sqlite, baseline.annotation.id)
                    ?: return@inTransaction AnnotationEditResult.Conflict(
                        reason = AnnotationEditConflictReason.REMOTE_DELETED,
                        currentAnnotation = null,
                        currentRevision = 0L,
                        draftColorHex = newColorHex,
                        draftNoteText = newNoteText,
                    )
                val remoteColorChanged = current.colorHex != baseline.annotation.colorHex
                val remoteTextChanged = current.noteText != baseline.annotation.noteText
                val contentChanged = remoteColorChanged || remoteTextChanged || current.updatedAtMs != baseline.annotation.updatedAtMs
                val canMergeDisjoint = (colorChanged && !textChanged && !remoteColorChanged) ||
                    (textChanged && !colorChanged && !remoteTextChanged)
                if (contentChanged && !canMergeDisjoint) {
                    val reason = if (textChanged && remoteTextChanged) {
                        AnnotationEditConflictReason.CONCURRENT_TEXT_EDIT
                    } else {
                        AnnotationEditConflictReason.CONCURRENT_COLOR_EDIT
                    }
                    return@inTransaction AnnotationEditResult.Conflict(
                        reason = reason,
                        currentAnnotation = current,
                        currentRevision = 0L,
                        draftColorHex = if (colorChanged) newColorHex else current.colorHex,
                        draftNoteText = if (textChanged) newNoteText else current.noteText,
                    )
                }
                val finalColor = if (colorChanged) newColorHex else current.colorHex
                val finalText = if (textChanged) newNoteText else current.noteText
                val now = System.currentTimeMillis()
                com.holos.reader.epub.AnnotationStore.updateReturningCount(sqlite, current.id, finalColor, finalText, now)
                val finalKind = if (finalText.isBlank()) com.holos.reader.epub.AnnotationKind.HIGHLIGHT else com.holos.reader.epub.AnnotationKind.NOTE
                AnnotationEditResult.Saved(
                    annotation = current.copy(kind = finalKind, colorHex = finalColor, noteText = finalText, updatedAtMs = now),
                    mergedRemoteChanges = contentChanged,
                )
            }
        }
        val coord = ReaderSyncCoordinator.forContext(appCtx, db, target)
        val result = coord.saveAnnotationEdit(
            book = bookRef(book),
            baseline = baseline,
            newColorHex = newColorHex,
            newNoteText = newNoteText,
            destinationScope = target.scope,
        )
        if (result is AnnotationEditResult.Saved && result.outboxEvent != null) {
            foregroundSync.requestPending(appCtx, target)
        }
        return result
    }

    fun deleteAnnotationEdit(
        context: Context,
        db: BookDatabase,
        book: BookRecord,
        baseline: AnnotationEditBaseline,
    ): AnnotationEditResult {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx)
        if (target == null) {
            val sqlite = db.writableDatabase
            return SyncLocalStore.inTransaction(sqlite) {
                val current = com.holos.reader.epub.AnnotationStore.getById(sqlite, baseline.annotation.id)
                    ?: return@inTransaction AnnotationEditResult.Deleted()
                val changed = current.colorHex != baseline.annotation.colorHex ||
                    current.noteText != baseline.annotation.noteText ||
                    current.updatedAtMs != baseline.annotation.updatedAtMs
                if (changed) {
                    return@inTransaction AnnotationEditResult.Conflict(
                        reason = AnnotationEditConflictReason.STALE_DELETE,
                        currentAnnotation = current,
                        currentRevision = 0L,
                    )
                }
                com.holos.reader.epub.AnnotationStore.deleteReturningCount(sqlite, current.id)
                AnnotationEditResult.Deleted()
            }
        }
        val coord = ReaderSyncCoordinator.forContext(appCtx, db, target)
        val result = coord.deleteAnnotationEdit(
            book = bookRef(book),
            baseline = baseline,
            destinationScope = target.scope,
        )
        if (result is AnnotationEditResult.Deleted && result.outboxEvent != null) {
            foregroundSync.requestPending(appCtx, target)
        }
        return result
    }

    fun deleteAnnotation(context: Context, db: BookDatabase, book: BookRecord, annotationId: Long) =
        deletion.deleteAnnotation(context, db, book, annotationId)

    internal class Deletion(private val requestPending: (Context, VerifiedSyncDestination) -> Unit) {
        fun deleteBookmark(context: Context, db: BookDatabase, book: BookRecord, bookmarkId: Long) =
            deleteBoundEntity(context, db, book, bookmarkId, SyncEntityType.BOOKMARK) { db.deleteBookmark(bookmarkId) }

        fun deleteAnnotation(context: Context, db: BookDatabase, book: BookRecord, annotationId: Long) =
            deleteBoundEntity(context, db, book, annotationId, SyncEntityType.ANNOTATION) { db.deleteAnnotation(annotationId) }

        private fun deleteBoundEntity(
            context: Context,
            db: BookDatabase,
            book: BookRecord,
            id: Long,
            type: SyncEntityType,
            deleteLocal: () -> Unit,
        ) {
            val target = ReaderSyncCoordinator.verifiedDestination(context)
            if (target == null) {
                deleteLocal()
                return
            }
            val appCtx = context.applicationContext
            val sqlite = db.writableDatabase
            val queued = SyncLocalStore.inTransaction(sqlite) {
                // Serialize with an in-flight first binding. Either the row is still unlinked
                // and no create can follow deletion, or its tombstone becomes durable with it.
                val syncId = SyncLocalStore.getBoundEntityId(sqlite, type, id, target.scope)
                if (syncId != null) {
                    val revision = SyncLocalStore.getScopedEntityRevision(sqlite, type, syncId, target.scope)
                    val coord = ReaderSyncCoordinator.forContext(appCtx, db, target)
                    val ref = ReaderSyncController.bookRef(book)
                    when (type) {
                        SyncEntityType.BOOKMARK -> coord.queueBookmarkDelete(ref, syncId, revision)
                        SyncEntityType.ANNOTATION -> coord.queueAnnotationDelete(ref, syncId, revision)
                        SyncEntityType.POSITION -> error("Positions have no local sync binding")
                    }
                }
                deleteLocal()
                syncId != null
            }
            if (queued) requestPending(appCtx, target)
        }
    }

    fun onBookImported(context: Context, book: BookRecord) {
        val appCtx = context.applicationContext
        val target = ReaderSyncCoordinator.verifiedDestination(appCtx) ?: return
        val ref = bookRef(book)
        executor.execute {
            try {
                if (target.matches(ReaderSyncCoordinator.verifiedDestination(appCtx))) {
                    BookDatabase(appCtx).use { db ->
                        ReaderSyncCoordinator.forContext(appCtx, db, target).reconcileDeferredEventsForBook(ref)
                        if (SyncLocalStore.hasPendingBookRehydration(db.readableDatabase, target.scope)) {
                            foregroundSync.requestPending(appCtx, target)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("ReaderSync", "Reading-sync import replay will retry later (${e.javaClass.simpleName})")
            }
        }
    }
}

/** Default-network callback readiness; onAvailable alone does not carry capabilities. */
internal class SyncReconnectSignal {
    private var currentNetwork: Any? = null
    private var wasOnline = false
    private var wasValidated = false

    fun changed(network: Any, online: Boolean, validated: Boolean): Boolean {
        val ready = online && (currentNetwork != network || !wasOnline || (!wasValidated && validated))
        currentNetwork = network
        wasOnline = online
        wasValidated = validated
        return ready
    }

    fun lost(network: Any) {
        if (currentNetwork == network) {
            currentNetwork = null
            wasOnline = false
            wasValidated = false
        }
    }
}
