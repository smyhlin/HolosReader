package com.holos.reader.tts

import com.holos.tts.FlashSrOnnx
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sin

class PipelinedFlashSrStreamTest {

    private val rate = 24_000

    private fun source(count: Int, phaseOffset: Double = 0.0): FloatArray =
        FloatArray(count) { i -> (sin((i + phaseOffset) / 97.0) * 0.35).toFloat() }

    private fun deterministicEnhance(extended: FloatArray, dry: FloatArray): FloatArray =
        FloatArray(dry.size) { i -> dry[i] + 0.09f + (extended[i / 2] * 0.05f) }

    @Test
    fun multiChunkAndShortPartialWindowsMatchSynchronousSampleForSampleAnd8msJoins() {
        val longUtterance = source(63_019)
        val shortUtterance = source(3_127, phaseOffset = 500.0)
        val longSlices = listOf(0 to 7_500, 7_500 to 24_000, 24_000 to 41_234, 41_234 to longUtterance.size)

        val syncOutputs = mutableListOf<Pair<FloatArray, Boolean>>()
        run {
            val s1 = FlashSrPcmStream(rate, { false }, ::deterministicEnhance) { pcm, final ->
                syncOutputs += pcm.copyOf() to final
            }
            for ((from, to) in longSlices) s1.push(longUtterance.copyOfRange(from, to))
            s1.finish()

            val s2 = FlashSrPcmStream(rate, { false }, ::deterministicEnhance) { pcm, final ->
                syncOutputs += pcm.copyOf() to final
            }
            s2.push(shortUtterance.copyOf())
            s2.finish()
        }

        val pipeOutputs = CopyOnWriteArrayList<Pair<FloatArray, Boolean>>()
        val exitCount = AtomicInteger(0)
        val pipeline = PipelinedFlashSrStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = ::deterministicEnhance,
            onOutput = { pcm, final -> pipeOutputs += pcm.copyOf() to final },
            onWorkerExit = { exitCount.incrementAndGet() },
            queueCapacity = 2,
        )

        // Mutate caller buffers immediately after push() to verify ownership copy isolation.
        for ((from, to) in longSlices) {
            val buf = longUtterance.copyOfRange(from, to)
            pipeline.push(buf)
            buf.fill(-99f)
        }
        pipeline.endUtterance()
        val shortBuf = shortUtterance.copyOf()
        pipeline.push(shortBuf)
        shortBuf.fill(99f)
        pipeline.endUtterance()
        pipeline.finish()
        pipeline.finish() // Idempotent finish must not flush twice.
        pipeline.close()

        assertTrue(pipeline.awaitWorkerExit(1_000))
        assertEquals(1, exitCount.get())
        assertEquals(syncOutputs.size, pipeOutputs.size)
        for (idx in syncOutputs.indices) {
            assertEquals("final flag mismatch at chunk $idx", syncOutputs[idx].second, pipeOutputs[idx].second)
            assertArrayEquals("sample mismatch at chunk $idx", syncOutputs[idx].first, pipeOutputs[idx].first, 0f)
        }

        // Verify canonical 48 kHz lengths and 8 ms dry joins on window boundaries.
        val expectedTotal48k = (longUtterance.size + shortUtterance.size) * 2
        assertEquals(expectedTotal48k, pipeOutputs.sumOf { it.first.size })
        val dryLong = FlashSrOnnx.resampleLinear(longUtterance, rate, 48_000)
        val blendFrames = 48_000 * 8 / 1000 // 384
        assertEquals(dryLong[0], pipeOutputs[0].first[0], 1e-6f)
        assertEquals(dryLong[47_999], pipeOutputs[0].first.last(), 1e-6f)
        assertEquals(dryLong[48_000], pipeOutputs[1].first[0], 1e-6f)
        assertTrue(pipeOutputs[0].first[blendFrames] > dryLong[blendFrames])
    }

    @Test
    fun preservesExactBlockBoundaryOrderAndMixedPassthroughOrdering() {
        val block0UtteranceA = source(28_500, phaseOffset = 10.0)
        val block0Pause = FloatArray(8_640) { 0f }
        val block0UtteranceB = source(9_100, phaseOffset = 40.0)
        val block1Holos = source(25_200, phaseOffset = 80.0)
        val block1RolePause = FloatArray(6_480) { 0f }
        val block1Supertonic48k = FloatArray(12_000) { i -> (sin(i / 31.0) * 0.25).toFloat() }
        val block2ShortTail = source(1_500, phaseOffset = 120.0)

        val syncEvents = mutableListOf<String>()
        val syncPcm = mutableListOf<FloatArray>()
        fun runSyncUtterance(blockIdx: Int, samples: FloatArray) {
            val s = FlashSrPcmStream(rate, { false }, ::deterministicEnhance) { pcm, final ->
                syncEvents += "audio:$blockIdx:${pcm.size}:$final"
                syncPcm += pcm.copyOf()
            }
            s.push(samples)
            s.finish()
        }
        syncEvents += "begin:0"
        runSyncUtterance(0, block0UtteranceA)
        syncEvents += "pass:0:${block0Pause.size}"
        syncPcm += block0Pause.copyOf()
        runSyncUtterance(0, block0UtteranceB)
        syncEvents += "end:0"
        syncEvents += "begin:1"
        runSyncUtterance(1, block1Holos)
        syncEvents += "pass:1:${block1RolePause.size}"
        syncPcm += block1RolePause.copyOf()
        syncEvents += "pass:1:${block1Supertonic48k.size}"
        syncPcm += block1Supertonic48k.copyOf()
        syncEvents += "end:1"
        syncEvents += "begin:2"
        runSyncUtterance(2, block2ShortTail)
        syncEvents += "end:2"

        val pipeEvents = CopyOnWriteArrayList<String>()
        val pipePcm = CopyOnWriteArrayList<FloatArray>()
        var activeBlock = -1
        val pipeline = PipelinedFlashSrStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = ::deterministicEnhance,
            onOutput = { pcm, final ->
                pipeEvents += "audio:$activeBlock:${pcm.size}:$final"
                pipePcm += pcm.copyOf()
            },
            onPassthrough = { pcm ->
                pipeEvents += "pass:$activeBlock:${pcm.size}"
                pipePcm += pcm.copyOf()
            },
            onBlockBegin = { blockIdx, _ ->
                activeBlock = blockIdx
                pipeEvents += "begin:$blockIdx"
            },
            onBlockBoundary = { blockIdx, _ ->
                pipeEvents += "end:$blockIdx"
            },
            queueCapacity = 2,
        )

        pipeline.beginBlock(0, 100L)
        pipeline.push(block0UtteranceA)
        pipeline.endUtterance()
        pipeline.passthrough(block0Pause)
        pipeline.push(block0UtteranceB)
        pipeline.endUtterance()
        pipeline.markBlockEnd(0, 100L)

        pipeline.beginBlock(1, 200L)
        pipeline.push(block1Holos)
        pipeline.endUtterance()
        pipeline.passthrough(block1RolePause)
        pipeline.passthrough(block1Supertonic48k)
        pipeline.markBlockEnd(1, 200L)

        pipeline.beginBlock(2, 300L)
        pipeline.push(block2ShortTail)
        pipeline.endUtterance()
        pipeline.markBlockEnd(2, 300L)

        pipeline.finish()
        pipeline.close()

        assertTrue(pipeline.awaitWorkerExit(1_000))
        assertEquals(syncEvents, pipeEvents.toList())
        assertEquals(syncPcm.size, pipePcm.size)
        for (i in syncPcm.indices) {
            assertArrayEquals("PCM mismatch at event $i", syncPcm[i], pipePcm[i], 0f)
        }
    }

    @Test
    fun boundedQueueEnforcesBackpressureUntilWorkerConsumes() {
        val workerEnteredEnhance = CountDownLatch(1)
        val allowEnhanceToFinish = CountDownLatch(1)
        val pipeline = PipelinedFlashSrStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = { extended, dry ->
                workerEnteredEnhance.countDown()
                assertTrue(allowEnhanceToFinish.await(5, TimeUnit.SECONDS))
                deterministicEnhance(extended, dry)
            },
            onOutput = { _, _ -> },
            queueCapacity = 2,
        )

        // Chunk 0 triggers FlashSR inference on the worker and blocks on allowEnhanceToFinish.
        pipeline.push(source(25_000))
        assertTrue(workerEnteredEnhance.await(2, TimeUnit.SECONDS))

        // Fill the 2-slot bounded queue while the worker is busy.
        pipeline.push(source(1_000))
        pipeline.push(source(1_000))

        val blockedPushFinished = CountDownLatch(1)
        val producer = Thread {
            pipeline.push(source(1_000))
            blockedPushFinished.countDown()
        }
        producer.start()

        // Must stay blocked while queue is full.
        assertFalse("producer should backpressure when queue is full", blockedPushFinished.await(80, TimeUnit.MILLISECONDS))

        // Unblock worker; producer must then complete promptly.
        allowEnhanceToFinish.countDown()
        assertTrue(blockedPushFinished.await(2, TimeUnit.SECONDS))
        producer.join(2_000)
        pipeline.finish()
        pipeline.close()
        assertTrue(pipeline.awaitWorkerExit(1_000))
    }

    @Test
    fun terminalWorkerErrorPropagatesAndUnblocksBlockedProducerImmediately() {
        val enteredOutput = CountDownLatch(1)
        val triggerFailure = CountDownLatch(1)
        val exitCount = AtomicInteger(0)

        val pipeline = PipelinedFlashSrStream(
            inputRate = rate,
            isCancelled = { false },
            enhanceWithDry = ::deterministicEnhance,
            onOutput = { _, _ ->
                enteredOutput.countDown()
                assertTrue(triggerFailure.await(5, TimeUnit.SECONDS))
                throw IllegalStateException("downstream sink failed")
            },
            onWorkerExit = { exitCount.incrementAndGet() },
            queueCapacity = 1,
        )

        // Trigger first window emission so worker blocks inside onOutput.
        pipeline.push(source(25_000))
        assertTrue(enteredOutput.await(2, TimeUnit.SECONDS))

        // Fill the 1-slot queue.
        pipeline.push(source(1_000))

        // Next push blocks on the full queue until worker throws.
        val producerError = AtomicReference<Throwable?>()
        val producerDone = CountDownLatch(1)
        val producer = Thread {
            try {
                pipeline.push(source(1_000))
            } catch (t: Throwable) {
                producerError.set(t)
            } finally {
                producerDone.countDown()
            }
        }
        producer.start()
        assertFalse(producerDone.await(60, TimeUnit.MILLISECONDS))

        val failStartNs = System.nanoTime()
        triggerFailure.countDown()
        assertTrue("producer must unblock immediately on worker error", producerDone.await(1, TimeUnit.SECONDS))
        val unblockMs = (System.nanoTime() - failStartNs) / 1_000_000L
        assertTrue("expected fast unblock, took ${unblockMs}ms", unblockMs < 500L)
        assertTrue(producerError.get() is IllegalStateException)
        assertEquals("downstream sink failed", producerError.get()?.message)
        assertTrue(pipeline.hasFailed())

        try {
            pipeline.finish()
            fail("finish() should rethrow terminal worker error")
        } catch (expected: IllegalStateException) {
            assertEquals("downstream sink failed", expected.message)
        }

        pipeline.close()
        assertTrue(pipeline.awaitWorkerExit(1_000))
        assertEquals(1, exitCount.get())
    }

    @Test
    fun cancelAndStaleGenerationSuppressPublicationAndHoldLeaseUntilInFlightFinishes() {
        val currentGen = AtomicInteger(1)
        val sessionGen = 1
        val inFlightStarted = CountDownLatch(1)
        val releaseInFlight = CountDownLatch(1)
        val leaseReleasedCount = AtomicInteger(0)
        val publishedAfterCancel = AtomicBoolean(false)
        val publishedCount = AtomicInteger(0)

        val pipeline = PipelinedFlashSrStream(
            inputRate = rate,
            isCancelled = { currentGen.get() != sessionGen },
            enhanceWithDry = { extended, dry ->
                inFlightStarted.countDown()
                // Simulate uninterruptible native ONNX JNI inference.
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var released = false
                while (!released && System.nanoTime() < deadlineNs) {
                    try {
                        released = releaseInFlight.await(100, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        // Native JNI ignores Java thread interrupts until inference returns.
                    }
                }
                assertTrue("timed out waiting for releaseInFlight", released)
                deterministicEnhance(extended, dry)
            },
            onOutput = { _, _ ->
                publishedCount.incrementAndGet()
                if (currentGen.get() != sessionGen) publishedAfterCancel.set(true)
            },
            onBlockBoundary = { _, _ ->
                publishedCount.incrementAndGet()
                if (currentGen.get() != sessionGen) publishedAfterCancel.set(true)
            },
            onWorkerExit = { leaseReleasedCount.incrementAndGet() },
            queueCapacity = 2,
            stopTimeoutMs = 40L,
        )

        pipeline.beginBlock(0, 1L)
        pipeline.push(source(25_000))
        assertTrue(inFlightStarted.await(2, TimeUnit.SECONDS))
        pipeline.push(source(5_000))
        pipeline.markBlockEnd(0, 1L)

        // Simulate seek/voice/model change (stale generation) + non-blocking stop/close.
        currentGen.incrementAndGet()
        val closeStartNs = System.nanoTime()
        pipeline.close()
        val closeMs = (System.nanoTime() - closeStartNs) / 1_000_000L

        assertTrue("close() should bound stop wait, took ${closeMs}ms", closeMs < 400L)
        assertEquals("FlashSR lease must stay held while native inference is in flight", 0, leaseReleasedCount.get())

        // Allow in-flight inference to finish; worker must suppress publication and release lease once.
        releaseInFlight.countDown()
        assertTrue("worker must exit cleanly with no thread leak", pipeline.awaitWorkerExit(1_000))
        assertEquals(1, leaseReleasedCount.get())
        assertFalse("stale generation must not publish audio or block boundaries", publishedAfterCancel.get())
        assertEquals(0, publishedCount.get())
        assertNotNull(pipeline)
    }
}
