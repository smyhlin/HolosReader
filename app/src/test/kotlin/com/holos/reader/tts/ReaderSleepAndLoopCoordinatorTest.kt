package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.MediaOverlayClip
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReaderSleepAndLoopCoordinatorTest {

    private class FakeClockScheduler {
        data class Scheduled(val fireAtMs: Long, val task: Runnable, var cancelled: Boolean = false)
        var nowMs: Long = 0L
        val scheduled = mutableListOf<Scheduled>()

        val schedule: (Long, Runnable) -> (() -> Unit) = { delayMs, task ->
            val entry = Scheduled(nowMs + delayMs, task)
            scheduled.add(entry)
            val cancel: () -> Unit = { entry.cancelled = true }
            cancel
        }

        fun advanceBy(deltaMs: Long) {
            nowMs += deltaMs
            val due = scheduled.filter { !it.cancelled && it.fireAtMs <= nowMs }.sortedBy { it.fireAtMs }
            scheduled.removeAll(due.toSet())
            for (item in due) {
                if (!item.cancelled) item.task.run()
            }
        }
    }

    @Test
    fun timedSleepDuringAuthoredAudioStopsActiveAndPausedSessionsAndClearsSelectionOnce() {
        val clock = FakeClockScheduler()
        var stopCalls = 0
        var releaseCount = 0
        val player = object : OverlayAudioPlayer {
            override var isPlaying: Boolean = false
            override var currentPositionMs: Long = 1_000L
            override val durationMs: Long = 10_000L
            override fun seekToMs(positionMs: Long) { currentPositionMs = positionMs }
            override fun setSpeed(speed: Float, keepPaused: Boolean) = Unit
            override fun start() { isPlaying = true }
            override fun pause() { isPlaying = false }
            override fun setOnCompletionListener(listener: (() -> Unit)?) = Unit
            override fun setOnErrorListener(listener: ((Int, Int) -> Boolean)?) = Unit
            override fun release() { isPlaying = false; releaseCount++ }
        }
        val overlayController = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = object : OverlayResumePersistence {
                override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) = Unit
            },
            mainPoster = object : OverlayMainPoster {
                override fun post(runnable: Runnable) = runnable.run()
                override fun postDelayed(runnable: Runnable, delayMs: Long) = Unit
                override fun removeCallbacks(runnable: Runnable) = Unit
            },
            playerFactory = { _, _ -> player },
            audioExtractor = { _, path -> File("/virtual/$path") },
        )
        val doc = MediaOverlayDocument(
            "ch1.smil", 0, "ch1.xhtml",
            listOf(MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "audio/ch1.mp3", "audio/ch1.mp3", 0L, 10_000L)),
        )
        val chapter = ParsedChapter(
            blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Line.", anchorId = "p0")),
            anchorToBlock = mapOf("p0" to 0),
        )

        val coordinator = ReaderSleepAndLoopCoordinator(
            scheduleDelayed = clock.schedule,
            onTimedSleepExpired = {
                stopCalls++
                overlayController.stop()
            },
        )

        // 1. Active playing Media Overlay session stopped when 1-minute timer fires.
        overlayController.startOverlay("b1", File("/virtual/b1.epub"), doc, chapter, startClipIndex = 0)
        assertTrue(overlayController.isPlaying)
        coordinator.setSleepTimerMinutes(1)
        assertEquals(1, coordinator.sleepTimerPreset)

        clock.advanceBy(59_999L)
        assertTrue(overlayController.isPlaying)
        assertEquals(0, stopCalls)

        clock.advanceBy(1L)
        assertEquals(1, stopCalls)
        assertEquals(0, coordinator.sleepTimerPreset)
        assertFalse(overlayController.isPlaying)
        assertEquals(1, releaseCount)

        // Advancing further never fires again.
        clock.advanceBy(120_000L)
        assertEquals(1, stopCalls)

        // 2. Paused Media Overlay session also stops cleanly and releases player on sleep expiry.
        overlayController.startOverlay("b1", File("/virtual/b1.epub"), doc, chapter, startClipIndex = 0)
        overlayController.pauseIfPlaying(immediate = true)
        assertTrue(overlayController.isPaused)
        coordinator.setSleepTimerMinutes(1)
        clock.advanceBy(60_000L)
        assertEquals(2, stopCalls)
        assertFalse(overlayController.isPlaying)
        assertFalse(overlayController.isPaused)
        assertEquals(2, releaseCount)
        assertEquals(0, coordinator.sleepTimerPreset)
    }

    @Test
    fun endOfChapterSuppressesAutoAdvanceOnceAndLeavesNormalAdvanceIntactWhenOff() {
        val clock = FakeClockScheduler()
        val coordinator = ReaderSleepAndLoopCoordinator(
            scheduleDelayed = clock.schedule,
            onTimedSleepExpired = {},
        )

        // With timer off, auto-advance is NOT suppressed.
        assertFalse(coordinator.consumeChapterEndStop())

        // Arm End of Chapter -> preset is -1, first completion consumes and clears it.
        coordinator.setSleepAtChapterEnd(true)
        assertEquals(-1, coordinator.sleepTimerPreset)
        assertTrue(coordinator.sleepAtChapterEnd)

        assertTrue(coordinator.consumeChapterEndStop())
        assertEquals(0, coordinator.sleepTimerPreset)
        assertFalse(coordinator.sleepAtChapterEnd)

        // Next chapter completion proceeds normally.
        assertFalse(coordinator.consumeChapterEndStop())
    }

    @Test
    fun abLoopDisabledInAuthoredAudioAndModeSwitchClearsPendingTtsLoopAndChapterEndStop() {
        val clock = FakeClockScheduler()
        var clearedTtsCount = 0
        var expiredCount = 0
        val coordinator = ReaderSleepAndLoopCoordinator(
            scheduleDelayed = clock.schedule,
            onTimedSleepExpired = { expiredCount++ },
            onClearTtsSleepAndLoop = { clearedTtsCount++ },
        )

        assertFalse(ReaderSleepAndLoopCoordinator.isAbLoopSupported(AudioPlaybackMode.MEDIA_OVERLAY, hasMediaOverlay = true))
        assertTrue(ReaderSleepAndLoopCoordinator.isAbLoopSupported(AudioPlaybackMode.MEDIA_OVERLAY, hasMediaOverlay = false))
        assertTrue(ReaderSleepAndLoopCoordinator.isAbLoopSupported(AudioPlaybackMode.SYNTHESIZED_TTS, hasMediaOverlay = true))

        coordinator.setSleepAtChapterEnd(true)
        assertTrue(coordinator.sleepAtChapterEnd)

        // Switching modes clears sleepAtChapterEnd, cancels timers, and clears TTS loop/sleep state.
        coordinator.onAudioModeChanged()
        assertFalse(coordinator.sleepAtChapterEnd)
        assertEquals(0, coordinator.sleepTimerPreset)
        assertEquals(1, clearedTtsCount)

        coordinator.setSleepTimerMinutes(1)
        coordinator.onAudioModeChanged()
        clock.advanceBy(120_000L)
        assertEquals(0, expiredCount)
        assertEquals(2, clearedTtsCount)
    }
}
