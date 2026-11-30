package com.holos.reader.epub

import com.holos.reader.ui.ReaderNavigationHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Targeted synthetic fixtures and unit tests for EPUB 3 landmarks/page-list,
 * repeated hrefs with distinct fragment anchors, duplicate printed page labels,
 * EPUB 2 NCX control (with and without pageList), anchor preservation, return
 * history, and strict printed-vs-approximate page separation (#183, #186).
 */
class EpubLandmarksPageListNavigationTest {

    @Test
    fun epub3LandmarksAndPageListWithNonLinearAndUnnumberedFrontmatter() {
        val epub = buildSyntheticEpub(
            "epub3-landmarks-pagelist",
            mapOf(
                "META-INF/container.xml" to containerXml("EPUB/package.opf"),
                "EPUB/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Landmarks &amp; Page-List Spec</dc:title>
                        <dc:creator>Holos QA</dc:creator>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="titlepage" href="text/title.xhtml" media-type="application/xhtml+xml"/>
                        <item id="preface" href="text/preface.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="text/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="titlepage"/>
                        <itemref idref="preface"/>
                        <itemref idref="ch1"/>
                        <itemref idref="notes" linear="no"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "EPUB/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol>
                        <li><a href="text/preface.xhtml">Preface</a></li>
                        <li><a href="text/ch1.xhtml">Chapter 1</a></li>
                        <li><a href="text/notes.xhtml">Endnotes</a></li>
                      </ol></nav>
                      <nav epub:type="page-list"><ol>
                        <li><a href="text/preface.xhtml#p-iv">iv</a></li>
                        <li><a href="text/ch1.xhtml#p-1">1</a></li>
                        <li><a href="text/notes.xhtml#p-99">99</a></li>
                      </ol></nav>
                      <nav epub:type="landmarks"><ol>
                        <li><a epub:type="frontmatter" href="text/preface.xhtml">Preface</a></li>
                        <li><a epub:type="bodymatter chapter" href="text/ch1.xhtml#body-start">Start of Content</a></li>
                        <li><a epub:type="backmatter" href="text/notes.xhtml#notes-top">Endnotes</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent(),
                "EPUB/text/title.xhtml" to "<html><body><h1>Title Page</h1><p>Unnumbered front matter.</p></body></html>",
                "EPUB/text/preface.xhtml" to "<html><body><span id=\"p-iv\" epub:type=\"pagebreak\" title=\"iv\"/><h2>Preface</h2><p>Roman page iv.</p></body></html>",
                "EPUB/text/ch1.xhtml" to "<html><body><p>Epigraph</p><h1 id=\"body-start\"><span id=\"p-1\" epub:type=\"pagebreak\" title=\"1\"/>Chapter 1</h1><p>Main narrative begins.</p></body></html>",
                "EPUB/text/notes.xhtml" to "<html><body><h2 id=\"notes-top\">Endnotes</h2><p id=\"p-99\">Non-linear note on printed page 99.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(4, meta.spine.size)
            assertFalse(meta.spine[3].linear)

            // Landmarks parsed cleanly with fragments and multi-token epub:type
            assertEquals(3, meta.landmarks.size)
            val bodyLm = EpubNavigationHelper.findLandmarkByType(meta.landmarks, "bodymatter")
            assertNotNull(bodyLm)
            assertEquals(2, bodyLm!!.spineIndex)
            assertEquals("body-start", bodyLm.fragment)
            assertEquals(2 to "body-start", EpubNavigationHelper.resolveStartOfMainContent(meta.landmarks, meta.spine))

            // Page-list includes Roman frontmatter, Arabic body, and non-linear spine fragment
            assertEquals(listOf("iv", "1", "99"), meta.pageList.map { it.label })
            assertEquals(listOf(1, 2, 3), meta.pageList.map { it.spineIndex })
            assertEquals(listOf("p-iv", "p-1", "p-99"), meta.pageList.map { it.fragment })

            // Unnumbered front matter (spine 0) falls back to Approximate, never Printed
            val titleChapter = java.util.zip.ZipFile(epub).use { zip ->
                EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            }
            val titleIndicator = EpubNavigationHelper.resolvePageIndicator(
                pageList = meta.pageList,
                spineIndex = 0,
                blockIndex = 0,
                chapter = titleChapter,
                approxPage = 1,
                approxTotalPages = 120,
            )
            assertFalse(titleIndicator.isPrintedPage)
            assertEquals("~1 / 120", titleIndicator.formatDisplay(en = true))
            assertEquals("Approximate page 1 of 120", titleIndicator.formatAccessibilityDescription(en = true))
            assertEquals("Приблизна сторінка 1 з 120", titleIndicator.formatAccessibilityDescription(en = false))

            // Non-linear page-list fragment resolves to exact block inside notes.xhtml
            val notesChapter = java.util.zip.ZipFile(epub).use { zip ->
                EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[3])
            }
            val notesBlock = EpubNavigationHelper.resolveFragmentBlock(notesChapter, meta.pageList[2].fragment)
            assertEquals(1, notesBlock)
            val notesIndicator = EpubNavigationHelper.resolvePageIndicator(
                pageList = meta.pageList,
                spineIndex = 3,
                blockIndex = notesBlock!!,
                chapter = notesChapter,
                approxPage = 120,
                approxTotalPages = 120,
            )
            assertTrue(notesIndicator.isPrintedPage)
            assertEquals("p. 99", notesIndicator.formatDisplay(en = true))
            assertEquals("Printed page 99", notesIndicator.formatAccessibilityDescription(en = true))
            assertEquals("Друкована сторінка 99", notesIndicator.formatAccessibilityDescription(en = false))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun repeatedHrefTargetsWithDistinctFragmentAnchorsResolveToDistinctBlocks() {
        val epub = buildSyntheticEpub(
            "epub3-repeated-href-anchors",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Repeated Href Anchors</dc:title></metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol>
                        <li><a href="ch1.xhtml#sec1">Section 1</a></li>
                        <li><a href="ch1.xhtml#sec2">Section 2</a></li>
                      </ol></nav>
                      <nav epub:type="landmarks"><ol>
                        <li><a epub:type="bodymatter" href="ch1.xhtml#sec1">First Section</a></li>
                        <li><a epub:type="conclusion" href="ch1.xhtml#sec2">Second Section</a></li>
                      </ol></nav>
                      <nav epub:type="page-list"><ol>
                        <li><a href="ch1.xhtml#sec1">10</a></li>
                        <li><a href="ch1.xhtml#sec2">11</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to """
                    <html><body>
                      <p>Lead-in paragraph before anchors.</p>
                      <h2 id="sec1">Section 1</h2>
                      <p>Body of section one.</p>
                      <h2 id="sec2">Section 2</h2>
                      <p>Body of section two.</p>
                    </body></html>
                """.trimIndent(),
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(2, meta.toc.size)
            assertEquals(listOf("OEBPS/ch1.xhtml#sec1", "OEBPS/ch1.xhtml#sec2"), meta.toc.map { it.href })
            assertEquals(listOf("sec1", "sec2"), meta.toc.map { it.effectiveFragment() })
            assertEquals(listOf(0, 0), meta.toc.map { it.spineIndex })

            assertEquals(listOf("sec1", "sec2"), meta.landmarks.map { it.fragment })
            assertEquals(listOf("sec1", "sec2"), meta.pageList.map { it.fragment })

            val chapter = java.util.zip.ZipFile(epub).use { zip ->
                EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            }
            val sec1Block = EpubNavigationHelper.resolveFragmentBlock(chapter, meta.toc[0].effectiveFragment())
            val sec2Block = EpubNavigationHelper.resolveFragmentBlock(chapter, meta.toc[1].effectiveFragment())
            assertEquals(1, sec1Block)
            assertEquals(3, sec2Block)
            assertEquals("Section 1", chapter.blocks[sec1Block!!].text)
            assertEquals("Section 2", chapter.blocks[sec2Block!!].text)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun duplicatePrintedPageLabelsAndRomanVsArabicArePreservedWithoutConflation() {
        val epub = buildSyntheticEpub(
            "epub3-dup-printed-labels",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Duplicate Page Labels</dc:title></metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="front" href="front.xhtml" media-type="application/xhtml+xml"/>
                        <item id="part1" href="part1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="part2" href="part2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="front"/>
                        <itemref idref="part1"/>
                        <itemref idref="part2"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol>
                        <li><a href="front.xhtml">Frontmatter</a></li>
                        <li><a href="part1.xhtml">Part I</a></li>
                        <li><a href="part2.xhtml">Part II</a></li>
                      </ol></nav>
                      <nav epub:type="page-list"><ol>
                        <li><a href="front.xhtml#f-iv">iv</a></li>
                        <li><a href="part1.xhtml#p1-1">1</a></li>
                        <li><a href="part2.xhtml#p2-1">1</a></li>
                        <li><a href="part2.xhtml#p2-iv">iv</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent(),
                "OEBPS/front.xhtml" to "<html><body><p id=\"f-iv\">Frontmatter page iv.</p></body></html>",
                "OEBPS/part1.xhtml" to "<html><body><p id=\"p1-1\">Part I printed page 1.</p></body></html>",
                "OEBPS/part2.xhtml" to "<html><body><p id=\"p2-1\">Part II printed page 1.</p><p id=\"p2-iv\">Part II plate iv.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(4, meta.pageList.size)
            assertEquals(listOf("iv", "1", "1", "iv"), meta.pageList.map { it.label })

            // Lookup preserves all duplicate matches in document order (case-insensitive for Roman)
            val ones = EpubNavigationHelper.findPrintedPages(meta.pageList, "1")
            assertEquals(2, ones.size)
            assertEquals(listOf(1, 2), ones.map { it.spineIndex })
            assertEquals(listOf("p1-1", "p2-1"), ones.map { it.fragment })

            val romans = EpubNavigationHelper.findPrintedPages(meta.pageList, "IV")
            assertEquals(2, romans.size)
            assertEquals(listOf(0, 2), romans.map { it.spineIndex })
            assertEquals(listOf("f-iv", "p2-iv"), romans.map { it.fragment })

            // Duplicate indicator disambiguates match ordinal in both visual display and TalkBack
            val part2Chapter = java.util.zip.ZipFile(epub).use { zip ->
                EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[2])
            }
            val dupIndicator = EpubNavigationHelper.resolvePageIndicator(
                pageList = meta.pageList,
                spineIndex = 2,
                blockIndex = 0,
                chapter = part2Chapter,
                approxPage = 45,
                approxTotalPages = 90,
            )
            assertTrue(dupIndicator is EpubNavigationHelper.PageIndicator.Printed)
            assertEquals("p. 1 (2/2)", dupIndicator.formatDisplay(en = true))
            assertEquals("Printed page 1, match 2 of 2", dupIndicator.formatAccessibilityDescription(en = true))
            assertEquals("стор. 1 (2/2)", dupIndicator.formatDisplay(en = false))
            assertEquals("Друкована сторінка 1, збіг 2 з 2", dupIndicator.formatAccessibilityDescription(en = false))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun epub2NcxWithPageListParsesPageTargetsWithoutPollutingTocAndFallsBackCleanlyWithoutPageList() {
        val withPageList = buildSyntheticEpub(
            "epub2-ncx-pagelist",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>EPUB2 PageList</dc:title></metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="front" href="front.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx">
                        <itemref idref="front"/>
                        <itemref idref="ch1"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="np1" playOrder="1"><navLabel><text>Preface</text></navLabel><content src="front.xhtml"/></navPoint>
                        <navPoint id="np2" playOrder="2"><navLabel><text>Chapter 1</text></navLabel><content src="ch1.xhtml#c1"/></navPoint>
                      </navMap>
                      <pageList>
                        <navLabel><text>Pages</text></navLabel>
                        <pageTarget id="pt1" type="front" value="4"><navLabel><text>iv</text></navLabel><content src="front.xhtml#p-iv"/></pageTarget>
                        <pageTarget id="pt2" type="normal" value="1"><navLabel><text>1</text></navLabel><content src="ch1.xhtml#p-1"/></pageTarget>
                        <pageTarget id="pt3" type="normal" value="2"><navLabel><text></text></navLabel><content src="ch1.xhtml#p-2"/></pageTarget>
                      </pageList>
                    </ncx>
                """.trimIndent(),
                "OEBPS/front.xhtml" to "<html><body><p id=\"p-iv\">Preface text.</p></body></html>",
                "OEBPS/ch1.xhtml" to "<html><body><h1 id=\"c1\">Chapter 1</h1><p id=\"p-1\">Page 1.</p><p id=\"p-2\">Page 2.</p></body></html>",
            ),
        )
        val withoutPageList = buildSyntheticEpub(
            "epub2-ncx-no-pagelist",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>EPUB2 Plain NCX</dc:title></metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx"><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/toc.ncx" to """
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="np1" playOrder="1"><navLabel><text>Only Chapter</text></navLabel><content src="ch1.xhtml"/></navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to "<html><body><p>Body without pageList.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(withPageList)
            // navMap TOC is NOT polluted by pageList/pageTarget entries
            assertEquals(listOf("Preface", "Chapter 1"), meta.toc.map { it.title })
            assertEquals(listOf(0, 1), meta.toc.map { it.spineIndex })
            assertEquals("c1", meta.toc[1].effectiveFragment())

            // pageList targets parsed cleanly (including value fallback when <text> is empty)
            assertEquals(3, meta.pageList.size)
            assertEquals(listOf("iv", "1", "2"), meta.pageList.map { it.label })
            assertEquals(listOf(0, 1, 1), meta.pageList.map { it.spineIndex })
            assertEquals(listOf("p-iv", "p-1", "p-2"), meta.pageList.map { it.fragment })

            // Clean fallback when NCX has no pageList and no landmarks
            val plainMeta = EpubStreamingParser.parsePackage(withoutPageList)
            assertEquals(1, plainMeta.toc.size)
            assertTrue(plainMeta.pageList.isEmpty())
            assertTrue(plainMeta.landmarks.isEmpty())
            assertEquals(0 to null, EpubNavigationHelper.resolveStartOfMainContent(plainMeta.landmarks, plainMeta.spine))
        } finally {
            withPageList.delete()
            withoutPageList.delete()
        }
    }

    @Test
    fun anchorPreservationAndReturnHistorySurviveLandmarkAndPrintedPageJumps() {
        val html = """
            <html><body>
              <p>Opening paragraph.</p>
              <h2 id="sec1">First Anchor</h2>
              <p>Middle text.</p>
              <span id="pg-14" epub:type="pagebreak" title="14"/>
              <p>Paragraph at printed page 14.</p>
            </body></html>
        """.trimIndent()
        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html, chapterDir = "OEBPS")
        val sec1Block = EpubNavigationHelper.resolveFragmentBlock(chapter, "sec1")
        val pg14Block = EpubNavigationHelper.resolveFragmentBlock(chapter, "pg-14")
        assertEquals(1, sec1Block)
        assertEquals(3, pg14Block)
        assertNull(EpubNavigationHelper.resolveFragmentBlock(chapter, "non-existent"))

        // Jump from (spine=0, block=0) -> printed page 14 (spine=1, block=3), then undo/redo
        val history = ReaderNavigationHistory()
        val origin = 0 to 0
        val destination = 1 to pg14Block!!
        history.record(origin)

        val undoMove = checkNotNull(history.undo(destination))
        assertEquals(origin, undoMove.destination)
        assertTrue(history.commit(undoMove))
        assertFalse(history.canUndo)
        assertTrue(history.canRedo)

        val redoMove = checkNotNull(history.redo(origin))
        assertEquals(destination, redoMove.destination)
        assertTrue(history.commit(redoMove))
        assertTrue(history.canUndo)
        assertFalse(history.canRedo)

        // Locator capture preserves anchorId alongside exact spine/block
        val spine = listOf(SpineItem(0, "c0", "OEBPS/ch1.xhtml", "application/xhtml+xml"))
        val loc = PublicationLocatorResolver.capture(
            publicationId = "pub-nav",
            contentSha256 = "sha-nav",
            spine = spine,
            spineIndex = 0,
            blocks = chapter.blocks,
            blockIndex = sec1Block!!,
        )
        assertEquals("sec1", loc.anchorId)
        val roundTripped = PublicationLocator.fromJson(loc.toJson())
        assertEquals("sec1", roundTripped?.anchorId)
    }

    private fun containerXml(opfPath: String) = """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private fun buildSyntheticEpub(prefix: String, entries: Map<String, String>): File {
        val f = File.createTempFile(prefix, ".epub")
        ZipOutputStream(f.outputStream()).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return f
    }
}
