package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplicitStartEligibilityTest {

    @Test
    fun trailingInlineFootnoteIsEligibleForExplicitPlayAndBypassesIncompleteCachedWav() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Body prose."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Trailing footnote text."),
        )

        val decision = ExplicitStartEligibility.resolve(blocks, startIdx = 1)
        assertEquals(ExplicitStartEligibility.Route.EXPLICIT_INLINE_NOTE, decision.route)
        assertTrue(decision.isExplicitExcludedNote)
        assertEquals(listOf(0), decision.baseSpokenIds)
        assertEquals(listOf(0, 1), decision.effectiveSpokenIds)

        // Cached WAV covering only prose [0] must NOT be used for explicit footnote 1.
        assertFalse(ExplicitStartEligibility.canUseCachedWav(decision, startIdx = 1, cachedBlockIndices = setOf(0)))
        // If a cached WAV actually includes block 1, it may be used.
        assertTrue(ExplicitStartEligibility.canUseCachedWav(decision, startIdx = 1, cachedBlockIndices = setOf(0, 1)))
    }

    @Test
    fun middleInlineFootnoteWithCachedWavBypassesWavInsteadOfJumpingToNextProse() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "First prose."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Middle footnote."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Second prose."),
        )

        val explicitNote = ExplicitStartEligibility.resolve(blocks, startIdx = 1)
        assertEquals(ExplicitStartEligibility.Route.EXPLICIT_INLINE_NOTE, explicitNote.route)
        assertTrue(explicitNote.isExplicitExcludedNote)
        assertFalse(ExplicitStartEligibility.canUseCachedWav(explicitNote, startIdx = 1, cachedBlockIndices = setOf(0, 2)))

        // Ordinary continuous playback from block 0 still excludes inline note and uses cached WAV [0, 2].
        val normal = ExplicitStartEligibility.resolve(blocks, startIdx = 0)
        assertEquals(ExplicitStartEligibility.Route.NORMAL_SPOKEN, normal.route)
        assertFalse(normal.isExplicitExcludedNote)
        assertEquals(listOf(0, 2), normal.baseSpokenIds)
        assertTrue(ExplicitStartEligibility.canUseCachedWav(normal, startIdx = 0, cachedBlockIndices = setOf(0, 2)))
    }

    @Test
    fun dedicatedNotesChapterRemainsNormalSpokenAndUnspeakableTrailingImageReturnsNothingToRead() {
        val notesOnly = listOf(
            ReaderBlock(0, BlockType.FOOTNOTE, "Note one."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Note two."),
        )
        val notesDecision = ExplicitStartEligibility.resolve(notesOnly, startIdx = 1)
        assertEquals(ExplicitStartEligibility.Route.NORMAL_SPOKEN, notesDecision.route)
        assertFalse(notesDecision.isExplicitExcludedNote)
        assertEquals(listOf(0, 1), notesDecision.baseSpokenIds)

        val trailingImage = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Body prose."),
            ReaderBlock(1, BlockType.IMAGE, ""),
        )
        val imageDecision = ExplicitStartEligibility.resolve(trailingImage, startIdx = 1)
        assertEquals(ExplicitStartEligibility.Route.NOTHING_TO_READ, imageDecision.route)
        assertFalse(imageDecision.isExplicitExcludedNote)
    }
}
