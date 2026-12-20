package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubParserIssuesTest {

    // Issue #1: Ordered streaming XHTML parser preserves inter-element prose, inline images, and nested blocks
    @Test
    fun preservesInterElementProseAcrossSections() {
        val html = "<body>Intro<section>Before<p>Middle</p>After</section>Outro</body>"
        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html)
        assertEquals(listOf("Intro", "Before", "Middle", "After", "Outro"), blocks.map { it.text })
        assertEquals((0 until blocks.size).toList(), blocks.map { it.index })
    }

    @Test
    fun preservesInlineImageOrderBetweenTextSpans() {
        val html = "<body><p>Before<img src='pic.png' alt='cover'/>After</p></body>"
        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS")
        assertEquals(3, blocks.size)
        assertEquals(BlockType.PARAGRAPH, blocks[0].type)
        assertEquals("Before", blocks[0].text)
        assertEquals(BlockType.IMAGE, blocks[1].type)
        assertEquals("OEBPS/pic.png", blocks[1].imageEntryPath)
        assertEquals(BlockType.PARAGRAPH, blocks[2].type)
        assertEquals("After", blocks[2].text)
    }

    @Test
    fun splitsNestedBlockquoteParagraphsWithoutConcatenation() {
        val html = "<body><blockquote><p>One</p><p>Two</p></blockquote></body>"
        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html)
        assertEquals(2, blocks.size)
        assertEquals(BlockType.BLOCKQUOTE, blocks[0].type)
        assertEquals("One", blocks[0].text)
        assertEquals(BlockType.BLOCKQUOTE, blocks[1].type)
        assertEquals("Two", blocks[1].text)
    }

    // Issue #2: Per-chapter anchor map captures nested, section, empty, inline, image, and multiple anchors
    @Test
    fun resolvesNestedInlineSectionAndEmptyAnchors() {
        val html = """
            <body>
              <p>Intro</p>
              <section id="sec1">
                <a id="emptyA"></a>
                <p><a id="target"/>Target text</p>
              </section>
              <img id="fig1" src="img/map.png"/>
            </body>
        """.trimIndent()
        val parsed = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html, chapterDir = "text")
        assertEquals(3, parsed.blocks.size)
        assertEquals(1, parsed.anchorToBlock["sec1"])
        assertEquals(1, parsed.anchorToBlock["emptyA"])
        assertEquals(1, parsed.anchorToBlock["target"])
        assertEquals(2, parsed.anchorToBlock["fig1"])
    }

    // Issue #3: Surrogate-safe percent-decoding and raw '#' fragment splitting
    @Test
    fun decodeHrefPreservesEmojiPlusCyrillicAndMalformedEscapes() {
        assertEquals("📚 book.xhtml", EpubStreamingParser.decodeHref("📚%20book.xhtml"))
        assertEquals("c++ guide.xhtml", EpubStreamingParser.decodeHref("c++%20guide.xhtml"))
        assertEquals("розділ 1.xhtml", EpubStreamingParser.decodeHref("%D1%80%D0%BE%D0%B7%D0%B4%D1%96%D0%BB%201.xhtml"))
        assertEquals("bad%ZZname.xhtml", EpubStreamingParser.decodeHref("bad%ZZname.xhtml"))
    }

    @Test
    fun splitRawHrefKeepsEncodedHashInFilenameSeparateFromFragment() {
        val (path, frag) = EpubStreamingParser.splitRawHref("part%231.xhtml#sec%201")
        assertEquals("part#1.xhtml", path)
        assertEquals("sec 1", frag)
    }

    // Issue #6: Bounded image sizing constrains width, height, and total decoded pixel budget
    @Test
    fun boundedImageSizingCapsTallAndOversizedImages() {
        val tallSample = BoundedImageSizing.computeSampleSize(
            srcWidth = 800,
            srcHeight = 20_000,
            maxWidthPx = 1080,
            maxHeightPx = 4096,
            maxPixels = 4_000_000L,
        )
        assertTrue("Expected sampleSize >= 8 for 800x20000 tall image, got $tallSample", tallSample >= 8)
        assertTrue(20_000 / tallSample <= 4096)

        val giantSample = BoundedImageSizing.computeSampleSize(
            srcWidth = 10_000,
            srcHeight = 10_000,
            maxWidthPx = 2048,
            maxHeightPx = 4096,
            maxPixels = 4_000_000L,
        )
        val outW = (10_000L + giantSample - 1) / giantSample
        val outH = (10_000L + giantSample - 1) / giantSample
        assertTrue("Expected <= 4MP decoded, got ${outW * outH}", outW * outH <= 4_000_000L)
    }

    @Test
    fun r678_keepsAuthorCreditWhenAutIsSecondRoleAndPreserves662AndEpub2() {
        fun buildEpub(metadataInner: String): File {
            val tmp = File.createTempFile("r678_", ".epub")
            ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put(
                    "META-INF/container.xml",
                    """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
                )
                put(
                    "OEBPS/content.opf",
                    """<?xml version="1.0" encoding="utf-8"?>
                    <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
                      <metadata>
                        <dc:title>Tale</dc:title>
                        <dc:language>en</dc:language>
                        $metadataInner
                      </metadata>
                      <manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>""".trimIndent(),
                )
                put("OEBPS/ch1.xhtml", "<html><body><p>Once upon a time.</p></body></html>")
            }
            return tmp
        }

        val ariIllAut = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            """.trimIndent(),
        )
        val ariAutIll = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            """.trimIndent(),
        )
        val ariTrlAut = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">trl</meta>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            """.trimIndent(),
        )
        val ariIllAutWithSam = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            <dc:creator>Sam</dc:creator>
            """.trimIndent(),
        )
        val samFirstWithAriIllAut = buildEpub(
            """
            <dc:creator>Sam</dc:creator>
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            """.trimIndent(),
        )
        val ariAutIllWithSam = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            <dc:creator>Sam</dc:creator>
            """.trimIndent(),
        )
        val refinesBeforeCreator = buildEpub(
            """
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            <meta refines="#c" property="role" scheme="marc:relators">aut</meta>
            <dc:creator id="c">Ari Writer</dc:creator>
            <dc:creator>Sam</dc:creator>
            """.trimIndent(),
        )
        val illOnly = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            """.trimIndent(),
        )
        val illWithSam = buildEpub(
            """
            <dc:creator id="c">Ari Writer</dc:creator>
            <meta refines="#c" property="role" scheme="marc:relators">ill</meta>
            <dc:creator>Sam</dc:creator>
            """.trimIndent(),
        )
        val epub2IllOnly = buildEpub("""<dc:creator opf:role="ill">Ari Writer</dc:creator>""")
        val epub2IllWithSam = buildEpub(
            """
            <dc:creator opf:role="ill">Ari Writer</dc:creator>
            <dc:creator>Sam</dc:creator>
            """.trimIndent(),
        )
        val epub2TrlAndAut = buildEpub(
            """
            <dc:creator opf:role="trl">Other Person</dc:creator>
            <dc:creator opf:role="aut">Ari Writer</dc:creator>
            """.trimIndent(),
        )

        val all = listOf(
            ariIllAut, ariAutIll, ariTrlAut,
            ariIllAutWithSam, samFirstWithAriIllAut, ariAutIllWithSam, refinesBeforeCreator,
            illOnly, illWithSam, epub2IllOnly, epub2IllWithSam, epub2TrlAndAut,
        )
        try {
            val expectedCases = listOf(
                Triple("ill,aut", ariIllAut, "ill"),
                Triple("aut,ill", ariAutIll, "aut"),
                Triple("trl,aut", ariTrlAut, "trl"),
                Triple("ill,aut+Sam", ariIllAutWithSam, "ill"),
                Triple("Sam+ill,aut", samFirstWithAriIllAut, "ill"),
                Triple("aut,ill+Sam", ariAutIllWithSam, "aut"),
                Triple("refinesBefore+Sam", refinesBeforeCreator, "ill"),
            )
            for ((label, file, expectedPrimaryRole) in expectedCases) {
                val meta = EpubStreamingParser.parsePackage(file)
                assertEquals("$label author", "Ari Writer", meta.author)
                val ariEntries = meta.contributors.filter { it.name == "Ari Writer" }
                assertEquals("$label Ari credited once in contributors", 1, ariEntries.size)
                assertEquals("$label primary role retained", expectedPrimaryRole, ariEntries[0].role)

                // Mirror BookDatabase.kt storing meta.author in both author and importedAuthor
                val rec = BookRecord(
                    id = "b-$label",
                    title = meta.title,
                    author = meta.author,
                    fileName = file.name,
                    chapterCount = meta.spine.size,
                    importedTitle = meta.title,
                    importedAuthor = meta.author,
                )
                val hits = LibrarySortAndFilter.filterAndSort(listOf(rec), LibraryQuerySpec(searchQuery = "Ari"))
                assertEquals("$label library search hit for Ari", 1, hits.size)
            }

            // Preserve #662 and EPUB 2 role handling
            assertEquals("Невідомий автор", EpubStreamingParser.parsePackage(illOnly).author)
            assertEquals("Sam", EpubStreamingParser.parsePackage(illWithSam).author)
            assertEquals("Невідомий автор", EpubStreamingParser.parsePackage(epub2IllOnly).author)
            assertEquals("Sam", EpubStreamingParser.parsePackage(epub2IllWithSam).author)
            assertEquals("Ari Writer", EpubStreamingParser.parsePackage(epub2TrlAndAut).author)
        } finally {
            all.forEach { it.delete() }
        }
    }
}
