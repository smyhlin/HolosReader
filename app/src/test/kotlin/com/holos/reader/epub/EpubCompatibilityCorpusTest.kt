package com.holos.reader.epub

import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.SupertonicLanguageSplitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Deterministic synthetic EPUB 2.0.1 & EPUB 3.3 compatibility corpus (#183).
 *
 * Every row in `docs/epub-support-matrix.md` (`FIX-01`..`FIX-22`) maps 1-to-1 to a test here
 * and verifies Rendering/Navigation, Narration (TTS), and Accessibility behavior separately.
 */
class EpubCompatibilityCorpusTest {

    enum class SupportStatus(val wire: String) {
        SUPPORTED("supported"),
        PARTIAL("partial"),
        UNSUPPORTED("unsupported"),
        UNTESTED("untested"),
    }

    enum class FixtureKind(val label: String) {
        WELL_FORMED_EPUB2("well-formed EPUB 2.0.1"),
        WELL_FORMED_EPUB33("well-formed EPUB 3.3"),
        INTENTIONALLY_DAMAGED("intentionally damaged"),
        COMPONENT("component / locator"),
    }

    data class MatrixEntry(
        val fixtureId: String,
        val area: String,
        val kind: FixtureKind,
        val rendering: SupportStatus,
        val narration: SupportStatus,
        val accessibility: SupportStatus,
    )

    companion object {
        val CORPUS_MATRIX: List<MatrixEntry> = listOf(
            MatrixEntry("FIX-01", "OCF / OPF 2.0", FixtureKind.WELL_FORMED_EPUB2, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-02", "OPF 3.3", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-03", "Navigation (EPUB 2)", FixtureKind.WELL_FORMED_EPUB2, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-04", "Navigation (EPUB 3)", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-05", "XHTML & Reading Order", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-06", "Footnotes & Notes", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.PARTIAL, SupportStatus.PARTIAL, SupportStatus.PARTIAL),
            MatrixEntry("FIX-07", "Images & SVG", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.PARTIAL, SupportStatus.UNSUPPORTED, SupportStatus.PARTIAL),
            MatrixEntry("FIX-08", "Malformed / Recovery", FixtureKind.INTENTIONALLY_DAMAGED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-09", "Repeated href & occ", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-10", "Locators & Offsets", FixtureKind.COMPONENT, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-11", "Search & Reading Order", FixtureKind.COMPONENT, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-12", "Stripped / Unsupported", FixtureKind.INTENTIONALLY_DAMAGED, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED),
            MatrixEntry("FIX-13", "Multi-Rootfile & Fallbacks", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-14", "Package Metadata & DRM Diagnosis", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-15", "Structured Lists & Tables", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
            MatrixEntry("FIX-16", "Language & Bidi", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.PARTIAL, SupportStatus.PARTIAL, SupportStatus.PARTIAL),
            MatrixEntry("FIX-17", "Vertical / Ruby / CJK", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED),
            MatrixEntry("FIX-18", "CSS & Embedded Fonts", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.PARTIAL, SupportStatus.UNSUPPORTED, SupportStatus.PARTIAL),
            MatrixEntry("FIX-19", "Paginated Layout", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED),
            MatrixEntry("FIX-20", "Fixed Layout", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED),
            MatrixEntry("FIX-21", "Media & SMIL", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED, SupportStatus.UNSUPPORTED),
            MatrixEntry("FIX-22", "Accessibility Metadata", FixtureKind.WELL_FORMED_EPUB33, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED, SupportStatus.SUPPORTED),
        )
    }

    private object StrictEpubValidator {
        private fun newBuilder() = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()

        fun validateWellFormed(epubFile: File) {
            ZipFile(epubFile).use { zip ->
                val entries = zip.entries().toList()
                assertTrue("EPUB must not be empty", entries.isNotEmpty())
                val first = entries.first()
                assertEquals("First ZIP entry must be mimetype", "mimetype", first.name)
                assertEquals("mimetype must be STORED (uncompressed)", ZipEntry.STORED, first.method)
                assertTrue("mimetype extra field must be empty", first.extra == null || first.extra.isEmpty())
                val mimeText = zip.getInputStream(first).use { it.readBytes().toString(Charsets.US_ASCII) }
                assertEquals("application/epub+zip", mimeText)

                val containerEntry = zip.getEntry("META-INF/container.xml")
                assertNotNull("Missing META-INF/container.xml", containerEntry)
                val containerDoc = zip.getInputStream(containerEntry!!).use {
                    newBuilder().parse(ByteArrayInputStream(it.readBytes()))
                }
                assertEquals("container", containerDoc.documentElement.localName)
                assertEquals("urn:oasis:names:tc:opendocument:xmlns:container", containerDoc.documentElement.namespaceURI)
                val rootfiles = containerDoc.getElementsByTagNameNS("urn:oasis:names:tc:opendocument:xmlns:container", "rootfile")
                assertTrue("container.xml must declare at least one rootfile", rootfiles.length >= 1)

                var opfPath: String? = null
                for (i in 0 until rootfiles.length) {
                    val el = rootfiles.item(i) as Element
                    if (el.getAttribute("media-type") == "application/oebps-package+xml") {
                        val candidate = el.getAttribute("full-path")
                        if (candidate.isNotBlank() && zip.getEntry(candidate) != null) {
                            opfPath = candidate
                            break
                        }
                    }
                }
                assertNotNull("container.xml must reference an existing OPF rootfile", opfPath)

                val opfEntry = zip.getEntry(opfPath!!)
                assertNotNull("Selected OPF missing: $opfPath", opfEntry)
                val opfDoc = zip.getInputStream(opfEntry!!).use {
                    newBuilder().parse(ByteArrayInputStream(it.readBytes()))
                }
                val pkg = opfDoc.documentElement
                assertEquals("package", pkg.localName)
                assertEquals("http://www.idpf.org/2007/opf", pkg.namespaceURI)
                val version = pkg.getAttribute("version")
                assertTrue("OPF version must be 2.0, 3.0, or 3.3 (was '$version')", version in setOf("2.0", "3.0", "3.3"))

                val titles = opfDoc.getElementsByTagNameNS("http://purl.org/dc/elements/1.1/", "title")
                assertTrue("OPF metadata must contain at least one dc:title", titles.length >= 1)
                assertTrue("dc:title must be non-blank", titles.item(0).textContent.trim().isNotEmpty())

                val opfDir = opfPath.substringBeforeLast('/', "")
                val manifestItems = opfDoc.getElementsByTagNameNS("http://www.idpf.org/2007/opf", "item")
                assertTrue("OPF manifest must not be empty", manifestItems.length >= 1)

                val manifestById = HashMap<String, Pair<String, String>>()
                var navPath: String? = null
                for (i in 0 until manifestItems.length) {
                    val item = manifestItems.item(i) as Element
                    val id = item.getAttribute("id")
                    val href = item.getAttribute("href")
                    val mediaType = item.getAttribute("media-type")
                    val props = item.getAttribute("properties").split(Regex("\\s+")).filter { it.isNotEmpty() }
                    assertTrue("Manifest item id must be non-blank", id.isNotBlank())
                    assertFalse("Duplicate manifest item id '$id'", manifestById.containsKey(id))
                    assertTrue("Manifest item '$id' href must be non-blank", href.isNotBlank())
                    val decodedHref = URLDecoder.decode(href, "UTF-8")
                    val resolved = if (opfDir.isEmpty()) decodedHref else "$opfDir/$decodedHref"
                    assertNotNull("Manifest item '$id' target missing from ZIP: $resolved", zip.getEntry(resolved))
                    manifestById[id] = resolved to mediaType
                    if ("nav" in props) navPath = resolved
                }

                if (version.startsWith("3.")) {
                    assertNotNull("EPUB 3.x package must declare a manifest item with properties=\"nav\"", navPath)
                    val navDoc = zip.getInputStream(zip.getEntry(navPath!!)!!).use {
                        newBuilder().parse(ByteArrayInputStream(it.readBytes()))
                    }
                    assertEquals("html", navDoc.documentElement.localName)
                }

                val spineRefs = opfDoc.getElementsByTagNameNS("http://www.idpf.org/2007/opf", "itemref")
                assertTrue("OPF spine must contain at least one itemref", spineRefs.length >= 1)
                for (i in 0 until spineRefs.length) {
                    val ref = spineRefs.item(i) as Element
                    val idref = ref.getAttribute("idref")
                    val target = manifestById[idref]
                    assertNotNull("Spine itemref '$idref' not found in manifest", target)
                    val (resolvedPath, mediaType) = target!!
                    if (mediaType == "application/xhtml+xml") {
                        zip.getInputStream(zip.getEntry(resolvedPath)!!).use {
                            newBuilder().parse(ByteArrayInputStream(it.readBytes()))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun matrixDocReferencesEveryCorpusFixtureIdWithExactStatusesAndNoNaRows() {
        val matrixFile = listOf(
            File("docs/epub-support-matrix.md"),
            File("../docs/epub-support-matrix.md"),
        ).firstOrNull { it.exists() }
        assertNotNull("Expected docs/epub-support-matrix.md to exist in repo", matrixFile)
        val doc = matrixFile!!.readText(Charsets.UTF_8)
        assertTrue(doc.contains("Matrix Version"))
        assertTrue(doc.contains("`untested`"))
        assertTrue(doc.contains("Well-Formed EPUB"))
        assertTrue(doc.contains("Intentionally Damaged"))
        assertFalse(
            "docs/epub-support-matrix.md must not leave any `N/A` fixture rows",
            doc.lines().any { it.trimStart().startsWith("| `N/A` |") },
        )

        for (entry in CORPUS_MATRIX) {
            val row = doc.lines().firstOrNull { it.trimStart().startsWith("| `${entry.fixtureId}` |") }
            assertNotNull("Missing row for ${entry.fixtureId} in docs/epub-support-matrix.md", row)
            val cols = row!!.split("|").map { it.trim() }.filter { it.isNotEmpty() }
            assertTrue("Expected >= 7 columns for ${entry.fixtureId}, got ${cols.size}: $row", cols.size >= 7)
            assertEquals("Rendering status mismatch for ${entry.fixtureId}", "`${entry.rendering.wire}`", cols[3])
            assertEquals("Narration status mismatch for ${entry.fixtureId}", "`${entry.narration.wire}`", cols[4])
            assertEquals("Accessibility status mismatch for ${entry.fixtureId}", "`${entry.accessibility.wire}`", cols[5])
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
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix01-epub2</dc:identifier>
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
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent(),
                "OPS/images/cover page.jpg" to "JPEG",
                "OPS/text/розділ 1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Вступ</h1><p>Перший рядок тексту.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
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
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix02-epub33</dc:identifier>
                        <dc:title>EPUB 3.3 Spec Fixture</dc:title>
                        <dc:creator>Holos QA</dc:creator>
                        <dc:language>en</dc:language>
                        <meta property="dcterms:modified">2026-12-01T00:00:00Z</meta>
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
                "EPUB/content/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Chapter One</h1><p>Linear body text.</p></body></html>""",
                "EPUB/content/notes.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h2>Endnotes</h2><p>Non-linear reference.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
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
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix03-ncx</dc:identifier>
                        <dc:title>NCX Book</dc:title>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx"><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="utf-8"?>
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
                "OEBPS/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1 id="s1">Section 1.1</h1><p>Body.</p></body></html>""",
            ),
        )
        val withoutNavOrNcx = buildSyntheticEpub(
            "fix03-fallback",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix03-fb</dc:identifier>
                        <dc:title>Fallback Book</dc:title>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>First</p></body></html>""",
                "OEBPS/ch2.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Second</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(withNcx)
            StrictEpubValidator.validateWellFormed(withoutNavOrNcx)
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
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix04-nav</dc:identifier>
                        <dc:title>Nav 3</dc:title>
                        <dc:language>uk</dc:language>
                        <meta property="dcterms:modified">2026-12-01T00:00:00Z</meta>
                      </metadata>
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
                "OEBPS/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1 id="pg1">Розділ 1</h1><h2 id="sub1">Підрозділ 1.1</h2><p>Текст.</p></body></html>""",
                "OEBPS/ch2.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1 id="pg5">Розділ 2</h1><p>Кінець.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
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
            <html xmlns="http://www.w3.org/1999/xhtml"><body>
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

        val epub = buildSimpleEpub33(
            "fix05-xhtml",
            title = "XHTML Blocks",
            lang = "uk",
            chapterXhtml = html,
            extraFiles = mapOf("OEBPS/chart.png" to "PNG"),
            extraManifest = """<item id="img1" href="chart.png" media-type="image/png"/>""",
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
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

            val spokenIds = NarrationPlan.spokenBlockIds(blocks).toSet()
            assertFalse(blocks.first { it.type == BlockType.HR }.index in spokenIds)
            assertFalse(blocks.first { it.type == BlockType.IMAGE }.index in spokenIds)
            assertFalse(blocks.first { it.text == "* * *" }.index in spokenIds)
            assertTrue(blocks.first { it.type == BlockType.CAPTION }.index in spokenIds)
            assertTrue(blocks[0].index in spokenIds)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun fix06_footnotesNoteRefsBacklinksCrossDocPartialLimitAndTtsFiltering() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
              <p>Основне речення<a id="r1" epub:type="noteref" href="#fn1">[1]</a>, зовнішня<a epub:type="noteref" href="notes.xhtml#en1">[2]</a> і відсутня<a epub:type="noteref" href="#fn404">[3]</a>.</p>
              <aside id="fn1" epub:type="footnote"><p>Пояснення до речення. <a href="#r1">↩</a></p></aside>
            </body></html>
        """.trimIndent()
        val notesXhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
              <aside id="en1" epub:type="endnote"><p>Кінцева примітка в іншому документі.</p></aside>
            </body></html>
        """.trimIndent()
        val epub = buildSyntheticEpub(
            "fix06-footnotes",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix06-notes</dc:identifier>
                        <dc:title>Notes Fixture</dc:title>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="n1" href="notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/><itemref idref="n1" linear="no"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Ch 1</a></li></ol></nav></body></html>""",
                "OEBPS/ch1.xhtml" to xhtml,
                "OEBPS/notes.xhtml" to notesXhtml,
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val blocks = EpubStreamingParser.parseHtmlToRichBlocks(xhtml)
            assertTrue(blocks.any { it.type == BlockType.PARAGRAPH && it.text.contains("Основне речення") })
            assertTrue(blocks.any { it.type == BlockType.FOOTNOTE && it.text.contains("Пояснення до речення.") })

            val refs = PublisherNoteExtractor.extractNoteRefs(xhtml)
            val targets = PublisherNoteExtractor.extractNoteTargets(xhtml)
            assertEquals(3, refs.size)
            val sameDocResolved = PublisherNoteExtractor.resolveNote(refs[0], targets)
            assertNotNull(sameDocResolved)
            assertEquals("r1", sameDocResolved!!.backlinkFragment)
            assertNull(PublisherNoteExtractor.resolveNote(refs[1], targets))
            assertNull(PublisherNoteExtractor.resolveNote(refs[2], targets))

            val defaultQueue = PublisherNoteExtractor.filterSpeakableBlocks(blocks, includeFootnotesInQueue = false)
            assertEquals(1, defaultQueue.size)
            assertEquals(BlockType.PARAGRAPH, defaultQueue[0].type)

            val notesOnly = EpubStreamingParser.parseHtmlToRichBlocks(notesXhtml)
            assertEquals(1, PublisherNoteExtractor.filterSpeakableBlocks(notesOnly, includeFootnotesInQueue = false).size)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun fix07_imagesAltEmptyAltSvgWrappersAndBoundedSizing() {
        val html = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:xlink="http://www.w3.org/1999/xlink"><body>
              <p>До<img src="img/photo.jpg" alt="Гірський краєвид"/>Після</p>
              <img src="img/ornament.png" alt=""/>
              <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 600 800"><image xlink:href="img/svg_cover.png"/></svg>
              <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 300"><image href="img/svg_modern.webp" alt="Схема SVG"/></svg>
              <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100"><path d="M0 0 L100 100"/></svg>
            </body></html>
        """.trimIndent()
        val epub = buildSimpleEpub33(
            "fix07-images",
            title = "Images Fixture",
            lang = "uk",
            chapterXhtml = html,
            extraFiles = mapOf(
                "OEBPS/img/photo.jpg" to "JPG",
                "OEBPS/img/ornament.png" to "PNG",
                "OEBPS/img/svg_cover.png" to "PNG",
                "OEBPS/img/svg_modern.webp" to "WEBP",
            ),
            extraManifest = """
                <item id="i1" href="img/photo.jpg" media-type="image/jpeg"/>
                <item id="i2" href="img/ornament.png" media-type="image/png"/>
                <item id="i3" href="img/svg_cover.png" media-type="image/png"/>
                <item id="i4" href="img/svg_modern.webp" media-type="image/webp"/>
            """.trimIndent(),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            val imageBlocks = blocks.filter { it.type == BlockType.IMAGE }
            assertEquals(4, imageBlocks.size)
            assertEquals("OEBPS/img/photo.jpg", imageBlocks[0].imageEntryPath)
            assertEquals("Гірський краєвид", imageBlocks[0].text)
            assertEquals("OEBPS/img/ornament.png", imageBlocks[1].imageEntryPath)
            assertEquals("", imageBlocks[1].text)
            assertEquals("OEBPS/img/svg_cover.png", imageBlocks[2].imageEntryPath)
            assertEquals("OEBPS/img/svg_modern.webp", imageBlocks[3].imageEntryPath)
            assertEquals("Схема SVG", imageBlocks[3].text)
            assertEquals("До", blocks[0].text)
            assertEquals(BlockType.IMAGE, blocks[1].type)
            assertEquals("Після", blocks[2].text)
            assertTrue(imageBlocks.none { it.isSpeakable })
            assertEquals(listOf(0, 2), NarrationPlan.spokenBlockIds(blocks))

            val sample = BoundedImageSizing.computeSampleSize(srcWidth = 6000, srcHeight = 8000, maxWidthPx = 1080, maxHeightPx = 3240)
            assertTrue(sample >= 4)
            val outPx = (6000L / sample) * (8000L / sample)
            assertTrue("Decoded pixels $outPx must be <= 4MP", outPx <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun fix08_malformedMissingAndEmptyRecovery() {
        val noContainer = buildSyntheticEpub("fix08-no-container", mapOf("OEBPS/ch1.xhtml" to "<p>Hi</p>"))
        try {
            var threw = false
            try { EpubStreamingParser.parsePackage(noContainer) } catch (_: IllegalArgumentException) { threw = true }
            assertTrue("Missing container.xml must throw IllegalArgumentException", threw)
        } finally { noContainer.delete() }

        val noOpf = buildSyntheticEpub("fix08-no-opf", mapOf("META-INF/container.xml" to containerXml("OEBPS/missing.opf")))
        try {
            var threw = false
            try { EpubStreamingParser.parsePackage(noOpf) } catch (_: IllegalArgumentException) { threw = true }
            assertTrue("Missing OPF must throw IllegalArgumentException", threw)
        } finally { noOpf.delete() }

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
                      <spine><itemref idref="missing"/><itemref idref="empty"/><itemref idref="broken"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/empty.xhtml" to "<html><body>   </body></html>",
                "OEBPS/bad%ZZ.xhtml" to "<html><body><p>Незакритий абзац <b>жирний<p>Наступний абзац</body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(recoverable)
            assertEquals(3, meta.spine.size)
            val missingChapter = parseChapter(recoverable, meta.spine[0])
            assertTrue(missingChapter.missingResource)
            assertTrue(missingChapter.blocks.isEmpty())

            val emptyChapter = parseChapter(recoverable, meta.spine[1])
            assertFalse(emptyChapter.missingResource)
            assertTrue(emptyChapter.blocks.isEmpty())
            assertTrue(NarrationPlan.spokenBlockIds(emptyChapter.blocks).isEmpty())

            val brokenBlocks = EpubStreamingParser.parseChapterBlocks(recoverable, meta.spine[2])
            assertEquals(2, brokenBlocks.size)
            assertTrue(brokenBlocks[0].text.contains("Незакритий абзац"))
            assertEquals("Наступний абзац", brokenBlocks[1].text)
            assertEquals(listOf(0, 1), NarrationPlan.spokenBlockIds(brokenBlocks))
        } finally { recoverable.delete() }
    }

    @Test
    fun fix09_repeatedHrefWithAndWithoutOccDisambiguation() {
        val epub = buildSyntheticEpub(
            "fix09-repeated-href",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix09-occ</dc:identifier>
                        <dc:title>Repeated Href</dc:title>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c0" href="repeat.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c1" href="middle.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c0"/><itemref idref="c1"/><itemref idref="c0"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="repeat.xhtml">Repeat</a></li></ol></nav></body></html>""",
                "OEBPS/repeat.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Повторюваний розділ тексту.</p></body></html>""",
                "OEBPS/middle.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Середній розділ.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val spine = meta.spine
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, spine[0])

            val locFirst = PublicationLocatorResolver.capture("book-1", "sha-1", spine, 0, blocks, 0, 0, 12)
            val locSecond = PublicationLocatorResolver.capture("book-1", "sha-1", spine, 2, blocks, 0, 0, 12)
            assertEquals(0, locFirst.hrefOccurrence)
            assertEquals(1, locSecond.hrefOccurrence)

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

            val legacyJson = """{"v":1,"pub":"book-1","si":0,"href":"OEBPS/repeat.xhtml","bi":0,"s":0,"e":12,"q":"Повторюваний"}"""
            val parsedLegacy = PublicationLocator.fromJson(legacyJson)!!
            assertEquals(0, parsedLegacy.hrefOccurrence)
            val resLegacy = PublicationLocatorResolver.resolve(parsedLegacy, "book-1", "sha-1", shiftedSpine) { blocks }
            assertTrue(resLegacy is LocatorResolution.Relocated && resLegacy.spineIndex == 1)
        } finally { epub.delete() }
    }

    @Test
    fun fix10_offsetsSurrogatesCombiningMarksAndRelocationOutcomes() {
        val text = "Кни\u0301га 📚 про наголоси"
        val acuteIdx = text.indexOf('\u0301')
        assertTrue(acuteIdx > 0)
        assertEquals(acuteIdx - 1, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, acuteIdx, expandForward = false))
        assertEquals(acuteIdx + 1, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, acuteIdx, expandForward = true))

        val emojiIdx = text.indexOf("\uD83D\uDCDA")
        assertTrue(emojiIdx >= 0)
        assertEquals(emojiIdx, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, emojiIdx + 1, expandForward = false))
        assertEquals(emojiIdx + 2, PublicationLocatorResolver.clampToSafeUtf16Boundary(text, emojiIdx + 1, expandForward = true))

        val spine = listOf(SpineItem(0, "c1", "OEBPS/ch1.xhtml", "application/xhtml+xml"))
        val origBlocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Вступний абзац.", anchorId = "p0"),
            ReaderBlock(1, BlockType.PARAGRAPH, "Слово зустрічається тут.", anchorId = "target-anchor"),
        )
        val captured = PublicationLocatorResolver.capture("b1", "sha", spine, 0, origBlocks, 1, 0, 5)
        assertEquals(captured, PublicationLocator.fromJson(captured.toJson()))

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
        assertTrue(BookSearchNormalizer.findAllMatches("ганок", "ґанок").isEmpty())
        assertTrue(BookSearchNormalizer.findAllMatches("синій", "сіній").isEmpty())
    }

    @Test
    fun fix12_strippedAndUnsupportedConstructsBehaveDeterministically() {
        val epub = buildSyntheticEpub(
            "fix12-unsupported",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "META-INF/encryption.xml" to """
                    <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                                xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                      <enc:EncryptedData>
                        <enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/>
                        <enc:CipherData><enc:CipherReference URI="OEBPS/ch1.xhtml"/></enc:CipherData>
                      </enc:EncryptedData>
                    </encryption>
                """.trimIndent(),
                "OEBPS/content.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Unsupported Mix</dc:title></metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="svgdoc" href="vector.svg" media-type="image/svg+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/><itemref idref="svgdoc"/></spine>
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
            assertTrue(meta.diagnostics.hasEncryptionXml)
            assertEquals(listOf("OEBPS/ch1.xhtml"), meta.diagnostics.drmProtectedEntries)

            val ch1Blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertFalse(ch1Blocks.any { it.text.contains("hidden") || it.text.contains("alert") })
            assertEquals(listOf("x=1", "Видимий текст."), ch1Blocks.map { it.text })
            assertTrue(ch1Blocks.last().index in NarrationPlan.spokenBlockIds(ch1Blocks))

            val svgBlocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[1])
            assertEquals(1, svgBlocks.size)
            assertEquals(BlockType.IMAGE, svgBlocks[0].type)
            assertEquals("OEBPS/vector.svg", svgBlocks[0].imageEntryPath)
            assertTrue(NarrationPlan.spokenBlockIds(svgBlocks).isEmpty())
        } finally { epub.delete() }
    }

    @Test
    fun fix13_multiRootfileSelectionAndManifestFallbackChains() {
        val epub = buildSyntheticEpub(
            "fix13-multi-rootfile-fallback",
            mapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/primary.opf" media-type="application/oebps-package+xml"/>
                        <rootfile full-path="ALT/secondary.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent(),
                "OEBPS/primary.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix13</dc:identifier>
                        <dc:title>Primary Fallback Book</dc:title>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="alien" href="doc.xbin" media-type="application/x-custom" fallback="fb_xhtml"/>
                        <item id="fb_xhtml" href="fallback.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="alien"/></spine>
                    </package>
                """.trimIndent(),
                "ALT/secondary.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid2">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid2">urn:uuid:fix13-alt</dc:identifier>
                        <dc:title>Secondary Rendition</dc:title>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav2" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c2" href="alt.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c2"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="fallback.xhtml">Fallback</a></li></ol></nav></body></html>""",
                "OEBPS/doc.xbin" to "BINARY",
                "OEBPS/fallback.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Резервний XHTML вміст.</p></body></html>""",
                "ALT/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="alt.xhtml">Alt</a></li></ol></nav></body></html>""",
                "ALT/alt.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Alt</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("OEBPS/primary.opf", meta.diagnostics.selectedRootfile)
            assertEquals(listOf("OEBPS/primary.opf", "ALT/secondary.opf"), meta.diagnostics.renditionRootfiles)
            assertEquals("OEBPS/fallback.xhtml", meta.spine[0].href)
            assertEquals("fb_xhtml", meta.diagnostics.fallbackResolutions["alien"])
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(listOf("Резервний XHTML вміст."), blocks.map { it.text })
            assertEquals(listOf(0), NarrationPlan.spokenBlockIds(blocks))
        } finally { epub.delete() }
    }

    @Test
    fun fix14_packageMetadataRefinesCollectionsAndDrmVsFontObfuscation() {
        val epub = buildSyntheticEpub(
            "fix14-metadata-drm",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "META-INF/encryption.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                                xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                      <enc:EncryptedData>
                        <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
                        <enc:CipherData><enc:CipherReference URI="OEBPS/fonts/book.ttf"/></enc:CipherData>
                      </enc:EncryptedData>
                    </encryption>
                """.trimIndent(),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:isbn:9780000000002</dc:identifier>
                        <dc:title id="t-sub">Підзаголовок видання</dc:title>
                        <dc:title id="t-main">Головна назва</dc:title>
                        <meta refines="#t-main" property="title-type">main</meta>
                        <dc:creator id="c1">Автор Перший</dc:creator>
                        <meta refines="#c1" property="role">aut</meta>
                        <dc:language>uk</dc:language>
                        <dc:language>en</dc:language>
                        <meta id="col1" property="belongs-to-collection">Цикл Хронік</meta>
                        <meta refines="#col1" property="collection-type">series</meta>
                        <meta refines="#col1" property="group-position">2</meta>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="font1" href="fonts/book.ttf" media-type="font/ttf"/>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Розділ 1</a></li></ol></nav></body></html>""",
                "OEBPS/fonts/book.ttf" to "OBFUSCATED_FONT_BYTES",
                "OEBPS/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Текст видання.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("Головна назва", meta.title)
            assertEquals(listOf("Підзаголовок видання"), meta.alternateTitles)
            assertEquals("urn:isbn:9780000000002", meta.uniqueIdentifier)
            assertEquals(listOf("uk", "en"), meta.languages)
            assertEquals("Цикл Хронік", meta.seriesName)
            assertEquals(2.0, meta.seriesIndex ?: -1.0, 0.001)
            assertTrue(meta.diagnostics.hasEncryptionXml)
            assertTrue(meta.diagnostics.drmProtectedEntries.isEmpty())
        } finally { epub.delete() }
    }

    @Test
    fun fix15_structuredNestedListsAndTableCaptionsHeaders() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml"><body>
              <ol start="3">
                <li>Третій пункт
                  <ul><li>Вкладений підпункт</li></ul>
                </li>
                <li value="7">Сьомий пункт</li>
              </ol>
              <table>
                <caption>Таблиця порівняння</caption>
                <thead><tr><th>Параметр</th><th>Значення</th></tr></thead>
                <tbody><tr><td>Швидкість</td><td>1.2x</td></tr></tbody>
              </table>
            </body></html>
        """.trimIndent()
        val epub = buildSimpleEpub33("fix15-lists-tables", "Lists and Tables", "uk", xhtml)
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            val listBlocks = blocks.filter { it.type == BlockType.LIST_ITEM }
            assertEquals(3, listBlocks.size)
            assertTrue(listBlocks[0].text.startsWith("3."))
            assertTrue(listBlocks[1].listDepth >= 1)
            assertTrue(listBlocks[2].text.startsWith("7."))
            assertTrue(blocks.any { it.type == BlockType.CAPTION && it.text == "Таблиця порівняння" })
            assertTrue(blocks.any { it.type == BlockType.TABLE_ROW && it.isTableHeader && it.text.contains("Параметр") })
            assertTrue(blocks.any { it.type == BlockType.TABLE_ROW && !it.isTableHeader && it.text.contains("1.2x") })
            assertEquals(blocks.map { it.index }, NarrationPlan.spokenBlockIds(blocks))
        } finally { epub.delete() }
    }

    @Test
    fun fix16_languageInheritanceBidiDirectionAndCrossLanguageTtsRouting() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="uk" lang="uk"><body>
              <p>Привіт <span xml:lang="en" lang="en">Open World</span> і <span xml:lang="he" lang="he">שלום</span> 2026.</p>
              <p xml:lang="ar" lang="ar" dir="rtl">مرحبا بالعالم 123</p>
            </body></html>
        """.trimIndent()
        val epub = buildSimpleEpub33("fix16-lang-bidi", "Bidi and Lang", "uk", xhtml)
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val chapter = parseChapter(epub, meta.spine[0])
            assertEquals("uk", chapter.documentLang)
            assertEquals(2, chapter.blocks.size)

            val mixedBlock = chapter.blocks[0]
            assertEquals("uk", mixedBlock.lang)
            assertTrue("Expected inline en langSpan", mixedBlock.langSpans.any { it.lang == "en" })
            assertTrue("Expected inline he langSpan", mixedBlock.langSpans.any { it.lang == "he" })

            val rtlBlock = chapter.blocks[1]
            assertEquals("ar", rtlBlock.lang)
            assertEquals(TextDirectionHint.RTL, rtlBlock.dir)

            val mixedSpans = SupertonicLanguageSplitter.splitWithMarkup(
                text = mixedBlock.text,
                blockLang = mixedBlock.lang,
                inlineLangSpans = mixedBlock.langSpans,
                bookLang = meta.language,
            )
            assertTrue(mixedSpans.any { it.lang == "en" && it.text.contains("Open World") })
            assertTrue("Unsupported Supertonic language 'he' must fall back safely", mixedSpans.none { it.lang == "he" })

            val rtlSpans = SupertonicLanguageSplitter.splitWithMarkup(
                text = rtlBlock.text,
                blockLang = rtlBlock.lang,
                bookLang = meta.language,
            )
            assertTrue(rtlSpans.any { it.lang == "ar" })
        } finally { epub.delete() }
    }

    @Test
    fun fix17_verticalWritingModeAndRubyAnnotationsFlattenDeterministically() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="ja" lang="ja">
              <head><style>body { writing-mode: vertical-rl; }</style></head>
              <body><p><ruby>漢字<rt>かんじ</rt></ruby>のテスト。</p></body>
            </html>
        """.trimIndent()
        val epub = buildSimpleEpub33("fix17-vertical-ruby", "Vertical Ruby", "ja", xhtml)
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(1, blocks.size)
            assertFalse(blocks[0].text.contains("vertical-rl"))
            assertTrue(blocks[0].text.contains("漢字"))
            assertTrue(blocks[0].rubySpans.any { it.rubyText == "かんじ" })
        } finally { epub.delete() }
    }

    @Test
    fun fix18_cssStrippingAndEmbeddedFontWithObfuscationBoundary() {
        val xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head>
                <link rel="stylesheet" type="text/css" href="styles/main.css"/>
                <style>.dropcap { font-size: 3em; hyphens: auto; }</style>
              </head>
              <body>
                <p class="dropcap">Перший рядок поезії.</p>
                <pre>  Збережений   відступ</pre>
              </body>
            </html>
        """.trimIndent()
        val epub = buildSimpleEpub33(
            "fix18-css-fonts",
            title = "CSS and Fonts",
            lang = "uk",
            chapterXhtml = xhtml,
            extraFiles = mapOf(
                "OEBPS/styles/main.css" to "body { font-family: 'BookSerif', serif; }",
                "OEBPS/fonts/BookSerif.ttf" to "TTF_PLACEHOLDER_BYTES",
            ),
            extraManifest = """
                <item id="css1" href="styles/main.css" media-type="text/css"/>
                <item id="f1" href="fonts/BookSerif.ttf" media-type="font/ttf"/>
            """.trimIndent(),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertFalse(blocks.any { it.text.contains("dropcap") || it.text.contains("hyphens") })
            assertTrue(blocks.any { it.text.contains("Перший рядок поезії.") })
            assertTrue(blocks.any { it.text.contains("Збережений") })
            assertEquals(blocks.map { it.index }, NarrationPlan.spokenBlockIds(blocks))
        } finally { epub.delete() }
    }

    @Test
    fun fix19_paginatedLayoutAndRtlPageProgressionDirectionAreReflowOnly() {
        val epub = buildSyntheticEpub(
            "fix19-paginated-rtl",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix19-paginated</dc:identifier>
                        <dc:title>RTL Progression Book</dc:title>
                        <dc:language>ar</dc:language>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine page-progression-direction="rtl"><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol><li><a href="ch1.xhtml">الفصل ١</a></li></ol></nav>
                      <nav epub:type="page-list"><ol><li><a href="ch1.xhtml#p1">1</a></li></ol></nav>
                    </body></html>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" dir="rtl"><body><p id="p1">نص عربي تجريبي.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(listOf("1"), meta.pageList.map { it.label })
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(1, blocks.size)
            assertEquals(TextDirectionHint.RTL, blocks[0].dir)
        } finally { epub.delete() }
    }

    @Test
    fun fix20_fixedLayoutPrePaginatedMetadataOpensDeterministicallyAsReflowFallback() {
        val epub = buildSyntheticEpub(
            "fix20-fxl",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix20-fxl</dc:identifier>
                        <dc:title>Fixed Layout Sample</dc:title>
                        <dc:language>en</dc:language>
                        <meta property="rendition:layout">pre-paginated</meta>
                        <meta property="rendition:spread">landscape</meta>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="p1" href="page1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="p1" properties="page-spread-left"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="page1.xhtml">Page 1</a></li></ol></nav></body></html>""",
                "OEBPS/page1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                      <head><meta name="viewport" content="width=1200, height=1600"/></head>
                      <body><p style="position:absolute;left:100px;top:200px;">Positioned caption text.</p></body>
                    </html>
                """.trimIndent(),
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(1, meta.spine.size)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(listOf("Positioned caption text."), blocks.map { it.text })
            assertEquals(listOf(0), NarrationPlan.spokenBlockIds(blocks))
        } finally { epub.delete() }
    }

    @Test
    fun fix21_mediaOverlaysSmilAndEmbeddedAudioVideoFallbackToNativeTts() {
        val epub = buildSyntheticEpub(
            "fix21-media-smil",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix21-smil</dc:identifier>
                        <dc:title>SMIL Overlay Book</dc:title>
                        <dc:language>en</dc:language>
                        <meta property="media:duration" refines="#smil1">0:00:05</meta>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml" media-overlay="smil1"/>
                        <item id="smil1" href="ch1.smil" media-type="application/smil+xml"/>
                        <item id="aud1" href="audio/ch1.mp3" media-type="audio/mpeg"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Chapter 1</a></li></ol></nav></body></html>""",
                "OEBPS/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <p id="s1">Synchronized sentence one.</p>
                      <audio src="audio/ch1.mp3">Audio fallback text.</audio>
                    </body></html>
                """.trimIndent(),
                "OEBPS/ch1.smil" to """
                    <smil xmlns="http://www.w3.org/ns/SMIL" xmlns:epub="http://www.idpf.org/2007/ops" version="3.0">
                      <body><par id="p1"><text src="ch1.xhtml#s1"/><audio src="audio/ch1.mp3" clipBegin="0s" clipEnd="5s"/></par></body>
                    </smil>
                """.trimIndent(),
                "OEBPS/audio/ch1.mp3" to "MP3_PLACEHOLDER",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(1, meta.spine.size)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertTrue(blocks.any { it.text == "Synchronized sentence one." })
            assertTrue(NarrationPlan.spokenBlockIds(blocks).isNotEmpty())
        } finally { epub.delete() }
    }

    @Test
    fun fix22_epubAccessibility11MetadataParsingAndSurfacing() {
        val epub = buildSyntheticEpub(
            "fix22-a11y-metadata",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:fix22-a11y</dc:identifier>
                        <dc:title>Accessible Edition</dc:title>
                        <dc:language>uk</dc:language>
                        <meta property="schema:accessMode">textual</meta>
                        <meta property="schema:accessMode">visual</meta>
                        <meta property="schema:accessModeSufficient">textual</meta>
                        <meta property="schema:accessibilityFeature">structuralNavigation</meta>
                        <meta property="schema:accessibilityFeature">alternativeText</meta>
                        <meta property="schema:accessibilityHazard">none</meta>
                        <meta property="schema:accessibilitySummary">Повна текстова навігація та альтернативні підписи.</meta>
                        <meta property="dcterms:conformsTo">EPUB Accessibility 1.1 - WCAG 2.1 Level AA</meta>
                        <meta property="a11y:certifiedBy">Holos QA</meta>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Розділ 1</a></li></ol></nav></body></html>""",
                "OEBPS/ch1.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Розділ 1</h1><p>Доступний текст.</p></body></html>""",
            ),
        )
        try {
            StrictEpubValidator.validateWellFormed(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            val a11y = meta.accessibility
            assertTrue(a11y.hasAnyDeclaration)
            assertEquals(listOf("textual", "visual"), a11y.accessModes)
            assertEquals(listOf("textual"), a11y.accessModeSufficient)
            assertEquals(listOf("structuralNavigation", "alternativeText"), a11y.accessibilityFeatures)
            assertEquals(listOf("none"), a11y.accessibilityHazards)
            assertEquals("Повна текстова навігація та альтернативні підписи.", a11y.accessibilitySummary)
            assertEquals(listOf("EPUB Accessibility 1.1 - WCAG 2.1 Level AA"), a11y.conformsTo)
            assertEquals(listOf("Holos QA"), a11y.certifiedBy)
        } finally { epub.delete() }
    }

    @Test
    fun benchmarkSynthetic6000ChapterEpubParseAndRandomChapterAccess() {
        val chapterCount = 6_000
        val epub = File.createTempFile("bench-6000ch-", ".epub")
        try {
            val manifestSb = StringBuilder(chapterCount * 80)
            val spineSb = StringBuilder(chapterCount * 32)
            val navSb = StringBuilder(chapterCount * 64)
            manifestSb.append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
            for (i in 1..chapterCount) {
                manifestSb.append("""<item id="c$i" href="ch/c$i.xhtml" media-type="application/xhtml+xml"/>""").append('\n')
                spineSb.append("""<itemref idref="c$i"/>""").append('\n')
                navSb.append("""<li><a href="ch/c$i.xhtml">Chapter $i</a></li>""").append('\n')
            }
            val opf = """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:bench-6000</dc:identifier>
                    <dc:title>Synthetic 6000-Chapter Serial</dc:title>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>$manifestSb</manifest>
                  <spine>$spineSb</spine>
                </package>
            """.trimIndent()
            val nav = """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>$navSb</ol></nav></body></html>"""

            ZipOutputStream(epub.outputStream().buffered()).use { zos ->
                val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mime.size.toLong()
                    compressedSize = mime.size.toLong()
                    crc = CRC32().apply { update(mime) }.value
                })
                zos.write(mime)
                zos.closeEntry()
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("META-INF/container.xml", containerXml("OEBPS/package.opf"))
                put("OEBPS/package.opf", opf)
                put("OEBPS/nav.xhtml", nav)
                for (i in 1..chapterCount) {
                    put("OEBPS/ch/c$i.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Chapter $i</h1><p>Body paragraph for chapter $i in the 6,000-chapter serial benchmark.</p></body></html>""")
                }
            }

            val t0 = System.nanoTime()
            val meta = EpubStreamingParser.parsePackage(epub)
            val parsePackageMs = (System.nanoTime() - t0) / 1_000_000.0

            val t1 = System.nanoTime()
            val chFirst = parseChapter(epub, meta.spine[0])
            val chMid = parseChapter(epub, meta.spine[2_999])
            val chLast = parseChapter(epub, meta.spine[5_999])
            val randomReadMs = (System.nanoTime() - t1) / 1_000_000.0

            assertEquals(chapterCount, meta.spine.size)
            assertEquals(chapterCount, meta.toc.size)
            assertEquals("Chapter 1", chFirst.blocks[0].text)
            assertEquals("Chapter 3000", chMid.blocks[0].text)
            assertEquals("Chapter 6000", chLast.blocks[0].text)
            assertEquals(listOf(0, 1), NarrationPlan.spokenBlockIds(chLast.blocks))
            println("BENCH_6000CH epubBytes=${epub.length()} parsePackageMs=${"%.2f".format(parsePackageMs)} threeChapterReadMs=${"%.2f".format(randomReadMs)}")
        } finally { epub.delete() }
    }

    private fun parseChapter(epub: File, item: SpineItem): ParsedChapter =
        ZipFile(epub).use { EpubStreamingParser.parseChapterWithAnchors(it, item) }

    private fun containerXml(opfPath: String) = """
        <?xml version="1.0" encoding="utf-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private fun buildSimpleEpub33(
        prefix: String,
        title: String,
        lang: String,
        chapterXhtml: String,
        extraFiles: Map<String, String> = emptyMap(),
        extraManifest: String = "",
    ): File {
        val entries = LinkedHashMap<String, String>()
        entries["META-INF/container.xml"] = containerXml("OEBPS/package.opf")
        entries["OEBPS/package.opf"] = """
            <?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.3" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:$prefix</dc:identifier>
                <dc:title>$title</dc:title>
                <dc:language>$lang</dc:language>
                <meta property="dcterms:modified">2026-12-01T00:00:00Z</meta>
              </metadata>
              <manifest>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                $extraManifest
              </manifest>
              <spine><itemref idref="ch1"/></spine>
            </package>
        """.trimIndent().trimStart()
        entries["OEBPS/nav.xhtml"] = """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">$title</a></li></ol></nav></body></html>"""
        entries["OEBPS/ch1.xhtml"] = chapterXhtml
        entries.putAll(extraFiles)
        return buildSyntheticEpub(prefix, entries)
    }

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
