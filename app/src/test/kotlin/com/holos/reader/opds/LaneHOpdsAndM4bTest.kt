package com.holos.reader.opds

import com.holos.reader.ui.computeOpdsAcquisitionKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LaneHOpdsAndM4bTest {

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class OpdsTestServer(
        private val responder: (path: String) -> Triple<Int, Map<String, String>, ByteArray>,
    ) : AutoCloseable {
        private val socket = ServerSocket(0)
        private val running = AtomicBoolean(true)
        val baseUri: URI get() = URI("http://127.0.0.1:${socket.localPort}/")
        private val thread = Thread {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                try {
                    client.use { s ->
                        val inp = s.getInputStream()
                        val hb = java.io.ByteArrayOutputStream()
                        var p3 = 0; var p2 = 0; var p1 = 0
                        while (true) {
                            val b = inp.read()
                            if (b < 0) break
                            hb.write(b)
                            if (p3 == '\r'.code && p2 == '\n'.code && p1 == '\r'.code && b == '\n'.code) break
                            p3 = p2; p2 = p1; p1 = b
                        }
                        val firstLine = hb.toString(StandardCharsets.US_ASCII.name()).substringBefore("\r\n")
                        val path = firstLine.split(' ').getOrNull(1).orEmpty()
                        val (code, headers, body) = responder(path)
                        val sb = StringBuilder()
                        sb.append("HTTP/1.1 ").append(code).append(" OK\r\n")
                        sb.append("Content-Type: application/epub+zip\r\n")
                        sb.append("Content-Length: ").append(body.size).append("\r\n")
                        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
                        sb.append("Connection: close\r\n\r\n")
                        s.getOutputStream().write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
                        s.getOutputStream().write(body)
                        s.getOutputStream().flush()
                    }
                } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            try { socket.close() } catch (_: Exception) {}
            thread.join(1000)
        }
    }

    @Test
    fun r344_opdsAcquireVerifiesAdvertisedSha256AndRejectsMismatchWithoutFallback() {
        val epubA = "EPUB-BYTES-EDITION-A-0123456789".toByteArray(StandardCharsets.UTF_8)
        val epubB = "EPUB-BYTES-EDITION-B-0123456789".toByteArray(StandardCharsets.UTF_8)
        assertEquals(epubA.size, epubB.size)
        val shaA = sha256(epubA)
        val shaB = sha256(epubB)
        val requests = AtomicInteger(0)

        OpdsTestServer { path ->
            requests.incrementAndGet()
            when (path) {
                "/good.epub" -> Triple(200, mapOf("X-Holos-Content-SHA256" to shaA), epubA)
                "/legacy.epub" -> Triple(200, emptyMap(), epubA)
                "/bad.epub" -> Triple(200, mapOf("X-Holos-Content-SHA256" to shaB), epubA)
                else -> Triple(200, emptyMap(), epubB)
            }
        }.use { srv ->
            val client = OpdsClient(srv.baseUri, allowLoopbackHttp = true)

            // Matching receipt succeeds
            val good = client.acquire(srv.baseUri.resolve("/good.epub")) { it.readBytes() }
            assertEquals(shaA, sha256(good))

            // Absent receipt (legacy provider) succeeds
            val legacy = client.acquire(srv.baseUri.resolve("/legacy.epub")) { it.readBytes() }
            assertEquals(shaA, sha256(legacy))

            // Mismatched receipt throws OpdsChecksumMismatchException and does NOT retry fallback mirror
            val beforeBad = requests.get()
            try {
                client.acquireAny(
                    listOf(srv.baseUri.resolve("/bad.epub"), srv.baseUri.resolve("/good.epub")),
                ) { it.readBytes() }
                fail("Expected OpdsChecksumMismatchException")
            } catch (e: OpdsChecksumMismatchException) {
                assertEquals(shaB, e.expectedSha256)
                assertEquals(shaA, e.actualSha256)
            }
            assertEquals("Mismatch must not fall back to alternate mirror", beforeBad + 1, requests.get())
        }
    }

    @Test
    fun r400_acquisitionKeyChangesOnSameSecondTitleSizeOrSummaryReplacement() {
        val epubUrl = URI("https://opds.example/v1/opds/books/abc/download")
        val edA = OpdsEntry(
            title = "Edition A",
            authors = listOf("Author"),
            summary = "Edition: urn:a",
            catalog = null,
            epub = epubUrl,
            id = "urn:holos:opds:book:abc",
            updated = "2026-12-07T10:00:00Z",
            epubLength = 1181L,
        )
        val edASame = edA.copy()
        val edBChangedSize = edA.copy(title = "Edition B", epubLength = 1195L)
        val edBSameSize = edA.copy(title = "Edition B", summary = "Edition: urn:b")

        val kA = computeOpdsAcquisitionKey("https://opds.example", "", edA)
        val kASame = computeOpdsAcquisitionKey("https://opds.example", "", edASame)
        val kB1 = computeOpdsAcquisitionKey("https://opds.example", "", edBChangedSize)
        val kB2 = computeOpdsAcquisitionKey("https://opds.example", "", edBSameSize)

        assertEquals(kA, kASame)
        assertNotEquals(kA, kB1)
        assertNotEquals(kA, kB2)
    }

    @Test
    fun r355_coverLoaderKeysIncludeEntryRevisionForMemoryAndDiskCaches() {
        val coverUrl = URI("https://opds.example/v1/opds/books/abc/cover")
        val memV1 = OpdsCoverLoader.cacheKey(coverUrl, 96, 140, null, "2026-12-07T10:00:00Z|Ed A|0")
        val memV2 = OpdsCoverLoader.cacheKey(coverUrl, 96, 140, null, "2026-12-07T10:00:10Z|Ed B|0")
        val memRefresh = OpdsCoverLoader.cacheKey(coverUrl, 96, 140, null, "2026-12-07T10:00:00Z|Ed A|1")
        assertNotEquals(memV1, memV2)
        assertNotEquals(memV1, memRefresh)

        val diskV1 = OpdsCoverLoader.diskCacheKey(coverUrl, "2026-12-07T10:00:00Z|Ed A|0")
        val diskV2 = OpdsCoverLoader.diskCacheKey(coverUrl, "2026-12-07T10:00:10Z|Ed B|0")
        assertNotEquals(diskV1, diskV2)
        assertTrue(diskV1.startsWith("public-v3|"))
    }
}
