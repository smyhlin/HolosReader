package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterTimelineAndJumpSpokenQueueTest {

    @Test
    fun previousAndNextParagraphSkipExcludedInlineFootnoteInMixedChapter() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Opening prose paragraph."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Inline footnote skipped during continuous TTS."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Following prose paragraph."),
        )

        // Previous from prose 2 lands on prose 0 (never inline footnote 1).
        assertEquals(0, NarrationPlan.adjacentSpokenBlock(blocks, currentBlockIndex = 2, delta = -1))
        // Next from prose 0 lands on prose 2 (never inline footnote 1).
        assertEquals(2, NarrationPlan.adjacentSpokenBlock(blocks, currentBlockIndex = 0, delta = +1))
        // Stepping from inline footnote 1 itself moves to the nearest spoken prose.
        assertEquals(0, NarrationPlan.adjacentSpokenBlock(blocks, currentBlockIndex = 1, delta = -1))
        assertEquals(2, NarrationPlan.adjacentSpokenBlock(blocks, currentBlockIndex = 1, delta = +1))
    }

    @Test
    fun lockScreenSeekTimelineNeverMapsToExcludedTrailingOrMiddleInlineFootnote() {
        val trailingNoteBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Short opening prose."),
            ReaderBlock(1, BlockType.FOOTNOTE, "A very long trailing inline footnote that must not receive timeline weight."),
        )
        val trailingTimeline = ChapterTimeline(trailingNoteBlocks)
        assertEquals(trailingNoteBlocks[0].text.length.toLong(), trailingTimeline.totalSpeakableChars)
        for (f in listOf(0f, 0.25f, 0.5f, 0.75f, 0.99f, 1.0f)) {
            assertEquals(0, trailingTimeline.blockIndexForFraction(f))
        }

        val middleNoteBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "First prose paragraph."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Long excluded middle footnote that should have zero duration weight."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Second prose paragraph."),
        )
        val middleTimeline = ChapterTimeline(middleNoteBlocks)
        for (step in 0..20) {
            val mapped = middleTimeline.blockIndexForFraction(step / 20f)
            assertTrue("Seek must never land on excluded inline footnote 1, got $mapped", mapped == 0 || mapped == 2)
        }
    }

    @Test
    fun dedicatedNotesChapterRemainsSeekableAndNavigable() {
        val notesOnly = listOf(
            ReaderBlock(0, BlockType.FOOTNOTE, "First endnote text."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Second endnote text."),
        )
        assertEquals(1, NarrationPlan.adjacentSpokenBlock(notesOnly, currentBlockIndex = 0, delta = +1))
        assertEquals(0, NarrationPlan.adjacentSpokenBlock(notesOnly, currentBlockIndex = 1, delta = -1))

        val timeline = ChapterTimeline(notesOnly)
        assertEquals(0, timeline.blockIndexForFraction(0.1f))
        assertEquals(1, timeline.blockIndexForFraction(0.9f))
    }
}
