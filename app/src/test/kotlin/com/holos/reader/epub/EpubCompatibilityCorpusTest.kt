package com.holos.reader.epub

import com.holos.reader.tts.NarrationPlan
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
 * Minimal, deterministic synthetic EPUB 2 & EPUB 3.3 compatibility corpus (#183).
 *
 * Each test corresponds 1-to-1 with a Fixture ID in `docs/epub-support-matrix.md` and
 * verifies rendering/navigation behavior separately from TTS narration (`NarrationPlan`).
 */
class EpubCompatibilityCorpusTest {

    enum class SupportStatus(val wire: String) {
        SUPPORTED("supported"),
        PARTIAL("partial"),
        UNSUPPORTED("unsupported"),
        UNTESTED("untested"),
    }

    data class MatrixEntry(
        val fixtureId: String,
        val area: String,
        val rendering: SupportStatus,
        val narration: SupportStatus,
    )

    companion object {
        val CORPUS_MATRIX: List<MatrixEntry> = listOf(
            MatrixEntry("FIX-01", "OCF / OPF 2.0", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-02", "OPF 3.3", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-03", "Navigation (EPUB 2)", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-04", "Navigation (EPUB 3)", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-05", "XHTML & Reading Order", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-06", "Footnotes & Notes", SupportStatus.PARTIAL, SupportStatus.PARTIAL),
            MatrixEntry("FIX-07", "Images & SVG", SupportStatus.PARTIAL, SupportStatus.UNSUPPORTED),
            MatrixEntry("FIX-08", "Malformed / Recovery", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-09", "Repeated href & occ", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-10", "Locators & Offsets", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-11", "Search & Reading Order", SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-12", "Stripped / Unsupported", SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED),
        )
    }

    @Test
    fun matrixDocReferencesEveryCorpusFixtureId() {
        val matrixFile = listOf(
            File("docs/epub-support-matrix.md"),
            File("../docs/epub-support-matrix.md"),
        ).firstOrNull { it.exists() }
        assertNotNull("Expected docs/epub-support-matrix.md to exist in repo", matrixFile)
        val doc = matrixFile!!.readText(Charsets.UTF_8)
        assertTrue(doc.contains("Matrix Version"))
        assertTrue(doc.contains("`untested`"))
        for (entry in CORPUS_MATRIX) {
            assertTrue("Missing ${entry.fixtureId} in support matrix", doc.contains("`${entry.fixtureId}`"))
            assertTrue("Missing rendering status ${entry.rendering.wire} for ${entry.fixtureId}", doc.contains("`${entry.rendering.wire}`"))
            assertTrue("Missing narration status ${entry.narration.wire} for ${entry.fixtureId}", doc.contains("`${entry.narration.wire}`"))
        }
    }

    @Test
    fun fix01_ocfOpf2MetadataCoverAndPercentEncodedUnicodePaths() {
        val epub = buildSyntheticEpub(
            "fix01-epub2-ocf",
            mapOf(
                "META-INF/container.xml" to containerXml("OPS/book.opf"),
                "OPS/book.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Кобзар &amp; Нотатки</dc:title>
                        <dc:creator>Тарас Шевченко</dc:creator>
                        <dc:description>Тестовий опис</dc:description>
                        <dc:language>uk</dc:language>
                        <meta name="cover" content="cov"/>
                      </metadata>
                      <manifest>
                        <item id="cov" href="images/cover%20page.jpg" media-type="image/jpeg"/>
                        <item id="ch1" href="text/%D1%80%D0%BE%D0%B7%D0%B4%D1%96%D0%BB%201.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="ch1"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OPS/images/cover page.jpg" to "JPEG",
                "OPS/text/розділ 1.xhtml" to "<html><body><h1>Вступ</h1><p>Перший рядок тексту.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("Кобзар & Нотатки", meta.title)
            assertEquals("Тарас Шевченко", meta.author)
            assertEquals("Тестовий опис", meta.description)
            assertEquals("uk", meta.language)
            assertEquals("OPS/images/cover page.jpg", meta.coverEntryPath)
            assertEquals(1, meta.spine.size)
            assertEquals("OPS/text/розділ 1.xhtml", meta.spine[0].href)

            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(listOf("Вступ", "Перший рядок тексту."), blocks.map { it.text })
            assertEquals(listOf(0, 1), NarrationPlan.spokenBlockIds(blocks))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun fix02_opf33MetadataCoverPropertyAndLinearVsNonLinearSpine() {
        val epub = buildSyntheticEpub(
            "fix02-epub33-opf",
            mapOf(
                "META-INF/container.xml" to containerXml("EPUB/package.opf"),
                "EPUB/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>EPUB 3.3 Spec Fixture</dc:title>
                        <dc:creator>Holos QA</dc:creator>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="cover-img" href="media/cover.png" media-type="image/png" properties="cover-image"/>
                        <item id="c1" href="content/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="content/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="c1"/>
                        <itemref idref="notes" linear="no"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "EPUB/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol>
                        <li><a href="content/ch1.xhtml">Chapter One</a></li>
                        <li><a href="content/notes.xhtml">Endnotes</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent(),
                "EPUB/media/cover.png" to "PNG",
                "EPUB/content/ch1.xhtml" to "<html><body><h1>Chapter One</h1><p>Linear body text.</p></body></html>",
                "EPUB/content/notes.xhtml" to "<html><body><h2>Endnotes</h2><p>Non-linear reference.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("EPUB 3.3 Spec Fixture", meta.title)
            assertEquals("EPUB/media/cover.png", meta.coverEntryPath)
            assertEquals(2, meta.spine.size)
            assertTrue(meta.spine[0].linear)
            assertFalse(meta.spine[1].linear)
            assertEquals(listOf(0, 1), meta.toc.map { it.spineIndex })
        } finally {
            epub.delete()
        }
    }

    @Test
    fun fix03_epub2NcxNestedHierarchyAndSpineFallbackWhenAbsent() {
        val withNcx = buildSyntheticEpub(
            "fix03-ncx",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>NCX Book</dc:title></metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx"><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/toc.ncx" to """
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="p1" playOrder="1">
                          <navLabel><text>Part I</text></navLabel>
                          <content src="ch1.xhtml"/>
                          <navPoint id="p1-1" playOrder="2">
                            <navLabel><text>Section 1.1</text></navLabel>
                            <content src="ch1.xhtml#s1"/>
                          </navPoint>
                        </navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to "<html><body><h1 id=\"s1\">Section 1.1</h1><p>Body.</p></body></html>",
            ),
        )
        val withoutNavOrNcx = buildSyntheticEpub(
            "fix03-fallback",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Fallback Book</dc:title></metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to "<html><body><p>First</p></body></html>",
                "OEBPS/ch2.xhtml" to "<html><body><p>Second</p></body></html>",
            ),
        )
        try {
            val ncxMeta = EpubStreamingParser.parsePackage(withNcx)
            assertEquals(2, ncxMeta.toc.size)
            assertEquals(0, ncxMeta.toc[0].depth)
            assertEquals(1, ncxMeta.toc[1].depth)
            assertEquals("s1", ncxMeta.toc[1].effectiveFragment())

            val fbMeta = EpubStreamingParser.parsePackage(withoutNavOrNcx)
            assertEquals(2, fbMeta.toc.size)
            assertTrue(fbMeta.toc.all { it.generatedTitle })
            assertEquals(listOf(0, 1), fbMeta.toc.map { it.spineIndex })
        } finally {
            withNcx.delete()
            withoutNavOrNcx.delete()
        }
    }

    @Test
    fun fix04_epub3NavTocPageListAndLandmarks() {
        val epub = buildSyntheticEpub(
            "fix04-epub3-nav",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Nav 3</dc:title></metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol>
                        <li><a href="ch1.xhtml">Розділ 1</a>
                          <ol><li><a href="ch1.xhtml#sub1">Підрозділ 1.1</a></li></ol>
                        </li>
                        <li><a href="ch2.xhtml">Розділ 2</a></li>
                      </ol></nav>
                      <nav epub:type="page-list"><ol>
                        <li><a href="ch1.xhtml#pg1">1</a></li>
                        <li><a href="ch2.xhtml#pg5">5</a></li>
                      </ol></nav>
                      <nav epub:type="landmarks"><ol>
                        <li><a epub:type="bodymatter" href="ch1.xhtml">Основний текст</a></li>
                        <li><a epub:type="backmatter" href="ch2.xhtml">Післямова</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to "<html><body><h1 id=\"pg1\">Розділ 1</h1><h2 id=\"sub1\">Підрозділ 1.1</h2><p>Текст.</p></body></html>",
                "OEBPS/ch2.xhtml" to "<html><body><h1 id=\"pg5\">Розділ 2</h1><p>Кінець.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(3, meta.toc.size)
            assertEquals(listOf(0, 1, 0), meta.toc.map { it.depth })
            assertEquals("sub1", meta.toc[1].effectiveFragment())
            assertEquals(2, meta.pageList.size)
            assertEquals(listOf("1", "5"), meta.pageList.map { it.label })
            assertEquals(listOf(0, 1), meta.pageList.map { it.spineIndex })
            assertEquals(2, meta.landmarks.size)
            assertEquals(listOf("bodymatter", "backmatter"), meta.landmarks.map { it.type })
        } finally {
            epub.delete()
        }
    }

    @Test
    fun fix05_xhtmlRichBlocksReadingOrderAndNarrationSeparation() {
        val html = """
            <html><body>
              <h1>Заголовок 1</h1>
              <h2>Заголовок 2</h2>
              <h4>Заголовок 4</h4>
              <p>Текст із <b>жирним</b>, <i>курсивом</i> і <code>кодом</code>.</p>
              <blockquote><p>Цитата перша.</p><p>Цитата друга.</p></blockquote>
              <ul><li>Пункт А</li><li>Пункт Б</li></ul>
              <table><tr><th>Ключ</th><th>Значення</th></tr><tr><td>Темп</td><td>1.0x</td></tr></table>
              <hr/>
              <p>* * *</p>
              <figure><img src="chart.png" alt="Графік"/><figcaption>Підпис графіка</figcaption></figure>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS")
        assertEquals(BlockType.HEADING_1, blocks[0].type)
        assertEquals(BlockType.HEADING_2, blocks[1].type)
        assertEquals(BlockType.HEADING_3, blocks[2].type)
        assertEquals(BlockType.PARAGRAPH, blocks[3].type)
        assertTrue(blocks[3].spans.any { it.style == SpanStyle.BOLD })
        assertTrue(blocks[3].spans.any { it.style == SpanStyle.ITALIC })
        assertTrue(blocks[3].spans.any { it.style == SpanStyle.CODE })
        assertTrue(blocks.any { it.type == BlockType.BLOCKQUOTE && it.text == "Цитата перша." })
        assertTrue(blocks.any { it.type == BlockType.LIST_ITEM && it.text.contains("Пункт Б") })
        assertTrue(blocks.any { it.type == BlockType.TABLE_ROW && it.text.contains("1.0x") })
        assertTrue(blocks.any { it.type == BlockType.HR })
        assertTrue(blocks.any { it.type == BlockType.IMAGE && it.imageEntryPath == "OEBPS/chart.png" && it.text == "Графік" })
        assertTrue(blocks.any { it.type == BlockType.CAPTION && it.text == "Підпис графіка" })

        // Narration excludes HR, IMAGE, and decorative "* * *" scene break
        val spokenIds = NarrationPlan.spokenBlockIds(blocks).toSet()
        val hrBlock = blocks.first { it.type == BlockType.HR }
        val imgBlock = blocks.first { it.type == BlockType.IMAGE }
        val starsBlock = blocks.first { it.text == "* * *" }
        val captionBlock = blocks.first { it.type == BlockType.CAPTION }
        assertFalse(hrBlock.index in spokenIds)
        assertFalse(imgBlock.index in spokenIds)
        assertFalse(starsBlock.index in spokenIds)
        assertTrue(captionBlock.index in spokenIds)
        assertTrue(blocks[0].index in spokenIds)
    }

    @Test
    fun fix06_footnotesNoteRefsBacklinksAndTtsQueueFiltering() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
              <p>Основне речення<a id="r1" epub:type="noteref" href="#fn1">[1]</a> і відсутня<a epub:type="noteref" href="#fn404">[2]</a>.</p>
              <aside id="fn1" epub:type="footnote"><p>Пояснення до речення. <a href="#r1">↩</a></p></aside>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(xhtml)
        assertTrue(blocks.any { it.type == BlockType.PARAGRAPH && it.text.contains("Основне речення") })
        assertTrue(blocks.any { it.type == BlockType.FOOTNOTE && it.text.contains("Пояснення до речення.") })

        val refs = PublisherNoteExtractor.extractNoteRefs(xhtml)
        val targets = PublisherNoteExtractor.extractNoteTargets(xhtml)
        assertEquals(2, refs.size)
        val resolved = PublisherNoteExtractor.resolveNote(refs[0], targets)
        assertNotNull(resolved)
        assertEquals("r1", resolved!!.backlinkFragment)
        assertNull(PublisherNoteExtractor.resolveNote(refs[1], targets))

        val defaultQueue = PublisherNoteExtractor.filterSpeakableBlocks(blocks, includeFootnotesInQueue = false)
        assertEquals(1, defaultQueue.size)
        assertEquals(BlockType.PARAGRAPH, defaultQueue[0].type)

        val notesOnly = listOf(ReaderBlock(0, BlockType.FOOTNOTE, "Самостійна сторінка приміток."))
        assertEquals(1, PublisherNoteExtractor.filterSpeakableBlocks(notesOnly, includeFootnotesInQueue = false).size)
    }

    @Test
    fun fix07_imagesAltEmptyAltSvgWrappersAndBoundedSizing() {
        val html = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:xlink="http://www.w3.org/1999/xlink"><body>
              <p>До<img src="img/photo.jpg" alt="Гірський краєвид"/>Після</p>
              <img src="img/ornament.png" alt=""/>
              <svg viewBox="0 0 600 800"><image xlink:href="img/svg_cover.png"/></svg>
              <svg viewBox="0 0 400 300"><image href="img/svg_modern.webp" alt="Схема SVG"/></svg>
              <svg viewBox="0 0 100 100"><path d="M0 0 L100 100"/></svg>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS")
        val imageBlocks = blocks.filter { it.type == BlockType.IMAGE }
        assertEquals(4, imageBlocks.size)
        assertEquals("OEBPS/img/photo.jpg", imageBlocks[0].imageEntryPath)
        assertEquals("Гірський краєвид", imageBlocks[0].text)
        assertEquals("OEBPS/img/ornament.png", imageBlocks[1].imageEntryPath)
        assertEquals("", imageBlocks[1].text)
        assertEquals("OEBPS/img/svg_cover.png", imageBlocks[2].imageEntryPath)
        assertEquals("OEBPS/img/svg_modern.webp", imageBlocks[3].imageEntryPath)
        assertEquals("Схема SVG", imageBlocks[3].text)

        // Exact reading order around inline image
        assertEquals("До", blocks[0].text)
        assertEquals(BlockType.IMAGE, blocks[1].type)
        assertEquals("Після", blocks[2].text)

        // Images are never spoken in TTS
        assertTrue(imageBlocks.none { it.isSpeakable })
        assertEquals(listOf(0, 2), NarrationPlan.spokenBlockIds(blocks))

        // Bounded raster decode sizing stays within 4MP default budget
        val sample = BoundedImageSizing.computeSampleSize(srcWidth = 6000, srcHeight = 8000, maxWidthPx = 1080, maxHeightPx = 3240)
        assertTrue(sample >= 4)
        val outPx = (6000L / sample) * (8000L / sample)
        assertTrue("Decoded pixels $outPx must be <= 4MP", outPx <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS)
    }

    @Test
    fun fix08_malformedMissingAndEmptyRecovery() {
        // 1) Missing META-INF/container.xml fails fast with IllegalArgumentException
        val noContainer = buildSyntheticEpub("fix08-no-container", mapOf("OEBPS/ch1.xhtml" to "<p>Hi</p>"))
        try {
            var threw = false
            try {
                EpubStreamingParser.parsePackage(noContainer)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Missing container.xml must throw IllegalArgumentException", threw)
        } finally {
            noContainer.delete()
        }

        // 2) Missing OPF referenced by container.xml fails fast with IllegalArgumentException
        val noOpf = buildSyntheticEpub("fix08-no-opf", mapOf("META-INF/container.xml" to containerXml("OEBPS/missing.opf")))
        try {
            var threw = false
            try {
                EpubStreamingParser.parsePackage(noOpf)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Missing OPF must throw IllegalArgumentException", threw)
        } finally {
            noOpf.delete()
        }

        // 3) Missing spine XHTML entry, empty body, unclosed tags, and malformed %ZZ href recover cleanly
        val recoverable = buildSyntheticEpub(
            "fix08-recoverable",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Recovery</dc:title></metadata>
                      <manifest>
                        <item id="missing" href="missing.xhtml" media-type="application/xhtml+xml"/>
                        <item id="empty" href="empty.xhtml" media-type="application/xhtml+xml"/>
                        <item id="broken" href="bad%ZZ.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="missing"/>
                        <itemref idref="empty"/>
                        <itemref idref="broken"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/empty.xhtml" to "<html><body>   </body></html>",
                "OEBPS/bad%ZZ.xhtml" to "<html><body><p>Незакритий абзац <b>жирний<p>Наступний абзац</body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(recoverable)
            assertEquals(3, meta.spine.size)
            assertTrue(EpubStreamingParser.parseChapterBlocks(recoverable, meta.spine[0]).isEmpty())
            val emptyBlocks = EpubStreamingParser.parseChapterBlocks(recoverable, meta.spine[1])
            assertTrue(emptyBlocks.isEmpty())
            assertTrue(NarrationPlan.spokenBlockIds(emptyBlocks).isEmpty())

            val brokenBlocks = EpubStreamingParser.parseChapterBlocks(recoverable, meta.spine[2])
            assertEquals(2, brokenBlocks.size)
            assertTrue(brokenBlocks[0].text.contains("Незакритий абзац"))
            assertEquals("Наступний абзац", brokenBlocks[1].text)
            assertEquals(listOf(0, 1), NarrationPlan.spokenBlockIds(brokenBlocks))
        } finally {
            recoverable.delete()
        }
    }

    @Test
    fun fix09_repeatedHrefWithAndWithoutOccDisambiguation() {
        val spine = listOf(
            SpineItem(0, "c0", "OEBPS/repeat.xhtml", "application/xhtml+xml"),
            SpineItem(1, "c1", "OEBPS/middle.xhtml", "application/xhtml+xml"),
            SpineItem(2, "c2", "OEBPS/repeat.xhtml", "application/xhtml+xml"),
        )
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Повторюваний розділ тексту."))

        val locFirst = PublicationLocatorResolver.capture("book-1", "sha-1", spine, 0, blocks, 0, 0, 12)
        val locSecond = PublicationLocatorResolver.capture("book-1", "sha-1", spine, 2, blocks, 0, 0, 12)
        assertEquals(0, locFirst.hrefOccurrence)
        assertEquals(1, locSecond.hrefOccurrence)

        // Spine shifted by prepending a frontmatter item -> occ disambiguates 0 vs 1
        val shiftedSpine = listOf(
            SpineItem(0, "front", "OEBPS/front.xhtml", "application/xhtml+xml"),
            SpineItem(1, "c0", "OEBPS/repeat.xhtml", "application/xhtml+xml"),
            SpineItem(2, "c1", "OEBPS/middle.xhtml", "application/xhtml+xml"),
            SpineItem(3, "c2", "OEBPS/repeat.xhtml", "application/xhtml+xml"),
        )
        val resFirst = PublicationLocatorResolver.resolve(locFirst, "book-1", "sha-1", shiftedSpine) { blocks }
        val resSecond = PublicationLocatorResolver.resolve(locSecond, "book-1", "sha-1", shiftedSpine) { blocks }
        assertTrue(resFirst is LocatorResolution.Relocated && resFirst.spineIndex == 1)
        assertTrue(resSecond is LocatorResolution.Relocated && resSecond.spineIndex == 3)

        // Legacy JSON omitting "occ" deterministically defaults to occ = 0
        val legacyJson = """{"v":1,"pub":"book-1","si":0,"href":"OEBPS/repeat.xhtml","bi":0,"s":0,"e":12,"q":"Повторюваний"}"""
        val parsedLegacy = PublicationLocator.fromJson(legacyJson)
        assertNotNull(parsedLegacy)
        assertEquals(0, parsedLegacy!!.hrefOccurrence)
        val resLegacy = PublicationLocatorResolver.resolve(parsedLegacy, "book-1", "sha-1", shiftedSpine) { blocks }
        assertTrue(resLegacy is LocatorResolution.Relocated && resLegacy.spineIndex == 1)
    }

    @Test
    fun fix10_offsetsSurrogatesCombiningMarksAndRelocationOutcomes() {
        val text = "Кни\u0301га 📚 про наголоси"
        val acuteIdx = text.indexOf('\u0301')
        assertTrue(acuteIdx > 0)
        // Clamping at combining acute '\u0301' must not detach it from its base letter
        assertEquals(acuteIdx - 1, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, acuteIdx, expandForward = false))
        assertEquals(acuteIdx + 1, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, acuteIdx, expandForward = true))

        // Index of low surrogate of 📚 (surrogate pair starts at 8, low surrogate at 9)
        val emojiIdx = text.indexOf("\uD83D\uDCDA")
        assertTrue(emojiIdx >= 0)
        assertEquals(emojiIdx, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, emojiIdx + 1, expandForward = false))
        assertEquals(emojiIdx + 2, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, emojiIdx + 1, expandForward = true))

        // JSON round-trip + anchor relocation + ambiguous detection
        val spine = listOf(SpineItem(0, "c1", "OEBPS/ch1.xhtml", "application/xhtml+xml"))
        val origBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Вступний абзац.", anchorId = "p0"),
            ReaderBlock(1, BlockType.PARAGRAPH, "Слово зустрічається тут.", anchorId = "target-anchor"),
        )
        val captured = PublicationLocatorResolver.capture("b1", "sha", spine, 0, origBlocks, 1, 0, 5)
        val roundTripped = PublicationLocator.fromJson(captured.toJson())
        assertEquals(captured, roundTripped)

        // Ambiguous quote across two identical blocks without anchor
        val noAnchorLoc = captured.copy(anchorId = null, blockIndex = 99, prefixContext = "", suffixContext = "")
        val ambiguousBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Слово один."),
            ReaderBlock(1, BlockType.PARAGRAPH, "Слово два."),
        )
        val ambiguous = PublicationLocatorResolver.resolve(noAnchorLoc, "b1", "sha", spine) { ambiguousBlocks }
        assertTrue(ambiguous is LocatorResolution.Ambiguous && ambiguous.candidates.size == 2)
    }

    @Test
    fun fix11_searchNormalizationAndExactRawUtf16OffsetMapping() {
        val raw = "Солов\u2019ї\u0301на мова і солов'їна пісня."
        val matches = BookSearchNormalizer.findAllMatches(raw, "солов'їна")
        assertEquals(2, matches.size)
        assertEquals("Солов\u2019ї\u0301на", raw.substring(matches[0].first, matches[0].last + 1))
        assertEquals("солов'їна", raw.substring(matches[1].first, matches[1].last + 1))

        // Distinct Ukrainian letters are never conflated
        assertTrue(BookSearchNormalizer.findAllMatches("ганок", "ґанок").isEmpty())
        assertTrue(BookSearchNormalizer.findAllMatches("синій", "сіній").isEmpty())
    }

    @Test
    fun fix12_strippedAndUnsupportedConstructsBehaveDeterministically() {
        val epub = buildSyntheticEpub(
            "fix12-unsupported",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "META-INF/encryption.xml" to "<encryption xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\"/>",
                "OEBPS/content.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Unsupported Mix</dc:title></metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="svgdoc" href="vector.svg" media-type="image/svg+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="c1"/>
                        <itemref idref="svgdoc"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to """
                    <html><head><style>.hidden { display:none; }</style></head><body>
                      <script>window.alert('no');</script>
                      <math><mi>x</mi><mo>=</mo><mn>1</mn></math>
                      <p>Видимий текст.</p>
                    </body></html>
                """.trimIndent(),
                "OEBPS/vector.svg" to """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100"><circle cx="50" cy="50" r="40"/></svg>""",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(2, meta.spine.size)

            val ch1Blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            // <style> and <script> are stripped; <math> currently flattens to raw text without MathML formatting
            assertFalse(ch1Blocks.any { it.text.contains("hidden") || it.text.contains("alert") })
            assertEquals(listOf("x=1", "Видимий текст."), ch1Blocks.map { it.text })
            assertTrue(ch1Blocks.last().index in NarrationPlan.spokenBlockIds(ch1Blocks))

            val svgBlocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[1])
            assertEquals("SVG content document spine item produces a single IMAGE block", 1, svgBlocks.size)
            assertEquals(BlockType.IMAGE, svgBlocks[0].type)
            assertEquals("OEBPS/vector.svg", svgBlocks[0].imageEntryPath)
            assertTrue(NarrationPlan.spokenBlockIds(svgBlocks).isEmpty())
        } finally {
            epub.delete()
        }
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
