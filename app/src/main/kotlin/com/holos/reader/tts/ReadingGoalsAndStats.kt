package com.holos.reader.tts

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Pure-Kotlin reading/listening goals, historical trend aggregation, pace estimation,
 * timezone-safe day bucketing, restore deduplication, and aggregate-only export (#226).
 *
 * Privacy guarantee: operates exclusively on numeric aggregate counters; never ingests
 * book text, quotes, or external telemetry endpoints.
 */
enum class ActivityModality(val code: String) {
    READING("READING"),
    LISTENING("LISTENING"),
}

data class DailyActivityRecord(
    val dayKey: String,
    val readingSec: Long = 0L,
    val listeningSec: Long = 0L,
    val pages: Long = 0L,
) {
    val totalSec: Long get() = (readingSec.coerceAtLeast(0L) + listeningSec.coerceAtLeast(0L))
}

data class ReadingGoalConfig(
    val dailyMinutes: Int = 0,
    val weeklyMinutes: Int = 0,
    val hideStreaks: Boolean = false,
    val hideGoalNotifications: Boolean = false,
) {
    val dailyTargetSec: Long get() = dailyMinutes.coerceAtLeast(0) * 60L
    val weeklyTargetSec: Long get() = weeklyMinutes.coerceAtLeast(0) * 60L
    val hasDailyGoal: Boolean get() = dailyTargetSec > 0L
    val hasWeeklyGoal: Boolean get() = weeklyTargetSec > 0L
}

data class GoalProgressSnapshot(
    val todaySec: Long,
    val dailyTargetSec: Long,
    val dailyPercent: Int,
    val weekSec: Long,
    val weeklyTargetSec: Long,
    val weeklyPercent: Int,
    val currentStreakDays: Int,
    val longestStreakDays: Int,
    val streaksHidden: Boolean,
    val notificationsHidden: Boolean,
)

data class PaceEstimate(
    val loggedReadingSec: Long,
    val loggedListeningSec: Long,
    val loggedTotalSec: Long,
    val completedChapters: Int,
    val estimatedSecPerChapter: Long?,
    val estimatedRemainingSec: Long?,
    val isEstimate: Boolean = true,
)

object LocalDayKeyResolver {
    private val DAY_FMT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    fun dayKeyForInstant(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate().format(DAY_FMT)
}

object ReadingStatsAggregator {
    fun recordSessionDelta(
        existing: DailyActivityRecord?,
        dayKey: String,
        modality: ActivityModality,
        seconds: Long,
        pages: Long,
        trackingEnabled: Boolean,
        event: ProgressEvent,
    ): DailyActivityRecord? {
        if (!trackingEnabled) return existing
        if (event == ProgressEvent.NAVIGATION) return existing
        val safeSec = seconds.coerceAtLeast(0L)
        val safePages = pages.coerceAtLeast(0L)
        if (safeSec == 0L && safePages == 0L) return existing
        val base = existing ?: DailyActivityRecord(dayKey = dayKey)
        return when (modality) {
            ActivityModality.READING -> base.copy(
                readingSec = base.readingSec + safeSec,
                pages = base.pages + safePages,
            )
            ActivityModality.LISTENING -> base.copy(
                listeningSec = base.listeningSec + safeSec,
                pages = base.pages + safePages,
            )
        }
    }

    /**
     * Deduplicates daily activity on portable backup restore.
     * Repeated MERGE restores of the same archive are strictly idempotent (never double-counted).
     */
    fun mergeRestoredActivity(
        local: DailyActivityRecord?,
        incoming: DailyActivityRecord,
        replace: Boolean,
    ): DailyActivityRecord {
        if (local == null || replace) {
            return incoming.copy(
                readingSec = incoming.readingSec.coerceAtLeast(0L),
                listeningSec = incoming.listeningSec.coerceAtLeast(0L),
                pages = incoming.pages.coerceAtLeast(0L),
            )
        }
        return DailyActivityRecord(
            dayKey = local.dayKey,
            readingSec = maxOf(local.readingSec, incoming.readingSec.coerceAtLeast(0L)),
            listeningSec = maxOf(local.listeningSec, incoming.listeningSec.coerceAtLeast(0L)),
            pages = maxOf(local.pages, incoming.pages.coerceAtLeast(0L)),
        )
    }

    fun computeGoalProgress(
        records: Collection<DailyActivityRecord>,
        config: ReadingGoalConfig,
        today: LocalDate = LocalDate.now(),
    ): GoalProgressSnapshot {
        val byDay = records.associateBy { it.dayKey }
        val todayKey = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val todaySec = byDay[todayKey]?.totalSec ?: 0L

        var weekSec = 0L
        for (offset in 0L..6L) {
            val k = today.minusDays(offset).format(DateTimeFormatter.ISO_LOCAL_DATE)
            weekSec += byDay[k]?.totalSec ?: 0L
        }

        val dailyPct = if (config.hasDailyGoal) {
            ((todaySec * 100L) / config.dailyTargetSec).toInt().coerceIn(0, 100)
        } else 0
        val weeklyPct = if (config.hasWeeklyGoal) {
            ((weekSec * 100L) / config.weeklyTargetSec).toInt().coerceIn(0, 100)
        } else 0

        val (curStreak, longStreak) = if (config.hideStreaks) 0 to 0 else computeStreaks(records, today)
        return GoalProgressSnapshot(
            todaySec = todaySec,
            dailyTargetSec = config.dailyTargetSec,
            dailyPercent = dailyPct,
            weekSec = weekSec,
            weeklyTargetSec = config.weeklyTargetSec,
            weeklyPercent = weeklyPct,
            currentStreakDays = curStreak,
            longestStreakDays = longStreak,
            streaksHidden = config.hideStreaks,
            notificationsHidden = config.hideGoalNotifications,
        )
    }

    fun computeStreaks(
        records: Collection<DailyActivityRecord>,
        today: LocalDate = LocalDate.now(),
    ): Pair<Int, Int> {
        val activeDates = records
            .filter { it.totalSec > 0L }
            .mapNotNull { runCatching { LocalDate.parse(it.dayKey) }.getOrNull() }
            .distinct()
            .sorted()
        if (activeDates.isEmpty()) return 0 to 0

        var longest = 1
        var run = 1
        for (i in 1 until activeDates.size) {
            if (ChronoUnit.DAYS.between(activeDates[i - 1], activeDates[i]) == 1L) {
                run++
                if (run > longest) longest = run
            } else {
                run = 1
            }
        }
        val dateSet = activeDates.toHashSet()
        var cursor = if (today in dateSet) today else today.minusDays(1)
        var current = 0
        while (cursor in dateSet) {
            current++
            cursor = cursor.minusDays(1)
        }
        return current to longest
    }

    fun computePaceEstimate(
        loggedReadingSec: Long,
        loggedListeningSec: Long,
        completedChapters: Int,
        remainingChapters: Int = 0,
    ): PaceEstimate {
        val safeRead = loggedReadingSec.coerceAtLeast(0L)
        val safeListen = loggedListeningSec.coerceAtLeast(0L)
        val total = safeRead + safeListen
        val secPerChapter = if (completedChapters > 0 && total > 0L) total / completedChapters else null
        val remaining = if (secPerChapter != null && remainingChapters > 0) secPerChapter * remainingChapters else null
        return PaceEstimate(
            loggedReadingSec = safeRead,
            loggedListeningSec = safeListen,
            loggedTotalSec = total,
            completedChapters = completedChapters.coerceAtLeast(0),
            estimatedSecPerChapter = secPerChapter,
            estimatedRemainingSec = remaining,
            isEstimate = true,
        )
    }

    /**
     * Exports purely aggregate personal statistics as JSON (no book text, no titles, no external telemetry).
     */
    fun exportAggregateStatsJson(
        records: List<DailyActivityRecord>,
        config: ReadingGoalConfig,
        pace: PaceEstimate,
        exportedAtIso: String,
    ): String = buildString {
        append("{\n")
        append("  \"format\": \"holos-personal-stats-v1\",\n")
        append("  \"exportedAt\": \"").append(exportedAtIso).append("\",\n")
        append("  \"telemetry\": false,\n")
        append("  \"containsBookText\": false,\n")
        append("  \"goals\": {\n")
        append("    \"dailyMinutes\": ").append(config.dailyMinutes.coerceAtLeast(0)).append(",\n")
        append("    \"weeklyMinutes\": ").append(config.weeklyMinutes.coerceAtLeast(0)).append(",\n")
        append("    \"hideStreaks\": ").append(config.hideStreaks).append(",\n")
        append("    \"hideGoalNotifications\": ").append(config.hideGoalNotifications).append("\n")
        append("  },\n")
        append("  \"loggedTotals\": {\n")
        append("    \"readingSeconds\": ").append(pace.loggedReadingSec).append(",\n")
        append("    \"listeningSeconds\": ").append(pace.loggedListeningSec).append(",\n")
        append("    \"totalSeconds\": ").append(pace.loggedTotalSec).append(",\n")
        append("    \"completedChapters\": ").append(pace.completedChapters).append("\n")
        append("  },\n")
        append("  \"estimates\": {\n")
        append("    \"isEstimate\": true,\n")
        append("    \"estimatedSecondsPerChapter\": ").append(pace.estimatedSecPerChapter?.toString() ?: "null").append(",\n")
        append("    \"estimatedRemainingSeconds\": ").append(pace.estimatedRemainingSec?.toString() ?: "null").append("\n")
        append("  },\n")
        append("  \"dailyActivity\": [")
        records.sortedBy { it.dayKey }.forEachIndexed { idx, r ->
            if (idx > 0) append(',')
            append("\n    {\"dayKey\": \"").append(r.dayKey)
            append("\", \"readingSeconds\": ").append(r.readingSec.coerceAtLeast(0L))
            append(", \"listeningSeconds\": ").append(r.listeningSec.coerceAtLeast(0L))
            append(", \"pages\": ").append(r.pages.coerceAtLeast(0L)).append("}")
        }
        if (records.isNotEmpty()) append("\n  ")
        append("]\n}\n")
    }
}
