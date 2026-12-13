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
            assertEquals(0, report.waitingRetry) // ch2 succeeded after retry; no item remains waiting (#647)
            assertEquals(1, report.retryEvents) // ch2 hit 429 once, then succeeded after Retry-After: 1 (1000ms)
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

    @Test
    fun r645GuidPriorityWhenFeedReusesLatestUrlPreservesSavedChapterInBothOrders() {
        fun entry(url: String, guid: String, title: String, body: String): FeedEntry {
            val uri = URI(url)
            val key = java.security.MessageDigest.getInstance("SHA-256")
                .digest("url:${uri.normalize().toASCIIString()}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return FeedEntry(
                key = key,
                url = uri,
                title = title,
                summary = title,
                body = body,
                html = true,
                language = "en",
                externalId = guid,
            )
        }

        val ch1Initial = entry("https://example.org/latest", "1", "Chapter 1", "<p>Body 1</p>")
        val first = SerialReconciler.reconcile(emptyList(), listOf(ch1Initial), nowMs = 1_000L)
        assertEquals(1, first.chapters.size)
        val savedCh1 = first.chapters.single().copy(
            saved = true,
            seen = true,
            savedBookId = "book-A",
            savedEditionDigest = ch1Initial.editionDigest,
            savedTitle = "Chapter 1",
            savedTextSnapshot = "Body 1",
            status = SerialChapterStatus.SAVED,
        )

        val ch1Moved = entry("https://example.org/chapter1", "1", "Chapter 1", "<p>Body 1</p>")
        val ch2Latest = entry("https://example.org/latest", "2", "Chapter 2", "<p>Body 2</p>")

        // Test both feed orderings: [Ch1, Ch2] and [Ch2, Ch1].
        val orderA = SerialReconciler.reconcile(listOf(savedCh1), listOf(ch1Moved, ch2Latest), nowMs = 2_000L)
        val orderB = SerialReconciler.reconcile(listOf(savedCh1), listOf(ch2Latest, ch1Moved), nowMs = 2_000L)

        for (res in listOf(orderA, orderB)) {
            assertEquals(2, res.chapters.size)
            assertEquals(1, res.summary.newCount)
            assertEquals(0, res.summary.revisedCount)
            assertEquals(1, res.summary.preservedDownloadsCount)

            val r1 = res.chapters.single { it.externalId == "1" }
            val r2 = res.chapters.single { it.externalId == "2" }
            assertEquals(savedCh1.entryKey, r1.entryKey)
            assertEquals("book-A", r1.savedBookId)
            assertTrue(r1.saved)
            assertEquals(SerialChapterStatus.SAVED, r1.status)
            assertEquals(URI("https://example.org/chapter1"), r1.canonicalUrl)

            assertTrue(r2.entryKey != r1.entryKey)
            assertNull(r2.savedBookId)
            assertFalse(r2.saved)
            assertEquals(SerialChapterStatus.NEW, r2.status)
            assertEquals(URI("https://example.org/latest"), r2.canonicalUrl)

            val plan = SerialAcquisitionPlanner.buildPlan(res.chapters)
            assertEquals(listOf(r2.entryKey), plan.toQueue.map { it.entryKey })
            assertEquals(listOf(r1.entryKey), plan.alreadySavedSkipped.map { it.entryKey })
        }

        // Keys must be deterministic across orders and across a second identical refresh.
        val key2OrderA = orderA.chapters.single { it.externalId == "2" }.entryKey
        val key2OrderB = orderB.chapters.single { it.externalId == "2" }.entryKey
        assertEquals(key2OrderA, key2OrderB)

        val secondRefresh = SerialReconciler.reconcile(orderA.chapters, listOf(ch2Latest, ch1Moved), nowMs = 3_000L)
        assertEquals(2, secondRefresh.chapters.size)
        assertEquals(0, secondRefresh.summary.newCount)
        assertEquals(savedCh1.entryKey, secondRefresh.chapters.single { it.externalId == "1" }.entryKey)
        assertEquals(key2OrderA, secondRefresh.chapters.single { it.externalId == "2" }.entryKey)
        assertEquals("book-A", secondRefresh.chapters.single { it.externalId == "1" }.savedBookId)
        assertNull(secondRefresh.chapters.single { it.externalId == "2" }.savedBookId)
    }

    @Test
    fun r645PlainUrlMoveDuplicateGuidsAndDuplicateLinksHandledWithoutMerging() {
        fun entry(url: String, guid: String?, title: String, body: String): FeedEntry {
            val uri = URI(url)
            val key = java.security.MessageDigest.getInstance("SHA-256")
                .digest("url:${uri.normalize().toASCIIString()}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return FeedEntry(key, uri, title, title, body, true, "en", externalId = guid)
        }

        // 1. Plain URL move retains saved binding and key.
        val init = entry("https://example.org/old", "g-1", "Chapter 1", "<p>Text</p>")
        val saved = SerialReconciler.reconcile(emptyList(), listOf(init), 1_000L).chapters.single().copy(
            saved = true, seen = true, savedBookId = "book-1", savedEditionDigest = init.editionDigest,
            savedTitle = "Chapter 1", status = SerialChapterStatus.SAVED,
        )
        val moved = SerialReconciler.reconcile(
            listOf(saved),
            listOf(entry("https://example.org/new", "g-1", "Chapter 1", "<p>Text</p>")),
            2_000L,
        )
        assertEquals(1, moved.chapters.size)
        assertEquals(saved.entryKey, moved.chapters.single().entryKey)
        assertEquals("book-1", moved.chapters.single().savedBookId)
        assertEquals(URI("https://example.org/new"), moved.chapters.single().canonicalUrl)

        // 2. Duplicate GUIDs across distinct URLs never merge.
        val dupA = entry("https://example.org/ch1", "dup-guid", "Chapter 1", "<p>One</p>")
        val dupB = entry("https://example.org/ch2", "dup-guid", "Chapter 2", "<p>Two</p>")
        val dupRes1 = SerialReconciler.reconcile(emptyList(), listOf(dupA, dupB), 1_000L)
        assertEquals(2, dupRes1.chapters.size)
        val dupRes2 = SerialReconciler.reconcile(dupRes1.chapters, listOf(dupB, dupA), 2_000L)
        assertEquals(2, dupRes2.chapters.size)
        assertEquals(dupRes1.chapters.map { it.entryKey }.toSet(), dupRes2.chapters.map { it.entryKey }.toSet())

        // 3. Genuinely duplicate links collapse into one entry.
        val sameLink1 = entry("https://example.org/same", "g-a", "Chapter 1", "<p>Same</p>")
        val sameLink2 = entry("https://example.org/same", "g-b", "Chapter 1", "<p>Same</p>")
        val collapsed = SerialReconciler.reconcile(emptyList(), listOf(sameLink1, sameLink2), 1_000L)
        assertEquals(1, collapsed.chapters.size)
        assertEquals(1, collapsed.summary.duplicateUrlsCollapsed)

        // 4. Rolling window: Ch1 (GUID 1, /latest) evicted while Ch2 (GUID 2, /latest) arrives.
        val rolling1 = entry("https://example.org/latest", "g-1", "Chapter 1", "<p>One</p>")
        val savedRolling1 = SerialReconciler.reconcile(emptyList(), listOf(rolling1), 1_000L).chapters.single().copy(
            saved = true, seen = true, savedBookId = "book-R1", savedEditionDigest = rolling1.editionDigest,
            savedTitle = "Chapter 1", status = SerialChapterStatus.SAVED,
        )
        val rolling2 = entry("https://example.org/latest", "g-2", "Chapter 2", "<p>Two</p>")
        val rollingRes = SerialReconciler.reconcile(listOf(savedRolling1), listOf(rolling2), 2_000L)
        assertEquals(2, rollingRes.chapters.size)
        val oldRow = rollingRes.chapters.single { it.externalId == "g-1" }
        val newRow = rollingRes.chapters.single { it.externalId == "g-2" }
        assertEquals("book-R1", oldRow.savedBookId)
        assertEquals(SerialChapterStatus.REMOVED, oldRow.status)
        assertNull(newRow.savedBookId)
        assertEquals(SerialChapterStatus.NEW, newRow.status)
        assertTrue(newRow.entryKey != oldRow.entryKey)
    }

    @Test
    fun r639InlineToLinkOnlyTransitionDropsStaleBodyFetchesLinkedPageAndPreservesSavedOnCancel() {
        val pageFetches = AtomicInteger(0)
        val online = AtomicBoolean(true)
        LocalHttpServer { path, _ ->
            when {
                path == "/ch1" && !online.get() -> LocalHttpServer.HttpReply(
                    503, "Service Unavailable", "text/plain", ByteArray(0),
                )
                path == "/ch1" -> {
                    pageFetches.incrementAndGet()
                    val html = "<html><head><title>Chapter 1</title></head><body><article><p>Paragraph B from linked page. The lantern flared over the harbor wall as the updated chapter continued past the old inline summary.</p></article></body></html>"
                    LocalHttpServer.HttpReply(200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }
                else -> LocalHttpServer.HttpReply(404, "Not Found", "text/plain", ByteArray(0))
            }
        }.use { server ->
            val linkUri = URI("http://127.0.0.1:${server.port}/ch1")
            val key = java.security.MessageDigest.getInstance("SHA-256")
                .digest("url:${linkUri.normalize().toASCIIString()}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }

            // 1. Initial inline entry A saved offline.
            val inlineA = FeedEntry(
                key = key,
                url = linkUri,
                title = "Chapter 1",
                summary = "Summary A",
                body = "<p>Paragraph A inline.</p>",
                html = true,
                language = "en",
                externalId = "guid-ch1",
                updatedAt = 1_000L,
            )
            val initRec = SerialReconciler.reconcile(emptyList(), listOf(inlineA), nowMs = 1_000L).chapters.single()
            val savedA = initRec.copy(
                saved = true,
                seen = true,
                savedBookId = "book-A",
                savedEditionDigest = inlineA.editionDigest,
                savedTitle = "Chapter 1",
                savedTextSnapshot = "Paragraph A inline.",
                status = SerialChapterStatus.SAVED,
            )

            // 2. Publisher drops inline body and updates summary/updatedAt (link-only update B).
            val linkOnlyB = FeedEntry(
                key = key,
                url = linkUri,
                title = "Chapter 1",
                summary = "Updated summary B",
                body = null,
                html = true,
                language = "en",
                externalId = "guid-ch1",
                updatedAt = 2_000L,
            )
            val rev1 = SerialReconciler.reconcile(listOf(savedA), listOf(linkOnlyB), nowMs = 2_000L).chapters.single()
            assertNull("Stale inline body must be cleared when linked update drops body", rev1.body)
            assertEquals(SerialChapterStatus.REVISED, rev1.status)
            assertEquals("Paragraph A inline.", rev1.savedTextSnapshot)
            assertEquals(inlineA.editionDigest, rev1.savedEditionDigest)
            assertEquals(linkOnlyB.editionDigest, rev1.remoteEditionDigest)
            assertTrue(rev1.remoteEditionDigest != rev1.savedEditionDigest)

            // 3. Offline failure / Cancel preserves A and keeps REVISED pending on next refresh.
            online.set(false)
            assertThrows(WebImportException::class.java) {
                WebArticles.fetch(rev1.canonicalUrl!!, OpdsRequest(), allowLoopbackHttp = true)
            }
            val revAfterOffline = SerialReconciler.reconcile(listOf(rev1), listOf(linkOnlyB), nowMs = 3_000L).chapters.single()
            assertEquals(SerialChapterStatus.REVISED, revAfterOffline.status)
            assertEquals("Paragraph A inline.", revAfterOffline.savedTextSnapshot)
            assertEquals(inlineA.editionDigest, revAfterOffline.savedEditionDigest)

            // 4. Online retry fetches actual linked page B and diff shows Paragraph B.
            online.set(true)
            val fetchedB = WebArticles.fetch(revAfterOffline.canonicalUrl!!, OpdsRequest(), allowLoopbackHttp = true)
            assertEquals(1, pageFetches.get())
            val snapshotB = ChapterRevisionDiffer.snapshotFromArticle(fetchedB)
            assertTrue(snapshotB.contains("Paragraph B from linked page."))
            val diff = ChapterRevisionDiffer.diff(
                oldTitle = revAfterOffline.savedTitle!!,
                newTitle = fetchedB.title,
                oldText = revAfterOffline.savedTextSnapshot!!,
                newText = snapshotB,
                oldDigest = revAfterOffline.savedEditionDigest,
                newDigest = revAfterOffline.remoteEditionDigest,
            )
            assertTrue(diff.hasChanges)
            assertTrue(diff.addedLines.any { it.contains("Paragraph B") })
            assertTrue(diff.removedLines.any { it.contains("Paragraph A") })

            // Confirming replacement stores B and the new digest; subsequent identical refresh stays SAVED.
            val confirmedB = revAfterOffline.copy(
                savedEditionDigest = revAfterOffline.remoteEditionDigest,
                savedTextSnapshot = snapshotB,
                status = SerialChapterStatus.SAVED,
            )
            val afterConfirm = SerialReconciler.reconcile(listOf(confirmedB), listOf(linkOnlyB), nowMs = 4_000L).chapters.single()
            assertEquals(SerialChapterStatus.SAVED, afterConfirm.status)

            // 5. Unsaved entry in the same transition estimates 1 HTTP fetch; inline->inline estimates 0.
            val unsavedAfterLinkOnly = SerialReconciler.reconcile(listOf(initRec), listOf(linkOnlyB), nowMs = 2_000L).chapters.single()
            assertNull(unsavedAfterLinkOnly.body)
            val planLinkOnly = SerialAcquisitionPlanner.buildPlan(listOf(unsavedAfterLinkOnly))
            assertEquals(1, planLinkOnly.estimatedHttpRequests)

            val inlineB = inlineA.copy(
                body = "<p>Paragraph B inline.</p>",
                updatedAt = 2_500L,
                editionDigest = computeEditionDigest("Chapter 1", "Summary A", "<p>Paragraph B inline.</p>", 2_500L),
            )
            val unsavedInlineUpdate = SerialReconciler.reconcile(listOf(initRec), listOf(inlineB), nowMs = 2_500L).chapters.single()
            assertEquals("<p>Paragraph B inline.</p>", unsavedInlineUpdate.body)
            val planInline = SerialAcquisitionPlanner.buildPlan(listOf(unsavedInlineUpdate))
            assertEquals(0, planInline.estimatedHttpRequests)
        }
    }

    @Test
    fun r638OwnershipSeparatesDeduplicationFromInPlaceReplacePermission() {
        // 1. Entry A imported Book X first (owned=true), Entry B deduplicated onto Book X (owned=false).
        val bindingA = SerialBookBinding(sourceId = 1L, entryKey = "kA", savedBookId = "book-X", savedBookOwned = true)
        val bindingB = SerialBookBinding(sourceId = 1L, entryKey = "kB", savedBookId = "book-X", savedBookOwned = false)
        val sharedSameSource = listOf(bindingA, bindingB)

        // Neither A nor B may mutate Book X in place while shared.
        assertFalse(SerialChapterOwnership.canReplaceInPlace(1L, "kB", "book-X", sharedSameSource))
        assertFalse(SerialChapterOwnership.canReplaceInPlace(1L, "kA", "book-X", sharedSameSource))

        // 2. Cross-source sharing (Source 1 Entry A and Source 2 Entry B pointing at Book X).
        val bindingCrossB = SerialBookBinding(sourceId = 2L, entryKey = "kB", savedBookId = "book-X", savedBookOwned = false)
        val sharedCrossSource = listOf(bindingA, bindingCrossB)
        assertFalse(SerialChapterOwnership.canReplaceInPlace(2L, "kB", "book-X", sharedCrossSource))
        assertFalse(SerialChapterOwnership.canReplaceInPlace(1L, "kA", "book-X", sharedCrossSource))

        // 3. Feed entry deduplicated onto an independently imported URL article (only 1 feed row, but savedBookOwned=false).
        val bindingOverManualImport = SerialBookBinding(sourceId = 1L, entryKey = "kManual", savedBookId = "book-manual", savedBookOwned = false)
        assertFalse(
            SerialChapterOwnership.canReplaceInPlace(
                sourceId = 1L,
                entryKey = "kManual",
                targetBookId = "book-manual",
                allBindingsForBook = listOf(bindingOverManualImport),
            ),
        )

        // 4. After B is isolated into a new Book Y (owned=true), A is now sole owner of Book X and B is sole owner of Book Y.
        val isolatedB = bindingB.copy(savedBookId = "book-Y", savedBookOwned = true)
        val postIsolation = listOf(bindingA, isolatedB)
        assertTrue(SerialChapterOwnership.canReplaceInPlace(1L, "kA", "book-X", postIsolation))
        assertTrue(SerialChapterOwnership.canReplaceInPlace(1L, "kB", "book-Y", postIsolation))

        // 5. Missing/blank target book ID or unbound entry cannot replace in place.
        assertFalse(SerialChapterOwnership.canReplaceInPlace(1L, "kA", null, postIsolation))
        assertFalse(SerialChapterOwnership.canReplaceInPlace(1L, "kA", "", postIsolation))
        assertFalse(SerialChapterOwnership.canReplaceInPlace(1L, "kOther", "book-X", postIsolation))
    }

    @Test
    fun r644DeletingBookClearsOrphanedSavedBindingsPreservesSeenAndRequeuesWithoutAutoDownload() {
        val e1 = FeedEntry(
            key = "k1",
            url = URI.create("https://example.com/ch1"),
            title = "Chapter 1",
            summary = "Summary 1",
            body = "<p>Body 1</p>",
            html = true,
            language = "en",
            externalId = "guid-1",
            publishedAt = 1_000L,
        )
        val e2 = FeedEntry(
            key = "k2",
            url = URI.create("https://example.com/ch2"),
            title = "Chapter 2",
            summary = "Summary 2",
            body = "<p>Body 2</p>",
            html = true,
            language = "en",
            externalId = "guid-2",
            publishedAt = 2_000L,
        )
        val e1Mirror = FeedEntry(
            key = "k1-mirror",
            url = URI.create("https://mirror.example.com/ch1"),
            title = "Chapter 1 (Mirror)",
            summary = "Summary 1",
            body = "<p>Body 1</p>",
            html = true,
            language = "en",
            externalId = "guid-1-mirror",
            publishedAt = 1_000L,
        )

        val initial = SerialReconciler.reconcile(emptyList(), listOf(e1, e2, e1Mirror), nowMs = 3_000L).chapters
        val savedChapters = initial.map { rec ->
            when (rec.entryKey) {
                "k1", "k1-mirror" -> rec.copy(
                    saved = true,
                    seen = true,
                    savedBookId = "book-1",
                    savedEditionDigest = rec.remoteEditionDigest,
                    savedTitle = rec.title,
                    savedTextSnapshot = "Body 1",
                    status = SerialChapterStatus.SAVED,
                )
                else -> rec.copy(
                    saved = true,
                    seen = true,
                    savedBookId = "book-2",
                    savedEditionDigest = rec.remoteEditionDigest,
                    savedTitle = rec.title,
                    savedTextSnapshot = "Body 2",
                    status = SerialChapterStatus.SAVED,
                )
            }
        }

        // 1. Delete book-1 while book-2 remains installed.
        val afterDelete = SerialReconciler.clearOrphanedBookBindings(savedChapters, installedBookIds = setOf("book-2"))
        val ch1 = afterDelete.first { it.entryKey == "k1" }
        val ch1Mirror = afterDelete.first { it.entryKey == "k1-mirror" }
        val ch2 = afterDelete.first { it.entryKey == "k2" }

        // Both feed entries referencing book-1 are cleared, preserving seen=true and source metadata.
        for (cleared in listOf(ch1, ch1Mirror)) {
            assertFalse(cleared.saved)
            assertNull(cleared.savedBookId)
            assertNull(cleared.savedEditionDigest)
            assertNull(cleared.savedTitle)
            assertNull(cleared.savedTextSnapshot)
            assertTrue(cleared.seen)
            assertEquals(SerialChapterStatus.SEEN, cleared.status)
        }
        // book-2 remains intact and SAVED.
        assertTrue(ch2.saved)
        assertEquals("book-2", ch2.savedBookId)
        assertEquals(SerialChapterStatus.SAVED, ch2.status)

        // 2. Unchanged feed refresh keeps deleted entries unsaved (no stale SAVED revival).
        val afterRefresh = SerialReconciler.reconcile(afterDelete, listOf(e1, e2, e1Mirror), nowMs = 4_000L).chapters
        assertFalse(afterRefresh.first { it.entryKey == "k1" }.saved)
        assertEquals(SerialChapterStatus.SEEN, afterRefresh.first { it.entryKey == "k1" }.status)
        assertTrue(afterRefresh.first { it.entryKey == "k2" }.saved)
        assertEquals(SerialChapterStatus.SAVED, afterRefresh.first { it.entryKey == "k2" }.status)

        // 3. Planner offers deleted chapters for explicit re-download while skipping book-2.
        val plan = SerialAcquisitionPlanner.buildPlan(afterRefresh)
        assertEquals(setOf("k1", "k1-mirror"), plan.toQueue.map { it.entryKey }.toSet())
        assertEquals(listOf("k2"), plan.alreadySavedSkipped.map { it.entryKey })

        // 4. Failed/cancelled delete (book-1 still installed) leaves all bindings untouched.
        val afterCancelledDelete = SerialReconciler.clearOrphanedBookBindings(
            savedChapters,
            installedBookIds = setOf("book-1", "book-2"),
        )
        assertTrue(afterCancelledDelete.all { it.saved && it.status == SerialChapterStatus.SAVED })
    }

    @Test
    fun r646TerminalRateLimitHonorsRetryAfterForNextChapterAndPreservesLaterDeadline() {
        // Verify both delta-seconds and HTTP-date Retry-After header formats.
        val baseNow = 1_700_000_000_000L // Tue, 14 Nov 2023 22:13:20 GMT
        assertEquals(60_000L, com.holos.reader.opds.parseRetryAfterMillis("60", baseNow))
        assertEquals(
            60_000L,
            com.holos.reader.opds.parseRetryAfterMillis("Tue, 14 Nov 2023 22:14:20 GMT", baseNow),
        )
        assertNull(com.holos.reader.opds.parseRetryAfterMillis(null, baseNow))

        for (status in listOf(429, 503)) {
            val backend = InMemoryQueueBackend()
            var fakeNow = 10_000L
            backend.enqueue(sourceId = 1L, entryKeys = listOf("ch-A", "ch-B"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            backend.enqueue(sourceId = 2L, entryKeys = listOf("other-1"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)

            val attemptsA = AtomicInteger(0)
            val ranBAt = AtomicLong(-1L)
            val ranOtherAt = AtomicLong(-1L)

            val handler: (SerialQueueItem, OpdsRequest) -> Unit = { item, _ ->
                when (item.entryKey) {
                    "ch-A" -> {
                        val n = attemptsA.incrementAndGet()
                        val retryMs = if (n < 5) 1_000L else 60_000L
                        throw WebImportException(WebProblem.HTTP, httpStatus = status, retryAfterMillis = retryMs)
                    }
                    "ch-B" -> ranBAt.set(fakeNow)
                    "other-1" -> ranOtherAt.set(fakeNow)
                }
            }

            val engine = SerialQueueEngine(
                backend = backend,
                fetchAndSave = handler,
                minSourcePacingMs = 1_000L,
                maxRetryAttempts = 5,
                clockMs = { fakeNow },
                sleeper = { ms -> fakeNow += ms },
            )
            val report1 = engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 15_000L)

            // A exhausted 5 attempts and failed; other source ran during source 1's delay; B is still blocked!
            assertEquals(5, attemptsA.get())
            assertEquals(1, report1.failed)
            assertEquals(1, report1.completed) // other-1
            assertEquals(-1L, ranBAt.get())
            assertTrue(ranOtherAt.get() >= 10_000L)
            val fifthAttemptTime = backend.sourceNextAllowedAt(1L) - 60_000L
            assertEquals(SerialQueueStatus.FAILED, backend.listItems(1L).first { it.entryKey == "ch-A" }.status)
            assertEquals(SerialQueueStatus.QUEUED, backend.listItems(1L).first { it.entryKey == "ch-B" }.status)

            // Simulated restart at +59,999 ms: B must STILL be blocked, and A must not get a 6th attempt.
            fakeNow = fifthAttemptTime + 59_999L
            val restartedBefore = SerialQueueEngine(
                backend = backend,
                fetchAndSave = handler,
                minSourcePacingMs = 1_000L,
                maxRetryAttempts = 5,
                clockMs = { fakeNow },
                sleeper = { ms -> fakeNow += ms },
            )
            val reportBefore = restartedBefore.drain(waitForRetryDelays = false)
            assertEquals(0, reportBefore.completed)
            assertEquals(-1L, ranBAt.get())
            assertEquals(5, attemptsA.get())

            // At +60,000 ms: B becomes eligible and completes; A still has only 5 attempts.
            fakeNow = fifthAttemptTime + 60_000L
            val restartedAfter = SerialQueueEngine(
                backend = backend,
                fetchAndSave = handler,
                minSourcePacingMs = 1_000L,
                maxRetryAttempts = 5,
                clockMs = { fakeNow },
                sleeper = { ms -> fakeNow += ms },
            )
            val reportAfter = restartedAfter.drain(waitForRetryDelays = false)
            assertEquals(1, reportAfter.completed)
            assertEquals(fifthAttemptTime + 60_000L, ranBAt.get())
            assertEquals(5, attemptsA.get())
        }

        // Preserve any later existing source deadline AND cover missing Retry-After fallback.
        val backendPreserve = InMemoryQueueBackend()
        var nowPreserve = 1_000L
        backendPreserve.updateSourceNextAllowedAt(1L, 200_000L)
        backendPreserve.enqueue(sourceId = 1L, entryKeys = listOf("ch-later"), replaceExisting = false, maxQueueSize = 200, nowMs = nowPreserve)
        // Advance clock to 200_000L so item can run, then pre-set an even later deadline 500_000L before error.
        nowPreserve = 200_000L
        val enginePreserve = SerialQueueEngine(
            backend = backendPreserve,
            fetchAndSave = { _, _ ->
                backendPreserve.updateSourceNextAllowedAt(1L, 500_000L)
                throw WebImportException(WebProblem.HTTP, httpStatus = 429, retryAfterMillis = null)
            },
            minSourcePacingMs = 1_000L,
            maxRetryAttempts = 1,
            clockMs = { nowPreserve },
            sleeper = { ms -> nowPreserve += ms },
        )
        enginePreserve.drain(waitForRetryDelays = false)
        assertEquals(500_000L, backendPreserve.sourceNextAllowedAt(1L))
    }

    @Test
    fun r647QueueSummaryCountsDistinctFinalWaitingItemsNotHistoricalRetryEvents() {
        // 1. Short retries (429 and 503) followed by success -> completed=1, waitingRetry=0, retryEvents>0.
        for (status in listOf(429, 503)) {
            val backend = InMemoryQueueBackend()
            var fakeNow = 1_000L
            backend.enqueue(1L, listOf("ch-1"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            val attempts = AtomicInteger(0)
            val engine = SerialQueueEngine(
                backend = backend,
                fetchAndSave = { _, _ ->
                    if (attempts.incrementAndGet() <= 2) {
                        throw WebImportException(WebProblem.HTTP, httpStatus = status, retryAfterMillis = 1_000L)
                    }
                },
                minSourcePacingMs = 500L,
                maxRetryAttempts = 5,
                clockMs = { fakeNow },
                sleeper = { ms -> fakeNow += ms },
            )
            val report = engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 15_000L)
            assertEquals(1, report.completed)
            assertEquals(0, report.waitingRetry)
            assertEquals(0, report.pausedOffline)
            assertEquals(0, report.failed)
            assertEquals(2, report.retryEvents)
            assertEquals(
                "Queue: saved 1, waiting retry 0, offline 0, failed 0.",
                SerialQueueSummaryFormatter.format(report, isUkrainian = false),
            )
            assertEquals(
                "Черга: збережено 1, очікують повтору 0, офлайн 0, помилок 0.",
                SerialQueueSummaryFormatter.format(report, isUkrainian = true),
            )
        }

        // 2. Exhaustion shows failed=1 and waitingRetry=0.
        run {
            val backend = InMemoryQueueBackend()
            var fakeNow = 1_000L
            backend.enqueue(1L, listOf("ch-fail"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            val engine = SerialQueueEngine(
                backend = backend,
                fetchAndSave = { _, _ ->
                    throw WebImportException(WebProblem.HTTP, httpStatus = 429, retryAfterMillis = 1_000L)
                },
                minSourcePacingMs = 500L,
                maxRetryAttempts = 3,
                clockMs = { fakeNow },
                sleeper = { ms -> fakeNow += ms },
            )
            val report = engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 15_000L)
            assertEquals(0, report.completed)
            assertEquals(0, report.waitingRetry)
            assertEquals(1, report.failed)
            assertEquals(2, report.retryEvents)
        }

        // 3. Mixed run: 1 succeeds after retry, 1 exceeds wait limit (still waiting), 1 exhausts (failed), 1 offline.
        run {
            val backend = InMemoryQueueBackend()
            var fakeNow = 1_000L
            backend.enqueue(1L, listOf("ok-after-retry"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            backend.enqueue(2L, listOf("long-wait"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            backend.enqueue(3L, listOf("exhausted"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            backend.enqueue(4L, listOf("offline-item"), replaceExisting = false, maxQueueSize = 200, nowMs = fakeNow)
            val okAttempts = AtomicInteger(0)
            val engine = SerialQueueEngine(
                backend = backend,
                fetchAndSave = { item, _ ->
                    when (item.entryKey) {
                        "ok-after-retry" -> if (okAttempts.incrementAndGet() == 1) {
                            throw WebImportException(WebProblem.HTTP, httpStatus = 429, retryAfterMillis = 1_000L)
                        }
                        "long-wait" -> throw WebImportException(WebProblem.HTTP, httpStatus = 429, retryAfterMillis = 60_000L)
                        "exhausted" -> throw WebImportException(WebProblem.HTTP, httpStatus = 503, retryAfterMillis = 500L)
                        "offline-item" -> throw WebImportException(WebProblem.OFFLINE)
                    }
                },
                minSourcePacingMs = 100L,
                maxRetryAttempts = 2,
                clockMs = { fakeNow },
                sleeper = { ms -> fakeNow += ms },
            )
            val report = engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 15_000L)
            assertEquals(1, report.completed)
            assertEquals(1, report.waitingRetry)
            assertEquals(1, report.pausedOffline)
            assertEquals(1, report.failed)
            assertEquals(
                "Queue: saved 1, waiting retry 1, offline 1, failed 1.",
                SerialQueueSummaryFormatter.format(report, isUkrainian = false),
            )
            assertEquals(
                "Черга: збережено 1, очікують повтору 1, офлайн 1, помилок 1.",
                SerialQueueSummaryFormatter.format(report, isUkrainian = true),
            )
        }
    }

    @Test
    fun r648PlannerExcludesActiveSourceChaptersAndAccountsForOfflineResumeWithoutConsumingSlots() {
        val chapters200 = SerialReconciler.reconcile(
            existing = emptyList(),
            incoming = (1..200).map { i ->
                FeedEntry(
                    key = "ch-$i",
                    url = URI.create("https://example.com/ch/$i"),
                    title = "Chapter $i",
                    summary = "",
                    body = null,
                    html = false,
                    language = "en",
                    externalId = "guid-$i",
                    publishedAt = i * 1_000L,
                    updatedAt = i * 1_000L,
                )
            },
            nowMs = 1_000L,
        ).chapters

        // 1. Chapters 1..100 active in this source -> plan offers exactly 101..200, 0 deferred.
        val active100 = (1..100).map { "ch-$it" }.toSet()
        val plan100 = SerialAcquisitionPlanner.buildPlan(
            chapters = chapters200,
            existingActiveQueueSize = 100,
            maxQueueSize = 200,
            activeSourceKeys = active100,
        )
        assertEquals((101..200).map { "ch-$it" }, plan100.toQueue.map { it.entryKey })
        assertEquals(0, plan100.boundedDeferredCount)
        assertEquals(100, plan100.alreadyActiveSkipped.size)
        assertTrue(plan100.toQueue.none { it.entryKey in active100 })

        // 2. With 199 active, only Chapter 200 is offered.
        val active199 = (1..199).map { "ch-$it" }.toSet()
        val plan199 = SerialAcquisitionPlanner.buildPlan(
            chapters = chapters200,
            existingActiveQueueSize = 199,
            maxQueueSize = 200,
            activeSourceKeys = active199,
        )
        assertEquals(listOf("ch-200"), plan199.toQueue.map { it.entryKey })
        assertEquals(0, plan199.boundedDeferredCount)

        // 3. With all 200 active, no duplicate work is proposed.
        val active200 = (1..200).map { "ch-$it" }.toSet()
        val plan200 = SerialAcquisitionPlanner.buildPlan(
            chapters = chapters200,
            existingActiveQueueSize = 200,
            maxQueueSize = 200,
            activeSourceKeys = active200,
        )
        assertTrue(plan200.toQueue.isEmpty())
        assertEquals(0, plan200.boundedDeferredCount)

        // 4. Other feed consumes 50 global slots (and may share keys like "ch-1"):
        // activeSourceKeys is scoped to this source only, so "ch-1" is NOT suppressed, and 150 slots remain.
        val planOtherFeed = SerialAcquisitionPlanner.buildPlan(
            chapters = chapters200,
            existingActiveQueueSize = 50,
            maxQueueSize = 200,
            activeSourceKeys = emptySet(),
        )
        assertEquals(150, planOtherFeed.toQueue.size)
        assertEquals("ch-1", planOtherFeed.toQueue.first().entryKey)
        assertEquals("ch-150", planOtherFeed.toQueue.last().entryKey)
        assertEquals(50, planOtherFeed.boundedDeferredCount)

        // 5. PAUSED_OFFLINE entries in this source can resume without consuming additional slots beyond existingActiveQueueSize.
        val paused10 = (1..10).map { "ch-$it" }.toSet()
        val planPaused = SerialAcquisitionPlanner.buildPlan(
            chapters = chapters200,
            existingActiveQueueSize = 200, // 190 active + 10 paused offline
            maxQueueSize = 200,
            activeSourceKeys = (11..200).map { "ch-$it" }.toSet(),
            pausedOfflineSourceKeys = paused10,
        )
        assertEquals((1..10).map { "ch-$it" }, planPaused.toQueue.map { it.entryKey })
        assertEquals(0, planPaused.boundedDeferredCount)
    }

    @Test
    fun r649RenamedChapterLabelReservesSavedClaimForActuallySavedEntries() {
        val initialEntry = FeedEntry(
            key = "k-link",
            url = URI.create("https://example.com/ch1"),
            title = "Chapter 1: Original",
            summary = "",
            body = null,
            html = false,
            language = "en",
            externalId = "guid-ch1",
            publishedAt = 1_000L,
            updatedAt = 1_000L,
        )
        val initialRec = SerialReconciler.reconcile(emptyList(), listOf(initialEntry), nowMs = 1_000L).chapters.single()

        // 1. Preview-only (seen=true, saved=false), then title-only rename on refresh.
        val previewed = initialRec.copy(seen = true, saved = false, status = SerialChapterStatus.SEEN)
        val renamedEntry = initialEntry.copy(title = "Chapter 1: Revised Title")
        val renamedUnsaved = SerialReconciler.reconcile(listOf(previewed), listOf(renamedEntry), nowMs = 2_000L).chapters.single()
        assertEquals(SerialChapterStatus.RENAMED, renamedUnsaved.status)
        assertTrue(renamedUnsaved.seen)
        assertFalse(renamedUnsaved.saved)

        val enUnsaved = SerialChapterLabels.statusLabel(
            status = renamedUnsaved.status,
            saved = renamedUnsaved.saved,
            seen = renamedUnsaved.seen,
            failed = renamedUnsaved.failed,
            isUkrainian = false,
        )
        val ukUnsaved = SerialChapterLabels.statusLabel(
            status = renamedUnsaved.status,
            saved = renamedUnsaved.saved,
            seen = renamedUnsaved.seen,
            failed = renamedUnsaved.failed,
            isUkrainian = true,
        )
        assertEquals("Renamed · seen", enUnsaved)
        assertEquals("Перейменовано · переглянуто", ukUnsaved)
        assertFalse(enUnsaved.contains("saved", ignoreCase = true))
        assertFalse(ukUnsaved.contains("збережено", ignoreCase = true))
        // Still eligible for offline download.
        assertEquals(listOf("k-link"), SerialAcquisitionPlanner.buildPlan(listOf(renamedUnsaved)).toQueue.map { it.entryKey })

        // 2. Genuinely saved chapter with title-only rename retains saved label & goes to revision review.
        val savedRec = initialRec.copy(
            seen = true,
            saved = true,
            savedBookId = "book-1",
            savedTitle = initialEntry.title,
            savedEditionDigest = initialRec.remoteEditionDigest,
            status = SerialChapterStatus.SAVED,
        )
        val renamedSaved = SerialReconciler.reconcile(listOf(savedRec), listOf(renamedEntry), nowMs = 2_000L).chapters.single()
        assertEquals(SerialChapterStatus.RENAMED, renamedSaved.status)
        assertTrue(renamedSaved.saved)

        assertEquals(
            "Renamed · saved",
            SerialChapterLabels.statusLabel(
                status = renamedSaved.status,
                saved = renamedSaved.saved,
                seen = renamedSaved.seen,
                failed = renamedSaved.failed,
                isUkrainian = false,
            ),
        )
        assertEquals(
            "Перейменовано · збережено",
            SerialChapterLabels.statusLabel(
                status = renamedSaved.status,
                saved = renamedSaved.saved,
                seen = renamedSaved.seen,
                failed = renamedSaved.failed,
                isUkrainian = true,
            ),
        )
        assertEquals(
            listOf("k-link"),
            SerialAcquisitionPlanner.buildPlan(listOf(renamedSaved)).revisionsNeedingReview.map { it.entryKey },
        )
    }

    @Test
    fun r640ChapterBrowserPagesBeyond200UpTo2500AndFiltersRevisedLastChapter() {
        val isSavedRevision: (SerialChapterRecord) -> Boolean = {
            it.saved && (it.status == SerialChapterStatus.REVISED || it.status == SerialChapterStatus.RENAMED)
        }

        // 1. Short feed (12 entries): single page, no prev/next.
        val shortFeed = SerialReconciler.reconcile(
            existing = emptyList(),
            incoming = (1..12).map { i ->
                FeedEntry(
                    key = "short-$i",
                    url = URI.create("https://example.com/short/$i"),
                    title = "Chapter $i",
                    summary = "",
                    body = "<p>Short body $i</p>",
                    html = true,
                    language = "en",
                    externalId = "short-guid-$i",
                    publishedAt = i * 1_000L,
                )
            },
            nowMs = 1_000L,
        ).chapters
        val shortPage = SerialChapterBrowser.page(shortFeed, pageIndex = 0, isRevised = isSavedRevision)
        assertEquals(1, shortPage.totalPages)
        assertEquals(12, shortPage.items.size)
        assertFalse(shortPage.hasPrev)
        assertFalse(shortPage.hasNext)

        // 2. 1,000-entry feed delivered in reverse order -> sorted 1..1000, all reachable across 5 pages.
        val entries1000 = (1000 downTo 1).map { i ->
            FeedEntry(
                key = "ch-$i",
                url = URI.create("https://example.com/serial/$i"),
                title = "Chapter $i",
                summary = "",
                body = "<p>Original body for chapter $i.</p>",
                html = true,
                language = "en",
                externalId = "serial-guid-$i",
                publishedAt = i * 1_000L,
                updatedAt = i * 1_000L,
            )
        }
        val reconciled1000 = SerialReconciler.reconcile(emptyList(), entries1000, nowMs = 10_000L).chapters
        assertEquals(1_000, reconciled1000.size)

        val collectedKeys = ArrayList<String>(1_000)
        for (p in 0 until 5) {
            val page = SerialChapterBrowser.page(reconciled1000, pageIndex = p, isRevised = isSavedRevision)
            assertEquals(5, page.totalPages)
            assertEquals(200, page.items.size)
            assertEquals(p > 0, page.hasPrev)
            assertEquals(p < 4, page.hasNext)
            collectedKeys.addAll(page.items.map { it.entryKey })
        }
        assertEquals((1..1000).map { "ch-$it" }, collectedKeys)
        // Verify entries 200, 201, and 1,000 specifically.
        assertEquals("ch-200", SerialChapterBrowser.page(reconciled1000, pageIndex = 0, isRevised = isSavedRevision).items.last().entryKey)
        assertEquals("ch-201", SerialChapterBrowser.page(reconciled1000, pageIndex = 1, isRevised = isSavedRevision).items.first().entryKey)
        assertEquals("ch-1000", SerialChapterBrowser.page(reconciled1000, pageIndex = 4, isRevised = isSavedRevision).items.last().entryKey)

        // 3. Save all 1,000 chapters, revise only Chapter 1,000, and verify diff + filter + keep/replace.
        val saved1000 = reconciled1000.map { rec ->
            rec.copy(
                saved = true,
                seen = true,
                savedBookId = "book-${rec.entryKey}",
                savedEditionDigest = rec.remoteEditionDigest,
                savedTitle = rec.title,
                savedTextSnapshot = "Original body for ${rec.title.lowercase()}.",
                status = SerialChapterStatus.SAVED,
            )
        }
        val updatedEntries1000 = entries1000.map { e ->
            if (e.key == "ch-1000") {
                val newBody = "<p>Revised finale body for chapter 1000.</p>"
                e.copy(
                    body = newBody,
                    updatedAt = 20_000L,
                    editionDigest = computeEditionDigest(e.title, e.summary, newBody, 20_000L),
                )
            } else e
        }
        val afterRevision = SerialReconciler.reconcile(saved1000, updatedEntries1000, nowMs = 20_000L).chapters
        val planAfterRevision = SerialAcquisitionPlanner.buildPlan(afterRevision)
        assertTrue(planAfterRevision.toQueue.isEmpty())
        assertEquals(listOf("ch-1000"), planAfterRevision.revisionsNeedingReview.map { it.entryKey })

        // Reachable via direct REVISED filter AND on page 4.
        val revisedOnlyPage = SerialChapterBrowser.page(
            afterRevision,
            pageIndex = 0,
            filter = SerialChapterFilter.REVISED,
            isRevised = isSavedRevision,
        )
        assertEquals(1, revisedOnlyPage.revisedTotal)
        assertEquals(listOf("ch-1000"), revisedOnlyPage.items.map { it.entryKey })
        val ch1000 = revisedOnlyPage.items.single()
        val diff = ChapterRevisionDiffer.diff(
            oldTitle = ch1000.savedTitle!!,
            newTitle = ch1000.title,
            oldText = ch1000.savedTextSnapshot!!,
            newText = "Revised finale body for chapter 1000.",
            oldDigest = ch1000.savedEditionDigest,
            newDigest = ch1000.remoteEditionDigest,
        )
        assertTrue(diff.hasChanges)
        assertTrue(diff.addedLines.any { it.contains("Revised finale") })

        // Keep existing leaves ch-1000 pending; confirming replacement clears it and falls back cleanly.
        val afterConfirm = afterRevision.map { rec ->
            if (rec.entryKey == "ch-1000") {
                rec.copy(
                    savedEditionDigest = rec.remoteEditionDigest,
                    savedTextSnapshot = "Revised finale body for chapter 1000.",
                    status = SerialChapterStatus.SAVED,
                )
            } else rec
        }
        val afterClearPage = SerialChapterBrowser.page(
            afterConfirm,
            pageIndex = 0,
            filter = SerialChapterFilter.REVISED,
            isRevised = isSavedRevision,
        )
        assertEquals(0, afterClearPage.revisedTotal)
        assertEquals(SerialChapterFilter.ALL, afterClearPage.filter)

        // 4. 2,500-entry boundary: all 2,500 entries reachable across 13 pages, queue cap stays 200.
        val entries2500 = (1..2500).map { i ->
            FeedEntry(
                key = "b-$i",
                url = URI.create("https://example.com/big/$i"),
                title = "Chapter $i",
                summary = "",
                body = "<p>Big $i</p>",
                html = true,
                language = "en",
                externalId = "big-guid-$i",
                publishedAt = i * 1_000L,
            )
        }
        val reconciled2500 = SerialReconciler.reconcile(emptyList(), entries2500, nowMs = 30_000L).chapters
        val all2500 = ArrayList<String>(2500)
        for (p in 0 until 13) {
            val pg = SerialChapterBrowser.page(reconciled2500, pageIndex = p, isRevised = isSavedRevision)
            assertEquals(13, pg.totalPages)
            all2500.addAll(pg.items.map { it.entryKey })
        }
        assertEquals((1..2500).map { "b-$it" }, all2500)
        val bigPlan = SerialAcquisitionPlanner.buildPlan(reconciled2500)
        assertEquals(200, bigPlan.toQueue.size)
        assertEquals(2300, bigPlan.boundedDeferredCount)
    }
}
