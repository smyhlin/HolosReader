package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingSessionTrackerPolicyTest {
    @Test
    fun capsIdleForegroundTimeAndFinalizesCleanlyWhenTrackingDisabled() {
        var now = 1_000L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 60_000L)
        tracker.setForeground(true)
        now += 30_000L
        tracker.recordUserActivity()
        now += 180_000L // 3 min idle -> capped at 60s inactivity timeout
        assertEquals(90L, tracker.flushSeconds())

        now += 10_000L
        tracker.recordUserActivity()
        now += 20_000L
        val drained = tracker.setTrackingEnabled(false)
        assertEquals(20L, drained)
        assertFalse(tracker.isAccountingActive)

        now += 50_000L
        assertEquals(0L, tracker.flushSeconds())
    }

    @Test
    fun excludesAudioBufferingAndNeverDoubleCountsForegroundPlusAudio() {
        var now = 10_000L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 60_000L)
        tracker.setForeground(true)
        tracker.setAudioPlaying(true)
        now += 40_000L
        assertEquals(40L, tracker.flushSeconds()) // never 80s

        tracker.setForeground(false)
        tracker.setAudioBuffering(true)
        assertFalse(tracker.isAccountingActive)
        now += 25_000L
        assertEquals(0L, tracker.flushSeconds())

        tracker.setAudioBuffering(false)
        assertTrue(tracker.isAccountingActive)
        now += 15_000L
        assertEquals(15L, tracker.flushSeconds())
    }

    @Test
    fun continuousScrollingBeyondFiveMinuteCapAccruesFullTimeAndResumesAfterIdle() {
        var now = 0L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 300_000L)
        tracker.setForeground(true)
        // User scrolls every 60s for 10 minutes (600s > 300s cap)
        repeat(10) {
            now += 60_000L
            tracker.recordUserActivity()
        }
        assertEquals(600L, tracker.flushSeconds())

        // User goes idle for 10 minutes -> capped at 300s
        now += 600_000L
        assertEquals(300L, tracker.flushSeconds())

        // User resumes scrolling -> accrues normally again
        tracker.recordUserActivity()
        now += 45_000L
        assertEquals(45L, tracker.flushSeconds())
    }

    @Test
    fun disablingTrackingMidAudioSessionFlushesOnlyPreDisableSecondsAndStopsBackgroundAccrual() {
        var now = 100_000L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 300_000L)
        tracker.setForeground(false)
        tracker.setAudioPlaying(true)
        now += 35_000L
        val drained = tracker.setTrackingEnabled(false)
        assertEquals(35L, drained)
        assertFalse(tracker.isAccountingActive)
        now += 40_000L
        tracker.setAudioPlaying(false)
        assertEquals(0L, tracker.flushSeconds())
    }

    @Test
    fun drainedAudioTrackRefillExcludesBufferingWhileActivePcmKeepsAccounting() {
        var now = 200_000L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 60_000L)
        tracker.setForeground(false)
        tracker.setAudioPlaying(true)
        now += 20_000L
        tracker.setAudioBuffering(true)
        assertFalse(tracker.isAccountingActive)
        now += 15_000L
        tracker.setAudioBuffering(false)
        assertTrue(tracker.isAccountingActive)
        now += 10_000L
        assertEquals(30L, tracker.flushSeconds())
    }

    @Test
    fun lockedScreenNarrationWithCheckpointsMatchesUninterruptedListeningTotals() {
        var nowCheckpointed = 0L
        val checkpointed = ReadingSessionTracker(clockMs = { nowCheckpointed }, inactivityTimeoutMs = 300_000L)
        checkpointed.setForeground(false)
        checkpointed.setAudioPlaying(true)

        var totalRead = 0L
        var totalListen = 0L
        // Block checkpoints at 60s, 120s, 180s, then chapter completion at 240s
        repeat(3) {
            nowCheckpointed += 60_000L
            val delta = checkpointed.flushDelta()
            assertEquals(0L, delta.readingSeconds)
            assertEquals(60L, delta.listeningSeconds)
            totalRead += delta.readingSeconds
            totalListen += delta.listeningSeconds
        }
        nowCheckpointed += 60_000L
        checkpointed.setAudioPlaying(false)
        val finalDelta = checkpointed.flushDelta()
        totalRead += finalDelta.readingSeconds
        totalListen += finalDelta.listeningSeconds

        var nowSingle = 0L
        val uninterrupted = ReadingSessionTracker(clockMs = { nowSingle }, inactivityTimeoutMs = 300_000L)
        uninterrupted.setForeground(false)
        uninterrupted.setAudioPlaying(true)
        nowSingle += 240_000L
        uninterrupted.setAudioPlaying(false)
        val singleDelta = uninterrupted.flushDelta()

        assertEquals(0L, totalRead)
        assertEquals(240L, totalListen)
        assertEquals(singleDelta.readingSeconds, totalRead)
        assertEquals(singleDelta.listeningSeconds, totalListen)
    }

    @Test
    fun mixedVisualReadingAndNarrationTransitionsCreditEachModalityOnce() {
        var now = 10_000L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 300_000L)

        // 45s visual reading in foreground
        tracker.setForeground(true)
        now += 45_000L

        // Start narration while foreground (90s listening, never double-counted as reading)
        tracker.setAudioPlaying(true)
        now += 90_000L

        // Screen locks while narration continues (30s more listening)
        tracker.setForeground(false)
        now += 30_000L

        // Buffering in background (20s -> 0s)
        tracker.setAudioBuffering(true)
        now += 20_000L
        tracker.setAudioBuffering(false)

        // Stop narration mid-chapter while backgrounded, then pause 15s (0s)
        tracker.setAudioPlaying(false)
        now += 15_000L

        // Return to foreground for 25s visual reading
        tracker.setForeground(true)
        now += 25_000L

        val delta = tracker.flushDelta()
        assertEquals(70L, delta.readingSeconds)
        assertEquals(120L, delta.listeningSeconds)
        assertEquals(190L, delta.totalSeconds)
    }

    @Test
    fun disablingTrackingMidMixedSessionDrainsSplitAndRecordsZeroAfterward() {
        var now = 5_000L
        val tracker = ReadingSessionTracker(clockMs = { now }, inactivityTimeoutMs = 300_000L)
        tracker.setForeground(true)
        now += 15_000L
        tracker.setAudioPlaying(true)
        now += 25_000L

        val drained = tracker.setTrackingEnabledDelta(false)
        assertEquals(15L, drained.readingSeconds)
        assertEquals(25L, drained.listeningSeconds)
        assertFalse(tracker.isAccountingActive)

        now += 60_000L
        assertEquals(SessionTimeDelta(0L, 0L), tracker.flushDelta())
    }
}
