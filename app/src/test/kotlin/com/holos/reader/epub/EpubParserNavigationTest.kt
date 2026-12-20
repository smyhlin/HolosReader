package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubParserNavigationTest {

    @Test
    fun decodesWindows1251AndUtf16BomUkrainianText() {
        val sample = "Привіт, світе! Замок стоїть на горі."
        val cp1251Html = "<?xml version=\"1.0\" encoding=\"windows-1251\"?><html><body>$sample</body></html>"
        val decodedCp1251 = EpubStreamingParser.decodeTextBytes(cp1251Html.toByteArray(Charset.forName("windows-1251")))
        assertTrue(decodedCp1251.contains("Замок стоїть на горі."))

        val utf16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)
        val decodedUtf16 = EpubStreamingParser.decodeTextBytes(utf16Bytes)
        assertEquals(sample, decodedUtf16)
    }

    @Test
    fun skipsLandmarksNavAndPreservesFragmentsAndUnresolvedEntries() {
        val tmp = File.createTempFile("nav_test_", ".epub")
        try {
            ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, text: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(text.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put("META-INF/container.xml", """<container version="1.0"><rootfiles><rootfile full-path="OEBPS/package.opf"/></rootfiles></container>""")
                put("OEBPS/package.opf", """
                    <package version="3.0">
                      <metadata><dc:title>Test</dc:title><dc:creator>Author</dc:creator></metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent())
                put("OEBPS/nav.xhtml", """
                    <html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="landmarks"><ol><li><a href="ch1.xhtml">Wrong Landmark</a></li></ol></nav>
                      <nav epub:type="toc"><ol>
                        <li><a href="ch1.xhtml#sec2">Real Chapter</a></li>
                        <li><a href="missing.xhtml">Broken Link</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent())
                put("OEBPS/ch1.xhtml", "<html><body><p id=\"sec2\">Hello</p></body></html>")
            }

            val meta = EpubStreamingParser.parsePackage(tmp)
            assertEquals(2, meta.toc.size)
            assertEquals("Real Chapter", meta.toc[0].title)
            assertEquals(0, meta.toc[0].spineIndex)
            assertTrue(meta.toc[0].href.endsWith("#sec2"))
            assertEquals("Broken Link", meta.toc[1].title)
            assertEquals(-1, meta.toc[1].spineIndex)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun singlePassEntityDecodeDoesNotDoubleDecode() {
        assertEquals("&lt;script&gt;", EpubStreamingParser.decodeEntities("&amp;lt;script&amp;gt;"))
    }
    @Test
    fun mixedHeadingAndLeafDivProsePreservesOrderAndAnchors() {
        val html = """
            <html><body>
              <h1 id="ch1">Розділ 1</h1>
              <div id="p1">Перший абзац у div.</div>
              <p>Другий абзац у p.</p>
              <div id="p3">Третій абзац у div.</div>
            </body></html>
        """.trimIndent()
        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, "OEBPS")
        assertEquals(4, blocks.size)
        assertEquals("Розділ 1", blocks[0].text)
        assertEquals("ch1", blocks[0].anchorId)
        assertEquals("Перший абзац у div.", blocks[1].text)
        assertEquals("p1", blocks[1].anchorId)
        assertEquals("Другий абзац у p.", blocks[2].text)
        assertEquals("Третій абзац у div.", blocks[3].text)
        assertEquals("p3", blocks[3].anchorId)
    }

    @Test
    fun r557_parsePackageDecodesOpfTitleAuthorAndDescriptionOnce() {
        fun buildSyntheticEpub(rawTitle: String, rawAuthor: String, rawDesc: String = ""): java.io.File {
            val tmp = java.io.File.createTempFile("r557-", ".epub")
            java.util.zip.ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("META-INF/container.xml", """
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                """.trimIndent())
                put("OEBPS/content.opf", """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>$rawTitle</dc:title>
                        <dc:creator>$rawAuthor</dc:creator>
                        <dc:description>$rawDesc</dc:description>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent())
                put("OEBPS/ch1.xhtml", "<html><body><p>Hello</p></body></html>")
            }
            return tmp
        }

        val literalFile = buildSyntheticEpub("XML in &amp;lt;Tag&amp;gt;", "Example &amp;lt;Author&amp;gt;", "Desc &amp;amp; note")
        val angleFile = buildSyntheticEpub("XML in &lt;Tag&gt;", "Example &lt;Author&gt;", "Desc &amp; note")
        val ordinaryFile = buildSyntheticEpub("R&amp;D &lt;Guide&gt; &#x26; &#38;", "Example Author", "A &#60; B")
        try {
            val literalMeta = EpubStreamingParser.parsePackage(literalFile)
            val angleMeta = EpubStreamingParser.parsePackage(angleFile)
            val ordinaryMeta = EpubStreamingParser.parsePackage(ordinaryFile)

            assertEquals("XML in &lt;Tag&gt;", literalMeta.title)
            assertEquals("Example &lt;Author&gt;", literalMeta.author)
            assertEquals("Desc &amp; note", literalMeta.description)

            assertEquals("XML in <Tag>", angleMeta.title)
            assertEquals("Example <Author>", angleMeta.author)
            assertEquals("Desc & note", angleMeta.description)

            assertEquals("R&D <Guide> & &", ordinaryMeta.title)
            assertEquals("Example Author", ordinaryMeta.author)
            assertEquals("A < B", ordinaryMeta.description)

            val literalPosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                com.holos.reader.remote.SyncWireCodec.editionGroupId(literalMeta.title, "Example Author"),
            )
            val anglePosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                com.holos.reader.remote.SyncWireCodec.editionGroupId(angleMeta.title, "Example Author"),
            )
            assertTrue("Distinct titles must not collide in Reading Sync position ID", literalPosId != anglePosId)
        } finally {
            literalFile.delete()
            angleFile.delete()
            ordinaryFile.delete()
        }
    }

    @Test
    fun r659_importsEpubsWithBomlessUtf16LeAndBeContainerXmlAndRejectsTruncated() {
        fun buildEpub(containerBytes: ByteArray): File {
            val tmp = File.createTempFile("r659_", ".epub")
            java.util.zip.ZipOutputStream(tmp.outputStream()).use { zos ->
                fun putBytes(name: String, bytes: ByteArray) {
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
                putBytes("mimetype", "application/epub+zip".toByteArray(Charsets.US_ASCII))
                putBytes("META-INF/container.xml", containerBytes)
                putBytes(
                    "book.opf",
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Їжак</dc:title>
                        <dc:creator>Леся</dc:creator>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                    """.trimIndent().toByteArray(Charsets.UTF_8),
                )
                putBytes(
                    "ch1.xhtml",
                    "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Перший абзац.</p></body></html>".toByteArray(Charsets.UTF_8),
                )
            }
            return tmp
        }

        val containerBody = "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">" +
            "<rootfiles><rootfile full-path=\"book.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>"
        val utf8Bytes = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>$containerBody").toByteArray(Charsets.UTF_8)
        val leNoBom = ("<?xml version=\"1.0\" encoding=\"UTF-16LE\"?>$containerBody").toByteArray(Charsets.UTF_16LE)
        val beNoBom = ("<?xml version=\"1.0\" encoding=\"UTF-16BE\"?>$containerBody").toByteArray(Charsets.UTF_16BE)
        val leWithBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + leNoBom
        val beWithBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + beNoBom

        for ((label, bytes) in listOf(
            "utf8" to utf8Bytes,
            "utf16le_bom" to leWithBom,
            "utf16be_bom" to beWithBom,
            "utf16le_nobom" to leNoBom,
            "utf16be_nobom" to beNoBom,
        )) {
            val f = buildEpub(bytes)
            try {
                val pkg = EpubStreamingParser.parsePackage(f)
                assertEquals("title for $label", "Їжак", pkg.title)
                assertEquals("author for $label", "Леся", pkg.author)
                assertEquals("spine for $label", 1, pkg.spine.size)
            } finally {
                f.delete()
            }
        }

        // Truncated odd-byte UTF-16LE container fails cleanly
        val truncated = buildEpub(leNoBom.copyOf(leNoBom.size - 1))
        try {
            var threw = false
            try {
                EpubStreamingParser.parsePackage(truncated)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Truncated BOM-less UTF-16LE container.xml must fail cleanly", threw)
        } finally {
            truncated.delete()
        }
    }

    @Test
    fun r661_excludesEpub3SetsFromSeriesAndPreservesMatchingCalibreVolumeNumber() {
        fun buildEpub(metaEntries: String): File {
            val tmp = File.createTempFile("r661_", ".epub")
            java.util.zip.ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put(
                    "META-INF/container.xml",
                    """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
                )
                put(
                    "book.opf",
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Moon</dc:title>
                        <dc:creator>Author</dc:creator>
                        $metaEntries
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                    """.trimIndent(),
                )
                put("ch1.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Text</p></body></html>")
            }
            return tmp
        }

        // 1. Set only -> no series, no index; set remains in collections
        val setOnly = buildEpub(
            """
            <meta property="belongs-to-collection" id="c1">Blue Box</meta>
            <meta refines="#c1" property="collection-type">set</meta>
            """.trimIndent(),
        )
        // 2. Set + Calibre series (including refinement BEFORE target) -> Tide Cycle #2
        val setAndCalibre = buildEpub(
            """
            <meta refines="#c1" property="collection-type">set</meta>
            <meta property="belongs-to-collection" id="c1">Blue Box</meta>
            <meta name="calibre:series" content="Tide Cycle"/>
            <meta name="calibre:series_index" content="2"/>
            """.trimIndent(),
        )
        // 3. Set + explicit EPUB 3 series + unrelated Calibre number -> Tide Cycle, NO inherited 9
        val setAndExplicitSeries = buildEpub(
            """
            <meta property="belongs-to-collection" id="c1">Blue Box</meta>
            <meta refines="#c1" property="collection-type">set</meta>
            <meta property="belongs-to-collection" id="c2">Tide Cycle</meta>
            <meta refines="#c2" property="collection-type">series</meta>
            <meta name="calibre:series" content="Other"/>
            <meta name="calibre:series_index" content="9"/>
            """.trimIndent(),
        )
        // 4. Unrefined collection only -> Blue Box
        val unrefinedOnly = buildEpub(
            """<meta property="belongs-to-collection" id="c1">Blue Box</meta>""",
        )
        // 5. Calibre only -> Tide Cycle #2
        val calibreOnly = buildEpub(
            """
            <meta name="calibre:series" content="Tide Cycle"/>
            <meta name="calibre:series_index" content="2"/>
            """.trimIndent(),
        )

        try {
            val m1 = EpubStreamingParser.parsePackage(setOnly)
            assertEquals(null, m1.seriesName)
            assertEquals(null, m1.seriesIndex)
            assertTrue("Blue Box" in m1.collections)

            val m2 = EpubStreamingParser.parsePackage(setAndCalibre)
            assertEquals("Tide Cycle", m2.seriesName)
            assertEquals(2.0, m2.seriesIndex!!, 0.0001)
            assertTrue("Blue Box" in m2.collections)

            val m3 = EpubStreamingParser.parsePackage(setAndExplicitSeries)
            assertEquals("Tide Cycle", m3.seriesName)
            assertEquals(null, m3.seriesIndex)

            val m4 = EpubStreamingParser.parsePackage(unrefinedOnly)
            assertEquals("Blue Box", m4.seriesName)
            assertEquals(null, m4.seriesIndex)

            val m5 = EpubStreamingParser.parsePackage(calibreOnly)
            assertEquals("Tide Cycle", m5.seriesName)
            assertEquals(2.0, m5.seriesIndex!!, 0.0001)

            // Verify LibraryOrganization series filter matches Tide Cycle and NOT Blue Box for case 2
            val book = BookRecord(
                id = "b-r661",
                title = m2.title,
                author = m2.author,
                fileName = setAndCalibre.name,
                chapterCount = 1,
                seriesName = m2.seriesName,
                seriesIndex = m2.seriesIndex,
            )
            val tideFilter = LibrarySortAndFilter.filterAndSort(listOf(book), LibraryQuerySpec(seriesFilter = "Tide Cycle"))
            val boxFilter = LibrarySortAndFilter.filterAndSort(listOf(book), LibraryQuerySpec(seriesFilter = "Blue Box"))
            assertEquals(1, tideFilter.size)
            assertEquals(0, boxFilter.size)
        } finally {
            listOf(setOnly, setAndCalibre, setAndExplicitSeries, unrefinedOnly, calibreOnly).forEach { it.delete() }
        }
    }

    @Test
    fun r662_skipsTranslatorsAndIllustratorsWhenChoosingFallbackAuthor() {
        fun buildEpub(metadataInner: String): File {
            val tmp = File.createTempFile("r662_", ".epub")
            java.util.zip.ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put("META-INF/container.xml", """<?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>""".trimIndent())
                put("OEBPS/content.opf", """<?xml version="1.0" encoding="utf-8"?>
                    <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
                      <metadata>
                        <dc:title>Fallback Author Test</dc:title>
                        <dc:language>uk</dc:language>
                        $metadataInner
                      </metadata>
                      <manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>""".trimIndent())
                put("OEBPS/ch1.xhtml", "<html><body><p>Hello</p></body></html>")
            }
            return tmp
        }

        val trlFirst = buildEpub("""
            <dc:creator opf:role="trl">Олена Перекладач</dc:creator>
            <dc:creator>Іван Автор</dc:creator>
        """.trimIndent())
        val epub3RefinedIllBefore = buildEpub("""
            <meta refines="#c1" property="role">ill</meta>
            <dc:creator id="c1">Марія Ілюстратор</dc:creator>
            <dc:creator id="c2">Петро Письменник</dc:creator>
        """.trimIndent())
        val epub3RefinedIllAfter = buildEpub("""
            <dc:creator id="c1">Марія Ілюстратор</dc:creator>
            <dc:creator id="c2">Петро Письменник</dc:creator>
            <meta refines="#c1" property="role">ill</meta>
        """.trimIndent())
        val onlyNonAuthors = buildEpub("""
            <dc:creator opf:role="trl">Олена Перекладач</dc:creator>
            <dc:creator opf:role="ill">Марія Ілюстратор</dc:creator>
        """.trimIndent())
        val explicitAuthorSecond = buildEpub("""
            <dc:creator>Редакційна Колегія</dc:creator>
            <dc:creator opf:role="author">Тарас Головний</dc:creator>
        """.trimIndent())
        val unqualifiedSingle = buildEpub("""
            <dc:creator>Леся Українка</dc:creator>
        """.trimIndent())

        try {
            val m1 = EpubStreamingParser.parsePackage(trlFirst)
            assertEquals("Іван Автор", m1.author)
            assertEquals(listOf("Олена Перекладач", "Іван Автор"), m1.contributors.map { it.name })

            assertEquals("Петро Письменник", EpubStreamingParser.parsePackage(epub3RefinedIllBefore).author)
            assertEquals("Петро Письменник", EpubStreamingParser.parsePackage(epub3RefinedIllAfter).author)

            val m4 = EpubStreamingParser.parsePackage(onlyNonAuthors)
            assertEquals("Невідомий автор", m4.author)
            assertEquals(listOf("Олена Перекладач", "Марія Ілюстратор"), m4.contributors.map { it.name })

            assertEquals("Тарас Головний", EpubStreamingParser.parsePackage(explicitAuthorSecond).author)
            assertEquals("Леся Українка", EpubStreamingParser.parsePackage(unqualifiedSingle).author)
        } finally {
            listOf(trlFirst, epub3RefinedIllBefore, epub3RefinedIllAfter, onlyNonAuthors, explicitAuthorSecond, unqualifiedSingle).forEach { it.delete() }
        }
    }

    @Test
    fun r664_preservesEpubTitleAndAuthorWithCdataAndProcessingInstructions() {
        fun buildEpub(titleXml: String, creatorXml: String): File {
            val tmp = File.createTempFile("r664_", ".epub")
            java.util.zip.ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put("META-INF/container.xml", """<?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>""".trimIndent())
                put("OEBPS/content.opf", """<?xml version="1.0" encoding="utf-8"?>
                    <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/">
                      <metadata>
                        <dc:title>$titleXml</dc:title>
                        <dc:creator>$creatorXml</dc:creator>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>""".trimIndent())
                put("OEBPS/ch1.xhtml", "<html><body><p>Hello</p></body></html>")
            }
            return tmp
        }

        val escapedTitle = buildEpub("XML &amp;lt;Tag&amp;gt;", "Iryna &amp; Co")
        val cdataTitle = buildEpub("<![CDATA[XML &lt;Tag&gt;]]>", "<![CDATA[Iryna & Co]]>")
        val piTitle = buildEpub("""One<?revision number="2"?> Two""", "Author<?note x?> Name")
        val cdataComment = buildEpub("Book <![CDATA[<!--note-->]]> &amp; Manual", "Writer")
        val angleTitle = buildEpub("XML &lt;Tag&gt;", "Iryna &amp; Co")

        try {
            val mEscaped = EpubStreamingParser.parsePackage(escapedTitle)
            val mCdata = EpubStreamingParser.parsePackage(cdataTitle)
            val mPi = EpubStreamingParser.parsePackage(piTitle)
            val mComment = EpubStreamingParser.parsePackage(cdataComment)
            val mAngle = EpubStreamingParser.parsePackage(angleTitle)

            assertEquals("XML &lt;Tag&gt;", mEscaped.title)
            assertEquals("XML &lt;Tag&gt;", mCdata.title)
            assertEquals("Iryna & Co", mEscaped.author)
            assertEquals("Iryna & Co", mCdata.author)

            val escapedPosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                com.holos.reader.remote.SyncWireCodec.editionGroupId(mEscaped.title, mEscaped.author),
            )
            val cdataPosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                com.holos.reader.remote.SyncWireCodec.editionGroupId(mCdata.title, mCdata.author),
            )
            val anglePosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                com.holos.reader.remote.SyncWireCodec.editionGroupId(mAngle.title, mAngle.author),
            )
            assertEquals(escapedPosId, cdataPosId)
            assertTrue(escapedPosId != anglePosId)

            assertEquals("One Two", mPi.title)
            assertEquals("Author Name", mPi.author)
            assertEquals("Book <!--note--> & Manual", mComment.title)
        } finally {
            listOf(escapedTitle, cdataTitle, piTitle, cdataComment, angleTitle).forEach { it.delete() }
        }
    }

    @Test
    fun r748_ignoresXmlCommentsInOpfManifestAndSpineWhilePreservingLiveRepeats() {
        fun buildEpub(
            packageHeader: String = """<package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/">""",
            manifestExtraBefore: String = "",
            manifestBody: String,
            betweenManifestAndSpine: String = "",
            spineAttrs: String = "",
            spineBetweenAB: String = "",
            spineAfterB: String = "",
        ): File {
            val tmp = File.createTempFile("r748_", ".epub")
            ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put(
                    "META-INF/container.xml",
                    """<?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>""".trimIndent(),
                )
                put(
                    "OEBPS/content.opf",
                    """<?xml version="1.0" encoding="utf-8"?>
                    $packageHeader
                      <metadata>
                        <dc:title>Commented Spine Test</dc:title>
                        <dc:creator>Author</dc:creator>
                        <dc:language>uk</dc:language>
                      </metadata>
                      $manifestExtraBefore
                      <manifest>
                        $manifestBody
                      </manifest>
                      $betweenManifestAndSpine
                      <spine $spineAttrs>
                        <itemref idref="a"/>
                        $spineBetweenAB
                        <itemref idref="b"/>
                        $spineAfterB
                      </spine>
                    </package>""".trimIndent(),
                )
                put(
                    "OEBPS/nav.xhtml",
                    """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                      <body>
                        <nav epub:type="toc">
                          <ol>
                            <li><a href="a.xhtml">Chapter A</a></li>
                            <li><a href="b.xhtml">Chapter B</a></li>
                          </ol>
                        </nav>
                      </body>
                    </html>
                    """.trimIndent(),
                )
                put("OEBPS/a.xhtml", "<html><body><p>Alpha</p></body></html>")
                put("OEBPS/b.xhtml", "<html><body><p>Beta</p></body></html>")
                put("OEBPS/stale.xhtml", "<html><body><p>Stale</p></body></html>")
            }
            return tmp
        }

        val defaultManifest = """
            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
            <item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
            <item id="b" href="b.xhtml" media-type="application/xhtml+xml"/>
        """.trimIndent()

        val control = buildEpub(manifestBody = defaultManifest)
        val commentedItemref = buildEpub(
            manifestBody = defaultManifest,
            spineBetweenAB = """<!-- <itemref idref="b"/> -->""",
        )
        val commentedSpineClose = buildEpub(
            manifestBody = defaultManifest,
            spineBetweenAB = """<!-- </spine> -->""",
        )
        val commentedManifestDuplicate = buildEpub(
            manifestBody = """
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <!-- <item id="b" href="stale.xhtml" media-type="application/xhtml+xml"/> -->
                <item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
                <item id="b" href="b.xhtml" media-type="application/xhtml+xml"/>
                <!-- <item id="b" href="stale.xhtml" media-type="application/xhtml+xml"/> -->
                <!-- <item id="ghost" href="stale.xhtml" media-type="application/xhtml+xml"/> -->
                <!-- </manifest> -->
                <item id="c" href="a.xhtml" media-type="application/xhtml+xml"/>
            """.trimIndent(),
            manifestExtraBefore = """<!-- <manifest><item id="b" href="stale.xhtml" media-type="application/xhtml+xml"/></manifest> -->""",
            betweenManifestAndSpine = """<!-- <spine page-progression-direction="rtl"><itemref idref="b"/></spine> -->""",
            spineAttrs = """page-progression-direction="ltr" data-note="a>b"""",
        )
        val liveRepeatedItemref = buildEpub(
            manifestBody = defaultManifest,
            spineAfterB = """<itemref idref="b"/>""",
        )

        val files = listOf(control, commentedItemref, commentedSpineClose, commentedManifestDuplicate, liveRepeatedItemref)
        try {
            // 1. Control, commented <itemref>, and commented </spine> all yield [a, b], linear, TOC [0, 1],
            //    and advancing from A reaches B once with no further linear chapter.
            for ((label, file) in listOf(
                "control" to control,
                "commented_itemref" to commentedItemref,
                "commented_spine_close" to commentedSpineClose,
            )) {
                val meta = EpubStreamingParser.parsePackage(file)
                assertEquals("$label spine ids", listOf("a", "b"), meta.spine.map { it.id })
                assertEquals("$label spine hrefs", listOf("OEBPS/a.xhtml", "OEBPS/b.xhtml"), meta.spine.map { it.href })
                assertTrue("$label linear items", meta.spine.all { it.linear })
                assertEquals("$label toc indices", listOf(0, 1), meta.toc.map { it.spineIndex })
                assertEquals("$label open B from TOC", "OEBPS/b.xhtml", meta.spine[meta.toc[1].spineIndex].href)
                assertEquals("$label advance A->B", 1, BookmarkRemapper.nextLinearIndex(meta.spine, 0, 1))
                assertEquals("$label end after B", null, BookmarkRemapper.nextLinearIndex(meta.spine, 1, 1))
            }

            // 2. Commented duplicate manifest items and commented section boundaries cannot hijack live items or direction.
            val dupMeta = EpubStreamingParser.parsePackage(commentedManifestDuplicate)
            assertEquals(listOf("a", "b"), dupMeta.spine.map { it.id })
            assertEquals(listOf("OEBPS/a.xhtml", "OEBPS/b.xhtml"), dupMeta.spine.map { it.href })
            assertEquals(listOf(0, 1), dupMeta.toc.map { it.spineIndex })
            assertEquals(TextDirectionHint.LTR, dupMeta.pageProgressionDirection)
            assertEquals(PageProgressionDirection.LTR, dupMeta.rendition.pageProgressionDirection)

            // 3. Genuine repeated live <itemref> still produces two occurrences of b in spine order.
            val repeatMeta = EpubStreamingParser.parsePackage(liveRepeatedItemref)
            assertEquals(listOf("a", "b", "b"), repeatMeta.spine.map { it.id })
            assertEquals(listOf("OEBPS/a.xhtml", "OEBPS/b.xhtml", "OEBPS/b.xhtml"), repeatMeta.spine.map { it.href })
            assertEquals(listOf(0, 1, 2), repeatMeta.spine.map { it.index })
            assertEquals(listOf(0, 1), repeatMeta.toc.map { it.spineIndex })
            assertEquals(1, BookmarkRemapper.nextLinearIndex(repeatMeta.spine, 0, 1))
            assertEquals(2, BookmarkRemapper.nextLinearIndex(repeatMeta.spine, 1, 1))
            assertEquals(null, BookmarkRemapper.nextLinearIndex(repeatMeta.spine, 2, 1))
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun r748_commentAwareOpfParsingScalesLinearlyOnLargePackages() {
        fun buildLargeOpfEpub(chapterCount: Int): File {
            val tmp = File.createTempFile("r748_large_${chapterCount}_", ".epub")
            ZipOutputStream(tmp.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                val manifestSb = StringBuilder(chapterCount * 160)
                val spineSb = StringBuilder(chapterCount * 96)
                manifestSb.append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
                for (i in 0 until chapterCount) {
                    if (i % 5 == 0) {
                        manifestSb.append("""<!-- <item id="c$i" href="stale_$i.xhtml" media-type="application/xhtml+xml"/> </manifest> -->""").append('\n')
                        spineSb.append("""<!-- <itemref idref="c$i"/> </spine> -->""").append('\n')
                    }
                    manifestSb.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""").append('\n')
                    spineSb.append("""<itemref idref="c$i"/>""").append('\n')
                }
                put("mimetype", "application/epub+zip")
                put(
                    "META-INF/container.xml",
                    """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
                )
                put(
                    "OEBPS/content.opf",
                    """<?xml version="1.0" encoding="utf-8"?>
                    <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/">
                      <metadata><dc:title>Scale $chapterCount</dc:title><dc:creator>Bench</dc:creator></metadata>
                      <manifest>$manifestSb</manifest>
                      <spine>$spineSb</spine>
                    </package>""".trimIndent(),
                )
                put(
                    "OEBPS/nav.xhtml",
                    """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="c0.xhtml">First</a></li><li><a href="c${chapterCount - 1}.xhtml">Last</a></li></ol></nav></body></html>""",
                )
            }
            return tmp
        }

        val warmup = buildLargeOpfEpub(400)
        val n1 = 2000
        val n2 = 4000
        val small = buildLargeOpfEpub(n1)
        val large = buildLargeOpfEpub(n2)
        try {
            // Warmup JIT
            assertEquals(400, EpubStreamingParser.parsePackage(warmup).spine.size)

            fun measureMs(file: File, expectedCount: Int): Double {
                val runs = 3
                var best = Long.MAX_VALUE
                repeat(runs) {
                    val t0 = System.nanoTime()
                    val meta = EpubStreamingParser.parsePackage(file)
                    val dt = System.nanoTime() - t0
                    assertEquals(expectedCount, meta.spine.size)
                    assertEquals(listOf(0, expectedCount - 1), meta.toc.map { it.spineIndex })
                    assertEquals("OEBPS/c0.xhtml", meta.spine[0].href)
                    assertEquals("OEBPS/c${expectedCount - 1}.xhtml", meta.spine[expectedCount - 1].href)
                    if (dt < best) best = dt
                }
                return best / 1_000_000.0
            }

            val ms1 = measureMs(small, n1)
            val ms2 = measureMs(large, n2)
            // Doubling package size must stay near-linear (generous headroom for shared CI jitter, catches quadratic regressions).
            assertTrue(
                "Expected near-linear scaling: ${n1}ch=${"%.1f".format(ms1)}ms, ${n2}ch=${"%.1f".format(ms2)}ms",
                ms2 <= ms1 * 4.5 + 50.0,
            )
            assertTrue("Expected large package parse < 2000ms, got ${"%.1f".format(ms2)}ms", ms2 < 2000.0)
        } finally {
            listOf(warmup, small, large).forEach { it.delete() }
        }
    }
}
