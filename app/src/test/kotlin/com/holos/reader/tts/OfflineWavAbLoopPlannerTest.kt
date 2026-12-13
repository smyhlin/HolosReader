package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineWavAbLoopPlannerTest {

    private fun simulate(
        entryBlockIndices: List<Int>,
        startPos: Int,
        loopProvider: (step: Int) -> Pair<Int, Int>,
        maxSteps: Int = 20,
    ): List<Int> {
        val played = mutableListOf<Int>()
        var pos = startPos
        var step = 0
        while (pos in entryBlockIndices.indices && step < maxSteps) {
            played.add(entryBlockIndices[pos])
            val (a, b) = loopProvider(step)
            pos = OfflineWavAbLoopPlanner.nextEntryPos(entryBlockIndices, pos, a, b)
            step++
        }
        return played
    }

    @Test
    fun loopEndingOnNonAudioBlockStaysInsideRangeAndClearingRestoresForwardPlayback() {
        // Blocks: 0=prose, 1=image (no WAV entry), 2=prose, 3=prose
        val wavEntries = listOf(0, 2, 3)

        // Loop A=0, B=1 for 3 iterations, then clear loop -> must repeat only 0, never leak to 2 until cleared.
        val played = simulate(
            entryBlockIndices = wavEntries,
            startPos = 0,
            loopProvider = { step -> if (step < 2) (0 to 1) else (-1 to -1) },
        )
        assertEquals(listOf(0, 0, 0, 2, 3), played)
    }

    @Test
    fun emptyRangeWithNoWavEntryNeverRepeatsFollowingBlock() {
        // Blocks: 0=prose, 1=image, 2=prose, 3=prose; A=1, B=1 has no WAV entry.
        val wavEntries = listOf(0, 2, 3)
        val played = simulate(
            entryBlockIndices = wavEntries,
            startPos = 0,
            loopProvider = { 1 to 1 },
        )
        assertEquals(listOf(0, 2, 3), played)
    }

    @Test
    fun trailingNonAudioBlockBRewindsAfterFinalSpokenEntry() {
        // Blocks: 0=prose, 1=image, 2=prose, 3=trailing image; A=0, B=3.
        val wavEntries = listOf(0, 2)
        val played = simulate(
            entryBlockIndices = wavEntries,
            startPos = 0,
            loopProvider = { step -> if (step < 3) (0 to 3) else (-1 to -1) },
        )
        assertEquals(listOf(0, 2, 0, 2), played)
    }
}
