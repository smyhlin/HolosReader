package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicationLocatorTest {

    private val spine = listOf(
        SpineItem(0, "c0", "Text/ch1.xhtml", "application/xhtml+xml"),
        SpineItem(1, "c1", "Text/shared.xhtml", "application/xhtml+xml"),
        SpineItem(2, "c2", "Text/shared.xhtml", "application/xhtml+xml"),
    )

    @Test
    fun roundTripsJsonAndDistinguishesRepeatedSpineHref() {
        val blocks = listOf(
            ReaderBlock(0, BlockType.HEADING_1, "Розділ 2", anchorId = "sec-2"),
            ReaderBlock(1, BlockType.PARAGRAPH, "Сонце зійшло над Києвом."),
        )
        val loc = PublicationLocatorResolver.capture(
            publicationId = "book-1",
            contentSha256 = "abc123",
            spine = spine,
            spineIndex = 2,
            blocks = blocks,
            blockIndex = 1,
            startOffset = 6,
            endOffset = 12,
        )
        assertEquals(2, loc.spineIndex)
        assertEquals("Text/shared.xhtml", loc.spineHref)
        assertEquals(1, loc.hrefOccurrence)
        assertEquals("зійшло", loc.quote)
        assertEquals(OffsetUnit.UTF16_CODE_UNIT, loc.offsetUnit)

        val decoded = PublicationLocator.fromJson(loc.toJson())
        assertEquals(loc, decoded)

        val res = PublicationLocatorResolver.resolve(decoded!!, "book-1", "abc123", spine) { idx ->
            if (idx == 2) blocks else emptyList()
        }
        assertEquals(LocatorResolution.Exact(2, 1, 6, 12), res)
    }

    @Test
    fun clampsSurrogatePairsAndCombiningMarksSafely() {
        val text = "А \uD83D\uDE00 ка\u0301ва"
        assertEquals(2, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, 3, expandForward = false))
        assertEquals(4, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, 3, expandForward = true))
        assertEquals(6, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, 7, expandForward = false))
        assertEquals(8, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, 7, expandForward = true))
    }

    @Test
    fun relocatesByContextWhenRepeatedPhraseMovesAndMarksAmbiguousOtherwise() {
        val original = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац: ключ лежить тут біля дверей."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Другий абзац: ключ лежить тут на столі."),
        )
        val loc = PublicationLocatorResolver.capture("book-1", "sha-1", spine, 0, original, 1, 14, 29)
        assertEquals("ключ лежить тут", loc.quote)

        val shifted = listOf(
            ReaderBlock(0, BlockType.HEADING_1, "Вступ"),
            ReaderBlock(1, BlockType.PARAGRAPH, "Перший абзац: ключ лежить тут біля дверей."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Другий абзац: ключ лежить тут на столі."),
        )
        val relocated = PublicationLocatorResolver.resolve(loc, "book-1", "sha-1", spine) { shifted }
        assertTrue(relocated is LocatorResolution.Relocated)
        val rel = relocated as LocatorResolution.Relocated
        assertEquals(2, rel.blockIndex)
        assertEquals("context_disambiguated", rel.reason)

        val identical = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Другий абзац: ключ лежить тут на столі."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Інший текст."),
            ReaderBlock(2, BlockType.PARAGRAPH, "Другий абзац: ключ лежить тут на столі."),
        )
        val amb = PublicationLocatorResolver.resolve(
            loc.copy(blockIndex = 99), "book-1", "sha-1", spine,
        ) { identical }
        assertTrue(amb is LocatorResolution.Ambiguous)
        assertEquals(2, (amb as LocatorResolution.Ambiguous).candidates.size)
    }

    @Test
    fun rejectsDifferentPublicationAndMissingFragmentFallsBackCleanly() {
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Унікальна фраза для пошуку."))
        val loc = PublicationLocatorResolver.capture("book-1", "sha-1", spine, 0, blocks, 0, 0, 15)
            .copy(anchorId = "missing-frag", blockIndex = 5)

        val mismatch = PublicationLocatorResolver.resolve(loc, "book-2", "sha-2", spine) { blocks }
        assertEquals(LocatorResolution.Unresolved("publication_mismatch"), mismatch)

        val relocated = PublicationLocatorResolver.resolve(loc, "book-1", "sha-1", spine) { blocks }
        assertEquals(LocatorResolution.Relocated(0, 0, 0, 15, "unique_quote_match"), relocated)
    }

    @Test
    fun `resolve respects hrefOccurrence when spine shift places another occurrence at original spineIndex`() {
        val spineV1 = listOf(
            SpineItem(0, "s0", "ch1.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "interlude.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s2", "interlude.xhtml", "application/xhtml+xml"),
        )
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Синтетичний абзац інтерлюдії."))
        val loc = PublicationLocatorResolver.capture(
            publicationId = "pub-dup",
            contentSha256 = "sha-v1",
            spine = spineV1,
            spineIndex = 2,
            blocks = blocks,
            blockIndex = 0,
            startOffset = 0,
            endOffset = 11,
        )
        assertEquals(1, loc.hrefOccurrence)

        // Revision v2 inserts a prologue at index 0, shifting occurrence 0 to index 2 and occurrence 1 to index 3.
        val spineV2 = listOf(
            SpineItem(0, "s_pre", "prologue.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s0", "ch1.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s1", "interlude.xhtml", "application/xhtml+xml"),
            SpineItem(3, "s2", "interlude.xhtml", "application/xhtml+xml"),
        )
        val res = PublicationLocatorResolver.resolve(
            locator = loc,
            currentPublicationId = "pub-dup",
            currentContentSha256 = "sha-v2",
            spine = spineV2,
            chapterBlocksProvider = { blocks },
        )
        val relocated = res as? LocatorResolution.Relocated
            ?: error("Expected Relocated to occurrence 1 at spineIndex 3, got $res")
        assertEquals(3, relocated.spineIndex)
        assertEquals("spine_shifted", relocated.reason)
    }

    @Test
    fun `legacy json without occ preserves exact spineIndex when href still matches`() {
        val spine = listOf(
            SpineItem(0, "s0", "ch1.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "interlude.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s2", "interlude.xhtml", "application/xhtml+xml"),
        )
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Синтетичний абзац інтерлюдії."))
        val legacyJson = """{"v":1,"pub":"pub-dup","si":2,"href":"interlude.xhtml","bi":0,"unit":"utf16_code_unit","s":0,"e":11,"q":"Синтетичний"}"""
        val loc = requireNotNull(PublicationLocator.fromJson(legacyJson))
        assertEquals(false, loc.hasExplicitOccurrence)
        val res = PublicationLocatorResolver.resolve(
            locator = loc,
            currentPublicationId = "pub-dup",
            currentContentSha256 = null,
            spine = spine,
            chapterBlocksProvider = { blocks },
        )
        val exact = res as? LocatorResolution.Exact ?: error("Expected Exact at spineIndex 2, got $res")
        assertEquals(2, exact.spineIndex)
    }

    @Test
    fun `navigation planner preserves position for unplaced missing occurrence and tied ambiguous items`() {
        val spineA = listOf(
            SpineItem(0, "s0", "intro.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "shared.xhtml", "application/xhtml+xml"),
            SpineItem(2, "s2", "shared.xhtml", "application/xhtml+xml"),
        )
        val sharedText = "Repeated interlude body with occurrence-sensitive sync anchor."
        val blocksShared = listOf(ReaderBlock(0, BlockType.PARAGRAPH, sharedText))
        val locOcc1 = PublicationLocatorResolver.capture(
            publicationId = "book-a",
            contentSha256 = "sha-a",
            spine = spineA,
            spineIndex = 2,
            blocks = blocksShared,
            blockIndex = 0,
            startOffset = 0,
            endOffset = 18,
        )
        assertEquals(1, locOcc1.hrefOccurrence)

        // Edition B lacks second occurrence of shared.xhtml and has unrelated intro in chapter 0.
        val spineB = listOf(
            SpineItem(0, "s0", "intro.xhtml", "application/xhtml+xml"),
            SpineItem(1, "s1", "shared.xhtml", "application/xhtml+xml"),
        )
        val introBlocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Unrelated opening chapter."))
        val missingPlan = LocatorNavigationPlanner.plan(
            locatorJson = locOcc1.toJson(),
            fallbackSpine = -1,
            fallbackBlock = -1,
            fallbackQuote = locOcc1.quote,
            bookId = "book-b",
            contentSha256 = "sha-b",
            spine = spineB,
        ) { idx -> if (idx == 0) introBlocks else blocksShared }
        assertTrue(missingPlan is LocatorNavigationPlan.Unplaced)

        // Tied ambiguous candidates on unplaced item -> must NOT jump to first candidate.
        val ambiguousBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "First copy of repeated passage."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Second copy of repeated passage."),
        )
        val ambLoc = PublicationLocator(
            publicationId = "book-a",
            contentSha256 = "sha-a",
            spineIndex = 0,
            spineHref = "ch0.xhtml",
            hrefOccurrence = 0,
            blockIndex = 0,
            startOffset = 0,
            endOffset = 16,
            quote = "repeated passage",
        )
        val ambPlan = LocatorNavigationPlanner.plan(
            locatorJson = ambLoc.toJson(),
            fallbackSpine = -1,
            fallbackBlock = -1,
            fallbackQuote = ambLoc.quote,
            bookId = "book-b",
            contentSha256 = "sha-b",
            spine = listOf(SpineItem(0, "s0", "ch0.xhtml", "application/xhtml+xml")),
        ) { ambiguousBlocks }
        assertEquals(LocatorNavigationPlan.Unplaced("ambiguous_2", ambiguous = true), ambPlan)

        // Unique relocation on re-check succeeds.
        val uniqueReloc = LocatorNavigationPlanner.plan(
            locatorJson = locOcc1.toJson(),
            fallbackSpine = -1,
            fallbackBlock = -1,
            fallbackQuote = locOcc1.quote,
            bookId = "book-b2",
            contentSha256 = "sha-b2",
            spine = listOf(
                SpineItem(0, "s0", "intro.xhtml", "application/xhtml+xml"),
                SpineItem(1, "s1", "shared.xhtml", "application/xhtml+xml"),
                SpineItem(2, "s2", "shared.xhtml", "application/xhtml+xml"),
            ),
        ) { idx -> if (idx == 0) introBlocks else listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Lead"), ReaderBlock(1, BlockType.PARAGRAPH, sharedText)) }
        assertEquals(
            LocatorNavigationPlan.Navigate(2, 1, 0 until 18, locOcc1.quote, relocated = true),
            uniqueReloc,
        )

        // Exact same-edition second occurrence still navigates to spine 2.
        val exactPlan = LocatorNavigationPlanner.plan(
            locatorJson = locOcc1.toJson(),
            fallbackSpine = 2,
            fallbackBlock = 0,
            fallbackQuote = locOcc1.quote,
            bookId = "book-a",
            contentSha256 = "sha-a",
            spine = spineA,
        ) { idx -> if (idx == 0) introBlocks else blocksShared }
        assertEquals(
            LocatorNavigationPlan.Navigate(2, 0, 0 until 18, locOcc1.quote, relocated = false),
            exactPlan,
        )

        // Legacy bookmark without locatorJson opens using trusted local fallback coordinates.
        val legacyPlan = LocatorNavigationPlanner.plan(
            locatorJson = null,
            fallbackSpine = 1,
            fallbackBlock = 0,
            fallbackQuote = "Legacy bookmark",
            bookId = "book-a",
            contentSha256 = "sha-a",
            spine = spineA,
        ) { blocksShared }
        assertEquals(
            LocatorNavigationPlan.Navigate(1, 0, null, "Legacy bookmark", relocated = false),
            legacyPlan,
        )

        // Unplaced item without locatorJson stays unplaced rather than clamping (-1, -1) to (0, 0).
        val unplacedNoLoc = LocatorNavigationPlanner.plan(
            locatorJson = null,
            fallbackSpine = -1,
            fallbackBlock = -1,
            fallbackQuote = "Unplaced",
            bookId = "book-b",
            contentSha256 = "sha-b",
            spine = spineB,
        ) { blocksShared }
        assertEquals(LocatorNavigationPlan.Unplaced("missing_locator"), unplacedNoLoc)
    }

    @Test
    fun r752_omitsOccWhenAbsentAndPreservesExplicitValues() {
        val legacyJson = """{"v":1,"pub":"old-book","si":2,"href":"interlude.xhtml","bi":0,"unit":"utf16_code_unit","s":0,"e":4,"q":"Test"}"""
        val parsedLegacy = PublicationLocator.fromJson(legacyJson)!!
        org.junit.Assert.assertFalse("legacy locator without occ must have hasExplicitOccurrence=false", parsedLegacy.hasExplicitOccurrence)
        val remapped = parsedLegacy.copy(publicationId = "new-book").toJson()
        org.junit.Assert.assertFalse("remapped legacy locator must not synthesize occ", remapped.contains("\"occ\""))

        val explicitZero = PublicationLocator.fromJson("""{"v":1,"pub":"old-book","si":1,"href":"interlude.xhtml","occ":0,"bi":0,"unit":"utf16_code_unit","s":0,"e":4,"q":"Test"}""")!!
        assertTrue(explicitZero.hasExplicitOccurrence)
        assertTrue(explicitZero.copy(publicationId = "new-book").toJson().contains("\"occ\":0"))
    }

    @Test
    fun r681_usesContextToDisambiguateRepeatedQuoteInsideSameAnchoredBlock() {
        val quote = "A".repeat(200)
        val blockText = quote + " First verse. " + quote + " Unique ending."
        val s = listOf(SpineItem(0, "s0", "ch1.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, blockText, anchorId = "p1"))
        val loc = PublicationLocator(
            publicationId = "pub-1",
            spineIndex = 0,
            spineHref = "ch1.xhtml",
            blockIndex = 99,
            startOffset = 0,
            endOffset = 200,
            quote = quote,
            prefixContext = "First verse. ",
            suffixContext = " Unique ending.",
            anchorId = "p1",
        )
        val res = PublicationLocatorResolver.resolve(loc, "pub-1", "content-new", s) { blocks }
        assertTrue(res is LocatorResolution.Relocated)
        val rel = res as LocatorResolution.Relocated
        assertEquals(214, rel.startOffset)
        assertEquals(414, rel.endOffset)

        val tiedBlocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Once more. Once more.", anchorId = "p1"))
        val tiedLoc = loc.copy(quote = "Once more.", prefixContext = "", suffixContext = "")
        val tiedRes = PublicationLocatorResolver.resolve(tiedLoc, "pub-1", "content-new", s) { tiedBlocks }
        assertTrue(tiedRes is LocatorResolution.Ambiguous)
    }

    @Test
    fun r772_safePrefixDoesNotSplitSurrogatePairsOrCombiningMarks() {
        val emoji = "\uD83D\uDE00"
        val at80 = "a".repeat(79) + emoji + "tail"
        val prev80 = PublicationLocatorResolver.safePrefix(at80, 80, expandForward = true)
        assertEquals("a".repeat(79) + emoji, prev80)
        val hard120 = "b".repeat(119) + emoji + "tail"
        assertEquals("b".repeat(119), PublicationLocatorResolver.safePrefix(hard120, 120, expandForward = false))
        val accent256 = "c".repeat(255) + "і\u0301tail"
        val res256 = PublicationLocatorResolver.safePrefix(accent256, 256, expandForward = false)
        org.junit.Assert.assertFalse(res256.endsWith("і"))
        assertTrue(res256.length <= 256)
    }
}
