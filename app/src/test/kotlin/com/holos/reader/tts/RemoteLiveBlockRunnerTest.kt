package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.remote.ReaderRequestCancellation
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteLiveBlockRunnerTest {

    @Test
    fun abRangeContainingOnlyExcludedInlineFootnoteDoesNotSpinAndFinishesChapterOnce() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "First prose paragraph."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Inline footnote excluded from normal queue."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Second prose paragraph."),
        )
        val emittedBlocks = mutableListOf<Int>()
        var chapterEndCount = 0

        RemoteLiveBlockRunner.run(
            generation = 1L,
            isCurrent = { true },
            consentStillCurrent = { true },
            cancel = ReaderRequestCancellation { false },
            blocks = blocks,
            startIdx = 0,
            sampleRate = 24_000,
            abLoopBounds = { 1 to 1 },
            streamBlock = { idx, _, feed, _ ->
                emittedBlocks.add(idx)
                feed(FloatArray(240) { 0.1f })
                true
            },
            onAudio = { _, _ -> },
            onBlockComplete = { _, _, _ -> },
            onChapterEnd = { chapterEndCount++ },
        )

        assertEquals(listOf(0, 2), emittedBlocks)
        assertEquals(1, chapterEndCount)
    }

    @Test
    fun abRangeContainingValidSpokenBlockLoopsUntilCleared() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "First prose paragraph."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Inline footnote."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Second prose paragraph."),
        )
        val emittedBlocks = mutableListOf<Int>()
        var chapterEndCount = 0
        var loopActive = true

        RemoteLiveBlockRunner.run(
            generation = 1L,
            isCurrent = { true },
            consentStillCurrent = { true },
            cancel = ReaderRequestCancellation { false },
            blocks = blocks,
            startIdx = 0,
            sampleRate = 24_000,
            abLoopBounds = { if (loopActive) 0 to 1 else -1 to -1 },
            streamBlock = { idx, _, feed, _ ->
                emittedBlocks.add(idx)
                if (emittedBlocks.count { it == 0 } >= 2) loopActive = false
                feed(FloatArray(240) { 0.1f })
                true
            },
            onAudio = { _, _ -> },
            onBlockComplete = { _, _, _ -> },
            onChapterEnd = { chapterEndCount++ },
        )

        // Block 0 repeats twice while loop (0..1) is active, then clears and proceeds to block 2.
        assertEquals(listOf(0, 0, 2), emittedBlocks)
        assertEquals(1, chapterEndCount)
    }
}
