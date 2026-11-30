package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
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
    private val voice = ReaderVoice("fixture", "fixture-recipe", "cpu", 24000, true)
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
        val output = testRenderer(fixture.client()).render(cache, ReaderRequestCancellation(), { true }) { phase, done, _ ->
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
        val original = testRenderer(Fixture().client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val corrupt = Fixture(wrongDigest = true)
        val failure = assertThrows(ReaderSaveException::class.java) {
            testRenderer(corrupt.client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.INDEX, failure.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, failure.api?.problem)
        assertEquals(original, cache.find())

        val cancelled = Fixture()
        var stopping = false
        assertThrows(InterruptedIOException::class.java) {
            testRenderer(cancelled.client()).render(cache, ReaderRequestCancellation { stopping }, { true }) { phase, done, _ ->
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
        val good = testRenderer(Fixture().client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val stage = cache.stage()
        try {
            for (artifact in ReaderChapterArtifact.entries) File(stage, artifact.nameOnServer).writeBytes(artifactBytes(artifact))
            val job = ReaderChapterJob(5, cache.spoken, 1f, caps, offline) { it }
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
            testRenderer(fixture.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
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
            testRenderer(wrong.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.POLL, rejected.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, rejected.api?.problem)
        assertEquals(0, wrong.wavRequests)
        assertNull(cache(directory).find())

        val noConsent = Fixture()
        val blocked = assertThrows(ReaderSaveException::class.java) {
            testRenderer(noConsent.client()).render(cache(directory), ReaderRequestCancellation(), { false }) { _, _, _ -> }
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
            testRenderer(fixture.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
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
        val stressifier = UkrainianStressifier(null, overrides)
        val wav = ReaderChapterRender(fixture.client(), stressify = stressifier::stressify).render(
            cache, ReaderRequestCancellation(), { true },
        ) { _, _, _ -> }
        val request = fixture.puts.single().second.toString(Charsets.UTF_8)
        val first = stressifier.stressify("Ранг е́й. двадцять другого серпня дві тисячі двадцять п'ятого року.")
        val second = stressifier.stressify("одинадцять відсотків: двадцять одна година. За́мок.")
        assertTrue(second.contains("Замо́к."))
        assertEquals(
            """{"config":{"recipe":"fixture-recipe","speed":1.0,"textMode":"$READER_PREPARED_TEXT_MODE"},"chapters":[{"id":5,"blocks":[""" +
                """{"id":0,"text":${readerJsonQuote(first)}},{"id":2,"text":${readerJsonQuote(second)}}]}]}""",
            request,
        )
        assertEquals("Ранг A. 22.08.2025.", source[0].text)
        assertEquals(wav, cache.find())
        val audio = requireNotNull(OfflineAudioCache.validate(wav, listOf(0, 2)))
        assertEquals(listOf(0, 2), audio.entries.map { it.blockIndex })
        assertEquals(6242L, audio.entries.last().startSample)
    }

    @Test
    fun saveFailsClosedBeforeSubmittingWhenModeOrPreparationIsUnavailable() = temp { directory ->
        val capabilities = Fixture(offlinePrepared = false)
        val unsupported = assertThrows(ReaderSaveException::class.java) {
            testRenderer(capabilities.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.PREPARE, unsupported.stage)
        assertEquals(ReaderApiProblem.PREPARED_UNAVAILABLE, unsupported.api?.problem)
        assertTrue(capabilities.puts.isEmpty())

        val fixture = Fixture()
        val cannotPrepare = assertThrows(ReaderSaveException::class.java) {
            ReaderChapterRender(fixture.client()) { error("Dictionary failed") }.render(
                cache(directory), ReaderRequestCancellation(), { true },
            ) { _, _, _ -> }
        }
        assertEquals(ReaderApiProblem.PREPARATION_FAILED, cannotPrepare.api?.problem)
        assertTrue(fixture.puts.isEmpty())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun rejectsMissingPreparedJobEchoAndAcceptsOnlyKnownFailureCodes() = temp { directory ->
        val invalid = Fixture(preparedEcho = false)
        val missing = assertThrows(ReaderSaveException::class.java) {
            testRenderer(invalid.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.SUBMIT, missing.stage)
        assertEquals(ReaderApiProblem.PREPARED_UNAVAILABLE, missing.api?.problem)
        assertEquals(1, invalid.puts.size)
        assertEquals(0, invalid.wavRequests)

        val stopped = Fixture(failureCode = "no_speech")
        val report = assertThrows(ReaderSaveException::class.java) {
            testRenderer(stopped.client()).render(cache(directory), ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveProblem.JOB_STOPPED, report.problem)
        assertEquals(ReaderJobFailure.NO_SPEECH, report.jobFailure)
        assertEquals(ReaderSaveStage.POLL, report.stage)
        assertNull(cache(directory).find())
    }

    @Test
    fun acceptsNativeFloatEchoForFractionalSpeedButRejectsDifferentSpeed() = temp { directory ->
        val fractionalCache = cache(directory, speed = 1.1f)
        val wrong = Fixture(echoSpeed = "1.1001")
        val failure = assertThrows(ReaderSaveException::class.java) {
            testRenderer(wrong.client()).render(fractionalCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.POLL, failure.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, failure.api?.problem)
        assertNull(fractionalCache.find())

        for ((speed, wireEcho) in listOf(1.10f to "1.100000023841858", 1.15f to "1.149999976158142", 1.25f to "1.25")) {
            val expectedCache = cache(directory, speed = speed)
            val otherSpeed = cache(directory, speed = speed + 0.005f)
            val native = Fixture(echoSpeed = wireEcho, busyFirstSubmit = true)
            val audio = testRenderer(native.client()).render(expectedCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            assertEquals(audio, expectedCache.find())
            assertNull(otherSpeed.find())
            assertEquals(native.puts.first().first, native.puts.last().first)
            assertArrayEquals(native.puts.first().second, native.puts.last().second)
            assertTrue(native.puts.first().second.decodeToString().contains("\"speed\":$speed"))
        }
    }

    private fun testRenderer(client: ReaderApiV1) = ReaderChapterRender(client) { it }

    @Test fun alternateSingleSaveRetryKeepsReceiptsAndDoesNotReuseLegacyCache() = temp { directory ->
        val regular = cache(directory)
        val legacyOutput = testRenderer(Fixture().client()).render(regular, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val alternate = voice.copy(voice = "alt", recipe = "alt-recipe")
        val discovered = ReaderAdaptiveCatalog(mapOf("fixture" to voice, "alt" to alternate),
            mapOf("fixture" to voice, "alt" to alternate), "adaptive-aggregate")
        val plan = checkNotNull(discovered.choices()?.plan(List(3) { "alt" }))
        val selected = ReaderChapterCache(directory, "fixture_book", 5, origin, 1f, blocks, plan)
        assertNull(selected.find())
        val missing = Fixture(adaptiveReceipts = true, corruptAdaptivePoll = true)
        val wrong = assertThrows(ReaderSaveException::class.java) {
            testRenderer(missing.client()).render(selected, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.POLL, wrong.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, wrong.api?.problem)
        assertNull(selected.find())
        val fixture = Fixture(adaptiveReceipts = true, busyFirstSubmit = true)
        val adaptiveOutput = testRenderer(fixture.client()).render(selected, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(adaptiveOutput, selected.find())
        assertEquals(legacyOutput, regular.find())
        assertNotEquals(legacyOutput, adaptiveOutput)
        assertEquals(2, fixture.puts.size)
        assertEquals(fixture.puts[0].first, fixture.puts[1].first)
        assertArrayEquals(fixture.puts[0].second, fixture.puts[1].second)
    }


    @Test fun pronunciationRevisionPinsRetryAndCacheWithoutDeletingPriorDownloads() = temp { directory ->
        fun cacheFor(revision: String?) = ReaderChapterCache(directory, "fixture_book", 5, origin, 1f, blocks,
            pronunciationRevision = revision)
        val defaultCache = cacheFor(null)
        val defaultWav = testRenderer(Fixture().client()).render(defaultCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val overrides = UserStressOverrides().apply { loadFromText("абзац=а́бзац\nперший=пе́рший") }
        val firstRevision = checkNotNull(overrides.snapshot.revision)
        val firstPrepared = UkrainianStressifier(null, overrides).withoutContextualResolver()
        val firstCache = cacheFor(firstRevision)
        assertNull(firstCache.find())
        val fixture = Fixture(busyFirstSubmit = true, onFirstPut = {
            overrides.loadFromText("перший=пе́рший\nабзац=абза́ц")
        })
        val firstWav = ReaderChapterRender(fixture.client(), stressify = firstPrepared::stressify)
            .render(firstCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(2, fixture.puts.size)
        assertEquals(fixture.puts[0].first, fixture.puts[1].first)
        assertArrayEquals(fixture.puts[0].second, fixture.puts[1].second)
        assertTrue(fixture.puts[0].second.decodeToString().contains("а́бзац"))
        assertFalse(fixture.puts[0].second.decodeToString().contains(firstRevision))
        val secondRevision = checkNotNull(overrides.snapshot.revision)
        assertNotEquals(firstRevision, secondRevision)
        val secondCache = cacheFor(secondRevision)
        assertNull(secondCache.find())
        val secondPrepared = UkrainianStressifier(null, overrides).withoutContextualResolver()
        val secondWav = ReaderChapterRender(Fixture().client(), stressify = secondPrepared::stressify)
            .render(secondCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(secondWav, secondCache.find())
        assertEquals(firstWav, firstCache.find())
        assertEquals(defaultWav, defaultCache.find())
        assertEquals(3, setOf(defaultWav, firstWav, secondWav).size)
        overrides.loadFromText("# harmless comment\nабзац=абза́ц\n\nперший=пе́рший")
        assertEquals(secondRevision, overrides.snapshot.revision)
        overrides.loadFromText("# no effective rules")
        assertNull(overrides.snapshot.revision)
        assertEquals(defaultWav, cacheFor(overrides.snapshot.revision).find())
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
        offlinePrepared: Boolean = true,
        private val preparedEcho: Boolean = true,
        private val failureCode: String? = null,
        private val echoSpeed: String = "1.0",
        private val adaptiveReceipts: Boolean = false,
        private val corruptAdaptivePoll: Boolean = false,
        private val onFirstPut: () -> Unit = {},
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
        private val modeField = ""","textModes":["$READER_PREPARED_TEXT_MODE"]"""
        private val modeEcho = if (preparedEcho) ""","textMode":"$READER_PREPARED_TEXT_MODE"""" else ""
        private val offlineMode = if (offlinePrepared && offlineAvailable) "${offlineDescriptor.dropLast(1)}$modeField}" else offlineDescriptor
        private val capsVoiceA = """${descriptor.dropLast(1)},"model":"fixture"$modeField}"""
        private val capsVoiceB = capsVoiceA.replace(""""voice":"fixture"""", """"voice":"alt"""")
            .replace("fixture-recipe", "alt-recipe")
        private val capsAdaptive = if (adaptiveReceipts)
            ""","adaptiveVoices":{"version":1,"live":[$capsVoiceA,$capsVoiceB],"offline":[$capsVoiceA,$capsVoiceB],"offlineRecipe":"adaptive-aggregate"}"""
            else ""
        private val capabilities =
            """{"apiVersion":1,"maxTextCodePoints":2000,"live":${descriptor.dropLast(1)}$modeField},"offline":$offlineMode$capsAdaptive}"""
        private val serverRecipe = if (adaptiveReceipts) "adaptive-aggregate" else "fixture-recipe"
        private fun voiceEcho(poll: Boolean): String {
            if (!adaptiveReceipts) return ""
            val canonical = "holos-adaptive-voice-plan-v1\n5\t0\t0\talt\talt-recipe\n5\t2\t0\talt\talt-recipe\n"
            val value = if (poll && corruptAdaptivePoll) "0".repeat(64) else hash(canonical.toByteArray())
            return ""","adaptiveVoiceVersion":1,"voicePlanSha256":"$value""""
        }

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
                        val field = if (adaptiveReceipts) "segments" else "text"
                        assertTrue(text.contains("""{"id":5,"blocks":[{"id":0,"$field":"""))
                        assertTrue(text.contains(""",{"id":2,"$field":"""))
                        if (adaptiveReceipts) assertTrue(text.contains(""""voice":"alt","recipe":"alt-recipe""""))
                        assertTrue(text.contains(""""textMode":"$READER_PREPARED_TEXT_MODE""""))
                        puts += path to request
                        if (puts.size == 1) onFirstPut()
                        requestHash = hash(request)
                        response = """{"id":"${path.substringAfterLast('/')}","recipe":"$serverRecipe","requestSha256":"$requestHash"$modeEcho${voiceEcho(false)}}""".toByteArray()
                        return if (busyFirstSubmit && puts.size == 1) 503 else submitStatus
                    }
                    if (requestMethod == "DELETE") {
                        deletes++
                        response = "{}".toByteArray()
                        return 202
                    }
                    if (!path.contains("/chapters/")) {
                        val ready = failureCode == null
                        val state = if (ready) "ready" else "failed"
                        val completed = if (ready) 2 else 0
                        val failureField = failureCode?.let { ""","failureCode":"$it"""" }.orEmpty()
                        response = """{"state":"$state","completedBlocks":$completed,"totalBlocks":2,"speed":$echoSpeed,"recipe":"$serverRecipe","requestSha256":"$requestHash","chapters":[{"id":${if (wrongChapter) 6 else 5},"ready":$ready}]$modeEcho$failureField${voiceEcho(true)}}""".toByteArray()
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
