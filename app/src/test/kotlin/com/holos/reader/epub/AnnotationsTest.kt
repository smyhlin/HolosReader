package com.holos.reader.epub

import com.holos.reader.remote.SyncWireCodec
import com.holos.reader.ui.AnnotationsDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnotationsTest {
    @Test
    fun exportsPortableMarkdownAndVersionedJsonWithoutLeakingSecrets() {
        val spine = listOf(SpineItem(0, "c0", "Text/ch1.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(3, BlockType.PARAGRAPH, "Му\u0301дрий мандрівник зупинився біля річки."))
        val loc = PublicationLocatorResolver.capture("book-1", "deadbeef", spine, 0, blocks, 3, 0, 19)
        val ann = BookAnnotation(1L, "book-1", AnnotationKind.NOTE, AnnotationColor.GREEN.hex, "Важлива сцена", loc.quote, 0, 3, loc.startOffset, loc.endOffset, loc.toJson(), 1700000000000L, 1700000000000L)
        val md = AnnotationExporter.toMarkdown("Синтетична книга", "Автор", listOf(ann), mapOf(0 to "Розділ 1"))
        assertTrue(md.contains("# Синтетична книга") && md.contains("## Розділ 1 (Block 3)") && md.contains("Важлива сцена"))
        assertFalse(md.contains("Bearer") || md.contains("http://"))
        val json = AnnotationExporter.toVersionedJson("Синтетична книга", "Автор", "deadbeef", listOf(ann))
        assertTrue(json.contains("\"schemaVersion\": 1") && json.contains("\"kind\": \"NOTE\"") && json.contains("\"locator\":"))
        assertFalse(json.contains("Bearer"))
    }

    @Test
    fun r574_capturedNoteTargetPreservesOriginChapterWhenPlaybackAutoAdvances() {
        val book = BookRecord(
            id = "book-r574",
            title = "Chronicle",
            author = "Author",
            fileName = "chronicle.epub",
            contentSha256 = "sha-r574",
            chapterCount = 2,
        )
        val spine = listOf(
            SpineItem(0, "s0", "Text/ch01.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "Text/ch02.xhtml", "application/xhtml+xml"),
        )
        val chapterABlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Chapter A opening line."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Chapter A second line."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Alpha secret passage in chapter A for note."),
        )
        val chapterBBlocksSameIndex = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Chapter B opening."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Chapter B middle."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Beta completely different text in chapter B."),
        )
        val chapterBBlocksShorter = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Short chapter B with only one block."),
        )

        // Capture when paragraph action menu opens while reader is on chapter A, block 2.
        var mutableChapterIndex = 0
        val mutableCurrentBlocks = chapterABlocks.toMutableList()
        val captured = AnnotationsDialog.captureNoteTarget(
            book = book,
            spine = spine,
            spineIndex = mutableChapterIndex,
            blocks = mutableCurrentBlocks.toList(),
            block = chapterABlocks[2],
        )

        // Simulate TTS/Media Overlay auto-advancing to chapter B (with same block index) while menu/editor is open.
        mutableChapterIndex = 1
        mutableCurrentBlocks.clear()
        mutableCurrentBlocks.addAll(chapterBBlocksSameIndex)

        val saved = captured.buildAnnotation(AnnotationColor.BLUE.hex, "My note on chapter A")
        assertEquals(0, saved.spineIndex)
        assertEquals(2, saved.blockIndex)
        assertEquals("Alpha secret passage in chapter A for note.", saved.quote)
        assertEquals(AnnotationKind.NOTE, saved.kind)
        assertEquals(AnnotationColor.BLUE.hex, saved.colorHex)
        assertEquals("My note on chapter A", saved.noteText)

        val parsedLoc = PublicationLocator.fromJson(saved.locatorJson)
        assertNotNull(parsedLoc)
        assertEquals("Text/ch01.xhtml", parsedLoc!!.spineHref)
        assertEquals(0, parsedLoc.spineIndex)
        assertEquals(2, parsedLoc.blockIndex)
        assertEquals("Alpha secret passage in chapter A for note.", parsedLoc.quote)
        assertEquals(0, parsedLoc.startOffset)
        assertEquals("Alpha secret passage in chapter A for note.".length, parsedLoc.endOffset)

        // Verify sync payload built from the saved annotation carries chapter A's locator and spineIndex.
        val payloadJson = SyncWireCodec.encodeAnnotationPayload(
            kind = saved.kind.name,
            colorHex = saved.colorHex,
            noteText = saved.noteText,
            quote = saved.quote,
            spineIndex = saved.spineIndex,
            blockIndex = saved.blockIndex,
            startOffset = saved.startOffset,
            endOffset = saved.endOffset,
            locatorJson = saved.locatorJson,
        )
        val payload = SyncWireCodec.parseJsonObject(payloadJson)!!
        assertEquals(0, (payload["spineIndex"] as Number).toInt())
        assertEquals(2, (payload["blockIndex"] as Number).toInt())
        assertEquals("Alpha secret passage in chapter A for note.", payload["quote"])
        assertEquals(saved.locatorJson, payload["locatorJson"])

        // Also simulate advancing to a shorter chapter B that lacks block index 2.
        mutableCurrentBlocks.clear()
        mutableCurrentBlocks.addAll(chapterBBlocksShorter)
        val highlightOnly = captured.buildAnnotation(AnnotationColor.YELLOW.hex, "   ")
        assertEquals(0, highlightOnly.spineIndex)
        assertEquals(2, highlightOnly.blockIndex)
        assertEquals(AnnotationKind.HIGHLIGHT, highlightOnly.kind)
        assertEquals("Alpha secret passage in chapter A for note.", highlightOnly.quote)
        assertEquals("Text/ch01.xhtml", PublicationLocator.fromJson(highlightOnly.locatorJson)!!.spineHref)
    }

    @Test
    fun r612_unplacedAnnotationsExportClearlyInMarkdownAndRoundTripVersionedJson() {
        val foreignLoc = PublicationLocator(
            publicationId = "other-edition",
            contentSha256 = "f".repeat(64),
            spineHref = "Text/ch03.xhtml",
            spineIndex = 2,
            blockIndex = 5,
            startOffset = 0,
            endOffset = 14,
            quote = "Unplaced quote",
            prefixContext = "before ",
            suffixContext = " after",
        )
        val unplaced = BookAnnotation(
            id = 1L, bookId = "book-1", kind = AnnotationKind.NOTE, colorHex = AnnotationColor.BLUE.hex,
            noteText = "Moved across edition", quote = "Unplaced quote",
            spineIndex = -1, blockIndex = -1, startOffset = 0, endOffset = 0,
            locatorJson = foreignLoc.toJson(), createdAtMs = 1_767_225_600_000L, updatedAtMs = 1_767_225_600_000L,
        )
        val placedCh0 = BookAnnotation(
            id = 2L, bookId = "book-1", kind = AnnotationKind.HIGHLIGHT, colorHex = AnnotationColor.YELLOW.hex,
            noteText = "", quote = "Opening line",
            spineIndex = 0, blockIndex = 0, startOffset = 0, endOffset = 12,
            locatorJson = null, createdAtMs = 1_767_225_600_000L, updatedAtMs = 1_767_225_600_000L,
        )

        // Markdown must never emit "Chapter 0 (Block -1)" or match a bogus -1 chapterTitles key.
        val md = AnnotationExporter.toMarkdown(
            bookTitle = "Test Book",
            bookAuthor = "Author",
            annotations = listOf(unplaced, placedCh0),
            chapterTitles = mapOf(-1 to "Broken link", 0 to "Prologue"),
        )
        assertTrue(md.contains("## Unplaced note\n"))
        assertFalse(md.contains("Chapter 0"))
        assertFalse(md.contains("Block -1"))
        assertFalse(md.contains("Broken link"))
        assertTrue(md.contains("## Prologue (Block 0)\n"))

        // Versioned JSON marks unplaced placement, omits bogus TextPositionSelector for unplaced,
        // keeps TextPositionSelector for placed, and round-trips schemaVersion 1 cleanly.
        val json = AnnotationExporter.toVersionedJson("Test Book", "Author", "a".repeat(64), listOf(unplaced, placedCh0))
        assertTrue(json.contains("\"placement\": \"unplaced\""))
        val unplacedSlice = json.substringBefore("\"quote\": \"Opening line\"")
        assertFalse("Unplaced annotation must omit bogus TextPositionSelector", unplacedSlice.contains("TextPositionSelector"))
        assertTrue(unplacedSlice.contains("TextQuoteSelector"))
        val placedSlice = json.substringAfter("\"quote\": \"Opening line\"")
        assertTrue(placedSlice.contains("TextPositionSelector"))

        val imported = AnnotationExporter.fromVersionedJson(json, targetBookId = "book-2")
        assertEquals(1, imported.schemaVersion)
        assertEquals(2, imported.annotations.size)
        val reUnplaced = imported.annotations[0]
        assertEquals(-1, reUnplaced.spineIndex)
        assertEquals(-1, reUnplaced.blockIndex)
        assertEquals(0, reUnplaced.startOffset)
        assertEquals(0, reUnplaced.endOffset)
        assertEquals("Unplaced quote", reUnplaced.quote)
        assertEquals("Moved across edition", reUnplaced.noteText)
        assertEquals("other-edition", PublicationLocator.fromJson(reUnplaced.locatorJson)!!.publicationId)

        val rePlaced = imported.annotations[1]
        assertEquals(0, rePlaced.spineIndex)
        assertEquals(0, rePlaced.blockIndex)
        assertEquals(0, rePlaced.startOffset)
        assertEquals(12, rePlaced.endOffset)
    }
}
