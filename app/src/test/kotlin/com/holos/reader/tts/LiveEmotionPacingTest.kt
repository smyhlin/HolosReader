package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LiveEmotionPacingTest {
    @Test
    fun producerUsesOnlyReadyResultsAndReusesParagraphLabel() {
        val tasks = ArrayDeque<Runnable>()
        val calls = mutableListOf<String>()
        val pacing = LiveEmotionPacing(Executor { tasks.addLast(it) }, { false }) { text ->
            calls += text
            UkrainianEmotion.JOY
        }

        pacing.prefetch(listOf("Later paragraph"))
        pacing.prefetch(listOf("Other paragraph"))
        assertEquals(1, tasks.size)
        assertNull(pacing.readyEmotion("Later paragraph"))
        assertEquals(emptyList<String>(), calls)

        tasks.removeFirst().run()
        assertEquals(UkrainianEmotion.JOY, pacing.readyEmotion("Later paragraph"))
        pacing.prefetch(listOf("Later paragraph"))
        assertEquals(emptyList<Runnable>(), tasks.toList())
        assertEquals(listOf("Later paragraph"), calls)
    }

    @Test
    fun nextParagraphLookaheadStaysWithinLoopAndDoesNotQueueBehindSlowInference() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Current"),
            ReaderBlock(1, BlockType.IMAGE, "Illustration"),
            ReaderBlock(2, BlockType.PARAGRAPH, "Next"),
            ReaderBlock(3, BlockType.PARAGRAPH, "Later"),
        )
        val tasks = ArrayDeque<Runnable>()
        val calls = mutableListOf<String>()
        val pacing = LiveEmotionPacing(Executor { tasks.addLast(it) }, { false }) { text ->
            calls += text
            UkrainianEmotion.JOY
        }

        pacing.prefetchNext(blocks, currentIndex = 0, endInclusive = 1) { true }
        assertTrue(tasks.isEmpty())

        pacing.prefetchNext(blocks, currentIndex = 0, endInclusive = 3) { true }
        pacing.prefetchNext(blocks, currentIndex = 2, endInclusive = 3) { true }
        assertEquals(1, tasks.size)
        assertNull(pacing.readyEmotion("Current"))
        assertNull(pacing.readyEmotion("Next"))

        tasks.removeFirst().run()
        assertEquals(listOf("Next"), calls)
        assertEquals(UkrainianEmotion.JOY, pacing.readyEmotion("Next"))
        assertNull(pacing.readyEmotion("Later"))
    }

    @Test
    fun lookaheadInvalidatedDuringInferenceDiscardsItsDecision() {
        var loopUnchanged = true
        val pacing = LiveEmotionPacing(Executor { it.run() }, { false }) {
            loopUnchanged = false
            UkrainianEmotion.SADNESS
        }

        pacing.prefetch(listOf("Old loop paragraph")) { loopUnchanged }
        assertNull(pacing.readyEmotion("Old loop paragraph"))

        pacing.prefetch(listOf("New loop paragraph"))
        assertEquals(UkrainianEmotion.SADNESS, pacing.readyEmotion("New loop paragraph"))
    }

    @Test
    fun cancellingPlaybackDiscardsResultsEvenDuringInference() {
        var cancelled = false
        val pacing = LiveEmotionPacing(Executor { it.run() }, { cancelled }) {
            cancelled = true
            UkrainianEmotion.SADNESS
        }
        pacing.prefetch(listOf("From the cancelled playback"))
        assertNull(pacing.readyEmotion("From the cancelled playback"))
    }

    @Test
    fun cancelledGenerationStopsServingCachedDecisionsBeforeClose() {
        var cancelled = false
        val pacing = LiveEmotionPacing(Executor { it.run() }, { cancelled }) {
            UkrainianEmotion.JOY
        }
        pacing.prefetch(listOf("Paragraph"))
        assertEquals(UkrainianEmotion.JOY, pacing.readyEmotion("Paragraph"))

        cancelled = true
        assertNull(pacing.readyEmotion("Paragraph"))
    }

    @Test
    fun delayedClassificationDoesNotBlockLookupOrCrossPlaybackGenerations() {
        val worker = Executors.newSingleThreadExecutor()
        val generation = AtomicInteger(1)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val paragraph = "Paragraph repeated in both playbacks"
        val previous = LiveEmotionPacing(worker, { generation.get() != 1 }) {
            started.countDown()
            finish.await(5, SECONDS)
            UkrainianEmotion.SADNESS
        }
        val next = LiveEmotionPacing(worker, { generation.get() != 2 }) {
            UkrainianEmotion.JOY
        }

        try {
            previous.prefetch(listOf(paragraph))
            assertTrue(started.await(5, SECONDS))
            assertNull(previous.readyEmotion(paragraph))

            generation.incrementAndGet()
            next.prefetch(listOf(paragraph))
            assertNull(next.readyEmotion(paragraph))

            finish.countDown()
            worker.submit {}.get(5, SECONDS)
            assertNull(previous.readyEmotion(paragraph))
            assertEquals(UkrainianEmotion.JOY, next.readyEmotion(paragraph))
        } finally {
            finish.countDown()
            previous.close()
            next.close()
            worker.shutdownNow()
        }
    }

    @Test
    fun previousGenerationOccupyingWorkerDoesNotPreventLaterAttempts() {
        var workerBusy = true
        val worker = Executor {
            if (workerBusy) throw RejectedExecutionException()
            it.run()
        }
        val pacing = LiveEmotionPacing(worker, { false }) { UkrainianEmotion.FEAR }
        pacing.prefetch(listOf("Next"))
        assertNull(pacing.readyEmotion("Next"))

        workerBusy = false
        pacing.prefetch(listOf("Next"))
        assertEquals(UkrainianEmotion.FEAR, pacing.readyEmotion("Next"))
    }

    @Test
    fun unavailableModelIsNotReopenedForEveryParagraph() {
        var attempts = 0
        val pacing = LiveEmotionPacing(
            executor = Executor { it.run() },
            cancelled = { false },
            isWarm = { false },
            canStartColdInit = { true },
        ) {
            attempts++
            null
        }
        pacing.prefetch(listOf("Next"))
        pacing.prefetch(listOf("More"))
        assertEquals(1, attempts)
        assertTrue(pacing.isUnavailable())
        assertNull(pacing.readyEmotion("More"))
    }

    @Test
    fun coldInitDeferredUnderLowReserveThenResumesWhenReserveIsHealthy() {
        var warm = false
        var reserveMs = 1_500L
        var attempts = 0
        val pacing = LiveEmotionPacing(
            executor = Executor { it.run() },
            cancelled = { false },
            isWarm = { warm },
            canStartColdInit = { reserveMs >= 4_000L },
        ) {
            attempts++
            warm = true
            UkrainianEmotion.JOY
        }

        // Low reserve: cold init is deferred without poisoning unavailable state.
        pacing.prefetch(listOf("Paragraph 2"))
        assertEquals(0, attempts)
        assertFalse(pacing.isUnavailable())
        assertNull(pacing.readyEmotion("Paragraph 2"))

        // Reserve becomes healthy: prefetch resumes automatically.
        reserveMs = 5_000L
        pacing.prefetch(listOf("Paragraph 2"))
        assertEquals(1, attempts)
        assertFalse(pacing.isUnavailable())
        assertEquals(UkrainianEmotion.JOY, pacing.readyEmotion("Paragraph 2"))
    }

    @Test
    fun coldInitDeferredInsideWorkerIfReserveDropsBeforeExecution() {
        val tasks = ArrayDeque<Runnable>()
        var reserveMs = 5_000L
        var attempts = 0
        val pacing = LiveEmotionPacing(
            executor = Executor { tasks.addLast(it) },
            cancelled = { false },
            isWarm = { false },
            canStartColdInit = { reserveMs >= 4_000L },
        ) {
            attempts++
            UkrainianEmotion.ANGER
        }

        pacing.prefetch(listOf("Paragraph 2"))
        assertEquals(1, tasks.size)

        // Reserve drops before worker runs: skips cold init without marking unavailable.
        reserveMs = 1_000L
        tasks.removeFirst().run()
        assertEquals(0, attempts)
        assertFalse(pacing.isUnavailable())
        assertNull(pacing.readyEmotion("Paragraph 2"))

        // Reserve recovers: subsequent prefetch succeeds.
        reserveMs = 4_500L
        pacing.prefetch(listOf("Paragraph 2"))
        tasks.removeFirst().run()
        assertEquals(1, attempts)
        assertEquals(UkrainianEmotion.ANGER, pacing.readyEmotion("Paragraph 2"))
    }

    @Test
    fun warmSessionReusesModelWithoutReserveDeferral() {
        var attempts = 0
        val pacing = LiveEmotionPacing(
            executor = Executor { it.run() },
            cancelled = { false },
            isWarm = { true },
            canStartColdInit = { false },
        ) {
            attempts++
            UkrainianEmotion.SURPRISE
        }

        pacing.prefetch(listOf("Block 1 after seek"))
        assertEquals(1, attempts)
        assertFalse(pacing.isUnavailable())
        assertEquals(UkrainianEmotion.SURPRISE, pacing.readyEmotion("Block 1 after seek"))
    }

    @Test
    fun staleGenerationSeekOrCancelDiscardsInFlightClassificationWithoutPoisoning() {
        val generation = AtomicInteger(1)
        var attempts = 0
        val pacing = LiveEmotionPacing(
            executor = Executor { it.run() },
            cancelled = { generation.get() != 1 },
            isWarm = { false },
            canStartColdInit = { true },
        ) {
            attempts++
            // Simulate seek/cancel occurring mid-inference.
            generation.incrementAndGet()
            null
        }

        pacing.prefetch(listOf("In-flight block"))
        assertEquals(1, attempts)
        assertNull(pacing.readyEmotion("In-flight block"))
        assertFalse(pacing.isUnavailable())
    }

    @Test
    fun prefetchDoesNotBlockProducerWhileColdFactoryHoldsEngineLeasePoolMonitor() {
        class FakeEmotionEngine : AutoCloseable {
            val closed = AtomicBoolean(false)
            override fun close() {
                closed.set(true)
            }
        }

        val createdEngines = mutableListOf<FakeEmotionEngine>()
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)
        val pool = EngineLeasePool<FakeEmotionEngine>()
        val key = "emo|CPU|1|test"
        val worker = ThreadPoolExecutor(1, 1, 0L, MILLISECONDS, ArrayBlockingQueue(1))
        val generation = AtomicInteger(1)
        val reserveMs = AtomicInteger(5_000)

        fun createPacing(targetGen: Int, emotion: UkrainianEmotion): LiveEmotionPacing = LiveEmotionPacing(
            executor = worker,
            cancelled = { generation.get() != targetGen },
            isWarm = { pool.isWarm(key) },
            canStartColdInit = { reserveMs.get() >= 4_000 },
        ) {
            val lease = pool.acquire(key) {
                factoryCalls.incrementAndGet()
                factoryEntered.countDown()
                assertTrue("factory release timed out", releaseFactory.await(5, SECONDS))
                FakeEmotionEngine().also { synchronized(createdEngines) { createdEngines += it } }
            }
            lease?.use {
                assertFalse("engine closed prematurely while leased", it.engine.closed.get())
                emotion
            }
        }

        val activeGen = createPacing(targetGen = 1, emotion = UkrainianEmotion.SADNESS)
        val freshGen = createPacing(targetGen = 2, emotion = UkrainianEmotion.JOY)
        val probeExecutor = Executors.newSingleThreadExecutor()

        try {
            // 1. Trigger cold init on the async worker; wait until factory holds EngineLeasePool monitor.
            activeGen.prefetch(listOf("Paragraph 1"))
            assertTrue("factory did not start", factoryEntered.await(5, SECONDS))

            // 2. Second prefetch() in the ACTIVE generation must return immediately while factory holds lock.
            val activeProbeDone = CountDownLatch(1)
            probeExecutor.execute {
                activeGen.prefetch(listOf("Paragraph 2"))
                activeProbeDone.countDown()
            }
            val activeFinishedWhileFactoryHeld = activeProbeDone.await(500, MILLISECONDS)
            assertTrue(
                "active-generation prefetch() blocked producer while factory held EngineLeasePool monitor",
                activeFinishedWhileFactoryHeld,
            )

            // 3. Switch to a FRESH generation and lower reserve below 4s; prefetch() must still return immediately.
            generation.set(2)
            reserveMs.set(1_000)
            val freshProbeDone = CountDownLatch(1)
            probeExecutor.execute {
                freshGen.prefetch(listOf("Paragraph 1 fresh"))
                freshProbeDone.countDown()
            }
            val freshFinishedWhileFactoryHeld = freshProbeDone.await(500, MILLISECONDS)
            assertTrue(
                "fresh-generation prefetch() blocked producer while factory held EngineLeasePool monitor",
                freshFinishedWhileFactoryHeld,
            )

            // 4. Release the factory; worker finishes gen 1 (discarded as stale) and then runs gen 2 warmly.
            releaseFactory.countDown()
            worker.shutdown()
            assertTrue("worker did not drain", worker.awaitTermination(5, SECONDS))

            assertEquals(1, factoryCalls.get())
            assertEquals(1, createdEngines.size)
            assertFalse("engine should remain open in pool after warm reuse", createdEngines[0].closed.get())
            assertNull(activeGen.readyEmotion("Paragraph 1"))
            assertFalse(activeGen.isUnavailable())
            assertEquals(UkrainianEmotion.JOY, freshGen.readyEmotion("Paragraph 1 fresh"))
            assertFalse(freshGen.isUnavailable())

            // Closing pacing instances does not prematurely close the shared pool engine.
            activeGen.close()
            freshGen.close()
            assertFalse("closing pacing must not prematurely close pooled engine", createdEngines[0].closed.get())
            pool.retireCurrent()
            assertTrue("retireCurrent should close unleased engine", createdEngines[0].closed.get())
        } finally {
            releaseFactory.countDown()
            activeGen.close()
            freshGen.close()
            probeExecutor.shutdownNow()
            worker.shutdownNow()
        }
    }

    @Test
    fun cancelledWorkerWaitingOnWarmCheckDoesNotInvokeClassify() {
        class FakeEmotionEngine : AutoCloseable {
            override fun close() = Unit
        }

        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val pool = EngineLeasePool<FakeEmotionEngine>()
        val key = "emo|CPU|1|wait-cancel"
        val worker = Executors.newFixedThreadPool(2)
        val generation = AtomicInteger(1)
        val gen2EnteredIsWarm = CountDownLatch(1)
        val gen2ClassifyCalls = AtomicInteger(0)

        val gen1 = LiveEmotionPacing(
            executor = worker,
            cancelled = { false },
            isWarm = { pool.isWarm(key) },
            canStartColdInit = { true },
        ) {
            pool.acquire(key) {
                factoryEntered.countDown()
                releaseFactory.await(5, SECONDS)
                FakeEmotionEngine()
            }?.use { UkrainianEmotion.SADNESS }
        }
        val gen2 = LiveEmotionPacing(
            executor = worker,
            cancelled = { generation.get() != 2 },
            isWarm = {
                gen2EnteredIsWarm.countDown()
                pool.isWarm(key)
            },
            canStartColdInit = { false },
        ) {
            gen2ClassifyCalls.incrementAndGet()
            UkrainianEmotion.JOY
        }

        val probeExecutor = Executors.newSingleThreadExecutor()
        try {
            gen1.prefetch(listOf("Gen 1"))
            assertTrue(factoryEntered.await(5, SECONDS))

            generation.set(2)
            val prefetchReturned = CountDownLatch(1)
            probeExecutor.execute {
                gen2.prefetch(listOf("Gen 2"))
                prefetchReturned.countDown()
            }
            assertTrue(
                "gen2 prefetch() blocked producer while factory held EngineLeasePool monitor",
                prefetchReturned.await(500, MILLISECONDS),
            )
            assertTrue(gen2EnteredIsWarm.await(5, SECONDS))

            // Cancel gen 2 while its worker is blocked inside pool.isWarm(key).
            generation.set(3)
            releaseFactory.countDown()

            worker.shutdown()
            assertTrue(worker.awaitTermination(5, SECONDS))
            assertEquals(0, gen2ClassifyCalls.get())
            assertNull(gen2.readyEmotion("Gen 2"))
            assertFalse(gen2.isUnavailable())
        } finally {
            releaseFactory.countDown()
            gen1.close()
            gen2.close()
            probeExecutor.shutdownNow()
            worker.shutdownNow()
        }
    }

    @Test
    fun queueRejectionDuringColdInitRetriesCleanlyOnceWorkerFrees() {
        class FakeEmotionEngine : AutoCloseable {
            override fun close() = Unit
        }

        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)
        val pool = EngineLeasePool<FakeEmotionEngine>()
        val key = "emo|CPU|1|reject"
        val worker = ThreadPoolExecutor(1, 1, 0L, MILLISECONDS, ArrayBlockingQueue(1))
        val firstTwoDrained = CountDownLatch(2)
        val countingExecutor = Executor { runnable ->
            worker.execute {
                try {
                    runnable.run()
                } finally {
                    firstTwoDrained.countDown()
                }
            }
        }
        val generation = AtomicInteger(1)

        fun createPacing(targetGen: Int, emotion: UkrainianEmotion): LiveEmotionPacing = LiveEmotionPacing(
            executor = countingExecutor,
            cancelled = { generation.get() != targetGen },
            isWarm = { pool.isWarm(key) },
            canStartColdInit = { true },
        ) {
            pool.acquire(key) {
                factoryCalls.incrementAndGet()
                factoryEntered.countDown()
                releaseFactory.await(5, SECONDS)
                FakeEmotionEngine()
            }?.use { emotion }
        }

        val gen1 = createPacing(1, UkrainianEmotion.SADNESS)
        val gen2 = createPacing(2, UkrainianEmotion.FEAR)
        val gen3 = createPacing(3, UkrainianEmotion.JOY)
        val probeExecutor = Executors.newSingleThreadExecutor()

        try {
            gen1.prefetch(listOf("Gen 1"))
            assertTrue(factoryEntered.await(5, SECONDS))

            // Fill the single bounded queue slot with gen 2, then submit gen 3 which gets rejected.
            generation.set(2)
            val queuedDone = CountDownLatch(1)
            probeExecutor.execute {
                gen2.prefetch(listOf("Gen 2"))
                queuedDone.countDown()
            }
            assertTrue(queuedDone.await(500, MILLISECONDS))

            generation.set(3)
            val rejectedDone = CountDownLatch(1)
            probeExecutor.execute {
                gen3.prefetch(listOf("Gen 3"))
                rejectedDone.countDown()
            }
            assertTrue(rejectedDone.await(500, MILLISECONDS))
            assertFalse(gen3.isUnavailable())

            // Release factory and let gen 1 + gen 2 drain deterministically, then retry gen 3.
            releaseFactory.countDown()
            assertTrue("gen1+gen2 did not drain", firstTwoDrained.await(5, SECONDS))
            assertNull(gen3.readyEmotion("Gen 3"))

            gen3.prefetch(listOf("Gen 3"))
            worker.shutdown()
            assertTrue("worker did not drain gen3", worker.awaitTermination(5, SECONDS))
            assertEquals(1, factoryCalls.get())
            assertEquals(UkrainianEmotion.JOY, gen3.readyEmotion("Gen 3"))
            assertFalse(gen3.isUnavailable())
        } finally {
            releaseFactory.countDown()
            gen1.close()
            gen2.close()
            gen3.close()
            probeExecutor.shutdownNow()
            worker.shutdownNow()
        }
    }
}
