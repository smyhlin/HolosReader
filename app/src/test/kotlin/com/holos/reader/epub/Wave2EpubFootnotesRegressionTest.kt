package com.holos.reader.epub

import com.holos.reader.tts.MediaOverlayResumeState
import com.holos.reader.tts.MediaOverlayStartTargetResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2EpubFootnotesRegressionTest {

    // R812: Explicitly started skippable footnote stays on the same timeline for duration, position, and seek
    @Test
    fun r812_explicitFootnoteTimelineAndSeekStayInNote() {
        val clips = listOf(
            MediaOverlayClip(0, "p0", "ch.xhtml#p0", "OEBPS/ch.xhtml", "p0", "a.mp3", "OEBPS/a.mp3", 1_000L, 11_000L, isSkippable = false),
            MediaOverlayClip(1, "p1", "ch.xhtml#p1", "OEBPS/ch.xhtml", "p1", "a.mp3", "OEBPS/a.mp3", 11_000L, 21_000L, isSkippable = true),
            MediaOverlayClip(2, "p2", "ch.xhtml#p2", "OEBPS/ch.xhtml", "p2", "a.mp3", "OEBPS/a.mp3", 21_000L, 31_000L, isSkippable = false),
            MediaOverlayClip(3, "p3", "ch.xhtml#p3", "OEBPS/ch.xhtml", "p3", "a.mp3", "OEBPS/a.mp3", 31_000L, 41_000L, isSkippable = true),
        )
        val doc = MediaOverlayDocument("OEBPS/ch.smil", 0, "OEBPS/ch.xhtml", clips, 40_000L)

        // Ordinary playback skips both p1 and p3 -> 20s duration
        assertEquals(20_000L, EpubMediaOverlayParser.computePlayableDurationMs(doc, skipNotes = true))
        // Disabling skipping yields 40s
        assertEquals(40_000L, EpubMediaOverlayParser.computePlayableDurationMs(doc, skipNotes = false))

        // Explicit start on p1 includes clip 1 while still skipping clip 3 -> 30s duration
        val included = setOf(1)
        assertEquals(30_000L, EpubMediaOverlayParser.computePlayableDurationMs(doc, skipNotes = true, includedSkippableClipIndices = included))

        // Paused 5s into p1 (16s in recording) -> 15s chapter position
        val posInNote = EpubMediaOverlayParser.computeChapterPositionMs(
            clips = clips,
            clipIndex = 1,
            audioPositionMs = 16_000L,
            skipNotes = true,
            includedSkippableClipIndices = included,
        )
        assertEquals(15_000L, posInNote)

        // Seek to 15s (unchanged) -> p1 at 16s
        val (seekSameClip, seekSameOffset) = EpubMediaOverlayParser.findClipAtChapterPositionMs(
            clips = clips,
            chapterPositionMs = 15_000L,
            skipNotes = true,
            includedSkippableClipIndices = included,
        )!!
        assertEquals(1, seekSameClip.index)
        assertEquals(16_000L, seekSameClip.clipBeginMs + seekSameOffset)

        // Seek to 14s (rewind 1s) -> p1 at 15s
        val (seekRewindClip, seekRewindOffset) = EpubMediaOverlayParser.findClipAtChapterPositionMs(
            clips = clips,
            chapterPositionMs = 14_000L,
            skipNotes = true,
            includedSkippableClipIndices = included,
        )!!
        assertEquals(1, seekRewindClip.index)
        assertEquals(15_000L, seekRewindClip.clipBeginMs + seekRewindOffset)

        // Natural transition to p2 at 21s -> 20s chapter position (strictly monotonic!)
        val posAtP2 = EpubMediaOverlayParser.computeChapterPositionMs(
            clips = clips,
            clipIndex = 2,
            audioPositionMs = 21_000L,
            skipNotes = true,
            includedSkippableClipIndices = included,
        )
        assertEquals(20_000L, posAtP2)
        assertTrue(posAtP2 > posInNote)
    }

    // R850: Ordinary links in footnotes are not forced to backlinks; labeled backlinks honor selected target
    @Test
    fun r850_footnoteLinksAndMultipleBacklinksRespectTarget() {
        val html = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body>
                <p id="a">Start <a epub:type="noteref" href="#note">A</a>.</p>
                <p id="b">Again <a epub:type="noteref" href="#note">C</a>.</p>
                <p id="gloss">Definition.</p>
                <aside id="note" epub:type="footnote"><p>Note text.
                  <a href="#gloss">Definition</a> or
                  <a epub:type="backlink" href="#a">Return A</a> or
                  <a epub:type="backlink" href="#b">Return B</a>.</p></aside>
              </body>
            </html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        val noteBlock = parsed.blocks[3]
        assertEquals(3, noteBlock.links.size)

        val defLink = noteBlock.links[0]
        val retA = noteBlock.links[1]
        val retB = noteBlock.links[2]

        // Definition is an ordinary link, NOT a backlink
        assertFalse(defLink.isBacklink)
        assertTrue(retA.isBacklink)
        assertTrue(retB.isBacklink)

        val spine = listOf(SpineItem(0, "c0", "OEBPS/ch.xhtml", "application/xhtml+xml"))
        val undoOrigin = 0 to 0 // jumped from paragraph A (block 0)

        // Return B resolves to block 1 != undo block 0 -> must NOT undo to block 0
        val resB = EpubNavigationHelper.resolveInternalLinkTarget(retB.href, 0, "OEBPS/ch.xhtml", spine)!!
        val targetB = EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, resB)
        assertEquals(1, targetB)
        assertFalse(
            EpubNavigationHelper.shouldUseHistoryUndoForBacklink(resB, undoOrigin, targetB, blockBacklinkCount = 2)
        )

        // Return A resolves to block 0 == undo block 0 -> history undo is valid
        val resA = EpubNavigationHelper.resolveInternalLinkTarget(retA.href, 0, "OEBPS/ch.xhtml", spine)!!
        val targetA = EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, resA)
        assertEquals(0, targetA)
        assertTrue(
            EpubNavigationHelper.shouldUseHistoryUndoForBacklink(resA, undoOrigin, targetA, blockBacklinkCount = 2)
        )

        // Single generic cross-chapter backlink (e.g. shared FB2 note) still returns to actual caller
        val crossSpine = listOf(
            SpineItem(0, "c0", "OEBPS/ch0.xhtml", "application/xhtml+xml"),
            SpineItem(1, "notes", "OEBPS/ch_notes.xhtml", "application/xhtml+xml"),
        )
        val fb2Back = EpubNavigationHelper.resolveInternalLinkTarget("ch0.xhtml#noteref-1", 1, "OEBPS/ch_notes.xhtml", crossSpine)!!
        assertTrue(
            EpubNavigationHelper.shouldUseHistoryUndoForBacklink(fb2Back, undoTarget = 0 to 12, sameChapterTargetBlock = null, blockBacklinkCount = 1)
        )
    }

    // R851: Percent-encoded fragments (including Cyrillic & %25) resolve in same-chapter lookups and EPUB 2 note detection
    @Test
    fun r851_decodedFragmentsResolveSameChapterAndEpub2Notes() {
        val html = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body>
                <p>See <a epub:type="noteref" href="#%D0%BD%D0%BE%D1%82%D0%B0">U</a> and <a href="#%6Eote">E2</a> and <a href="#pct%251">Pct</a>.</p>
                <aside id="нота" epub:type="footnote"><p>Unicode.</p></aside>
                <aside id="note" epub:type="footnote"><p>Ascii.</p></aside>
                <p id="pct%1">Percent literal.</p>
              </body>
            </html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        val p0 = parsed.blocks[0]
        assertEquals(3, p0.links.size)
        assertTrue("EPUB 3 encoded Cyrillic noteref", p0.links[0].isNoteRef)
        assertTrue("EPUB 2 encoded ASCII note link promoted to isNoteRef", p0.links[1].isNoteRef)
        assertFalse("Plain link to non-footnote stays ordinary", p0.links[2].isNoteRef)

        val spine = listOf(SpineItem(0, "c0", "OEBPS/ch.xhtml", "application/xhtml+xml"))
        val rU = EpubNavigationHelper.resolveInternalLinkTarget(p0.links[0].href, 0, "OEBPS/ch.xhtml", spine)!!
        assertEquals("нота", rU.fragment)
        assertEquals(1, EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rU))

        val rE2 = EpubNavigationHelper.resolveInternalLinkTarget(p0.links[1].href, 0, "OEBPS/ch.xhtml", spine)!!
        assertEquals("note", rE2.fragment)
        assertEquals(2, EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rE2))

        // %25 decoded once -> literal %
        val rPct = EpubNavigationHelper.resolveInternalLinkTarget(p0.links[2].href, 0, "OEBPS/ch.xhtml", spine)!!
        assertEquals("pct%1", rPct.fragment)
        assertEquals(3, EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rPct))
    }

    // R852: Closely spaced & contiguous citations each select their own target
    @Test
    fun r852_closelySpacedAndContiguousCitationsSelectOwnTarget() {
        val spacedLinks = listOf(
            InlineLink(11, 12, "#a", isNoteRef = true),
            InlineLink(13, 14, "#b", isNoteRef = true),
        )
        assertEquals("#a", EpubNavigationHelper.findTappedLinkForOffset(spacedLinks, 11)?.href)
        assertEquals("#a", EpubNavigationHelper.findTappedLinkForOffset(spacedLinks, 12)?.href)
        assertEquals("#b", EpubNavigationHelper.findTappedLinkForOffset(spacedLinks, 13)?.href)
        assertEquals("#b", EpubNavigationHelper.findTappedLinkForOffset(spacedLinks, 14)?.href)
        // Far away tap returns null
        assertNull(EpubNavigationHelper.findTappedLinkForOffset(spacedLinks, 2))

        val contiguousLinks = listOf(
            InlineLink(11, 12, "#a"),
            InlineLink(12, 13, "#b"),
        )
        assertEquals("#a", EpubNavigationHelper.findTappedLinkForOffset(contiguousLinks, 11)?.href)
        assertEquals("#b", EpubNavigationHelper.findTappedLinkForOffset(contiguousLinks, 12)?.href)
        assertEquals("#b", EpubNavigationHelper.findTappedLinkForOffset(contiguousLinks, 13)?.href)
    }

    // R853: Multi-link paragraphs produce distinct TalkBack labels even for repeated markers
    @Test
    fun r853_multiLinkAccessibilityLabelsAreDistinct() {
        val block = ReaderBlock(
            index = 0,
            type = BlockType.PARAGRAPH,
            text = "See * and * and Glossary.",
            links = listOf(
                InlineLink(4, 5, "#n1", isNoteRef = true),
                InlineLink(10, 11, "#n2", isNoteRef = true),
                InlineLink(16, 24, "#gloss", isNoteRef = false),
            ),
        )
        val labels = EpubNavigationHelper.buildLinkAccessibilityLabels(block, en = true)
        assertEquals(3, labels.size)
        assertEquals(3, labels.toSet().size)
        assertEquals("Open note: * (1)", labels[0])
        assertEquals("Open note: * (2)", labels[1])
        assertEquals("Follow link: Glossary", labels[2])
    }

    // R854: Same-chapter explicit path without fragment opens block 0; missing named fragment returns null
    @Test
    fun r854_sameChapterLinkWithoutFragmentOpensBlockZero() {
        val html = """
            <html><body>
              <h1 id="start">Chapter</h1>
              <p>Go <a href="chapter.xhtml">Top</a> or <a href="./chapter.xhtml">DotTop</a> or <a href="chapter.xhtml#start">Heading</a> or <a href="chapter.xhtml#missing">Broken</a>.</p>
            </body></html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        val spine = listOf(
            SpineItem(0, "c0", "OPS/chapter.xhtml", "application/xhtml+xml"),
            SpineItem(1, "c1", "OPS/other.xhtml", "application/xhtml+xml"),
        )

        val rTop = EpubNavigationHelper.resolveInternalLinkTarget("chapter.xhtml", 0, "OPS/chapter.xhtml", spine)!!
        assertTrue(rTop.isSameChapter)
        assertNull(rTop.fragment)
        assertTrue(rTop.hasExplicitPath)
        assertEquals(0, EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rTop))

        val rDotTop = EpubNavigationHelper.resolveInternalLinkTarget("./chapter.xhtml", 0, "OPS/chapter.xhtml", spine)!!
        assertEquals(0, EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rDotTop))

        val rHeading = EpubNavigationHelper.resolveInternalLinkTarget("chapter.xhtml#start", 0, "OPS/chapter.xhtml", spine)!!
        assertEquals(0, EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rHeading))

        val rBroken = EpubNavigationHelper.resolveInternalLinkTarget("chapter.xhtml#missing", 0, "OPS/chapter.xhtml", spine)!!
        assertNull(EpubNavigationHelper.resolveSameChapterTargetBlock(parsed, rBroken))
    }

    // R855: Idle Play honors current recorded block when saved SMIL clip has a missing text anchor
    @Test
    fun r855_idlePlayHonorsCurrentBlockWhenSavedClipHasMissingAnchor() {
        val html = """
            <html><body>
              <p id="opening">Opening.</p>
              <p id="middle">Middle.</p>
              <p id="later">Later.</p>
              <p id="tail">Tail.</p>
            </body></html>
        """.trimIndent()
        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        val clips = listOf(
            MediaOverlayClip(0, "c0", "ch.xhtml#opening", "OEBPS/ch.xhtml", "opening", "ch.mp3", "OEBPS/ch.mp3", 0L, 10_000L, isSkippable = false),
            MediaOverlayClip(1, "c1", "ch.xhtml#missing", "OEBPS/ch.xhtml", "missing", "ch.mp3", "OEBPS/ch.mp3", 10_000L, 20_000L, isSkippable = false),
            MediaOverlayClip(2, "c2", "ch.xhtml#later", "OEBPS/ch.xhtml", "later", "ch.mp3", "OEBPS/ch.mp3", 20_000L, 30_000L, isSkippable = false),
        )
        val doc = MediaOverlayDocument("OEBPS/ch.smil", 0, "OEBPS/ch.xhtml", clips, 30_000L)
        val saved = MediaOverlayResumeState(chapterIndex = 0, clipIndex = 1, audioPositionMs = 14_500L)

        // Idle Play after scrolling to Later (block 2) -> starts clip 2 at 20s, NOT clip 1
        val resLater = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 2,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = saved,
        )
        assertTrue(resLater is MediaOverlayStartTargetResolver.Resolution.Play)
        val playLater = resLater as MediaOverlayStartTargetResolver.Resolution.Play
        assertEquals(2, playLater.clipIndex)
        assertNull(playLater.audioPositionMs)
        assertFalse(playLater.usedResumeCheckpoint)

        // Idle Play on unmapped Tail (block 3) -> falls back to saved clip 1 at 14,500ms
        val resTail = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 3,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = saved,
        ) as MediaOverlayStartTargetResolver.Resolution.Play
        assertEquals(1, resTail.clipIndex)
        assertEquals(14_500L, resTail.audioPositionMs)
        assertTrue(resTail.usedResumeCheckpoint)

        // Explicit "Play from here" on Later (block 2) -> clip 2
        val resExplicit = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 2,
            skipNotes = true,
            isPlainIdleResume = false,
            savedResume = saved,
        ) as MediaOverlayStartTargetResolver.Resolution.Play
        assertEquals(2, resExplicit.clipIndex)
        assertFalse(resExplicit.usedResumeCheckpoint)
    }
}
