package com.holos.reader.web

import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.parseRetryAfterMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SerialUpdatesTest {

    private class LocalHttpServer(
        private val handler: (path: String, headers: Map<String, String>) -> HttpReply,
    ) : AutoCloseable {
        data class HttpReply(
            val status: Int,
            val statusText: String,
            val contentType: String,
            val body: ByteArray,
            val extraHeaders: Map<String, String> = emptyMap(),
        )

        private val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = server.localPort
        val requestLog = CopyOnWriteArrayList<Pair<String, Long>>()

        private val thread = Thread({
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    socket.use { s ->
                        s.soTimeout = 5_000
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(' ')
                        val path = parts.getOrNull(1) ?: "/"
                        val headers = LinkedHashMap<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val sep = line.indexOf(':')
                            if (sep > 0) {
                                headers[line.substring(0, sep).trim().lowercase()] = line.substring(sep + 1).trim()
                            }
                        }
                        requestLog.add(path to System.currentTimeMillis())
                        val reply = handler(path, headers)
                        val out = s.getOutputStream()
                        val head = buildString {
                            append("HTTP/1.1 ").append(reply.status).append(' ').append(reply.statusText).append("\r\n")
                            append("Content-Type: ").append(reply.contentType).append("\r\n")
                            append("Content-Length: ").append(reply.body.size).append("\r\n")
                            append("Connection: close\r\n")
                            for ((k, v) in reply.extraHeaders) {
                                append(k).append(": ").append(v).append("\r\n")
                            }
                            append("\r\n")
                        }
                        out.write(head.toByteArray(Charsets.ISO_8859_1))
                        out.write(reply.body)
                        out.flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "SerialTestHttpServer").apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    private class InMemoryQueueBackend : SerialQueueBackend {
        private val idGen = AtomicLong(1L)
        private val items = LinkedHashMap<Long, SerialQueueItem>()
        private val sourceBackoff = ConcurrentHashMap<Long, Long>()

        fun forceStatusForCrashSimulation(itemId: Long, status: SerialQueueStatus) {
            items[itemId]?.let { items[itemId] = it.copy(status = status) }
        }

        override fun recoverInterrupted(nowMs: Long): Int {
            var count = 0
            for ((id, item) in items.entries.toList()) {
                if (item.status == SerialQueueStatus.RUNNING) {
                    items[id] = item.copy(status = SerialQueueStatus.QUEUED)
                    count++
                }
            }
            return count
        }

        override fun activeCount(): Int = items.values.count {
            it.status in setOf(
                SerialQueueStatus.QUEUED,
                SerialQueueStatus.RUNNING,
                SerialQueueStatus.WAITING_RETRY,
                SerialQueueStatus.PAUSED_OFFLINE,
            )
        }

        override fun enqueue(
            sourceId: Long,
            entryKeys: List<String>,
            replaceExisting: Boolean,
            maxQueueSize: Int,
            nowMs: Long,
        ): EnqueueResult {
            var active = activeCount()
            var enqueued = 0
            var skipped = 0
            var deferred = 0
            for (key in entryKeys.distinct()) {
                val existing = items.values.firstOrNull { it.sourceId == sourceId && it.entryKey == key }
                if (existing != null && existing.status in setOf(SerialQueueStatus.QUEUED, SerialQueueStatus.RUNNING, SerialQueueStatus.WAITING_RETRY)) {
                    skipped++
                    continue
                }
                if (active >= maxQueueSize) {
                    deferred++
                    continue
                }
                val id = existing?.id ?: idGen.getAndIncrement()
                items[id] = SerialQueueItem(
                    id = id,
                    sourceId = sourceId,
                    entryKey = key,
                    title = key,
                    status = SerialQueueStatus.QUEUED,
                    replaceExisting = replaceExisting,
                    attemptCount = 0,
                    nextAttemptAt = nowMs,
                    retryAfterMs = null,
                    lastError = null,
                )
                active++
                enqueued++
            }
            return EnqueueResult(enqueued, skipped, deferred)
        }

        override fun nextRunnableItem(nowMs: Long): SerialQueueItem? = items.values
            .filter { it.status in setOf(SerialQueueStatus.QUEUED, SerialQueueStatus.WAITING_RETRY) }
            .filter { it.nextAttemptAt <= nowMs && (sourceBackoff[it.sourceId] ?: 0L) <= nowMs }
            .minByOrNull { it.id }

        override fun earliestPendingWakeupMs(): Long? = items.values
            .filter { it.status in setOf(SerialQueueStatus.QUEUED, SerialQueueStatus.WAITING_RETRY) }
            .minOfOrNull { maxOf(it.nextAttemptAt, sourceBackoff[it.sourceId] ?: 0L) }

        override fun sourceNextAllowedAt(sourceId: Long): Long = sourceBackoff[sourceId] ?: 0L

        override fun updateSourceNextAllowedAt(sourceId: Long, nextAllowedAtMs: Long) {
            sourceBackoff[sourceId] = nextAllowedAtMs
        }

        override fun markRunning(itemId: Long, nowMs: Long): Boolean {
            val item = items[itemId] ?: return false
            if (item.status !in setOf(SerialQueueStatus.QUEUED, SerialQueueStatus.WAITING_RETRY)) return false
            items[itemId] = item.copy(status = SerialQueueStatus.RUNNING)
            return true
        }

        override fun markCompleted(itemId: Long, nowMs: Long) {
            items[itemId]?.let { items[itemId] = it.copy(status = SerialQueueStatus.COMPLETED, lastError = null, retryAfterMs = null) }
        }

        override fun markWaitingRetry(itemId: Long, nextAttemptAt: Long, retryAfterMs: Long?, error: String, nowMs: Long) {
            items[itemId]?.let {
                items[itemId] = it.copy(
                    status = SerialQueueStatus.WAITING_RETRY,
                    attemptCount = it.attemptCount + 1,
                    nextAttemptAt = nextAttemptAt,
                    retryAfterMs = retryAfterMs,
                    lastError = error,
                )
            }
        }

        override fun markPausedOffline(itemId: Long, error: String, nowMs: Long) {
            items[itemId]?.let { items[itemId] = it.copy(status = SerialQueueStatus.PAUSED_OFFLINE, lastError = error) }
        }

        override fun markFailed(itemId: Long, error: String, nowMs: Long) {
            items[itemId]?.let { items[itemId] = it.copy(status = SerialQueueStatus.FAILED, lastError = error) }
        }

        override fun cancelItem(itemId: Long, nowMs: Long): Boolean {
            val item = items[itemId] ?: return false
            if (item.status in setOf(SerialQueueStatus.COMPLETED, SerialQueueStatus.CANCELLED)) return false
            items[itemId] = item.copy(status = SerialQueueStatus.CANCELLED)
            return true
        }

        override fun cancelSource(sourceId: Long, nowMs: Long): Int {
            var c = 0
            for ((id, item) in items.entries.toList()) {
                if (item.sourceId == sourceId && item.status !in setOf(SerialQueueStatus.COMPLETED, SerialQueueStatus.CANCELLED)) {
                    items[id] = item.copy(status = SerialQueueStatus.CANCELLED)
                    c++
                }
            }
            return c
        }

        override fun cancelAll(nowMs: Long): Int {
            var c = 0
            for ((id, item) in items.entries.toList()) {
                if (item.status !in setOf(SerialQueueStatus.COMPLETED, SerialQueueStatus.CANCELLED)) {
                    items[id] = item.copy(status = SerialQueueStatus.CANCELLED)
                    c++
                }
            }
            return c
        }

        override fun listItems(sourceId: Long?): List<SerialQueueItem> =
            items.values.filter { sourceId == null || it.sourceId == sourceId }.sortedBy { it.id }
    }

    @Test
    fun syntheticThousandChapterHttpFeedHandlesDuplicatesOutOfOrderRenameDeletionRevisionAndDiff() {
        val version = AtomicInteger(1)

        fun buildFeedJson(v: Int): String {
            // Create 1,000 chapters in intentionally out-of-order sequence + 5 duplicate URLs.
            val nums = (1..1000).toMutableList()
            // Shuffle deterministically by reversing blocks of 17 so listing is out-of-order.
            val outOfOrder = nums.chunked(17).flatMap { it.reversed() }.toMutableList()
            // Inject 5 duplicate URLs for chapters 1..5.
            val items = ArrayList<String>(1010)
            fun itemJson(n: Int, duplicateSuffix: Boolean = false): String {
                val title = when {
                    v >= 2 && n == 10 -> "Chapter 10: The Renamed Horizon"
                    v >= 2 && n == 30 -> "Chapter 30: Revised Edition"
                    else -> "Chapter $n: Chronicle Part $n"
                }
                val text = when {
                    v >= 2 && n == 30 -> "Opening paragraph of chapter 30.\nBrand new revised epilogue paragraph.\nFinal sentence."
                    else -> "Opening paragraph of chapter $n.\nOriginal body text for chapter $n.\nFinal sentence."
                }
                val updated = if (v >= 2 && n == 30) "2026-12-02T12:00:00Z" else "2026-12-01T00:00:00Z"
                val id = if (duplicateSuffix) "dup-$n" else "ch-$n"
                return """{"id":"$id","url":"/chapters/$n","title":"$title","summary":"Summary $n","content_text":"${text.replace("\n", "\\n")}","date_modified":"$updated"}"""
            }
            for (n in outOfOrder) {
                if (v >= 2 && n == 20) continue // Chapter 20 deleted in v2
                items += itemJson(n)
            }
            for (dup in 1..5) {
                items += itemJson(dup, duplicateSuffix = true)
            }
            if (v >= 2) {
                items += itemJson(1001)
            }
            return """{"version":"https://jsonfeed.org/version/1.1","title":"Thousand-Chapter Serial","items":[${items.joinToString(",")}]}"""
        }

        LocalHttpServer { path, headers ->
            if (path == "/feed.json") {
                val v = version.get()
                val etag = "\"v$v\""
                if (headers["if-none-match"] == etag) {
                    LocalHttpServer.HttpReply(304, "Not Modified", "application/feed+json", byteArrayOf(), mapOf("ETag" to etag))
                } else {
                    LocalHttpServer.HttpReply(
                        200, "OK", "application/feed+json",
                        buildFeedJson(v).toByteArray(Charsets.UTF_8),
                        mapOf("ETag" to etag),
                    )
                }
            } else {
                LocalHttpServer.HttpReply(404, "Not Found", "text/plain", "not found".toByteArray())
            }
        }.use { server ->
            val feedUri = URI("http://127.0.0.1:${server.port}/feed.json")
            val page1 = WebFeeds.fetch(feedUri, OpdsRequest(), allowLoopbackHttp = true)
            assertNotNull(page1)
            assertEquals(1000, page1!!.entries.size)
            assertEquals(5, page1.duplicateCount)
            assertEquals("\"v1\"", page1.etag)

            // Conditional refresh returns null on 304 Not Modified.
            val unchanged = WebFeeds.fetch(feedUri, OpdsRequest(), etag = page1.etag, allowLoopbackHttp = true)
            assertNull(unchanged)

            // Initial reconciliation orders out-of-order chapters canonically 1..1000.
            val r1 = SerialReconciler.reconcile(emptyList(), page1.entries, nowMs = 1_000L, upstreamDuplicates = page1.duplicateCount)
            assertEquals(1000, r1.chapters.size)
            assertEquals(5, r1.summary.duplicateUrlsCollapsed)
            assertEquals("Chapter 1: Chronicle Part 1", r1.chapters.first().title)
            assertEquals("Chapter 1000: Chronicle Part 1000", r1.chapters.last().title)

            // Simulate user having downloaded Chapters 10, 20, and 30 offline.
            val savedState = r1.chapters.map { ch ->
                if (ch.chapterOrder in setOf(9, 19, 29)) {
                    ch.copy(
                        saved = true,
                        seen = true,
                        status = SerialChapterStatus.SAVED,
                        savedBookId = "book-${ch.chapterOrder + 1}",
                        savedEditionDigest = ch.remoteEditionDigest,
                        savedTitle = ch.title,
                        savedTextSnapshot = ch.body,
                    )
                } else ch
            }

            // Refresh v2: Chapter 10 renamed, Chapter 20 deleted, Chapter 30 revised, Chapter 1001 added.
            version.set(2)
            val page2 = WebFeeds.fetch(feedUri, OpdsRequest(), etag = page1.etag, allowLoopbackHttp = true)!!
            val r2 = SerialReconciler.reconcile(savedState, page2.entries, nowMs = 2_000L, upstreamDuplicates = page2.duplicateCount)

            val ch10 = r2.chapters.first { it.savedBookId == "book-10" }
            assertEquals(SerialChapterStatus.RENAMED, ch10.status)
            assertEquals("Chapter 10: Chronicle Part 10", ch10.previousTitle)
            assertEquals("Chapter 10: The Renamed Horizon", ch10.title)
            assertTrue(ch10.saved)

            val ch20 = r2.chapters.first { it.savedBookId == "book-20" }
            assertEquals(SerialChapterStatus.REMOVED, ch20.status)
            assertTrue(ch20.removedFromFeed)
            assertTrue(ch20.saved) // Offline download preserved!

            val ch30 = r2.chapters.first { it.savedBookId == "book-30" }
            assertEquals(SerialChapterStatus.REVISED, ch30.status)
            assertTrue(ch30.saved)
            assertEquals(savedState[29].savedEditionDigest, ch30.savedEditionDigest) // Untouched until user replaces!

            // Revision diff surfaces exact title & text changes before replacement.
            val diff = ChapterRevisionDiffer.diff(
                oldTitle = ch30.savedTitle!!,
                newTitle = ch30.title,
                oldText = ch30.savedTextSnapshot!!,
                newText = ch30.body!!,
                oldDigest = ch30.savedEditionDigest,
                newDigest = ch30.remoteEditionDigest,
            )
            assertTrue(diff.hasChanges)
            assertTrue(diff.titleChanged)
            assertTrue(diff.addedLines.any { it.contains("Brand new revised epilogue") })
            assertTrue(diff.removedLines.any { it.contains("Original body text for chapter 30") })
            assertEquals(2, diff.unchangedCount)

            // Planned acquisition skips already-saved, holds back revised/renamed for diff review, skips removed, and bounds queue.
            val plan = SerialAcquisitionPlanner.buildPlan(r2.chapters, maxQueueSize = 200)
            assertEquals(200, plan.toQueue.size)
            assertEquals(798, plan.boundedDeferredCount) // 1001 - 3 saved(10,20,30) = 998 eligible; 998 - 200 = 798 deferred
            assertEquals(2, plan.revisionsNeedingReview.size) // ch10 (renamed) and ch30 (revised)
            assertEquals(1, plan.removedSkipped.size) // ch20 (removed)
        }
    }

    @Test
    fun offlineQueueEnforcesBoundsPacingRetryAfterCancellationAndRestartRecovery() {
        val ch2Attempts = AtomicInteger(0)
        LocalHttpServer { path, _ ->
            when (path) {
                "/ch1" -> LocalHttpServer.HttpReply(
                    200, "OK", "text/html",
                    "<html><body><h1>Chapter 1</h1><p>Enough text for article extraction in chapter one of the serial story.</p></body></html>".toByteArray(),
                )
                "/ch2" -> {
                    if (ch2Attempts.incrementAndGet() == 1) {
                        LocalHttpServer.HttpReply(
                            429, "Too Many Requests", "text/plain",
                            "rate limited".toByteArray(),
                            mapOf("Retry-After" to "1"),
                        )
                    } else {
                        LocalHttpServer.HttpReply(
                            200, "OK", "text/html",
                            "<html><body><h1>Chapter 2</h1><p>Enough text for article extraction in chapter two after retry-after delay.</p></body></html>".toByteArray(),
                        )
                    }
                }
                "/ch3" -> LocalHttpServer.HttpReply(
                    200, "OK", "text/html",
                    "<html><body><h1>Chapter 3</h1><p>Enough text for article extraction in chapter three after restart recovery.</p></body></html>".toByteArray(),
                )
                else -> LocalHttpServer.HttpReply(404, "Not Found", "text/plain", "missing".toByteArray())
            }
        }.use { server ->
            // 1. Bounded queue enforcement.
            val backend = InMemoryQueueBackend()
            val bounded = backend.enqueue(
                sourceId = 1L,
                entryKeys = (1..250).map { "k$it" },
                replaceExisting = false,
                maxQueueSize = 50,
                nowMs = 1_000L,
            )
            assertEquals(50, bounded.enqueuedCount)
            assertEquals(200, bounded.boundedDeferredCount)
            backend.cancelAll(1_000L)

            // 2. Per-source pacing + HTTP 429 Retry-After delay recovery.
            val nowMs = AtomicLong(10_000L)
            val recordedSleeps = ArrayList<Long>()
            val savedTitles = ArrayList<String>()

            backend.enqueue(1L, listOf("ch1", "ch2", "ch3"), replaceExisting = false, maxQueueSize = 50, nowMs = nowMs.get())
            // Cancel ch3 first to verify cancellation works independently.
            val ch3Item = backend.listItems(1L).first { it.entryKey == "ch3" }
            assertTrue(backend.cancelItem(ch3Item.id, nowMs.get()))

            val engine = SerialQueueEngine(
                backend = backend,
                fetchAndSave = { item, req ->
                    val uri = URI("http://127.0.0.1:${server.port}/${item.entryKey}")
                    val article = WebArticles.fetch(uri, req, allowLoopbackHttp = true)
                    savedTitles += article.title
                },
                minSourcePacingMs = 250L,
                clockMs = { nowMs.get() },
                sleeper = { delay ->
                    recordedSleeps += delay
                    nowMs.addAndGet(delay)
                },
            )
            val report = engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 5_000L)
            assertEquals(2, report.completed)
            assertEquals(1, report.waitingRetry) // ch2 hit 429 once, then succeeded after Retry-After: 1 (1000ms)
            assertEquals(0, report.failed)
            assertEquals(listOf("Chapter 1", "Chapter 2"), savedTitles)
            assertTrue("Expected pacing sleep of 250ms, got $recordedSleeps", recordedSleeps.contains(250L))
            assertTrue("Expected Retry-After sleep of 1000ms, got $recordedSleeps", recordedSleeps.contains(1_000L))
            assertEquals(SerialQueueStatus.CANCELLED, backend.listItems(1L).first { it.entryKey == "ch3" }.status)

            // 3. App restart recovery: simulate crash leaving ch3 in RUNNING state, then recover with a brand-new engine.
            backend.enqueue(1L, listOf("ch3"), replaceExisting = false, maxQueueSize = 50, nowMs = nowMs.get())
            val reQueuedCh3 = backend.listItems(1L).first { it.entryKey == "ch3" }
            backend.forceStatusForCrashSimulation(reQueuedCh3.id, SerialQueueStatus.RUNNING)

            val restartedEngine = SerialQueueEngine(
                backend = backend,
                fetchAndSave = { item, req ->
                    val uri = URI("http://127.0.0.1:${server.port}/${item.entryKey}")
                    val article = WebArticles.fetch(uri, req, allowLoopbackHttp = true)
                    savedTitles += article.title
                },
                minSourcePacingMs = 0L,
                clockMs = { nowMs.get() },
                sleeper = { delay -> nowMs.addAndGet(delay) },
            )
            val recoveryReport = restartedEngine.drain(waitForRetryDelays = true)
            assertEquals(1, recoveryReport.completed)
            assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3"), savedTitles)
            assertEquals(SerialQueueStatus.COMPLETED, backend.listItems(1L).first { it.entryKey == "ch3" }.status)
        }
    }

    @Test
    fun retryAfterParserAndLoopbackGuardEnforceSafety() {
        assertEquals(5_000L, parseRetryAfterMillis("5", nowMillis = 0L))
        assertEquals(0L, parseRetryAfterMillis("0", nowMillis = 0L))
        assertEquals(3_600_000L, parseRetryAfterMillis("99999", nowMillis = 0L))
        val target = java.time.ZonedDateTime.of(2026, 12, 2, 12, 0, 10, 0, java.time.ZoneOffset.UTC)
        val now = target.minusSeconds(7).toInstant().toEpochMilli()
        val httpDate = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(target)
        assertEquals(7_000L, parseRetryAfterMillis(httpDate, nowMillis = now))
        assertNull(parseRetryAfterMillis("not-a-date", nowMillis = now))

        // Loopback HTTP only permitted when allowLoopbackHttp=true and host is loopback.
        assertThrows(WebImportException::class.java) {
            webImportUrl("http://127.0.0.1:8080/feed.json", allowLoopbackHttp = false)
        }
        assertThrows(WebImportException::class.java) {
            webImportUrl("http://example.com/feed.json", allowLoopbackHttp = true)
        }
        assertEquals(
            URI("http://127.0.0.1:8080/feed.json"),
            webImportUrl("http://127.0.0.1:8080/feed.json", allowLoopbackHttp = true),
        )
        assertFalse(SerialReconciler.extractChapterNumber("Standalone Preface") != null)
        assertEquals(42, SerialReconciler.extractChapterNumber("Chapter 042: Dawn"))
    }
}
