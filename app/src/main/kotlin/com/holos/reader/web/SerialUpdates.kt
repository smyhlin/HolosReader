package com.holos.reader.web

import com.holos.reader.opds.OpdsRequest
import java.io.InterruptedIOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class SerialChapterStatus {
    NEW,
    SEEN,
    SAVED,
    RENAMED,
    REVISED,
    REMOVED,
    FAILED,
}

internal enum class SerialQueueStatus {
    QUEUED,
    RUNNING,
    WAITING_RETRY,
    PAUSED_OFFLINE,
    COMPLETED,
    FAILED,
    CANCELLED,
}

internal data class SerialChapterRecord(
    val entryKey: String,
    val externalId: String?,
    val canonicalUrl: URI?,
    val chapterOrder: Int,
    val title: String,
    val previousTitle: String?,
    val summary: String,
    val body: String?,
    val html: Boolean,
    val language: String,
    val publishedAt: Long?,
    val updatedAt: Long?,
    val remoteEditionDigest: String,
    val savedEditionDigest: String?,
    val savedBookId: String?,
    val savedTitle: String?,
    val savedTextSnapshot: String?,
    val status: SerialChapterStatus,
    val seen: Boolean,
    val saved: Boolean,
    val failed: Boolean,
    val removedFromFeed: Boolean,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
)

internal data class SerialRefreshSummary(
    val totalChapters: Int,
    val newCount: Int,
    val renamedCount: Int,
    val revisedCount: Int,
    val removedCount: Int,
    val duplicateUrlsCollapsed: Int,
    val preservedDownloadsCount: Int,
)

internal data class ReconcileResult(
    val chapters: List<SerialChapterRecord>,
    val summary: SerialRefreshSummary,
)

internal data class SerialBookBinding(
    val sourceId: Long,
    val entryKey: String,
    val savedBookId: String?,
    val savedBookOwned: Boolean,
)

/**
 * Separates byte-level deduplication at import time from permission to mutate a book in place (#638).
 * In-place replacement is permitted only when the requesting feed entry itself owns the target book
 * and no other feed entry across any source references that book ID.
 */
internal object SerialChapterOwnership {
    fun canReplaceInPlace(
        sourceId: Long,
        entryKey: String,
        targetBookId: String?,
        allBindingsForBook: List<SerialBookBinding>,
    ): Boolean {
        if (targetBookId.isNullOrBlank()) return false
        val matching = allBindingsForBook.filter { it.savedBookId == targetBookId }
        val self = matching.firstOrNull { it.sourceId == sourceId && it.entryKey == entryKey } ?: return false
        if (!self.savedBookOwned) return false
        return matching.none { it.sourceId != sourceId || it.entryKey != entryKey }
    }
}

internal object SerialReconciler {
    private val chapterNumberRegex = Regex(
        """(?i)(?:chapter|ch\.?|part|episode|ep\.?|глава|розділ|частина|#)\s*0*(\d{1,6})""",
    )

    fun extractChapterNumber(title: String): Int? =
        chapterNumberRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

    fun reconcile(
        existing: List<SerialChapterRecord>,
        incoming: List<FeedEntry>,
        nowMs: Long,
        upstreamDuplicates: Int = 0,
    ): ReconcileResult {
        // 1. Deduplicate incoming entries by canonical URL (or entry key if linkless).
        val dedupByUrl = LinkedHashMap<String, FeedEntry>()
        var duplicates = upstreamDuplicates
        for (entry in incoming) {
            val dedupKey = entry.url?.normalize()?.toASCIIString()?.let { "url:$it" } ?: "key:${entry.key}"
            if (dedupByUrl.containsKey(dedupKey)) {
                duplicates++
            } else {
                dedupByUrl[dedupKey] = entry
            }
        }
        val uniqueIncoming = dedupByUrl.values.toList()

        // 2. Build lookup indexes for stable matching.
        val existingByKey = existing.associateBy { it.entryKey }
        val existingByUrl = existing.mapNotNull { rec ->
            rec.canonicalUrl?.normalize()?.toASCIIString()?.let { it to rec }
        }.groupBy({ it.first }, { it.second })
        val existingIdCounts = existing.mapNotNull { it.externalId?.takeIf(String::isNotBlank) }
            .groupingBy { it }.eachCount()
        val incomingIdCounts = uniqueIncoming.mapNotNull { it.externalId?.takeIf(String::isNotBlank) }
            .groupingBy { it }.eachCount()
        val existingByUniqueId = existing.mapNotNull { rec ->
            val id = rec.externalId?.takeIf(String::isNotBlank)
            if (id != null && existingIdCounts[id] == 1 && incomingIdCounts[id] == 1) id to rec else null
        }.toMap()

        // 3. Determine canonical chapter ordering (handles out-of-order feeds deterministically).
        val orderedIncoming = canonicalOrder(uniqueIncoming)

        // Pass 1: Reserve unambiguous GUID matches across the entire response before URL/key matching (#645).
        val matchedByIndex = arrayOfNulls<SerialChapterRecord>(orderedIncoming.size)
        val matchedExistingKeys = HashSet<String>()
        for ((idx, entry) in orderedIncoming.withIndex()) {
            val id = entry.externalId?.takeIf(String::isNotBlank) ?: continue
            val candidate = existingByUniqueId[id] ?: continue
            if (matchedExistingKeys.add(candidate.entryKey)) {
                matchedByIndex[idx] = candidate
            }
        }

        // Pass 2: Match remaining incoming entries by key or canonical URL, consuming each prior row at most once.
        for ((idx, entry) in orderedIncoming.withIndex()) {
            if (matchedByIndex[idx] != null) continue
            val urlKey = entry.url?.normalize()?.toASCIIString()
            val byKey = existingByKey[entry.key]?.takeIf { it.entryKey !in matchedExistingKeys }
            val byUrl = urlKey?.let { existingByUrl[it]?.firstOrNull { rec -> rec.entryKey !in matchedExistingKeys } }
            val candidate = byKey ?: byUrl
            if (candidate != null) {
                val prevId = candidate.externalId?.takeIf(String::isNotBlank)
                val newId = entry.externalId?.takeIf(String::isNotBlank)
                val distinctGuids = prevId != null && newId != null && prevId != newId &&
                    existingIdCounts[prevId] == 1 && incomingIdCounts[newId] == 1
                if (!distinctGuids && matchedExistingKeys.add(candidate.entryKey)) {
                    matchedByIndex[idx] = candidate
                }
            }
        }

        val reservedKeys = existing.mapTo(HashSet(existing.size + orderedIncoming.size)) { it.entryKey }
        val result = ArrayList<SerialChapterRecord>(existing.size + orderedIncoming.size)
        var newCount = 0
        var renamedCount = 0
        var revisedCount = 0
        var preservedDownloads = 0

        for ((orderIndex, entry) in orderedIncoming.withIndex()) {
            val prev = matchedByIndex[orderIndex]

            if (prev == null) {
                newCount++
                val allocatedKey = allocateDistinctKey(entry, reservedKeys)
                result += SerialChapterRecord(
                    entryKey = allocatedKey,
                    externalId = entry.externalId,
                    canonicalUrl = entry.url,
                    chapterOrder = orderIndex,
                    title = entry.title,
                    previousTitle = null,
                    summary = entry.summary,
                    body = entry.body,
                    html = entry.html,
                    language = entry.language,
                    publishedAt = entry.publishedAt,
                    updatedAt = entry.updatedAt,
                    remoteEditionDigest = entry.editionDigest,
                    savedEditionDigest = null,
                    savedBookId = null,
                    savedTitle = null,
                    savedTextSnapshot = null,
                    status = SerialChapterStatus.NEW,
                    seen = false,
                    saved = false,
                    failed = false,
                    removedFromFeed = false,
                    firstSeenAt = nowMs,
                    lastSeenAt = nowMs,
                )
            } else {
                val baselineTitle = prev.savedTitle ?: prev.title
                val titleChanged = entry.title != baselineTitle
                val digestChanged = if (prev.saved) {
                    val savedDigest = prev.savedEditionDigest
                    savedDigest != null && entry.editionDigest != savedDigest
                } else {
                    entry.editionDigest != prev.remoteEditionDigest
                }

                val newStatus: SerialChapterStatus
                val prevTitleToRecord: String?
                if (prev.saved) {
                    preservedDownloads++
                    when {
                        digestChanged -> {
                            newStatus = SerialChapterStatus.REVISED
                            revisedCount++
                            prevTitleToRecord = if (titleChanged) baselineTitle else prev.previousTitle
                        }
                        titleChanged -> {
                            newStatus = SerialChapterStatus.RENAMED
                            renamedCount++
                            prevTitleToRecord = baselineTitle
                        }
                        else -> {
                            newStatus = SerialChapterStatus.SAVED
                            prevTitleToRecord = prev.previousTitle
                        }
                    }
                } else {
                    newStatus = when {
                        prev.failed -> SerialChapterStatus.FAILED
                        titleChanged && prev.seen -> {
                            renamedCount++
                            SerialChapterStatus.RENAMED
                        }
                        prev.seen -> SerialChapterStatus.SEEN
                        else -> SerialChapterStatus.NEW
                    }
                    prevTitleToRecord = if (titleChanged) baselineTitle else prev.previousTitle
                }

                // Invalidate stale inline body when a linked entry drops its inline payload (#639).
                // The saved EPUB and savedTextSnapshot stay intact until replacement is confirmed.
                val resolvedBody = if (entry.body != null) {
                    entry.body
                } else if (entry.url != null) {
                    null
                } else {
                    prev.body
                }

                // Preserve stable primary key (prev.entryKey) so bookmarks/queue references never orphan,
                // and NEVER overwrite savedBookId / savedEditionDigest / savedTitle / savedTextSnapshot!
                result += prev.copy(
                    externalId = entry.externalId ?: prev.externalId,
                    canonicalUrl = entry.url ?: prev.canonicalUrl,
                    chapterOrder = orderIndex,
                    title = entry.title,
                    previousTitle = prevTitleToRecord,
                    summary = entry.summary,
                    body = resolvedBody,
                    html = entry.html,
                    language = entry.language.ifBlank { prev.language },
                    publishedAt = entry.publishedAt ?: prev.publishedAt,
                    updatedAt = entry.updatedAt ?: prev.updatedAt,
                    remoteEditionDigest = entry.editionDigest,
                    status = newStatus,
                    removedFromFeed = false,
                    lastSeenAt = nowMs,
                )
            }
        }

        // 4. Retain chapters removed from the feed (preserving offline downloads and provenance).
        var removedCount = 0
        var nextRemovedOrder = orderedIncoming.size
        for (old in existing.sortedBy { it.chapterOrder }) {
            if (old.entryKey !in matchedExistingKeys) {
                removedCount++
                if (old.saved) preservedDownloads++
                result += old.copy(
                    chapterOrder = nextRemovedOrder++,
                    status = SerialChapterStatus.REMOVED,
                    removedFromFeed = true,
                )
            }
        }

        return ReconcileResult(
            chapters = result,
            summary = SerialRefreshSummary(
                totalChapters = result.size,
                newCount = newCount,
                renamedCount = renamedCount,
                revisedCount = revisedCount,
                removedCount = removedCount,
                duplicateUrlsCollapsed = duplicates,
                preservedDownloadsCount = preservedDownloads,
            ),
        )
    }

    internal fun recomputeUnsavedStatus(
        removedFromFeed: Boolean,
        failed: Boolean,
        seen: Boolean,
    ): SerialChapterStatus = when {
        removedFromFeed -> SerialChapterStatus.REMOVED
        failed -> SerialChapterStatus.FAILED
        seen -> SerialChapterStatus.SEEN
        else -> SerialChapterStatus.NEW
    }

    /**
     * Clears orphaned Saved bindings whose target [SerialChapterRecord.savedBookId] is no longer
     * present in [installedBookIds], preserving `seen` and source metadata without triggering
     * any automatic download (#644).
     */
    fun clearOrphanedBookBindings(
        chapters: List<SerialChapterRecord>,
        installedBookIds: Set<String>,
    ): List<SerialChapterRecord> = chapters.map { chapter ->
        val boundId = chapter.savedBookId
        if (boundId != null && boundId !in installedBookIds) {
            chapter.copy(
                saved = false,
                savedBookId = null,
                savedEditionDigest = null,
                savedTitle = null,
                savedTextSnapshot = null,
                previousTitle = null,
                status = recomputeUnsavedStatus(
                    removedFromFeed = chapter.removedFromFeed,
                    failed = chapter.failed,
                    seen = chapter.seen,
                ),
            )
        } else {
            chapter
        }
    }

    private fun canonicalOrder(entries: List<FeedEntry>): List<FeedEntry> {
        if (entries.size <= 1) return entries
        val indexed = entries.withIndex().toList()
        val withNumbers = indexed.count { extractChapterNumber(it.value.title) != null }
        val distinctPublished = entries.mapNotNull { it.publishedAt }.distinct().size
        return when {
            withNumbers >= (entries.size * 2) / 3 && withNumbers >= 2 -> {
                indexed.sortedWith(
                    compareBy<IndexedValue<FeedEntry>>(
                        { extractChapterNumber(it.value.title) ?: Int.MAX_VALUE },
                        { it.value.publishedAt ?: Long.MAX_VALUE },
                        { it.index },
                    ),
                ).map { it.value }
            }
            distinctPublished >= 2 -> {
                indexed.sortedWith(
                    compareBy<IndexedValue<FeedEntry>>(
                        { it.value.publishedAt ?: Long.MAX_VALUE },
                        { extractChapterNumber(it.value.title) ?: Int.MAX_VALUE },
                        { it.index },
                    ),
                ).map { it.value }
            }
            else -> entries
        }
    }

    private fun allocateDistinctKey(entry: FeedEntry, reservedKeys: MutableSet<String>): String {
        if (reservedKeys.add(entry.key)) return entry.key
        val extId = entry.externalId?.takeIf(String::isNotBlank)
        if (extId != null) {
            val idKey = sha256Hex("id:$extId")
            if (reservedKeys.add(idKey)) return idKey
        }
        val base = "alt:${entry.key}|id:${extId.orEmpty()}|url:${entry.url?.normalize()?.toASCIIString().orEmpty()}"
        var suffix = 1
        while (true) {
            val candidate = sha256Hex("$base#$suffix")
            if (reservedKeys.add(candidate)) return candidate
            suffix++
        }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal data class ChapterRevisionDiff(
    val titleChanged: Boolean,
    val oldTitle: String,
    val newTitle: String,
    val oldEditionDigest: String?,
    val newEditionDigest: String,
    val addedLines: List<String>,
    val removedLines: List<String>,
    val unchangedCount: Int,
) {
    val hasChanges: Boolean
        get() = titleChanged || addedLines.isNotEmpty() || removedLines.isNotEmpty() ||
            (oldEditionDigest != null && oldEditionDigest != newEditionDigest)

    fun formatSummary(maxPreviewLines: Int = 6): String = buildString {
        if (titleChanged) {
            append("Title: ").append(oldTitle).append(" -> ").append(newTitle).append('\n')
        }
        append("Changes: +").append(addedLines.size)
            .append(" / -").append(removedLines.size)
            .append(" (").append(unchangedCount).append(" unchanged)")
        if (removedLines.isNotEmpty() || addedLines.isNotEmpty()) {
            append('\n')
            removedLines.take(maxPreviewLines / 2).forEach { line ->
                append("- ").append(line.take(140)).append('\n')
            }
            addedLines.take(maxPreviewLines / 2).forEach { line ->
                append("+ ").append(line.take(140)).append('\n')
            }
        }
    }.trim()
}

internal object ChapterRevisionDiffer {
    fun diff(
        oldTitle: String,
        newTitle: String,
        oldText: String,
        newText: String,
        oldDigest: String?,
        newDigest: String,
    ): ChapterRevisionDiff {
        val oldLines = normalizeLines(oldText)
        val newLines = normalizeLines(newText)
        val oldCounts = oldLines.groupingBy { it }.eachCount().toMutableMap()
        val added = ArrayList<String>()
        var unchanged = 0
        for (line in newLines) {
            val remaining = oldCounts[line] ?: 0
            if (remaining > 0) {
                oldCounts[line] = remaining - 1
                unchanged++
            } else {
                added += line
            }
        }
        val newCounts = newLines.groupingBy { it }.eachCount().toMutableMap()
        val removed = ArrayList<String>()
        for (line in oldLines) {
            val remaining = newCounts[line] ?: 0
            if (remaining > 0) {
                newCounts[line] = remaining - 1
            } else {
                removed += line
            }
        }
        return ChapterRevisionDiff(
            titleChanged = oldTitle.trim() != newTitle.trim(),
            oldTitle = oldTitle.trim(),
            newTitle = newTitle.trim(),
            oldEditionDigest = oldDigest,
            newEditionDigest = newDigest,
            addedLines = added,
            removedLines = removed,
            unchangedCount = unchanged,
        )
    }

    fun snapshotFromArticle(article: WebArticle): String =
        article.blocks.joinToString("\n") { it.text.trim() }.take(32_000)

    private fun normalizeLines(text: String): List<String> =
        text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
}

internal data class AcquisitionPlan(
    val toQueue: List<SerialChapterRecord>,
    val alreadySavedSkipped: List<SerialChapterRecord>,
    val revisionsNeedingReview: List<SerialChapterRecord>,
    val removedSkipped: List<SerialChapterRecord>,
    val boundedDeferredCount: Int,
    val estimatedHttpRequests: Int,
    val pacingIntervalMs: Long,
    val alreadyActiveSkipped: List<SerialChapterRecord> = emptyList(),
)

internal object SerialAcquisitionPlanner {
    const val DEFAULT_MAX_QUEUE_SIZE = 200
    const val DEFAULT_PACING_MS = 1_000L

    fun buildPlan(
        chapters: List<SerialChapterRecord>,
        selectedKeys: Set<String>? = null,
        existingActiveQueueSize: Int = 0,
        maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
        pacingIntervalMs: Long = DEFAULT_PACING_MS,
        activeSourceKeys: Set<String> = emptySet(),
        pausedOfflineSourceKeys: Set<String> = emptySet(),
    ): AcquisitionPlan {
        val candidates = if (selectedKeys == null) {
            chapters.sortedBy { it.chapterOrder }
        } else {
            chapters.filter { it.entryKey in selectedKeys }.sortedBy { it.chapterOrder }
        }
        val eligible = ArrayList<SerialChapterRecord>()
        val alreadySaved = ArrayList<SerialChapterRecord>()
        val alreadyActive = ArrayList<SerialChapterRecord>()
        val revisions = ArrayList<SerialChapterRecord>()
        val removed = ArrayList<SerialChapterRecord>()

        for (chapter in candidates) {
            when {
                chapter.removedFromFeed || chapter.status == SerialChapterStatus.REMOVED -> removed += chapter
                chapter.saved && (chapter.status == SerialChapterStatus.REVISED || chapter.status == SerialChapterStatus.RENAMED) ->
                    revisions += chapter
                chapter.saved -> alreadySaved += chapter
                chapter.entryKey in activeSourceKeys -> alreadyActive += chapter
                else -> eligible += chapter
            }
        }
        val availableSlots = (maxQueueSize - existingActiveQueueSize).coerceAtLeast(0)
        val toQueue = ArrayList<SerialChapterRecord>(eligible.size)
        var newSlotsUsed = 0
        var deferred = 0
        for (chapter in eligible) {
            if (chapter.entryKey in pausedOfflineSourceKeys) {
                // Already counted in existingActiveQueueSize; resuming PAUSED_OFFLINE consumes 0 extra slots (#648).
                toQueue += chapter
            } else if (newSlotsUsed < availableSlots) {
                toQueue += chapter
                newSlotsUsed++
            } else {
                deferred++
            }
        }
        val httpRequests = toQueue.count { it.body.isNullOrBlank() && it.canonicalUrl != null }
        return AcquisitionPlan(
            toQueue = toQueue,
            alreadySavedSkipped = alreadySaved,
            revisionsNeedingReview = revisions,
            removedSkipped = removed,
            boundedDeferredCount = deferred,
            estimatedHttpRequests = httpRequests,
            pacingIntervalMs = pacingIntervalMs,
            alreadyActiveSkipped = alreadyActive,
        )
    }
}

internal data class SerialQueueItem(
    val id: Long,
    val sourceId: Long,
    val entryKey: String,
    val title: String,
    val status: SerialQueueStatus,
    val replaceExisting: Boolean,
    val attemptCount: Int,
    val nextAttemptAt: Long,
    val retryAfterMs: Long?,
    val lastError: String?,
)

internal data class EnqueueResult(
    val enqueuedCount: Int,
    val skippedAlreadyActive: Int,
    val boundedDeferredCount: Int,
)

internal interface SerialQueueBackend {
    fun recoverInterrupted(nowMs: Long): Int
    fun activeCount(): Int
    fun enqueue(
        sourceId: Long,
        entryKeys: List<String>,
        replaceExisting: Boolean,
        maxQueueSize: Int,
        nowMs: Long,
    ): EnqueueResult
    fun nextRunnableItem(nowMs: Long): SerialQueueItem?
    fun earliestPendingWakeupMs(): Long?
    fun sourceNextAllowedAt(sourceId: Long): Long
    fun updateSourceNextAllowedAt(sourceId: Long, nextAllowedAtMs: Long)
    fun markRunning(itemId: Long, nowMs: Long): Boolean
    fun markCompleted(itemId: Long, nowMs: Long)
    fun markWaitingRetry(itemId: Long, nextAttemptAt: Long, retryAfterMs: Long?, error: String, nowMs: Long)
    fun markPausedOffline(itemId: Long, error: String, nowMs: Long)
    fun markFailed(itemId: Long, error: String, nowMs: Long)
    fun cancelItem(itemId: Long, nowMs: Long): Boolean
    fun cancelSource(sourceId: Long, nowMs: Long): Int
    fun cancelAll(nowMs: Long): Int
    fun listItems(sourceId: Long? = null): List<SerialQueueItem>
}

internal data class QueueRunReport(
    val completed: Int,
    val waitingRetry: Int,
    val pausedOffline: Int,
    val failed: Int,
    val cancelled: Boolean,
    val retryEvents: Int = 0,
)

internal object SerialQueueSummaryFormatter {
    fun format(report: QueueRunReport, isUkrainian: Boolean): String = if (isUkrainian) {
        "Черга: збережено ${report.completed}, очікують повтору ${report.waitingRetry}, офлайн ${report.pausedOffline}, помилок ${report.failed}."
    } else {
        "Queue: saved ${report.completed}, waiting retry ${report.waitingRetry}, offline ${report.pausedOffline}, failed ${report.failed}."
    }
}

internal enum class SerialChapterFilter {
    ALL,
    REVISED,
}

internal data class SerialChapterPage<T>(
    val items: List<T>,
    val pageIndex: Int,
    val totalPages: Int,
    val totalMatching: Int,
    val startOffset: Int,
    val endOffsetExclusive: Int,
    val hasPrev: Boolean,
    val hasNext: Boolean,
    val revisedTotal: Int,
    val filter: SerialChapterFilter,
)

/**
 * Paginates and filters long serial chapter lists independently of the bounded download queue (#640),
 * so chapters beyond the first 200 (up to 2,500+) remain reachable for reading and revision review.
 */
internal object SerialChapterBrowser {
    const val DEFAULT_PAGE_SIZE = 200

    fun <T> page(
        all: List<T>,
        pageIndex: Int = 0,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        filter: SerialChapterFilter = SerialChapterFilter.ALL,
        isRevised: (T) -> Boolean,
    ): SerialChapterPage<T> {
        require(pageSize > 0) { "pageSize must be > 0" }
        val revisedTotal = all.count(isRevised)
        val effectiveFilter = if (filter == SerialChapterFilter.REVISED && revisedTotal == 0) {
            SerialChapterFilter.ALL
        } else {
            filter
        }
        val filtered = if (effectiveFilter == SerialChapterFilter.REVISED) {
            all.filter(isRevised)
        } else {
            all
        }
        val totalMatching = filtered.size
        val totalPages = if (totalMatching == 0) 1 else (totalMatching + pageSize - 1) / pageSize
        val clampedPage = pageIndex.coerceIn(0, totalPages - 1)
        val start = clampedPage * pageSize
        val end = (start + pageSize).coerceAtMost(totalMatching)
        return SerialChapterPage(
            items = if (start < end) filtered.subList(start, end) else emptyList(),
            pageIndex = clampedPage,
            totalPages = totalPages,
            totalMatching = totalMatching,
            startOffset = start,
            endOffsetExclusive = end,
            hasPrev = clampedPage > 0,
            hasNext = clampedPage + 1 < totalPages,
            revisedTotal = revisedTotal,
            filter = effectiveFilter,
        )
    }
}

/**
 * Pure status-label formatter for feed chapter rows (#649).
 * Reserves "saved" / "збережено" labels strictly for chapters with [saved] == true.
 */
internal object SerialChapterLabels {
    fun statusLabel(
        status: SerialChapterStatus,
        saved: Boolean,
        seen: Boolean,
        failed: Boolean,
        queueStatus: SerialQueueStatus? = null,
        retryAfterMs: Long? = null,
        isUkrainian: Boolean,
    ): String {
        fun tr(uk: String, en: String): String = if (isUkrainian) uk else en
        return when {
            queueStatus == SerialQueueStatus.RUNNING -> tr("Завантажується…", "Downloading…")
            queueStatus == SerialQueueStatus.WAITING_RETRY -> {
                val sec = ((retryAfterMs ?: 0L) / 1000L).coerceAtLeast(1L)
                tr("Очікує повтору (${sec}с)", "Retry in ${sec}s")
            }
            queueStatus == SerialQueueStatus.PAUSED_OFFLINE -> tr("Пауза (офлайн)", "Paused (offline)")
            queueStatus == SerialQueueStatus.QUEUED -> tr("У черзі", "Queued")
            status == SerialChapterStatus.REVISED && saved -> tr("Оновлено · переглянути зміни", "Revised · review diff")
            status == SerialChapterStatus.REVISED -> tr("Оновлено", "Updated")
            status == SerialChapterStatus.RENAMED && saved -> tr("Перейменовано · збережено", "Renamed · saved")
            status == SerialChapterStatus.RENAMED && seen -> tr("Перейменовано · переглянуто", "Renamed · seen")
            status == SerialChapterStatus.RENAMED -> tr("Перейменовано", "Renamed")
            status == SerialChapterStatus.REMOVED && saved -> tr("Видалено зі стрічки · збережено", "Removed from feed · saved offline")
            status == SerialChapterStatus.REMOVED -> tr("Видалено зі стрічки", "Removed from feed")
            failed -> tr("Помилка імпорту", "Import failed")
            saved -> tr("Збережено", "Saved")
            seen -> tr("Переглянуто", "Seen")
            else -> tr("Нове", "New")
        }
    }
}

/**
 * Resumable, bounded offline download queue engine with per-source pacing,
 * server-requested Retry-After delays, immediate cancellation, and restart recovery.
 */
internal class SerialQueueEngine(
    private val backend: SerialQueueBackend,
    private val fetchAndSave: (SerialQueueItem, OpdsRequest) -> Unit,
    private val minSourcePacingMs: Long = SerialAcquisitionPlanner.DEFAULT_PACING_MS,
    private val maxRetryAttempts: Int = 5,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
) {
    private val stopped = AtomicBoolean(false)
    private val activeRequest = AtomicReference<OpdsRequest?>()

    fun recoverInterrupted(): Int = backend.recoverInterrupted(clockMs())

    fun stop() {
        stopped.set(true)
        activeRequest.getAndSet(null)?.cancel()
    }

    fun cancelAll(): Int {
        stop()
        return backend.cancelAll(clockMs())
    }

    fun cancelSource(sourceId: Long): Int {
        activeRequest.get()?.cancel()
        return backend.cancelSource(sourceId, clockMs())
    }

    fun cancelItem(itemId: Long): Boolean {
        return backend.cancelItem(itemId, clockMs())
    }

    fun resetStop() {
        stopped.set(false)
    }

    /**
     * Drains runnable items in bounded order.
     * If [waitForRetryDelays] is true, sleeps until server-requested Retry-After / pacing deadlines
     * up to [maxSingleWaitMs] so callers/tests can verify real retry completion cleanly.
     */
    fun drain(
        waitForRetryDelays: Boolean = true,
        maxSingleWaitMs: Long = 30_000L,
        onProgress: ((SerialQueueItem) -> Unit)? = null,
    ): QueueRunReport {
        stopped.set(false)
        backend.recoverInterrupted(clockMs())
        var completed = 0
        var failed = 0
        var retryEvents = 0
        val waitingRetryIds = LinkedHashSet<Long>()
        val pausedOfflineIds = LinkedHashSet<Long>()

        fun buildReport(cancelled: Boolean) = QueueRunReport(
            completed = completed,
            waitingRetry = waitingRetryIds.size,
            pausedOffline = pausedOfflineIds.size,
            failed = failed,
            cancelled = cancelled,
            retryEvents = retryEvents,
        )

        while (!stopped.get() && !Thread.currentThread().isInterrupted) {
            val now = clockMs()
            val item = backend.nextRunnableItem(now)
            if (item == null) {
                val nextWake = backend.earliestPendingWakeupMs()
                if (waitForRetryDelays && nextWake != null) {
                    val delay = (nextWake - now).coerceAtLeast(0L)
                    if (delay <= maxSingleWaitMs) {
                        try {
                            if (delay > 0L) sleeper(delay)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return buildReport(cancelled = true)
                        }
                        continue
                    }
                }
                break
            }

            // Enforce per-source pacing and Retry-After source backoff.
            val sourceAllowedAt = backend.sourceNextAllowedAt(item.sourceId)
            val waitMs = maxOf(sourceAllowedAt, item.nextAttemptAt) - clockMs()
            if (waitMs > 0L) {
                if (waitForRetryDelays && waitMs <= maxSingleWaitMs) {
                    try {
                        sleeper(waitMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return buildReport(cancelled = true)
                    }
                    if (stopped.get()) {
                        return buildReport(cancelled = true)
                    }
                } else {
                    break
                }
            }

            val runStart = clockMs()
            if (!backend.markRunning(item.id, runStart)) continue
            waitingRetryIds.remove(item.id)
            pausedOfflineIds.remove(item.id)
            onProgress?.invoke(item.copy(status = SerialQueueStatus.RUNNING))
            val req = OpdsRequest()
            activeRequest.set(req)
            try {
                fetchAndSave(item, req)
                val doneAt = clockMs()
                backend.markCompleted(item.id, doneAt)
                if (minSourcePacingMs > 0L) {
                    val existingDeadline = backend.sourceNextAllowedAt(item.sourceId)
                    backend.updateSourceNextAllowedAt(item.sourceId, maxOf(existingDeadline, doneAt + minSourcePacingMs))
                }
                completed++
                onProgress?.invoke(item.copy(status = SerialQueueStatus.COMPLETED))
            } catch (_: InterruptedIOException) {
                if (stopped.get() || req.isCancelled()) {
                    backend.cancelItem(item.id, clockMs())
                    return buildReport(cancelled = true)
                } else {
                    backend.recoverInterrupted(clockMs())
                    return buildReport(cancelled = true)
                }
            } catch (error: WebImportException) {
                val errAt = clockMs()
                when {
                    error.problem == WebProblem.HTTP && (error.httpStatus == 429 || error.httpStatus == 503) -> {
                        val nextAttempts = item.attemptCount + 1
                        val delayMs = error.retryAfterMillis ?: (minSourcePacingMs * (1 shl nextAttempts.coerceAtMost(4))).coerceAtLeast(1_000L)
                        val wakeAt = errAt + delayMs
                        val existingDeadline = backend.sourceNextAllowedAt(item.sourceId)
                        backend.updateSourceNextAllowedAt(item.sourceId, maxOf(existingDeadline, wakeAt))
                        if (nextAttempts >= maxRetryAttempts) {
                            backend.markFailed(item.id, "HTTP_${error.httpStatus}_EXHAUSTED", errAt)
                            failed++
                        } else {
                            backend.markWaitingRetry(item.id, wakeAt, delayMs, "HTTP_${error.httpStatus}", errAt)
                            waitingRetryIds.add(item.id)
                            retryEvents++
                        }
                    }
                    error.problem == WebProblem.OFFLINE -> {
                        backend.markPausedOffline(item.id, "OFFLINE", errAt)
                        pausedOfflineIds.add(item.id)
                    }
                    error.problem == WebProblem.TIMEOUT || error.problem == WebProblem.NETWORK -> {
                        val nextAttempts = item.attemptCount + 1
                        if (nextAttempts >= maxRetryAttempts) {
                            backend.markFailed(item.id, error.problem.name, errAt)
                            failed++
                        } else {
                            val delayMs = (minSourcePacingMs * nextAttempts).coerceAtLeast(500L)
                            backend.markWaitingRetry(item.id, errAt + delayMs, delayMs, error.problem.name, errAt)
                            waitingRetryIds.add(item.id)
                            retryEvents++
                        }
                    }
                    else -> {
                        backend.markFailed(item.id, error.httpStatus?.let { "HTTP_$it" } ?: error.problem.name, errAt)
                        failed++
                    }
                }
            } catch (error: Exception) {
                backend.markFailed(item.id, error.message ?: error.javaClass.simpleName, clockMs())
                failed++
            } finally {
                activeRequest.compareAndSet(req, null)
            }
        }

        return buildReport(cancelled = stopped.get())
    }
}
