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
}
