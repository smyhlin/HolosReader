package com.holos.reader.tts

import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared sleep-timer, end-of-chapter stop, and A-B repeat routing policy across
 * both synthesized TTS and Authored Audio (EPUB Media Overlay) playback modes.
 */
class ReaderSleepAndLoopCoordinator(
    private val scheduleDelayed: (delayMs: Long, task: Runnable) -> (() -> Unit) = defaultScheduler(),
    private val onTimedSleepExpired: () -> Unit,
    private val onSleepStateChanged: () -> Unit = {},
    private val onClearTtsSleepAndLoop: () -> Unit = {},
) {
    private val timerGen = AtomicLong(0L)
    private var cancelScheduled: (() -> Unit)? = null

    @Volatile
    var sleepTimerPreset: Int = 0
        private set

    @Volatile
    var sleepAtChapterEnd: Boolean = false
        private set

    fun setSleepTimerMinutes(minutes: Int) {
        cancelPendingTimer()
        sleepAtChapterEnd = false
        val clamped = minutes.coerceAtLeast(0)
        sleepTimerPreset = clamped
        if (clamped > 0) {
            val gen = timerGen.incrementAndGet()
            val delayMs = clamped * 60_000L
            cancelScheduled = scheduleDelayed(delayMs, Runnable {
                if (timerGen.get() != gen) return@Runnable
                cancelScheduled = null
                sleepTimerPreset = 0
                sleepAtChapterEnd = false
                onSleepStateChanged()
                onTimedSleepExpired()
            })
        } else {
            timerGen.incrementAndGet()
        }
        onSleepStateChanged()
    }

    fun setSleepAtChapterEnd(enabled: Boolean) {
        cancelPendingTimer()
        timerGen.incrementAndGet()
        sleepAtChapterEnd = enabled
        sleepTimerPreset = if (enabled) -1 else 0
        onSleepStateChanged()
    }

    /**
     * Atomically consumes an armed End-of-Chapter stop so auto-advance is suppressed once.
     */
    fun consumeChapterEndStop(): Boolean {
        if (!sleepAtChapterEnd) return false
        sleepAtChapterEnd = false
        if (sleepTimerPreset == -1) {
            sleepTimerPreset = 0
        }
        onSleepStateChanged()
        return true
    }

    /**
     * Clears mode-scoped repeat and sleep state when switching between Authored Audio and TTS
     * so no loop or chapter-end stop leaks into the other playback mode.
     */
    fun onAudioModeChanged() {
        cancelPendingTimer()
        timerGen.incrementAndGet()
        sleepAtChapterEnd = false
        sleepTimerPreset = 0
        onClearTtsSleepAndLoop()
        onSleepStateChanged()
    }

    fun clearAll() {
        cancelPendingTimer()
        timerGen.incrementAndGet()
        sleepAtChapterEnd = false
        sleepTimerPreset = 0
    }

    private fun cancelPendingTimer() {
        val c = cancelScheduled
        cancelScheduled = null
        c?.invoke()
    }

    companion object {
        fun isAbLoopSupported(mode: AudioPlaybackMode, hasMediaOverlay: Boolean): Boolean =
            !(mode == AudioPlaybackMode.MEDIA_OVERLAY && hasMediaOverlay)

        private fun defaultScheduler(): (Long, Runnable) -> (() -> Unit) {
            val handler = Handler(Looper.getMainLooper())
            return { delayMs, task ->
                handler.postDelayed(task, delayMs)
                val cancel: () -> Unit = { handler.removeCallbacks(task) }
                cancel
            }
        }
    }
}
