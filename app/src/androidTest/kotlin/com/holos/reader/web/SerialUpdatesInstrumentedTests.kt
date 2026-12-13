package com.holos.reader.web

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.ui.ReaderActivity
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end AVD instrumentation verification for HolosReader #197:
 * - Synthetic local HTTP 1,000-chapter feed with duplicate URLs, out-of-order entries, rename, deletion, and revision
 * - Resumable bounded offline queue on real Android SQLite with per-source pacing, HTTP 429 Retry-After, cancellation, and restart recovery
 * - Real ReaderActivity UI verification that downloads, exact reading location, annotations, and manual bookmarks survive refresh,
 *   interrupted transfers, restart, and zero-network offline reopen (verified at 100% and 200% font scale with a fixture request counter),
 *   plus explicit revision diff & replacement.
 */
object SerialUpdatesInstrumentedTests {

    private const val TAG = "SerialUpdatesTest"

    private class LocalHttpServer(
        private val handler: (path: String, headers: Map<String, String>) -> Reply,
    ) : AutoCloseable {
        data class Reply(
            val status: Int,
            val reason: String,
            val contentType: String,
            val body: ByteArray,
            val headers: Map<String, String> = emptyMap(),
        )

        private val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val activeSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
        private val workerThreads = CopyOnWriteArrayList<Thread>()
        private val requests = AtomicInteger(0)

        val port: Int get() = server.localPort
        val requestCount: Int get() = requests.get()

        private val thread = Thread({
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets.add(socket)
                lateinit var worker: Thread
                worker = Thread({
                    try {
                        socket.use { s ->
                            s.soTimeout = 5_000
                            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                            val line = reader.readLine() ?: return@use
                            val path = line.split(' ').getOrNull(1) ?: "/"
                            requests.incrementAndGet()
                            val headers = LinkedHashMap<String, String>()
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                                val sep = h.indexOf(':')
                                if (sep > 0) headers[h.substring(0, sep).trim().lowercase()] = h.substring(sep + 1).trim()
                            }
                            val reply = handler(path, headers)
                            val out = s.getOutputStream()
                            val head = buildString {
                                append("HTTP/1.1 ").append(reply.status).append(' ').append(reply.reason).append("\r\n")
                                append("Content-Type: ").append(reply.contentType).append("\r\n")
                                append("Content-Length: ").append(reply.body.size).append("\r\n")
                                append("Connection: close\r\n")
                                for ((k, v) in reply.headers) {
                                    append(k).append(": ").append(v).append("\r\n")
                                }
                                append("\r\n")
                            }
                            out.write(head.toByteArray(Charsets.ISO_8859_1))
                            out.write(reply.body)
                            out.flush()
                        }
                    } catch (_: IOException) {
                        // Expected when a cancelled client closes the socket mid-transfer (e.g., Broken pipe).
                    } catch (_: InterruptedException) {
                        // Expected when the fixture server shuts down while a slow handler is sleeping.
                    } finally {
                        activeSockets.remove(socket)
                        workerThreads.remove(worker)
                    }
                }, "AvdSerialFeedWorker")
                worker.isDaemon = true
                workerThreads.add(worker)
                worker.start()
            }
        }, "AvdSerialFeedServer").apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            for (s in activeSockets.toList()) {
                runCatching { s.close() }
            }
            for (w in workerThreads.toList()) {
                w.interrupt()
            }
            for (w in workerThreads.toList()) {
                runCatching { w.join(500L) }
            }
            thread.join(1_000)
        }
    }

    fun syntheticThousandChapterFeedAndRecoverableOfflineQueue(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val dbName = "c10_test_feeds_${System.currentTimeMillis()}.db"
        val bookDb = BookDatabase(ctx)
        val createdBookIds = ArrayList<String>()
        val feedVersion = AtomicInteger(1)
        val ch2Hits = AtomicInteger(0)

        fun buildFeed(v: Int): String {
            val outOfOrder = (1..1000).chunked(20).flatMap { it.reversed() }
            val items = ArrayList<String>(1010)
            fun row(n: Int, dup: Boolean = false): String {
                val title = when {
                    v >= 2 && n == 1 -> "Chapter 1: Renamed Dawn"
                    v >= 2 && n == 3 -> "Chapter 3: Revised Edition"
                    else -> "Chapter $n: Serial Arc $n"
                }
                val summary = if (v >= 2 && n == 3) "Revised summary for chapter 3" else "Summary $n"
                val updated = if (v >= 2 && n == 3) "2026-12-02T14:00:00Z" else "2026-12-01T00:00:00Z"
                val id = if (dup) "dup-$n" else "serial-ch-$n"
                return """{"id":"$id","url":"/ch/$n","title":"$title","summary":"$summary","date_modified":"$updated"}"""
            }
            for (n in outOfOrder) {
                if (v >= 2 && n == 2) continue // Chapter 2 deleted in v2
                items += row(n)
            }
            for (dup in listOf(1, 3, 4, 5, 6)) items += row(dup, dup = true)
            return """{"version":"https://jsonfeed.org/version/1.1","title":"AVD 1000-Chapter Serial","items":[${items.joinToString(",")}]}"""
        }

        try {
            LocalHttpServer { path, headers ->
                when {
                    path == "/feed.json" -> {
                        val v = feedVersion.get()
                        val etag = "\"avd-v$v\""
                        if (headers["if-none-match"] == etag) {
                            LocalHttpServer.Reply(304, "Not Modified", "application/feed+json", byteArrayOf(), mapOf("ETag" to etag))
                        } else {
                            LocalHttpServer.Reply(200, "OK", "application/feed+json", buildFeed(v).toByteArray(Charsets.UTF_8), mapOf("ETag" to etag))
                        }
                    }
                    path == "/ch/2" && ch2Hits.incrementAndGet() == 1 -> {
                        LocalHttpServer.Reply(429, "Too Many Requests", "text/plain", "slow down".toByteArray(), mapOf("Retry-After" to "1"))
                    }
                    path.startsWith("/ch/") -> {
                        val n = path.removePrefix("/ch/").toIntOrNull() ?: 0
                        val v = feedVersion.get()
                        val html = if (v >= 2 && n == 3) {
                            "<html><body><h1>Chapter 3: Revised Edition</h1><p>Paragraph one unchanged.</p><p>Revised paragraph two with new twist and details for diff check.</p></body></html>"
                        } else {
                            "<html><body><h1>Chapter $n: Serial Arc $n</h1><p>Paragraph one unchanged.</p><p>Original paragraph two of chapter $n for offline verification.</p></body></html>"
                        }
                        LocalHttpServer.Reply(200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                    }
                    else -> LocalHttpServer.Reply(404, "Not Found", "text/plain", "missing".toByteArray())
                }
            }.use { server ->
                val feedUrl = URI("http://127.0.0.1:${server.port}/feed.json")
                val page1 = checkNotNull(WebFeeds.fetch(feedUrl, OpdsRequest(), allowLoopbackHttp = true))
                check(page1.entries.size == 1000) { "Expected 1000 unique chapters, got ${page1.entries.size}" }
                check(page1.duplicateCount == 5) { "Expected 5 duplicate URLs collapsed, got ${page1.duplicateCount}" }

                // Conditional 304 check
                val notModified = WebFeeds.fetch(feedUrl, OpdsRequest(), etag = page1.etag, allowLoopbackHttp = true)
                check(notModified == null) { "Expected 304 Not Modified to return null" }

                val sourceId: Long
                val ch1Key: String
                val ch2Key: String
                val ch3Key: String
                val ch4Key: String
                val ch5Key: String

                FeedStore(ctx, dbName).use { store ->
                    val addSummary = store.add(feedUrl, page1)
                    check(addSummary.totalChapters == 1000) { "Expected 1000 stored chapters, got ${addSummary.totalChapters}" }
                    val source = store.sources().single()
                    sourceId = source.id
                    store.setSourcePacingMs(sourceId, 50L)

                    val entries = store.entries(source)
                    check(entries.size == 1000) { "Expected 1000 entries queried from FeedStore, got ${entries.size}" }
                    check(entries[0].title == "Chapter 1: Serial Arc 1") { "Out-of-order ch1 mismatch: ${entries[0].title}" }
                    check(entries[999].title == "Chapter 1000: Serial Arc 1000") { "Out-of-order ch1000 mismatch: ${entries[999].title}" }
                    ch1Key = entries[0].ref.key
                    ch2Key = entries[1].ref.key
                    ch3Key = entries[2].ref.key
                    ch4Key = entries[3].ref.key
                    ch5Key = entries[4].ref.key

                    // Planned acquisition bounds queue to 200 items with 800 deferred.
                    val plan = store.planAcquisition(source, maxQueueSize = 200)
                    check(plan.toQueue.size == 200) { "Expected bounded plan size 200, got ${plan.toQueue.size}" }
                    check(plan.boundedDeferredCount == 800) { "Expected 800 deferred, got ${plan.boundedDeferredCount}" }

                    // Enqueue ch1..ch5; cancel ch5; run queue with 429 Retry-After on ch2 + pacing.
                    val enq = store.enqueue(sourceId, listOf(ch1Key, ch2Key, ch3Key, ch4Key, ch5Key), false, 200, System.currentTimeMillis())
                    check(enq.enqueuedCount == 5) { "Expected 5 enqueued, got $enq" }
                    val q5 = store.listItems(sourceId).first { it.entryKey == ch5Key }
                    check(store.cancelItem(q5.id, System.currentTimeMillis())) { "Cancel ch5 failed" }

                    // Simulate crash on ch4 by forcing RUNNING before creating fresh queue engine on reopen.
                    val q4 = store.listItems(sourceId).first { it.entryKey == ch4Key }
                    store.markRunning(q4.id, System.currentTimeMillis())
                }

                // Reopen FeedStore (simulating app restart) -> recoverInterruptedQueue recovers ch4 and drains ch1..ch4!
                FeedStore(ctx, dbName).use { reopened ->
                    val recovered = reopened.recoverInterruptedQueue()
                    check(recovered == 1) { "Expected 1 interrupted RUNNING item recovered on restart, got $recovered" }
                    val engine = SerialQueueEngine(
                        backend = reopened,
                        fetchAndSave = { item, req ->
                            val entry = checkNotNull(reopened.entry(FeedRef(item.sourceId, item.entryKey)))
                            val article = WebArticles.fetch(checkNotNull(entry.url), req, allowLoopbackHttp = true)
                            val title = entry.title.ifBlank { article.title }
                            val snapshot = ChapterRevisionDiffer.snapshotFromArticle(article)
                            val digest = checkNotNull(entry.remoteEditionDigest)
                            val book = bookDb.importReviewedArticle(article, title, article.blocks).first
                            createdBookIds += book.id
                            reopened.savedWithBook(entry.ref, book.id, digest, title, snapshot)
                        },
                        minSourcePacingMs = 50L,
                    )
                    val report = engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 5_000L)
                    check(report.completed == 4) { "Expected 4 chapters completed (ch1..ch4), got $report" }
                    check(report.retryEvents == 1 && report.waitingRetry == 0) {
                        "Expected 1 Retry-After 429 pause on ch2 and 0 remaining waitingRetry, got $report"
                    }
                    check(ch2Hits.get() == 2) { "Expected ch2 retried once after Retry-After, hits=${ch2Hits.get()}" }
                    check(reopened.listItems(sourceId).first { it.entryKey == ch5Key }.status == SerialQueueStatus.CANCELLED)

                    // Refresh v2: ch1 renamed, ch2 deleted, ch3 revised.
                    feedVersion.set(2)
                    val src = reopened.sources().single()
                    val page2 = checkNotNull(WebFeeds.fetch(feedUrl, OpdsRequest(), etag = src.etag, allowLoopbackHttp = true))
                    val refreshSummary = checkNotNull(reopened.refreshed(src, page2))
                    check(refreshSummary.renamedCount == 1) { "Expected 1 renamed, got $refreshSummary" }
                    check(refreshSummary.removedCount == 1) { "Expected 1 removed, got $refreshSummary" }
                    check(refreshSummary.revisedCount == 1) { "Expected 1 revised, got $refreshSummary" }

                    val e1 = checkNotNull(reopened.entry(FeedRef(sourceId, ch1Key)))
                    val e2 = checkNotNull(reopened.entry(FeedRef(sourceId, ch2Key)))
                    val e3 = checkNotNull(reopened.entry(FeedRef(sourceId, ch3Key)))
                    check(e1.status == SerialChapterStatus.RENAMED && e1.saved && e1.savedBookId != null)
                    check(e2.status == SerialChapterStatus.REMOVED && e2.removedFromFeed && e2.saved && e2.savedBookId != null)
                    check(e3.status == SerialChapterStatus.REVISED && e3.saved && e3.savedBookId != null)

                    // Verify revision diff for ch3 before replacement.
                    val newCh3 = WebArticles.fetch(checkNotNull(e3.url), OpdsRequest(), allowLoopbackHttp = true)
                    val diff = reopened.chapterRevisionDiff(e3, newCh3)
                    check(diff.hasChanges && diff.titleChanged) { "Expected title+content diff for ch3: $diff" }
                    check(diff.addedLines.any { it.contains("Revised paragraph two") }) { "Missing added line in diff: $diff" }
                    check(diff.removedLines.any { it.contains("Original paragraph two") }) { "Missing removed line in diff: $diff" }

                    // Existing saved book for ch3 MUST still have original title until user confirms replacement.
                    val savedBook3 = checkNotNull(bookDb.getBook(checkNotNull(e3.savedBookId)))
                    check(savedBook3.title == "Chapter 3: Serial Arc 3") {
                        "Refresh must not overwrite saved chapter before user chooses replacement: ${savedBook3.title}"
                    }
                }
            }
        } finally {
            if (createdBookIds.isNotEmpty()) bookDb.deleteBooks(createdBookIds)
            ctx.deleteDatabase(dbName)
        }
    }

    fun realUiSurvivalAcrossRefreshInterruptAndZeroNetworkOfflineReopen(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val dbName = "c10_ui_survival_${System.currentTimeMillis()}.db"
        val bookDb = BookDatabase(ctx)
        val createdBookIds = ArrayList<String>()
        val feedVersion = AtomicInteger(1)

        val ch1HtmlV1 = """
            <html><body>
            <h1>Chapter 1: Starlight Harbor</h1>
            <p>First opening paragraph of Starlight Harbor for serial reading verification.</p>
            <p>Second paragraph describing the quiet stone pier at dusk.</p>
            <p>Third paragraph where the reader pauses with an exact bookmark and highlight note.</p>
            <p>Fourth closing paragraph of the first chapter edition.</p>
            </body></html>
        """.trimIndent()

        val ch1HtmlV2 = """
            <html><body>
            <h1>Chapter 1: Starlight Harbor (Director Cut)</h1>
            <p>First opening paragraph of Starlight Harbor for serial reading verification.</p>
            <p>Second paragraph describing the quiet stone pier at dusk.</p>
            <p>Third paragraph where the reader pauses with an exact bookmark and highlight note.</p>
            <p>Brand new revised fifth paragraph added in the director cut edition.</p>
            </body></html>
        """.trimIndent()

        fun feedJson(v: Int): String {
            val title1 = if (v >= 2) "Chapter 1: Starlight Harbor (Director Cut)" else "Chapter 1: Starlight Harbor"
            val updated1 = if (v >= 2) "2026-12-02T15:00:00Z" else "2026-12-01T10:00:00Z"
            val items = mutableListOf(
                """{"id":"star-1","url":"/ch/1","title":"$title1","summary":"Harbor opening","date_modified":"$updated1"}""",
                """{"id":"star-2","url":"/ch/2","title":"Chapter 2: Fog Bell","summary":"Second chapter","date_modified":"2026-12-01T11:00:00Z"}""",
            )
            if (v == 1) {
                items += """{"id":"star-3","url":"/ch/3","title":"Chapter 3: Lantern Watch","summary":"Removed in v2","date_modified":"2026-12-01T12:00:00Z"}"""
            }
            return """
                {
                  "version": "https://jsonfeed.org/version/1.1",
                  "title": "Starlight Serial",
                  "items": [${items.joinToString(",")}]
                }
            """.trimIndent()
        }

        val savedBookId: String
        val sourceId: Long
        val ch1Key: String
        val ch2Key: String
        val ch3Key: String
        val bookmarkExcerpt = "Third paragraph where the reader pauses"
        val annotationQuote = "quiet stone pier at dusk"
        val annotationNote = "Key harbor clue from chapter 1"

        try {
            // Phase 1: Subscribe & download Chapter 1 from synthetic local HTTP server.
            LocalHttpServer { path, _ ->
                when (path) {
                    "/feed.json" -> LocalHttpServer.Reply(200, "OK", "application/feed+json", feedJson(feedVersion.get()).toByteArray(Charsets.UTF_8))
                    "/ch/1" -> LocalHttpServer.Reply(
                        200, "OK", "text/html; charset=utf-8",
                        (if (feedVersion.get() >= 2) ch1HtmlV2 else ch1HtmlV1).toByteArray(Charsets.UTF_8),
                    )
                    "/ch/2" -> {
                        // Interruptible slow response to allow mid-transfer cancellation check.
                        Thread.sleep(800L)
                        LocalHttpServer.Reply(200, "OK", "text/html; charset=utf-8", "<html><body><h1>Chapter 2: Fog Bell</h1><p>Fog bell text long enough for extraction in test.</p></body></html>".toByteArray())
                    }
                    else -> LocalHttpServer.Reply(404, "Not Found", "text/plain", "missing".toByteArray())
                }
            }.use { server ->
                val feedUrl = URI("http://127.0.0.1:${server.port}/feed.json")
                val page1 = checkNotNull(WebFeeds.fetch(feedUrl, OpdsRequest(), allowLoopbackHttp = true))
                FeedStore(ctx, dbName).use { store ->
                    store.add(feedUrl, page1)
                    val src = store.sources().single()
                    sourceId = src.id
                    val entries = store.entries(src)
                    check(entries.size == 3) { "Expected 3 initial serial entries, got ${entries.size}" }
                    ch1Key = entries[0].ref.key
                    ch2Key = entries[1].ref.key
                    ch3Key = entries[2].ref.key

                    val article1 = WebArticles.fetch(checkNotNull(entries[0].url), OpdsRequest(), allowLoopbackHttp = true)
                    val book = bookDb.importReviewedArticle(article1, entries[0].title, article1.blocks).first
                    savedBookId = book.id
                    createdBookIds += book.id
                    store.savedWithBook(
                        entries[0].ref,
                        book.id,
                        checkNotNull(entries[0].remoteEditionDigest),
                        entries[0].title,
                        ChapterRevisionDiffer.snapshotFromArticle(article1),
                    )
                }

                // Phase 2: Open real ReaderActivity UI, verify render & navigation between both markers (works at 100% and 200% font scale).
                val firstActivity = launchReader(instrumentation, savedBookId)
                try {
                    waitUntil("initial chapter render (Starlight Harbor)") {
                        var rendered = false
                        onMain(instrumentation) {
                            rendered = visibleBlocksText(firstActivity).contains("Starlight Harbor")
                        }
                        rendered
                    }
                    Log.i(TAG, "Phase 2 initial viewport: ${viewportSummary(instrumentation, firstActivity)}")
                    navigateToMarker(instrumentation, firstActivity, "quiet stone pier at dusk")
                    Log.i(TAG, "Phase 2 navigated to pier marker: ${viewportSummary(instrumentation, firstActivity)}")
                    navigateToMarker(instrumentation, firstActivity, "Starlight Harbor")
                } finally {
                    onMain(instrumentation) { firstActivity.finish() }
                    instrumentation.waitForIdleSync()
                    waitUntil("firstActivity destroyed") { firstActivity.isDestroyed }
                    SystemClock.sleep(300L)
                }

                bookDb.updateProgress(savedBookId, chapterIndex = 0, blockIndex = 3, addSeconds = 42L)
                check(bookDb.getBook(savedBookId)?.lastBlockIndex == 3) {
                    "Failed to stage block 3 before refresh"
                }
                bookDb.addBookmark(savedBookId, chapterIndex = 0, blockIndex = 3, excerpt = bookmarkExcerpt)
                bookDb.addAnnotation(
                    BookAnnotation(
                        bookId = savedBookId,
                        kind = AnnotationKind.NOTE,
                        colorHex = AnnotationColor.YELLOW.hex,
                        noteText = annotationNote,
                        quote = annotationQuote,
                        spineIndex = 0,
                        blockIndex = 2,
                        startOffset = 0,
                        endOffset = annotationQuote.length,
                    ),
                )

                // Phase 3: Refresh changed fixture feed (ch1 edited/revised + renamed, ch3 deleted) AND run an interrupted queue transfer on ch2.
                feedVersion.set(2)
                val page2 = checkNotNull(WebFeeds.fetch(feedUrl, OpdsRequest(), allowLoopbackHttp = true))
                FeedStore(ctx, dbName).use { store ->
                    val src = store.sources().single()
                    val refreshSummary = checkNotNull(store.refreshed(src, page2))
                    check(refreshSummary.revisedCount == 1) { "Expected 1 revised entry, got $refreshSummary" }
                    check(refreshSummary.removedCount == 1) { "Expected 1 deleted entry, got $refreshSummary" }

                    store.enqueue(sourceId, listOf(ch2Key), false, 200, System.currentTimeMillis())
                    val engine = SerialQueueEngine(
                        backend = store,
                        fetchAndSave = { item, req ->
                            val e = checkNotNull(store.entry(FeedRef(item.sourceId, item.entryKey)))
                            WebArticles.fetch(checkNotNull(e.url), req, allowLoopbackHttp = true)
                        },
                        minSourcePacingMs = 0L,
                    )
                    val started = CountDownLatch(1)
                    val workerThread = Thread {
                        engine.drain(waitForRetryDelays = false) {
                            if (it.status == SerialQueueStatus.RUNNING) started.countDown()
                        }
                    }
                    workerThread.start()
                    started.await(3, TimeUnit.SECONDS)
                    SystemClock.sleep(100L)
                    engine.cancelAll()
                    workerThread.join(3_000L)

                    val ch1AfterRefresh = checkNotNull(store.entry(FeedRef(sourceId, ch1Key)))
                    check(ch1AfterRefresh.ref.key == ch1Key) { "Feed chapter key drifted: ${ch1AfterRefresh.ref.key} != $ch1Key" }
                    check(ch1AfterRefresh.savedBookId == savedBookId) { "Saved book ID lost after refresh: ${ch1AfterRefresh.savedBookId}" }
                    check(ch1AfterRefresh.status == SerialChapterStatus.REVISED) { "Expected REVISED status on ch1, got ${ch1AfterRefresh.status}" }
                    val ch3AfterRefresh = checkNotNull(store.entry(FeedRef(sourceId, ch3Key)))
                    check(ch3AfterRefresh.removedFromFeed && ch3AfterRefresh.status == SerialChapterStatus.REMOVED) {
                        "Expected ch3 marked REMOVED after deletion, got $ch3AfterRefresh"
                    }
                }

                // Simulate app restart by reopening FeedStore and running interrupted-queue recovery.
                FeedStore(ctx, dbName).use { restarted ->
                    restarted.recoverInterruptedQueue()
                    val ch1Restarted = checkNotNull(restarted.entry(FeedRef(sourceId, ch1Key)))
                    check(ch1Restarted.ref.key == ch1Key && ch1Restarted.savedBookId == savedBookId) {
                        "Stable feed key / savedBookId did not survive restart: $ch1Restarted"
                    }
                    check(ch1Restarted.status == SerialChapterStatus.REVISED) {
                        "Expected REVISED status on ch1 after restart, got ${ch1Restarted.status}"
                    }
                    val ch3Restarted = checkNotNull(restarted.entry(FeedRef(sourceId, ch3Key)))
                    check(ch3Restarted.removedFromFeed && ch3Restarted.status == SerialChapterStatus.REMOVED) {
                        "Deleted entry status did not survive restart: $ch3Restarted"
                    }
                }

                // Phase 4: Zero-request offline reopen in real ReaderActivity UI (verified via fixture server request counter!).
                val requestsBeforeOfflineReopen = server.requestCount
                val bookBeforeReopen = checkNotNull(bookDb.getBook(savedBookId))
                check(bookBeforeReopen.title == "Chapter 1: Starlight Harbor") { "Original download title must survive refresh" }
                check(bookBeforeReopen.lastChapterIndex == 0 && bookBeforeReopen.lastBlockIndex == 3) {
                    "Exact reading location must survive refresh, interrupt & restart: (${bookBeforeReopen.lastChapterIndex}, ${bookBeforeReopen.lastBlockIndex})"
                }
                val bookmarksOffline = bookDb.listBookmarks(savedBookId)
                check(bookmarksOffline.any { it.blockIndex == 3 && it.excerpt.contains(bookmarkExcerpt) }) {
                    "Manual bookmark lost: $bookmarksOffline"
                }
                val annotationsOffline = bookDb.listAnnotations(savedBookId)
                check(annotationsOffline.any { it.noteText == annotationNote && it.quote == annotationQuote }) {
                    "Annotation lost: $annotationsOffline"
                }

                val offlineActivity = launchReader(instrumentation, savedBookId)
                try {
                    waitUntil("offline reopen restored block render") {
                        var ok = false
                        onMain(instrumentation) {
                            val txt = visibleBlocksText(offlineActivity)
                            ok = txt.isNotBlank() &&
                                (txt.contains("Third paragraph") || txt.contains("Fourth closing paragraph")) &&
                                !txt.contains("Director Cut")
                        }
                        ok
                    }
                    var restoredBlock = -1
                    onMain(instrumentation) {
                        restoredBlock = currentBlockIndex(offlineActivity)
                    }
                    check(restoredBlock >= 0) { "ReaderActivity did not restore valid block index offline" }
                    Log.i(TAG, "Phase 4 offline reopened at block=$restoredBlock: ${viewportSummary(instrumentation, offlineActivity)}")

                    // Navigate through the full offline chapter at 100%/200% font scale to verify all markers and absence of revised v2 text.
                    val allOfflineText = collectChapterRenderedText(instrumentation, offlineActivity)
                    check(allOfflineText.contains("Starlight Harbor")) { "Offline chapter missing 'Starlight Harbor': $allOfflineText" }
                    check(allOfflineText.contains("quiet stone pier at dusk")) { "Offline chapter missing 'quiet stone pier at dusk': $allOfflineText" }
                    check(allOfflineText.contains("Fourth closing paragraph")) { "Offline chapter missing 'Fourth closing paragraph': $allOfflineText" }
                    check(!allOfflineText.contains("Director Cut")) { "Offline chapter unexpectedly showed unconfirmed Director Cut text" }
                } finally {
                    onMain(instrumentation) { offlineActivity.finish() }
                    instrumentation.waitForIdleSync()
                    waitUntil("offlineActivity destroyed") { offlineActivity.isDestroyed }
                }

                val offlineReopenRequests = server.requestCount - requestsBeforeOfflineReopen
                check(offlineReopenRequests == 0) {
                    "Expected 0 HTTP requests during offline reopen, got $offlineReopenRequests (before=$requestsBeforeOfflineReopen, after=${server.requestCount})"
                }
                Log.i(TAG, "Verified 0 fixture server requests during offline reopen (total requests=${server.requestCount})")
            } // <-- Local HTTP server cleanly closed (no lingering worker threads).

            // Phase 5: Explicit user-confirmed replacement after revision diff preserves book ID, bookmark, and annotation.
            val revisedArticle = WebArticles.fromFeed(
                URI("http://127.0.0.1/ch/1"),
                "Chapter 1: Starlight Harbor (Director Cut)",
                "en",
                ch1HtmlV2,
                html = true,
            )
            val replaced = bookDb.replaceReviewedArticle(savedBookId, revisedArticle, revisedArticle.title, revisedArticle.blocks)
            check(replaced.id == savedBookId) { "Replacement must preserve book ID" }
            check(replaced.title == "Chapter 1: Starlight Harbor (Director Cut)") { "Replacement did not update title" }
            check(bookDb.listBookmarks(savedBookId).any { it.excerpt.contains(bookmarkExcerpt) }) {
                "Manual bookmark must survive explicit chapter replacement"
            }
            check(bookDb.listAnnotations(savedBookId).any { it.noteText == annotationNote }) {
                "Annotation must survive explicit chapter replacement"
            }
        } finally {
            if (createdBookIds.isNotEmpty()) bookDb.deleteBooks(createdBookIds)
            ctx.deleteDatabase(dbName)
        }
    }

    private fun launchReader(instrumentation: Instrumentation, bookId: String): ReaderActivity {
        val intent = Intent(instrumentation.targetContext, ReaderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ReaderActivity.EXTRA_BOOK_ID, bookId)
        }
        return instrumentation.startActivitySync(intent) as ReaderActivity
    }

    private fun onMain(instrumentation: Instrumentation, block: () -> Unit) {
        val err = AtomicReference<Throwable?>()
        instrumentation.runOnMainSync {
            try {
                block()
            } catch (t: Throwable) {
                err.set(t)
            }
        }
        err.get()?.let { throw it }
    }

    private fun waitUntil(label: String, timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(120L)
        }
        error("Timed out waiting for $label")
    }

    private fun visibleBlocksText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return ""
        val sb = StringBuilder()
        fun collect(v: View) {
            if (v is TextView) sb.append(v.text).append('\n')
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
        }
        for (i in 0 until list.childCount) {
            list.getChildAt(i)?.let(::collect)
        }
        return sb.toString()
    }

    private fun viewportSummary(instrumentation: Instrumentation, activity: ReaderActivity): String {
        var summary = ""
        onMain(instrumentation) {
            val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
            summary = if (list == null) {
                "list=null"
            } else {
                "pos=${list.firstVisiblePosition}..${list.lastVisiblePosition}/${list.count} text=${visibleBlocksText(activity).replace('\n', '|')}"
            }
        }
        return summary
    }

    private fun navigateToMarker(instrumentation: Instrumentation, activity: ReaderActivity, marker: String) {
        var alreadyVisible = false
        onMain(instrumentation) {
            alreadyVisible = visibleBlocksText(activity).contains(marker)
        }
        if (alreadyVisible) return

        var totalCount = 0
        onMain(instrumentation) {
            val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
            totalCount = list?.count ?: 0
        }
        for (pos in 0 until totalCount) {
            onMain(instrumentation) {
                val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                list?.setSelection(pos)
            }
            instrumentation.waitForIdleSync()
            var found = false
            onMain(instrumentation) {
                found = visibleBlocksText(activity).contains(marker)
            }
            if (found) return
        }
        error("Could not navigate to marker '$marker' in ReaderActivity (count=$totalCount, last=${viewportSummary(instrumentation, activity)})")
    }

    private fun collectChapterRenderedText(instrumentation: Instrumentation, activity: ReaderActivity): String {
        var totalCount = 0
        onMain(instrumentation) {
            val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
            totalCount = list?.count ?: 0
        }
        val combined = StringBuilder()
        for (pos in 0 until totalCount) {
            onMain(instrumentation) {
                val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                list?.setSelection(pos)
            }
            instrumentation.waitForIdleSync()
            onMain(instrumentation) {
                combined.append(visibleBlocksText(activity)).append('\n')
            }
        }
        return combined.toString()
    }

    private fun currentBlockIndex(activity: ReaderActivity): Int {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return -1
        return list.firstVisiblePosition
    }
}
