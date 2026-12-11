package com.holos.reader.opds

import com.holos.reader.dictionary.DictionaryLookupMode
import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.HdictPack
import com.holos.reader.dictionary.LocalDictionaryEngine
import com.holos.reader.dictionary.OptionalServerDictionaryClient
import com.holos.reader.dictionary.OptionalServerLookupConfig
import com.holos.reader.dictionary.ServerDictionaryCache
import com.holos.reader.dictionary.ServerLookupOutcome
import com.holos.reader.dictionary.VocabularyEntry
import com.holos.reader.dictionary.VocabularyExporter
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BackupActivityEntry
import com.holos.reader.epub.BackupAnnotationEntry
import com.holos.reader.epub.BackupBookEntry
import com.holos.reader.epub.BackupBookmarkEntry
import com.holos.reader.epub.LibraryBackupStore
import com.holos.reader.epub.LibraryBackupTxn
import com.holos.reader.epub.PortableLibraryBackup
import com.holos.reader.ui.computeOpdsAcquisitionKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class BatchOpdsDictBackupRegressionTest {

    private class TinyHttpServer(
        private val handler: (method: String, path: String, headers: Map<String, String>) -> Triple<Int, String, ByteArray>,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = socket.localPort

        private val worker = thread(isDaemon = true) {
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: Throwable) {
                    break
                }
                client.use { s ->
                    s.soTimeout = 5000
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                    val reqLine = reader.readLine() ?: return@use
                    val parts = reqLine.split(" ")
                    val method = parts.getOrNull(0).orEmpty()
                    val path = parts.getOrNull(1).orEmpty()
                    val headers = LinkedHashMap<String, String>()
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val k = line.substring(0, colon).trim().lowercase()
                            val v = line.substring(colon + 1).trim()
                            headers[k] = v
                            if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                        }
                    }
                    if (contentLength > 0) {
                        val skipBuf = CharArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = reader.read(skipBuf, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                    val (status, contentType, body) = handler(method, path, headers)
                    val reason = when (status) {
                        200 -> "OK"
                        401 -> "Unauthorized"
                        410 -> "Gone"
                        else -> "Error"
                    }
                    val out = s.getOutputStream()
                    val headerStr = "HTTP/1.1 $status $reason\r\n" +
                        "Connection: close\r\n" +
                        "Content-Type: $contentType\r\n" +
                        "Content-Length: ${body.size}\r\n\r\n"
                    out.write(headerStr.toByteArray(StandardCharsets.ISO_8859_1))
                    out.write(body)
                    out.flush()
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            worker.join(1000)
        }
    }

    @Test
    fun r431_atomParserReadsValidEpubLinkLengthAndDifferentiatesReplacedEditions() {
        fun atomFeed(lengthAttr: String): String = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <id>urn:holos:opds:catalog</id>
              <title>Holos Library</title>
              <updated>2026-12-07T10:00:00Z</updated>
              <entry>
                <id>urn:holos:opds:book:abc123</id>
                <title>Same Title</title>
                <updated>2026-12-07T10:00:00Z</updated>
                <link rel="http://opds-spec.org/acquisition" href="/v1/opds/books/abc123/download" type="application/epub+zip" $lengthAttr/>
              </entry>
            </feed>
        """.trimIndent()

        val base = URI("https://opds.example.test/v1/opds/catalog.xml")
        val feedA = OpdsCatalog.feed(ByteArrayInputStream(atomFeed("length=\"829\"").toByteArray()), base)
        val feedB = OpdsCatalog.feed(ByteArrayInputStream(atomFeed("length=\"867\"").toByteArray()), base)
        val feedMissing = OpdsCatalog.feed(ByteArrayInputStream(atomFeed("").toByteArray()), base)
        val feedBad = OpdsCatalog.feed(ByteArrayInputStream(atomFeed("length=\"not-a-number\"").toByteArray()), base)

        val entryA = feedA.entries.single()
        val entryB = feedB.entries.single()
        assertEquals(829L, entryA.epubLength)
        assertEquals(867L, entryB.epubLength)
        assertNull(feedMissing.entries.single().epubLength)
        assertNull(feedBad.entries.single().epubLength)

        val keyA = computeOpdsAcquisitionKey("https://opds.example.test", "", entryA)
        val keyB = computeOpdsAcquisitionKey("https://opds.example.test", "", entryB)
        assertNotEquals("Different Atom link lengths must produce distinct acquisition keys", keyA, keyB)
        assertEquals(keyA, computeOpdsAcquisitionKey("https://opds.example.test", "", entryA))
    }

    @Test
    fun r431_multiLinkAtomEntryKeepsLengthBoundToSelectedOpenAccessLink() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <id>urn:holos:opds:catalog</id>
              <title>Multi Link</title>
              <entry>
                <id>urn:book:multi</id>
                <title>Multi</title>
                <link rel="http://opds-spec.org/acquisition" href="/paid.epub" type="application/epub+zip" length="1111"/>
                <link rel="http://opds-spec.org/acquisition/open-access" href="/open.epub" type="application/epub+zip" length="2222"/>
              </entry>
            </feed>
        """.trimIndent()
        val feed = OpdsCatalog.feed(ByteArrayInputStream(xml.toByteArray()), URI("https://opds.example.test/catalog.xml"))
        val entry = feed.entries.single()
        assertEquals(URI("https://opds.example.test/open.epub"), entry.epub)
        assertEquals(2222L, entry.epubLength)
    }

    @Test
    fun r436_reauthenticatedClientCarriesUpdatedAuthorizationIntoExpiredStartRefresh() {
        val newAuth = "Basic " + Base64.getEncoder().encodeToString("reader:newpass".toByteArray(StandardCharsets.UTF_8))
        val seenAuthOnStart = mutableListOf<String?>()
        TinyHttpServer { _, path, headers ->
            val auth = headers["authorization"]
            if (auth != newAuth) {
                Triple(401, "application/json", """{"error":"unauthorized"}""".toByteArray())
            } else if ("rev=expired" in path) {
                Triple(410, "application/json", """{"error":"opds_revision_expired"}""".toByteArray())
            } else {
                seenAuthOnStart.add(auth)
                val xml = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <feed xmlns="http://www.w3.org/2005/Atom">
                      <id>urn:holos:opds:catalog</id>
                      <title>Refreshed Catalog</title>
                      <link rel="start" href="/v1/opds/catalog.xml" type="application/atom+xml"/>
                    </feed>
                """.trimIndent().toByteArray()
                Triple(200, "application/atom+xml", xml)
            }
        }.use { server ->
            val origin = URI("http://127.0.0.1:${server.port}")
            val oldClient = OpdsClient(origin, "reader", "oldpass", allowLoopbackHttp = true)
            val newClient = OpdsClient(origin, "reader", "newpass", allowLoopbackHttp = true)
            val expiredNext = origin.resolve("/v1/opds/catalog.xml?page=2&rev=expired")
            val startUri = origin.resolve("/v1/opds/catalog.xml")

            try {
                oldClient.feed(expiredNext)
                fail("Expected 401 for old credentials")
            } catch (e: OpdsHttpException) {
                assertEquals(401, e.status)
            }
            try {
                newClient.feed(expiredNext)
                fail("Expected 410 for expired revision")
            } catch (e: OpdsHttpException) {
                assertEquals(410, e.status)
            }
            val refreshed = newClient.feed(startUri)
            assertEquals("Refreshed Catalog", refreshed.title)
            assertEquals(listOf(newAuth), seenAuthOnStart)
        }
    }

    @Test
    fun r443_exportArchiveRejectsMetadataExceedingRestoreByteLimitWithoutWritingPartialZip() {
        val payloadChunk = "A".repeat(8192)
        val hugeAnnotations = (0 until 2048).map { i ->
            BackupAnnotationEntry(
                bookId = "book-1",
                bookContentSha256 = null,
                kind = AnnotationKind.NOTE,
                colorHex = "#FFF59D",
                noteText = payloadChunk,
                quote = "q",
                spineIndex = 0,
                blockIndex = i,
                startOffset = 0,
                endOffset = 1,
                createdAtMs = 1000L + i,
                updatedAtMs = 1000L + i,
            )
        }
        val hugeStore = object : LibraryBackupStore {
            override fun snapshotBooks() = listOf(
                BackupBookEntry(
                    id = "book-1",
                    contentSha256 = null,
                    title = "Big Book",
                    author = "Author",
                    fileName = "big.epub",
                ),
            )
            override fun snapshotBookmarks() = emptyList<BackupBookmarkEntry>()
            override fun snapshotAnnotations() = hugeAnnotations
            override fun snapshotReadingActivity() = emptyList<BackupActivityEntry>()
            override fun snapshotSafePreferences() = emptyMap<String, Any>()
            override fun readPublicationBytes(bookId: String): ByteArray? = null
            override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) = Unit
            override fun applySafePreferences(prefs: Map<String, Any>) = Unit
        }

        val out = ByteArrayOutputStream()
        try {
            PortableLibraryBackup.exportArchive(hugeStore, out, includePublications = false)
            fail("Expected exportArchive to reject metadata over MAX_JSON_BYTES")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("restore limit"))
        }
        assertEquals("No partial ZIP bytes should be written on size-limit rejection", 0, out.size())

        // Positive control: within-limit store round-trips cleanly through export -> inspectArchive
        val smallStore = object : LibraryBackupStore by hugeStore {
            override fun snapshotAnnotations() = hugeAnnotations.take(2)
        }
        val tmpZip = File.createTempFile("holos-r443-", ".zip")
        try {
            tmpZip.outputStream().use { fos ->
                PortableLibraryBackup.exportArchive(smallStore, fos, includePublications = false)
            }
            val preview = PortableLibraryBackup.inspectArchive(tmpZip)
            assertEquals(2, preview.manifest.annotationCount)
        } finally {
            tmpZip.delete()
        }
    }

    @Test
    fun r444_serverBilingualFallbackPreservesEntryActualLanguageOnFreshCachedAndExportedResults() {
        TinyHttpServer { _, path, _ ->
            if (path.startsWith("/v1/capabilities")) {
                val body = """
                    {
                      "dictionary": {
                        "version": 1,
                        "endpoint": "/v1/dictionary/lookup",
                        "modes": ["lookup", "translate"],
                        "sourceId": "test-dict",
                        "sourceVersion": "sha256:abc",
                        "sources": [{"id": "test-dict", "name": "Bilingual Pack"}],
                        "languagePairs": [
                          {"source": "uk", "target": "uk", "modes": ["lookup"]},
                          {"source": "uk", "target": "en", "modes": ["lookup", "translate"]}
                        ],
                        "externalTransfer": false,
                        "maxTextCodePoints": 128,
                        "maxContextCodePoints": 256
                      }
                    }
                """.trimIndent().toByteArray()
                Triple(200, "application/json", body)
            } else {
                val body = """
                    {
                      "status": "found",
                      "mode": "lookup",
                      "source_lang": "uk",
                      "target_lang": "uk",
                      "source_id": "test-dict",
                      "source_version": "sha256:abc",
                      "translation": "tower",
                      "entries": [
                        {
                          "lemma": "вежа",
                          "headword": "вежа",
                          "stressed": "ве́жа",
                          "pos": "іменник",
                          "definition": "Висока споруда.",
                          "translation": "tower",
                          "source_lang": "uk",
                          "target_lang": "en",
                          "source_name": "Bilingual Pack",
                          "license": "CC0"
                        }
                      ]
                    }
                """.trimIndent().toByteArray()
                Triple(200, "application/json", body)
            }
        }.use { server ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(
                enabled = true,
                baseOrigin = "http://127.0.0.1:${server.port}",
                allowExternalProviderTransfer = false,
                providerLabel = "Server",
            )
            val req = DictionaryLookupRequest("вежа", sourceLang = "uk", targetLang = "uk")
            val emptyLocal = LocalDictionaryEngine(emptyList())

            val fresh = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = req,
                localEngine = emptyLocal,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals("uk", fresh.result.targetLang)
            assertEquals("en", fresh.result.entries.single().targetLang)
            assertEquals("uk", fresh.result.entries.single().sourceLang)

            val cached = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = req,
                localEngine = emptyLocal,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue(cached.fromCache)
            assertEquals("uk", cached.result.targetLang)
            assertEquals("en", cached.result.entries.single().targetLang)

            val entry = cached.result.entries.single()
            val vocab = VocabularyEntry(
                bookId = "b1",
                editionKey = "ed1",
                surfaceForm = "вежа",
                lemma = entry.lemma,
                stressedForm = entry.stressedHeadword,
                definition = entry.definition,
                translation = entry.translation,
                sourceLang = entry.sourceLang,
                targetLang = entry.targetLang,
                dictionaryName = entry.packName,
                contextSnippet = "Висока вежа.",
                spineIndex = 0,
                blockIndex = 0,
            )
            val md = VocabularyExporter.toMarkdown("Test Book", listOf(vocab))
            val csv = VocabularyExporter.toCsv(listOf(vocab))
            assertTrue("Markdown export should carry actual entry direction uk → en", "uk → en" in md)
            assertTrue("CSV export should carry actual target language en", ",uk,en," in csv)
        }
    }

    @Test
    fun r445_localDictionaryKeepsDistinctTranslationsFromSamePackInBothOrders() {
        fun buildPack(rows: List<String>): LocalDictionaryEngine {
            val hdict = buildString {
                appendLine("# id: pack-r445")
                appendLine("# name: Test UK-EN")
                appendLine("# source_lang: uk")
                appendLine("# target_lang: en")
                appendLine("# license: CC0")
                rows.forEach { appendLine(it) }
            }
            val pack = HdictPack.parse(hdict.byteInputStream())
            return LocalDictionaryEngine(listOf(pack))
        }

        val rowKey = "ключ\tключ\tіменник\tБагатозначне слово.\tkey\t"
        val rowSpring = "ключ\tключ\tіменник\tБагатозначне слово.\tspring\t"

        val resForward = buildPack(listOf(rowKey, rowSpring, rowKey))
            .lookup(DictionaryLookupRequest("ключ", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.AMBIGUOUS, resForward.status)
        assertEquals(listOf("key", "spring"), resForward.entries.map { it.translation })

        val resReversed = buildPack(listOf(rowSpring, rowKey, rowSpring))
            .lookup(DictionaryLookupRequest("ключ", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.AMBIGUOUS, resReversed.status)
        assertEquals(listOf("spring", "key"), resReversed.entries.map { it.translation })
    }
}
