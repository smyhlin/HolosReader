package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.PlaybackTimingResolver
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.util.BoundedJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

class SaveTransferRegressionTest {
    @Test
    fun r461_stopBeforeActualReadyRenameLeavesPreviousGenerationPlayable() = bothSavePaths { fixture ->
        val old = fixture.seed()
        val coordinator = RemoteSaveCoordinator()
        val handle = fixture.start(coordinator)
        val result = runCatching {
            fixture.save(handle.cancellation, onCommit = { publish ->
                assertEquals(old, fixture.find())
                fixture.assertPlayable(old)
                assertNotNull(coordinator.cancelActive(handle.operationId, "Stopping"))
                handle.commitWith({ true }, publish)
            })
        }
        assertTrue(result.exceptionOrNull() is InterruptedIOException)
        assertEquals(RemoteSaveTerminal.CANCELLED, coordinator.finishWorker(handle, result) { outcome, _ -> outcome.name }?.status?.terminal)
        assertEquals(0L, coordinator.completedRevision)
        assertEquals(1, fixture.requests.count { it.method == "DELETE" })
        assertNull(fixture.active)
        fixture.assertOnly(old)
    }

    @Test
    fun r461_actualReadyRenameWinsLateStopTimeoutDestroyAndWorkerErrorDuringHeldRelease() = bothSavePaths { fixture ->
        val old = fixture.seed()
        val coordinator = RemoteSaveCoordinator()
        val handle = fixture.start(coordinator)
        val releasing = CountDownLatch(1)
        val respondToDelete = CountDownLatch(1)
        val terminalEvents = mutableListOf<RemoteSaveTerminal>()
        coordinator.observe({}, { terminalEvents += requireNotNull(it.terminal); false })
        fixture.beforeResponse = { request ->
            if (request.method == "DELETE") {
                releasing.countDown()
                assertTrue(respondToDelete.await(5, TimeUnit.SECONDS))
            }
            null
        }
        val task = FutureTask {
            runCatching {
                fixture.save(handle.cancellation, onCommit = { publish ->
                    val committed = handle.commitWith({ true }, publish)
                    if (!fixture.prepared) throw IOException("Worker failed after ready rename")
                    committed
                }, progress = { phase, done, total ->
                    if (phase == ReaderChapterRender.Phase.DOWNLOADING && done == total) throw InterruptedIOException()
                })
            }
        }
        Thread(task, "save-regression").apply { isDaemon = true }.start()
        lateinit var published: File
        try {
            assertTrue(releasing.await(5, TimeUnit.SECONDS))
            published = requireNotNull(fixture.find())
            assertTrue(published != old)
            fixture.assertPlayable(old)
            fixture.assertPlayable(published)
            assertNull(coordinator.cancelActive(handle.operationId, "Late Stop"))
            assertNull(coordinator.timeoutActive(handle.operationId, "Late timeout"))
            assertFalse(handle.requestCancel(byUser = false))
            assertTrue(coordinator.status?.running == true)
        } finally {
            respondToDelete.countDown()
        }
        val result = task.get(5, TimeUnit.SECONDS)
        assertTrue(result.isFailure)
        val completed = coordinator.finishWorker(handle, result) { outcome, _ -> outcome.name }
        assertEquals("SUCCEEDED", completed?.status?.message)
        assertEquals(RemoteSaveTerminal.SUCCEEDED, completed?.status?.terminal)
        assertNull(completed?.status?.failure)
        assertNull(coordinator.finishWorker(handle, result) { outcome, _ -> outcome.name })
        assertEquals(listOf(RemoteSaveTerminal.SUCCEEDED), terminalEvents)
        assertEquals(1L, coordinator.completedRevision)
        assertEquals(published, fixture.find())
        fixture.assertPlayable(old)
        assertEquals(1, fixture.requests.count { it.method == "DELETE" })
        assertNull(fixture.active)
        val next = fixture.start(coordinator)
        assertNull(coordinator.cancelActive(handle.operationId, "Stale Stop"))
        assertNotNull(coordinator.cancelActive(next.operationId, "Current Stop"))
    }

    @Test
    fun r440_r455_sameRenderingJobReleasedAfterEachTransientCleanupFailure() {
        for (fault in listOf("initial DELETE", "confirmation GET", "terminal DELETE")) bothSavePaths { fixture ->
            val old = fixture.seed()
            fixture.holdRendering = true
            var faultInjected = false
            fixture.beforeResponse = { request ->
                val job = fixture.active
                val step = when {
                    request.method == "DELETE" && job?.terminal != true -> "initial DELETE"
                    request.method == "DELETE" -> "terminal DELETE"
                    request.method == "GET" && job?.cancelRequested == true -> "confirmation GET"
                    else -> null
                }
                if (!faultInjected && step == fault) {
                    faultInjected = true
                    if (fixture.prepared && fault == "confirmation GET") SaveReply.busy()
                    else throw IOException("Simulated lost $fault")
                } else null
            }
            var stop = false
            assertThrows(InterruptedIOException::class.java) {
                fixture.save(ReaderRequestCancellation { stop }, progress = { phase, _, _ ->
                    if (phase == ReaderChapterRender.Phase.RENDERING) stop = true
                })
            }
            assertTrue(faultInjected)
            fixture.deferred.single().invoke()
            val jobRequests = fixture.requests.filter { it.path.startsWith("/v1/jobs/") }
            assertEquals(1, jobRequests.map { it.path }.distinct().size)
            assertEquals(if (fault == "confirmation GET") 2 else 3, jobRequests.count { it.method == "DELETE" })
            assertNull(fixture.active)
            fixture.assertOnly(old)
            fixture.holdRendering = false
            fixture.beforeResponse = { null }
            fixture.assertPlayable(fixture.save()) // The fixture caps the server at one unreleased job.
        }
    }

    @Test
    fun r440_r455_cleanupStopsOnNotFoundAndRemainsBoundedOffline() {
        for (missingAt in listOf("initial DELETE", "confirmation GET", "terminal DELETE", null)) bothSavePaths { fixture ->
            val old = fixture.seed()
            fixture.holdRendering = true
            fixture.beforeResponse = { request ->
                val job = fixture.active
                val step = when {
                    request.method == "DELETE" && job?.terminal != true -> "initial DELETE"
                    request.method == "DELETE" -> "terminal DELETE"
                    request.method == "GET" && job?.cancelRequested == true -> "confirmation GET"
                    else -> null
                }
                when {
                    step == null -> null
                    step == missingAt -> {
                        fixture.active = null
                        SaveReply.json(404, """{"error":"not_found"}""")
                    }
                    missingAt == null -> throw IOException("Offline")
                    else -> null
                }
            }
            var stop = false
            assertThrows(InterruptedIOException::class.java) {
                fixture.save(ReaderRequestCancellation { stop }, progress = { phase, _, _ ->
                    if (phase == ReaderChapterRender.Phase.RENDERING) stop = true
                })
            }
            fixture.deferred.forEach { it() }
            val deletes = fixture.requests.count { it.method == "DELETE" }
            val polls = fixture.requests.count { it.method == "GET" && it.jobStatus }
            when (missingAt) {
                null -> {
                    assertTrue(deletes in 2..21)
                    assertEquals(1, polls)
                }
                "initial DELETE" -> {
                    assertEquals(1, deletes)
                    assertEquals(1, polls)
                }
                "confirmation GET" -> {
                    assertEquals(1, deletes)
                    assertEquals(2, polls)
                }
                else -> {
                    assertEquals(2, deletes)
                    assertEquals(2, polls)
                }
            }
            fixture.assertOnly(old)
        }
    }

    @Test
    fun r440_preparedAcceptedPollRecoversTwoBusyResponsesButMissingJobIsDistinct() = withFixture(true) { fixture ->
        val old = fixture.seed()
        var polls = 0
        fixture.beforeResponse = { request ->
            if (request.method == "GET" && request.jobStatus && ++polls <= 2) SaveReply.busy() else null
        }
        val next = fixture.save()
        assertEquals(3, polls)
        assertEquals(listOf("PUT", "GET", "GET", "GET"), fixture.requests.filter { it.jobStatus }.map { it.method }.take(4))
        fixture.assertPlayable(old)
        fixture.assertPlayable(next)
        for ((suffix, stage) in listOf(null to ReaderSaveStage.POLL, "/chapter.wav.ready" to ReaderSaveStage.READY)) {
            fixture.requests.clear()
            fixture.beforeResponse = { request ->
                if (request.method == "GET" && (suffix?.let { request.path.endsWith(it) } ?: request.jobStatus)) {
                    fixture.active = null
                    SaveReply.json(404, """{"error":"not_found"}""")
                } else null
            }
            val error = assertThrows(ReaderSaveException::class.java) { fixture.save() }
            assertEquals(stage, error.stage)
            assertEquals(ReaderSaveProblem.JOB_LOST, error.problem)
            assertEquals(next, fixture.find())
        }
    }

    @Test
    fun r440_preparedExhaustedPollRecoveryCancelsAndReleasesStillRenderingJob() = withFixture(true) { fixture ->
        val old = fixture.seed()
        fixture.holdRendering = true
        fixture.beforeResponse = { request ->
            if (request.method == "GET" && request.jobStatus && fixture.active?.cancelRequested == false) SaveReply.busy()
            else null
        }
        val error = assertThrows(ReaderSaveException::class.java) { fixture.save() }
        assertEquals(ReaderSaveStage.POLL, error.stage)
        assertEquals(ReaderApiProblem.BUSY, error.api?.problem)
        assertEquals(2, fixture.requests.count { it.method == "DELETE" })
        assertNull(fixture.active)
        fixture.assertOnly(old)
    }

    @Test
    fun r442_noPcmRequestWhileDataSaverBlocksAfterReadyTruncationOrBusy() {
        for (transition in listOf("ready", "truncate", "busy")) bothSavePaths { fixture ->
            val old = fixture.seed()
            fixture.beforeResponse = { request ->
                when {
                    transition == "ready" && request.path.endsWith("/chapter.wav.ready") -> {
                        fixture.network = NetworkCost.METERED
                        null
                    }
                    request.path.endsWith("/chapter.wav") -> {
                        assertEquals(NetworkCost.UNMETERED_WIFI, fixture.network)
                        fixture.network = NetworkCost.METERED
                        if (transition == "busy") SaveReply.busy() else fixture.wav.reply { fixture.wav.stream(length = 65) }
                    }
                    else -> null
                }
            }
            val error = assertThrows(ReaderSaveException::class.java) { fixture.save() }
            assertEquals(ReaderSaveStage.WAV, error.stage)
            assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, error.api?.problem)
            assertEquals(if (transition == "ready") 0 else 1, fixture.requests.count { it.path.endsWith("/chapter.wav") })
            assertEquals(1, fixture.requests.count { it.path.endsWith("/chapter.wav.ready") })
            assertNull(fixture.active)
            fixture.assertOnly(old)
        }
    }

    @Test
    fun r462_paced64MiBVerifiesAndPublishesWithRequiredMetadataBeforeExpiringLease() = bothSavePaths { fixture ->
        val old = fixture.seed()
        fixture.wav = SaveWav(totalBytes = 64 * 1024 * 1024)
        // The server considers this ready job already 500 seconds old. Only the open WAV lease survives expiry.
        fixture.expiresAt = 400_000_000_000L
        fixture.beforeResponse = { request ->
            if (request.path.endsWith("/chapter.wav")) fixture.wav.reply {
                fixture.wav.stream(afterRead = { _, count -> fixture.nanos += count * 1_000_000_000L / (96 * 1024) })
            } else null
        }
        val published = fixture.save()
        assertTrue(fixture.nanos > TimeUnit.MINUTES.toNanos(10))
        assertEquals(listOf("chapter.wav.idx", "chapter.wav.ready", "chapter.wav"),
            fixture.requests.filter { it.path.contains("/chapters/") }.map { it.path.substringAfterLast('/') })
        assertEquals(fixture.wav.totalBytes.toLong(), published.length())
        assertEquals(fixture.wav.sha, published.inputStream().use { it.saveSha() })
        assertEquals(published, fixture.find())
        fixture.assertPlayable(published)
        fixture.assertPlayable(old)
        assertEquals(1, fixture.requests.count { it.method == "DELETE" })
    }

    @Test
    fun r462_regressingJobProgressDoesNotDownloadOrReplacePreviousAudio() = bothSavePaths { fixture ->
        val old = fixture.seed()
        var polls = 0
        fixture.beforeResponse = { request ->
            val job = fixture.active
            if (request.method == "GET" && request.jobStatus && job?.cancelRequested == false) {
                SaveReply.json(200, job.status("rendering", completed = if (polls++ == 0) 1 else 0))
            } else null
        }
        val error = assertThrows(ReaderSaveException::class.java) { fixture.save() }
        assertEquals(ReaderSaveStage.POLL, error.stage)
        assertEquals(ReaderSaveProblem.INVALID_ARTIFACT, error.problem)
        assertFalse(fixture.requests.any { "/chapters/" in it.path })
        fixture.assertOnly(old)
    }

    @Test
    fun r462_corruptStoppedAndStalledAudioNeverReplacesPreviousWav() {
        for (fault in listOf("corrupt", "stop", "progress stall", "socket stall")) bothSavePaths { fixture ->
            val old = fixture.seed()
            var stop = false
            fixture.beforeResponse = { request ->
                if (!request.path.endsWith("/chapter.wav")) null else fixture.wav.reply {
                    fixture.wav.stream(corrupt = fault == "corrupt", afterRead = { _, _ ->
                        when (fault) {
                            "stop" -> stop = true
                            "progress stall" -> fixture.nanos += TimeUnit.SECONDS.toNanos(91)
                            "socket stall" -> throw SocketTimeoutException("No bytes arrived before read timeout")
                        }
                    })
                }
            }
            val cancel = ReaderRequestCancellation { stop }
            when (fault) {
                "stop" -> assertThrows(InterruptedIOException::class.java) { fixture.save(cancel) }
                else -> {
                    val error = assertThrows(ReaderSaveException::class.java) { fixture.save(cancel) }
                    assertEquals(ReaderSaveStage.WAV, error.stage)
                    assertEquals(if (fault == "corrupt") ReaderApiProblem.INCOMPATIBLE else ReaderApiProblem.NETWORK, error.api?.problem)
                }
            }
            assertEquals(if (fault.endsWith("stall")) 3 else 1, fixture.requests.count { it.path.endsWith("/chapter.wav") })
            assertEquals(1, fixture.requests.count { it.method == "DELETE" })
            fixture.assertOnly(old)
        }
    }

    @Test
    fun r485_briefResponseBodyGapAbove12sCompletesOnSameDownloadWhileShortsKeep12sTimeout() = bothSavePaths { fixture ->
        val old = fixture.seed()
        var wavRequestTimeoutMs = -1
        fixture.beforeResponse = { request ->
            if (!request.path.endsWith("/chapter.wav")) null else {
                wavRequestTimeoutMs = request.readTimeoutMs
                fixture.wav.reply {
                    var gapped = false
                    fixture.wav.stream(afterRead = { pos, _ ->
                        if (!gapped && pos >= 1024) {
                            gapped = true
                            val gapMs = 15_000
                            if (gapMs > request.readTimeoutMs) {
                                throw SocketTimeoutException("Read timed out after ${request.readTimeoutMs}ms during ${gapMs}ms gap")
                            }
                            fixture.nanos += TimeUnit.MILLISECONDS.toNanos(gapMs.toLong())
                        }
                    })
                }
            }
        }
        val published = fixture.save()
        assertEquals(ReaderApiV1.ARTIFACT_DOWNLOAD_SOCKET_READ_TIMEOUT_MS, wavRequestTimeoutMs)
        assertEquals(1, fixture.requests.count { it.path.endsWith("/chapter.wav") })
        assertTrue(fixture.requests.filter { it.path.endsWith("/chapter.wav.idx") || it.path.endsWith("/chapter.wav.ready") }
            .all { it.readTimeoutMs == ReaderApiV1.ARTIFACT_DOWNLOAD_SOCKET_READ_TIMEOUT_MS })
        assertTrue(fixture.requests.filter { it.path == "/v1/capabilities" || it.jobStatus }
            .all { it.readTimeoutMs == 12_000 })
        fixture.assertPlayable(published)
        if (!fixture.prepared) assertFalse("R788 retires equivalent older generation", old.exists()) else fixture.assertPlayable(old)
    }

    @Test
    fun r486_fetchesOptionalTimingBeforeSlowAudioCrossesJobExpiryForPcmAndOpus() {
        for (useOpus in listOf(false, true)) withFixture(prepared = false) { fixture ->
            val old = fixture.seed()
            fixture.advertiseTiming = true
            fixture.useOpus = useOpus
            fixture.expiresAt = TimeUnit.SECONDS.toNanos(900)
            if (!useOpus) fixture.wav = SaveWav(totalBytes = 1024 * 1024)
            fixture.beforeResponse = { request ->
                val isAudio = request.path.endsWith("/chapter.wav") || request.path.endsWith("/chapter.ogg")
                if (!isAudio) null else {
                    if (useOpus) fixture.opusReply {
                        var pos = 0
                        val total = fixture.oggBytes.size
                        object : InputStream() {
                            override fun read(): Int = throw UnsupportedOperationException()
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (pos >= total) return -1
                                val n = minOf(len, 1024, total - pos)
                                fixture.oggBytes.copyInto(b, off, pos, pos + n)
                                pos += n
                                fixture.nanos += TimeUnit.SECONDS.toNanos(60)
                                return n
                            }
                        }
                    } else fixture.wav.reply {
                        fixture.wav.stream(afterRead = { _, count ->
                            fixture.nanos += count * 1_000_000_000L / 1_024L
                        })
                    }
                }
            }

            val published = fixture.save()
            assertTrue("Slow transfer should have crossed 900s Server job expiry", fixture.nanos > TimeUnit.SECONDS.toNanos(900))
            val expectedAudioName = if (useOpus) "chapter.ogg" else "chapter.wav"
            val chapterRequests = fixture.requests.filter { it.path.contains("/chapters/") }
            assertEquals(
                listOf("chapter.wav.idx", "chapter.wav.ready", TimingCapability.DEFAULT_SIDECAR_NAME, expectedAudioName),
                chapterRequests.map { it.path.substringAfterLast('/') },
            )
            assertEquals(12_000, chapterRequests[2].readTimeoutMs)
            assertEquals(ReaderApiV1.ARTIFACT_DOWNLOAD_SOCKET_READ_TIMEOUT_MS, chapterRequests[3].readTimeoutMs)

            val sidecarFile = OfflineAudioCache.timingSidecarFileFor(published)
            assertTrue("Expected published timing sidecar beside WAV", sidecarFile.isFile)
            val reopened = requireNotNull(OfflineAudioCache.validate(published, listOf(7)))
            val gen = requireNotNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(published))
            val timing = requireNotNull(OfflineTimingSidecar.loadForValidatedChapter(reopened, fixture.blocks, gen))
            assertEquals(TimingGranularity.SENTENCE, timing.blocksById[7]?.granularity)
            val span = requireNotNull(PlaybackTimingResolver.resolveAtChapterFrame(reopened, timing, 1L))
            assertEquals(7, span.blockId)
            assertEquals(fixture.blocks.single().text, fixture.blocks.single().text.substring(span.wordStart!!, span.wordEnd!!))
            if (useOpus) assertFalse("R788 retires equivalent older generation", old.exists()) else fixture.assertPlayable(old)
        }
    }

    @Test
    fun r486_optionalTimingFaultsPublishAudioSafelyAndStopCancelsCleanly() {
        for (fault in listOf("404", "bad_sha", "network", "bad_gen")) withFixture(prepared = false) { fixture ->
            val old = fixture.seed()
            fixture.advertiseTiming = true
            fixture.beforeResponse = { request ->
                if (!request.path.endsWith("/${TimingCapability.DEFAULT_SIDECAR_NAME}")) null else when (fault) {
                    "404" -> SaveReply.json(404, """{"error":"not_found"}""")
                    "bad_sha" -> SaveReply(200, mapOf(
                        "Content-Type" to "application/json",
                        "Content-Length" to "2",
                        "X-Holos-Content-SHA256" to "0".repeat(64),
                    )) { ByteArrayInputStream("{}".toByteArray()) }
                    "network" -> throw SocketTimeoutException("Simulated timing read timeout")
                    else -> SaveReply.artifact("application/json", fixture.sidecarBytes("f".repeat(40)))
                }
            }
            val published = fixture.save()
            assertTrue(published != old)
            fixture.assertPlayable(published)
            assertFalse(OfflineAudioCache.timingSidecarFileFor(published).exists())
            assertEquals(if (fault == "network") 2 else 1, fixture.requests.count { it.path.endsWith("/${TimingCapability.DEFAULT_SIDECAR_NAME}") })
            assertEquals(1, fixture.requests.count { it.path.endsWith("/chapter.wav") })
            assertFalse("R788 retires equivalent older generation", old.exists())
        }

        withFixture(prepared = false) { fixture ->
            val old = fixture.seed()
            fixture.advertiseTiming = true
            var stop = false
            fixture.beforeResponse = { request ->
                if (request.path.endsWith("/${TimingCapability.DEFAULT_SIDECAR_NAME}")) {
                    stop = true
                    throw SocketTimeoutException("Aborted by stop")
                } else null
            }
            assertThrows(InterruptedIOException::class.java) {
                fixture.save(ReaderRequestCancellation { stop })
            }
            assertEquals(0, fixture.requests.count { it.path.endsWith("/chapter.wav") })
            fixture.assertOnly(old)
        }
    }

    private fun bothSavePaths(test: (SaveFixture) -> Unit) {
        for (prepared in listOf(false, true)) withFixture(prepared, test)
    }

    private fun withFixture(prepared: Boolean, test: (SaveFixture) -> Unit) {
        val directory = Files.createTempDirectory("save-regression").toFile()
        try { test(SaveFixture(directory, prepared)) } finally { directory.deleteRecursively() }
    }

    private class SaveFixture(private val directory: File, val prepared: Boolean) {
        val origin = ReaderOrigin.parse("https://save.test/")
        val profile = ReaderEmotionProfile.research
        val voice = "holos-uk"
        val recipe = profile.voices.getValue(voice)
        val blocks = listOf(ReaderBlock(7, BlockType.PARAGRAPH, "Оповідач слухав дощ."))
        val ordinary = ReaderChapterCache(directory, "book", 0, origin, 1f, blocks)
        val emotion = ReaderEmotionCache(directory, "book", 0, origin, 1000, blocks, profile, null, voice, null)
        val requests = mutableListOf<SaveRequest>()
        val deferred = mutableListOf<() -> Unit>()
        var holdRendering = false
        var active: Job? = null
        var nanos = 0L
        var expiresAt = Long.MAX_VALUE
        var network = NetworkCost.UNMETERED_WIFI
        var advertiseTiming = false
        var useOpus = false
        var wav = SaveWav()
        val oggBytes = ("OggS-fake-opus-" + "x".repeat(16 * 1024)).encodeToByteArray()
        var beforeResponse: (SaveRequest) -> SaveReply? = { null }
        private val capabilities get() = saveCapabilities(voice, recipe, if (prepared) profile else null, advertiseTiming, useOpus)

        fun start(coordinator: RemoteSaveCoordinator) = requireNotNull(coordinator.start("book", 0, "Chapter", "Connecting", prepared))
        fun find(): File? = if (prepared) emotion.find() else ordinary.find()
        fun assertPlayable(audio: File) = assertNotNull(OfflineAudioCache.validate(audio, listOf(7)))
        fun assertOnly(audio: File) {
            assertEquals(audio, find())
            assertPlayable(audio)
            val expectedFiles = mutableSetOf(audio.name, "${audio.name}.idx", "${audio.name}.ready")
            if (OfflineAudioCache.timingSidecarFileFor(audio).exists()) {
                expectedFiles += OfflineAudioCache.timingSidecarFileFor(audio).name
            }
            assertEquals(expectedFiles, directory.list().orEmpty().toSet())
        }
        fun opusReply(openBody: () -> InputStream = { ByteArrayInputStream(oggBytes) }) =
            SaveReply(200, mapOf(
                "Content-Type" to "audio/ogg",
                "Content-Length" to "${oggBytes.size}",
                "X-Holos-Content-SHA256" to oggBytes.saveSha(),
            ), openBody)
        fun sidecarBytes(generation: String): ByteArray {
            val dataBytes = wav.totalBytes - 44
            val speechFrames = dataBytes / 2 - 6240
            val textLen = blocks.single().text.length
            return """
                {
                  "version": 1,
                  "generation": "$generation",
                  "sampleRate": 24000,
                  "dataBytes": $dataBytes,
                  "blockCount": 1,
                  "textUnits": "utf16_original",
                  "blocks": [
                    {
                      "blockId": 7,
                      "granularity": "sentence",
                      "startFrame": 0,
                      "speechFrames": $speechFrames,
                      "spans": [
                        {"utf16Start": 0, "utf16End": $textLen, "startFrame": 0, "endFrame": $speechFrames}
                      ]
                    }
                  ]
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }
        fun seed(): File = save().also {
            assertTrue(OfflineAudioCache.readyFileFor(it).setLastModified(1_000L))
            requests.clear()
        }
        fun save(
            cancel: ReaderRequestCancellation = ReaderRequestCancellation(),
            onCommit: ((() -> Unit) -> Boolean)? = null,
            progress: (ReaderChapterRender.Phase, Int, Int) -> Unit = { _, _, _ -> },
        ): File = if (prepared) {
            val client = ReaderEmotionClient(origin, "token", profile, artifactNanoTime = { nanos }, connect = ::connect)
            ReaderEmotionSave(client, transportPolicy = { LiveTransportPolicy.DATA_SAVER }, networkCost = { network },
                releaseLauncher = { deferred += it }, sleepMs = {}) { UkrainianStressifier(null) }
                .render(emotion, cancel, { true }, onCommit, progress)
        } else {
            val api = ReaderApiV1(origin, "token", connect = ::connect)
            ReaderChapterRender(api, transportPolicy = { LiveTransportPolicy.DATA_SAVER }, networkCost = { network },
                deviceHasOpusDecoder = { useOpus },
                decodeOggToWav = { _, wavFile, _, _ -> wavFile.writeBytes(wav.stream().use { it.readBytes() }) },
                deferredReleaseLauncher = { deferred += it }, deferredReleaseSleepMs = {},
                sleepMs = {}, artifactNanoTime = { nanos }) { it }
                .render(ordinary, cancel, { true }, onCommit, progress)
        }

        private fun connect(uri: URI): HttpsURLConnection = saveConnection(uri) { request ->
            requests += request
            beforeResponse(request)?.let { return@saveConnection it }
            val (method, path, body) = request
            if (path == "/v1/capabilities") return@saveConnection SaveReply.json(200, capabilities)
            if (nanos >= expiresAt) active = null
            if (method == "PUT") {
                if (active != null) return@saveConnection SaveReply.busy()
                val job = Job(path, body, prepared, recipe, profile, wav)
                active = job
                return@saveConnection SaveReply.json(202, """{"id":"${job.id}",${job.identity}}""")
            }
            val job = active?.takeIf { path == it.path || path.startsWith("${it.path}/chapters/0/") }
                ?: return@saveConnection SaveReply.json(404, """{"error":"not_found"}""")
            if (method == "DELETE") {
                if (job.terminal) active = null else job.cancelRequested = true
                return@saveConnection SaveReply.json(202, "{}")
            }
            if (request.jobStatus) {
                val state = when {
                    job.cancelRequested -> "cancelled"
                    holdRendering -> "rendering"
                    else -> "ready"
                }
                job.terminal = state != "rendering"
                return@saveConnection SaveReply.json(200, job.status(state))
            }
            check(job.terminal)
            when (path.substringAfterLast('/')) {
                "chapter.wav.idx" -> SaveReply.artifact("text/plain", wav.index)
                "chapter.wav.ready" -> {
                    val readyBytes = if (!useOpus) wav.ready else {
                        (String(wav.ready) +
                            "audioFormat=ogg_opus\naudioFile=chapter.ogg\naudioBytes=${oggBytes.size}\n" +
                            "audioSha256=${oggBytes.saveSha()}\nindexBytes=${wav.index.size}\nindexSha256=${wav.index.saveSha()}\npreSkip48k=312\n")
                            .encodeToByteArray()
                    }
                    SaveReply.artifact("text/plain", readyBytes)
                }
                TimingCapability.DEFAULT_SIDECAR_NAME -> {
                    val gen = "${job.recipe}:${job.sha}:${job.id}".encodeToByteArray().saveSha().take(40)
                    SaveReply.artifact("application/json", sidecarBytes(gen))
                }
                "chapter.ogg" -> opusReply()
                "chapter.wav" -> wav.reply()
                else -> error("Unexpected request: $request")
            }
        }
    }

    private class Job(val path: String, body: ByteArray, prepared: Boolean, val recipe: String, profile: ReaderEmotionProfile, val wav: SaveWav) {
        val id = path.substringAfterLast('/')
        var terminal = false
        var cancelRequested = false
        val sha = body.saveSha()
        private val emotion = if (!prepared) null else BoundedJson(body.decodeToString()).read().let { request ->
            val config = request["config"] as Map<*, *>
            val chapter = request.records("chapters").single()
            val block = chapter.records("blocks").single()
            ReaderEmotionJob(id, listOf(ReaderEmotionBlock(chapter.intField("id"), block.intField("id"),
                config.intField("baseSpeedMilli"), config["preparationRevision"] as String, profile,
                block.records("segments").map { ReaderEmotionSegment(it["text"] as String, it["voice"] as String,
                    it["recipe"] as String, it["sentenceEnd"] as Boolean) })))
        }
        private val requestedOpus = !prepared &&
            ((BoundedJson(body.decodeToString()).read()["config"] as? Map<*, *>)?.get("audioFormat") == LiveAudioFormat.OGG_OPUS.wireName)
        val identity = """"recipe":"${emotion?.first?.profile?.recipe ?: recipe}","requestSha256":"$sha","textMode":"$READER_PREPARED_TEXT_MODE"""" +
            (if (requestedOpus) ""","audioFormat":"ogg_opus"""" else "") +
            if (emotion == null) "" else ""","emotionRecipe":"${profile.recipe}","pacingInputPlanSha256":"${emotion.inputPlan}","sampleRate":24000,"emotionPreparedBlockVersion":1,"baseSpeedMilli":1000"""

        fun status(state: String, completed: Int = if (state == "ready") 1 else 0): String {
            val ready = state == "ready"
            val receipt = if (ready && emotion != null) terminalReceipt(emotion) else ""
            return """{$identity,"id":"$id","state":"$state","speed":1.0,"completedBlocks":$completed,"totalBlocks":1,"chapters":[{"id":0,"ready":$ready}]$receipt}"""
        }

        private fun terminalReceipt(job: ReaderEmotionJob): String {
            val source = job.first
            val decision = saveTranscript("holos-emotion-block-decision-v1") {
                writeSha(source.inputHash); writeSha(source.joinedHash); writeInt(1000); writeInt(180); writeInt(24_000)
            }
            val plan = saveTranscript("holos-emotion-plan-decisions-v1") {
                writeInt(1); writeInt(source.chapter); writeInt(source.block); writeSha(decision)
            }
            val artifacts = listOf(
                Triple("chapter.wav", wav.totalBytes, wav.sha),
                Triple("chapter.wav.idx", wav.index.size, wav.index.saveSha()),
                Triple("chapter.wav.ready", wav.ready.size, wav.ready.saveSha()),
            )
            val receipt = saveTranscript("holos-emotion-chapter-artifact-v1") {
                writeInt(source.chapter); writeInt(24_000); writeInt(artifacts.size)
                for ((name, size, sha) in artifacts) {
                    val ascii = name.encodeToByteArray()
                    writeInt(ascii.size); write(ascii); writeInt(size); writeSha(sha)
                }
            }
            val final = saveTranscript("holos-emotion-final-receipt-v1") {
                writeSha(job.requestHash); writeSha(job.inputPlan); writeSha(plan); writeInt(1); writeSha(receipt)
            }
            val artifactJson = artifacts.joinToString(",") { (name, size, sha) -> """{"name":"$name","bytes":$size,"sha256":"$sha"}""" }
            return ""","pacingPlanSha256":"$plan","finalReceiptSha256":"$final",
                "emotionBlockDecisions":[{"chapter":${source.chapter},"block":${source.block},"blockInputSha256":"${source.inputHash}",
                "joinedTextSha256":"${source.joinedHash}","effectiveSpeedMilli":1000,"sentencePauseMs":180,"blockDecisionSha256":"$decision"}],
                "emotionChapterReceipts":[{"chapter":${source.chapter},"sampleRate":24000,"receiptSha256":"$receipt","artifacts":[$artifactJson]}]"""
        }
    }
}

internal class SaveWav(val totalBytes: Int = 44 + (2400 + 6240) * 2, blockId: Int = 7) {
    private val dataBytes = totalBytes - 44
    private val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".encodeToByteArray()); putInt(36 + dataBytes); put("WAVEfmt ".encodeToByteArray()); putInt(16)
        putShort(1); putShort(1); putInt(24_000); putInt(48_000); putShort(2); putShort(16)
        put("data".encodeToByteArray()); putInt(dataBytes)
    }.array()
    val index = "$blockId\t0\t${dataBytes / 2 - 6240}\n".encodeToByteArray()
    val ready = "version=2\nsampleRate=24000\ndataBytes=$dataBytes\nblockCount=1\n".encodeToByteArray()
    val sha by lazy { stream().use { it.saveSha() } }
    fun reply(read: () -> InputStream = { stream() }) =
        SaveReply(200, mapOf("Content-Type" to "audio/wav", "Content-Length" to "$totalBytes", "X-Holos-Content-SHA256" to sha), read)

    fun stream(length: Int = totalBytes, corrupt: Boolean = false, afterRead: (Int, Int) -> Unit = { _, _ -> }): InputStream =
        object : InputStream() {
            private var position = 0
            override fun read(): Int = if (position >= length) -1 else {
                val index = position++
                val byte = if (index < header.size) header[index].toInt() and 255 else if (corrupt && index == 100) 1 else 0
                afterRead(position, 1)
                byte
            }
            override fun read(bytes: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position >= length) return -1
                val count = minOf(size, length - position)
                val headerCount = (header.size - position).coerceIn(0, count)
                if (headerCount > 0) header.copyInto(bytes, offset, position, position + headerCount)
                bytes.fill(0, offset + headerCount, offset + count)
                if (corrupt && 100 in position until position + count) bytes[offset + 100 - position] = 1
                position += count
                afterRead(position, count)
                return count
            }
        }
}

internal data class SaveRequest(val method: String, val path: String, val body: ByteArray, val readTimeoutMs: Int = 0) {
    val jobStatus get() = path.startsWith("/v1/jobs/") && !path.contains("/chapters/")
}

internal data class SaveReply(val status: Int, val headers: Map<String, String>, val openBody: () -> InputStream) {
    companion object {
        fun json(status: Int, body: String, headers: Map<String, String> = emptyMap()): SaveReply {
            val bytes = body.encodeToByteArray()
            return SaveReply(status, headers + mapOf("Content-Type" to "application/json", "Content-Length" to "${bytes.size}")) {
                ByteArrayInputStream(bytes)
            }
        }
        fun artifact(mime: String, bytes: ByteArray) = SaveReply(200, mapOf(
            "Content-Type" to mime, "Content-Length" to "${bytes.size}", "X-Holos-Content-SHA256" to bytes.saveSha(),
        )) { ByteArrayInputStream(bytes) }
        fun busy() = json(503, """{"error":"downloads_busy"}""", mapOf("Retry-After" to "1"))
    }
}

internal fun saveConnection(uri: URI, respond: (SaveRequest) -> SaveReply): HttpsURLConnection =
    object : HttpsURLConnection(uri.toURL()) {
        private val sent = ByteArrayOutputStream()
        private val reply by lazy { respond(SaveRequest(requestMethod, uri.path, sent.toByteArray(), readTimeout)) }
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getResponseCode() = reply.status
        override fun getHeaderField(name: String?) = reply.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getInputStream() = reply.openBody()
        override fun getErrorStream() = reply.openBody()
    }

internal fun saveCapabilities(
    voice: String,
    recipe: String,
    profile: ReaderEmotionProfile? = null,
    advertiseTiming: Boolean = false,
    advertiseOpus: Boolean = false,
): String {
    val timingFields = if (!advertiseTiming) "" else
        ""","timing":{"version":1,"granularity":"sentence","coordinateSpace":"decoded_presentation_frames","textUnits":"utf16_original","sidecar":"${TimingCapability.DEFAULT_SIDECAR_NAME}"}"""
    val opusFields = if (!advertiseOpus) "" else
        ""","audioFormats":["pcm_s16le","ogg_opus"],"opusProfile":{"codec":"opus","container":"ogg","channels":1,"inputSampleRate":24000,"outputSampleRate":48000,"bitrateBps":32000,"frameDurationMs":20,"timeline":"decoded_presentation_frames"}"""
    val descriptor = """"voice":"$voice","recipe":"$recipe","backend":"ort-cpu","sampleRate":24000,"channels":1,
        "format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]"""
    val emotion = if (profile == null) "" else ""","emotionPreparedBlock":{
        "profile":"operator-local-f16-v1","scope":"reader-prepared-block","modelPrecision":"float16",
        "qualityLimitations":["anger","disgust","surprise"],"option":"emotion-pacing-f16-block-v1",
        "emotionRecipe":"${profile.recipe}","textMode":"$READER_PREPARED_TEXT_MODE","format":"pcm_s16le",
        "emotionPreparedBlockVersion":1,"sampleRate":24000,"channels":1,"maxTokensIncludingSpecials":128,
        "maxSegmentsPerBlock":8,"maxLiveRequestBytes":16384,"maxJobBlocks":64,"maxJobChapters":16,
        "maxJobRequestBytes":2097152,"maxReadyReceiptBytes":65536,"voices":[${profile.voices.entries.joinToString(",") { (id, rec) ->
            """{"voice":"$id","recipe":"$rec","backend":"ort-cpu"}"""
        }}]}"""
    return """{"apiVersion":1,"maxTextCodePoints":2000,"live":{$descriptor},"offline":{$descriptor,
        "cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":16,"maxBlocksPerChapter":64,"maxSegmentsPerBlock":16$opusFields$timingFields}$emotion}"""
}

internal fun ByteArray.saveSha(): String = MessageDigest.getInstance("SHA-256").digest(this).readerHex()
private fun InputStream.saveSha(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return digest.digest().readerHex()
        digest.update(buffer, 0, count)
    }
}
private fun saveTranscript(domain: String, content: DataOutputStream.() -> Unit): String {
    val output = ByteArrayOutputStream()
    DataOutputStream(output).use { transcript ->
        transcript.write("$domain\n".encodeToByteArray())
        transcript.content()
    }
    return output.toByteArray().saveSha()
}
private fun DataOutputStream.writeSha(value: String) {
    for (index in value.indices step 2) writeByte(value.substring(index, index + 2).toInt(16))
}
