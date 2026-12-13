package com.holos.reader.tts

/**
 * Pure A-B loop transition planner for saved chapter WAV playback.
 *
 * Ensures repeat stays strictly inside the inclusive [loopStartBlock..loopEndBlock] range
 * even when block B has no WAV entry (e.g. an image, HR, or skipped inline footnote) or
 * trails the final spoken entry, and never loops an unrelated block outside an empty range.
 */
internal object OfflineWavAbLoopPlanner {

    fun nextEntryPos(
        entryBlockIndices: List<Int>,
        currentEntryPos: Int,
        loopStartBlock: Int,
        loopEndBlock: Int,
    ): Int {
        if (loopStartBlock < 0 || loopEndBlock < loopStartBlock || currentEntryPos !in entryBlockIndices.indices) {
            return currentEntryPos + 1
        }
        val firstInRange = entryBlockIndices.indexOfFirst { it in loopStartBlock..loopEndBlock }
        if (firstInRange < 0) {
            return currentEntryPos + 1
        }
        val lastInRange = entryBlockIndices.indexOfLast { it in loopStartBlock..loopEndBlock }
        return if (currentEntryPos >= lastInRange) {
            firstInRange
        } else {
            currentEntryPos + 1
        }
    }
}
