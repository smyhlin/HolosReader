package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.tts.FlashSrOnnx
import com.holos.tts.UkrainianEmotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Deterministic JVM verification for #432:
 * - Preserves asynchronous Emotion Pacing prefetch & look-ahead in the FlashSR pipelined producer.
 * - Accounts for enhanced 48 kHz PCM, passthrough PCM, and paragraph pauses once in
 *   [GenerationCounters.producedFrames] as each enters the playable queue.
 * - Enforces the 4-second 48 kHz reserve gate for cold Emotion initialization and generation fencing.
 */
class FlashSrPipelineEmotionTest {

    private val stressifier = UkrainianStressifier(null, null, null)

    private val chapterBlocks = listOf(
        ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац звучить спокійно і рівно."),
        ReaderBlock(1, BlockType.FOOTNOTE, "Примітка редактора: архівне посилання."),
        ReaderBlock(2, BlockType.PARAGRAPH, "Другий абзац готує слухача до подій."),
        ReaderBlock(3, BlockType.PARAGRAPH, "— Третій абзац має виразну діалогову репліку! — сказала Олена. [СИСТЕМА: ОК]"),
        ReaderBlock(4, BlockType.PARAGRAPH, "Четвертий абзац підхоплює передбачене прискорення."),
        ReaderBlock(5, BlockType.PARAGRAPH, "П'ятий абзац завершує розділ."),
    )

    private class FakeHolosRuntime(
        override val sampleRate: Int = 24_000,
        override val voices: List<String> = listOf("lada", "mykyta"),
        private val chunksPerUtterance: Int = 2,
        private val chunkSamples: Int = 12_000,
        private val perChunkDelayMs: Long = 0L,
    ) : HolosSpeechRuntime {
        override val cacheRevision: String = "fake-holos"
        val recordedSpeeds = CopyOnWriteArrayList<Pair<String?, Float>>()

        override fun encode(phonemes: String, voice: String?, custom: FloatArray?, speed: Float): HolosUtterance {
            recordedSpeeds += voice to speed
            return HolosUtterance { cancelled, onChunk ->
                for (c in 0 until chunksPerUtterance) {
                    if (cancelled()) return@HolosUtterance
                    if (perChunkDelayMs > 0L) Thread.sleep(perChunkDelayMs)
                    if (cancelled()) return@HolosUtterance
                    onChunk(FloatArray(chunkSamples) { i -> ((c * 100 + i) % 50) / 500f })
                }
            }
        }

        override fun close() = Unit
    }

    private class FakeSupertonicRuntime(
        override val sampleRate: Int = 44_100,
        override val voices: List<String> = listOf("M2"),
        private val samplesPerSentence: Int = 8_820,
    ) : SupertonicSpeechRuntime {
        val recordedSpeeds = CopyOnWriteArrayList<Pair<String?, Float>>()

        override fun synthesize(
            text: String,
            lang: String,
            voice: String?,
            speed: Float,
            steps: Int,
            isCancelled: () -> Boolean,
        ): FloatArray {
            recordedSpeeds += voice to speed
            return FloatArray(samplesPerSentence) { i -> (i % 40) / 400f }
        }

        override fun close() = Unit
    }

    private fun deterministicEnhance(extended: FloatArray, dry: FloatArray): FloatArray =
        FloatArray(dry.size) { i -> dry[i] + (extended[i / 2] * 0.02f) }

    @Test
    fun warmClassifierPrefetchesAndAppliesPacingWhileAccountingEnhancedPassthroughAndPausesOnce() {
        val holosRuntime = FakeHolosRuntime(chunksPerUtterance = 2, chunkSamples = 12_000)
        val supertonicRuntime = FakeSupertonicRuntime(samplesPerSentence = 8_820)
        val holosEngine = HolosTtsEngine.Holos(TtsModelId.HOLOS_FP32, holosRuntime)
        val supertonicEngine = HolosTtsEngine.Supertonic(supertonicRuntime)
        val altPool = EngineLeasePool<HolosTtsEngine>()
        val supertonicLease = checkNotNull(altPool.acquire("st3") { supertonicEngine })

        try {
            val plan = AdaptiveVoicePlan(
                enabled = true,
                narrator = "lada",
                system = "M2",
                dialogue = "mykyta",
                assignments = mapOf(
                    VoiceRole.NARRATOR to AdaptiveVoicePlan.Assignment(TtsModelId.HOLOS_FP32, "lada"),
                    VoiceRole.DIALOGUE to AdaptiveVoicePlan.Assignment(TtsModelId.HOLOS_FP32, "mykyta"),
                    VoiceRole.SYSTEM to AdaptiveVoicePlan.Assignment(TtsModelId.SUPERTONIC_3, "M2"),
                ),
            )
            val roleEngines = AdaptiveEngineSet(holosEngine, plan, mapOf(TtsModelId.SUPERTONIC_3 to supertonicLease))
            val counters = GenerationCounters()
            val producedDeltas = AtomicLong(0L)
            val packets = CopyOnWriteArrayList<PlaybackPacket>()
            val decisions = mutableMapOf<Int, Int?>()
            val classifiedTexts = CopyOnWriteArrayList<String>()
            val cancel = AtomicBoolean(false)

            // Synchronous warm executor ensures prefetch finishes deterministically before later blocks read it.
            val pacing = LiveEmotionPacing(
                executor = Executor { it.run() },
                cancelled = { cancel.get() },
                isWarm = { true },
                canStartColdInit = { true },
            ) { text ->
                classifiedTexts += text
                UkrainianEmotion.JOY
            }

            val pipeline = LiveProducerLoop.createPipelinedStream(
                inputRate = 24_000,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                isCurrent = { !cancel.get() },
                enhanceWithDry = ::deterministicEnhance,
                counters = counters,
                onProducedDelta = { producedDeltas.addAndGet(it) },
                offerPacket = { packets += it },
            )

            val allowed = NarrationPlan.spokenBlockIds(chapterBlocks).toHashSet()
            assertFalse(1 in allowed)

            LiveProducerLoop.runPipelined(
                blocks = chapterBlocks,
                startIdx = 0,
                allowedSpokenIds = allowed,
                engine = holosEngine,
                stressifier = stressifier,
                voicePlan = plan,
                roleEngines = roleEngines,
                customDir = null,
                speed = 1.0f,
                supertonicEnglishPronunciation = false,
                supertonicSteps = 5,
                flashSr = null,
                flashSrPipeline = pipeline,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                bookLanguage = "uk",
                liveEmotion = pacing,
                abLoopBounds = { -1 to -1 },
                clearAbLoop = {},
                isCurrent = { !cancel.get() },
                cancelled = cancel,
                counters = counters,
                onEmotionDecision = { blockIdx, emotionId, _, _, _ -> decisions[blockIdx] = emotionId },
                offerPacket = { packets += it },
                onNoSpeechProduced = {},
            )
            pipeline.close()
            assertTrue(pipeline.awaitWorkerExit(1_000))

            // Footnote must never be classified; later blocks must receive prefetched JOY pacing.
            assertFalse(classifiedTexts.any { it.contains("Примітка редактора") })
            assertEquals(UkrainianEmotion.JOY.id, decisions[4])
            assertEquals(UkrainianEmotion.JOY.id, decisions[5])
            val joySpeed = HolosSafeSynthesizer.paceSpeed(1.0f, UkrainianEmotion.JOY)
            assertTrue("Expected JOY-paced Holos calls", holosRuntime.recordedSpeeds.any { abs(it.second - joySpeed) < 0.001f })

            // Every enhanced PCM, passthrough (Supertonic/role-pause), and 260 ms paragraph pause
            // must be counted exactly once as it enters the playable queue.
            val queuedAudioFrames = packets.filterIsInstance<PlaybackPacket.Audio>().sumOf { it.samples.size.toLong() }
            assertTrue(queuedAudioFrames > 0L)
            assertEquals(queuedAudioFrames, counters.producedFrames.get())
            assertEquals(queuedAudioFrames, producedDeltas.get())
            assertTrue(packets.last() is PlaybackPacket.ChapterEnd)
            val expectedParaPauseFrames = (FlashSrOnnx.OUTPUT_RATE * LiveProducerLoop.PARAGRAPH_PAUSE_MS) / 1000
            val blockEnds = packets.filterIsInstance<PlaybackPacket.BlockEnd>()
            assertEquals(listOf(0, 2, 3, 4, 5), blockEnds.map { it.blockIndex })
            assertEquals(
                blockEnds.sumOf { it.speechFrames } + blockEnds.size * expectedParaPauseFrames,
                queuedAudioFrames,
            )
        } finally {
            supertonicLease.close()
        }
    }

    @Test
    fun coldClassifierWaitsUntilEmitted48kReserveReachesFourSecondsThreshold() {
        val holosRuntime = FakeHolosRuntime(chunksPerUtterance = 1, chunkSamples = 48_000) // 2.0 s @ 24k -> 4.0 s @ 48k per block
        val holosEngine = HolosTtsEngine.Holos(TtsModelId.HOLOS_FP32, holosRuntime)
        val roleEngines = AdaptiveEngineSet(
            holosEngine,
            AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
            emptyMap(),
        )

        // Sub-threshold run: single 1.5s @ 48k block stays below 4,000 ms gate -> zero cold classifications.
        run {
            val shortRuntime = FakeHolosRuntime(chunksPerUtterance = 1, chunkSamples = 36_000) // 1.5s @ 24k -> 3.0s @ 48k
            val shortEngine = HolosTtsEngine.Holos(TtsModelId.HOLOS_FP32, shortRuntime)
            val shortRoles = AdaptiveEngineSet(shortEngine, AdaptiveVoicePlan(false, "lada", null, null, emptyMap()), emptyMap())
            val counters = GenerationCounters()
            val coldCalls = AtomicInteger(0)
            val cancel = AtomicBoolean(false)
            val pacing = LiveEmotionPacing(
                executor = Executor { it.run() },
                cancelled = { cancel.get() },
                isWarm = { false },
                canStartColdInit = { counters.playableReserveMs(FlashSrOnnx.OUTPUT_RATE) >= 4_000L },
            ) {
                coldCalls.incrementAndGet()
                UkrainianEmotion.FEAR
            }
            val pipeline = LiveProducerLoop.createPipelinedStream(
                inputRate = 24_000,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                isCurrent = { !cancel.get() },
                enhanceWithDry = ::deterministicEnhance,
                counters = counters,
                offerPacket = {},
            )
            val twoShortBlocks = listOf(chapterBlocks[0], chapterBlocks[2].copy(index = 1))
            LiveProducerLoop.runPipelined(
                blocks = twoShortBlocks,
                startIdx = 0,
                allowedSpokenIds = setOf(0, 1),
                engine = shortEngine,
                stressifier = stressifier,
                voicePlan = AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
                roleEngines = shortRoles,
                customDir = null,
                speed = 1.0f,
                supertonicEnglishPronunciation = false,
                supertonicSteps = 5,
                flashSr = null,
                flashSrPipeline = pipeline,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                bookLanguage = "uk",
                liveEmotion = pacing,
                abLoopBounds = { -1 to -1 },
                clearAbLoop = {},
                isCurrent = { !cancel.get() },
                cancelled = cancel,
                counters = counters,
                offerPacket = {},
                onNoSpeechProduced = {},
            )
            pipeline.close()
            assertEquals("Cold classifier must not start while 48k reserve < 4000ms", 0, coldCalls.get())
            assertFalse(pacing.isUnavailable())
        }

        // Cross-threshold run: block 0 emits 4.0s @ 48k (+ 260ms pause), unblocking cold classification for later blocks.
        val counters = GenerationCounters()
        val packets = CopyOnWriteArrayList<PlaybackPacket>()
        val decisions = mutableMapOf<Int, Int?>()
        val observedReservesAtClassify = CopyOnWriteArrayList<Long>()
        val cancel = AtomicBoolean(false)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val pacing = LiveEmotionPacing(
                executor = worker,
                cancelled = { cancel.get() },
                isWarm = { false },
                canStartColdInit = { counters.playableReserveMs(FlashSrOnnx.OUTPUT_RATE) >= 4_000L },
            ) {
                observedReservesAtClassify += counters.playableReserveMs(FlashSrOnnx.OUTPUT_RATE)
                UkrainianEmotion.FEAR
            }
            val pipeline = LiveProducerLoop.createPipelinedStream(
                inputRate = 24_000,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                isCurrent = { !cancel.get() },
                enhanceWithDry = ::deterministicEnhance,
                counters = counters,
                offerPacket = { packets += it },
            )
            // Cross-threshold run: block 0 emits 2.26s @ 48k (< 4s gate); block 1 pushes total reserve to 4.52s (>= 4s),
            // unblocking cold classification at block 2 for look-ahead block 4.
            val spacedBlocks = chapterBlocks.filter { it.isSpeakable }.mapIndexed { idx, b -> b.copy(index = idx) }
            LiveProducerLoop.runPipelined(
                blocks = spacedBlocks,
                startIdx = 0,
                allowedSpokenIds = spacedBlocks.indices.toSet(),
                engine = holosEngine,
                stressifier = stressifier,
                voicePlan = AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
                roleEngines = roleEngines,
                customDir = null,
                speed = 1.0f,
                supertonicEnglishPronunciation = false,
                supertonicSteps = 5,
                flashSr = null,
                flashSrPipeline = pipeline,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                bookLanguage = "uk",
                liveEmotion = pacing,
                abLoopBounds = { -1 to -1 },
                clearAbLoop = {},
                isCurrent = { !cancel.get() },
                cancelled = cancel,
                counters = counters,
                onBlockBegin = { idx ->
                    if (idx >= 2) {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (counters.playableReserveMs(FlashSrOnnx.OUTPUT_RATE) < 4_000L && System.nanoTime() < deadline) {
                            Thread.sleep(5)
                        }
                    }
                    if (idx >= 4) {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (pacing.readyEmotion(spacedBlocks[idx].text) == null && System.nanoTime() < deadline) {
                            Thread.sleep(5)
                        }
                    }
                },
                onEmotionDecision = { blockIdx, emotionId, _, _, _ -> decisions[blockIdx] = emotionId },
                offerPacket = { packets += it },
                onNoSpeechProduced = {},
            )
            pipeline.close()
            assertTrue(pipeline.awaitWorkerExit(1_000))

            assertTrue("Cold classifier should have run once 48k reserve >= 4000ms", observedReservesAtClassify.isNotEmpty())
            assertTrue("Every cold classification must observe >= 4000ms reserve", observedReservesAtClassify.all { it >= 4_000L })
            assertNull(decisions[0])
            assertNull(decisions[1])
            assertEquals(UkrainianEmotion.FEAR.id, decisions[4])
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun stoppedOrSupersededSessionCannotPublishPacingOrAccounting() {
        val activeGen = AtomicLong(1L)
        val cancel = AtomicBoolean(false)
        val counters = GenerationCounters()
        val packets = CopyOnWriteArrayList<PlaybackPacket>()
        val classifyStarted = CountDownLatch(1)
        val releaseClassify = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()

        try {
            val pacing = LiveEmotionPacing(
                executor = worker,
                cancelled = { cancel.get() || activeGen.get() != 1L },
                isWarm = { true },
            ) {
                classifyStarted.countDown()
                assertTrue(releaseClassify.await(5, TimeUnit.SECONDS))
                UkrainianEmotion.ANGER
            }

            val runtime = FakeHolosRuntime(chunksPerUtterance = 2, chunkSamples = 12_000, perChunkDelayMs = 15L)
            val engine = HolosTtsEngine.Holos(TtsModelId.HOLOS_FP32, runtime)
            val roleEngines = AdaptiveEngineSet(engine, AdaptiveVoicePlan(false, "lada", null, null, emptyMap()), emptyMap())
            val pipeline = LiveProducerLoop.createPipelinedStream(
                inputRate = 24_000,
                outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                isCurrent = { !cancel.get() && activeGen.get() == 1L },
                enhanceWithDry = ::deterministicEnhance,
                counters = counters,
                offerPacket = { packets += it },
            )

            val producer = Thread {
                LiveProducerLoop.runPipelined(
                    blocks = chapterBlocks,
                    startIdx = 0,
                    allowedSpokenIds = NarrationPlan.spokenBlockIds(chapterBlocks).toHashSet(),
                    engine = engine,
                    stressifier = stressifier,
                    voicePlan = AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
                    roleEngines = roleEngines,
                    customDir = null,
                    speed = 1.0f,
                    supertonicEnglishPronunciation = false,
                    supertonicSteps = 5,
                    flashSr = null,
                    flashSrPipeline = pipeline,
                    outputSampleRate = FlashSrOnnx.OUTPUT_RATE,
                    bookLanguage = "uk",
                    liveEmotion = pacing,
                    abLoopBounds = { -1 to -1 },
                    clearAbLoop = {},
                    isCurrent = { !cancel.get() && activeGen.get() == 1L },
                    cancelled = cancel,
                    counters = counters,
                    offerPacket = { packets += it },
                    onNoSpeechProduced = {},
                )
            }
            producer.start()
            assertTrue("Prefetch classifier should start on block 1+", classifyStarted.await(5, TimeUnit.SECONDS))

            // Supersede / stop session before classifier returns.
            activeGen.set(2L)
            cancel.set(true)
            pacing.close()
            pipeline.close()
            producer.join(2_000)
            assertFalse(producer.isAlive)
            assertTrue(pipeline.awaitWorkerExit(1_000))

            val framesAtStop = counters.producedFrames.get()
            val packetsAtStop = packets.size

            // Releasing late classifier must not populate pacing cache or emit anything further.
            releaseClassify.countDown()
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))

            for (block in chapterBlocks) {
                assertNull("Stopped/superseded session must not publish pacing", pacing.readyEmotion(block.text))
            }
            assertEquals(framesAtStop, counters.producedFrames.get())
            assertEquals(packetsAtStop, packets.size)
            assertFalse("Cancelled session must not emit ChapterEnd", packets.any { it is PlaybackPacket.ChapterEnd })
        } finally {
            releaseClassify.countDown()
            worker.shutdownNow()
        }
    }
}
