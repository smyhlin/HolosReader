package com.holos.reader.tts

import com.holos.reader.epub.ReaderBlock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Split session time delta accumulated by [ReadingSessionTracker] across visual reading
 * and active audio narration without double counting.
 */
data class SessionTimeDelta(
    val readingSeconds: Long = 0L,
    val listeningSeconds: Long = 0L,
) {
    val totalSeconds: Long get() = readingSeconds + listeningSeconds
    val isEmpty: Boolean get() = readingSeconds <= 0L && listeningSeconds <= 0L
}

/**
 * Pure-Kotlin monotonic reading session state machine (#19, #46, #617).
 * Counts time ONLY while the reader is in the foreground OR audio is actively playing (unpaused).
 * Accumulates visual reading and audio listening elapsed time separately at every state transition
 * so no seconds are ever discarded or misclassified before persistence drains them via [flushDelta] / [flushSeconds].
 */
class ReadingSessionTracker(
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val maxSingleFlushSec: Long = 1800L,
    private var inactivityTimeoutMs: Long = 300_000L,
) {
    private var trackingEnabled: Boolean = true
    private var foreground: Boolean = false
    private var audioPlaying: Boolean = false
    private var audioBuffering: Boolean = false
    private var activeSinceMs: Long = -1L
    private var lastActivityMs: Long = -1L
    private var accruedReadingMs: Long = 0L
    private var accruedListeningMs: Long = 0L

    val isAccountingActive: Boolean
        get() = trackingEnabled && (foreground || (audioPlaying && !audioBuffering))

    @Synchronized
    fun setTrackingEnabled(enabled: Boolean): Long = setTrackingEnabledDelta(enabled).totalSeconds

    @Synchronized
    fun setTrackingEnabledDelta(enabled: Boolean): SessionTimeDelta {
        if (trackingEnabled == enabled) return SessionTimeDelta()
        val now = clockMs()
        accrueLocked(now)
        trackingEnabled = enabled
        updateAnchorLocked(now)
        return if (!enabled) drainAccruedDeltaLocked() else SessionTimeDelta()
    }

    @Synchronized
    fun setInactivityTimeoutMs(timeoutMs: Long) {
        inactivityTimeoutMs = timeoutMs.coerceAtLeast(0L)
    }

    @Synchronized
    fun recordUserActivity() {
        val now = clockMs()
        accrueLocked(now)
        lastActivityMs = now
        if (isAccountingActive && activeSinceMs < 0L) activeSinceMs = now
    }

    @Synchronized
    fun setAudioBuffering(buffering: Boolean) {
        if (audioBuffering == buffering) return
        val now = clockMs()
        accrueLocked(now)
        audioBuffering = buffering
        updateAnchorLocked(now)
    }

    /** Updates foreground state without discarding accrued time (Activity persistence drains via [flushSeconds]). */
    @Synchronized
    fun setForeground(isForeground: Boolean) {
        if (foreground == isForeground) return
        val now = clockMs()
        accrueLocked(now)
        foreground = isForeground
        updateAnchorLocked(now)
    }

    /** Updates audio playing state without discarding accrued time (Activity persistence drains via [flushSeconds]). */
    @Synchronized
    fun setAudioPlaying(isPlayingUnpaused: Boolean) {
        if (audioPlaying == isPlayingUnpaused) return
        val now = clockMs()
        accrueLocked(now)
        audioPlaying = isPlayingUnpaused
        updateAnchorLocked(now)
    }

    /**
     * Transition helper: ignores identical no-op transitions (preserving accrued time for [flushSeconds]),
     * and returns newly completed whole seconds only when accounting stops (active -> inactive).
     */
    @Synchronized
    fun onForegroundChanged(isForeground: Boolean): Long {
        if (foreground == isForeground) return 0L
        val now = clockMs()
        val wasActive = isAccountingActive
        accrueLocked(now)
        foreground = isForeground
        updateAnchorLocked(now)
        return if (wasActive && !isAccountingActive) drainAccruedLocked() else 0L
    }

    @Synchronized
    fun onAudioPlayingChanged(isPlayingUnpaused: Boolean): Long {
        if (audioPlaying == isPlayingUnpaused) return 0L
        val now = clockMs()
        val wasActive = isAccountingActive
        accrueLocked(now)
        audioPlaying = isPlayingUnpaused
        updateAnchorLocked(now)
        return if (wasActive && !isAccountingActive) drainAccruedLocked() else 0L
    }

    @Synchronized
    fun flushSeconds(): Long = flushDelta().totalSeconds

    @Synchronized
    fun flushDelta(): SessionTimeDelta {
        val now = clockMs()
        accrueLocked(now)
        return drainAccruedDeltaLocked()
    }

    private fun accrueLocked(nowMs: Long) {
        if (!isAccountingActive) return
        if (activeSinceMs < 0L) {
            activeSinceMs = nowMs
            if (lastActivityMs < 0L) lastActivityMs = nowMs
            return
        }
        val isListeningNow = audioPlaying && !audioBuffering
        val effectiveEnd = if (!isListeningNow && inactivityTimeoutMs > 0L && lastActivityMs >= 0L) {
            minOf(nowMs, lastActivityMs + inactivityTimeoutMs)
        } else {
            nowMs
        }
        val deltaMs = (effectiveEnd - activeSinceMs).coerceAtLeast(0L)
        activeSinceMs = nowMs
        if (isListeningNow) {
            accruedListeningMs += deltaMs
        } else {
            accruedReadingMs += deltaMs
        }
    }

    private fun drainAccruedLocked(): Long = drainAccruedDeltaLocked().totalSeconds

    private fun drainAccruedDeltaLocked(): SessionTimeDelta {
        var rawReadSec = accruedReadingMs / 1000L
        var rawListenSec = accruedListeningMs / 1000L
        var readRem = accruedReadingMs % 1000L
        var listenRem = accruedListeningMs % 1000L
        val combinedRem = readRem + listenRem
        if (combinedRem >= 1000L) {
            val carry = combinedRem - 1000L
            if (listenRem >= readRem) {
                rawListenSec += 1L
                listenRem = carry
                readRem = 0L
            } else {
                rawReadSec += 1L
                readRem = carry
                listenRem = 0L
            }
        }
        val totalRawSec = rawReadSec + rawListenSec
        if (totalRawSec <= 0L) return SessionTimeDelta()
        return if (totalRawSec > maxSingleFlushSec) {
            accruedReadingMs = 0L
            accruedListeningMs = 0L
            val cappedListen = rawListenSec.coerceAtMost(maxSingleFlushSec)
            val cappedRead = rawReadSec.coerceAtMost((maxSingleFlushSec - cappedListen).coerceAtLeast(0L))
            SessionTimeDelta(readingSeconds = cappedRead, listeningSeconds = cappedListen)
        } else {
            accruedReadingMs = readRem
            accruedListeningMs = listenRem
            SessionTimeDelta(readingSeconds = rawReadSec, listeningSeconds = rawListenSec)
        }
    }

    private fun updateAnchorLocked(nowMs: Long) {
        activeSinceMs = if (isAccountingActive) nowMs else -1L
        if (foreground) lastActivityMs = nowMs
    }
}

enum class ProgressEvent {
    NAVIGATION,
    CHECKPOINT,
    CONSUMED_READING,
    AUDIO_CHAPTER_COMPLETE,
}

/**
 * Pure-Kotlin reading progress, completion, and play-anchor policies (#16, #18, #50, #51).
 */
object ReadingProgressPolicy {

    fun resolveIdlePlayBlock(
        blocks: List<ReaderBlock>,
        viewportBlockIndex: Int,
        activeBlockIndex: Int,
        isResumingPaused: Boolean,
    ): Int {
        if (blocks.isEmpty()) return 0
        if (isResumingPaused) return activeBlockIndex.coerceIn(0, blocks.lastIndex)
        val start = viewportBlockIndex.coerceIn(0, blocks.lastIndex)
        for (i in start..blocks.lastIndex) {
            if (blocks[i].isSpeakable) return i
        }
        for (i in start downTo 0) {
            if (blocks[i].isSpeakable) return i
        }
        return start
    }

    /**
     * Computes whether this progress update marks the book FINISHED (#18, #50):
     * - NAVIGATION and CHECKPOINT (lifecycle pause/stop, TOC jump, seek/start) NEVER mark FINISHED.
     * - AUDIO_CHAPTER_COMPLETE on the final linear chapter marks FINISHED even with trailing images.
     * - CONSUMED_READING reaching the last block of the final linear chapter marks FINISHED.
     */
    fun shouldMarkFinished(
        event: ProgressEvent,
        chapterIndex: Int,
        chapterCount: Int,
        blockIndex: Int,
        lastBlockIndex: Int,
        isFinalLinearChapter: Boolean = (chapterCount > 0 && chapterIndex >= chapterCount - 1),
    ): Boolean {
        if (chapterCount <= 0 || !isFinalLinearChapter) return false
        return when (event) {
            ProgressEvent.NAVIGATION, ProgressEvent.CHECKPOINT -> false
            ProgressEvent.AUDIO_CHAPTER_COMPLETE -> true
            ProgressEvent.CONSUMED_READING -> lastBlockIndex >= 0 && blockIndex >= lastBlockIndex
        }
    }

    fun computePagesDelta(
        event: ProgressEvent,
        prevChapter: Int,
        prevBlock: Int,
        newChapter: Int,
        newBlock: Int,
    ): Long = when (event) {
        ProgressEvent.NAVIGATION, ProgressEvent.CHECKPOINT -> 0L
        ProgressEvent.AUDIO_CHAPTER_COMPLETE -> 1L
        ProgressEvent.CONSUMED_READING -> {
            if (newChapter == prevChapter && newBlock > prevBlock && (newBlock - prevBlock) >= 6) 1L
            else if (newChapter == prevChapter + 1) 1L
            else 0L
        }
    }

    /** Computes consistent 0..1 chapter fraction where the last page maps to 1.0 (#51). */
    fun chapterFractionForPage(clampedGlobalPage: Int, chapterStartPage: Int, chapterPages: Int): Float {
        if (chapterPages <= 1) return 0f
        return ((clampedGlobalPage - chapterStartPage).toFloat() / (chapterPages - 1).toFloat()).coerceIn(0f, 1f)
    }
}

/**
 * Pure-Kotlin monotonic sleep timer deadline tracker (#9, #56).
 */
class SleepDeadlineTracker(
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    companion object {
        const val END_OF_CHAPTER = -1
    }

    // Publish the original preset and its deadline together. Re-arming, even with
    // the same preset, must not let an old consumer clear the new timer.
    private class Arm(val preset: Int, val deadlineMs: Long)
    private val armed = AtomicReference<Arm?>(null)
    val selectedPreset: Int get() = armed.get()?.preset ?: 0

    fun setMinutes(minutes: Int) = setDelayMs(minutes * 60_000L)

    fun setDelayMs(delayMs: Long) {
        armed.set(if (delayMs > 0L) Arm(((delayMs - 1) / 60_000L + 1).toInt(), clockMs() + delayMs) else null)
    }

    fun setChapterEnd(enabled: Boolean) {
        armed.set(if (enabled) Arm(END_OF_CHAPTER, 0L) else null)
    }

    fun consumeChapterEnd(): Boolean {
        val timer = armed.get() ?: return false
        return timer.preset == END_OF_CHAPTER && armed.compareAndSet(timer, null)
    }

    fun clear() {
        armed.set(null)
    }

    fun remainingMs(): Long {
        val d = armed.get()?.deadlineMs ?: return 0L
        if (d <= 0L) return 0L
        return (d - clockMs()).coerceAtLeast(0L)
    }

    fun remainingMinutes(): Int {
        val rem = remainingMs()
        if (rem <= 0L) return 0
        return ((rem + 59_999L) / 60_000L).toInt()
    }

    /** Returns `true` exactly ONCE when the deadline has elapsed, clearing it atomically. */
    fun consumeIfExpired(): Boolean {
        val timer = armed.get() ?: return false
        if (timer.deadlineMs <= 0L || clockMs() < timer.deadlineMs) return false
        return armed.compareAndSet(timer, null)
    }

    fun isExpired(): Boolean {
        val d = armed.get()?.deadlineMs ?: return false
        return d > 0L && clockMs() >= d
    }

    fun hasActiveDeadline(): Boolean = (armed.get()?.deadlineMs ?: 0L) > 0L
}

/**
 * Generation-aware focus-gated playback handshake (#57).
 * Prevents AudioTrack.play() / PCM writes before foreground service + audio focus grant.
 */
class PlaybackFocusGate {
    enum class State { PENDING, GRANTED, DENIED }

    private val lock = Any()
    private var currentGen: Long = 0L
    private var state: State = State.GRANTED
    private var latch: CountDownLatch = CountDownLatch(0)

    fun beginSession(gen: Long, requireGrant: Boolean) {
        synchronized(lock) {
            currentGen = gen
            if (requireGrant) {
                state = State.PENDING
                latch = CountDownLatch(1)
            } else {
                state = State.GRANTED
                latch = CountDownLatch(0)
            }
        }
    }

    fun onFocusGranted(gen: Long): Boolean {
        synchronized(lock) {
            if (gen != currentGen || state != State.PENDING) return false
            state = State.GRANTED
            latch.countDown()
            return true
        }
    }

    fun onFocusDenied(gen: Long): Boolean {
        synchronized(lock) {
            if (gen != currentGen) return false
            state = State.DENIED
            latch.countDown()
            return true
        }
    }

    fun cancel(gen: Long) {
        synchronized(lock) {
            if (gen == currentGen && state == State.PENDING) {
                state = State.DENIED
                latch.countDown()
            }
        }
    }

    fun currentState(gen: Long): State = synchronized(lock) {
        if (gen != currentGen) State.DENIED else state
    }

    fun awaitGrant(gen: Long, cancelled: AtomicBoolean, timeoutMs: Long = 8_000L): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!cancelled.get()) {
            val l: CountDownLatch
            synchronized(lock) {
                if (gen != currentGen) return false
                when (state) {
                    State.GRANTED -> return true
                    State.DENIED -> return false
                    State.PENDING -> l = latch
                }
            }
            val remNs = deadline - System.nanoTime()
            if (remNs <= 0L) return false
            try {
                l.await(minOf(remNs, TimeUnit.MILLISECONDS.toNanos(50L)), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }
}
