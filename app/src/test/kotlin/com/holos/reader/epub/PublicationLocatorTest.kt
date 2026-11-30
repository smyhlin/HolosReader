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
}
