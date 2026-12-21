package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.PlaybackTimingResolver
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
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
        assertEquals("The ready job only needs a release, not a cancellation", 1, cancelled.deletes)
        assertEquals("Cancellation must stop the WAV request", 0, cancelled.wavRequests)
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


    @Test
    fun compressedSaveNegotiatesOggOpusDecodesToValidatedLocalWavWithCanonicalOffsets() = temp { directory ->
        val cache = cache(directory)
        val fixture = Fixture(advertiseOpusOffline = true)
        var decodedOggBytes = 0L
        val renderer = ReaderChapterRender(
            api = fixture.client(),
            transportPolicy = { LiveTransportPolicy.AUTOMATIC },
            isMeteredNetwork = { true },
            deviceHasOpusDecoder = { true },
            decodeOggToWav = { oggFile, wavFile, rate, _ ->
                assertEquals(24000, rate)
                decodedOggBytes = oggFile.length()
                assertTrue(decodedOggBytes > 0)
                wavFile.writeBytes(artifactBytes(ReaderChapterArtifact.WAV))
            },
            stressify = { it },
        )
        val output = renderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(1, fixture.oggRequests)
        assertEquals(0, fixture.wavRequests)
        assertTrue(fixture.puts.single().second.toString(Charsets.UTF_8).contains(""""audioFormat":"ogg_opus""""))
        assertEquals(1, fixture.deletes)

        // Validated local WAV is indistinguishable from legacy WAV cache for offline playback/seeking
        val resolved = cache(directory).find()
        assertEquals(output, resolved)
        val validated = requireNotNull(OfflineAudioCache.validate(output, listOf(0, 2)))
        assertEquals(24000, validated.sampleRate)
        assertEquals(0L, validated.entries.first().startSample)
        assertEquals(6242L, validated.entries.last().startSample)
        assertEquals(12484L, validated.totalSamples)
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".ogg") })
    }

    @Test
    fun compressedSaveCompatibilityMatrixHandlesLegacyServerDataSaverAndPcmOnly() = temp { directory ->
        val cache = cache(directory)

        // 1. Legacy PCM-only server + DATA_SAVER on metered network -> blocked before PUT
        val legacyFixture = Fixture(advertiseOpusOffline = false)
        val blockedRenderer = ReaderChapterRender(
            api = legacyFixture.client(),
            transportPolicy = { LiveTransportPolicy.DATA_SAVER },
            isMeteredNetwork = { true },
            deviceHasOpusDecoder = { true },
            stressify = { it },
        )
        val blocked = assertThrows(ReaderSaveException::class.java) {
            blockedRenderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.PREPARE, blocked.stage)
        assertEquals(ReaderSaveProblem.API, blocked.problem)
        assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, blocked.api?.problem)
        assertTrue(legacyFixture.puts.isEmpty())

        // 2. Legacy PCM-only server + DATA_SAVER on unmetered network -> falls back to PCM WAV
        val unmeteredRenderer = ReaderChapterRender(
            api = legacyFixture.client(),
            transportPolicy = { LiveTransportPolicy.DATA_SAVER },
            isMeteredNetwork = { false },
            deviceHasOpusDecoder = { true },
            stressify = { it },
        )
        val legacyWav = unmeteredRenderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(1, legacyFixture.wavRequests)
        assertEquals(0, legacyFixture.oggRequests)
        assertFalse(legacyFixture.puts.single().second.toString(Charsets.UTF_8).contains("audioFormat"))
        assertEquals(legacyWav, cache.find())

        // 3. Opus-capable server + HIGH_QUALITY policy -> stays on PCM WAV
        val opusServer = Fixture(advertiseOpusOffline = true)
        val pcmOnlyRenderer = ReaderChapterRender(
            api = opusServer.client(),
            transportPolicy = { LiveTransportPolicy.HIGH_QUALITY },
            isMeteredNetwork = { true },
            deviceHasOpusDecoder = { true },
            stressify = { it },
        )
        pcmOnlyRenderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(1, opusServer.wavRequests)
        assertEquals(0, opusServer.oggRequests)
        assertFalse(opusServer.puts.single().second.toString(Charsets.UTF_8).contains("audioFormat"))

        // 4. Opus-capable server + DATA_SAVER on metered network -> uses Ogg Opus
        val dataSaverOpus = Fixture(advertiseOpusOffline = true)
        val dataSaverRenderer = ReaderChapterRender(
            api = dataSaverOpus.client(),
            transportPolicy = { LiveTransportPolicy.DATA_SAVER },
            isMeteredNetwork = { true },
            deviceHasOpusDecoder = { true },
            decodeOggToWav = { _, wavFile, _, _ -> wavFile.writeBytes(artifactBytes(ReaderChapterArtifact.WAV)) },
            stressify = { it },
        )
        dataSaverRenderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        assertEquals(1, dataSaverOpus.oggRequests)
        assertEquals(0, dataSaverOpus.wavRequests)
    }

    @Test
    fun compressedSaveRejectsDigestLengthManifestAndDecodedFrameFaultsPreservingExistingCache() = temp { directory ->
        val cache = cache(directory)
        val existingWav = testRenderer(Fixture().client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }

        fun opusRenderer(
            fixture: Fixture,
            decode: (File, File, Int, ReaderRequestCancellation) -> Unit = { _, wavFile, _, _ ->
                wavFile.writeBytes(artifactBytes(ReaderChapterArtifact.WAV))
            },
        ) = ReaderChapterRender(
            api = fixture.client(),
            transportPolicy = { LiveTransportPolicy.DATA_SAVER },
            isMeteredNetwork = { true },
            deviceHasOpusDecoder = { true },
            decodeOggToWav = decode,
            stressify = { it },
        )

        // Fault 1: HTTP SHA-256 mismatch on chapter.ogg
        val badHttpDigest = assertThrows(ReaderSaveException::class.java) {
            opusRenderer(Fixture(advertiseOpusOffline = true, wrongOggDigest = true))
                .render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.WAV, badHttpDigest.stage)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, badHttpDigest.api?.problem)
        assertEquals(existingWav, cache.find())

        // Fault 2: Truncated chapter.ogg HTTP body (length mismatch)
        val truncatedOgg = assertThrows(ReaderSaveException::class.java) {
            opusRenderer(Fixture(advertiseOpusOffline = true, shortOggAlways = true))
                .render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.WAV, truncatedOgg.stage)
        assertEquals(ReaderApiProblem.NETWORK, truncatedOgg.api?.problem)
        assertEquals(existingWav, cache.find())

        // Fault 3: Manifest audioSha256 mismatch
        val badManifestSha = assertThrows(ReaderSaveException::class.java) {
            opusRenderer(Fixture(advertiseOpusOffline = true, corruptReadyManifestSha = true))
                .render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.VALIDATE, badManifestSha.stage)
        assertEquals(ReaderSaveProblem.INVALID_ARTIFACT, badManifestSha.problem)
        assertEquals(existingWav, cache.find())

        // Fault 4: Decoded WAV frame count does not match canonical dataBytes
        val badDecodedFrames = assertThrows(ReaderSaveException::class.java) {
            opusRenderer(Fixture(advertiseOpusOffline = true)) { _, wavFile, _, _ ->
                // Write a valid WAV header with 100 samples instead of 12484
                val wrongBytes = 200
                wavFile.writeBytes(
                    ByteBuffer.allocate(44 + wrongBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put("RIFF".toByteArray()).putInt(wrongBytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
                        putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16)
                        put("data".toByteArray()).putInt(wrongBytes)
                    }.array()
                )
            }.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        }
        assertEquals(ReaderSaveStage.VALIDATE, badDecodedFrames.stage)
        assertEquals(ReaderSaveProblem.INVALID_ARTIFACT, badDecodedFrames.problem)
        assertEquals(existingWav, cache.find())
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

    @Test fun r746_mixedNumbersStayConsistentAcrossPlaySaveAndExcludeLegacyV3Cache() = temp { directory ->
        val cases = listOf(
            "Візьміть 1½ склянки води." to "Візьміть одна ціла одна друга склянки води.",
            "Маса 2½ кг." to "Маса дві цілі одна друга кілограма.",
            "2 ½ кг" to "дві цілі одна друга кілограма.",
            "Темп 3¾." to "Темп три цілі три четвертих.",
            "½" to "одна друга.",
            "¼" to "одна четверта.",
            "¾" to "три четвертих.",
            "⅓" to "одна третя.",
            "Частка 1/2." to "Частка один на два.",
            "Дата 22/08/2025." to "Дата двадцять другого серпня дві тисячі двадцять п'ятого року.",
        )
        val fractionBlocks = cases.mapIndexed { idx, (raw, _) ->
            ReaderBlock(idx, BlockType.PARAGRAPH, raw)
        }

        // Play segment preparation (same function used by ReaderApiV1)
        for ((raw, expected) in cases) {
            val segs = readerNarrationSegments(raw, maxPoints = 2000, stressify = { it })
            assertEquals(listOf(expected), segs)
            assertFalse("Residual fraction slash in $raw -> $segs", segs.any { '\u2044' in it || '/' in it })
        }

        // Save Audio request payload preparation (ReaderChapterJob)
        val request = ReaderChapterJob(
            chapterIndex = 3,
            blocks = fractionBlocks,
            speed = 1f,
            capabilities = caps,
            offline = offline,
            stressify = { it },
        )
        val payload = request.body.decodeToString()
        for ((_, expected) in cases) {
            assertTrue("Save payload missing expected text: $expected\n$payload", payload.contains(expected))
        }
        assertFalse("Save payload contains residual fraction slash", '\u2044' in payload)
        assertFalse("Save payload contains fused 1½ numerator", payload.contains("одинадцять"))

        // Prepared-audio cache identity excludes stale uk-reader-stress-v3 recordings
        assertEquals("uk-reader-stress-v4", READER_PREPARATION_REVISION)
        val currentCache = ReaderChapterCache(directory, "fixture_book", 3, origin, 1f, fractionBlocks)
        fun cachePrefixFor(revision: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                hash.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                hash.update(bytes)
            }
            add("reader-api-v1")
            add(READER_PREPARED_TEXT_MODE)
            add(revision)
            add(origin.address)
            add(1f.toString())
            for (block in currentCache.spoken) {
                add(block.index.toString())
                add(block.text)
            }
            return "fixture_book_ch3_${hash.digest().readerHex().take(40)}"
        }
        val ids = fractionBlocks.map { it.index }
        fun seedValidCache(prefix: String, tag: Char): File {
            val wav = File(directory, "$prefix${tag.toString().repeat(40)}.wav")
            val framesPerBlock = 240
            val dataBytes = ids.size * framesPerBlock * 2
            wav.writeBytes(
                ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(dataBytes + 36)
                    put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
                    putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16)
                    put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes)
                }.array()
            )
            val idxText = ids.mapIndexed { i, id -> "$id\t${i * framesPerBlock}\t$framesPerBlock\n" }.joinToString("")
            File(wav.path + ".idx").writeText(idxText)
            File(wav.path + ".ready").writeText("version=2\nsampleRate=24000\ndataBytes=$dataBytes\nblockCount=${ids.size}\n")
            assertNotNull("Seeded cache must be valid for OfflineAudioCache", OfflineAudioCache.validate(wav, ids))
            return wav
        }
        val stalePrefix = cachePrefixFor("uk-reader-stress-v3")
        val currentPrefix = cachePrefixFor("uk-reader-stress-v4")
        assertNotEquals(stalePrefix, currentPrefix)
        seedValidCache(stalePrefix, 'a')
        assertNull("Stale v3 Save cache must not match v4 lookup", currentCache.find())
        val freshWav = seedValidCache(currentPrefix, 'b')
        assertEquals("Current v4 Save cache must match v4 lookup", freshWav, currentCache.find())
    }

    @Test fun r747_decimalRangesStayConsistentAcrossPlayAndSavePreparation() {
        val cases = listOf(
            "Значення 1,5–2,5." to "Значення одна ціла п'ять десятих: дві цілі п'ять десятих.",
            "Значення 1.5-2.5." to "Значення одна ціла п'ять десятих: дві цілі п'ять десятих.",
            "У межах 0,25 — 0,75." to "У межах нуль цілих двадцять п'ять сотих: нуль цілих сімдесят п'ять сотих.",
            "0,5–2" to "нуль цілих п'ять десятих: два.",
            "2–2,50" to "два: дві цілі п'ятдесят сотих.",
            "10–20" to "десять: двадцять.",
        )
        val rangeBlocks = cases.mapIndexed { idx, (raw, _) ->
            ReaderBlock(idx, BlockType.PARAGRAPH, raw)
        }
        for ((raw, expected) in cases) {
            val segs = readerNarrationSegments(raw, maxPoints = 2000, stressify = { it })
            assertEquals(listOf(expected), segs)
            assertFalse("Split integer replaced decimal in $raw -> $segs", segs.any { "один," in it || "один." in it })
        }
        val request = ReaderChapterJob(
            chapterIndex = 4,
            blocks = rangeBlocks,
            speed = 1f,
            capabilities = caps,
            offline = offline,
            stressify = { it },
        )
        val payload = request.body.decodeToString()
        for ((_, expected) in cases) {
            assertTrue("Save payload missing expected decimal range: $expected\n$payload", payload.contains(expected))
        }
        assertFalse("Save payload contains split comma decimal", "один," in payload)
        assertFalse("Save payload contains split point decimal", "один." in payload)
    }

    @Test fun r753_clockTimeAndFollowingQuantityStaySeparateAcrossPlayAndSave() {
        val cases = listOf(
            "О 12:30 100 грн." to "О дванадцять годин тридцять хвилин сто гривень.",
            "О 12:30:15 100 учасників фінішували." to "О дванадцять годин тридцять хвилин п'ятнадцять секунд сто учасників фінішували.",
            "О 12:30 500 000 людей." to "О дванадцять годин тридцять хвилин п'ятсот тисяч людей.",
            "Переказ: 500 000 грн." to "Переказ: п'ятсот тисяч гривень.",
            "О 12:30 50 людей." to "О дванадцять годин тридцять хвилин п'ятдесят людей.",
        )
        val clockBlocks = cases.mapIndexed { idx, (raw, _) ->
            ReaderBlock(idx, BlockType.PARAGRAPH, raw)
        }
        for ((raw, expected) in cases) {
            val segs = readerNarrationSegments(raw, maxPoints = 2000, stressify = { it })
            assertEquals(listOf(expected), segs)
            assertFalse("Merged clock+quantity in $raw -> $segs", segs.any { "тридцять тисяч" in it || "п'ятнадцять тисяч" in it })
        }
        val request = ReaderChapterJob(
            chapterIndex = 5,
            blocks = clockBlocks,
            speed = 1f,
            capabilities = caps,
            offline = offline,
            stressify = { it },
        )
        val payload = request.body.decodeToString()
        for ((_, expected) in cases) {
            assertTrue("Save payload missing expected clock+quantity: $expected\n$payload", payload.contains(expected))
        }
        assertFalse("Save payload merged clock minute and amount", "тридцять тисяч" in payload)
    }

    private fun cache(directory: File, speed: Float = 1f, endpoint: ReaderOrigin = origin, source: List<ReaderBlock> = blocks) =
        ReaderChapterCache(directory, "fixture_book", 5, endpoint, speed, source)

    private fun temp(body: (File) -> Unit) {
        val directory = Files.createTempDirectory("reader-save-test").toFile()
        try { body(directory) } finally { directory.deleteRecursively() }
    }

    @Test
    fun saveConsumesServerEmittedTimingSidecarAndLoadsOnOfflineReopen() {
        val dir = Files.createTempDirectory("reader-save-timing").toFile()
        try {
            val cache = ReaderChapterCache(dir, "book-1", 5, origin, 1f, blocks)
            val dataBytes = 6242L * 4L
            val b0Len = blocks[0].text.length
            val fixture = Fixture(
                advertiseTimingSidecar = true,
                timingSidecarProvider = { gen ->
                    """
                    {
                      "version": 1,
                      "generation": "$gen",
                      "sampleRate": 24000,
                      "dataBytes": $dataBytes,
                      "blockCount": 2,
                      "textUnits": "utf16_prepared",
                      "blocks": [
                        {
                          "blockId": 0,
                          "granularity": "sentence",
                          "startFrame": 0,
                          "speechFrames": 2,
                          "spans": [
                            {"utf16Start": 0, "utf16End": $b0Len, "startFrame": 0, "endFrame": 2}
                          ]
                        },
                        {
                          "blockId": 2,
                          "granularity": "block",
                          "startFrame": 6242,
                          "speechFrames": 2,
                          "spans": []
                        }
                      ]
                    }
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                },
            )
            val published = testRenderer(fixture.client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            assertEquals(1, fixture.sidecarRequests)
            val sidecarFile = OfflineAudioCache.timingSidecarFileFor(published)
            assertTrue("Expected published timing sidecar beside WAV", sidecarFile.isFile)

            // Cold offline reopen binds generation from filename and resolves sentence span
            val reopened = requireNotNull(OfflineAudioCache.validate(published, listOf(0, 2)))
            val expectedGen = requireNotNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(published))
            val timing = requireNotNull(OfflineTimingSidecar.loadForValidatedChapter(reopened, cache.spoken, expectedGen))
            assertEquals(TimingCapability.TEXT_UNITS_UTF16_ORIGINAL, timing.textUnits)
            assertEquals(TimingGranularity.SENTENCE, timing.blocksById[0]!!.granularity)
            assertEquals(TimingGranularity.BLOCK, timing.blocksById[2]!!.granularity)

            val h0 = requireNotNull(PlaybackTimingResolver.resolveAtChapterFrame(reopened, timing, 1L))
            assertEquals(0, h0.blockId)
            assertEquals(blocks[0].text, blocks[0].text.substring(h0.wordStart!!, h0.wordEnd!!))
            // 260 ms trailing pause after block 0 -> null highlight
            val pauseH = requireNotNull(PlaybackTimingResolver.resolveAtChapterFrame(reopened, timing, 1000L))
            assertEquals(0, pauseH.blockId)
            assertNull(pauseH.wordStart)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveTolerates404TimingSidecarFromOldServer() {
        val dir = Files.createTempDirectory("reader-save-timing-404").toFile()
        try {
            val cache = ReaderChapterCache(dir, "book-1", 5, origin, 1f, blocks)
            val fixture = Fixture(advertiseTimingSidecar = true, timingSidecarProvider = { null })
            val published = testRenderer(fixture.client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            assertEquals(1, fixture.sidecarRequests)
            assertTrue(published.isFile)
            assertFalse(OfflineAudioCache.timingSidecarFileFor(published).exists())
            assertNotNull(OfflineAudioCache.validate(published, listOf(0, 2)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveDiscardsWrongGenerationTimingSidecarWithoutFailingAudio() {
        val dir = Files.createTempDirectory("reader-save-timing-badgen").toFile()
        try {
            val cache = ReaderChapterCache(dir, "book-1", 5, origin, 1f, blocks)
            val dataBytes = 6242L * 4L
            val fixture = Fixture(
                advertiseTimingSidecar = true,
                timingSidecarProvider = { _ ->
                    """
                    {
                      "version": 1,
                      "generation": "${"f".repeat(40)}",
                      "sampleRate": 24000,
                      "dataBytes": $dataBytes,
                      "blockCount": 2,
                      "textUnits": "utf16_original",
                      "blocks": [
                        {"blockId": 0, "granularity": "block", "startFrame": 0, "speechFrames": 2, "spans": []},
                        {"blockId": 2, "granularity": "block", "startFrame": 6242, "speechFrames": 2, "spans": []}
                      ]
                    }
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                },
            )
            val published = testRenderer(fixture.client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            assertEquals(1, fixture.sidecarRequests)
            assertTrue(published.isFile)
            assertFalse("Wrong-generation sidecar must be discarded", OfflineAudioCache.timingSidecarFileFor(published).exists())
            assertNotNull(OfflineAudioCache.validate(published, listOf(0, 2)))
        } finally {
            dir.deleteRecursively()
        }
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
        private val advertiseOpusOffline: Boolean = false,
        private val wrongOggDigest: Boolean = false,
        private val shortOggAlways: Boolean = false,
        private val corruptReadyManifestSha: Boolean = false,
        private val advertiseTimingSidecar: Boolean = false,
        private val timingSidecarProvider: ((generation: String) -> ByteArray?)? = null,
        private val onFirstPut: () -> Unit = {},
        private val opusPayload: ByteArray = "OggS-synthetic-compressed-chapter-payload".toByteArray(Charsets.UTF_8),
    ) {
        var discoveryRequests = 0
        var wavRequests = 0
        var oggRequests = 0
        var sidecarRequests = 0
        var deletes = 0
        val puts = mutableListOf<Pair<String, ByteArray>>()
        private var lastJobId = ""
        private var requestHash = ""
        private var requestedOpus = false
        private val opusBytes = opusPayload
        private val descriptor = """{"voice":"$voiceId","recipe":"fixture-recipe","backend":"cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le"}"""
        private val opusFields = if (advertiseOpusOffline)
            ""","audioFormats":["pcm_s16le","ogg_opus"],"opusProfile":{"codec":"opus","container":"ogg","channels":1,"inputSampleRate":24000,"outputSampleRate":48000,"bitrateBps":32000,"frameDurationMs":20,"timeline":"presentation_frames_after_preskip_excluding_end_padding"}"""
        else ""
        private val timingFields = if (advertiseTimingSidecar)
            ""","timing":{"version":1,"granularity":"sentence","coordinateSpace":"decoded_presentation_frames","textUnits":"utf16_original","sidecar":"chapter.wav.timing.v1.json"}"""
        else ""
        private val offlineDescriptor = if (offlineAvailable)
            """${descriptor.dropLast(1)},"cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":$blockLimit,"maxSegmentsPerBlock":16$opusFields$timingFields}"""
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
                private var cachedCode: Int? = null
                override fun getOutputStream() = sent
                override fun getResponseCode(): Int = cachedCode ?: computeResponseCode().also { cachedCode = it }
                private fun computeResponseCode(): Int {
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
                        requestedOpus = text.contains(""""audioFormat":"ogg_opus"""")
                        if (puts.size == 1) onFirstPut()
                        lastJobId = path.substringAfterLast('/')
                        requestHash = hash(request)
                        val fmtEcho = if (requestedOpus) ""","audioFormat":"ogg_opus"""" else ""
                        response = """{"id":"$lastJobId","recipe":"$serverRecipe","requestSha256":"$requestHash"$modeEcho$fmtEcho${voiceEcho(false)}}""".toByteArray()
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
                        val fmtEcho = if (requestedOpus) ""","audioFormat":"ogg_opus"""" else ""
                        response = """{"state":"$state","completedBlocks":$completed,"totalBlocks":2,"speed":$echoSpeed,"recipe":"$serverRecipe","requestSha256":"$requestHash","chapters":[{"id":${if (wrongChapter) 6 else 5},"ready":$ready}]$modeEcho$fmtEcho$failureField${voiceEcho(true)}}""".toByteArray()
                        return 200
                    }
                    assertTrue(path.contains("/chapters/5/"))
                    val requestedName = path.substringAfterLast('/')
                    if (requestedOpus && requestedName == "chapter.ogg") {
                        oggRequests++
                        expectedLength = opusBytes.size.toLong()
                        digest = if (wrongOggDigest) "0".repeat(64) else hash(opusBytes)
                        response = if (shortOggAlways) opusBytes.copyOf(10) else opusBytes
                        mediaType = "audio/ogg"
                        return 200
                    }
                    if (requestedName == TimingCapability.DEFAULT_SIDECAR_NAME) {
                        sidecarRequests++
                        val generation = hash("$serverRecipe:$requestHash:$lastJobId".toByteArray(Charsets.UTF_8)).take(40)
                        val sidecarBytes = timingSidecarProvider?.invoke(generation)
                        if (sidecarBytes == null) {
                            response = """{"error":"not_found"}""".toByteArray()
                            mediaType = "application/json"
                            return 404
                        }
                        expectedLength = sidecarBytes.size.toLong()
                        digest = hash(sidecarBytes)
                        response = sidecarBytes
                        mediaType = "application/json"
                        return 200
                    }
                    val artifact = ReaderChapterArtifact.entries.single { it.nameOnServer == requestedName }
                    val bytes = when {
                        wrongBlock && artifact == ReaderChapterArtifact.INDEX -> "0\t0\t2\n3\t6242\t2\n".toByteArray()
                        requestedOpus && artifact == ReaderChapterArtifact.READY -> {
                            val idxBytes = artifactBytes(ReaderChapterArtifact.INDEX)
                            val oggSha = if (corruptReadyManifestSha) "f".repeat(64) else hash(opusBytes)
                            (String(artifactBytes(ReaderChapterArtifact.READY)) +
                                "audioFormat=ogg_opus\naudioFile=chapter.ogg\naudioBytes=${opusBytes.size}\n" +
                                "audioSha256=$oggSha\nindexBytes=${idxBytes.size}\nindexSha256=${hash(idxBytes)}\npreSkip48k=312\n")
                                .toByteArray(Charsets.UTF_8)
                        }
                        else -> artifactBytes(artifact)
                    }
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

    @Test
    fun r663_saveAudioUpgradesSingleVoiceSupertonicToMixed48kOpusOnMeteredDataSaver() {
        val nativeSupertonicLive = ReaderVoice(
            voice = "supertonic-3-f1",
            recipe = "supertonic-44k-r1",
            backend = "ort-cpu",
            sampleRate = 44100,
            acceptsPreparedText = true,
            model = "supertonic-3",
            supportsOggOpus = false,
        )
        val nativeSupertonicOffline = ReaderOfflineVoice(
            voice = nativeSupertonicLive,
            cacheVersion = 1,
            pauseMs = 300,
            maxRequestBytes = 2_000_000,
            maxChapters = 8,
            maxBlocksPerChapter = 500,
            maxSegmentsPerBlock = 32,
        )
        val mixedSupertonic48k = ReaderVoice(
            voice = "supertonic-3-f1",
            recipe = "supertonic-48k-r1",
            backend = "ort-cpu",
            sampleRate = 48000,
            acceptsPreparedText = true,
            model = "supertonic-3",
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 48000),
        )
        val adaptiveCat = ReaderAdaptiveCatalog(
            offlineRecipe = "adaptive-44k-r1",
            live = mapOf("supertonic-3-f1" to nativeSupertonicLive),
            offline = mapOf("supertonic-3-f1" to nativeSupertonicLive),
        )
        val mixedCat = ReaderAdaptiveCatalog(
            offlineRecipe = "mixed-48k-r1",
            live = mapOf("supertonic-3-f1" to mixedSupertonic48k),
            offline = mapOf("supertonic-3-f1" to mixedSupertonic48k),
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = nativeSupertonicLive,
            offline = nativeSupertonicOffline,
            adaptive = adaptiveCat,
            mixedVoices = mixedCat,
        )
        val nativePlan = adaptiveCat.choices()!!.plan(List(3) { "supertonic-3-f1" })!!

        // 1. Metered Data Saver + Opus decoder + 48 kHz mixed offline profile -> upgrades to 48 kHz Opus mixed plan
        val upgraded = resolveOfflineAdaptivePlanForTransport(
            capabilities = caps,
            offline = nativeSupertonicOffline,
            adaptivePlan = nativePlan,
            flashSr = null,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.METERED,
            deviceHasOpusDecoder = true,
        )
        assertNotNull(upgraded)
        assertEquals(48000, upgraded!!.offlineRate)
        assertEquals("mixed-48k-r1", upgraded.offlineRecipe)
        assertEquals("supertonic-48k-r1", upgraded.offlineRecipes.first())

        // 2. Unmetered Wi-Fi keeps native 44.1 kHz plan unchanged
        val wifiPlan = resolveOfflineAdaptivePlanForTransport(
            capabilities = caps,
            offline = nativeSupertonicOffline,
            adaptivePlan = nativePlan,
            flashSr = null,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.UNMETERED_WIFI,
            deviceHasOpusDecoder = true,
        )
        assertEquals(nativePlan, wifiPlan)

        // 3. Missing Opus decoder keeps native plan (so caller blocks with OPUS_DATA_SAVER_BLOCKED)
        val noDecoder = resolveOfflineAdaptivePlanForTransport(
            capabilities = caps,
            offline = nativeSupertonicOffline,
            adaptivePlan = nativePlan,
            flashSr = null,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.METERED,
            deviceHasOpusDecoder = false,
        )
        assertEquals(nativePlan, noDecoder)

        // 4. Server without mixed offline Opus profile keeps native plan
        val noMixedCaps = caps.copy(mixedVoices = null)
        val noMixed = resolveOfflineAdaptivePlanForTransport(
            capabilities = noMixedCaps,
            offline = nativeSupertonicOffline,
            adaptivePlan = nativePlan,
            flashSr = null,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.METERED,
            deviceHasOpusDecoder = true,
        )
        assertEquals(nativePlan, noMixed)

        // 5. Default adaptive narration voice mapping (narrator=Богдан 84, system=Дарина 78, dialogue=Лада 3)
        val remoteDefaults = com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(
            narrator = null,
            group = listOf("holos-uk-speaker0", "holos-uk", "holos-uk-speaker3", "holos-uk-speaker78"),
        )
        assertEquals(listOf("holos-uk", "holos-uk-speaker78", "holos-uk-speaker3"), remoteDefaults)

        val localVoices = listOf("Speaker_0", "Speaker_3", "Speaker_78", "Speaker_84")
        assertEquals(
            "Speaker_84",
            com.holos.reader.tts.AdaptiveVoiceRouter.resolveVoice(
                role = com.holos.reader.tts.VoiceRole.NARRATOR,
                selectedVoice = null,
                adaptiveVoicesEnabled = true,
                systemVoice = null,
                dialogueVoice = null,
                availableVoices = localVoices,
            ),
        )
        assertEquals(
            "Speaker_78",
            com.holos.reader.tts.AdaptiveVoiceRouter.resolveVoice(
                role = com.holos.reader.tts.VoiceRole.SYSTEM,
                selectedVoice = null,
                adaptiveVoicesEnabled = true,
                systemVoice = null,
                dialogueVoice = null,
                availableVoices = localVoices,
            ),
        )
        assertEquals(
            "Speaker_3",
            com.holos.reader.tts.AdaptiveVoiceRouter.resolveVoice(
                role = com.holos.reader.tts.VoiceRole.DIALOGUE,
                selectedVoice = null,
                adaptiveVoicesEnabled = true,
                systemVoice = null,
                dialogueVoice = null,
                availableVoices = localVoices,
            ),
        )
    }

    @Test
    fun r809_opusDecodeToWavClassifiesStorageFaultsAndPreservesNonStorageErrors() = temp { directory ->
        val oggFile = File(directory, "chapter.ogg")
        val twoSecOpus = buildSyntheticOggOpus(preSkip48k = 0, packetFrames48k = 960, packetCount = 100)
        oggFile.writeBytes(twoSecOpus)

        // Control 1: Normal 2s mono 24 kHz output produces exact 96,044-byte RIFF/WAVE file.
        val goodWav = File(directory, "good.wav")
        val summary = OggOpusLiveDecoder.decodeToWavFileWithSeams(
            oggFile = oggFile,
            wavFile = goodWav,
            targetSampleRate = 24_000,
            cancel = ReaderRequestCancellation(),
            createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
        )
        assertEquals(48_000L, summary.emittedTargetFrames)
        assertEquals(96_044L, goodWav.length())
        val header = goodWav.readBytes().copyOf(44)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals(96_036, bb.getInt(4))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        assertEquals(96_000, bb.getInt(40))

        // Control 2: Actual directory destination open fails with ReaderLocalStorageException(FileNotFoundException).
        val dirDest = File(directory, "dir-dest").apply { mkdirs() }
        val openDirErr = assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = dirDest,
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
            )
        }
        assertTrue(openDirErr.cause is FileNotFoundException)

        // Control 3: Actual Linux /dev/full ENOSPC fault throws ReaderLocalStorageException.
        val devFull = File("/dev/full")
        if (devFull.exists() && devFull.canWrite()) {
            val enospcErr = assertThrows(ReaderLocalStorageException::class.java) {
                OggOpusLiveDecoder.decodeToWavFileWithSeams(
                    oggFile = oggFile,
                    wavFile = devFull,
                    targetSampleRate = 24_000,
                    cancel = ReaderRequestCancellation(),
                    createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                )
            }
            assertTrue(enospcErr.cause is IOException)
        }

        // Control 4: Invalid Ogg capture pattern stays plain IOException (not storage).
        val badOgg = File(directory, "bad.ogg").apply { writeBytes("NOPE-not-an-ogg-stream".toByteArray(Charsets.US_ASCII)) }
        val badOggErr = assertThrows(IOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = badOgg,
                wavFile = File(directory, "bad.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
            )
        }
        assertFalse(badOggErr is ReaderLocalStorageException)

        // Control 5: Cancel during demux stays InterruptedIOException.
        var cancelledFlag = false
        val cancel = ReaderRequestCancellation { cancelledFlag }
        var decodedPackets = 0
        assertThrows(InterruptedIOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "cancel.wav"),
                targetSampleRate = 24_000,
                cancel = cancel,
                createPacketDecoder = {
                    DeterministicOpusPacketDecoder(960) {
                        if (++decodedPackets == 2) cancelledFlag = true
                    }
                },
            )
        }

        // Boundary seam checks: every single destination failure wraps as ReaderLocalStorageException.
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "open-fail.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { throw IOException("open denied") },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "pcm-write-fail-1.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { FaultingOutputStream(failOnWriteCall = 1) },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "pcm-write-fail-flush.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { FaultingOutputStream(failOnWriteCall = 2) },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "flush-fail.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { FaultingOutputStream(failOnFlush = true) },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "close-fail.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { FaultingOutputStream(failOnClose = true) },
            )
        }
        val headerBaseWav = File(directory, "header-base.wav")
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = headerBaseWav,
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openHeaderWriter = { throw IOException("header open failed") },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = headerBaseWav,
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openHeaderWriter = { FaultingHeaderWriter(failOnSeek = true) },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = headerBaseWav,
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openHeaderWriter = { FaultingHeaderWriter(failOnWrite = true) },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = headerBaseWav,
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openHeaderWriter = { FaultingHeaderWriter(failOnSync = true) },
            )
        }
        assertThrows(ReaderLocalStorageException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = headerBaseWav,
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openHeaderWriter = { FaultingHeaderWriter(failOnClose = true) },
            )
        }

        // Primary non-storage errors are preserved even when output close() also fails with ENOSPC.
        var cancelCloseFlag = false
        val cancelWithCloseFault = ReaderRequestCancellation { cancelCloseFlag }
        var cancelPackets = 0
        val preservedCancel = assertThrows(InterruptedIOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "cancel-close.wav"),
                targetSampleRate = 24_000,
                cancel = cancelWithCloseFault,
                createPacketDecoder = {
                    DeterministicOpusPacketDecoder(960) {
                        if (++cancelPackets == 2) cancelCloseFlag = true
                    }
                },
                openOutput = { FaultingOutputStream(failOnFlush = true, failOnClose = true) },
            )
        }
        assertEquals(1, preservedCancel.suppressed.size)

        val preservedMalformed = assertThrows(IOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = badOgg,
                wavFile = File(directory, "malformed-close.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { FaultingOutputStream(failOnFlush = true, failOnClose = true) },
            )
        }
        assertFalse(preservedMalformed is ReaderLocalStorageException)
        assertEquals(1, preservedMalformed.suppressed.size)

        val preservedCodec = assertThrows(IOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "codec-close.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = {
                    DeterministicOpusPacketDecoder(960) { throw IOException("simulated codec failure") }
                },
                openOutput = { FaultingOutputStream(failOnFlush = true, failOnClose = true) },
            )
        }
        assertFalse(preservedCodec is ReaderLocalStorageException)
        assertEquals("simulated codec failure", preservedCodec.message)
        assertEquals(1, preservedCodec.suppressed.size)

        val preservedSizeLimit = assertThrows(IOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "size-limit.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                openOutput = { FaultingOutputStream(failOnFlush = true, failOnClose = true) },
                maxDataBytes = 4_096L,
            )
        }
        assertFalse(preservedSizeLimit is ReaderLocalStorageException)
        assertEquals("Decoded WAV exceeds chapter size limit", preservedSizeLimit.message)
        assertEquals(1, preservedSizeLimit.suppressed.size)

        val preservedEmpty = assertThrows(IOException::class.java) {
            OggOpusLiveDecoder.decodeToWavFileWithSeams(
                oggFile = oggFile,
                wavFile = File(directory, "zero-frames.wav"),
                targetSampleRate = 24_000,
                cancel = ReaderRequestCancellation(),
                createPacketDecoder = { DeterministicOpusPacketDecoder(0) },
            )
        }
        assertFalse(preservedEmpty is ReaderLocalStorageException)
    }

    @Test
    fun r809_renderMapsRealOpusWriterStorageFaultsToLocalizedStorageAdviceAndCleansStaging() = temp { directory ->
        val cache = cache(directory)
        val existingWav = testRenderer(Fixture().client()).render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
        val twoSecOpus = buildSyntheticOggOpus(preSkip48k = 0, packetFrames48k = 960, packetCount = 100)

        fun assertNoStagingDirs() {
            val remaining = directory.listFiles().orEmpty().filter { it.name.startsWith(".reader-audio-") }
            assertTrue("Expected staging dirs removed, found: ${remaining.map { it.name }}", remaining.isEmpty())
        }

        fun renderWith(
            fixture: Fixture,
            cancel: ReaderRequestCancellation = ReaderRequestCancellation(),
            decode: (File, File, Int, ReaderRequestCancellation) -> Unit,
        ) = ReaderChapterRender(
            api = fixture.client(),
            transportPolicy = { LiveTransportPolicy.DATA_SAVER },
            isMeteredNetwork = { true },
            deviceHasOpusDecoder = { true },
            decodeOggToWav = decode,
            stressify = { it },
        ).render(cache, cancel, { true }) { _, _, _ -> }

        // 1. Actual directory-open fault -> STORAGE + EN/UK local free-space advice.
        val dirFailure = assertThrows(ReaderSaveException::class.java) {
            renderWith(Fixture(advertiseOpusOffline = true, opusPayload = twoSecOpus)) { ogg, wav, rate, cancel ->
                wav.mkdirs()
                OggOpusLiveDecoder.decodeToWavFileWithSeams(
                    oggFile = ogg,
                    wavFile = wav,
                    targetSampleRate = rate,
                    cancel = cancel,
                    createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                )
            }
        }
        assertEquals(ReaderSaveStage.VALIDATE, dirFailure.stage)
        assertEquals(ReaderSaveProblem.STORAGE, dirFailure.problem)
        assertEquals("Could not write the audio. Check free storage.", formatRemoteSaveErrorMessage(true, dirFailure))
        assertEquals("Не вдалося записати аудіо. Перевірте вільне місце.", formatRemoteSaveErrorMessage(false, dirFailure))
        assertEquals(existingWav, cache.find())
        assertNoStagingDirs()

        // 2. Actual Linux /dev/full ENOSPC fault -> STORAGE + EN/UK local free-space advice.
        val devFull = File("/dev/full")
        if (devFull.exists() && devFull.canWrite()) {
            val fullFailure = assertThrows(ReaderSaveException::class.java) {
                renderWith(Fixture(advertiseOpusOffline = true, opusPayload = twoSecOpus)) { ogg, _, rate, cancel ->
                    OggOpusLiveDecoder.decodeToWavFileWithSeams(
                        oggFile = ogg,
                        wavFile = devFull,
                        targetSampleRate = rate,
                        cancel = cancel,
                        createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                    )
                }
            }
            assertEquals(ReaderSaveStage.VALIDATE, fullFailure.stage)
            assertEquals(ReaderSaveProblem.STORAGE, fullFailure.problem)
            assertEquals("Could not write the audio. Check free storage.", formatRemoteSaveErrorMessage(true, fullFailure))
            assertEquals("Не вдалося записати аудіо. Перевірте вільне місце.", formatRemoteSaveErrorMessage(false, fullFailure))
            assertEquals(existingWav, cache.find())
            assertNoStagingDirs()
        }

        // 3. Invalid Ogg capture pattern -> INVALID_ARTIFACT (validation message preserved).
        val invalidOgg = "NOPE-not-an-ogg-stream".toByteArray(Charsets.US_ASCII)
        val invalidFailure = assertThrows(ReaderSaveException::class.java) {
            renderWith(Fixture(advertiseOpusOffline = true, opusPayload = invalidOgg)) { ogg, wav, rate, cancel ->
                OggOpusLiveDecoder.decodeToWavFileWithSeams(
                    oggFile = ogg,
                    wavFile = wav,
                    targetSampleRate = rate,
                    cancel = cancel,
                    createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                )
            }
        }
        assertEquals(ReaderSaveStage.VALIDATE, invalidFailure.stage)
        assertEquals(ReaderSaveProblem.INVALID_ARTIFACT, invalidFailure.problem)
        assertEquals(
            "The downloaded audio did not pass validation. Try saving again.",
            formatRemoteSaveErrorMessage(true, invalidFailure),
        )
        assertEquals(
            "Не вдалося перевірити отримане аудіо. Повторіть збереження.",
            formatRemoteSaveErrorMessage(false, invalidFailure),
        )
        assertEquals(existingWav, cache.find())
        assertNoStagingDirs()

        // 4. Mid-demux cancellation -> InterruptedIOException.
        var midCancelFlag = false
        val cancel = ReaderRequestCancellation { midCancelFlag }
        var packets = 0
        assertThrows(InterruptedIOException::class.java) {
            renderWith(Fixture(advertiseOpusOffline = true, opusPayload = twoSecOpus), cancel) { ogg, wav, rate, c ->
                OggOpusLiveDecoder.decodeToWavFileWithSeams(
                    oggFile = ogg,
                    wavFile = wav,
                    targetSampleRate = rate,
                    cancel = c,
                    createPacketDecoder = {
                        DeterministicOpusPacketDecoder(960) {
                            if (++packets == 2) midCancelFlag = true
                        }
                    },
                )
            }
        }
        assertEquals(existingWav, cache.find())
        assertNoStagingDirs()

        // 5. Decoded-size limit -> INVALID_ARTIFACT.
        val limitFailure = assertThrows(ReaderSaveException::class.java) {
            renderWith(Fixture(advertiseOpusOffline = true, opusPayload = twoSecOpus)) { ogg, wav, rate, c ->
                OggOpusLiveDecoder.decodeToWavFileWithSeams(
                    oggFile = ogg,
                    wavFile = wav,
                    targetSampleRate = rate,
                    cancel = c,
                    createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                    maxDataBytes = 4_096L,
                )
            }
        }
        assertEquals(ReaderSaveStage.VALIDATE, limitFailure.stage)
        assertEquals(ReaderSaveProblem.INVALID_ARTIFACT, limitFailure.problem)
        assertEquals(existingWav, cache.find())
        assertNoStagingDirs()
    }

    private fun buildSyntheticOggOpus(
        preSkip48k: Int,
        packetFrames48k: Int,
        packetCount: Int,
    ): ByteArray {
        fun oggPage(headerType: Int, granule: Long, payload: ByteArray): ByteArray {
            val out = ByteArray(27 + 1 + payload.size)
            "OggS".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
            out[4] = 0
            out[5] = headerType.toByte()
            for (i in 0 until 8) out[6 + i] = ((granule ushr (8 * i)) and 0xFFL).toByte()
            out[26] = 1
            out[27] = payload.size.toByte()
            payload.copyInto(out, 28)
            return out
        }
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = 1
        head[10] = (preSkip48k and 0xFF).toByte()
        head[11] = ((preSkip48k ushr 8) and 0xFF).toByte()
        head[12] = (24_000 and 0xFF).toByte()
        head[13] = ((24_000 ushr 8) and 0xFF).toByte()
        val out = ByteArrayOutputStream()
        out.write(oggPage(0x02, 0L, head))
        out.write(oggPage(0x00, 0L, "OpusTags\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        var granule = 0L
        for (i in 1..packetCount) {
            granule += packetFrames48k
            val headerType = if (i == packetCount) 0x04 else 0x00
            val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(i).array()
            out.write(oggPage(headerType, granule, payload))
        }
        return out.toByteArray()
    }

    private class DeterministicOpusPacketDecoder(
        private val framesPerPacket48k: Int,
        private val onPacket: (Int) -> Unit = {},
    ) : OpusPacketDecoder {
        private var seen = 0

        override fun configureAndStart(opusHead: ByteArray) = Unit

        override fun decodePacket(
            packet: ByteArray,
            cancel: ReaderRequestCancellation,
            onPcm48kBytes: (ByteArray, Int) -> Unit,
        ) {
            cancel.check()
            onPacket(seen++)
            val bytes = ByteArray(framesPerPacket48k * 2)
            for (i in 0 until framesPerPacket48k) {
                val sample = (((i + seen * 17) % 200) - 100) * 16
                bytes[i * 2] = (sample and 0xFF).toByte()
                bytes[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
            onPcm48kBytes(bytes, bytes.size)
        }

        override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
            cancel.check()
        }

        override fun close() = Unit
    }

    private class FaultingOutputStream(
        private val failOnWriteCall: Int = -1,
        private val failOnFlush: Boolean = false,
        private val failOnClose: Boolean = false,
    ) : OutputStream() {
        private var writes = 0

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            writes++
            if (failOnWriteCall > 0 && writes == failOnWriteCall) {
                throw IOException("simulated output write failure")
            }
        }

        override fun flush() {
            if (failOnFlush) throw IOException("simulated output flush failure")
        }

        override fun close() {
            if (failOnClose) throw IOException("simulated output close failure")
        }
    }

    private class FaultingHeaderWriter(
        private val failOnSeek: Boolean = false,
        private val failOnWrite: Boolean = false,
        private val failOnSync: Boolean = false,
        private val failOnClose: Boolean = false,
    ) : OggOpusLiveDecoder.WavHeaderWriter {
        override fun seek(position: Long) {
            if (failOnSeek) throw IOException("simulated header seek failure")
        }

        override fun write(bytes: ByteArray) {
            if (failOnWrite) throw IOException("simulated header write failure")
        }

        override fun sync() {
            if (failOnSync) throw IOException("simulated header sync failure")
        }

        override fun close() {
            if (failOnClose) throw IOException("simulated header close failure")
        }
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()
}
