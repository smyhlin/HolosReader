package com.holos.reader

import com.holos.reader.epub.BookSearchIndex
import com.holos.reader.epub.BookSearchNormalizer
import com.holos.reader.glossary.SafeXRayEngine
import com.holos.reader.glossary.XRayBlockText
import com.holos.reader.glossary.XRayCutoff
import com.holos.reader.glossary.XRayScope
import com.holos.reader.glossary.XRayTextScanner
import com.holos.reader.tts.NarrationExporter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneJXRaySearchM4bTest {

    @Test
    fun r385_canonicalUkrainianEquivalenceAndDottedIOffsetMapping() {
        assertTrue(BookSearchIndex.INDEX_REVISION >= 5)

        // Composed ї/й vs decomposed і+\u0308 / и+\u0306 in BOTH directions
        val composed = "Київ і гай"
        val decomposed = "Киі\u0308в і гаи\u0306"
        assertEquals(
            BookSearchNormalizer.normalizeTextOnly(composed),
            BookSearchNormalizer.normalizeTextOnly(decomposed),
        )
        assertEquals(1, BookSearchNormalizer.findAllMatches(composed, "киі\u0308в").size)
        assertEquals(1, BookSearchNormalizer.findAllMatches(decomposed, "київ").size)
        assertEquals(1, BookSearchNormalizer.findAllMatches(composed, "гаи\u0306").size)
        assertEquals(1, BookSearchNormalizer.findAllMatches(decomposed, "гай").size)

        // Keep ї/і and й/и strictly distinct!
        assertTrue(BookSearchNormalizer.findAllMatches("Київ", "киів").isEmpty())
        assertTrue(BookSearchNormalizer.findAllMatches("гай", "гаи").isEmpty())

        // Dotted-I case expansion: query "ab" in "İİİİİİab" MUST map to raw UTF-16 [6, 8)!
        val dotted = "İİİİİİab"
        val hits = BookSearchNormalizer.findAllMatches(dotted, "ab")
        assertEquals(1, hits.size)
        assertEquals(6 until 8, hits[0])
    }

    @Test
    fun r371_lowercaseXRayPhraseSurvivesWhenCapitalizedMatchBecomesEligible() {
        val b0 = XRayBlockText(0, 0, "На світанку ранкова варта змінила пости.")
        val b1 = XRayBlockText(0, 1, "Ранкова Варта вирушила до брами.")
        val mentions = XRayTextScanner.scanBlock(b0, "b", "ed", "ch0.xhtml") +
            XRayTextScanner.scanBlock(b1, "b", "ed", "ch0.xhtml")
        val texts = mapOf((0 to 0) to b0.text, (0 to 1) to b1.text)

        val res = SafeXRayEngine.project(
            entries = emptyList(),
            factsByEntryId = emptyMap(),
            aliasEvidenceByEntryId = emptyMap(),
            metadataEvidenceByEntryId = emptyMap(),
            mentions = mentions,
            cutoff = XRayCutoff.exactSelection(0, 1, b1.text.length),
            scope = XRayScope.BOOK_SO_FAR,
            query = "ранкова варта",
            isUkrainian = true,
            blockTextsByKey = texts,
        )
        assertEquals(1, res.cards.size)
        assertEquals("Both lowercase (block 0) and capitalized (block 1) hits must remain visible (#371)", 2, res.cards[0].mentionCount)
        assertEquals(0, res.cards[0].occurrences[0].location.blockIndex)
        assertEquals(1, res.cards[0].occurrences[1].location.blockIndex)
    }

    @Test
    fun r384_xrayFindsPhrasesContainingOneLetterWords() {
        assertTrue(XRayTextScanner.INDEX_VERSION >= 2)
        val bUk = XRayBlockText(0, 0, "Біля брами стояв чоловік у плащі з ліхтарем.")
        val bEn = XRayBlockText(0, 1, "She carried a red lantern down the stairs.")
        val mentions = XRayTextScanner.scanBlock(bUk, "b", "ed", "ch0.xhtml") +
            XRayTextScanner.scanBlock(bEn, "b", "ed", "ch0.xhtml")
        val texts = mapOf((0 to 0) to bUk.text, (0 to 1) to bEn.text)
        val cutoff = XRayCutoff.exactSelection(0, 1, bEn.text.length)

        val ukRes = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, cutoff, XRayScope.BOOK_SO_FAR, "у плащі", isUkrainian = true, blockTextsByKey = texts,
        )
        assertEquals("Expected hit for 'у плащі' (#384)", 1, ukRes.cards.size)

        val enRes = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, cutoff, XRayScope.BOOK_SO_FAR, "a red lantern", isUkrainian = false, blockTextsByKey = texts,
        )
        assertEquals("Expected hit for 'a red lantern' (#384)", 1, enRes.cards.size)
    }

    @Test
    fun r399_xrayChapterTabFiltersTypedSearchToCurrentChapter() {
        val ch0 = XRayBlockText(0, 0, "На столі лежав старий бурштин.")
        val ch1 = XRayBlockText(1, 0, "Другий розділ без згадки каменю.")
        val mentions = XRayTextScanner.scanBlock(ch0, "b", "ed", "ch0.xhtml") +
            XRayTextScanner.scanBlock(ch1, "b", "ed", "ch1.xhtml")
        val texts = mapOf((0 to 0) to ch0.text, (1 to 0) to ch1.text)
        val cutoff = XRayCutoff.exactSelection(1, 0, ch1.text.length)

        val chapterRes = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, cutoff, XRayScope.IN_THIS_CHAPTER, "бурштин", isUkrainian = true, blockTextsByKey = texts,
        )
        assertTrue("Chapter tab must be empty for earlier-only hit (#399)", chapterRes.cards.isEmpty())

        val bookRes = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, cutoff, XRayScope.BOOK_SO_FAR, "бурштин", isUkrainian = true, blockTextsByKey = texts,
        )
        assertEquals("Book so far tab must return earlier hit (#399)", 1, bookRes.cards.size)
    }

    @Test
    fun r397_m4bExportRejects256ChaptersAtPreflightInsteadOfSilentlyTruncating() {
        val tmpDir = Files.createTempDirectory("r397_m4b").toFile()
        try {
            val specs = (0 until 256).map { i ->
                NarrationExporter.ExportChapterSpec(i, "Chapter ${i + 1}", File(tmpDir, "ch$i.wav"))
            }
            val req = NarrationExporter.ExportRequest(
                bookId = "b256",
                bookTitle = "256 Chapter Book",
                scope = NarrationExporter.ExportScope.entries.first(),
                chapters = specs,
                profile = NarrationExporter.ExportProfile("local", "holos", 1.0f, emptyMap()),
            )
            val dest = object : NarrationExporter.ExportDestination {
                override fun openOutputStream() = ByteArrayOutputStream()
                override fun cleanupIncomplete() = true
            }
            val result = NarrationExporter.export(req, dest, tmpDir)
            assertTrue("256-chapter M4B export must fail cleanly at preflight (#397)", result is NarrationExporter.ExportResult.Failed)
            assertEquals(NarrationExporter.ExportProblem.TOO_MANY_CHAPTERS, (result as NarrationExporter.ExportResult.Failed).problem)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
