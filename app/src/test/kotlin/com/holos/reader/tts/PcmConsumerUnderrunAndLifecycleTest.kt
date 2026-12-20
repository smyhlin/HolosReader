package com.holos.reader.tts

import android.media.AudioTrack
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.remote.ReaderRequestCancellation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * G06 deterministic PCM consumer, pause/resume, low-water underrun, and generation-fencing tests (#146):
 * - Reproducible producer delays around the queue low-water point.
 * - Compares software queue frames vs remaining AudioTrack frames (confirming transient empty
 *   software queue alone does NOT trigger an audible pause when AudioTrack still has buffered frames).
 * - Verifies monotonic progress within a generation, zero repeated/dropped PCM across
 *   pause/resume/partial-writes/recovery, and generation fencing so an old writer cannot append
 *   after seek/stop.
 * - Clearly separates model-limited vs consumer-limited regimes.
 */
class PcmConsumerUnderrunAndLifecycleTest {

    private class FakeAudioTrackSink(
        private val maxWriteChunk: Int = Int.MAX_VALUE,
        private val writeDelayMs: Long = 0L,
        private val playThroughAt: Int? = null,
        private val onWriteAttempt: ((Int) -> Unit)? = null,
        private val failAfterWrites: Int? = null,
        private val failWithException: Boolean = false,
    ) : PcmAudioSink {
        private val lock = Any()
        private var state = AudioTrack.PLAYSTATE_STOPPED
        private var headFrames: Long = 0L
        private var underruns: Int = 0
        private val writtenSamples = ArrayList<Float>()
        val playTransitions = AtomicInteger(0)
        val pauseTransitions = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        private val writeCalls = AtomicInteger(0)

        override val playState: Int get() = synchronized(lock) { state }
        override val playbackHeadPosition: Int get() = synchronized(lock) { (headFrames and 0xFFFF_FFFFL).toInt() }
        override val underrunCount: Int get() = synchronized(lock) { underruns }

        val totalWritten: Long get() = synchronized(lock) { writtenSamples.size.toLong() }

        fun snapshotSamples(): FloatArray = synchronized(lock) { writtenSamples.toFloatArray() }

        fun advanceHead(deltaFrames: Long) = synchronized(lock) {
            if (state == AudioTrack.PLAYSTATE_PLAYING) {
                val target = (headFrames + deltaFrames).coerceAtMost(writtenSamples.size.toLong())
                if (headFrames + deltaFrames > writtenSamples.size.toLong()) {
                    underruns++
                }
                headFrames = target
            }
        }

        fun setRawHeadForWrapTest(rawHead: Long) = synchronized(lock) {
            headFrames = rawHead
        }

        override fun play() = synchronized(lock) {
            if (state != AudioTrack.PLAYSTATE_PLAYING) {
                state = AudioTrack.PLAYSTATE_PLAYING
                playTransitions.incrementAndGet()
            }
        }

        override fun pause() = synchronized(lock) {
            if (state == AudioTrack.PLAYSTATE_PLAYING) {
                state = AudioTrack.PLAYSTATE_PAUSED
                pauseTransitions.incrementAndGet()
            }
        }

        override fun flush() = synchronized(lock) { Unit }
        override fun stop() = synchronized(lock) { state = AudioTrack.PLAYSTATE_STOPPED }
        override fun release() {
            synchronized(lock) {
                state = AudioTrack.PLAYSTATE_STOPPED
                releaseCount.incrementAndGet()
            }
        }
        override fun setVolume(gain: Float) = Unit

        override fun write(samples: FloatArray, offset: Int, count: Int): Int {
            if (writeDelayMs > 0L) Thread.sleep(writeDelayMs)
            onWriteAttempt?.invoke(count)
            val callNum = writeCalls.incrementAndGet()
            if (failAfterWrites != null && callNum > failAfterWrites) {
                if (failWithException) throw IllegalStateException("Injected AudioTrack write failure")
                return AudioTrack.ERROR_DEAD_OBJECT
            }
            return synchronized(lock) {
                val toWrite = minOf(count, maxWriteChunk)
                for (i in 0 until toWrite) {
                    writtenSamples.add(samples[offset + i])
                }
                if (writtenSamples.size == playThroughAt) headFrames = writtenSamples.size.toLong()
                toWrite
            }
        }
    }

    private fun uniquePcm(startIndex: Int, length: Int): FloatArray =
        FloatArray(length) { i -> ((startIndex + i) % 10_000) / 10_000f }

    @Test
    fun stalledFinalHeadStopsWithoutChapterCreditOrConsumingTimer() {
        for (live in listOf(false, true)) {
            val sink = FakeAudioTrackSink(playThroughAt = 24_000)
            val queue = LinkedBlockingQueue<PlaybackPacket>().apply {
                add(PlaybackPacket.Audio(3, FloatArray(24_000)))
                add(PlaybackPacket.Audio(4, FloatArray(24_000)))
                add(PlaybackPacket.ChapterEnd)
            }
            var waitedMs = 0L
            val counters = GenerationCounters()
            val lock = ReentrantLock()
            val consumer = PcmConsumerEngine(
                sink = sink, sampleRate = 24_000, prebufferMs = if (live) 1200 else 200,
                recoverFromStarvation = live, queue = queue, gen = 1L, activeGen = AtomicLong(1L),
                sessionCancel = AtomicBoolean(), pausedFlag = AtomicBoolean(),
                pauseLock = lock, pauseChanged = lock.newCondition(), counters = counters,
                waitForDrainPoll = {
                    waitedMs += it
                    check(waitedMs <= 1_540L) { "Unbounded drain" }
                },
            )
            consumer.runLoop()
            assertTrue(waitedMs in 1_500L..1_540L)
            assertEquals(48_000L, consumer.totalFramesWritten)
            assertEquals(24_000L, counters.playedFrames.get())
            assertEquals(AudioTrack.PLAYSTATE_PAUSED, sink.playState)

            // Cover both a pending end-of-chapter timer and unobstructed auto-advance.
            val timer = SleepDeadlineTracker().apply { setChapterEnd(live) }
            var event = ProgressEvent.CHECKPOINT
            var advance = false
            var errors = 0
            consumer.drainResult.dispatch(
                cancelled = false, timer = timer,
                onComplete = { stopForSleep ->
                    event = ProgressEvent.AUDIO_CHAPTER_COMPLETE
                    advance = !stopForSleep
                },
                onStopped = { if (it) errors++ },
            )
            assertEquals(1, errors)
            assertEquals(ProgressEvent.CHECKPOINT, event)
            assertFalse(advance)
            assertEquals(if (live) SleepDeadlineTracker.END_OF_CHAPTER else 0, timer.selectedPreset)
            assertEquals(0L, ReadingProgressPolicy.computePagesDelta(event, 0, 3, 0, 3))
            assertFalse(ReadingProgressPolicy.shouldMarkFinished(event, 0, 1, 3, 5))
        }
    }

    @Test
    fun headReadFailureAfterProgressReportsOnlyOutputError() {
        var reads = 0
        val result = drainAudioTrack(
            writtenFrames = 48_000, sampleRate = 24_000,
            awaitPlayback = { true },
            readPosition = { if (++reads == 1) 24_000L else error("Route disconnected") },
            waitForPoll = { },
        )
        val events = mutableListOf<String>()
        result.dispatch(
            cancelled = false, timer = SleepDeadlineTracker(),
            onComplete = { events += "complete" },
            onStopped = { events += if (it) "error" else "stopped" },
        )
        assertEquals(listOf("error"), events)
    }

    @Test
    fun recoveringHeadCompletesOnceAtTargetAndConsumesChapterTimer() {
        var elapsed = 0L
        val timer = SleepDeadlineTracker().apply { setChapterEnd(true) }
        val result = drainAudioTrack(
            writtenFrames = 48_000, sampleRate = 24_000,
            awaitPlayback = { true },
            readPosition = {
                when {
                    elapsed < 1_480L -> 24_000L
                    elapsed < 2_960L -> 47_039L
                    else -> 47_040L
                }
            },
            waitForPoll = { elapsed += it },
        )
        val completions = mutableListOf<Boolean>()
        result.dispatch(
            cancelled = false, timer = timer,
            onComplete = { completions += it },
            onStopped = { error("Unexpected stop") },
        )
        assertEquals(2_960L, elapsed)
        assertEquals(listOf(true), completions)
        assertEquals(0, timer.selectedPreset)
    }

    @Test
    fun pauseLongerThanStallBudgetResumesWithoutPollingPausedHead() {
        var paused = false
        var time = 0L
        val result = drainAudioTrack(
            writtenFrames = 48_000, sampleRate = 24_000,
            awaitPlayback = {
                if (paused) {
                    time += 10_000L
                    paused = false
                }
                true
            },
            readPosition = {
                check(!paused)
                if (time < 10_000L) 24_000L else 48_000L
            },
            waitForPoll = { time += it; paused = true },
        )
        assertEquals(10_040L, time)
        assertEquals(AudioDrainResult.DRAINED, result)
    }

    @Test
    fun sleepExpiryStopsDrainBeforeAnotherHeadRead() {
        var clock = 0L
        val timer = SleepDeadlineTracker { clock }.apply { setDelayMs(40) }
        val result = drainAudioTrack(
            writtenFrames = 48_000, sampleRate = 24_000,
            awaitPlayback = { !timer.consumeIfExpired() },
            readPosition = { if (clock == 0L) 24_000L else 48_000L },
            waitForPoll = { clock += it },
        )
        assertEquals(AudioDrainResult.STOPPED, result)
        assertEquals(0, timer.selectedPreset)
    }

    @Test
    fun cancellationDuringLastReadOrCleanupSuppressesCompletionAndLateErrors() {
        var active = true
        val result = drainAudioTrack(
            writtenFrames = 48_000, sampleRate = 24_000,
            awaitPlayback = { active },
            readPosition = { active = false; 48_000L },
            waitForPoll = { error("Cancelled") },
        )
        assertEquals(AudioDrainResult.STOPPED, result)
        val timer = SleepDeadlineTracker().apply { setChapterEnd(true) }
        for (outcome in AudioDrainResult.entries) {
            outcome.dispatch(
                cancelled = true, timer = timer,
                onComplete = { error("Completed obsolete playback") },
                onStopped = { assertFalse(it) },
            )
        }
        assertEquals(SleepDeadlineTracker.END_OF_CHAPTER, timer.selectedPreset)
    }

    @Test
    fun shortFinalSeekMustActuallyPlayAndMissingOutputCannotComplete() {
        var head = 0L
        val result = drainAudioTrack(
            writtenFrames = 480, sampleRate = 24_000,
            awaitPlayback = { true },
            readPosition = { head },
            waitForPoll = { head += 240L },
        )
        assertEquals(AudioDrainResult.DRAINED, result)
        assertEquals(480L, head)
        for (written in listOf(0L, 480L)) {
            assertEquals(AudioDrainResult.OUTPUT_ERROR, drainAudioTrack(written, 24_000, { true }, { 0L }, {}))
        }
    }

    @Test
    fun transientEmptySoftwareQueueWithBufferedAudioTrackDoesNotClassifyAudiblePause() {
        val sampleRate = 24_000
        val sink = FakeAudioTrackSink(playThroughAt = 76_800)
        val queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val activeGen = AtomicLong(1L)
        val cancel = AtomicBoolean(false)
        val paused = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val pauseChanged = pauseLock.newCondition()
        val counters = GenerationCounters()
        val bufferingEvents = mutableListOf<Pair<Long, Boolean>>()
        val emptySamples = mutableListOf<Triple<Long, Long, Boolean>>() // (swFrames, trackRemaining, triggeredRefill)
        val observedTransientEmpty = CountDownLatch(1)
        val observedRefill = CountDownLatch(1)

        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 1200,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancel,
            pausedFlag = paused,
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = counters,
            pollTimeoutMs = 15L,
            onBufferingChanged = { g, b ->
                synchronized(bufferingEvents) { bufferingEvents += g to b }
                if (b) observedRefill.countDown()
            },
            onQueueEmptySample = { swFrames, trackRemaining, playbackStarted, triggeredRefill ->
                if (playbackStarted) {
                    synchronized(emptySamples) { emptySamples += Triple(swFrames, trackRemaining, triggeredRefill) }
                    if (swFrames == 0L && trackRemaining > 0L && !triggeredRefill) {
                        observedTransientEmpty.countDown()
                    }
                }
            },
        )

        val t = Thread({ consumer.runLoop() }, "G06ConsumerTest")
        t.start()

        val expected = ArrayList<Float>()
        fun pushPcm(blockIdx: Int, startVal: Int, frames: Int) {
            val arr = uniquePcm(startVal, frames)
            arr.forEach { expected.add(it) }
            queue.put(PlaybackPacket.Audio(blockIdx, arr))
        }

        // Phase 1: Supply 1.5s of PCM (> 1.2s prebuffer) -> AudioTrack starts playing.
        pushPcm(0, 0, 36_000)
        // Wait until AudioTrack has received all 36,000 frames.
        val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (sink.totalWritten < 36_000L && System.nanoTime() < deadline1) Thread.sleep(5)
        assertEquals(36_000L, sink.totalWritten)
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, sink.playState)

        // Advance playback head to 12,000 frames (24,000 frames = 1.0s STILL buffered in AudioTrack).
        sink.advanceHead(12_000L)

        // Phase 2: Software queue is now EMPTY, but AudioTrack still has 24,000 buffered frames.
        assertTrue("Consumer should observe transient empty software queue with remaining AudioTrack frames",
            observedTransientEmpty.await(2, TimeUnit.SECONDS))
        assertEquals("Transient empty software queue must NOT trigger refill pause", 0, consumer.refillPauseCount)
        assertTrue("Transient empty software queue must NOT fire buffering=true", bufferingEvents.isEmpty())
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, sink.playState)

        // Deliver next chunk before AudioTrack drains -> still zero refill pauses.
        pushPcm(0, 36_000, 12_000)
        val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (sink.totalWritten < 48_000L && System.nanoTime() < deadline2) Thread.sleep(5)
        assertEquals(0, consumer.refillPauseCount)

        // Phase 3: Now let AudioTrack drain completely to 48,000 (model-limited starvation).
        sink.advanceHead(36_000L)
        assertTrue("Fully drained AudioTrack must trigger refill hold", observedRefill.await(2, TimeUnit.SECONDS))
        assertEquals(1, consumer.refillPauseCount)
        assertEquals(AudioTrack.PLAYSTATE_PAUSED, sink.playState)
        assertEquals(listOf(1L to true), bufferingEvents)

        // Phase 4: Producer recovers with 1.2s+ PCM and ChapterEnd.
        pushPcm(1, 48_000, 14_400) // 600ms (still buffering)
        Thread.sleep(40)
        assertEquals("Should still hold until full 1200ms prebuffer is ready", AudioTrack.PLAYSTATE_PAUSED, sink.playState)

        pushPcm(1, 62_400, 14_400) // reaches 28,800 = 1200ms -> flushes & resumes!
        queue.put(PlaybackPacket.BlockEnd(1, 28_800L))
        queue.put(PlaybackPacket.ChapterEnd)
        t.join(5_000)
        assertFalse(t.isAlive)
        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(listOf(1L to true, 1L to false), bufferingEvents)
        assertArrayEquals("Recovered PCM must have zero repeated or dropped samples",
            expected.toFloatArray(), sink.snapshotSamples(), 0f)
    }

    @Test
    fun pauseResumeAndPartialWritesPreserveExactPcmAndMonotonicProgress() {
        val sampleRate = 24_000
        val partialWriteHit = CountDownLatch(1)
        val writeCount = AtomicInteger(0)
        val paused = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val pauseChanged = pauseLock.newCondition()

        val sink = FakeAudioTrackSink(
            maxWriteChunk = 4_000,
            playThroughAt = 44_800,
            onWriteAttempt = {
                if (writeCount.incrementAndGet() == 3) {
                    // Simulate user pause right in the middle of a multi-chunk packet write.
                    paused.set(true)
                    partialWriteHit.countDown()
                }
            },
        )
        val queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val activeGen = AtomicLong(1L)
        val cancel = AtomicBoolean(false)
        val counters = GenerationCounters()

        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 1200,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancel,
            pausedFlag = paused,
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = counters,
            pollTimeoutMs = 15L,
        )

        val expected = ArrayList<Float>()
        val p1 = uniquePcm(0, 28_800)
        val p2 = uniquePcm(28_800, 16_000)
        p1.forEach { expected.add(it) }
        p2.forEach { expected.add(it) }
        queue.put(PlaybackPacket.Audio(0, p1))
        queue.put(PlaybackPacket.BlockEnd(0, 28_800L))
        queue.put(PlaybackPacket.Audio(1, p2))
        queue.put(PlaybackPacket.BlockEnd(1, 16_000L))
        queue.put(PlaybackPacket.ChapterEnd)

        val t = Thread({ consumer.runLoop() }, "G06PauseResumeTest")
        t.start()

        assertTrue("Mid-packet pause trigger not hit", partialWriteHit.await(5, TimeUnit.SECONDS))
        val posBeforePause = consumer.readPlaybackPosition()
        sink.advanceHead(8_000L)
        val posDuringPause = consumer.readPlaybackPosition()
        assertTrue("Progress must be monotonic", posDuringPause >= posBeforePause)

        // Resume playback and advance head monotonically to completion.
        pauseLock.withLock {
            paused.set(false)
            pauseChanged.signalAll()
        }
        t.join(5_000)
        assertFalse(t.isAlive)
        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)

        val posAfterResume = consumer.readPlaybackPosition()
        assertTrue("Progress must remain monotonic after resume", posAfterResume >= posDuringPause)
        assertEquals(posAfterResume, counters.playedFrames.get())
        assertArrayEquals("Pause/resume across partial writes must not repeat or drop any PCM sample",
            expected.toFloatArray(), sink.snapshotSamples(), 0f)
    }

    @Test
    fun oldWriterCannotAppendOrMutateCountersAfterSeekOrStop() {
        val sampleRate = 24_000
        val activeGen = AtomicLong(1L)
        val gen1Cancel = AtomicBoolean(false)
        val gen1Counters = GenerationCounters()
        val gen1Sink = FakeAudioTrackSink(maxWriteChunk = 2_000, writeDelayMs = 10L)
        val gen1Queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val pauseLock = ReentrantLock()
        val pauseChanged = pauseLock.newCondition()

        val gen1Consumer = PcmConsumerEngine(
            sink = gen1Sink,
            sampleRate = sampleRate,
            prebufferMs = 100,
            recoverFromStarvation = true,
            queue = gen1Queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = gen1Cancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = gen1Counters,
            pollTimeoutMs = 10L,
        )

        val t1 = Thread({ gen1Consumer.runLoop() }, "G06OldGen")
        t1.start()
        gen1Queue.put(PlaybackPacket.Audio(0, uniquePcm(0, 12_000)))
        val waitStart = System.nanoTime()
        while (gen1Sink.totalWritten == 0L && System.nanoTime() - waitStart < TimeUnit.SECONDS.toNanos(3)) {
            Thread.sleep(5)
        }
        assertTrue(gen1Sink.totalWritten > 0L)

        // Seek / stop -> bump activeGen to 2 and cancel Gen 1.
        activeGen.set(2L)
        gen1Cancel.set(true)
        t1.join(5_000)
        assertFalse(t1.isAlive)
        val writtenAtStop = gen1Sink.totalWritten

        // Attempting to enqueue more packets into Gen 1 or read playback position on Gen 1
        // must NOT append to Gen 1 sink or corrupt Gen 2 counters.
        gen1Queue.put(PlaybackPacket.Audio(0, uniquePcm(99_000, 4_000)))
        val gen2Counters = GenerationCounters()
        val gen2Sink = FakeAudioTrackSink(playThroughAt = 4_800)
        val gen2Queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val gen2Consumer = PcmConsumerEngine(
            sink = gen2Sink,
            sampleRate = sampleRate,
            prebufferMs = 100,
            recoverFromStarvation = true,
            queue = gen2Queue,
            gen = 2L,
            activeGen = activeGen,
            sessionCancel = AtomicBoolean(false),
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = gen2Counters,
            pollTimeoutMs = 10L,
        )
        val gen2Expected = uniquePcm(500, 4_800)
        gen2Queue.put(PlaybackPacket.Audio(3, gen2Expected))
        gen2Queue.put(PlaybackPacket.ChapterEnd)

        val t2 = Thread({ gen2Consumer.runLoop() }, "G06NewGen")
        t2.start()
        t2.join(5_000)
        assertFalse(t2.isAlive)

        assertEquals("Stopped Gen 1 sink must not receive any additional frames", writtenAtStop, gen1Sink.totalWritten)
        assertArrayEquals("Gen 2 sink must contain strictly Gen 2 PCM", gen2Expected, gen2Sink.snapshotSamples(), 0f)
        assertEquals(4_800L, gen2Counters.playedFrames.get())
    }

    @Test
    fun consumerLimitedBackpressureKeepsAudioTrackFedWithZeroRefillPauses() {
        val sampleRate = 24_000
        // Slow consumer sink (consumer-limited) while producer rapidly fills the software queue.
        val sink = FakeAudioTrackSink(maxWriteChunk = 4_800, writeDelayMs = 15L, playThroughAt = 48_000)
        val queue = LinkedBlockingQueue<PlaybackPacket>(8)
        val activeGen = AtomicLong(1L)
        val cancel = AtomicBoolean(false)
        val counters = GenerationCounters()
        val pauseLock = ReentrantLock()
        val pauseChanged = pauseLock.newCondition()

        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 400,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = counters,
            pollTimeoutMs = 10L,
        )

        val t = Thread({ consumer.runLoop() }, "G06ConsumerLimited")
        t.start()

        val maxObservedQueueSize = AtomicInteger(0)
        val totalExpectedFrames = 10 * 4_800L
        for (i in 0 until 10) {
            queue.put(PlaybackPacket.Audio(0, uniquePcm(i * 4_800, 4_800)))
            maxObservedQueueSize.updateAndGet { maxOf(it, queue.size) }
        }
        queue.put(PlaybackPacket.ChapterEnd)
        t.join(5_000)
        assertFalse(t.isAlive)

        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(totalExpectedFrames, sink.totalWritten)
        assertEquals("Consumer-limited regime must have ZERO refill pauses", 0, consumer.refillPauseCount)
        assertTrue("Software queue should build up under consumer backpressure (maxQueue=${maxObservedQueueSize.get()})",
            maxObservedQueueSize.get() >= 2)
    }

    @Test
    fun staleConsumerBlockedAfterTrackBuildCannotOverwriteOrClearSupersedingSession() {
        val sampleRate = 24_000
        val trackOwner = TrackOwnershipCoordinator<PcmAudioSink>()
        val activeGen = AtomicLong(1L)
        val pauseLock = ReentrantLock()
        val pauseChanged = pauseLock.newCondition()

        val aReachedBarrier = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val aSyncStarted = AtomicInteger(0)
        val bSyncStarted = AtomicInteger(0)

        val sinkA = FakeAudioTrackSink(playThroughAt = 4_800)
        val cancelA = AtomicBoolean(false)
        val queueA = LinkedBlockingQueue<PlaybackPacket>().apply {
            add(PlaybackPacket.Audio(0, uniquePcm(0, 4_800)))
            add(PlaybackPacket.ChapterEnd)
        }
        val consumerA = PcmConsumerEngine(
            sink = sinkA,
            sampleRate = sampleRate,
            prebufferMs = 100,
            recoverFromStarvation = false,
            queue = queueA,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancelA,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = GenerationCounters(),
            trackOwner = trackOwner,
            beforeTrackPublish = {
                aReachedBarrier.countDown()
                assertTrue(releaseA.await(5, TimeUnit.SECONDS))
            },
            syncWorkerFactory = { keepRunning ->
                Thread({
                    aSyncStarted.incrementAndGet()
                    while (keepRunning()) {
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    }
                }, "SyncA")
            },
        )
        val threadA = Thread({ consumerA.runLoop() }, "ConsumerA")
        threadA.start()
        assertTrue(aReachedBarrier.await(5, TimeUnit.SECONDS))

        // Supersede session A with session B while A is paused between AudioTrack build and publish.
        cancelA.set(true)
        activeGen.set(2L)
        trackOwner.interruptAndDetachSync()

        val bPublished = CountDownLatch(1)
        val releaseBWrite = CountDownLatch(1)
        val sinkB = FakeAudioTrackSink(playThroughAt = 4_800)
        val cancelB = AtomicBoolean(false)
        val queueB = LinkedBlockingQueue<PlaybackPacket>()
        val countersB = GenerationCounters()
        val consumerB = PcmConsumerEngine(
            sink = sinkB,
            sampleRate = sampleRate,
            prebufferMs = 100,
            recoverFromStarvation = false,
            queue = queueB,
            gen = 2L,
            activeGen = activeGen,
            sessionCancel = cancelB,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = countersB,
            trackOwner = trackOwner,
            syncWorkerFactory = { keepRunning ->
                Thread({
                    bSyncStarted.incrementAndGet()
                    bPublished.countDown()
                    while (keepRunning()) {
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    }
                }, "SyncB")
            },
        )
        val threadB = Thread({ consumerB.runLoop() }, "ConsumerB")
        threadB.start()
        assertTrue("B must publish track and start sync worker", bPublished.await(5, TimeUnit.SECONDS))
        assertTrue(trackOwner.isOwner(sinkB))
        val bSyncWorker = trackOwner.syncWorker
        assertTrue(bSyncWorker != null)

        // Now let stale A resume and attempt to publish and clean up.
        releaseA.countDown()
        threadA.join(5_000)
        assertFalse(threadA.isAlive)

        // Stale A must have released its own track exactly once, never started sync, and left B's ownership intact.
        assertEquals(1, sinkA.releaseCount.get())
        assertEquals(0L, sinkA.totalWritten)
        assertEquals(0, aSyncStarted.get())
        assertTrue("B must remain the sole track owner after A exits", trackOwner.isOwner(sinkB))
        assertTrue("B's sync worker must remain attached", trackOwner.syncWorker === bSyncWorker)

        // Feed B and verify it writes and drains cleanly.
        val expectedB = uniquePcm(100, 4_800)
        queueB.put(PlaybackPacket.Audio(1, expectedB))
        queueB.put(PlaybackPacket.ChapterEnd)
        releaseBWrite.countDown()
        threadB.join(5_000)
        assertFalse(threadB.isAlive)

        assertEquals(AudioDrainResult.DRAINED, consumerB.drainResult)
        assertArrayEquals(expectedB, sinkB.snapshotSamples(), 0f)
        assertEquals(4_800L, countersB.playedFrames.get())
        assertEquals(1, bSyncStarted.get())
        assertEquals(1, sinkB.releaseCount.get())
    }

    @Test
    fun reversePublicationOrderAllowsNewerSessionToTakeOwnershipCleanly() {
        val sampleRate = 24_000
        val trackOwner = TrackOwnershipCoordinator<PcmAudioSink>()
        val activeGen = AtomicLong(1L)
        val pauseLock = ReentrantLock()
        val pauseChanged = pauseLock.newCondition()

        val aPublished = CountDownLatch(1)
        val sinkA = FakeAudioTrackSink()
        val cancelA = AtomicBoolean(false)
        val queueA = LinkedBlockingQueue<PlaybackPacket>()
        val consumerA = PcmConsumerEngine(
            sink = sinkA,
            sampleRate = sampleRate,
            prebufferMs = 100,
            recoverFromStarvation = false,
            queue = queueA,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancelA,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = GenerationCounters(),
            trackOwner = trackOwner,
            syncWorkerFactory = { keepRunning ->
                Thread({
                    aPublished.countDown()
                    while (keepRunning()) {
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    }
                }, "SyncA")
            },
        )
        val threadA = Thread({ consumerA.runLoop() }, "ConsumerA")
        threadA.start()
        assertTrue(aPublished.await(5, TimeUnit.SECONDS))
        assertTrue(trackOwner.isOwner(sinkA))

        // Supersede A after A published; let B publish before A finishes unwinding.
        cancelA.set(true)
        activeGen.set(2L)
        trackOwner.interruptAndDetachSync()

        val sinkB = FakeAudioTrackSink(playThroughAt = 4_800)
        val cancelB = AtomicBoolean(false)
        val queueB = LinkedBlockingQueue<PlaybackPacket>().apply {
            add(PlaybackPacket.Audio(2, uniquePcm(200, 4_800)))
            add(PlaybackPacket.ChapterEnd)
        }
        val countersB = GenerationCounters()
        val consumerB = PcmConsumerEngine(
            sink = sinkB,
            sampleRate = sampleRate,
            prebufferMs = 100,
            recoverFromStarvation = false,
            queue = queueB,
            gen = 2L,
            activeGen = activeGen,
            sessionCancel = cancelB,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseChanged,
            counters = countersB,
            trackOwner = trackOwner,
        )
        val threadB = Thread({ consumerB.runLoop() }, "ConsumerB")
        threadB.start()
        threadA.join(5_000)
        threadB.join(5_000)
        assertFalse(threadA.isAlive)
        assertFalse(threadB.isAlive)

        assertEquals(AudioDrainResult.DRAINED, consumerB.drainResult)
        assertEquals(4_800L, sinkB.totalWritten)
        assertEquals(4_800L, countersB.playedFrames.get())
        assertEquals(1, sinkA.releaseCount.get())
        assertEquals(1, sinkB.releaseCount.get())
    }

    @Test
    fun cancelledConsumerWithoutReplacementReleasesTrackOnceWithoutStartingSync() {
        val trackOwner = TrackOwnershipCoordinator<PcmAudioSink>()
        val activeGen = AtomicLong(1L)
        val cancel = AtomicBoolean(true)
        val syncStarted = AtomicInteger(0)
        val sink = FakeAudioTrackSink()
        val pauseLock = ReentrantLock()
        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = 24_000,
            prebufferMs = 100,
            recoverFromStarvation = false,
            queue = LinkedBlockingQueue(),
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
            trackOwner = trackOwner,
            syncWorkerFactory = {
                Thread({ syncStarted.incrementAndGet() }, "SyncShouldNotStart")
            },
        )
        consumer.runLoop()
        assertEquals(1, sink.releaseCount.get())
        assertEquals(0, syncStarted.get())
        assertEquals(null, trackOwner.currentTrack)
        assertEquals(null, trackOwner.syncWorker)
    }

    private fun runSteadyStateWriteFailureScenario(failWithException: Boolean) {
        val sampleRate = 24_000
        val tempWav = java.io.File.createTempFile("r539-wav-", ".wav")
        try {
            val readLease = OfflineStorageManager.acquireRead(tempWav)
            assertTrue("Expected initial read lease", readLease != null)
            val fileClosed = AtomicBoolean(false)
            val queue = LinkedBlockingQueue<PlaybackPacket>(48)
            val activeGen = AtomicLong(1L)
            val sessionCancel = AtomicBoolean(false)
            val pauseLock = ReentrantLock()
            val counters = GenerationCounters()
            lateinit var producerThread: Thread

            // First write flushes the 200ms prebuffer (1 chunk of 8,192 frames > 4,800 frames);
            // the second write (steady-state) injects a negative return or exception.
            val sink = FakeAudioTrackSink(
                failAfterWrites = 1,
                failWithException = failWithException,
            )
            val consumer = PcmConsumerEngine(
                sink = sink,
                sampleRate = sampleRate,
                prebufferMs = 200,
                recoverFromStarvation = false,
                queue = queue,
                gen = 1L,
                activeGen = activeGen,
                sessionCancel = sessionCancel,
                pausedFlag = AtomicBoolean(false),
                pauseLock = pauseLock,
                pauseChanged = pauseLock.newCondition(),
                counters = counters,
                onOutputFailure = { producerThread.interrupt() },
            )
            producerThread = Thread({
                try {
                    for (chunk in 0 until 120) {
                        if (sessionCancel.get() || activeGen.get() != 1L) break
                        val pkt = PlaybackPacket.Audio(0, FloatArray(8_192))
                        while (!sessionCancel.get() && activeGen.get() == 1L) {
                            try {
                                if (queue.offer(pkt, 100, TimeUnit.MILLISECONDS)) break
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                        }
                    }
                    if (!sessionCancel.get() && activeGen.get() == 1L) {
                        queue.offer(PlaybackPacket.ChapterEnd, 100, TimeUnit.MILLISECONDS)
                    }
                } finally {
                    fileClosed.set(true)
                    readLease!!.close()
                }
            }, "R539OfflineProducer")

            val consumerThread = Thread({ consumer.runLoop() }, "R539Consumer")
            producerThread.start()
            consumerThread.start()

            consumerThread.join(5_000)
            producerThread.join(5_000)
            assertFalse("Consumer must exit promptly after steady-state write failure", consumerThread.isAlive)
            assertFalse("Producer must exit promptly instead of retrying a full queue forever", producerThread.isAlive)
            assertTrue("Offline WAV handle must be closed", fileClosed.get())
            assertTrue("Session must be cancelled on write failure", sessionCancel.get())
            assertTrue("outputWriteFailed must be captured before cancel", consumer.outputWriteFailed)
            assertEquals(AudioDrainResult.OUTPUT_ERROR, consumer.drainResult)

            // Write lease must be acquirable immediately without pressing Stop again.
            val writeLease = OfflineStorageManager.acquireWrite(tempWav)
            assertTrue("Write lease must be available once producer releases read lease", writeLease != null)
            writeLease!!.close()

            // Cleanup dispatch must report exactly one output error, preserve END_OF_CHAPTER timer, and never complete.
            val timer = SleepDeadlineTracker().apply { setChapterEnd(true) }
            val errors = AtomicInteger(0)
            val completions = AtomicInteger(0)
            consumer.drainResult.dispatch(
                cancelled = !(!sessionCancel.get() && activeGen.get() == 1L) && !consumer.outputWriteFailed,
                timer = timer,
                onComplete = { completions.incrementAndGet() },
                onStopped = { isError -> if (isError) errors.incrementAndGet() },
            )
            assertEquals(1, errors.get())
            assertEquals(0, completions.get())
            assertEquals(SleepDeadlineTracker.END_OF_CHAPTER, timer.selectedPreset)
        } finally {
            tempWav.delete()
        }
    }

    @Test
    fun steadyStateNegativeWriteCancelsProducerReleasesLeaseAndReportsSingleError() {
        runSteadyStateWriteFailureScenario(failWithException = false)
    }

    @Test
    fun steadyStateWriteExceptionCancelsProducerReleasesLeaseAndReportsSingleError() {
        runSteadyStateWriteFailureScenario(failWithException = true)
    }

    @Test
    fun normalStopAndSupersedingSeekStaySilentOnWriteFailure() {
        val sampleRate = 24_000
        val activeGen = AtomicLong(1L)
        val cancelA = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val queueA = LinkedBlockingQueue<PlaybackPacket>().apply {
            add(PlaybackPacket.Audio(0, FloatArray(8_192)))
            add(PlaybackPacket.Audio(0, FloatArray(8_192)))
        }
        // Cancel A right before the second write returns negative (simulating stop/flush during write).
        val writeCount = AtomicInteger(0)
        val sinkA = FakeAudioTrackSink(
            onWriteAttempt = {
                if (writeCount.incrementAndGet() == 2) {
                    cancelA.set(true)
                    activeGen.set(2L)
                }
            },
            failAfterWrites = 1,
            failWithException = false,
        )
        val consumerA = PcmConsumerEngine(
            sink = sinkA,
            sampleRate = sampleRate,
            prebufferMs = 200,
            recoverFromStarvation = false,
            queue = queueA,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = cancelA,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
        )
        consumerA.runLoop()
        assertFalse("Cancelled session must not record an output write failure", consumerA.outputWriteFailed)
        assertEquals(AudioDrainResult.STOPPED, consumerA.drainResult)
        val errors = AtomicInteger(0)
        consumerA.drainResult.dispatch(
            cancelled = true,
            timer = SleepDeadlineTracker(),
            onComplete = { error("Must not complete") },
            onStopped = { if (it) errors.incrementAndGet() },
        )
        assertEquals(0, errors.get())
    }

    private fun runSingleBlockAbLoopScenario(
        speechFrames: Int,
        chunkSizes: List<Int> = listOf(speechFrames),
        pauseFrames: Int = 6_240,
        passes: Int = 3,
        sampleRate: Int = 24_000,
        prebufferMs: Int = 1_200,
        includeTrailingBlock: Boolean = false,
    ): Triple<List<Pair<Int, Long>>, List<Int?>, FloatArray> {
        val blocks = buildList {
            add(ReaderBlock(0, BlockType.PARAGRAPH, "Короткий абзац."))
            if (includeTrailingBlock) {
                add(ReaderBlock(1, BlockType.PARAGRAPH, "Наступний абзац."))
            }
        }
        val expectedPcm = ArrayList<Float>()
        val queue = LinkedBlockingQueue<PlaybackPacket>(64)
        val markers = ArrayList<Pair<Int, Long>>()
        val activeGen = AtomicLong(1L)
        val sessionCancel = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val counters = GenerationCounters()
        val sink = FakeAudioTrackSink()
        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = prebufferMs,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = sessionCancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = counters,
            pollTimeoutMs = 10L,
            waitForDrainPoll = { sink.advanceHead(sink.totalWritten) },
            onBlockMarker = { blockIdx, startFrame -> markers.add(blockIdx to startFrame) },
        )

        var block0Passes = 0
        val producer = Thread {
            RemoteLiveBlockRunner.run(
                generation = 1L,
                isCurrent = { !sessionCancel.get() && activeGen.get() == 1L },
                consentStillCurrent = { true },
                cancel = ReaderRequestCancellation { sessionCancel.get() },
                blocks = blocks,
                startIdx = 0,
                sampleRate = sampleRate,
                abLoopBounds = { if (block0Passes < passes) 0 to 0 else -1 to -1 },
                streamBlock = { blockIdx, _, feed, setPauseMs ->
                    setPauseMs(pauseFrames * 1000 / sampleRate)
                    if (blockIdx == 0) {
                        block0Passes++
                        var offset = 0
                        for (chunkSize in chunkSizes) {
                            val chunk = uniquePcm(block0Passes * 100 + offset, chunkSize)
                            expectedPcm.addAll(chunk.toList())
                            feed(chunk)
                            offset += chunkSize
                        }
                    } else {
                        val chunk = uniquePcm(9_000, speechFrames)
                        expectedPcm.addAll(chunk.toList())
                        feed(chunk)
                    }
                    true
                },
                onAudio = { idx, samples -> queue.put(PlaybackPacket.Audio(idx, samples)) },
                onBlockComplete = { idx, frames, pause ->
                    expectedPcm.addAll(pause.toList())
                    queue.put(PlaybackPacket.Audio(idx, pause))
                    queue.put(PlaybackPacket.BlockEnd(idx, frames))
                },
                onChapterEnd = { queue.put(PlaybackPacket.ChapterEnd) },
            )
        }
        producer.start()
        consumer.runLoop()
        producer.join(2_000)

        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(expectedPcm.size.toLong(), consumer.totalFramesWritten)
        val written = sink.snapshotSamples()
        assertArrayEquals(expectedPcm.toFloatArray(), written, 0f)

        val track = BlockTimingTrack(
            blockId = 0,
            granularity = TimingGranularity.SENTENCE,
            startFrame = 0L,
            speechFrames = speechFrames.toLong(),
            spans = listOf(TimedTextSpan(0, blocks[0].text.length, 0L, speechFrames.toLong())),
        )
        val passStride = (speechFrames + pauseFrames).toLong()
        val resolvedStarts = (0 until passes).map { pass ->
            val probeFrame = pass * passStride + 2_400L
            val active = markers.lastOrNull { probeFrame > it.second }
            if (active == null || active.first != 0) {
                null
            } else {
                PlaybackTimingResolver.resolveAtBlockElapsed(track, 0, probeFrame - active.second).wordStart
            }
        }
        return Triple(markers, resolvedStarts, written)
    }

    @Test
    fun singleBlockAbLoopEmitsMarkerPerPassAndRestartsHighlightUnderTarget() {
        val (markers, resolvedStarts, written) = runSingleBlockAbLoopScenario(
            speechFrames = 12_000,
            pauseFrames = 6_240,
            passes = 3,
        )
        assertEquals(54_720, written.size)
        assertEquals(listOf(0 to 0L, 0 to 18_240L, 0 to 36_480L), markers)
        assertEquals(listOf<Int?>(0, 0, 0), resolvedStarts)
    }

    @Test
    fun singleBlockAbLoopBoundariesAroundStartupTargetEmitThreeMarkers() {
        for (speechFrames in listOf(22_559, 22_560, 22_561)) {
            val stride = (speechFrames + 6_240).toLong()
            val (markers, resolvedStarts, written) = runSingleBlockAbLoopScenario(
                speechFrames = speechFrames,
                pauseFrames = 6_240,
                passes = 3,
            )
            assertEquals("speechFrames=$speechFrames total", (stride * 3L).toInt(), written.size)
            assertEquals(
                "speechFrames=$speechFrames markers",
                listOf(0 to 0L, 0 to stride, 0 to stride * 2L),
                markers,
            )
            assertEquals("speechFrames=$speechFrames highlights", listOf<Int?>(0, 0, 0), resolvedStarts)
        }
    }

    @Test
    fun singleBlockAbLoopSplitChunksEmitOneMarkerPerPass() {
        val (markers, resolvedStarts, written) = runSingleBlockAbLoopScenario(
            speechFrames = 12_000,
            chunkSizes = listOf(4_000, 4_000, 4_000),
            pauseFrames = 6_240,
            passes = 3,
        )
        assertEquals(54_720, written.size)
        assertEquals(listOf(0 to 0L, 0 to 18_240L, 0 to 36_480L), markers)
        assertEquals(listOf<Int?>(0, 0, 0), resolvedStarts)
    }

    @Test
    fun singleBlockAbLoopClearingAdvancesToNextBlockAndCompletesOnce() {
        val (markers, resolvedStarts, written) = runSingleBlockAbLoopScenario(
            speechFrames = 12_000,
            pauseFrames = 6_240,
            passes = 2,
            includeTrailingBlock = true,
        )
        assertEquals(54_720, written.size)
        assertEquals(listOf(0 to 0L, 0 to 18_240L, 1 to 36_480L), markers)
        assertEquals(listOf<Int?>(0, 0), resolvedStarts)
    }

    @Test
    fun singleBlockAbLoopStarvationRecoveryPreservesOrderAndMarkers() {
        val sampleRate = 24_000
        val speechFrames = 12_000
        val pauseFrames = 6_240
        val stride = (speechFrames + pauseFrames).toLong()
        val queue = LinkedBlockingQueue<PlaybackPacket>(64)
        val markers = ArrayList<Pair<Int, Long>>()
        val bufferingEvents = ArrayList<Boolean>()
        val expectedPcm = ArrayList<Float>()
        val activeGen = AtomicLong(1L)
        val sessionCancel = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val sink = FakeAudioTrackSink()
        val enteredRefill = CountDownLatch(1)
        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 1_200,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = sessionCancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
            pollTimeoutMs = 10L,
            waitForDrainPoll = { sink.advanceHead(sink.totalWritten) },
            onBufferingChanged = { _, buffering ->
                bufferingEvents.add(buffering)
                if (buffering) enteredRefill.countDown()
            },
            onQueueEmptySample = { _, _, _, _ ->
                // Drain written audio so starvation recovery triggers deterministically once pass 1 finishes.
                if (sink.totalWritten >= stride) sink.advanceHead(sink.totalWritten)
            },
            onBlockMarker = { blockIdx, startFrame -> markers.add(blockIdx to startFrame) },
        )

        fun appendPass(passNum: Int, splitAt: Int? = null) {
            if (splitAt != null) {
                val c1 = uniquePcm(passNum * 100, splitAt)
                val c2 = uniquePcm(passNum * 100 + splitAt, speechFrames - splitAt)
                expectedPcm.addAll(c1.toList())
                expectedPcm.addAll(c2.toList())
                queue.put(PlaybackPacket.Audio(0, c1))
                queue.put(PlaybackPacket.Audio(0, c2))
            } else {
                val s = uniquePcm(passNum * 100, speechFrames)
                expectedPcm.addAll(s.toList())
                queue.put(PlaybackPacket.Audio(0, s))
            }
            val p = FloatArray(pauseFrames)
            expectedPcm.addAll(p.toList())
            queue.put(PlaybackPacket.Audio(0, p))
            queue.put(PlaybackPacket.BlockEnd(0, speechFrames.toLong()))
        }

        // Pass 1 is below the 28,800-frame startup target, so BlockEnd triggers startup flush.
        appendPass(1)
        val worker = Thread { consumer.runLoop() }.apply { start() }
        assertTrue("Expected starvation recovery after pass 1 drained", enteredRefill.await(3, TimeUnit.SECONDS))

        // While recovering, queue pass 2 (< target) + BlockEnd + pass 3 (reaches target) + ChapterEnd.
        appendPass(2, splitAt = 6_000)
        appendPass(3)
        queue.put(PlaybackPacket.ChapterEnd)
        worker.join(3_000)

        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(listOf(true, false), bufferingEvents)
        assertEquals(stride * 3L, consumer.totalFramesWritten)
        assertArrayEquals(expectedPcm.toFloatArray(), sink.snapshotSamples(), 0f)
        assertEquals(listOf(0 to 0L, 0 to stride, 0 to stride * 2L), markers)
    }

    @Test
    fun singleBlockAbLoopMidBlockStarvationDoesNotAddDuplicateChunkMarker() {
        val sampleRate = 24_000
        val speechFrames = 12_000
        val pauseFrames = 6_240
        val stride = (speechFrames + pauseFrames).toLong()
        val queue = LinkedBlockingQueue<PlaybackPacket>(64)
        val markers = ArrayList<Pair<Int, Long>>()
        val expectedPcm = ArrayList<Float>()
        val activeGen = AtomicLong(1L)
        val sessionCancel = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val sink = FakeAudioTrackSink()
        val enteredRefill = CountDownLatch(1)
        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 500, // 12,000 frames target so chunk 1 alone starts playback
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = sessionCancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
            pollTimeoutMs = 10L,
            waitForDrainPoll = { sink.advanceHead(sink.totalWritten) },
            onBufferingChanged = { _, buffering -> if (buffering) enteredRefill.countDown() },
            onQueueEmptySample = { _, _, _, _ ->
                if (sink.totalWritten >= 12_000L) sink.advanceHead(sink.totalWritten)
            },
            onBlockMarker = { blockIdx, startFrame -> markers.add(blockIdx to startFrame) },
        )

        val pass1Chunk1 = uniquePcm(1, 12_000)
        expectedPcm.addAll(pass1Chunk1.toList())
        queue.put(PlaybackPacket.Audio(0, pass1Chunk1))

        val worker = Thread { consumer.runLoop() }.apply { start() }
        assertTrue("Expected mid-block starvation recovery", enteredRefill.await(3, TimeUnit.SECONDS))

        // Finish pass 1 with another speech chunk and pause while recovering, then start pass 2.
        val pass1Chunk2 = uniquePcm(200, 4_000)
        val pass1Pause = FloatArray(pauseFrames)
        val pass2Speech = uniquePcm(400, speechFrames)
        val pass2Pause = FloatArray(pauseFrames)
        expectedPcm.addAll(pass1Chunk2.toList())
        expectedPcm.addAll(pass1Pause.toList())
        expectedPcm.addAll(pass2Speech.toList())
        expectedPcm.addAll(pass2Pause.toList())

        queue.put(PlaybackPacket.Audio(0, pass1Chunk2))
        queue.put(PlaybackPacket.Audio(0, pass1Pause))
        queue.put(PlaybackPacket.BlockEnd(0, 16_000L))
        queue.put(PlaybackPacket.Audio(0, pass2Speech))
        queue.put(PlaybackPacket.Audio(0, pass2Pause))
        queue.put(PlaybackPacket.BlockEnd(0, speechFrames.toLong()))
        queue.put(PlaybackPacket.ChapterEnd)
        worker.join(3_000)

        val pass1Total = 12_000L + 4_000L + pauseFrames.toLong()
        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(pass1Total + stride, consumer.totalFramesWritten)
        assertArrayEquals(expectedPcm.toFloatArray(), sink.snapshotSamples(), 0f)
        // Only one marker for pass 1 (at 0) and one for pass 2 (at pass1Total).
        assertEquals(listOf(0 to 0L, 0 to pass1Total), markers)
    }

    private data class CapturedLiveMarker(
        val blockIndex: Int,
        val startFrame: Long,
        val liveTiming: LiveBlockTimingHolder?,
    )

    private fun runDelayedAbRepeatTimingScenario(
        pass2FinalTrack: (blockIdx: Int, speechFrames: Long) -> BlockTimingTrack,
    ) {
        val sampleRate = 24_000
        val speechFrames = 36_000
        val pauseFrames = 6_240
        val stride = (speechFrames + pauseFrames).toLong()
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Перше речення абзацу А."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Абзац Б у циклі."),
        )
        val queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val markerQueue = ConcurrentLinkedQueue<CapturedLiveMarker>()
        val pass1Block0Enqueued = CountDownLatch(1)
        val pass2Block0Seeded = CountDownLatch(1)
        val releasePass2Response = CountDownLatch(1)
        val pass2Block0Delivered = CountDownLatch(1)
        val activeGen = AtomicLong(1L)
        val sessionCancel = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val occurrenceCounter = AtomicLong(0L)
        var activeProducerTiming: LiveBlockTimingHolder? = null
        val sink = FakeAudioTrackSink()
        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 1_200,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = sessionCancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
            pollTimeoutMs = 10L,
            waitForDrainPoll = { sink.advanceHead(sink.totalWritten) },
            onLiveBlockMarker = { blockIdx, startFrame, timing ->
                markerQueue.add(CapturedLiveMarker(blockIdx, startFrame, timing))
                if (blockIdx == 0 && timing?.occurrenceId == 1L) {
                    pass1Block0Enqueued.countDown()
                }
            },
        )

        var block0Passes = 0
        val producer = Thread {
            try {
                RemoteLiveBlockRunner.run(
                    generation = 1L,
                    isCurrent = { !sessionCancel.get() && activeGen.get() == 1L },
                    consentStillCurrent = { true },
                    cancel = ReaderRequestCancellation { sessionCancel.get() },
                    blocks = blocks,
                    startIdx = 0,
                    sampleRate = sampleRate,
                    abLoopBounds = { if (block0Passes < 2) 0 to 1 else -1 to -1 },
                    streamBlock = { blockIdx, _, feed, setPauseMs ->
                        setPauseMs(pauseFrames * 1000 / sampleRate)
                        val holder = LiveBlockTimingHolder(occurrenceCounter.incrementAndGet(), blockIdx)
                        activeProducerTiming = holder
                        // Seed block-only before response arrives, matching ReaderApiV1.kt:413-421.
                        holder.track = BlockTimingTrack(blockIdx, TimingGranularity.BLOCK, 0L, 0L, emptyList())
                        if (blockIdx == 0) {
                            block0Passes++
                            if (block0Passes == 1) {
                                holder.track = BlockTimingTrack(
                                    blockId = 0,
                                    granularity = TimingGranularity.SENTENCE,
                                    startFrame = 0L,
                                    speechFrames = speechFrames.toLong(),
                                    spans = listOf(TimedTextSpan(0, 4, 0L, speechFrames.toLong())),
                                )
                            } else {
                                pass2Block0Seeded.countDown()
                                assertTrue("Timed out releasing pass 2 response", releasePass2Response.await(3, TimeUnit.SECONDS))
                                holder.track = pass2FinalTrack(blockIdx, speechFrames.toLong())
                                pass2Block0Delivered.countDown()
                            }
                        } else {
                            holder.track = BlockTimingTrack(
                                blockId = 1,
                                granularity = TimingGranularity.SENTENCE,
                                startFrame = 0L,
                                speechFrames = speechFrames.toLong(),
                                spans = listOf(TimedTextSpan(0, 5, 0L, speechFrames.toLong())),
                            )
                        }
                        repeat(6) { chunkIdx ->
                            feed(uniquePcm(blockIdx * 1000 + chunkIdx * 6_000, 6_000))
                        }
                        true
                    },
                    onAudio = { idx, samples ->
                        val holder = activeProducerTiming?.takeIf { it.blockIndex == idx }
                        queue.put(PlaybackPacket.Audio(idx, samples, holder))
                    },
                    onBlockComplete = { idx, frames, pause ->
                        val holder = activeProducerTiming?.takeIf { it.blockIndex == idx }
                        queue.put(PlaybackPacket.Audio(idx, pause, holder))
                        queue.put(PlaybackPacket.BlockEnd(idx, frames))
                        if (activeProducerTiming === holder) activeProducerTiming = null
                    },
                    onChapterEnd = { queue.put(PlaybackPacket.ChapterEnd) },
                )
            } finally {
                activeProducerTiming = null
            }
        }

        val consumerThread = Thread { consumer.runLoop() }.apply { start() }
        producer.start()

        var currentMarker: CapturedLiveMarker? = null
        fun resolveAt(playedFrame: Long): Pair<ActiveHighlight?, TimingSource> {
            while (true) {
                val head = markerQueue.peek() ?: break
                if (playedFrame > head.startFrame) {
                    currentMarker = markerQueue.poll()
                } else {
                    break
                }
            }
            val cm = currentMarker ?: return null to TimingSource.BLOCK_ONLY
            val track = cm.liveTiming?.track
            val elapsed = (playedFrame - cm.startFrame).coerceAtLeast(0L)
            return PlaybackTimingResolver.resolveAtBlockElapsed(track, cm.blockIndex, elapsed) to
                TimingSource.forTrack(track, hasEstimatedTimeline = true)
        }

        assertTrue("Expected pass 1 block 0 marker", pass1Block0Enqueued.await(3, TimeUnit.SECONDS))
        // Head frame 12,000 before requesting pass 2 of block 0.
        val (h12, s12) = resolveAt(12_000L)
        assertEquals(0, h12?.wordStart)
        assertEquals(4, h12?.wordEnd)
        assertEquals(TimingSource.VALIDATED_SENTENCE, s12)

        // Wait until pass 2 of block 0 has been requested and pre-seeded with block-only timing.
        assertTrue("Expected pass 2 block 0 seed", pass2Block0Seeded.await(3, TimeUnit.SECONDS))
        val (h14, s14) = resolveAt(14_400L)
        assertEquals("Audible pass 1 must stay [0,4) while pass 2 is block-only pending", 0, h14?.wordStart)
        assertEquals(4, h14?.wordEnd)
        assertEquals(TimingSource.VALIDATED_SENTENCE, s14)

        // Release pass 2 response with its own final timing while head is still in pass 1.
        releasePass2Response.countDown()
        assertTrue("Expected pass 2 delivery", pass2Block0Delivered.await(3, TimeUnit.SECONDS))
        val (h16, s16) = resolveAt(16_800L)
        assertEquals("Audible pass 1 must stay [0,4) after pass 2 updates its own holder", 0, h16?.wordStart)
        assertEquals(4, h16?.wordEnd)
        assertEquals(TimingSource.VALIDATED_SENTENCE, s16)

        producer.join(3_000)
        consumerThread.join(3_000)
        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(stride * 4L, consumer.totalFramesWritten) // A, B, A, B

        // Advance head to pass 2 of block 0 and verify it uses its own timing track.
        val expectedPass2Track = pass2FinalTrack(0, speechFrames.toLong())
        val (hPass2, sPass2) = resolveAt(stride * 2L + 12_000L)
        if (expectedPass2Track.granularity == TimingGranularity.SENTENCE) {
            assertEquals(2, hPass2?.wordStart)
            assertEquals(8, hPass2?.wordEnd)
            assertEquals(TimingSource.VALIDATED_SENTENCE, sPass2)
        } else {
            assertEquals(null, hPass2?.wordStart)
            assertEquals(null, hPass2?.wordEnd)
            assertEquals(TimingSource.BLOCK_ONLY, sPass2)
        }
    }

    @Test
    fun liveAbLoopKeepsAudibleSentenceWhenNextPassIsPendingAndAppliesDifferentSpansNextPass() {
        runDelayedAbRepeatTimingScenario { blockIdx, speechFrames ->
            BlockTimingTrack(
                blockId = blockIdx,
                granularity = TimingGranularity.SENTENCE,
                startFrame = 0L,
                speechFrames = speechFrames,
                spans = listOf(TimedTextSpan(2, 8, 0L, speechFrames)),
            )
        }
    }

    @Test
    fun liveAbLoopKeepsAudibleSentenceWhenNextPassDowngradesToBlockOnly() {
        runDelayedAbRepeatTimingScenario { blockIdx, speechFrames ->
            BlockTimingTrack(
                blockId = blockIdx,
                granularity = TimingGranularity.BLOCK,
                startFrame = 0L,
                speechFrames = speechFrames,
                spans = emptyList(),
            )
        }
    }

    @Test
    fun liveAbLoopRepeatedPassesClearAndCancelKeepTimingRetentionBounded() {
        val sampleRate = 24_000
        val speechFrames = 12_000
        val pauseFrames = 6_240
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Абзац нуль."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Абзац один."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Абзац два після циклу."),
        )
        val queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val pendingMarkers = ConcurrentLinkedQueue<CapturedLiveMarker>()
        val seenOccurrenceIds = ArrayList<Long>()
        var maxRetained = 0
        var currentMarker: CapturedLiveMarker? = null
        val activeGen = AtomicLong(1L)
        val sessionCancel = AtomicBoolean(false)
        val pauseLock = ReentrantLock()
        val occurrenceCounter = AtomicLong(0L)
        var activeProducerTiming: LiveBlockTimingHolder? = null
        val sink = FakeAudioTrackSink()

        fun advanceAndBoundMarkers(playedFrame: Long) {
            while (true) {
                val head = pendingMarkers.peek() ?: break
                if (playedFrame > head.startFrame) {
                    currentMarker = pendingMarkers.poll()
                } else {
                    break
                }
            }
            val retained = pendingMarkers.size + (if (currentMarker != null) 1 else 0)
            if (retained > maxRetained) maxRetained = retained
        }

        val consumer = PcmConsumerEngine(
            sink = sink,
            sampleRate = sampleRate,
            prebufferMs = 1_200,
            recoverFromStarvation = true,
            queue = queue,
            gen = 1L,
            activeGen = activeGen,
            sessionCancel = sessionCancel,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
            pollTimeoutMs = 10L,
            waitForDrainPoll = { sink.advanceHead(sink.totalWritten) },
            onLiveBlockMarker = { blockIdx, startFrame, timing ->
                if (timing != null) seenOccurrenceIds.add(timing.occurrenceId)
                pendingMarkers.add(CapturedLiveMarker(blockIdx, startFrame, timing))
                // Simulate sync thread advancing to the newest written start frame.
                advanceAndBoundMarkers(startFrame + 1L)
            },
        )

        var block0Passes = 0
        val producer = Thread {
            try {
                RemoteLiveBlockRunner.run(
                    generation = 1L,
                    isCurrent = { !sessionCancel.get() && activeGen.get() == 1L },
                    consentStillCurrent = { true },
                    cancel = ReaderRequestCancellation { sessionCancel.get() },
                    blocks = blocks,
                    startIdx = 0,
                    sampleRate = sampleRate,
                    abLoopBounds = { if (block0Passes < 20) 0 to 1 else -1 to -1 },
                    streamBlock = { blockIdx, _, feed, setPauseMs ->
                        setPauseMs(pauseFrames * 1000 / sampleRate)
                        val holder = LiveBlockTimingHolder(occurrenceCounter.incrementAndGet(), blockIdx)
                        holder.track = BlockTimingTrack(
                            blockId = blockIdx,
                            granularity = TimingGranularity.SENTENCE,
                            startFrame = 0L,
                            speechFrames = speechFrames.toLong(),
                            spans = listOf(TimedTextSpan(0, 4, 0L, speechFrames.toLong())),
                        )
                        activeProducerTiming = holder
                        if (blockIdx == 0) block0Passes++
                        feed(uniquePcm(holder.occurrenceId.toInt() * 10, speechFrames))
                        true
                    },
                    onAudio = { idx, samples ->
                        val holder = activeProducerTiming?.takeIf { it.blockIndex == idx }
                        queue.put(PlaybackPacket.Audio(idx, samples, holder))
                    },
                    onBlockComplete = { idx, frames, pause ->
                        val holder = activeProducerTiming?.takeIf { it.blockIndex == idx }
                        queue.put(PlaybackPacket.Audio(idx, pause, holder))
                        queue.put(PlaybackPacket.BlockEnd(idx, frames))
                        if (activeProducerTiming === holder) activeProducerTiming = null
                    },
                    onChapterEnd = { queue.put(PlaybackPacket.ChapterEnd) },
                )
            } finally {
                activeProducerTiming = null
            }
        }
        producer.start()
        consumer.runLoop()
        producer.join(3_000)

        assertEquals(AudioDrainResult.DRAINED, consumer.drainResult)
        assertEquals(41, seenOccurrenceIds.size) // 20 x (block 0, block 1) + block 2 after clearing repeat
        assertEquals((1L..41L).toList(), seenOccurrenceIds)
        assertTrue("Retained timing holders must stay bounded, got $maxRetained", maxRetained <= 4)
        assertEquals(0, pendingMarkers.size)
        assertEquals(2, currentMarker?.blockIndex)
        assertEquals(41L, currentMarker?.liveTiming?.occurrenceId)

        // Cancellation / seek fence drops queued packets and clears producer/marker references.
        val cancelActiveGen = AtomicLong(2L)
        val cancelFlag = AtomicBoolean(false)
        val cancelQueue = LinkedBlockingQueue<PlaybackPacket>(8)
        val cancelMarkers = ConcurrentLinkedQueue<CapturedLiveMarker>()
        val cancelSink = FakeAudioTrackSink()
        val cancelHolder = LiveBlockTimingHolder(99L, 0)
        cancelQueue.put(PlaybackPacket.Audio(0, uniquePcm(1, 6_000), cancelHolder))
        val cancelConsumer = PcmConsumerEngine(
            sink = cancelSink,
            sampleRate = sampleRate,
            prebufferMs = 1_200,
            recoverFromStarvation = false,
            queue = cancelQueue,
            gen = 2L,
            activeGen = cancelActiveGen,
            sessionCancel = cancelFlag,
            pausedFlag = AtomicBoolean(false),
            pauseLock = pauseLock,
            pauseChanged = pauseLock.newCondition(),
            counters = GenerationCounters(),
            pollTimeoutMs = 10L,
            onLiveBlockMarker = { blockIdx, startFrame, timing ->
                cancelMarkers.add(CapturedLiveMarker(blockIdx, startFrame, timing))
            },
        )
        // Simulate superseding seek bumping activeGen before consumer flushes buffered packet.
        cancelFlag.set(true)
        cancelActiveGen.set(3L)
        cancelConsumer.runLoop()
        assertEquals(AudioDrainResult.STOPPED, cancelConsumer.drainResult)
        assertEquals(0L, cancelConsumer.totalFramesWritten)
        assertTrue(cancelMarkers.isEmpty())
    }
}
