package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.RemoteLiveBlockRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Local counted RFC 3533/7845 Ogg Opus fault-recovery fixture (#152):
 * - Serves real Ogg Opus pages decoded to PCM (`onPcm` frames > 0), then aborts/corrupts mid-stream (`post-start`).
 * - Verifies `fail-before-audio` control, metered `FORCE_OPUS_DATA_SAVER` zero-PCM-retry invariant,
 *   bounded Opus-only recovery without duplicating/skipping frames, block ordering, and generation/cancel safety.
 */
class ReaderOpusPostStartRecoveryTest {
    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")
    private val opusVoice = ReaderVoice(
        voice = "holos-uk",
        recipe = "holos-fp32-speaker84-r1",
        backend = "ort-cpu",
        sampleRate = 24_000,
        acceptsPreparedText = true,
        supportsOggOpus = true,
        opusProfile = ReaderOpusProfile(),
    )
    private val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = opusVoice, offline = null)

    @Test
    fun postStartTruncatedOggStreamRecoversWithOpusOnlyWithoutDuplicatingOrSkippingFrames() {
        val preSkip = 312
        val packetFrames48k = 960
        val packets = listOf(1, 2, 3, 4) // 4 * 960 = 3840 48kHz samples; after 312 preSkip -> 3528 48kHz -> 1764 24kHz frames
        val fullStream = buildOggOpusStream(preSkip, packetFrames48k, packets)
        val truncatedAfterPage2 = buildOggOpusStream(preSkip, packetFrames48k, packets.take(2), includeEos = false) +
            byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte()) // truncated page 3 header

        val expectedPcm = decodeReferencePcm24k(fullStream)
        assertTrue("Expected reference fixture to emit real PCM frames", expectedPcm.size == 1764)

        for ((policy, metered) in listOf(
            LiveTransportPolicy.DATA_SAVER to true,
            LiveTransportPolicy.DATA_SAVER to false,
            LiveTransportPolicy.AUTOMATIC to true,
        )) {
            val fixture = CountedServerFixture(
                listOf(
                    CountedReply.opus(truncatedAfterPage2),
                    CountedReply.opus(fullStream),
                ),
            )
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
                connect = fixture::open,
            )
            val emitted = ArrayList<Float>()
            val stats = mutableListOf<Pair<LiveAudioFormat, Long>>()
            val delivered = api.streamBlock(
                capabilities = caps,
                text = "Перше речення для перевірки відновлення потоку.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = policy,
                isMeteredNetwork = { metered },
                deviceHasOpusDecoder = { true },
                onTransportStats = { fmt, bytes -> stats.add(fmt to bytes) },
                onPcm = { chunk -> chunk.forEach(emitted::add) },
            )
            assertTrue(delivered)
            assertEquals("Expected initial Opus attempt + 1 bounded Opus retry", 2, fixture.opusRequests)
            assertEquals("Must never issue a PCM retry after audio started", 0, fixture.pcmRequests)
            assertEquals(expectedPcm.size, emitted.size)
            assertArrayEquals(expectedPcm, emitted.toFloatArray(), 1e-6f)
            assertEquals(listOf(LiveAudioFormat.OGG_OPUS to fullStream.size.toLong()), stats)
            assertTrue(fixture.allClosed())
        }
    }

    @Test
    fun postStartCorruptOggPageNeverIssuesPcmRetryAndFailsCleanlyWhenExhausted() {
        val preSkip = 312
        val packetFrames48k = 960
        val corruptAfterPage2 = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2), includeEos = false) +
            "CORRUPT_OGG_PAGE_BYTES_1234567890".toByteArray(Charsets.US_ASCII)

        for ((policy, metered) in listOf(
            LiveTransportPolicy.DATA_SAVER to true,
            LiveTransportPolicy.DATA_SAVER to false,
            LiveTransportPolicy.AUTOMATIC to true,
        )) {
            val fixture = CountedServerFixture(
                listOf(
                    CountedReply.opus(corruptAfterPage2),
                    CountedReply.opus(corruptAfterPage2),
                ),
            )
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
                connect = fixture::open,
            )
            var emittedFrames = 0
            val error = assertThrows(ReaderApiException::class.java) {
                api.streamBlock(
                    capabilities = caps,
                    text = "Пошкоджений потік після старту аудіо.",
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = { true },
                    maySendText = { true },
                    liveTransportPolicy = policy,
                    isMeteredNetwork = { metered },
                    deviceHasOpusDecoder = { true },
                    onPcm = { emittedFrames += it.size },
                )
            }
            assertEquals(ReaderApiProblem.OPUS_STREAM_INTERRUPTED, error.problem)
            assertTrue("Must have emitted real PCM frames before post-start fault", emittedFrames > 0)
            assertEquals(1 + ReaderApiV1.MAX_OPUS_POST_START_RETRIES, fixture.opusRequests)
            assertEquals("Must never fall back to PCM on post-start fault", 0, fixture.pcmRequests)
            assertTrue(fixture.allClosed())
        }
    }

    @Test
    fun postStartValidButShortRetryFailsInsteadOfSilentlyDroppingTail() {
        val preSkip = 312
        val packetFrames48k = 960
        // Attempt 1 decodes 2 packets ((2*960 - 312) / 2 = 804 frames @ 24kHz) before mid-stream truncation.
        val truncatedAfterPage2 = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2), includeEos = false) +
            byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte())
        // Retry returns a valid Ogg Opus stream with EOS that only decodes 1 packet (324 frames < skipFrames=804).
        val validShortRetry = buildOggOpusStream(preSkip, packetFrames48k, listOf(1), includeEos = true)

        for ((policy, metered) in listOf(
            LiveTransportPolicy.DATA_SAVER to true,
            LiveTransportPolicy.DATA_SAVER to false,
            LiveTransportPolicy.AUTOMATIC to true,
        )) {
            val fixture = CountedServerFixture(
                listOf(
                    CountedReply.opus(truncatedAfterPage2),
                    CountedReply.opus(validShortRetry),
                ),
            )
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
                connect = fixture::open,
            )
            var emittedFrames = 0
            val error = assertThrows(ReaderApiException::class.java) {
                api.streamBlock(
                    capabilities = caps,
                    text = "Коротка повторна відповідь не повинна вважатися успіхом.",
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = { true },
                    maySendText = { true },
                    liveTransportPolicy = policy,
                    isMeteredNetwork = { metered },
                    deviceHasOpusDecoder = { true },
                    onPcm = { emittedFrames += it.size },
                )
            }
            assertEquals(ReaderApiProblem.OPUS_STREAM_INTERRUPTED, error.problem)
            assertEquals("Expected only attempt-1 frames to be emitted", 804, emittedFrames)
            assertEquals(1 + ReaderApiV1.MAX_OPUS_POST_START_RETRIES, fixture.opusRequests)
            assertEquals("Must never fall back to PCM on short post-start retry", 0, fixture.pcmRequests)
            assertTrue(fixture.allClosed())
        }
    }

    @Test
    fun failBeforeAudioControlRespectsMeteredDataSaverAndAllowsUnmeteredFallback() {
        val invalidHeadOnly = oggPage(0x02, 0L, "NotOpusHead1234567890".toByteArray(Charsets.US_ASCII))
        val pcmPayload = byteArrayOf(10, 0, 20, 0, 30, 0, 40, 0)

        // Metered + FORCE_OPUS_DATA_SAVER -> OPUS_DATA_SAVER_BLOCKED, zero PCM requests
        run {
            val fixture = CountedServerFixture(listOf(CountedReply.opus(invalidHeadOnly)))
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                connect = fixture::open,
            )
            var emitted = 0
            val error = assertThrows(ReaderApiException::class.java) {
                api.streamBlock(
                    capabilities = caps,
                    text = "Контрольний тест до першого аудіо.",
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = { true },
                    maySendText = { true },
                    liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                    isMeteredNetwork = { true },
                    deviceHasOpusDecoder = { true },
                    onPcm = { emitted += it.size },
                )
            }
            assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, error.problem)
            assertEquals(1, fixture.opusRequests)
            assertEquals(0, fixture.pcmRequests)
            assertEquals(0, emitted)
            assertTrue(fixture.allClosed())
        }

        // Unmetered + DATA_SAVER and Metered + AUTOMATIC -> PCM fallback allowed
        for ((policy, metered) in listOf(
            LiveTransportPolicy.DATA_SAVER to false,
            LiveTransportPolicy.AUTOMATIC to true,
        )) {
            val fixture = CountedServerFixture(
                listOf(
                    CountedReply.opus(invalidHeadOnly),
                    CountedReply.pcm(pcmPayload),
                ),
            )
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(960) },
                connect = fixture::open,
            )
            val emitted = ArrayList<Float>()
            val delivered = api.streamBlock(
                capabilities = caps,
                text = "Контрольний тест із дозволеним переходом на PCM.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = policy,
                isMeteredNetwork = { metered },
                deviceHasOpusDecoder = { true },
                onPcm = { it.forEach(emitted::add) },
            )
            assertTrue(delivered)
            assertEquals(1, fixture.opusRequests)
            assertEquals(1, fixture.pcmRequests)
            assertEquals(4, emitted.size)
            assertTrue(fixture.allClosed())
        }
    }

    @Test
    fun multiBlockRunnerPreservesExactBlockOrderingOnPostStartRecoveryAndCleanFailureBoundary() {
        val preSkip = 312
        val packetFrames48k = 960
        val block0Opus = buildOggOpusStream(preSkip, packetFrames48k, listOf(10, 11))
        val block1OpusFull = buildOggOpusStream(preSkip, packetFrames48k, listOf(20, 21, 22, 23))
        val block1OpusTrunc = buildOggOpusStream(preSkip, packetFrames48k, listOf(20, 21), includeEos = false) +
            byteArrayOf('O'.code.toByte(), 'g'.code.toByte())
        val block2Opus = buildOggOpusStream(preSkip, packetFrames48k, listOf(30, 31))
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Перший блок тексту."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Другий блок тексту."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Третій блок тексту."),
        )

        // Subcase A: B1 suffers post-start truncation and recovers cleanly via bounded Opus retry
        run {
            val fixture = CountedServerFixture(
                listOf(
                    CountedReply.opus(block0Opus),
                    CountedReply.opus(block1OpusTrunc),
                    CountedReply.opus(block1OpusFull),
                    CountedReply.opus(block2Opus),
                ),
            )
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
                connect = fixture::open,
            )
            val completedBlocks = mutableListOf<Int>()
            val framesPerBlock = linkedMapOf<Int, MutableList<Float>>()
            var chapterEnded = false
            val gen = 1L
            val cancel = ReaderRequestCancellation()
            RemoteLiveBlockRunner.run(
                generation = gen,
                isCurrent = { it == gen },
                consentStillCurrent = { true },
                cancel = cancel,
                blocks = blocks,
                startIdx = 0,
                sampleRate = 24_000,
                abLoopBounds = { -1 to -1 },
                streamBlock = { _, block, feed, setPauseMs ->
                    api.streamBlock(
                        capabilities = caps,
                        text = block.text,
                        speed = 1.0f,
                        cancel = cancel,
                        stressify = { it },
                        awaitPlayback = { true },
                        maySendText = { true },
                        onPacedPause = setPauseMs,
                        liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                        isMeteredNetwork = { true },
                        deviceHasOpusDecoder = { true },
                        onPcm = feed,
                    )
                },
                onAudio = { idx, pcm ->
                    framesPerBlock.getOrPut(idx) { ArrayList() }.addAll(pcm.toList())
                },
                onBlockComplete = { idx, _, _ -> completedBlocks.add(idx) },
                onChapterEnd = { chapterEnded = true },
            )
            assertEquals(listOf(0, 1, 2), completedBlocks)
            assertTrue(chapterEnded)
            assertEquals(4, fixture.opusRequests)
            assertEquals(0, fixture.pcmRequests)
            assertArrayEquals(decodeReferencePcm24k(block0Opus), framesPerBlock.getValue(0).toFloatArray(), 1e-6f)
            assertArrayEquals(decodeReferencePcm24k(block1OpusFull), framesPerBlock.getValue(1).toFloatArray(), 1e-6f)
            assertArrayEquals(decodeReferencePcm24k(block2Opus), framesPerBlock.getValue(2).toFloatArray(), 1e-6f)
        }

        // Subcase B: B1 fails persistently post-start -> B0 committed, B1 not duplicated/completed, B2 never requested
        run {
            val fixture = CountedServerFixture(
                listOf(
                    CountedReply.opus(block0Opus),
                    CountedReply.opus(block1OpusTrunc),
                    CountedReply.opus(block1OpusTrunc),
                ),
            )
            val api = ReaderApiV1(
                origin = origin,
                token = null,
                createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
                connect = fixture::open,
            )
            val completedBlocks = mutableListOf<Int>()
            var chapterEnded = false
            val gen = 1L
            val cancel = ReaderRequestCancellation()
            val error = assertThrows(ReaderApiException::class.java) {
                RemoteLiveBlockRunner.run(
                    generation = gen,
                    isCurrent = { it == gen },
                    consentStillCurrent = { true },
                    cancel = cancel,
                    blocks = blocks,
                    startIdx = 0,
                    sampleRate = 24_000,
                    abLoopBounds = { -1 to -1 },
                    streamBlock = { _, block, feed, setPauseMs ->
                        api.streamBlock(
                            capabilities = caps,
                            text = block.text,
                            speed = 1.0f,
                            cancel = cancel,
                            stressify = { it },
                            awaitPlayback = { true },
                            maySendText = { true },
                            onPacedPause = setPauseMs,
                            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                            isMeteredNetwork = { true },
                            deviceHasOpusDecoder = { true },
                            onPcm = feed,
                        )
                    },
                    onAudio = { _, _ -> },
                    onBlockComplete = { idx, _, _ -> completedBlocks.add(idx) },
                    onChapterEnd = { chapterEnded = true },
                )
            }
            assertEquals(ReaderApiProblem.OPUS_STREAM_INTERRUPTED, error.problem)
            assertEquals(listOf(0), completedBlocks)
            assertFalse(chapterEnded)
            assertEquals(3, fixture.opusRequests)
            assertEquals(0, fixture.pcmRequests)
        }
    }

    @Test
    fun generationAdvanceAndCancellationDropStaleGenerationWithoutRetryOrBlockLeak() {
        val preSkip = 312
        val packetFrames48k = 960
        val block0Opus = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2))
        val block1OpusTrunc = buildOggOpusStream(preSkip, packetFrames48k, listOf(3, 4), includeEos = false) +
            byteArrayOf('O'.code.toByte(), 'g'.code.toByte())
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Перший блок."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Другий блок переривається перемоткою."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Третій блок не має запускатися."),
        )

        val activeGeneration = AtomicLong(1L)
        val staleGen = 1L
        val cancel = ReaderRequestCancellation { activeGeneration.get() != staleGen }
        val fixture = CountedServerFixture(
            listOf(
                CountedReply.opus(block0Opus),
                CountedReply.opus(block1OpusTrunc),
            ),
        )
        val api = ReaderApiV1(
            origin = origin,
            token = null,
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
            connect = fixture::open,
        )
        val completedBlocks = mutableListOf<Int>()
        val audioBlocksAfterSeek = mutableListOf<Int>()
        var chapterEnded = false
        var seekTriggered = false

        assertThrows(InterruptedIOException::class.java) {
            RemoteLiveBlockRunner.run(
                generation = staleGen,
                isCurrent = { g -> activeGeneration.get() == g },
                consentStillCurrent = { true },
                cancel = cancel,
                blocks = blocks,
                startIdx = 0,
                sampleRate = 24_000,
                abLoopBounds = { -1 to -1 },
                streamBlock = { _, block, feed, setPauseMs ->
                    api.streamBlock(
                        capabilities = caps,
                        text = block.text,
                        speed = 1.0f,
                        cancel = cancel,
                        stressify = { it },
                        awaitPlayback = { activeGeneration.get() == staleGen },
                        maySendText = { true },
                        onPacedPause = setPauseMs,
                        liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                        isMeteredNetwork = { true },
                        deviceHasOpusDecoder = { true },
                        onPcm = { chunk ->
                            feed(chunk)
                            // Simulate user seek/stop advancing generation mid-block on block 1
                            if (block.index == 1 && !seekTriggered) {
                                seekTriggered = true
                                activeGeneration.incrementAndGet()
                            }
                        },
                    )
                },
                onAudio = { idx, _ ->
                    if (seekTriggered) audioBlocksAfterSeek.add(idx)
                },
                onBlockComplete = { idx, _, _ -> completedBlocks.add(idx) },
                onChapterEnd = { chapterEnded = true },
            )
        }
        assertTrue(seekTriggered)
        assertEquals(listOf(0), completedBlocks)
        assertTrue("No stale audio may be emitted after generation advances", audioBlocksAfterSeek.isEmpty())
        assertFalse(chapterEnded)
        assertEquals("Stale generation must not issue a post-start retry or start block 2", 2, fixture.opusRequests)
        assertEquals(0, fixture.pcmRequests)
        assertTrue(fixture.allClosed())
    }

    @Test
    fun meteredPcmOnlyUnderDataSaverBlocksZeroPostsUntilExplicitConsentThenRunsOnlyPermittedOperation() {
        val pcmOnlyVoice = opusVoice.copy(supportsOggOpus = false, opusProfile = null)
        val pcmOnlyCaps = ReaderCapabilities(maxTextCodePoints = 2000, live = pcmOnlyVoice, offline = null)
        val pcmBytes = ByteArray(240 * 2) { i -> if (i % 2 == 0) 0x10 else 0x01 }

        // 1. Chapter Play: deny/cancel (allowMeteredPcmFallback = false) -> 0 synth POSTs
        val playFixture = CountedServerFixture(listOf(CountedReply.pcm(pcmBytes)))
        val playApi = ReaderApiV1(origin = origin, token = null, connect = playFixture::open)
        val blockedPlay = assertThrows(ReaderApiException::class.java) {
            playApi.streamBlock(
                capabilities = pcmOnlyCaps,
                text = "Перший абзац розділу.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                allowMeteredPcmFallback = false,
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, blockedPlay.problem)
        assertEquals(0, playFixture.opusRequests)
        assertEquals(0, playFixture.pcmRequests)

        // Accept consent for chapter Play once -> exactly 1 PCM POST runs and discloses approved metered fallback
        var playTransport: EffectiveLiveTransport? = null
        var playFrames = 0
        assertTrue(
            playApi.streamBlock(
                capabilities = pcmOnlyCaps,
                text = "Перший абзац розділу.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                allowMeteredPcmFallback = true,
                onEffectiveTransport = { playTransport = it },
                onPcm = { playFrames += it.size },
            ),
        )
        assertEquals(0, playFixture.opusRequests)
        assertEquals(1, playFixture.pcmRequests)
        assertEquals(240, playFrames)
        assertEquals(LiveAudioFormat.PCM_S16LE, playTransport?.format)
        assertTrue(playTransport?.fellBackToPcm == true)
        assertTrue(playTransport?.userApprovedMeteredFallback == true)

        // 2. Voice preview remains independently blocked (0 synth POSTs) until explicitly consented for preview
        val previewFixture = CountedServerFixture(listOf(CountedReply.pcm(pcmBytes)))
        val previewApi = ReaderApiV1(origin = origin, token = null, connect = previewFixture::open)
        val blockedPreview = assertThrows(ReaderApiException::class.java) {
            previewApi.streamBlock(
                capabilities = pcmOnlyCaps,
                text = "Зразок голосу для перевірки.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                allowMeteredPcmFallback = false,
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, blockedPreview.problem)
        assertEquals(0, previewFixture.opusRequests)
        assertEquals(0, previewFixture.pcmRequests)

        // Accept consent for preview -> exactly 1 PCM POST runs
        var previewTransport: EffectiveLiveTransport? = null
        assertTrue(
            previewApi.streamBlock(
                capabilities = pcmOnlyCaps,
                text = "Зразок голосу для перевірки.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                allowMeteredPcmFallback = true,
                onEffectiveTransport = { previewTransport = it },
                onPcm = {},
            ),
        )
        assertEquals(0, previewFixture.opusRequests)
        assertEquals(1, previewFixture.pcmRequests)
        assertTrue(previewTransport?.userApprovedMeteredFallback == true)
    }

    @Test
    fun perVoiceLimitedServerSeparatesOpusVoiceFromPcmOnlyVoiceUnderDataSaverAndAutomatic() {
        val opusStream = buildOggOpusStream(312, 960, listOf(1, 2))
        val pcmBytes = ByteArray(240 * 2) { i -> if (i % 2 == 0) 0x20 else 0x02 }
        val voiceA = opusVoice.copy(voice = "voice-a", supportsOggOpus = true)
        val voiceB = opusVoice.copy(voice = "voice-b", supportsOggOpus = false, opusProfile = null)

        val capsA = ReaderCapabilities(maxTextCodePoints = 2000, live = voiceA, offline = null)
        val capsB = ReaderCapabilities(maxTextCodePoints = 2000, live = voiceB, offline = null)

        // Voice A (Opus-capable) streams Opus under metered DATA_SAVER
        val fixtureA = CountedServerFixture(listOf(CountedReply.opus(opusStream)))
        val apiA = ReaderApiV1(
            origin = origin, token = null,
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(960) },
            connect = fixtureA::open,
        )
        var transportA: EffectiveLiveTransport? = null
        assertTrue(
            apiA.streamBlock(
                capabilities = capsA, text = "Голос А.", speed = 1.0f, cancel = ReaderRequestCancellation(),
                stressify = { it }, awaitPlayback = { true }, maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                onEffectiveTransport = { transportA = it },
                onPcm = {},
            ),
        )
        assertEquals(1, fixtureA.opusRequests)
        assertEquals(0, fixtureA.pcmRequests)
        assertEquals(LiveAudioFormat.OGG_OPUS, transportA?.format)

        // Voice B (PCM-only) under metered DATA_SAVER blocks with 0 synth POSTs
        val fixtureB = CountedServerFixture(listOf(CountedReply.pcm(pcmBytes)))
        val apiB = ReaderApiV1(origin = origin, token = null, connect = fixtureB::open)
        val blockedB = assertThrows(ReaderApiException::class.java) {
            apiB.streamBlock(
                capabilities = capsB, text = "Голос Б.", speed = 1.0f, cancel = ReaderRequestCancellation(),
                stressify = { it }, awaitPlayback = { true }, maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, blockedB.problem)
        assertEquals(0, fixtureB.opusRequests)
        assertEquals(0, fixtureB.pcmRequests)

        // Voice B under metered AUTOMATIC falls back to PCM and discloses fellBackToPcm = true
        var transportB: EffectiveLiveTransport? = null
        assertTrue(
            apiB.streamBlock(
                capabilities = capsB, text = "Голос Б.", speed = 1.0f, cancel = ReaderRequestCancellation(),
                stressify = { it }, awaitPlayback = { true }, maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                onEffectiveTransport = { transportB = it },
                onPcm = {},
            ),
        )
        assertEquals(0, fixtureB.opusRequests)
        assertEquals(1, fixtureB.pcmRequests)
        assertEquals(LiveAudioFormat.PCM_S16LE, transportB?.format)
        assertTrue(transportB?.fellBackToPcm == true)
    }

    @Test
    fun networkCostSwitchDuringPlaybackHandsOffAtPassageBoundaryWithZeroReplayOrOmittedFrames() {
        val preSkip = 312
        val packetFrames48k = 960
        val opusStream = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2, 3))
        val expectedOpusPcm = decodeReferencePcm24k(opusStream)
        val pcmSamples0 = FloatArray(600) { i -> ((i % 40) - 20) / 100f }
        val pcmSamples2 = FloatArray(720) { i -> ((i % 50) - 25) / 100f }
        fun floatsToPcm16(samples: FloatArray): ByteArray {
            val out = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val s = (samples[i] * 32768f).toInt().coerceIn(-32768, 32767)
                out[i * 2] = (s and 0xFF).toByte()
                out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            }
            return out
        }

        val fixture = CountedServerFixture(
            listOf(
                CountedReply.pcm(floatsToPcm16(pcmSamples0)),
                CountedReply.opus(opusStream),
                CountedReply.pcm(floatsToPcm16(pcmSamples2)),
            ),
        )
        val api = ReaderApiV1(
            origin = origin,
            token = null,
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
            connect = fixture::open,
        )
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац на Wi-Fi."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Другий абзац на мобільній мережі."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Третій абзац знову на Wi-Fi."),
        )
        var currentCost = NetworkCost.UNMETERED_WIFI
        val transports = mutableListOf<EffectiveLiveTransport>()
        val framesByBlock = linkedMapOf<Int, MutableList<Float>>()
        val completed = mutableListOf<Pair<Int, Long>>()

        RemoteLiveBlockRunner.run(
            generation = 1L,
            isCurrent = { true },
            consentStillCurrent = { true },
            cancel = ReaderRequestCancellation(),
            blocks = blocks,
            startIdx = 0,
            sampleRate = 24_000,
            abLoopBounds = { -1 to -1 },
            streamBlock = { _, block, feed, setPauseMs ->
                api.streamBlock(
                    capabilities = caps,
                    text = block.text,
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = { true },
                    maySendText = { true },
                    onPacedPause = setPauseMs,
                    liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                    networkCost = { currentCost },
                    deviceHasOpusDecoder = { true },
                    onEffectiveTransport = { transports.add(it) },
                    onPcm = { chunk ->
                        feed(chunk)
                        // Switch network cost mid-block 0 -> must NOT disrupt block 0, takes effect at block 1 boundary.
                        if (block.index == 0) currentCost = NetworkCost.METERED
                        // Switch back to Wi-Fi mid-block 1 -> takes effect at block 2 boundary.
                        if (block.index == 1) currentCost = NetworkCost.UNMETERED_WIFI
                    },
                )
            },
            onAudio = { idx, samples ->
                framesByBlock.getOrPut(idx) { ArrayList() }.addAll(samples.toList())
            },
            onBlockComplete = { idx, speechFrames, _ ->
                completed.add(idx to speechFrames)
            },
            onChapterEnd = {},
        )

        assertEquals(2, fixture.pcmRequests)
        assertEquals(1, fixture.opusRequests)
        assertEquals(
            listOf(LiveAudioFormat.PCM_S16LE, LiveAudioFormat.OGG_OPUS, LiveAudioFormat.PCM_S16LE),
            transports.map { it.format },
        )
        assertEquals(
            listOf(0 to pcmSamples0.size.toLong(), 1 to expectedOpusPcm.size.toLong(), 2 to pcmSamples2.size.toLong()),
            completed,
        )
        assertArrayEquals(expectedOpusPcm, framesByBlock.getValue(1).take(expectedOpusPcm.size).toFloatArray(), 1e-6f)
        assertTrue(fixture.allClosed())
    }
    // --- Local RFC 3533/7845 Ogg Opus fixture helpers ---

    private fun decodeReferencePcm24k(oggBytes: ByteArray): FloatArray {
        val out = ArrayList<Float>()
        OggOpusLiveDecoder.decodeStream(
            input = ByteArrayInputStream(oggBytes),
            targetSampleRate = 24_000,
            cancel = ReaderRequestCancellation(),
            createPacketDecoder = { DeterministicOpusPacketDecoder(960) },
            onPcm = { chunk -> chunk.forEach(out::add) },
        )
        return out.toFloatArray()
    }

    private fun buildOggOpusStream(
        preSkip48k: Int,
        packetFrames48k: Int,
        packetIds: List<Int>,
        includeEos: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(oggPage(headerType = 0x02, granule = 0L, payload = buildOpusHead(preSkip48k, 24_000)))
        out.write(oggPage(headerType = 0x00, granule = 0L, payload = "OpusTags\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        var granule = 0L
        for ((idx, id) in packetIds.withIndex()) {
            granule += packetFrames48k
            val isLast = idx == packetIds.lastIndex
            val headerType = if (includeEos && isLast) 0x04 else 0x00
            val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(id).array()
            out.write(oggPage(headerType = headerType, granule = granule, payload = payload))
        }
        return out.toByteArray()
    }

    private fun buildOpusHead(preSkip48k: Int, inputSampleRate: Int): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1 // version
        head[9] = 1 // mono
        head[10] = (preSkip48k and 0xFF).toByte()
        head[11] = ((preSkip48k ushr 8) and 0xFF).toByte()
        head[12] = (inputSampleRate and 0xFF).toByte()
        head[13] = ((inputSampleRate ushr 8) and 0xFF).toByte()
        head[14] = ((inputSampleRate ushr 16) and 0xFF).toByte()
        head[15] = ((inputSampleRate ushr 24) and 0xFF).toByte()
        return head
    }

    private fun oggPage(headerType: Int, granule: Long, payload: ByteArray): ByteArray {
        require(payload.size < 255)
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

    /** Deterministic in-process Opus packet decoder producing distinct 48 kHz mono PCM16LE per packet ID. */
    private class DeterministicOpusPacketDecoder(private val framesPerPacket48k: Int) : OpusPacketDecoder {
        private var configured = false

        override fun configureAndStart(opusHead: ByteArray) {
            configured = true
        }

        override fun decodePacket(
            packet: ByteArray,
            cancel: ReaderRequestCancellation,
            onPcm48kBytes: (ByteArray, Int) -> Unit,
        ) {
            if (!configured) throw IOException("Decoder not configured")
            cancel.check()
            if (packet.size < 4) throw IOException("Invalid fixture Opus packet")
            val id = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).int
            val pcmBytes = ByteArray(framesPerPacket48k * 2)
            for (i in 0 until framesPerPacket48k) {
                val sample = (((id * 1000) + i) % 24_000).toShort()
                pcmBytes[i * 2] = (sample.toInt() and 0xFF).toByte()
                pcmBytes[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
            }
            onPcm48kBytes(pcmBytes, pcmBytes.size)
        }

        override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
            cancel.check()
        }

        override fun close() {
            configured = false
        }
    }

    private class CountedServerFixture(private val replies: List<CountedReply>) {
        private var index = 0
        private val opened = mutableListOf<CountedReply>()
        val opusRequests: Int get() = opened.count { it.sent.toString("UTF-8").contains(""""audioFormat":"ogg_opus"""") }
        val pcmRequests: Int get() = opened.count { !it.sent.toString("UTF-8").contains(""""audioFormat":"ogg_opus"""") }
        fun allClosed(): Boolean = opened.all { it.closed }

        fun open(@Suppress("UNUSED_PARAMETER") uri: URI): HttpsURLConnection {
            val reply = replies.getOrElse(index++) { error("Unexpected extra request #$index") }
            opened.add(reply)
            return reply
        }
    }

    @Test
    fun postStartOpusRecoveryPreservesAuthenticationAndRecipeChangedErrors() {
        val preSkip = 312
        val packetFrames48k = 960
        val truncated = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2), includeEos = false) +
            byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte())

        val authFixture = CountedServerFixture(
            listOf(
                CountedReply.opus(truncated),
                CountedReply.error(401, """{"error":"unauthorized"}"""),
            ),
        )
        val authApi = ReaderApiV1(
            origin = origin,
            token = "tok",
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
            connect = authFixture::open,
        )
        val authEx = assertThrows(ReaderApiException::class.java) {
            authApi.streamBlock(
                capabilities = caps,
                text = "Перевірка збереження 401 після часткового Opus.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                isMeteredNetwork = { true },
                deviceHasOpusDecoder = { true },
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.AUTHENTICATION, authEx.problem)
        assertEquals(401, authEx.httpStatus)
        assertEquals(2, authFixture.opusRequests)
        assertEquals(0, authFixture.pcmRequests)

        val recipeFixture = CountedServerFixture(
            listOf(
                CountedReply.opus(truncated),
                CountedReply.error(412, """{"error":"recipe_changed"}"""),
            ),
        )
        val recipeApi = ReaderApiV1(
            origin = origin,
            token = "tok",
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
            connect = recipeFixture::open,
        )
        val recipeEx = assertThrows(ReaderApiException::class.java) {
            recipeApi.streamBlock(
                capabilities = caps,
                text = "Перевірка збереження 412 після часткового Opus.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                isMeteredNetwork = { true },
                deviceHasOpusDecoder = { true },
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, recipeEx.problem)
        assertEquals(412, recipeEx.httpStatus)
        assertEquals(2, recipeFixture.opusRequests)
        assertEquals(0, recipeFixture.pcmRequests)
    }

    @Test
    fun emptyGateway503WithRetryAfterRetriesForBothOpusAndPcmWhileNamedNonSynthesisBusyDoesNot() {
        val preSkip = 312
        val packetFrames48k = 960
        val fullOpus = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2))
        val opusFixture = CountedServerFixture(
            listOf(
                CountedReply.error(503, "", retryAfter = "1"),
                CountedReply.opus(fullOpus),
            ),
        )
        val opusApi = ReaderApiV1(
            origin = origin,
            token = null,
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
            connect = opusFixture::open,
        )
        assertTrue(
            opusApi.streamBlock(
                capabilities = caps,
                text = "Перевірка 503 Retry-After для Opus.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                isMeteredNetwork = { true },
                deviceHasOpusDecoder = { true },
                onPcm = {},
            ),
        )
        assertEquals(2, opusFixture.opusRequests)

        val pcmVoice = opusVoice.copy(supportsOggOpus = false)
        val pcmCaps = ReaderCapabilities(maxTextCodePoints = 2000, live = pcmVoice, offline = null)
        val pcmBytes = ByteArray(160) { 1 }
        val pcmFixture = CountedServerFixture(
            listOf(
                CountedReply.error(503, "", retryAfter = "1"),
                CountedReply.pcm(pcmBytes),
            ),
        )
        val pcmApi = ReaderApiV1(origin = origin, token = null, connect = pcmFixture::open)
        assertTrue(
            pcmApi.streamBlock(
                capabilities = pcmCaps,
                text = "Перевірка 503 Retry-After для PCM.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                isMeteredNetwork = { false },
                deviceHasOpusDecoder = { false },
                onPcm = {},
            ),
        )
        assertEquals(2, pcmFixture.pcmRequests)

        val namedBusyFixture = CountedServerFixture(
            listOf(
                CountedReply.error(503, """{"error":"contextual_busy"}""", retryAfter = "1"),
            ),
        )
        val namedBusyApi = ReaderApiV1(origin = origin, token = null, connect = namedBusyFixture::open)
        val busyEx = assertThrows(ReaderApiException::class.java) {
            namedBusyApi.streamBlock(
                capabilities = pcmCaps,
                text = "Іменована 503 помилка не повинна повторюватись.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                isMeteredNetwork = { false },
                deviceHasOpusDecoder = { false },
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.BUSY, busyEx.problem)
        assertEquals("contextual_busy", busyEx.errorCode)
        assertEquals(1, namedBusyFixture.pcmRequests)
    }

    @Test
    fun postStartOpusAndPcmRecoveryHoldWhilePlaybackIsPaused() {
        val preSkip = 312
        val packetFrames48k = 960
        val fullOpus = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2, 3, 4))
        val truncatedOpus = buildOggOpusStream(preSkip, packetFrames48k, listOf(1, 2), includeEos = false) +
            byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte())

        val opusPauseEntered = CountDownLatch(1)
        val opusReleasePause = CountDownLatch(1)
        val opusRequestsBeforeResume = AtomicInteger(0)
        val opusFixture = CountedServerFixture(
            listOf(
                CountedReply.opus(truncatedOpus),
                CountedReply.opus(fullOpus),
            ),
        )
        val opusApi = ReaderApiV1(
            origin = origin,
            token = null,
            createOpusPacketDecoder = { DeterministicOpusPacketDecoder(packetFrames48k) },
            connect = opusFixture::open,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pausedAfterStart = AtomicBoolean(false)
            val future = executor.submit<Boolean> {
                opusApi.streamBlock(
                    capabilities = caps,
                    text = "Пауза під час відновлення Opus.",
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = {
                        if (pausedAfterStart.get()) {
                            opusPauseEntered.countDown()
                            opusReleasePause.await(5, TimeUnit.SECONDS)
                        }
                        true
                    },
                    maySendText = { true },
                    liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                    isMeteredNetwork = { true },
                    deviceHasOpusDecoder = { true },
                    onPcm = { pausedAfterStart.set(true) },
                )
            }
            assertTrue("Expected Opus recovery to block on awaitPlayback", opusPauseEntered.await(5, TimeUnit.SECONDS))
            opusRequestsBeforeResume.set(opusFixture.opusRequests)
            assertEquals("Must not send Opus retry while paused", 1, opusRequestsBeforeResume.get())
            opusReleasePause.countDown()
            assertTrue(future.get(5, TimeUnit.SECONDS))
            assertEquals(2, opusFixture.opusRequests)

            // PCM post-start interruption also holds on awaitPlayback while paused
            val pcmVoice = opusVoice.copy(supportsOggOpus = false)
            val pcmCaps = ReaderCapabilities(maxTextCodePoints = 2000, live = pcmVoice, offline = null)
            val pcmPauseEntered = CountDownLatch(1)
            val pcmReleasePause = CountDownLatch(1)
            val pcmPausedAfterStart = AtomicBoolean(false)
            val pcmFixture = CountedServerFixture(
                listOf(
                    CountedReply.truncatedPcm(ByteArray(160) { 2 }, declaredBytes = 320),
                    CountedReply.pcm(ByteArray(320) { 2 }),
                ),
            )
            val pcmApi = ReaderApiV1(origin = origin, token = null, connect = pcmFixture::open)
            val pcmFuture = executor.submit<Boolean> {
                pcmApi.streamBlock(
                    capabilities = pcmCaps,
                    text = "Пауза під час відновлення PCM.",
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = {
                        if (pcmPausedAfterStart.get()) {
                            pcmPauseEntered.countDown()
                            pcmReleasePause.await(5, TimeUnit.SECONDS)
                        }
                        true
                    },
                    maySendText = { true },
                    liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                    isMeteredNetwork = { false },
                    deviceHasOpusDecoder = { false },
                    onPcm = { pcmPausedAfterStart.set(true) },
                )
            }
            assertTrue("Expected PCM recovery to block on awaitPlayback", pcmPauseEntered.await(5, TimeUnit.SECONDS))
            assertEquals("Must not send PCM retry while paused", 1, pcmFixture.pcmRequests)
            pcmReleasePause.countDown()
            assertTrue(pcmFuture.get(5, TimeUnit.SECONDS))
            assertEquals(2, pcmFixture.pcmRequests)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun http422MapsAdaptiveAudioAddonAndNoSpeechErrorCodes() {
        val pcmVoice = opusVoice.copy(supportsOggOpus = false)
        val pcmCaps = ReaderCapabilities(maxTextCodePoints = 2000, live = pcmVoice, offline = null)
        val cases = listOf(
            "adaptive_voice_unavailable" to ReaderApiProblem.ADAPTIVE_UNAVAILABLE,
            "audio_addon_unavailable" to ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE,
            "no_speech" to ReaderApiProblem.NO_SPEECH,
            "unknown_422_code" to ReaderApiProblem.SERVER,
        )
        for ((code, expectedProblem) in cases) {
            val fixture = CountedServerFixture(
                listOf(CountedReply.error(422, """{"error":"$code"}""")),
            )
            val api = ReaderApiV1(origin = origin, token = null, connect = fixture::open)
            val ex = assertThrows(ReaderApiException::class.java) {
                api.streamBlock(
                    capabilities = pcmCaps,
                    text = "Перевірка мапінгу 422.",
                    speed = 1.0f,
                    cancel = ReaderRequestCancellation(),
                    stressify = { it },
                    awaitPlayback = { true },
                    maySendText = { true },
                    liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                    isMeteredNetwork = { false },
                    deviceHasOpusDecoder = { false },
                    onPcm = {},
                )
            }
            assertEquals("Expected $expectedProblem for $code", expectedProblem, ex.problem)
            assertEquals(422, ex.httpStatus)
            assertEquals(code, ex.errorCode)
        }
    }

    private class CountedReply(
        private val code: Int,
        private val mime: String,
        private val audioFormat: String,
        private val payload: ByteArray,
        private val retryAfter: String? = null,
        private val declaredLength: Long? = null,
    ) : HttpsURLConnection(URI("https://reader.example.test/v1/synthesize").toURL()) {
        val sent = ByteArrayOutputStream()
        var closed = false

        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getResponseCode(): Int = code
        override fun getOutputStream() = sent
        override fun getInputStream(): InputStream =
            if (code >= 400) throw IOException("HTTP $code") else ByteArrayInputStream(payload)
        override fun getErrorStream(): InputStream? =
            if (code >= 400) ByteArrayInputStream(payload) else null
        override fun getContentLengthLong(): Long =
            declaredLength ?: if (audioFormat == "pcm_s16le") payload.size.toLong() else -1L
        override fun getHeaderField(name: String?): String? = when (name?.lowercase()) {
            "content-type" -> mime
            "retry-after" -> retryAfter
            "x-holos-text-mode" -> READER_PREPARED_TEXT_MODE
            "x-holos-audio-format" -> audioFormat
            "x-holos-sample-rate" -> "24000"
            "x-holos-channels" -> "1"
            "x-holos-recipe" -> "holos-fp32-speaker84-r1"
            else -> null
        }

        companion object {
            fun opus(bytes: ByteArray) = CountedReply(200, "audio/ogg; codecs=opus", "ogg_opus", bytes)
            fun pcm(bytes: ByteArray) = CountedReply(200, "audio/pcm", "pcm_s16le", bytes)
            fun truncatedPcm(bytes: ByteArray, declaredBytes: Long) =
                CountedReply(200, "audio/pcm", "pcm_s16le", bytes, declaredLength = declaredBytes)
            fun error(code: Int, body: String, retryAfter: String? = null) =
                CountedReply(code, "application/json", "", body.toByteArray(Charsets.UTF_8), retryAfter = retryAfter)
        }
    }
}
