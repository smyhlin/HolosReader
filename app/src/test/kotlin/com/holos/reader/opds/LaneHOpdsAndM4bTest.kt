package com.holos.reader.opds

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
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

    @Test
    fun r601_listAndDetailCoversShareRevisionGuardStaleResponsesAndRevalidateUndatedOnRefresh() {
        val redBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 1, 1)
        val blueBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 2, 2, 2)
        var currentBytes = redBytes
        val coverFetches = AtomicInteger(0)
        val origin = URI("https://catalog.example/catalog.xml")
        val fakeConnect: (URI) -> java.net.HttpURLConnection = { uri ->
            object : javax.net.ssl.HttpsURLConnection(uri.toURL()) {
                override fun getResponseCode(): Int {
                    if (uri.rawPath == "/cover.png") {
                        coverFetches.incrementAndGet()
                        return 200
                    }
                    return 404
                }
                override fun getContentType(): String = "image/png"
                override fun getInputStream() = currentBytes.inputStream()
                override fun disconnect() = Unit
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = ""
                override fun getLocalCertificates() = null
                override fun getServerCertificates() = null
            }
        }
        val diskDir = Files.createTempDirectory("holos-r601-covers").toFile()
        run {
            try {
                val publicClient = OpdsClient(origin, connect = fakeConnect)
                val authClient = OpdsClient(origin, username = "reader", password = "secret", connect = fakeConnect)

                fun parseAtom(updated: String?): OpdsEntry {
                    val updatedXml = updated?.let { "<updated>$it</updated>" }.orEmpty()
                    val xml = """
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>Catalog</title>
                          <entry>
                            <title>Book</title>
                            $updatedXml
                            <link rel="http://opds-spec.org/image" type="image/png" href="/cover.png"/>
                            <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/book.epub"/>
                          </entry>
                        </feed>
                    """.trimIndent()
                    return OpdsCatalog.feed(xml.byteInputStream(), origin).entries.single()
                }

                // 1. Two-date scenario in public session: list and detail share revision and both update on day 2.
                val day1Entry = parseAtom("2026-12-11T00:00:00Z")
                val day2Entry = parseAtom("2026-12-12T00:00:00Z")

                val pubList1 = OpdsCoverLoader.resolveCoverBinding(day1Entry, detail = false, publicClient, 48, 70)
                val pubDetail1 = OpdsCoverLoader.resolveCoverBinding(day1Entry, detail = true, publicClient, 88, 128)
                assertEquals(pubList1.revision, pubDetail1.revision)
                assertEquals(pubList1.diskKey, pubDetail1.diskKey)

                assertArrayEquals(
                    redBytes,
                    OpdsCoverLoader.readOrFetchBytes(diskDir, pubDetail1.url!!, publicClient, OpdsRequest(), pubDetail1.revision),
                )
                assertEquals(1, coverFetches.get())

                // Unchanged dated artwork is reused even after Refresh advances the undated refresh token.
                val refreshedToken = "r1-token"
                val pubDetail1AfterRefresh = OpdsCoverLoader.resolveCoverBinding(
                    day1Entry, detail = true, publicClient, 88, 128, undatedRefreshToken = refreshedToken,
                )
                assertEquals(pubDetail1.memoryKey, pubDetail1AfterRefresh.memoryKey)
                assertEquals(pubDetail1.diskKey, pubDetail1AfterRefresh.diskKey)
                assertArrayEquals(
                    redBytes,
                    OpdsCoverLoader.readOrFetchBytes(diskDir, pubDetail1AfterRefresh.url!!, publicClient, OpdsRequest(), pubDetail1AfterRefresh.revision),
                )
                assertEquals(1, coverFetches.get())

                // Day 2 changes image to blue at the same URL -> both list and detail keys change and fetch blue even with day 1 on disk.
                currentBytes = blueBytes
                val pubList2 = OpdsCoverLoader.resolveCoverBinding(day2Entry, detail = false, publicClient, 48, 70, undatedRefreshToken = refreshedToken)
                val pubDetail2 = OpdsCoverLoader.resolveCoverBinding(day2Entry, detail = true, publicClient, 88, 128, undatedRefreshToken = refreshedToken)
                assertEquals(pubList2.revision, pubDetail2.revision)
                assertNotEquals(pubList1.memoryKey, pubList2.memoryKey)
                assertNotEquals(pubDetail1.memoryKey, pubDetail2.memoryKey)
                assertNotEquals(pubDetail1.diskKey, pubDetail2.diskKey)

                assertArrayEquals(
                    blueBytes,
                    OpdsCoverLoader.readOrFetchBytes(diskDir, pubDetail2.url!!, publicClient, OpdsRequest(), pubDetail2.revision),
                )
                assertEquals(2, coverFetches.get())

                // 2. Signed-in session separates memory scope and NEVER uses public disk cache.
                val authList1 = OpdsCoverLoader.resolveCoverBinding(day1Entry, detail = false, authClient, 48, 70)
                val authDetail1 = OpdsCoverLoader.resolveCoverBinding(day1Entry, detail = true, authClient, 88, 128)
                val authList2 = OpdsCoverLoader.resolveCoverBinding(day2Entry, detail = false, authClient, 48, 70)
                val authDetail2 = OpdsCoverLoader.resolveCoverBinding(day2Entry, detail = true, authClient, 88, 128)
                assertNull(authList1.diskKey)
                assertNull(authDetail1.diskKey)
                assertNull(OpdsCoverLoader.publicDiskCacheFile(diskDir, authDetail1.url!!, authClient, authDetail1.revision))
                assertNotEquals(pubDetail1.memoryKey, authDetail1.memoryKey)
                assertEquals(authList1.revision, authDetail1.revision)
                assertNotEquals(authList1.memoryKey, authList2.memoryKey)
                assertNotEquals(authDetail1.memoryKey, authDetail2.memoryKey)

                // Signed-in fetch for day 1 must hit network (blueBytes now), NOT read public redBytes from disk.
                assertArrayEquals(
                    blueBytes,
                    OpdsCoverLoader.readOrFetchBytes(diskDir, authDetail1.url, authClient, OpdsRequest(), authDetail1.revision),
                )
                assertEquals(3, coverFetches.get())

                // 3. Undated same-URL artwork revalidates on explicit Refresh.
                currentBytes = redBytes
                val undatedEntry = parseAtom(null)
                val undatedBefore = OpdsCoverLoader.resolveCoverBinding(undatedEntry, detail = true, publicClient, 88, 128, undatedRefreshToken = null)
                assertArrayEquals(
                    redBytes,
                    OpdsCoverLoader.readOrFetchBytes(diskDir, undatedBefore.url!!, publicClient, OpdsRequest(), undatedBefore.revision),
                )
                assertEquals(4, coverFetches.get())

                currentBytes = blueBytes
                val undatedAfter = OpdsCoverLoader.resolveCoverBinding(undatedEntry, detail = true, publicClient, 88, 128, undatedRefreshToken = "r2-token")
                assertNotEquals(undatedBefore.memoryKey, undatedAfter.memoryKey)
                assertNotEquals(undatedBefore.diskKey, undatedAfter.diskKey)
                assertArrayEquals(
                    blueBytes,
                    OpdsCoverLoader.readOrFetchBytes(diskDir, undatedAfter.url!!, publicClient, OpdsRequest(), undatedAfter.revision),
                )
                assertEquals(5, coverFetches.get())

                // 4. Stale response guard prevents delayed response A from overwriting view bound to B.
                assertFalse(OpdsCoverLoader.shouldApplyBitmap(pubDetail2.memoryKey, pubDetail1.memoryKey, isShutdown = false, isRecycled = false))
                assertTrue(OpdsCoverLoader.shouldApplyBitmap(pubDetail2.memoryKey, pubDetail2.memoryKey, isShutdown = false, isRecycled = false))
                assertFalse(OpdsCoverLoader.shouldApplyBitmap(pubDetail2.memoryKey, pubDetail2.memoryKey, isShutdown = true, isRecycled = false))
            } finally {
                diskDir.deleteRecursively()
            }
        }
    }
}
