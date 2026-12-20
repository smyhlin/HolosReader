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

    @Test
    fun longParagraphCaptureNeverChopsMidWordAndSupportsExactPhraseSelection() {
        val longParagraph = "Першим приголомшливим спостереженням став холод. " +
            "Крижаний вітер різонув по оголених стегнах та інтимних місцях, немов... немов дуже холодний ніж. " +
            "Перепрошую, я зараз трохи не в тому стані, щоб вигадувати дотепні метафори."
        assertTrue("Test paragraph must exceed legacy 200-char cutoff", longParagraph.length > 200)

        val book = BookRecord(
            id = "book-ux",
            title = "Novel",
            author = "Author",
            fileName = "novel.epub",
            contentSha256 = "sha-ux",
            chapterCount = 1,
        )
        val spine = listOf(SpineItem(0, "s0", "Text/ch01.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, longParagraph))

        // Full paragraph capture preserves complete text without mid-word truncation
        val fullTarget = AnnotationsDialog.captureNoteTarget(book, spine, 0, blocks, blocks[0])
        assertEquals(longParagraph, fullTarget.quote)
        assertEquals(0, fullTarget.locator.startOffset)
        assertEquals(longParagraph.length, fullTarget.locator.endOffset)

        // Default selection at a tap in the 2nd sentence picks only that sentence (respecting ellipsis)
        val tapInSecondSentence = longParagraph.indexOf("вітер")
        val sentRange = AnnotationSelection.defaultSelectionRange(longParagraph, tapInSecondSentence)
        assertEquals(
            "Крижаний вітер різонув по оголених стегнах та інтимних місцях, немов... немов дуже холодний ніж.",
            longParagraph.substring(sentRange.start, sentRange.end),
        )

        // Word selection handles Ukrainian apostrophes cleanly
        val apostropheText = "Там стояли п’ятеро дорослих у білих мантіях."
        val wordRange = AnnotationSelection.wordRangeAt(apostropheText, apostropheText.indexOf("ятеро"))
        assertNotNull(wordRange)
        assertEquals("п’ятеро", apostropheText.substring(wordRange!!.start, wordRange.end))

        // Word selection retains combining stress marks (e.g. U+0301) inside and at the end of a word
        val stressedText = "Це на́голос і рука́."
        val stressedRange = AnnotationSelection.wordRangeAt(stressedText, stressedText.indexOf("рука"))
        assertNotNull(stressedRange)
        assertEquals("рука́", stressedText.substring(stressedRange!!.start, stressedRange.end))
        val innerStressedRange = AnnotationSelection.wordRangeAt(stressedText, stressedText.indexOf("на"))
        assertNotNull(innerStressedRange)
        assertEquals("на́голос", stressedText.substring(innerStressedRange!!.start, innerStressedRange.end))

        // Narrowing CapturedNoteTarget to a custom phrase produces an exact locator
        val phrase = "вигадувати дотепні метафори"
        val pStart = longParagraph.indexOf(phrase)
        val phraseTarget = fullTarget.withRange(pStart, pStart + phrase.length)
        val phraseAnn = phraseTarget.buildAnnotation(AnnotationColor.GREEN.hex, "Класна репліка")
        assertEquals(phrase, phraseAnn.quote)
        assertEquals(pStart, phraseAnn.startOffset)
        assertEquals(pStart + phrase.length, phraseAnn.endOffset)
        assertEquals(AnnotationKind.NOTE, phraseAnn.kind)
        val parsed = PublicationLocator.fromJson(phraseAnn.locatorJson)!!
        assertEquals(phrase, parsed.quote)
        assertTrue(parsed.prefixContext.endsWith("щоб "))
    }

    @Test
    fun tapHitTestingPrefersNarrowestOverlappingSpanAndDetectsDuplicates() {
        val broad = BookAnnotation(
            id = 10L, bookId = "b1", kind = AnnotationKind.HIGHLIGHT, colorHex = AnnotationColor.YELLOW.hex,
            noteText = "", quote = "Крижаний вітер різонув по стегнах", spineIndex = 0, blockIndex = 0,
            startOffset = 0, endOffset = 33,
        )
        val narrow = BookAnnotation(
            id = 11L, bookId = "b1", kind = AnnotationKind.NOTE, colorHex = AnnotationColor.PINK.hex,
            noteText = "Деталь", quote = "вітер різонув", spineIndex = 0, blockIndex = 0,
            startOffset = 9, endOffset = 22,
        )
        val resolved = listOf(
            ResolvedChapterAnnotation(broad, blockIndex = 0, startOffset = 0, endOffset = 33),
            ResolvedChapterAnnotation(narrow, blockIndex = 0, startOffset = 9, endOffset = 22),
        )

        // Tap inside the overlapping narrow span selects the narrowest annotation
        assertEquals(11L, AnnotationSelection.findMatchingSpan(resolved, charOffset = 15)?.annotation?.id)
        // Tap outside the narrow span but inside the broad span selects the broad annotation
        assertEquals(10L, AnnotationSelection.findMatchingSpan(resolved, charOffset = 3)?.annotation?.id)
        // Tap far outside both spans returns null
        assertEquals(null, AnnotationSelection.findMatchingSpan(resolved, charOffset = 45))

        // Exact duplicate range detection
        assertEquals(11L, AnnotationSelection.findDuplicateRangeAnnotation(resolved, 9, 22)?.id)
        assertEquals(null, AnnotationSelection.findDuplicateRangeAnnotation(resolved, 9, 25))
    }

    @Test
    fun annotationStylesEncodeBackwardsCompatiblyInColorSpec() {
        // Plain highlight stays exact legacy hex
        assertEquals("#FDE047", AnnotationStyle.encode(AnnotationColor.YELLOW.hex, AnnotationStyle.HIGHLIGHT))
        assertEquals(AnnotationStyle.HIGHLIGHT, AnnotationStyle.fromColorSpec("#FDE047"))
        assertEquals(AnnotationColor.YELLOW, AnnotationColor.fromHex("#FDE047"))

        // Underline and squiggly preserve color and parse cleanly
        val under = AnnotationStyle.encode(AnnotationColor.BLUE.hex, AnnotationStyle.UNDERLINE)
        assertEquals("#93C5FD|underline", under)
        assertEquals(AnnotationStyle.UNDERLINE, AnnotationStyle.fromColorSpec(under))
        assertEquals(AnnotationColor.BLUE, AnnotationColor.fromHex(under))

        val squig = AnnotationStyle.encode(AnnotationColor.VIOLET.hex, AnnotationStyle.SQUIGGLY)
        assertEquals("#C4B5FD|squiggly", squig)
        assertEquals(AnnotationStyle.SQUIGGLY, AnnotationStyle.fromColorSpec(squig))
        assertEquals(AnnotationColor.VIOLET, AnnotationColor.fromHex(squig))
    }
}
