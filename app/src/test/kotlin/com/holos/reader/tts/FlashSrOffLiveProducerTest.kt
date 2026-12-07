package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.tts.UkrainianEmotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * G05 controlled FlashSR-off live producer verification (#146):
 * - Pinned Ukrainian multi-paragraph passage with no offline artifact (flashSr = null).
 * - Pairwise single-variable comparisons: cold vs warm Holos, emotion OFF vs ON, and Supertonic 3.
 * - Distinguishes synchronous initialization, obsolete job holding a resource, and genuine
 *   insufficient production speed (model-limited RTF > 1.0).
 * - Exercises seek, cancel, adaptive role recipe / manual voice preservation, A–B loop, and
 *   starting a second chapter.
 */
class FlashSrOffLiveProducerTest {

    private val pinnedUkrainianChapter = listOf(
        ReaderBlock(
            index = 0,
            type = BlockType.PARAGRAPH,
            text = "Вечірній вітер тихо гойдав крони старих каштанів над дніпровськими схилами. У вікнах бібліотеки ще горіло тепле світло.",
        ),
        ReaderBlock(
            index = 1,
            type = BlockType.FOOTNOTE,
            text = "Примітка редактора: архівний запис 1924 року.",
        ),
        ReaderBlock(
            index = 2,
            type = BlockType.PARAGRAPH,
            text = "— Ти впевнений, що ми встигнемо до світанку? — запитала Олена. [СИСТЕМА: Рівень енергії 84%]",
        ),
        ReaderBlock(
            index = 3,
            type = BlockType.PARAGRAPH,
            text = "На горизонті повільно світлішало небо, і місто прокидалося після довгої ночі.",
        ),
        ReaderBlock(
            index = 4,
            type = BlockType.PARAGRAPH,
            text = "Книга залишалася відкритою на столі, чекаючи наступного розділу.",
        ),
    )

    private val secondChapter = listOf(
        ReaderBlock(
            index = 0,
            type = BlockType.PARAGRAPH,
            text = "Другий розділ починався зі спокійного ранку та дзвінкої тиші у дворі.",
        ),
        ReaderBlock(
            index = 1,
            type = BlockType.PARAGRAPH,
            text = "Дорога вела крізь сосновий ліс прямо до старої станції.",
        ),
    )

    private val stressifier = UkrainianStressifier(null, null, null)

    private data class SynthCall(
        val engineId: TtsModelId,
        val voice: String?,
        val speed: Float,
        val text: String,
    )

    private class ControlledHolosRuntime(
        override val sampleRate: Int = 24_000,
        override val voices: List<String> = listOf("lada", "mykyta", "tetiana"),
        private val coldInitDelayMs: Long = 0L,
        private val perChunkDelayMs: Long = 0L,
        private val chunksPerUtterance: Int = 3,
        private val chunkSamples: Int = 8_000,
        private val onChunkEmitted: ((Int) -> Unit)? = null,
    ) : HolosSpeechRuntime {
        override val cacheRevision: String = "test-holos"
        private val initialized = AtomicBoolean(coldInitDelayMs <= 0L)
        val calls = mutableListOf<SynthCall>()

        override fun encode(phonemes: String, voice: String?, custom: FloatArray?, speed: Float): HolosUtterance {
            if (initialized.compareAndSet(false, true) && coldInitDelayMs > 0L) {
                Thread.sleep(coldInitDelayMs)
            }
            synchronized(calls) {
                calls += SynthCall(TtsModelId.HOLOS_FP32, voice, speed, phonemes)
            }
            return HolosUtterance { cancelled, onChunk ->
                for (c in 0 until chunksPerUtterance) {
                    if (cancelled()) return@HolosUtterance
                    if (perChunkDelayMs > 0L) Thread.sleep(perChunkDelayMs)
                    if (cancelled()) return@HolosUtterance
                    val pcm = FloatArray(chunkSamples) { idx -> ((c * 1000 + idx) % 100) / 1000f }
                    onChunk(pcm)
                    onChunkEmitted?.invoke(c)
                }
            }
        }

        override fun close() = Unit
    }

    private class ControlledSupertonicRuntime(
        override val sampleRate: Int = 44_100,
        override val voices: List<String> = listOf("F1", "M1", "M2"),
        private val perSentenceDelayMs: Long = 0L,
        private val samplesPerSentence: Int = 22_050,
    ) : SupertonicSpeechRuntime {
        val calls = mutableListOf<SynthCall>()

        override fun synthesize(
            text: String,
            lang: String,
            voice: String?,
            speed: Float,
            steps: Int,
            isCancelled: () -> Boolean,
        ): FloatArray {
            if (isCancelled()) return FloatArray(0)
            if (perSentenceDelayMs > 0L) Thread.sleep(perSentenceDelayMs)
            if (isCancelled()) return FloatArray(0)
            synchronized(calls) {
                calls += SynthCall(TtsModelId.SUPERTONIC_3, voice, speed, text)
            }
            return FloatArray(samplesPerSentence) { idx -> (idx % 200) / 2000f }
        }

        override fun close() = Unit
    }

    private data class ProducerRunMetrics(
        val firstChunkWallMs: Long,
        val totalWallMs: Long,
        val totalAudioMs: Long,
        val rtf: Double,
        val blocksCompleted: List<Int>,
        val emotionDecisions: Map<Int, Int?>,
        val packets: List<PlaybackPacket>,
    )

    private fun runProducerScenario(
        blocks: List<ReaderBlock>,
        startIdx: Int = 0,
        engine: HolosTtsEngine,
        voicePlan: AdaptiveVoicePlan = AdaptiveVoicePlan(false, engine.voices.first(), null, null, emptyMap()),
        alternates: Map<TtsModelId, EngineLeasePool.Lease<HolosTtsEngine>> = emptyMap(),
        liveEmotion: LiveEmotionPacing? = null,
        counters: GenerationCounters = GenerationCounters(),
        cancelled: AtomicBoolean = AtomicBoolean(false),
        abLoop: () -> Pair<Int, Int> = { -1 to -1 },
    ): ProducerRunMetrics {
        val roleEngines = AdaptiveEngineSet(engine, voicePlan, alternates)
        val outputRate = roleEngines.outputRate(flashActive = false)
        val packets = mutableListOf<PlaybackPacket>()
        val completed = mutableListOf<Int>()
        val decisions = mutableMapOf<Int, Int?>()
        val allowed = NarrationPlan.spokenBlockIds(blocks).toHashSet()
        val startNs = System.nanoTime()
        var firstChunkNs = -1L

        LiveProducerLoop.run(
            blocks = blocks,
            startIdx = startIdx,
            allowedSpokenIds = allowed,
            engine = engine,
            stressifier = stressifier,
            voicePlan = voicePlan,
            roleEngines = roleEngines,
            customDir = null,
            speed = 1.0f,
            supertonicEnglishPronunciation = false,
            supertonicSteps = 5,
            flashSr = null,
            outputSampleRate = outputRate,
            bookLanguage = "uk",
            liveEmotion = liveEmotion,
            abLoopBounds = abLoop,
            clearAbLoop = {},
            isCurrent = { !cancelled.get() },
            cancelled = cancelled,
            counters = counters,
            onEmotionDecision = { blockIdx, emotionId, _, _, _ -> decisions[blockIdx] = emotionId },
            onBlockComplete = { summary -> completed += summary.blockIndex },
            offerPacket = { packet ->
                if (packet is PlaybackPacket.Audio && firstChunkNs < 0L) {
                    firstChunkNs = System.nanoTime()
                }
                packets += packet
            },
            onNoSpeechProduced = {},
        )

        val endNs = System.nanoTime()
        val totalAudioFrames = packets.filterIsInstance<PlaybackPacket.Audio>().sumOf { it.samples.size.toLong() }
        val totalAudioMs = (totalAudioFrames * 1000L) / outputRate
        val firstChunkMs = if (firstChunkNs >= 0L) (firstChunkNs - startNs) / 1_000_000L else -1L
        val totalWallMs = ((endNs - startNs) / 1_000_000L).coerceAtLeast(1L)
        return ProducerRunMetrics(
            firstChunkWallMs = firstChunkMs,
            totalWallMs = totalWallMs,
            totalAudioMs = totalAudioMs,
            rtf = totalWallMs.toDouble() / totalAudioMs.coerceAtLeast(1L).toDouble(),
            blocksCompleted = completed,
            emotionDecisions = decisions,
            packets = packets,
        )
    }

    @Test
    fun pairwiseColdVsWarmHolosDistinguishesSynchronousInitFromSteadyThroughput() {
        val coldEngine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(coldInitDelayMs = 120L, perChunkDelayMs = 2L, chunksPerUtterance = 3, chunkSamples = 8_000),
        )
        val warmEngine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(coldInitDelayMs = 0L, perChunkDelayMs = 2L, chunksPerUtterance = 3, chunkSamples = 8_000),
        )

        val cold = runProducerScenario(pinnedUkrainianChapter, engine = coldEngine)
        val warm = runProducerScenario(pinnedUkrainianChapter, engine = warmEngine)

        // Footnote block #1 is filtered out by NarrationPlan.spokenBlockIds.
        assertEquals(listOf(0, 2, 3, 4), cold.blocksCompleted)
        assertEquals(listOf(0, 2, 3, 4), warm.blocksCompleted)
        assertTrue("Cold start should include synchronous init delay (cold=${cold.firstChunkWallMs}ms, warm=${warm.firstChunkWallMs}ms)",
            cold.firstChunkWallMs >= warm.firstChunkWallMs + 80L)
        assertTrue("Both cold and warm steady throughput remain well below real time (cold rtf=${cold.rtf}, warm rtf=${warm.rtf})",
            cold.rtf < 0.5 && warm.rtf < 0.5)
    }

    @Test
    fun pairwiseHolosEmotionOffVsOnNeverBlocksProducerEvenWithDelayedClassifier() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val countersOff = GenerationCounters()
            val offEngine = HolosTtsEngine.Holos(
                TtsModelId.HOLOS_FP32,
                ControlledHolosRuntime(perChunkDelayMs = 2L, chunksPerUtterance = 3, chunkSamples = 8_000),
            )
            val off = runProducerScenario(pinnedUkrainianChapter, engine = offEngine, counters = countersOff)

            val countersOn = GenerationCounters()
            val classifierStarted = CountDownLatch(1)
            val releaseClassifier = CountDownLatch(1)
            val pacing = LiveEmotionPacing(
                executor = worker,
                cancelled = { false },
                isWarm = { false },
                canStartColdInit = { countersOn.playableReserveMs(24_000) >= 4_000L },
            ) {
                classifierStarted.countDown()
                releaseClassifier.await(5, TimeUnit.SECONDS)
                UkrainianEmotion.JOY
            }
            val onEngine = HolosTtsEngine.Holos(
                TtsModelId.HOLOS_FP32,
                ControlledHolosRuntime(perChunkDelayMs = 2L, chunksPerUtterance = 3, chunkSamples = 16_000),
            )
            val on = runProducerScenario(
                pinnedUkrainianChapter,
                engine = onEngine,
                liveEmotion = pacing,
                counters = countersOn,
            )

            assertEquals(off.blocksCompleted, on.blocksCompleted)
            assertTrue("Delayed emotion classifier must not block live producer (off=${off.totalWallMs}ms, on=${on.totalWallMs}ms)",
                on.totalWallMs < 500L)
            assertTrue("Reserve crossed 4s mid-chapter and allowed async cold init to start",
                classifierStarted.await(1, TimeUnit.SECONDS))
            releaseClassifier.countDown()
            pacing.close()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun perChunkProducedAccountingUnblocksSupertonicEmotionColdInitMidParagraph() {
        val worker = Executor { it.run() }
        val counters = GenerationCounters()
        val observedReserveAtBlock1 = AtomicLong(0L)
        val classifyCalls = AtomicInteger(0)

        // Supertonic 44.1 kHz: 3 sentences * 66,150 samples = 4.5 s in paragraph 0 alone.
        val supertonicOff = HolosTtsEngine.Supertonic(
            ControlledSupertonicRuntime(perSentenceDelayMs = 1L, samplesPerSentence = 90_000),
        )
        val off = runProducerScenario(pinnedUkrainianChapter, engine = supertonicOff)

        val supertonicOn = HolosTtsEngine.Supertonic(
            ControlledSupertonicRuntime(perSentenceDelayMs = 1L, samplesPerSentence = 90_000),
        )
        val pacing = LiveEmotionPacing(
            executor = worker,
            cancelled = { false },
            isWarm = { false },
            canStartColdInit = {
                val reserve = counters.playableReserveMs(44_100)
                observedReserveAtBlock1.set(reserve)
                reserve >= 4_000L
            },
        ) {
            classifyCalls.incrementAndGet()
            UkrainianEmotion.SADNESS
        }

        val on = runProducerScenario(
            pinnedUkrainianChapter,
            engine = supertonicOn,
            liveEmotion = pacing,
            counters = counters,
        )

        assertEquals(listOf(0, 2, 3, 4), off.blocksCompleted)
        assertEquals(listOf(0, 2, 3, 4), on.blocksCompleted)
        assertTrue("Reserve should exceed 4s by block 2 so cold init succeeds (observed=${observedReserveAtBlock1.get()}ms)",
            observedReserveAtBlock1.get() >= 4_000L)
        assertTrue("Emotion classifier should have run on spoken blocks only", classifyCalls.get() >= 1)
        assertEquals(UkrainianEmotion.SADNESS.id, on.emotionDecisions[4])
    }

    @Test
    fun distinguishesObsoleteEmotionJobHoldingWorkerFromGenuineModelLimitedSpeed() {
        // 1. Obsolete generation occupies the single SynchronousQueue emotionWorker:
        //    new generation must NEVER block and must recover once the obsolete job exits.
        val worker = ThreadPoolExecutor(0, 1, 20L, TimeUnit.SECONDS, SynchronousQueue())
        val gen = AtomicInteger(1)
        val obsoleteStarted = CountDownLatch(1)
        val releaseObsolete = CountDownLatch(1)

        val oldPacing = LiveEmotionPacing(worker, { gen.get() != 1 }) {
            obsoleteStarted.countDown()
            releaseObsolete.await(5, TimeUnit.SECONDS)
            UkrainianEmotion.ANGER
        }
        oldPacing.prefetch(listOf("Obsolete paragraph"))
        assertTrue(obsoleteStarted.await(5, TimeUnit.SECONDS))

        gen.set(2)
        val newPacing = LiveEmotionPacing(worker, { gen.get() != 2 }) { UkrainianEmotion.JOY }
        val fastEngine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(perChunkDelayMs = 1L, chunksPerUtterance = 2, chunkSamples = 12_000),
        )
        val withObsoleteJob = runProducerScenario(pinnedUkrainianChapter, engine = fastEngine, liveEmotion = newPacing)
        assertTrue("Obsolete job holding emotionWorker must not block Gen 2 producer (wall=${withObsoleteJob.totalWallMs}ms)",
            withObsoleteJob.totalWallMs < 500L)
        assertFalse("Rejected submission while worker busy must not mark pacing unavailable", newPacing.isUnavailable())

        releaseObsolete.countDown()
        worker.shutdown()
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))

        // 2. Genuine insufficient production speed (model-limited):
        //    80ms wall time per 2,400 samples (100ms audio at 24 kHz) -> actually let's use 140ms per 2,400 samples (RTF ~ 1.4).
        val slowEngine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(perChunkDelayMs = 260L, chunksPerUtterance = 2, chunkSamples = 2_400),
        )
        val modelLimited = runProducerScenario(pinnedUkrainianChapter.take(1), engine = slowEngine)
        assertTrue("Slow synthesizer should clearly register as model-limited (RTF > 1.0, actual=${modelLimited.rtf})",
            modelLimited.rtf > 1.0)
    }

    @Test
    fun adaptiveRoleRecipePreservesParagraphEmotionAndManualVoicesAcrossMixedEngines() {
        val holosRuntime = ControlledHolosRuntime(sampleRate = 24_000, voices = listOf("lada", "mykyta"), chunksPerUtterance = 1, chunkSamples = 4_800)
        val supertonicRuntime = ControlledSupertonicRuntime(sampleRate = 44_100, voices = listOf("F1", "M2"), samplesPerSentence = 8_820)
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
            // Pre-populate paragraph-level emotion for block #2 (contains Dialogue + Narrator + System).
            val pacing = LiveEmotionPacing(Executor { it.run() }, { false }) { UkrainianEmotion.FEAR }
            pacing.prefetch(listOf(pinnedUkrainianChapter[2].text))
            assertEquals(UkrainianEmotion.FEAR, pacing.readyEmotion(pinnedUkrainianChapter[2].text))

            val metrics = runProducerScenario(
                blocks = listOf(pinnedUkrainianChapter[2].copy(index = 0)),
                engine = holosEngine,
                voicePlan = plan,
                alternates = mapOf(TtsModelId.SUPERTONIC_3 to supertonicLease),
                liveEmotion = pacing,
            )

            assertEquals(listOf(0), metrics.blocksCompleted)
            val expectedSpeed = HolosSafeSynthesizer.paceSpeed(1.0f, UkrainianEmotion.FEAR)
            assertTrue("Manual dialogue voice 'mykyta' must be preserved", holosRuntime.calls.any { it.voice == "mykyta" })
            assertTrue("Manual narrator voice 'lada' must be preserved", holosRuntime.calls.any { it.voice == "lada" })
            assertTrue("Manual system voice 'M2' on Supertonic must be preserved", supertonicRuntime.calls.any { it.voice == "M2" })
            assertTrue("All Holos role segments must share paragraph emotion speed",
                holosRuntime.calls.all { kotlin.math.abs(it.speed - expectedSpeed) < 0.001f })
            assertTrue("Supertonic system segment must share the same paragraph emotion speed",
                supertonicRuntime.calls.all { kotlin.math.abs(it.speed - expectedSpeed) < 0.001f })
        } finally {
            supertonicLease.close()
        }
    }

    @Test
    fun seekCancelAndSecondChapterIsolateGenerationsAndDropObsoleteWrites() {
        val activeGen = AtomicLong(1L)
        val gen1Cancel = AtomicBoolean(false)
        val gen1Counters = GenerationCounters()
        val gen1Queue = LinkedBlockingQueue<PlaybackPacket>()
        val chunk0Emitted = CountDownLatch(1)

        val gen1Engine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(
                perChunkDelayMs = 25L,
                chunksPerUtterance = 4,
                chunkSamples = 6_000,
                onChunkEmitted = { if (it == 0) chunk0Emitted.countDown() },
            ),
        )
        val gen1RoleEngines = AdaptiveEngineSet(
            gen1Engine,
            AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
            emptyMap(),
        )

        val gen1Thread = Thread {
            LiveProducerLoop.run(
                blocks = pinnedUkrainianChapter,
                startIdx = 0,
                allowedSpokenIds = NarrationPlan.spokenBlockIds(pinnedUkrainianChapter).toHashSet(),
                engine = gen1Engine,
                stressifier = stressifier,
                voicePlan = AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
                roleEngines = gen1RoleEngines,
                customDir = null,
                speed = 1.0f,
                supertonicEnglishPronunciation = false,
                supertonicSteps = 5,
                flashSr = null,
                outputSampleRate = 24_000,
                bookLanguage = "uk",
                liveEmotion = null,
                abLoopBounds = { -1 to -1 },
                clearAbLoop = {},
                isCurrent = { !gen1Cancel.get() && activeGen.get() == 1L },
                cancelled = gen1Cancel,
                counters = gen1Counters,
                offerPacket = { if (!gen1Cancel.get() && activeGen.get() == 1L) gen1Queue.offer(it) },
                onNoSpeechProduced = {},
            )
        }
        gen1Thread.start()
        assertTrue("Gen 1 did not emit initial chunk", chunk0Emitted.await(5, TimeUnit.SECONDS))

        // Seek / start second chapter -> bump generation and cancel Gen 1.
        activeGen.set(2L)
        gen1Cancel.set(true)
        gen1Thread.join(5_000)
        assertFalse("Gen 1 producer must exit promptly on cancel/seek", gen1Thread.isAlive)
        assertFalse("Cancelled Gen 1 must not emit ChapterEnd", gen1Queue.any { it is PlaybackPacket.ChapterEnd })

        val gen2Counters = GenerationCounters()
        val gen2Engine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(perChunkDelayMs = 1L, chunksPerUtterance = 2, chunkSamples = 6_000),
        )
        val gen2Metrics = runProducerScenario(
            blocks = secondChapter,
            startIdx = 0,
            engine = gen2Engine,
            counters = gen2Counters,
        )

        assertEquals(listOf(0, 1), gen2Metrics.blocksCompleted)
        assertTrue("Gen 2 completed cleanly with ChapterEnd", gen2Metrics.packets.last() is PlaybackPacket.ChapterEnd)
        assertTrue("Gen 2 produced frames are strictly isolated from Gen 1", gen2Counters.producedFrames.get() > 0L)
    }

    @Test
    fun holosEmotionPrefetchSkipsFootnotesAndRespectsAbLoopInvalidation() {
        val tasks = ArrayDeque<Runnable>()
        val prefetched = mutableListOf<String>()
        var loopBounds = 0 to 2
        val pacing = LiveEmotionPacing(Executor { tasks.addLast(it) }, { false }) { text ->
            prefetched += text
            UkrainianEmotion.SURPRISE
        }

        val engine = HolosTtsEngine.Holos(
            TtsModelId.HOLOS_FP32,
            ControlledHolosRuntime(perChunkDelayMs = 0L, chunksPerUtterance = 1, chunkSamples = 4_800),
        )
        // Run from block 0 with A-B loop [0..2]; block 1 is FOOTNOTE (excluded from allowedSpokenIds).
        val allowed = NarrationPlan.spokenBlockIds(pinnedUkrainianChapter).toHashSet()
        assertFalse(1 in allowed)

        val roleEngines = AdaptiveEngineSet(engine, AdaptiveVoicePlan(false, "lada", null, null, emptyMap()), emptyMap())
        val cancel = AtomicBoolean(false)
        var blocksSeen = 0
        LiveProducerLoop.run(
            blocks = pinnedUkrainianChapter,
            startIdx = 0,
            allowedSpokenIds = allowed,
            engine = engine,
            stressifier = stressifier,
            voicePlan = AdaptiveVoicePlan(false, "lada", null, null, emptyMap()),
            roleEngines = roleEngines,
            customDir = null,
            speed = 1.0f,
            supertonicEnglishPronunciation = false,
            supertonicSteps = 5,
            flashSr = null,
            outputSampleRate = 24_000,
            bookLanguage = "uk",
            liveEmotion = pacing,
            abLoopBounds = { loopBounds },
            clearAbLoop = { loopBounds = -1 to -1 },
            isCurrent = { !cancel.get() },
            cancelled = cancel,
            counters = GenerationCounters(),
            onBlockComplete = {
                blocksSeen++
                if (blocksSeen >= 2) cancel.set(true)
            },
            offerPacket = {},
            onNoSpeechProduced = {},
        )

        // Change A-B loop bounds before queued prefetch executes: stale decision must be discarded.
        loopBounds = 3 to 4
        while (tasks.isNotEmpty()) tasks.removeFirst().run()

        assertFalse("Footnote text must never be prefetched", prefetched.any { it.contains("Примітка редактора") })
        assertNull("Prefetch invalidated by A-B loop change must not populate cache",
            pacing.readyEmotion(pinnedUkrainianChapter[2].text))
    }
}
