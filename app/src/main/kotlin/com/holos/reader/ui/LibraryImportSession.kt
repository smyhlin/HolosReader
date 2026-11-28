package com.holos.reader.ui

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Retained work owns application state only; a rotated Activity is never captured by a job. */
internal class LibraryImportSession(context: Context) {
    data class Progress(val completed: Int = 0, val total: Int? = null, val name: String? = null)
    data class Outcome(
        val attemptId: Long = 0,
        val book: BookRecord? = null,
        val batch: BookDatabase.BatchImportResult? = null,
        val error: String? = null,
        val cancelled: Boolean = false,
    )
    data class State(
        val running: Boolean = false,
        val cancelling: Boolean = false,
        val progress: Progress = Progress(),
        val outcome: Outcome? = null,
    )

    private val app = context.applicationContext
    private val db = BookDatabase(app)
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val lock = Any()
    private var thread: Thread? = null
    private var closed = false
    private var retryWork: (() -> Outcome)? = null
    private var attemptId = 0L
    private var observer: ((State) -> Unit)? = null
    @Volatile var state = State()
        private set

    fun attach(listener: (State) -> Unit) {
        observer = listener
        listener(state)
    }

    fun detach() { observer = null }

    fun consumeOutcome(): Outcome? = synchronized(lock) {
        state.outcome?.also { state = state.copy(outcome = null) }
    }

    fun importUris(uris: List<Uri>): Boolean = start {
        val unique = uris.distinct()
        if (unique.size == 1) {
            val name = displayName(unique.first())
            progress(Progress(0, 1, name))
            Outcome(book = db.importFromUri(unique.first(), name))
        } else {
            val result = BookDatabase.BatchImportResult()
            for ((index, uri) in unique.withIndex()) {
                if (cancelled.get()) { result.cancelled = true; break }
                val name = displayName(uri)
                progress(Progress(index, unique.size, name))
                db.importBatchFile(uri, name, result)
                if (result.cancelled) break
                progress(Progress(index + 1, unique.size, name))
            }
            Outcome(batch = result, cancelled = result.cancelled)
        }
    }

    fun importDirectory(uri: Uri): Boolean = start {
        val result = db.importFromDirectoryTree(uri) { count, name ->
            progress(Progress(count, null, name))
        }
        Outcome(batch = result, cancelled = result.cancelled)
    }

    fun createText(title: String, body: String): Boolean = start {
        progress(Progress(0, 1, title))
        Outcome(book = db.importFromPastedText(title, body))
    }

    fun relink(bookId: String, uri: Uri): Boolean = start {
        progress(Progress(0, 1, displayName(uri)))
        val existing = db.getBook(bookId)
        Outcome(book = db.relinkBookFile(bookId, uri, forceLegacy = existing?.contentSha256 == null))
    }

    fun retry(expectedAttempt: Long): Boolean {
        val work = synchronized(lock) {
            if (state.running || expectedAttempt != attemptId) return false
            retryWork
        }
        return work?.let { start(it) } ?: false
    }

    private fun start(work: () -> Outcome): Boolean {
        val startedAttempt = synchronized(lock) {
            if (closed || state.running) return false
            retryWork = work
            cancelled.set(false)
            state = State(running = true)
            ++attemptId
        }
        notifyState()
        executor.execute {
            var outcome: Outcome
            synchronized(lock) { thread = Thread.currentThread() }
            try {
                if (cancelled.get()) throw InterruptedIOException("Import cancelled")
                outcome = work()
            } catch (_: InterruptedIOException) {
                outcome = Outcome(cancelled = true)
            } catch (error: Exception) {
                outcome = if (cancelled.get()) Outcome(cancelled = true)
                else Outcome(error = error.localizedMessage?.take(300) ?: error.javaClass.simpleName)
            } finally {
                synchronized(lock) {
                    thread = null
                    // An interrupted worker must not poison the next job on the retained executor.
                    Thread.interrupted()
                }
            }
            synchronized(lock) {
                // A completed atomic import can win cancellation; keep its successful result visible.
                state = state.copy(running = false, outcome = outcome.copy(attemptId = startedAttempt, cancelled = outcome.cancelled || cancelled.get()))
            }
            notifyState()
        }
        return true
    }

    fun cancel() {
        synchronized(lock) {
            if (!state.running) return
            cancelled.set(true)
            state = state.copy(cancelling = true)
            thread?.interrupt()
        }
        notifyState()
    }

    fun close() {
        detach()
        synchronized(lock) { if (closed) return; closed = true }
        cancel()
        // Queue cleanup after the worker has released files and its database transaction.
        executor.execute { db.close() }
        executor.shutdown()
    }

    private fun progress(value: Progress) {
        synchronized(lock) { state = state.copy(progress = value) }
        notifyState()
    }

    private fun notifyState() { main.post { observer?.invoke(state) } }

    private fun displayName(uri: Uri): String? = try {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }
}
