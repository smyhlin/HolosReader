package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

class LaneDSaveAudioTest {

    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun makeMinimalWav(sampleRate: Int, speechSamples: Int, pauseSamples: Int): ByteArray {
        val totalSamples = speechSamples + pauseSamples
        val dataBytes = totalSamples * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVEfmt ".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(dataBytes)
        return buf.array()
    }

    private class FakeHttpsFixture(
        private val responder: (method: String, path: String, body: ByteArray) -> Triple<Int, Map<String, String>, ByteArray>?,
    ) {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()

        fun open(uri: URI): HttpsURLConnection = object : HttpsURLConnection(URL(uri.toASCIIString())) {
            private val outBuf = ByteArrayOutputStream()
            private var reply: Triple<Int, Map<String, String>, ByteArray>? = null
            private var resolved = false

            private fun ensureResolved(): Triple<Int, Map<String, String>, ByteArray> {
                if (!resolved) {
                    resolved = true
                    requests.add(requestMethod to (uri.rawPath ?: "/"))
                    reply = responder(requestMethod, uri.rawPath ?: "/", outBuf.toByteArray())
                }
                return reply ?: throw IOException("simulated disconnect")
            }

            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getServerCertificates(): Array<Certificate> = emptyArray()
            override fun getOutputStream(): OutputStream = outBuf
            override fun getResponseCode(): Int = ensureResolved().first
            override fun getContentType(): String? = getHeaderField("Content-Type")
            override fun getHeaderField(name: String?): String? {
                if (name == null) return null
                val r = ensureResolved()
                if (name.equals("Content-Length", ignoreCase = true)) return r.third.size.toString()
                return r.second.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            }
            override fun getInputStream(): InputStream = ByteArrayInputStream(ensureResolved().third)
            override fun getErrorStream(): InputStream = ByteArrayInputStream(ensureResolved().third)
        }
    }

    private fun capsJson(): ByteArray = """
        {
          "apiVersion": 1,
          "maxTextCodePoints": 2000,
          "live": {
            "backend": "ort-cpu",
            "model": "holos-tts",
            "voice": "holos-uk-f1",
            "recipe": "holos-r1",
            "sampleRate": 24000,
            "channels": 1,
            "format": "pcm_s16le",
            "textModes": ["reader-prepared-v1"]
          },
          "offline": {
            "backend": "ort-cpu",
            "model": "holos-tts",
            "voice": "holos-uk-f1",
            "recipe": "holos-r1",
            "sampleRate": 24000,
            "channels": 1,
            "format": "pcm_s16le",
            "textModes": ["reader-prepared-v1"],
            "maxChapters": 256,
            "maxBlocksPerChapter": 1024,
            "maxSegmentsPerBlock": 16,
            "maxRequestBytes": 2097152,
            "cacheVersion": 2,
            "pauseMs": 260
          }
        }
    """.trimIndent().toByteArray(StandardCharsets.UTF_8)

    @Test
    fun r342_spoolUnavailableMapsDistinctlyWithoutBusyRetry() {
        val putCount = AtomicInteger(0)
        val fixture = FakeHttpsFixture { method, path, reqBody ->
            when {
                path == "/v1/capabilities" -> Triple(200, mapOf("Content-Type" to "application/json"), capsJson())
                method == "PUT" -> {
                    putCount.incrementAndGet()
                    Triple(
                        503,
                        mapOf("Content-Type" to "application/json"),
                        """{"error":"job_spool_unavailable"}""".toByteArray(StandardCharsets.UTF_8),
                    )
                }
                else -> Triple(202, mapOf("Content-Type" to "application/json"), "{}".toByteArray())
            }
        }
        val dir = Files.createTempDirectory("lane-d-r342").toFile()
        try {
            val api = ReaderApiV1(origin = origin, token = null, connect = fixture::open)
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт."))
            val cache = ReaderChapterCache(dir, "book1", 0, origin, 1.0f, blocks)
            val renderer = ReaderChapterRender(api = api, stressify = { it })
            try {
                renderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                fail("Expected ReaderSaveException")
            } catch (e: ReaderSaveException) {
                assertEquals(ReaderSaveProblem.API, e.problem)
                assertEquals(ReaderApiProblem.JOB_SPOOL_UNAVAILABLE, e.api?.problem)
                assertEquals("Spool failure must not be retried as BUSY", 1, putCount.get())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r356_404DuringPollAfterAcceptClassifiesAsJobLost() {
        val fixture = FakeHttpsFixture { method, path, reqBody ->
            when {
                path == "/v1/capabilities" -> Triple(200, mapOf("Content-Type" to "application/json"), capsJson())
                method == "PUT" -> {
                    val jid = path.substringAfterLast('/')
                    val rsha = sha256(reqBody)
                    Triple(202, mapOf("Content-Type" to "application/json"),
                        """{"id":"$jid","recipe":"holos-r1","textMode":"reader-prepared-v1","requestSha256":"$rsha"}""".toByteArray())
                }
                method == "GET" && path.startsWith("/v1/jobs/") -> Triple(
                    404,
                    mapOf("Content-Type" to "application/json"),
                    """{"error":"not_found"}""".toByteArray(),
                )
                else -> Triple(202, mapOf("Content-Type" to "application/json"), "{}".toByteArray())
            }
        }
        val dir = Files.createTempDirectory("lane-d-r356").toFile()
        try {
            val api = ReaderApiV1(origin = origin, token = null, connect = fixture::open)
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт."))
            val cache = ReaderChapterCache(dir, "book1", 0, origin, 1.0f, blocks)
            val renderer = ReaderChapterRender(api = api, stressify = { it })
            try {
                renderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                fail("Expected JOB_LOST")
            } catch (e: ReaderSaveException) {
                assertEquals(ReaderSaveStage.POLL, e.stage)
                assertEquals(ReaderSaveProblem.JOB_LOST, e.problem)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r390_r362_r392_metadataFetchedBeforeWavAndSurvivesPollDisconnectAndDownloadsBusy() {
        val wavBytes = makeMinimalWav(24000, speechSamples = 2400, pauseSamples = 6240)
        val idxBytes = "0\t0\t2400\n".toByteArray(StandardCharsets.UTF_8)
        val readyBytes = "version=2\nsampleRate=24000\ndataBytes=${(2400 + 6240) * 2}\nblockCount=1\n".toByteArray(StandardCharsets.UTF_8)
        val pollCalls = AtomicInteger(0)
        val wavBusyCalls = AtomicInteger(0)
        var lastReqSha = ""

        val fixture = FakeHttpsFixture { method, path, reqBody ->
            when {
                path == "/v1/capabilities" -> Triple(200, mapOf("Content-Type" to "application/json"), capsJson())
                method == "PUT" -> {
                    val jid = path.substringAfterLast('/')
                    lastReqSha = sha256(reqBody)
                    Triple(202, mapOf("Content-Type" to "application/json"),
                        """{"id":"$jid","recipe":"holos-r1","textMode":"reader-prepared-v1","requestSha256":"$lastReqSha"}""".toByteArray())
                }
                method == "GET" && path.endsWith("/chapter.wav.idx") -> Triple(
                    200,
                    mapOf("X-Holos-Content-SHA256" to sha256(idxBytes)),
                    idxBytes,
                )
                method == "GET" && path.endsWith("/chapter.wav.ready") -> Triple(
                    200,
                    mapOf("X-Holos-Content-SHA256" to sha256(readyBytes)),
                    readyBytes,
                )
                method == "GET" && path.endsWith("/chapter.wav") -> {
                    if (wavBusyCalls.incrementAndGet() <= 2) {
                        Triple(
                            503,
                            mapOf("Content-Type" to "application/json", "Retry-After" to "1"),
                            """{"error":"downloads_busy"}""".toByteArray(),
                        )
                    } else {
                        Triple(200, mapOf("X-Holos-Content-SHA256" to sha256(wavBytes)), wavBytes)
                    }
                }
                method == "GET" && path.startsWith("/v1/jobs/") -> {
                    if (pollCalls.incrementAndGet() <= 2) {
                        null
                    } else {
                        Triple(
                            200,
                            mapOf("Content-Type" to "application/json"),
                            """{"state":"ready","completedBlocks":1,"totalBlocks":1,"recipe":"holos-r1","textMode":"reader-prepared-v1","requestSha256":"$lastReqSha","speed":1.0,"chapters":[{"id":0,"ready":true}]}""".toByteArray(),
                        )
                    }
                }
                else -> Triple(202, mapOf("Content-Type" to "application/json"), "{}".toByteArray())
            }
        }
        val dir = Files.createTempDirectory("lane-d-r390").toFile()
        try {
            val api = ReaderApiV1(origin = origin, token = null, connect = fixture::open)
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт."))
            val cache = ReaderChapterCache(dir, "book1", 0, origin, 1.0f, blocks)
            val renderer = ReaderChapterRender(api = api, stressify = { it })
            val published = renderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            assertTrue(published.isFile)

            val artifactGets = fixture.requests.filter { it.first == "GET" && it.second.contains("/chapters/0/") }.map { it.second }
            val idxPos = artifactGets.indexOfFirst { it.endsWith("/chapter.wav.idx") }
            val readyPos = artifactGets.indexOfFirst { it.endsWith("/chapter.wav.ready") }
            val wavPos = artifactGets.indexOfFirst { it.endsWith("/chapter.wav") }
            assertTrue("INDEX must be fetched before WAV: $artifactGets", idxPos in 0 until wavPos)
            assertTrue("READY must be fetched before WAV: $artifactGets", readyPos in 0 until wavPos)
            assertEquals("Exactly 1 PUT job submission", 1, fixture.requests.count { it.first == "PUT" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r380_rechecksDataSaverBeforeDownloadingPendingPcmJob() {
        val metered = AtomicBoolean(false)
        val wav = SaveWav(blockId = 0)
        var lastReqSha = ""
        val fixture = FakeHttpsFixture { method, path, reqBody ->
            when {
                path == "/v1/capabilities" -> Triple(200, mapOf("Content-Type" to "application/json"), capsJson())
                method == "PUT" -> {
                    val jid = path.substringAfterLast('/')
                    lastReqSha = sha256(reqBody)
                    Triple(202, mapOf("Content-Type" to "application/json"),
                        """{"id":"$jid","recipe":"holos-r1","textMode":"reader-prepared-v1","requestSha256":"$lastReqSha"}""".toByteArray())
                }
                method == "GET" && (path.endsWith("/chapter.wav.idx") || path.endsWith("/chapter.wav.ready")) -> {
                    val bytes = if (path.endsWith(".idx")) wav.index else wav.ready
                    Triple(200, mapOf("X-Holos-Content-SHA256" to sha256(bytes)), bytes)
                }
                method == "GET" && path.startsWith("/v1/jobs/") && !path.contains("/chapters/") -> {
                    metered.set(true)
                    Triple(
                        200,
                        mapOf("Content-Type" to "application/json"),
                        """{"state":"ready","completedBlocks":1,"totalBlocks":1,"recipe":"holos-r1","textMode":"reader-prepared-v1","requestSha256":"$lastReqSha","speed":1.0,"chapters":[{"id":0,"ready":true}]}""".toByteArray(),
                    )
                }
                method == "DELETE" -> Triple(202, mapOf("Content-Type" to "application/json"), "{}".toByteArray())
                else -> throw AssertionError("Unexpected request: $method $path")
            }
        }
        val dir = Files.createTempDirectory("lane-d-r380").toFile()
        try {
            val api = ReaderApiV1(origin = origin, token = null, connect = fixture::open)
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт."))
            val cache = ReaderChapterCache(dir, "book1", 0, origin, 1.0f, blocks)
            val renderer = ReaderChapterRender(
                api = api,
                stressify = { it },
                transportPolicy = { LiveTransportPolicy.DATA_SAVER },
                isMeteredNetwork = { metered.get() },
            )
            try {
                renderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                fail("Expected OPUS_DATA_SAVER_BLOCKED before downloading PCM")
            } catch (e: ReaderSaveException) {
                assertEquals(ReaderSaveStage.WAV, e.stage)
                assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, e.api?.problem)
                val wavGets = fixture.requests.count { it.first == "GET" && it.second.endsWith("/chapter.wav") }
                assertEquals("Must NOT start PCM WAV download when metered Data Saver activates", 0, wavGets)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
