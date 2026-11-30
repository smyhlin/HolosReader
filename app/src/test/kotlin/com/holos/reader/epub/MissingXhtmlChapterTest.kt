package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MissingXhtmlChapterTest {

    @Test
    fun `missing spine xhtml is distinguished from a valid empty chapter`() {
        val epub = File.createTempFile("holos-missing-xhtml-", ".epub")
        try {
            ZipOutputStream(epub.outputStream()).use { zos ->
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
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Missing XHTML Fixture</dc:title></metadata>
                      <manifest>
                        <item id="c0" href="ch0.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c1" href="ch1_empty.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c2" href="ch2_missing.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="c0"/><itemref idref="c1"/><itemref idref="c2"/>
                      </spine>
                    </package>""".trimIndent(),
                )
                put("OEBPS/ch0.xhtml", "<html><body><p>Звичайний розділ із текстом.</p></body></html>")
                put("OEBPS/ch1_empty.xhtml", "<html><body></body></html>")
            }

            val pkg = EpubStreamingParser.parsePackage(epub)
            assertEquals(3, pkg.spine.size)
            ZipFile(epub).use { zip ->
                val ch0 = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[0])
                assertFalse(ch0.missingResource)
                assertEquals(1, ch0.blocks.size)

                val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[1])
                assertFalse("Valid empty chapter must not be flagged missing", ch1.missingResource)
                assertTrue(ch1.blocks.isEmpty())

                val ch2 = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[2])
                assertTrue("Missing XHTML entry must be flagged missingResource=true", ch2.missingResource)
                assertTrue(ch2.blocks.isEmpty())
            }
        } finally {
            epub.delete()
        }
    }
}
