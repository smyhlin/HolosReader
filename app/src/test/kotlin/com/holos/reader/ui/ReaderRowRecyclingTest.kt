package com.holos.reader.ui

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.TableCellMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderRowRecyclingTest {

    @Test
    fun sceneBreakHrUsesDedicatedViewTypeSeparateFromParagraphs() {
        val paragraph = ReaderBlock(index = 0, type = BlockType.PARAGRAPH, text = "Old paragraph.")
        val heading = ReaderBlock(index = 1, type = BlockType.HEADING_1, text = "Chapter 1")
        val hr = ReaderBlock(index = 2, type = BlockType.HR, text = "")
        val image = ReaderBlock(index = 3, type = BlockType.IMAGE, text = "")
        val tableRow = ReaderBlock(
            index = 4,
            type = BlockType.TABLE_ROW,
            text = "A | B",
            tableCells = listOf(TableCellMetadata("A"), TableCellMetadata("B")),
        )
        val emptyTableRow = ReaderBlock(index = 5, type = BlockType.TABLE_ROW, text = "Fallback")

        val paragraphType = ReaderActivity.resolveBlockViewType(paragraph)
        val hrType = ReaderActivity.resolveBlockViewType(hr)
        val imageType = ReaderActivity.resolveBlockViewType(image)
        val tableType = ReaderActivity.resolveBlockViewType(tableRow)
        val nextChapterType = ReaderActivity.resolveBlockViewType(null)

        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_TEXT, paragraphType)
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_TEXT, ReaderActivity.resolveBlockViewType(heading))
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_TEXT, ReaderActivity.resolveBlockViewType(emptyTableRow))
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_HR, hrType)
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_IMAGE, imageType)
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_TABLE_ROW, tableType)
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_NEXT_CHAPTER, nextChapterType)

        assertNotEquals(paragraphType, hrType)
        val allTypes = setOf(paragraphType, hrType, imageType, tableType, nextChapterType)
        assertEquals(ReaderActivity.BLOCK_VIEW_TYPE_COUNT, allTypes.size)
        assertTrue(allTypes.all { it in 0 until ReaderActivity.BLOCK_VIEW_TYPE_COUNT })
    }
}
