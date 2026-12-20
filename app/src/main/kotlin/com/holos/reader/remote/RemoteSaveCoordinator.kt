package com.holos.reader.remote

import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

internal enum class RemoteSavePhase {
    CONNECTING,
    RENDERING,
    DOWNLOADING,
    CANCELLING,
}

internal enum class RemoteSaveTerminal {
    SUCCEEDED,
    CANCELLED,
    FAILED,
    TIMED_OUT,
}

internal data class RemoteSaveStatus(
    val operationId: String,
    val bookId: String,
    val chapterIndex: Int,
    val title: String,
    val message: String,
    val phase: RemoteSavePhase?,
    val done: Int = 0,
    val total: Int = 0,
    val percent: Int? = null,
    val running: Boolean,
    val cancelling: Boolean = false,
    val terminal: RemoteSaveTerminal? = null,
    val failure: ReaderSaveException? = null,
    val emotion: Boolean = false,
    val resultPresented: Boolean = false,
) {
    fun matchesChapter(targetBookId: String, targetChapterIndex: Int): Boolean =
        bookId == targetBookId && chapterIndex == targetChapterIndex
}

internal class RemoteSaveHandle(
    val operationId: String,
    val bookId: String,
    val chapterIndex: Int,
    val title: String,
    val emotion: Boolean,
    private val bookLock: ReentrantLock = ReentrantLock(),
    private val bookDeletionEpoch: () -> Long = { 0L },
    private val initialDeletionEpoch: Long = 0L,
) {
    private val commitLock = Any()
    val cancelled = AtomicBoolean(false)
    val cancelledByUser = AtomicBoolean(false)
    val deleted = AtomicBoolean(false)
    val timedOut = AtomicBoolean(false)
    val committed = AtomicBoolean(false)
    val terminated = AtomicBoolean(false)
    val cancellation = ReaderRequestCancellation { cancelled.get() }

    fun canCommit(maySendText: () -> Boolean): Boolean =
        !cancelled.get() &&
            !deleted.get() &&
            !timedOut.get() &&
            !terminated.get() &&
            bookDeletionEpoch() == initialDeletionEpoch &&
            maySendText()

    /**
     * Atomically executes the final visibility publish under the per-book delete/publish lock
     * and [commitLock], and marks committed only if it succeeds (#461, #803).
     */
    fun commitWith(maySendText: () -> Boolean, publishReady: () -> Unit): Boolean {
        bookLock.lock()
        try {
            return synchronized(commitLock) {
                if (cancelled.get() ||
                    deleted.get() ||
                    timedOut.get() ||
                    terminated.get() ||
                    bookDeletionEpoch() != initialDeletionEpoch ||
                    !maySendText()
                ) {
                    return@synchronized false
                }
                publishReady()
                committed.set(true)
                true
            }
        } finally {
            bookLock.unlock()
        }
    }

    fun requestCancel(byUser: Boolean): Boolean = synchronized(commitLock) {
        if (terminated.get() || committed.get()) return false
        if (!cancelled.compareAndSet(false, true)) return false
        if (byUser) cancelledByUser.set(true)
        cancellation.disconnect()
        true
    }

    fun requestTimeout(): Boolean = synchronized(commitLock) {
        if (terminated.get() || committed.get()) return false
        timedOut.set(true)
        cancelled.set(true)
        cancellation.disconnect()
        true
    }
}

/**
 * Pure-JVM state coordinator for Remote Save foreground service operations.
 * Tracks operationId-scoped cancellation, API 35 timeout transitions, observer replay
 * across Activity recreation, and terminal outcome delivery.
 */
internal class RemoteSaveCoordinator {
    internal data class FinishResult(
        val status: RemoteSaveStatus,
        val presentedByUi: Boolean,
        val suppressed: Boolean = false,
    )

    internal data class BookDeleteInvalidation(
        val cancelledHandle: RemoteSaveHandle?,
        val clearedStatus: RemoteSaveStatus?,
    )

    private class BookSaveState {
        val lock = ReentrantLock()
        val deletionEpoch = AtomicLong(0L)
    }

    private data class Observer(
        val listener: (RemoteSaveStatus?) -> Unit,
        val onTerminal: ((RemoteSaveStatus) -> Boolean)?,
    )

    private val lock = Any()
    private val bookStates = ConcurrentHashMap<String, BookSaveState>()
    private val operationIds = AtomicLong()
    private val observers = LinkedHashMap<(RemoteSaveStatus?) -> Unit, Observer>()

    private fun bookStateFor(bookId: String): BookSaveState =
        bookStates.computeIfAbsent(bookId) { BookSaveState() }

    /**
     * Serializes deletion of [bookIds] against final Save Audio publication per book (#803).
     * Lock order: per-book locks (sorted by bookId) -> coordinator [lock] -> handle commitLock.
     * Call [markDeleted] only after the database deletion transaction commits.
     */
    fun <T> withBooksDeleted(
        bookIds: Collection<String>,
        onInvalidated: (BookDeleteInvalidation) -> Unit = {},
        action: (markDeleted: () -> Unit) -> T,
    ): T {
        val sortedIds = bookIds.filter { it.isNotBlank() }.toSortedSet()
        if (sortedIds.isEmpty()) return action {}
        val states = sortedIds.map(::bookStateFor)
        states.forEach { it.lock.lock() }
        var invalidation: BookDeleteInvalidation? = null
        var observerSnapshot: List<Observer> = emptyList()
        try {
            return action {
                states.forEach { it.deletionEpoch.incrementAndGet() }
                var cancelledHandle: RemoteSaveHandle? = null
                var clearedStatus: RemoteSaveStatus? = null
                synchronized(lock) {
                    val current = activeHandle
                    if (current != null && current.bookId in sortedIds) {
                        current.deleted.set(true)
                        current.requestCancel(byUser = false)
                        cancelledHandle = current
                    }
                    val curStatus = status
                    if (curStatus != null && curStatus.bookId in sortedIds) {
                        clearedStatus = curStatus
                        status = null
                        observerSnapshot = observers.values.toList()
                    }
                }
                invalidation = BookDeleteInvalidation(cancelledHandle, clearedStatus)
            }
        } finally {
            for (state in states.asReversed()) state.lock.unlock()
            if (observerSnapshot.isNotEmpty()) {
                observerSnapshot.forEach { it.listener(null) }
            }
            invalidation?.let(onInvalidated)
        }
    }

    @Volatile
    var activeHandle: RemoteSaveHandle? = null
        private set

    @Volatile
    var status: RemoteSaveStatus? = null
        private set

    @Volatile
    var completedRevision: Long = 0L
        private set

    fun start(
        bookId: String,
        chapterIndex: Int,
        title: String,
        initialMessage: String,
        emotion: Boolean,
    ): RemoteSaveHandle? {
        val handle: RemoteSaveHandle
        val initial: RemoteSaveStatus
        val snapshot: List<Observer>
        val state = bookStateFor(bookId)
        state.lock.lock()
        try {
            synchronized(lock) {
                if (activeHandle != null) return null
                val id = "remote-save-${operationIds.incrementAndGet()}"
                handle = RemoteSaveHandle(
                    operationId = id,
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    title = title,
                    emotion = emotion,
                    bookLock = state.lock,
                    bookDeletionEpoch = { state.deletionEpoch.get() },
                    initialDeletionEpoch = state.deletionEpoch.get(),
                )
                initial = RemoteSaveStatus(
                    operationId = id,
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    title = title,
                    message = initialMessage,
                    phase = RemoteSavePhase.CONNECTING,
                    running = true,
                    emotion = emotion,
                )
                activeHandle = handle
                status = initial
                snapshot = observers.values.toList()
            }
        } finally {
            state.lock.unlock()
        }
        snapshot.forEach { it.listener(initial) }
        return handle
    }

    fun updateProgress(
        operationId: String,
        phase: RemoteSavePhase,
        done: Int,
        total: Int,
        message: String,
    ): RemoteSaveStatus? {
        val updated: RemoteSaveStatus
        val snapshot: List<Observer>
        synchronized(lock) {
            val handle = activeHandle?.takeIf { it.operationId == operationId } ?: return null
            if (handle.cancelled.get() || handle.deleted.get() || handle.terminated.get()) return null
            val pct = if (total > 0) ((done * 100) / total).coerceIn(0, 100) else null
            updated = RemoteSaveStatus(
                operationId = handle.operationId,
                bookId = handle.bookId,
                chapterIndex = handle.chapterIndex,
                title = handle.title,
                message = message,
                phase = phase,
                done = done,
                total = total,
                percent = pct,
                running = true,
                emotion = handle.emotion,
            )
            status = updated
            snapshot = observers.values.toList()
        }
        snapshot.forEach { it.listener(updated) }
        return updated
    }

    /** Cancels the active operation only if its operationId matches [expectedOperationId]. */
    fun cancelActive(expectedOperationId: String, cancellingMessage: String): RemoteSaveHandle? {
        val handle: RemoteSaveHandle
        val cancellingStatus: RemoteSaveStatus
        val snapshot: List<Observer>
        synchronized(lock) {
            val current = activeHandle?.takeIf { it.operationId == expectedOperationId } ?: return null
            if (!current.requestCancel(byUser = true)) return null
            handle = current
            cancellingStatus = RemoteSaveStatus(
                operationId = current.operationId,
                bookId = current.bookId,
                chapterIndex = current.chapterIndex,
                title = current.title,
                message = cancellingMessage,
                phase = RemoteSavePhase.CANCELLING,
                percent = null,
                running = true,
                cancelling = true,
                emotion = current.emotion,
            )
            status = cancellingStatus
            snapshot = observers.values.toList()
        }
        snapshot.forEach { it.listener(cancellingStatus) }
        return handle
    }

    /**
     * Handles Android 15 (API 35) dataSync FGS timeout by cancelling the active operation
     * and transitioning it immediately to a terminal TIMED_OUT outcome.
     */
    fun timeoutActive(expectedOperationId: String?, timeoutMessage: String): FinishResult? {
        val terminalStatus: RemoteSaveStatus
        val snapshot: List<Observer>
        val wasDeleted: Boolean
        synchronized(lock) {
            val current = activeHandle ?: return null
            if (expectedOperationId != null && current.operationId != expectedOperationId) return null
            if (!current.requestTimeout()) return null
            if (!current.terminated.compareAndSet(false, true)) return null
            activeHandle = null
            wasDeleted = current.deleted.get()
            terminalStatus = RemoteSaveStatus(
                operationId = current.operationId,
                bookId = current.bookId,
                chapterIndex = current.chapterIndex,
                title = current.title,
                message = timeoutMessage,
                phase = null,
                percent = null,
                running = false,
                cancelling = false,
                terminal = RemoteSaveTerminal.TIMED_OUT,
                failure = ReaderSaveException(ReaderSaveStage.POLL, ReaderSaveProblem.TIMED_OUT),
                emotion = current.emotion,
            )
            status = if (wasDeleted) null else terminalStatus
            snapshot = observers.values.toList()
        }
        if (wasDeleted) {
            snapshot.forEach { it.listener(null) }
            return FinishResult(terminalStatus, presentedByUi = false, suppressed = true)
        }
        return deliverTerminal(terminalStatus, snapshot)
    }

    fun finishWorker(
        handle: RemoteSaveHandle,
        result: Result<*>,
        message: (RemoteSaveTerminal, ReaderSaveException?) -> String,
    ): FinishResult? {
        val error = result.exceptionOrNull()
        val outcome = when {
            handle.timedOut.get() -> RemoteSaveTerminal.TIMED_OUT
            handle.cancelled.get() || (error is InterruptedIOException && error !is SocketTimeoutException) ->
                RemoteSaveTerminal.CANCELLED
            else -> RemoteSaveTerminal.FAILED
        }
        return finish(handle.operationId, outcome, error as? ReaderSaveException, message)
    }

    fun finish(
        operationId: String,
        outcome: RemoteSaveTerminal,
        message: String,
        failure: ReaderSaveException? = null,
    ): FinishResult? = finish(operationId, outcome, failure) { _, _ -> message }

    private fun finish(
        operationId: String,
        outcome: RemoteSaveTerminal,
        failure: ReaderSaveException?,
        message: (RemoteSaveTerminal, ReaderSaveException?) -> String,
    ): FinishResult? {
        val terminalStatus: RemoteSaveStatus
        val snapshot: List<Observer>
        val wasDeleted: Boolean
        synchronized(lock) {
            val current = activeHandle?.takeIf { it.operationId == operationId } ?: return null
            if (!current.terminated.compareAndSet(false, true)) return null
            activeHandle = null
            wasDeleted = current.deleted.get()
            val effectiveOutcome = when {
                wasDeleted -> RemoteSaveTerminal.CANCELLED
                current.committed.get() -> RemoteSaveTerminal.SUCCEEDED
                current.timedOut.get() -> RemoteSaveTerminal.TIMED_OUT
                current.cancelled.get() && outcome == RemoteSaveTerminal.SUCCEEDED -> RemoteSaveTerminal.CANCELLED
                else -> outcome
            }
            if (effectiveOutcome == RemoteSaveTerminal.SUCCEEDED) {
                completedRevision++
            }
            val effectiveFailure = failure.takeUnless { effectiveOutcome == RemoteSaveTerminal.SUCCEEDED }
            terminalStatus = RemoteSaveStatus(
                operationId = current.operationId,
                bookId = current.bookId,
                chapterIndex = current.chapterIndex,
                title = current.title,
                message = message(effectiveOutcome, effectiveFailure),
                phase = null,
                percent = null,
                running = false,
                cancelling = false,
                terminal = effectiveOutcome,
                failure = effectiveFailure,
                emotion = current.emotion,
            )
            status = if (wasDeleted) null else terminalStatus
            snapshot = observers.values.toList()
        }
        if (wasDeleted) {
            snapshot.forEach { it.listener(null) }
            return FinishResult(terminalStatus, presentedByUi = false, suppressed = true)
        }
        return deliverTerminal(terminalStatus, snapshot)
    }

    private fun deliverTerminal(terminalStatus: RemoteSaveStatus, snapshot: List<Observer>): FinishResult {
        snapshot.forEach { it.listener(terminalStatus) }
        val presented = snapshot.any { it.onTerminal?.invoke(terminalStatus) == true }
        if (presented) {
            markResultPresented(terminalStatus.operationId)
        }
        val latest = status?.takeIf { it.operationId == terminalStatus.operationId } ?: terminalStatus
        return FinishResult(latest, presented)
    }

    fun observe(
        listener: (RemoteSaveStatus?) -> Unit,
        onTerminal: ((RemoteSaveStatus) -> Boolean)? = null,
    ) {
        val current: RemoteSaveStatus?
        synchronized(lock) {
            observers[listener] = Observer(listener, onTerminal)
            current = status
        }
        listener(current)
    }

    fun removeObserver(listener: (RemoteSaveStatus?) -> Unit) {
        synchronized(lock) {
            observers.remove(listener)
        }
    }

    fun markResultPresented(operationId: String) {
        val updated: RemoteSaveStatus
        val snapshot: List<Observer>
        synchronized(lock) {
            val current = status ?: return
            if (current.operationId != operationId || current.resultPresented) return
            updated = current.copy(resultPresented = true)
            status = updated
            snapshot = observers.values.toList()
        }
        snapshot.forEach { it.listener(updated) }
    }
}
