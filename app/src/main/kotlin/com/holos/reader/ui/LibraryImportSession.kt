package com.holos.reader.ui

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookImportRegistry
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.RtfImporter
import com.holos.reader.epub.TxtImporter
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.web.FeedRef
import com.holos.reader.web.FeedStore
import com.holos.reader.web.WebArticle
import com.holos.reader.web.WebArticles
import com.holos.reader.web.WebImportException
import java.io.File
import java.io.InterruptedIOException
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Retained work owns application state only; a rotated Activity is never captured by a job. */
internal class LibraryImportSession(context: Context) {
    class ArticleDraft(val article: WebArticle, val feed: FeedRef?) {
        var title = article.title
        val excluded = mutableSetOf<Int>()
    }

    class RtfDraft(
        val uri: Uri,
        val displayName: String?,
        val preview: RtfImporter.RtfPreview,
    )

    class TxtImportDraft(
        val stagedRawFile: File,
        val rawSha256: String,
        val displayName: String?,
        val mimeType: String?,
        initialPreview: TxtImporter.EncodingPreview,
    ) {
        var selectedCharsetOverride: String? = null
        var preview: TxtImporter.EncodingPreview = initialPreview
        fun cleanup() { runCatching { stagedRawFile.delete() } }
    }

    data class TxtRelinkEncodingRetry(
        val bookId: String,
        val uri: Uri,
        val errorMessage: String,
    )

    data class Progress(val completed: Int = 0, val total: Int? = null, val name: String? = null)
    data class Outcome(
        val attemptId: Long = 0,
        val book: BookRecord? = null,
        val batch: BookDatabase.BatchImportResult? = null,
        val error: String? = null,
        val cancelled: Boolean = false,
        val duplicate: Boolean = false,
        val article: WebArticle? = null,
        val rtfPreview: RtfDraft? = null,
        val webError: WebImportException? = null,
        val txtPreview: TxtImportDraft? = null,
        val txtRelinkEncodingRetry: TxtRelinkEncodingRetry? = null,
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
    private var retryWork: (() -> Boolean)? = null
    private var activeRequest: OpdsRequest? = null
    var articleDraft: ArticleDraft? = null
        private set
    var rtfDraft: RtfDraft? = null
        private set
    var txtDraft: TxtImportDraft? = null
        private set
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
            val uri = unique.first()
            val name = displayName(uri) ?: uri.lastPathSegment
            val mimeType = runCatching { app.contentResolver.getType(uri) }.getOrNull()
            progress(Progress(0, 1, name))
            if (isRtfCandidate(uri, name)) {
                val preview = buildRtfPreviewFromUri(uri, name)
                Outcome(rtfPreview = RtfDraft(uri, name, preview))
            } else {
                val (stagedRaw, rawSha256) = db.stageUriToTempFile(uri)
                if (BookImportRegistry.isTextImportCandidate(stagedRaw, name, mimeType)) {
                    val preview = try {
                        TxtImporter.previewFile(stagedRaw)
                    } catch (t: Throwable) {
                        stagedRaw.delete()
                        throw t
                    }
                    val draft = TxtImportDraft(stagedRaw, rawSha256, name, mimeType, preview)
                    synchronized(lock) {
                        txtDraft?.cleanup()
                        txtDraft = draft
                    }
                    Outcome(txtPreview = draft)
                } else {
                    val imported = db.importStagedRawFile(stagedRaw, rawSha256, name, mimeType)
                    Outcome(
                        book = imported.book,
                        duplicate = imported.status == BookDatabase.ImportStatus.DUPLICATE,
                    )
                }
            }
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

    fun fetchArticle(urls: List<URI>): Boolean {
        val request = OpdsRequest()
        return start(request, retry = { fetchArticle(urls) }) {
            progress(Progress(0, null, urls.first().host))
            Outcome(article = WebArticles.fetchPages(urls, request))
        }
    }

    fun reviewArticle(article: WebArticle, feed: FeedRef? = null): ArticleDraft =
        ArticleDraft(article, feed).also { articleDraft = it }

    fun discardArticle(draft: ArticleDraft) {
        if (articleDraft === draft) articleDraft = null
    }

    fun reviewRtf(draft: RtfDraft): RtfDraft = synchronized(lock) {
        draft.also { rtfDraft = it }
    }

    fun discardRtf(draft: RtfDraft) {
        synchronized(lock) {
            if (rtfDraft === draft) rtfDraft = null
        }
    }

    fun confirmRtfImport(draft: RtfDraft): Boolean {
        val owned = synchronized(lock) {
            if (rtfDraft !== draft) return false
            rtfDraft = null
            true
        }
        if (!owned) return false
        val started = start {
            progress(Progress(0, 1, draft.displayName ?: draft.preview.title))
            val imported = db.importFromUriWithStatus(draft.uri, draft.displayName)
            Outcome(
                book = imported.book,
                duplicate = imported.status == BookDatabase.ImportStatus.DUPLICATE,
            )
        }
        if (!started) {
            synchronized(lock) { rtfDraft = draft }
        }
        return started
    }

    private fun isRtfCandidate(uri: Uri, displayName: String?): Boolean {
        if (displayName?.lowercase(java.util.Locale.ROOT)?.endsWith(".rtf") == true) return true
        val mime = runCatching { app.contentResolver.getType(uri)?.lowercase(java.util.Locale.ROOT) }.getOrNull()
        if (mime == "application/rtf" || mime == "text/rtf" || mime == "text/richtext") return true
        return try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(32)
                val n = input.read(buf)
                n > 0 && RtfImporter.looksLikeRtfHeader(buf.copyOf(n))
            } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildRtfPreviewFromUri(uri: Uri, displayName: String?): RtfImporter.RtfPreview {
        val tmp = File.createTempFile("rtf-preview-", ".part", app.cacheDir)
        try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw InterruptedIOException("RTF preview cancelled")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > RtfImporter.MAX_RTF_BYTES) {
                            throw com.holos.reader.epub.RtfImportException(
                                "RTF file exceeds the ${RtfImporter.MAX_RTF_BYTES / (1024 * 1024)} MB limit.",
                            )
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: throw java.io.IOException("Unable to open RTF file for preview.")
            val source = RtfImporter.readRawRtfFile(tmp)
            return RtfImporter.preview(source, displayName, isCancelled = { cancelled.get() })
        } finally {
            tmp.delete()
        }
    }

    fun discardTxtDraft(draft: TxtImportDraft) {
        synchronized(lock) {
            if (txtDraft === draft) txtDraft = null
        }
        draft.cleanup()
    }

    fun confirmTxtImport(draft: TxtImportDraft, charsetOverride: String?): Boolean {
        val owned = synchronized(lock) {
            if (txtDraft !== draft) return false
            txtDraft = null
            true
        }
        if (!owned) return false
        val started = start {
            progress(Progress(0, 1, draft.displayName))
            val imported = db.importStagedRawFile(
                stagedRaw = draft.stagedRawFile,
                rawSha256 = draft.rawSha256,
                displayName = draft.displayName,
                mimeType = draft.mimeType,
                charsetOverride = charsetOverride,
            )
            Outcome(
                book = imported.book,
                duplicate = imported.status == BookDatabase.ImportStatus.DUPLICATE,
            )
        }
        if (!started) {
            synchronized(lock) { txtDraft = draft }
        }
        return started
    }

    fun importArticle(draft: ArticleDraft): Boolean {
        if (articleDraft !== draft) return false
        val title = draft.title.trim()
        val selected = draft.article.blocks.filterIndexed { index, _ -> index !in draft.excluded }
        val started = start {
            progress(Progress(0, 1, title))
            val (book, duplicate) = try {
                db.importReviewedArticle(draft.article, title, selected)
            } catch (error: Exception) {
                if (!cancelled.get()) draft.feed?.let { ref -> runCatching { FeedStore(app).use { it.failed(ref) } } }
                throw error
            }
            // An EPUB commit can win cancellation. Preserve that successful result even if the
            // separate feed cache cannot be written. A re-import will recover it by content identity.
            draft.feed?.let { ref ->
                runCatching {
                    FeedStore(app).use { store ->
                        val existing = store.entry(ref)
                        val snapshot = selected.joinToString("\n") { it.text.trim() }.take(32_000)
                        val digest = existing?.remoteEditionDigest
                            ?: com.holos.reader.web.computeEditionDigest(title, existing?.summary.orEmpty(), snapshot, existing?.updatedAt)
                        store.savedWithBook(ref, book.id, digest, title, snapshot, exclusiveOwner = !duplicate)
                    }
                }
            }
            Outcome(book = book, duplicate = duplicate)
        }
        if (started) discardArticle(draft)
        return started
    }

    fun relink(
        bookId: String,
        uri: Uri,
        confirmedLegacy: Boolean = false,
        charsetOverride: String? = null,
    ): Boolean = start {
        progress(Progress(0, 1, displayName(uri)))
        try {
            Outcome(book = db.relinkBookFile(bookId, uri, confirmedLegacy, charsetOverride))
        } catch (e: BookDatabase.TxtRelinkEncodingMismatchException) {
            Outcome(
                txtRelinkEncodingRetry = TxtRelinkEncodingRetry(
                    bookId = bookId,
                    uri = uri,
                    errorMessage = e.localizedMessage?.take(300) ?: e.javaClass.simpleName,
                ),
            )
        }
    }

    fun retry(expectedAttempt: Long): Boolean {
        val work = synchronized(lock) {
            if (state.running || expectedAttempt != attemptId) return false
            retryWork
        }
        return work?.invoke() ?: false
    }

    private fun start(
        request: OpdsRequest? = null,
        retry: (() -> Boolean)? = null,
        work: () -> Outcome,
    ): Boolean {
        val startedAttempt = synchronized(lock) {
            if (closed || state.running) return false
            retryWork = retry ?: { start(work = work) }
            activeRequest = request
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
            } catch (error: WebImportException) {
                outcome = if (cancelled.get()) Outcome(cancelled = true) else Outcome(webError = error)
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
                activeRequest = null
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
            activeRequest?.cancel()
        }
        notifyState()
    }

    fun close() {
        detach()
        val staleTxt = synchronized(lock) {
            if (closed) return
            closed = true
            rtfDraft = null
            articleDraft = null
            txtDraft.also { txtDraft = null }
        }
        staleTxt?.cleanup()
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
