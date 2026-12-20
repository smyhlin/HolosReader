package com.holos.reader.tts

import com.holos.reader.epub.PublisherNoteExtractor
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianTextNormalizer
import kotlin.math.roundToLong

/**
 * Shared narration plan used by both offline rendering and cache validation (#42, #181)
 * so decorative scene breaks (e.g. `* * *`) that normalize to silence and inline footnotes
 * inside mixed chapters are excluded consistently without silencing dedicated notes chapters.
 */
object NarrationPlan {
    internal fun isSpoken(block: ReaderBlock): Boolean =
        block.isSpeakable && UkrainianTextNormalizer.normalize(block.text).isNotBlank()

    fun spokenBlockIds(blocks: List<ReaderBlock>, includeFootnotes: Boolean = false): List<Int> =
        PublisherNoteExtractor.filterSpeakableBlocks(blocks, includeFootnotesInQueue = includeFootnotes)
            .filter(::isSpoken)
            .map { it.index }

    /**
     * Steps to the previous or next block on the active spoken TTS queue (skipping images,
     * silence-only breaks, and excluded inline footnotes in mixed chapters, while keeping
     * dedicated notes chapters navigable).
     */
    fun adjacentSpokenBlock(
        blocks: List<ReaderBlock>,
        currentBlockIndex: Int,
        delta: Int,
        includeFootnotes: Boolean = false,
    ): Int {
        if (blocks.isEmpty()) return 0
        val clamped = currentBlockIndex.coerceIn(0, blocks.lastIndex)
        if (delta == 0) return clamped
        val spokenIds = spokenBlockIds(blocks, includeFootnotes = includeFootnotes)
        if (spokenIds.isEmpty()) return clamped
        return if (delta > 0) {
            spokenIds.firstOrNull { it > clamped } ?: spokenIds.last()
        } else {
            spokenIds.lastOrNull { it < clamped } ?: spokenIds.first()
        }
    }
}

/**
 * Precomputed O(1) timing and O(log N) invertible seek timeline for a chapter (#27, #38).
 * Built once when a chapter commits so paragraph callbacks do zero full-chapter scans and
 * seeking to any reported lock-screen timestamp returns the exact same block.
 */
class ChapterTimeline(val blocks: List<ReaderBlock>) {
    private val prefixChars = LongArray(blocks.size + 1)
    private val speakableIndices: IntArray

    val totalSpeakableChars: Long get() = prefixChars[blocks.size]

    init {
        val spokenSet = NarrationPlan.spokenBlockIds(blocks).toHashSet()
        val speakables = ArrayList<Int>(spokenSet.size)
        var acc = 0L
        for (i in blocks.indices) {
            val b = blocks[i]
            val weight = if (b.index in spokenSet) b.text.length.coerceAtLeast(1).toLong() else 0L
            if (weight > 0L) speakables.add(i)
            acc += weight
            prefixChars[i + 1] = acc
        }
        speakableIndices = speakables.toIntArray()
    }

    fun estimateTimingMs(activeBlockIndex: Int, speed: Float): Pair<Long, Long> {
        val total = totalSpeakableChars
        if (total <= 0L) return 0L to 0L
        val safeSpeed = speed.coerceIn(0.5f, 2.5f)
        val cps = 14.0 * safeSpeed
        val idx = activeBlockIndex.coerceIn(0, blocks.size)
        val before = prefixChars[idx]
        val posMs = ((before / cps) * 1000.0).roundToLong().coerceAtLeast(0L)
        val durMs = ((total / cps) * 1000.0).roundToLong().coerceAtLeast(1L)
        return posMs.coerceAtMost(durMs) to durMs
    }

    fun estimateElapsedRemainingSec(activeBlockIndex: Int, speed: Float): Pair<Int, Int> {
        val (posMs, durMs) = estimateTimingMs(activeBlockIndex, speed)
        val elapsedSec = (posMs / 1000L).toInt()
        val remainSec = ((durMs - posMs).coerceAtLeast(0L) / 1000L).toInt()
        return elapsedSec to remainSec
    }

    /**
     * Exact inverse of [estimateTimingMs]: maps a [0f..1f] timeline fraction to the speakable
     * block whose [prefixChars[i], prefixChars[i+1]) interval contains `targetChar`.
     */
    fun blockIndexForFraction(fraction: Float): Int {
        if (blocks.isEmpty()) return 0
        if (speakableIndices.isEmpty()) return 0
        val total = totalSpeakableChars
        if (total <= 0L) return speakableIndices[0]
        val f = fraction.coerceIn(0f, 1f)
        if (f >= 1f) return speakableIndices.last()
        val targetChar = (f.toDouble() * total.toDouble()).roundToLong().coerceIn(0L, total - 1L)
        // Binary search for largest speakable index i where prefixChars[i] <= targetChar
        var lo = 0
        var hi = speakableIndices.lastIndex
        var ans = speakableIndices[0]
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val blkIdx = speakableIndices[mid]
            if (prefixChars[blkIdx] <= targetChar) {
                ans = blkIdx
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}

/**
 * Determines whether an explicit start at [startIdx] targets a speakable inline footnote
 * excluded from normal continuous narration, and whether a cached WAV covers that start block.
 */
object ExplicitStartEligibility {
    enum class Route {
        NORMAL_SPOKEN,
        EXPLICIT_INLINE_NOTE,
        NOTHING_TO_READ,
    }

    data class Decision(
        val route: Route,
        val baseSpokenIds: List<Int>,
        val effectiveSpokenIds: List<Int>,
        val isExplicitExcludedNote: Boolean,
    )

    fun resolve(blocks: List<ReaderBlock>, startIdx: Int): Decision {
        val baseSpokenIds = NarrationPlan.spokenBlockIds(blocks)
        val startBlock = blocks.getOrNull(startIdx)
        val isExplicitExcludedNote = startBlock != null &&
            startBlock.type == com.holos.reader.epub.BlockType.FOOTNOTE &&
            startBlock.isSpeakable &&
            startBlock.index !in baseSpokenIds
        if (isExplicitExcludedNote) {
            val combined = (baseSpokenIds + startBlock.index).distinct().sorted()
            return Decision(
                route = Route.EXPLICIT_INLINE_NOTE,
                baseSpokenIds = baseSpokenIds,
                effectiveSpokenIds = combined,
                isExplicitExcludedNote = true,
            )
        }
        if (baseSpokenIds.isEmpty() || baseSpokenIds.none { it >= startIdx }) {
            return Decision(
                route = Route.NOTHING_TO_READ,
                baseSpokenIds = baseSpokenIds,
                effectiveSpokenIds = baseSpokenIds,
                isExplicitExcludedNote = false,
            )
        }
        return Decision(
            route = Route.NORMAL_SPOKEN,
            baseSpokenIds = baseSpokenIds,
            effectiveSpokenIds = baseSpokenIds,
            isExplicitExcludedNote = false,
        )
    }

    fun canUseCachedWav(
        decision: Decision,
        startIdx: Int,
        cachedBlockIndices: Set<Int>,
    ): Boolean {
        if (decision.isExplicitExcludedNote) {
            return startIdx in cachedBlockIndices
        }
        return cachedBlockIndices.any { it >= startIdx }
    }
}

/**
 * Ensures Android MediaSession playback rate matches the clock domain of the reported
 * position/duration so narration speed is never applied twice (#624).
 *
 * - Synthesized TTS and saved chapter WAV publish wall-clock-scaled [ChapterTimeline.estimateTimingMs]
 *   values (already divided by speech speed), so MediaSession must advance at 1.0x real time.
 * - Authored Audio (EPUB Media Overlay) publishes recorded audio-file timestamps, so MediaSession
 *   advances at the active Media Overlay playback speed.
 */
object MediaSessionClockPolicy {
    const val TTS_WALL_CLOCK_RATE: Float = 1.0f

    fun ttsMediaSessionRate(isPlaying: Boolean, isPaused: Boolean): Float =
        if (isPlaying && !isPaused) TTS_WALL_CLOCK_RATE else 0f

    fun mediaOverlayMediaSessionRate(isPlaying: Boolean, isPaused: Boolean, playbackSpeed: Float): Float =
        if (isPlaying && !isPaused) playbackSpeed.coerceIn(0.5f, 2.5f) else 0f

    fun extrapolatePositionMs(positionMs: Long, durationMs: Long, rate: Float, elapsedWallMs: Long): Long {
        if (durationMs <= 0L) return 0L
        val delta = (elapsedWallMs.coerceAtLeast(0L).toDouble() * rate.toDouble()).roundToLong()
        return (positionMs + delta).coerceIn(0L, durationMs)
    }
}
