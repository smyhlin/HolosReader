package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ReadingGoalsAndStatsTest {

    @Test
    fun localTimezoneChangeBucketsSameInstantToRespectiveLocalDay() {
        val epochMs = Instant.parse("2026-06-15T22:30:00Z").toEpochMilli()
        assertEquals("2026-06-15", LocalDayKeyResolver.dayKeyForInstant(epochMs, ZoneId.of("UTC")))
        assertEquals("2026-06-15", LocalDayKeyResolver.dayKeyForInstant(epochMs, ZoneId.of("America/New_York")))
        assertEquals("2026-06-16", LocalDayKeyResolver.dayKeyForInstant(epochMs, ZoneId.of("Europe/Kyiv")))
        assertEquals("2026-06-16", LocalDayKeyResolver.dayKeyForInstant(epochMs, ZoneId.of("Asia/Tokyo")))
    }

    @Test
    fun disabledTrackingAndNavigationWithoutReadingRecordZeroActivity() {
        val disabled = ReadingStatsAggregator.recordSessionDelta(
            existing = null,
            dayKey = "2026-06-15",
            modality = ActivityModality.READING,
            seconds = 300L,
            pages = 5L,
            trackingEnabled = false,
            event = ProgressEvent.CONSUMED_READING,
        )
        assertNull(disabled)

        val navOnly = ReadingStatsAggregator.recordSessionDelta(
            existing = null,
            dayKey = "2026-06-15",
            modality = ActivityModality.READING,
            seconds = 120L,
            pages = 3L,
            trackingEnabled = true,
            event = ProgressEvent.NAVIGATION,
        )
        assertNull(navOnly)

        val consumed = ReadingStatsAggregator.recordSessionDelta(
            existing = null,
            dayKey = "2026-06-15",
            modality = ActivityModality.LISTENING,
            seconds = 180L,
            pages = 1L,
            trackingEnabled = true,
            event = ProgressEvent.AUDIO_CHAPTER_COMPLETE,
        )!!
        assertEquals(0L, consumed.readingSec)
        assertEquals(180L, consumed.listeningSec)
        assertEquals(180L, consumed.totalSec)
    }

    @Test
    fun interruptedSessionsAccrueOnlyActiveIntervals() {
        var nowMs = 1_000L
        val tracker = ReadingSessionTracker(clockMs = { nowMs }, inactivityTimeoutMs = 60_000L)
        tracker.setForeground(true)
        nowMs += 25_000L
        val firstFlush = tracker.onForegroundChanged(false)
        assertEquals(25L, firstFlush)

        nowMs += 120_000L
        assertEquals(0L, tracker.flushSeconds())

        tracker.setAudioPlaying(true)
        nowMs += 40_000L
        tracker.setAudioBuffering(true)
        nowMs += 15_000L
        tracker.setAudioBuffering(false)
        nowMs += 10_000L
        val secondFlush = tracker.onAudioPlayingChanged(false)
        assertEquals(50L, secondFlush)
    }

    @Test
    fun optionalGoalsHiddenStreaksPaceEstimatesAndRestoreDedup() {
        val day1 = DailyActivityRecord("2026-06-14", readingSec = 600L, listeningSec = 300L, pages = 2L)
        val day2 = DailyActivityRecord("2026-06-15", readingSec = 900L, listeningSec = 600L, pages = 3L)

        val dedup1 = ReadingStatsAggregator.mergeRestoredActivity(day2, day2, replace = false)
        assertEquals(900L, dedup1.readingSec)
        assertEquals(600L, dedup1.listeningSec)
        assertEquals(3L, dedup1.pages)

        val dedupHigher = ReadingStatsAggregator.mergeRestoredActivity(
            day2,
            DailyActivityRecord("2026-06-15", readingSec = 1200L, listeningSec = 300L, pages = 4L),
            replace = false,
        )
        assertEquals(1200L, dedupHigher.readingSec)
        assertEquals(600L, dedupHigher.listeningSec)
        assertEquals(4L, dedupHigher.pages)

        val cfgVisible = ReadingGoalConfig(dailyMinutes = 30, weeklyMinutes = 120, hideStreaks = false, hideGoalNotifications = false)
        val snapVisible = ReadingStatsAggregator.computeGoalProgress(listOf(day1, day2), cfgVisible, LocalDate.of(2026, 6, 15))
        assertEquals(1500L, snapVisible.todaySec)
        assertEquals(83, snapVisible.dailyPercent)
        assertEquals(2400L, snapVisible.weekSec)
        assertEquals(33, snapVisible.weeklyPercent)
        assertEquals(2, snapVisible.currentStreakDays)
        assertEquals(2, snapVisible.longestStreakDays)
        assertFalse(snapVisible.streaksHidden)

        val cfgHidden = cfgVisible.copy(hideStreaks = true, hideGoalNotifications = true)
        val snapHidden = ReadingStatsAggregator.computeGoalProgress(listOf(day1, day2), cfgHidden, LocalDate.of(2026, 6, 15))
        assertEquals(0, snapHidden.currentStreakDays)
        assertEquals(0, snapHidden.longestStreakDays)
        assertTrue(snapHidden.streaksHidden)
        assertTrue(snapHidden.notificationsHidden)

        val pace = ReadingStatsAggregator.computePaceEstimate(
            loggedReadingSec = 1500L,
            loggedListeningSec = 900L,
            completedChapters = 4,
            remainingChapters = 6,
        )
        assertTrue(pace.isEstimate)
        assertEquals(2400L, pace.loggedTotalSec)
        assertEquals(600L, pace.estimatedSecPerChapter)
        assertEquals(3600L, pace.estimatedRemainingSec)

        val json = ReadingStatsAggregator.exportAggregateStatsJson(listOf(day1, day2), cfgHidden, pace, "2026-06-15T20:00:00Z")
        assertTrue(json.contains("\"telemetry\": false"))
        assertTrue(json.contains("\"containsBookText\": false"))
        assertTrue(json.contains("\"isEstimate\": true"))
        assertTrue(json.contains("\"readingSeconds\": 1500"))
        assertTrue(json.contains("\"listeningSeconds\": 900"))
        assertFalse(json.contains("http://"))
        assertFalse(json.contains("https://"))
    }
}
