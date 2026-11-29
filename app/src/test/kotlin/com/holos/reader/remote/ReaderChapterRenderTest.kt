package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.tts.OfflineAudioCache
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.*
import org.junit.Test

class ReaderChapterRenderTest {
    private val origin = ReaderOrigin.parse("https://fixture.test:9443")
    private val voice = ReaderVoice("fixture", "fixture-recipe", "cpu", 24000)
    private val offline = ReaderOfflineVoice(voice, 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
    private val caps = ReaderCapabilities(2000, voice, offline)
    private val blocks = listOf(
        ReaderBlock(0, BlockType.PARAGRAPH, "Перший тестовий абзац."),
        ReaderBlock(1, BlockType.IMAGE, "Cover"),
        ReaderBlock(2, BlockType.PARAGRAPH, "Наступний тестовий абзац."),
    )

    @Test
    fun downloadsAJobAndResolvesVerifiedSeekOffsetsLocallyAfterAnInterruptedDownload() = temp { directory ->
        val cache = cache(directory)
        val fixture = Fixture(shortFirstWav = true, busyFirstSubmit = true)
        val progress = mutableListOf<Pair<ReaderChapterRender.Phase, Int>>()
        val output = ReaderChapterRender(fixture.client()).render(cache, ReaderRequestCancellation(), { true }) { phase, done, _ ->
            progress += phase to done
        }
        assertEquals(2, fixture.wavRequests)
        assertEquals(2, fixture.puts.size)
        assertEquals(fixture.puts.first().first, fixture.puts.last().first)
        assertArrayEquals(fixture.puts.first().second, fixture.puts.last().second)
        assertEquals(1, fixture.deletes)
        assertEquals(ReaderChapterRender.Phase.RENDERING to 2, progress.first())
        assertEquals(ReaderChapterRender.Phase.DOWNLOADING to 2, progress.last())

        // These checks have no API client or local TTS engine.
        val resolved = cache(directory).find()
        assertEquals(output, resolved)
        val audio = requireNotNull(OfflineAudioCache.validate(output, listOf(0, 2)))
        assertEquals(6242L, audio.entries.first { it.blockIndex >= 2 }.startSample)
        assertEquals(2, audio.entries.last().blockIndex)
        assertNull(cache(directory, speed = 1.1f).find())
        assertNull(cache(directory, endpoint = ReaderOrigin.parse("https://fixture.test")).find())
        assertNull(cache(directory, source = blocks.map { it.copy(text = it.text + " edited") }).find())
        assertTrue(directory.listFiles().orEmpty().none { it.isDirectory })
    }

    @Test
    fun corruptResponseOrCancellationCannotReplacePreviousReadyGeneration() = temp { directory ->
        val cache = cache(directory)
        val original = ReaderChapterRender(Fixture().client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val corrupt = Fixture(wrongDigest = true)
        val failure = assertThrows(ReaderSaveException::class.java) {
            ReaderChapterRender(corrupt.client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.INDEX, failure.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, failure.api?.problem)
        assertEquals(original, cache.find())

        val cancelled = Fixture()
        var stopping = false
        assertThrows(InterruptedIOException::class.java) {
            ReaderChapterRender(cancelled.client()).render(cache, ReaderRequestCancellation { stopping }, { true }) { phase, done, _ ->
                if (phase == ReaderChapterRender.Phase.DOWNLOADING && done == 1) stopping = true
            }
        }
        assertEquals(2, cancelled.deletes) // Cancel followed by release of the terminal job.
        assertEquals(original, cache.find())
        assertEquals(3, directory.listFiles().orEmpty().size)
    }

    @Test
    fun interruptionAfterArtifactPromotionKeepsPreviousReadyGeneration() = temp { directory ->
        val cache = cache(directory)
        val good = ReaderChapterRender(Fixture().client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val stage = cache.stage()
        try {
            for (artifact in ReaderChapterArtifact.entries) File(stage, artifact.nameOnServer).writeBytes(artifactBytes(artifact))
            val job = ReaderChapterJob(5, cache.spoken, 1f, caps, offline)
            var checks = 0
            assertThrows(InterruptedIOException::class.java) {
                cache.publish(File(stage, "chapter.wav"), job) {
                    if (++checks == 2) throw InterruptedIOException()
                }
            }
            assertEquals(good, cache.find())
            assertEquals(3, directory.listFiles().orEmpty().count(File::isFile))
        } finally {
            stage.deleteRecursively()
        }
    }

    @Test
    fun aVerifiedDownloadWithTheWrongBlockCoverageNeverBecomesReady() = temp { directory ->
        val fixture = Fixture(wrongBlock = true)
        val failure = assertThrows(ReaderSaveException::class.java) {
            ReaderChapterRender(fixture.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.VALIDATE, failure.stage)
        assertEquals(ReaderSaveProblem.INVALID_ARTIFACT, failure.problem)
        assertEquals(1, fixture.wavRequests)
        assertEquals(1, fixture.deletes)
        assertNull(cache(directory).find())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun wrongChapterOrConsentRejectionStopsBeforeDownloading() = temp { directory ->
        val wrong = Fixture(wrongChapter = true)
        val rejected = assertThrows(ReaderSaveException::class.java) {
            ReaderChapterRender(wrong.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.POLL, rejected.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, rejected.api?.problem)
        assertEquals(0, wrong.wavRequests)
        assertNull(cache(directory).find())

        val noConsent = Fixture()
        val blocked = assertThrows(ReaderSaveException::class.java) {
            ReaderChapterRender(noConsent.client()).render(cache(directory), ReaderRequestCancellation(), { false }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveProblem.CONSENT, blocked.problem)
        assertEquals(ReaderSaveStage.DISCOVER, blocked.stage)
        assertEquals(0, noConsent.discoveryRequests)
        assertTrue(noConsent.puts.isEmpty())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun advertisedLimitsAndHttpFailuresIdentifyTheExactSaveStep() = temp { directory ->
        fun run(fixture: Fixture): ReaderSaveException = assertThrows(ReaderSaveException::class.java) {
            ReaderChapterRender(fixture.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        val unsupported = Fixture(offlineAvailable = false)
        val missing = run(unsupported)
        assertEquals(ReaderSaveStage.DISCOVER, missing.stage)
        assertEquals(ReaderSaveProblem.NOT_ADVERTISED, missing.problem)
        assertTrue(unsupported.puts.isEmpty())

        val limit = Fixture(blockLimit = 1)
        val tooMany = run(limit)
        assertEquals(ReaderSaveStage.PREPARE, tooMany.stage)
        assertEquals(ReaderSaveProblem.BLOCK_LIMIT, tooMany.problem)
        assertEquals(1, tooMany.limit)
        assertTrue(limit.puts.isEmpty())

        val denied = Fixture(submitStatus = 403)
        val refused = run(denied)
        assertEquals(ReaderSaveStage.SUBMIT, refused.stage)
        assertEquals(ReaderApiProblem.AUTHENTICATION, refused.api?.problem)
        assertEquals(403, refused.api?.httpStatus)
        assertEquals(0, denied.wavRequests)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun savedChapterSendsPreparedTextAndRetainsTheOriginalBookCoordinates() = temp { directory ->
        val source = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Ранг A. 22.08.2025."),
            ReaderBlock(1, BlockType.PARAGRAPH, "* * *"),
            ReaderBlock(2, BlockType.PARAGRAPH, "11% — 21:00. За+мок."),
        )
        val cache = cache(directory, source = source)
        val fixture = Fixture(voiceId = "holos-uk")
        val overrides = UserStressOverrides().apply { loadFromText("замок=Замо+к") }
        val wav = ReaderChapterRender(fixture.client()) { overrides }.render(
            cache, ReaderRequestCancellation(), { true },
        ) { _, _, _ -> }
        val request = fixture.puts.single().second.toString(Charsets.UTF_8)
        val first = "Ранг ей. двадцять другого серпня дві тисячі двадцять п'ятого року."
        val second = "одинадцять відсотків: двадцять одна година. Замо́к."
        assertEquals(
            """{"config":{"recipe":"fixture-recipe","speed":1.0},"chapters":[{"id":5,"blocks":[""" +
                """{"id":0,"text":${readerJsonQuote(first)}},{"id":2,"text":${readerJsonQuote(second)}}]}]}""",
            request,
        )
        assertEquals("Ранг A. 22.08.2025.", source[0].text)
        assertEquals(wav, cache.find())
        val audio = requireNotNull(OfflineAudioCache.validate(wav, listOf(0, 2)))
        assertEquals(listOf(0, 2), audio.entries.map { it.blockIndex })
        assertEquals(6242L, audio.entries.last().startSample)
    }

    private fun cache(directory: File, speed: Float = 1f, endpoint: ReaderOrigin = origin, source: List<ReaderBlock> = blocks) =
        ReaderChapterCache(directory, "fixture_book", 5, endpoint, speed, source)

    private fun temp(body: (File) -> Unit) {
        val directory = Files.createTempDirectory("reader-save-test").toFile()
        try { body(directory) } finally { directory.deleteRecursively() }
    }

    private inner class Fixture(
        val shortFirstWav: Boolean = false,
        val busyFirstSubmit: Boolean = false,
        val wrongDigest: Boolean = false,
        val wrongChapter: Boolean = false,
        val wrongBlock: Boolean = false,
        voiceId: String = "fixture",
        offlineAvailable: Boolean = true,
        blockLimit: Int = 1024,
        private val submitStatus: Int = 202,
    ) {
        var discoveryRequests = 0
        var wavRequests = 0
        var deletes = 0
        val puts = mutableListOf<Pair<String, ByteArray>>()
        private var requestHash = ""
        private val descriptor = """{"voice":"$voiceId","recipe":"fixture-recipe","backend":"cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le"}"""
        private val offlineDescriptor = if (offlineAvailable)
            """${descriptor.dropLast(1)},"cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":$blockLimit,"maxSegmentsPerBlock":16}"""
        else "null"
        private val capabilities =
            """{"apiVersion":1,"maxTextCodePoints":2000,"live":$descriptor,"offline":$offlineDescriptor}"""

        fun client() = ReaderApiV1(origin, "synthetic-token") { url ->
            object : HttpsURLConnection(url.toURL()) {
                val sent = ByteArrayOutputStream()
                var expectedLength: Long? = null
                var digest: String? = null
                var response = byteArrayOf()
                var mediaType = "application/json"
                override fun getOutputStream() = sent
                override fun getResponseCode(): Int {
                    assertEquals("Bearer synthetic-token", getRequestProperty("Authorization"))
                    assertFalse(instanceFollowRedirects)
                    val path = url.path
                    if (path == "/v1/capabilities") {
                        assertEquals("GET", requestMethod)
                        discoveryRequests++
                        response = capabilities.toByteArray()
                        return 200
                    }
                    if (requestMethod == "PUT") {
                        assertTrue(path.matches(Regex("/v1/jobs/[0-9a-f]{32}")))
                        val request = sent.toByteArray()
                        val text = request.toString(Charsets.UTF_8)
                        assertTrue(text.contains("""{"id":5,"blocks":[{"id":0,"text":"""))
                        assertTrue(text.contains(",{\"id\":2,\"text\":"))
                        puts += path to request
                        requestHash = hash(request)
                        response = """{"id":"${path.substringAfterLast('/')}","recipe":"fixture-recipe","requestSha256":"$requestHash"}""".toByteArray()
                        return if (busyFirstSubmit && puts.size == 1) 503 else submitStatus
                    }
                    if (requestMethod == "DELETE") {
                        deletes++
                        response = "{}".toByteArray()
                        return 202
                    }
                    if (!path.contains("/chapters/")) {
                        response = """{"state":"ready","completedBlocks":2,"totalBlocks":2,"speed":1.0,"recipe":"fixture-recipe","requestSha256":"$requestHash","chapters":[{"id":${if (wrongChapter) 6 else 5},"ready":true}]}""".toByteArray()
                        return 200
                    }
                    assertTrue(path.contains("/chapters/5/"))
                    val artifact = ReaderChapterArtifact.entries.single { it.nameOnServer == path.substringAfterLast('/') }
                    val bytes = if (wrongBlock && artifact == ReaderChapterArtifact.INDEX) {
                        "0\t0\t2\n3\t6242\t2\n".toByteArray()
                    } else artifactBytes(artifact)
                    expectedLength = bytes.size.toLong()
                    digest = if (wrongDigest && artifact == ReaderChapterArtifact.INDEX) "0".repeat(64) else hash(bytes)
                    response = if (artifact == ReaderChapterArtifact.WAV && ++wavRequests == 1 && shortFirstWav) bytes.copyOf(17) else bytes
                    mediaType = "application/octet-stream"
                    return 200
                }
                override fun getInputStream() = ByteArrayInputStream(response)
                override fun getHeaderField(name: String): String? = when (name) {
                    "Content-Type" -> mediaType
                    "Content-Length" -> expectedLength?.toString()
                    "X-Holos-Content-SHA256" -> digest
                    else -> null
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate>? = null
            }
        }
    }

    private fun artifactBytes(artifact: ReaderChapterArtifact): ByteArray {
        val bytes = 6242 * 4
        return when (artifact) {
            ReaderChapterArtifact.WAV -> ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(bytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
                putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16)
                put("data".toByteArray()).putInt(bytes)
            }.array()
            ReaderChapterArtifact.INDEX -> "0\t0\t2\n2\t6242\t2\n".toByteArray()
            ReaderChapterArtifact.READY -> "version=2\nsampleRate=24000\ndataBytes=$bytes\nblockCount=2\n".toByteArray()
        }
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()
}
