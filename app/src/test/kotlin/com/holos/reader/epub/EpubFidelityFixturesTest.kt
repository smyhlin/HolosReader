package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Curated synthetic EPUB 2 / EPUB 3 fidelity fixtures (#183):
 * separates package/spine/nav parsing from rendered blocks and TTS-speakable narration.
 */
class EpubFidelityFixturesTest {

    @Test
    fun parsesEpub2NcxAndRepeatedNonLinearSpineItems() {
        val epub = buildSyntheticEpub(
            "epub2-ncx-repeat",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>EPUB2 Fixture</dc:title><dc:creator>Test</dc:creator><dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="app" href="appendix.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx">
                        <itemref idref="c1"/>
                        <itemref idref="c1"/>
                        <itemref idref="app" linear="no"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="p1" playOrder="1"><navLabel><text>Частина 1</text></navLabel><content src="ch1.xhtml"/>
                          <navPoint id="p1a" playOrder="2"><navLabel><text>Секція А</text></navLabel><content src="ch1.xhtml#sec-a"/></navPoint>
                        </navPoint>
                        <navPoint id="p2" playOrder="3"><navLabel><text>Додаток</text></navLabel><content src="appendix.xhtml"/></navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to """<html><body><h1 id="sec-a">Секція А</h1><p>Текст першого розділу.</p></body></html>""",
                "OEBPS/appendix.xhtml" to """<html><body><h1>Додаток</h1><p>Нелінійний матеріал.</p></body></html>""",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("EPUB2 Fixture", meta.title)
            assertEquals(3, meta.spine.size)
            assertEquals("OEBPS/ch1.xhtml", meta.spine[0].href)
            assertEquals("OEBPS/ch1.xhtml", meta.spine[1].href)
            assertFalse(meta.spine[2].linear)
            assertTrue(meta.toc.any { it.title == "Секція А" && it.fragment == "sec-a" && it.depth >= 1 })
            assertTrue(meta.toc.any { it.title == "Додаток" && it.spineIndex == 2 })
        } finally {
            epub.delete()
        }
    }

    @Test
    fun parsesEpub3NavIllustrationTableAndFootnoteBacklink() {
        val epub = buildSyntheticEpub(
            "epub3-rich",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>EPUB3 Rich</dc:title><dc:creator>Test</dc:creator><dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="img1" href="fig1.png" media-type="image/png"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol><li><a href="ch1.xhtml">Розділ 1</a></li></ol></nav>
                      <nav epub:type="page-list"><ol><li><a href="ch1.xhtml#p1">i</a></li><li><a href="ch1.xhtml#p2">12</a></li></ol></nav>
                      <nav epub:type="landmarks"><ol><li><a epub:type="bodymatter" href="ch1.xhtml">Початок</a></li></ol></nav>
                    </body></html>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <h1 id="p1">Розділ 1</h1>
                      <p id="p2">Основний текст із приміткою<a id="ref1" epub:type="noteref" href="#fn1">[1]</a>.</p>
                      <figure><img src="fig1.png" alt="Схема"/><figcaption>Підпис рисунка</figcaption></figure>
                      <table><tr><th>Параметр</th><th>Значення</th></tr><tr><td>Швидкість</td><td>48 кГц</td></tr></table>
                      <aside id="fn1" epub:type="footnote"><p>Текст примітки видавця. <a href="#ref1">↩</a></p></aside>
                    </body></html>
                """.trimIndent(),
                "OEBPS/fig1.png" to "PNG",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(1, meta.spine.size)
            assertTrue(meta.toc.any { it.title == "Розділ 1" })
            assertEquals(2, meta.pageList.size)
            assertEquals("i", meta.pageList[0].label)
            assertEquals("p1", meta.pageList[0].fragment)
            assertEquals(0, meta.pageList[0].spineIndex)
            assertEquals("12", meta.pageList[1].label)
            assertEquals("p2", meta.pageList[1].fragment)
            assertEquals(1, meta.landmarks.size)
            assertEquals("bodymatter", meta.landmarks[0].type)
            assertEquals("Початок", meta.landmarks[0].title)

            val parsed = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertTrue(parsed.any { it.type == BlockType.IMAGE && it.imageEntryPath == "OEBPS/fig1.png" })
            assertTrue(parsed.any { it.type == BlockType.TABLE_ROW && it.text.contains("48 кГц") })
            assertTrue(parsed.any { it.text.contains("Основний текст із приміткою") && it.isSpeakable })
            assertTrue(parsed.any { it.text.contains("Текст примітки видавця") })
        } finally {
            epub.delete()
        }
    }


    @Test
    fun extractsEpub3NoteRefsResolvesBacklinksAndControlsFootnoteTtsQueue() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
              <p>Речення<a id="ref1" epub:type="noteref" href="#fn1">[1]</a> і бите<a epub:type="noteref" href="#missing">[2]</a>.</p>
              <aside id="fn1" epub:type="footnote"><p>Вкладений абзац примітки.</p><p><a href="#ref1">↩</a></p></aside>
            </body></html>
        """.trimIndent()
        val refs = PublisherNoteExtractor.extractNoteRefs(xhtml)
        val targets = PublisherNoteExtractor.extractNoteTargets(xhtml)
        assertEquals(2, refs.size)
        val resolved = PublisherNoteExtractor.resolveNote(refs[0], targets)
        assertTrue(resolved != null && resolved.text.contains("Вкладений абзац примітки.") && resolved.backlinkFragment == "ref1")
        assertEquals(null, PublisherNoteExtractor.resolveNote(refs[1], targets))

        val mixedBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Основний текст."),
            ReaderBlock(1, BlockType.FOOTNOTE, "Примітка."),
        )
        assertEquals(1, PublisherNoteExtractor.filterSpeakableBlocks(mixedBlocks, includeFootnotesInQueue = false).size)
        val notesOnlyPage = listOf(ReaderBlock(0, BlockType.FOOTNOTE, "Окрема сторінка приміток."))
        assertEquals(1, PublisherNoteExtractor.filterSpeakableBlocks(notesOnlyPage, includeFootnotesInQueue = false).size)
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
                method = ZipEntry.STORED; size = mime.size.toLong(); compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime); zos.closeEntry()
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return f
    }
}
