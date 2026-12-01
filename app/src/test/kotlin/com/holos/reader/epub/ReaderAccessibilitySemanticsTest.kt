package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted accessibility semantics tests for EPUB headings, publisher alt text,
 * decorative empty-alt images, image viewer focus return, and non-duplicate footnote/note speech (#209, #189).
 */
class ReaderAccessibilitySemanticsTest {

    @Test
    fun headingSemanticsApplyOnlyToHeadingBlocksAndResetOnRecycledRows() {
        val sequence = listOf(
            ReaderBlock(0, BlockType.HEADING_1, "Розділ 1"),
            ReaderBlock(1, BlockType.PARAGRAPH, "Звичайний абзац."),
            ReaderBlock(2, BlockType.HEADING_2, "Підрозділ"),
            ReaderBlock(3, BlockType.HR, ""),
            ReaderBlock(4, BlockType.HEADING_3, "Пункт"),
            ReaderBlock(5, BlockType.FOOTNOTE, "Примітка."),
            ReaderBlock(6, BlockType.CAPTION, "Підпис."),
            ReaderBlock(7, BlockType.BLOCKQUOTE, "Цитата."),
        )

        val headings = sequence.map { ReaderAccessibilitySemantics.textBlockSemantics(it, en = false).isHeading }
        assertEquals(listOf(true, false, true, false, true, false, false, false), headings)

        // HR divider is marked decorative so visual dots are skipped by TalkBack
        assertTrue(ReaderAccessibilitySemantics.textBlockSemantics(sequence[3]).isDecorative)
        assertFalse(ReaderAccessibilitySemantics.textBlockSemantics(sequence[1]).isDecorative)
    }

    @Test
    fun parserDistinguishesPublisherAltDecorativeEmptyAltAndMissingAlt() {
        val html = """
            <html><body>
              <img src="map.png" alt="Карта Києва"/>
              <img src="ornament.png" alt=""/>
              <img src="spacer.png" alt="   "/>
              <img src="frame.png" role="presentation"/>
              <img src="hidden.png" aria-hidden="true" alt="Ігнорувати"/>
              <img src="raw.png"/>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS")
        assertEquals(6, blocks.size)

        // 0: publisher alt text -> informative, included in action contentDescription
        assertFalse(blocks[0].isDecorativeImage)
        assertEquals("Карта Києва", blocks[0].text)
        val sem0Uk = ReaderAccessibilitySemantics.imageSemantics(blocks[0], en = false)
        assertFalse(sem0Uk.isDecorative)
        assertTrue(sem0Uk.clickable)
        assertEquals("Карта Києва. Відкрити ілюстрацію", sem0Uk.contentDescription)
        val sem0En = ReaderAccessibilitySemantics.imageSemantics(blocks[0], en = true)
        assertEquals("Карта Києва. Open illustration", sem0En.contentDescription)
        assertEquals("Карта Києва", ReaderAccessibilitySemantics.imageViewerContentDescription(blocks[0].text, en = true))

        // 1..4: empty alt, whitespace alt, role=presentation, aria-hidden=true -> decorative
        for (idx in 1..4) {
            assertTrue("Expected decorative image at index $idx", blocks[idx].isDecorativeImage)
            val sem = ReaderAccessibilitySemantics.imageSemantics(blocks[idx], en = true)
            assertTrue(sem.isDecorative)
            assertNull(sem.contentDescription)
            assertFalse(sem.clickable)
        }

        // 5: missing alt attribute -> informative fallback label
        assertFalse(blocks[5].isDecorativeImage)
        val sem5En = ReaderAccessibilitySemantics.imageSemantics(blocks[5], en = true)
        assertFalse(sem5En.isDecorative)
        assertTrue(sem5En.clickable)
        assertEquals("Illustration. Open illustration", sem5En.contentDescription)
        assertEquals("Illustration", ReaderAccessibilitySemantics.imageViewerContentDescription(blocks[5].text, en = true))
    }

    @Test
    fun avoidsDuplicateSpeechForIdenticalCaptionAndFootnotes() {
        val img = ReaderBlock(0, BlockType.IMAGE, "Схема двигуна", imageEntryPath = "OEBPS/fig1.png")
        val matchingCaption = ReaderBlock(1, BlockType.CAPTION, "Схема двигуна")
        val differentCaption = ReaderBlock(1, BlockType.CAPTION, "Рисунок 1. Загальний вигляд")

        val deduped = ReaderAccessibilitySemantics.imageSemantics(img, nextBlock = matchingCaption, en = false)
        assertEquals("Відкрити ілюстрацію", deduped.contentDescription)
        assertEquals("Схема двигуна", ReaderAccessibilitySemantics.imageViewerContentDescription(img.text, en = false))

        val distinct = ReaderAccessibilitySemantics.imageSemantics(img, nextBlock = differentCaption, en = false)
        assertEquals("Схема двигуна. Відкрити ілюстрацію", distinct.contentDescription)

        // Footnote rows keep contentDescription = null (no double speech) and expose localized stateDescription
        val fn = ReaderBlock(2, BlockType.FOOTNOTE, "Текст примітки.")
        val fnUk = ReaderAccessibilitySemantics.textBlockSemantics(fn, en = false)
        val fnEn = ReaderAccessibilitySemantics.textBlockSemantics(fn, en = true)
        assertNull(fnUk.contentDescription)
        assertEquals("Примітка", fnUk.stateDescription)
        assertEquals("Footnote", fnEn.stateDescription)

        // Non-footnote recycled rows reset stateDescription to null
        val para = ReaderBlock(3, BlockType.PARAGRAPH, "Абзац.")
        assertNull(ReaderAccessibilitySemantics.textBlockSemantics(para, en = true).stateDescription)

        // Mixed chapter omits inline footnotes from TTS queue; notes-only chapter keeps unique notes without duplicates
        val mixed = listOf(para, fn, ReaderBlock(4, BlockType.FOOTNOTE, "Текст примітки."))
        val mixedSpoken = ReaderAccessibilitySemantics.speakableBlocksWithoutDuplicateNotes(mixed)
        assertEquals(listOf(3), mixedSpoken.map { it.index })

        val notesOnlyWithDup = listOf(
            ReaderBlock(0, BlockType.FOOTNOTE, "Примітка 1."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Примітка 1."),
            ReaderBlock(2, BlockType.FOOTNOTE, "Примітка 2."),
        )
        val notesSpoken = ReaderAccessibilitySemantics.speakableBlocksWithoutDuplicateNotes(notesOnlyWithDup)
        assertEquals(listOf(0, 2), notesSpoken.map { it.index })
    }

    @Test
    fun resolvesVisibleChildIndexForImageViewerFocusReturn() {
        assertEquals(2, ReaderAccessibilitySemantics.resolveVisibleChildIndex(targetAdapterPosition = 7, firstVisiblePosition = 5, childCount = 6))
        assertEquals(0, ReaderAccessibilitySemantics.resolveVisibleChildIndex(targetAdapterPosition = 5, firstVisiblePosition = 5, childCount = 6))
        assertEquals(-1, ReaderAccessibilitySemantics.resolveVisibleChildIndex(targetAdapterPosition = 4, firstVisiblePosition = 5, childCount = 6))
        assertEquals(-1, ReaderAccessibilitySemantics.resolveVisibleChildIndex(targetAdapterPosition = 11, firstVisiblePosition = 5, childCount = 6))
        assertEquals(-1, ReaderAccessibilitySemantics.resolveVisibleChildIndex(targetAdapterPosition = -1, firstVisiblePosition = 0, childCount = 4))
    }

    @Test
    fun extractsGalleryItemsSkippingDecorativeAndBuildsViewerDescriptions() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.HEADING_1, "Chapter 1"),
            ReaderBlock(1, BlockType.IMAGE, "Map of peaks", imageEntryPath = "OEBPS/fig1.png"),
            ReaderBlock(2, BlockType.CAPTION, "Figure 1. Ridge route"),
            ReaderBlock(3, BlockType.IMAGE, "", imageEntryPath = "OEBPS/dec.png", isDecorativeImage = true),
            ReaderBlock(4, BlockType.IMAGE, "Sunrise ridge", imageEntryPath = "OEBPS/fig2.png"),
            ReaderBlock(5, BlockType.CAPTION, "Sunrise ridge"),
            ReaderBlock(6, BlockType.IMAGE, "", imageEntryPath = "OEBPS/fig3.png"),
        )
        val gallery = ReaderAccessibilitySemantics.extractGalleryItems(blocks)
        assertEquals(listOf(1, 4, 6), gallery.map { it.blockPosition })
        assertEquals("Figure 1. Ridge route", gallery[0].captionText)
        assertEquals("", gallery[2].captionText)

        assertEquals(
            "Illustration 1 of 3. Map of peaks. Figure 1. Ridge route",
            ReaderAccessibilitySemantics.imageViewerContentDescription(
                altText = gallery[0].altText,
                en = true,
                captionText = gallery[0].captionText,
                galleryIndex = 0,
                galleryTotal = gallery.size,
            ),
        )
        // Duplicate alt and caption is not spoken twice
        assertEquals(
            "Illustration 2 of 3. Sunrise ridge",
            ReaderAccessibilitySemantics.imageViewerContentDescription(
                altText = gallery[1].altText,
                en = true,
                captionText = gallery[1].captionText,
                galleryIndex = 1,
                galleryTotal = gallery.size,
            ),
        )
        assertEquals(
            "Ілюстрація 3 із 3. Ілюстрація",
            ReaderAccessibilitySemantics.imageViewerContentDescription(
                altText = gallery[2].altText,
                en = false,
                captionText = gallery[2].captionText,
                galleryIndex = 2,
                galleryTotal = gallery.size,
            ),
        )
    }
}
