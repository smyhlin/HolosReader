package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.tts.UkrainianEmotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit.SECONDS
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
        val pacing = LiveEmotionPacing(Executor { it.run() }, { false }) {
            attempts++
            null
        }
        pacing.prefetch(listOf("Next"))
        pacing.prefetch(listOf("More"))
        assertEquals(1, attempts)
        assertNull(pacing.readyEmotion("More"))
    }
}
