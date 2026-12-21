package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class Wave2EpubParseRegressionTest {

    private fun buildEpub(entries: Map<String, ByteArray>): File {
        val file = File.createTempFile("wave2-epub-parse-", ".epub")
        file.deleteOnExit()
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    private fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    private val containerXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent()

    // R825: EPUB 3 nav.xhtml skips XML comments before/inside <nav> and around </nav>
    @Test
    fun r825_epub3NavIgnoresXmlComments() {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>Nav Comments Book</dc:title>
              </metadata>
              <manifest>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="c1"/>
                <itemref idref="c2"/>
              </spine>
            </package>
        """.trimIndent()
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body>
                <!-- <nav epub:type="toc"><ol><li><a href="ghost.xhtml">Ghost Nav</a></li></ol></nav> -->
                <nav epub:type="toc">
                  <ol>
                    <!-- <li><a href="draft.xhtml">Commented Chapter</a></li> -->
                    <li><a href="ch1.xhtml">Chapter One</a></li>
                    <!-- </nav> -->
                    <li><a href="ch2.xhtml">Chapter Two</a></li>
                  </ol>
                </nav>
              </body>
            </html>
        """.trimIndent()
        val epub = buildEpub(
            mapOf(
                "META-INF/container.xml" to utf8(containerXml),
                "OEBPS/content.opf" to utf8(opf),
                "OEBPS/nav.xhtml" to utf8(nav),
                "OEBPS/ch1.xhtml" to utf8("<html><body><p>One</p></body></html>"),
                "OEBPS/ch2.xhtml" to utf8("<html><body><p>Two</p></body></html>"),
            )
        )
        val meta = EpubStreamingParser.parsePackage(epub)
        assertEquals(listOf("Chapter One", "Chapter Two"), meta.toc.map { it.title })
        assertEquals(listOf(0, 1), meta.toc.map { it.spineIndex })
    }

    // R826: splitRawHref strips query string from local path before percent-decoding while keeping ? in fragment
    @Test
    fun r826_splitRawHrefStripsQueryPreservesFragmentAndEncodedQuestionMark() {
        assertEquals("chapter1.xhtml" to "sec1", EpubStreamingParser.splitRawHref("chapter1.xhtml?v=2#sec1"))
        assertEquals("chapter1.xhtml" to "sec1?x=1", EpubStreamingParser.splitRawHref("chapter1.xhtml#sec1?x=1"))
        assertEquals("images/hero pic.png" to null, EpubStreamingParser.splitRawHref("images/hero%20pic.png?width=800&fmt=webp"))
        assertEquals("images/what?.png" to null, EpubStreamingParser.splitRawHref("images/what%3F.png?cache=1"))
        assertEquals("" to "fn1", EpubStreamingParser.splitRawHref("?v=1#fn1"))

        val spine = listOf(
            SpineItem(0, "c1", "OEBPS/ch1.xhtml", "application/xhtml+xml"),
            SpineItem(1, "c2", "OEBPS/ch2.xhtml", "application/xhtml+xml"),
        )
        val resolved = EpubNavigationHelper.resolveInternalLinkTarget(
            rawHref = "ch2.xhtml?cache=42#part2",
            currentSpineIndex = 0,
            currentChapterHref = "OEBPS/ch1.xhtml",
            spine = spine,
        )
        assertNotNull(resolved)
        assertEquals(1, resolved!!.spineIndex)
        assertEquals("part2", resolved.fragment)

        // External URL remains external (returns null from internal link resolver)
        val external = EpubNavigationHelper.resolveInternalLinkTarget(
            rawHref = "https://example.com/ch2.xhtml?cache=42#part2",
            currentSpineIndex = 0,
            currentChapterHref = "OEBPS/ch1.xhtml",
            spine = spine,
        )
        assertNull(external)
    }

    // R842: hidden attribute and inline style="display: none" suppress nested subtrees without eating following content
    @Test
    fun r842_hiddenAttributeAndDisplayNoneSuppressedWithNesting() {
        val html = """
            <html><body>
              <p>Before</p>
              <div hidden>Outer secret <div>Inner secret</div><img src="hidden.png" alt="HiddenImg"><br>Still secret</div>
              <section hidden="">Empty attr hidden</section>
              <aside hidden="hidden">Explicit attr hidden</aside>
              <div style="color: red; display: none !important;">Styled hidden <span id="secret-anchor">nested</span></div>
              <img style="display:none" src="invisible.png" alt="InvisibleImg"/>
              <p title="a hidden gem" style="display: none; display: block;">Visible override</p>
              <p>After</p>
            </body></html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        val texts = parsed.blocks.map { it.text }
        assertEquals(listOf("Before", "Visible override", "After"), texts)
        assertFalse(parsed.anchorToBlock.containsKey("secret-anchor"))
        assertTrue(parsed.blocks.none { it.type == BlockType.IMAGE })
    }

    // R843: <body> extraction ignores comments and '>' inside quoted attributes
    @Test
    fun r843_bodyExtractionIgnoresCommentsAndQuotedGreaterThan() {
        val html = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html>
              <head><title>Test</title></head>
              <!-- <body>Old draft that must not appear.</body> -->
              <body title="5 > 2" lang="uk">
                <p>Real chapter body.</p>
                <!-- </body> -->
                <p>Second paragraph.</p>
              </body>
              <!-- </body> -->
            </html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        assertEquals(listOf("Real chapter body.", "Second paragraph."), parsed.blocks.map { it.text })
        assertEquals("uk", parsed.blocks.first().lang)
    }

    // R844: <![CDATA[...]]> in chapters is literal text without entity decoding
    @Test
    fun r844_cdataInChapterIsNotEntityDecoded() {
        val html = """
            <html><body>
              <p>Type <![CDATA[&lt; or &#65; or &amp;]]> here.</p>
            </body></html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        assertEquals(listOf("Type &lt; or &#65; or &amp; here."), parsed.blocks.map { it.text })
    }

    // R845: inert <template> subtrees (including nested and self-closing) are suppressed
    @Test
    fun r845_templateSubtreeSuppressed() {
        val html = """
            <html><body>
              <p>Intro</p>
              <template>
                <p>Template outer</p>
                <template><p>Template inner</p></template>
                <img src="tpl.png" alt="TplImg">
                <p id="tpl-id">Still inside template</p>
              </template>
              <template/>
              <p>Outro</p>
            </body></html>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        assertEquals(listOf("Intro", "Outro"), parsed.blocks.map { it.text })
        assertFalse(parsed.anchorToBlock.containsKey("tpl-id"))
    }

    // R859: OPF item properties split on any XML whitespace (tab, LF, CRLF) while preserving whole-token match
    @Test
    fun r859_opfPropertiesSplitOnXmlWhitespace() {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>Whitespace Props</dc:title>
              </metadata>
              <manifest>
                <item id="not-nav" href="fake.xhtml" media-type="application/xhtml+xml" properties="navigation"/>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="svg
	nav"/>
                <item id="cov" href="cover.jpg" media-type="image/jpeg" properties="remote-resources&#13;&#10;cover-image"/>
                <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine><itemref idref="c1"/></spine>
            </package>
        """.trimIndent()
        val nav = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Ch 1</a></li></ol></nav></body>
            </html>
        """.trimIndent()
        val epub = buildEpub(
            mapOf(
                "META-INF/container.xml" to utf8(containerXml),
                "OEBPS/content.opf" to utf8(opf),
                "OEBPS/nav.xhtml" to utf8(nav),
                "OEBPS/ch1.xhtml" to utf8("<html><body><p>Hi</p></body></html>"),
                "OEBPS/cover.jpg" to byteArrayOf(1, 2, 3),
            )
        )
        val meta = EpubStreamingParser.parsePackage(epub)
        assertEquals("OEBPS/cover.jpg", meta.coverEntryPath)
        assertEquals(listOf("Ch 1"), meta.toc.map { it.title })
    }

    // R860: EPUB 2 toc.ncx ignores comments/PIs and preserves CDATA text verbatim
    @Test
    fun r860_epub2NcxIgnoresCommentsPisAndPreservesCdata() {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="id">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>NCX Book</dc:title>
              </metadata>
              <manifest>
                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine toc="ncx">
                <itemref idref="c1"/>
                <itemref idref="c2"/>
              </spine>
            </package>
        """.trimIndent()
        val ncx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
              <!-- <navMap><navPoint id="ghost"><navLabel><text>Ghost</text></navLabel><content src="ghost.xhtml"/></navPoint></navMap> -->
              <navMap>
                <!-- <navPoint id="draft"><navLabel><text>Draft</text></navLabel><content src="draft.xhtml"/></navPoint> -->
                <navPoint id="np1" playOrder="1">
                  <navLabel><text><![CDATA[Part 1: &lt;Alpha&gt;]]><?pi ignore?></text></navLabel>
                  <content src="ch1.xhtml"/>
                </navPoint>
                <!-- </navMap> -->
                <navPoint id="np2" playOrder="2">
                  <navLabel><text>Part <!-- comment --> 2 &amp; Beyond</text></navLabel>
                  <content src="ch2.xhtml#top"/>
                </navPoint>
              </navMap>
              <pageList>
                <!-- <pageTarget id="p0" value="0"><navLabel><text>0</text></navLabel><content src="ch1.xhtml"/></pageTarget> -->
                <pageTarget id="p1" type="normal" value="1">
                  <navLabel><text><![CDATA[i &amp; ii]]></text></navLabel>
                  <content src="ch1.xhtml#p1"/>
                </pageTarget>
              </pageList>
            </ncx>
        """.trimIndent()
        val epub = buildEpub(
            mapOf(
                "META-INF/container.xml" to utf8(containerXml),
                "OEBPS/content.opf" to utf8(opf),
                "OEBPS/toc.ncx" to utf8(ncx),
                "OEBPS/ch1.xhtml" to utf8("<html><body><p>One</p></body></html>"),
                "OEBPS/ch2.xhtml" to utf8("<html><body><p>Two</p></body></html>"),
            )
        )
        val meta = EpubStreamingParser.parsePackage(epub)
        assertEquals(listOf("Part 1: &lt;Alpha&gt;", "Part 2 & Beyond"), meta.toc.map { it.title })
        assertEquals(listOf(0, 1), meta.toc.map { it.spineIndex })
        assertEquals(listOf("i &amp; ii"), meta.pageList.map { it.label })
        assertEquals(listOf("p1"), meta.pageList.map { it.fragment })
    }
}
