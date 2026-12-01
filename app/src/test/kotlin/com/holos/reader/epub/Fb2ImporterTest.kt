package com.holos.reader.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class Fb2ImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val tinyPngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    )

    private fun sampleCyrillicFb2Xml(
        encoding: String = "UTF-8",
        includeIllustrationBinary: Boolean = true,
    ): String {
        val pngB64 = Base64.getEncoder().encodeToString(tinyPngBytes)
        val binaryBlock = if (includeIllustrationBinary) {
            """
  <binary id="cover.png" content-type="image/png">$pngB64</binary>
  <binary id="scene1.png" content-type="image/png">$pngB64</binary>
            """.trimIndent()
        } else {
            ""
        }
        return """<?xml version="1.0" encoding="$encoding"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
  <description>
    <title-info>
      <author>
        <first-name>Тарас</first-name>
        <last-name>Шевченко</last-name>
      </author>
      <book-title>Кобзар — Тестове видання</book-title>
      <annotation>
        <p>Збірка поезій та прози для перевірки імпорту FB2.</p>
      </annotation>
      <lang>uk</lang>
      <coverpage>
        <image l:href="#cover.png"/>
      </coverpage>
    </title-info>
  </description>
  <body>
    <section id="ch-intro">
      <title><p>Частина перша</p></title>
      <epigraph>
        <p>Борітеся — поборете!</p>
        <text-author>Т. Шевченко</text-author>
      </epigraph>
      <p id="p-first">Реве та стогне Дніпр широкий<a l:href="#n1" type="note">[1]</a>, сердитий вітер завива.</p>
      <image l:href="#scene1.png" alt="Дніпро вночі" title="Ілюстрація до першої частини"/>
      <section id="sub-poem">
        <title><p>Підрозділ: Поезія</p></title>
        <poem>
          <stanza>
            <v>Садок вишневий коло хати,</v>
            <v>Хрущі над вишнями гудуть.</v>
          </stanza>
        </poem>
        <section id="sub-deep">
          <title><p>Глибокий підрозділ</p></title>
          <p>Унікальний маркер пошуку: <strong>карпатський водоспад</strong> та <emphasis>зоряне небо</emphasis>.</p>
        </section>
      </section>
    </section>
    <section id="ch-second">
      <title><p>Частина друга</p></title>
      <p>Другий розділ зберігає порядок читання та позицію відновлення.</p>
    </section>
  </body>
  <body name="notes">
    <title><p>Примітки</p></title>
    <section id="n1">
      <title><p>1</p></title>
      <p>Дніпро — головна річка України, згадана в першій баладі.</p>
    </section>
  </body>
$binaryBlock
</FictionBook>"""
    }

    @Test
    fun utf8CyrillicFb2_parsesMetadataNestedSectionsNotesIllustrationAndPreservesSource() {
        val rawBytes = sampleCyrillicFb2Xml("UTF-8").toByteArray(Charsets.UTF_8)
        val fb2File = tempFolder.newFile("kobzar_utf8.fb2").apply { writeBytes(rawBytes) }
        val outEpub = tempFolder.newFile("kobzar_utf8.epub")

        val prepared = BookImportRegistry.prepareStagedFile(
            stagedRawFile = fb2File,
            rawSha256 = "ignored-for-fb2",
            displayName = "kobzar_utf8.fb2",
            packagedEpubTarget = outEpub,
        )
        assertEquals(BookImportRegistry.Format.FB2, prepared.format)
        assertTrue(prepared.ownsEpubFile)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals("Кобзар — Тестове видання", meta.title)
        assertEquals("Тарас Шевченко", meta.author)
        assertEquals("uk", meta.language)
        assertTrue(meta.description.contains("Збірка поезій"))
        assertNotNull(meta.coverEntryPath)

        assertEquals(3, meta.spine.size)
        assertEquals("OEBPS/ch0001.xhtml", meta.spine[0].href)
        assertEquals("OEBPS/ch0002.xhtml", meta.spine[1].href)
        assertEquals("OEBPS/ch_notes.xhtml", meta.spine[2].href)

        assertTrue(meta.toc.any { it.title == "Частина перша" && it.depth == 0 })
        assertTrue(meta.toc.any { it.title == "Підрозділ: Поезія" && it.depth == 1 && it.fragment == "sub-poem" })
        assertTrue(meta.toc.any { it.title == "Глибокий підрозділ" && it.depth == 2 && it.fragment == "sub-deep" })
        assertTrue(meta.toc.any { it.title == "Частина друга" && it.depth == 0 })
        assertTrue(meta.toc.any { it.title == "Примітки" && it.depth == 0 })

        ZipFile(outEpub).use { zip ->
            val savedSource = EpubStreamingParser.extractEntryBytes(zip, Fb2Importer.SOURCE_ENTRY_PATH)
            assertArrayEquals(rawBytes, savedSource)

            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            assertTrue(ch1.anchorToBlock.containsKey("sub-poem"))
            assertTrue(ch1.anchorToBlock.containsKey("sub-deep"))
            assertTrue(ch1.anchorToBlock.containsKey("p-first"))
            assertTrue(ch1.blocks.any { it.type == BlockType.IMAGE && it.imageEntryPath != null })
            assertTrue(ch1.blocks.any { it.type == BlockType.CAPTION && it.text.contains("Ілюстрація") })
            assertTrue(ch1.blocks.any { it.text.contains("карпатський водоспад") })

            val imageBlock = ch1.blocks.first { it.type == BlockType.IMAGE }
            val imageBytes = EpubStreamingParser.extractEntryBytes(zip, imageBlock.imageEntryPath!!)
            assertArrayEquals(tinyPngBytes, imageBytes)

            val notes = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[2])
            assertTrue(notes.anchorToBlock.containsKey("n1"))
            assertTrue(notes.blocks.any { it.type == BlockType.FOOTNOTE && it.text.contains("головна річка України") })
        }
    }

    @Test
    fun windows1251CyrillicFb2_decodesCleanlyAndPreservesOriginalEncodingBytes() {
        val cp1251 = Charset.forName("windows-1251")
        val xml = sampleCyrillicFb2Xml("windows-1251")
        val rawBytes = xml.toByteArray(cp1251)
        val fb2File = tempFolder.newFile("kobzar_cp1251.fb2").apply { writeBytes(rawBytes) }
        val outEpub = tempFolder.newFile("kobzar_cp1251.epub")

        val source = Fb2Importer.readRawFb2File(fb2File)
        val packaged = Fb2Importer.packageToEpub(source, "kobzar_cp1251.fb2", outEpub)
        assertEquals("windows-1251", packaged.charsetName)
        assertEquals("Кобзар — Тестове видання", packaged.title)
        assertEquals("Тарас Шевченко", packaged.author)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals("Кобзар — Тестове видання", meta.title)
        ZipFile(outEpub).use { zip ->
            val savedSource = EpubStreamingParser.extractEntryBytes(zip, Fb2Importer.SOURCE_ENTRY_PATH)
            assertArrayEquals(rawBytes, savedSource)
            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            assertTrue(ch1.blocks.any { it.text.contains("Реве та стогне Дніпр широкий") })
        }
    }

    @Test
    fun singleBookFb2Zip_sharesExactPublicationIdentityWithUnwrappedFb2() {
        val rawBytes = sampleCyrillicFb2Xml("UTF-8").toByteArray(Charsets.UTF_8)
        val fb2File = tempFolder.newFile("same_book.fb2").apply { writeBytes(rawBytes) }
        val zipFile = tempFolder.newFile("same_book.fb2.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("__MACOSX/._same_book.fb2"))
            zos.write(byteArrayOf(0x00, 0x05, 0x16, 0x07))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("folder/same_book.fb2"))
            zos.write(rawBytes)
            zos.closeEntry()
        }

        val epubFromFb2 = tempFolder.newFile("from_fb2.epub")
        val epubFromZip = tempFolder.newFile("from_zip.epub")
        val prepFb2 = BookImportRegistry.prepareStagedFile(fb2File, "raw1", "same_book.fb2", epubFromFb2)
        val prepZip = BookImportRegistry.prepareStagedFile(zipFile, "raw2", "same_book.fb2.zip", epubFromZip)

        assertEquals(BookImportRegistry.Format.FB2, prepFb2.format)
        assertEquals(BookImportRegistry.Format.FB2_ZIP, prepZip.format)
        assertEquals(prepFb2.contentSha256, prepZip.contentSha256)
    }

    @Test
    fun zipArchiveWithZeroFb2Books_throwsClearError() {
        val zipFile = tempFolder.newFile("empty_archive.fb2.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("readme.txt"))
            zos.write("no books here".toByteArray())
            zos.closeEntry()
        }
        try {
            BookImportRegistry.prepareStagedFile(zipFile, "raw", "empty_archive.fb2.zip", tempFolder.newFile("out0.epub"))
            fail("Expected Fb2ImportException for 0-book ZIP")
        } catch (e: Fb2ImportException) {
            assertTrue(e.message.orEmpty().contains("no FB2 book", ignoreCase = true))
        }
    }

    @Test
    fun zipArchiveWithMultipleFb2Books_throwsClearError() {
        val raw = sampleCyrillicFb2Xml("UTF-8").toByteArray(Charsets.UTF_8)
        val zipFile = tempFolder.newFile("multi_books.fb2.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("book1.fb2"))
            zos.write(raw)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("book2.fb2"))
            zos.write(raw)
            zos.closeEntry()
        }
        try {
            BookImportRegistry.prepareStagedFile(zipFile, "raw", "multi_books.fb2.zip", tempFolder.newFile("out2.epub"))
            fail("Expected Fb2ImportException for multi-book ZIP")
        } catch (e: Fb2ImportException) {
            assertTrue(e.message.orEmpty().contains("2 FB2 books"))
        }
    }

    @Test
    fun unsupportedEncoding_throwsClearErrorInsteadOfCorruptingText() {
        val badXml = sampleCyrillicFb2Xml("x-unsupported-9999").toByteArray(Charsets.UTF_8)
        val fb2File = tempFolder.newFile("bad_encoding.fb2").apply { writeBytes(badXml) }
        try {
            BookImportRegistry.prepareStagedFile(fb2File, "raw", "bad_encoding.fb2", tempFolder.newFile("out_bad.epub"))
            fail("Expected Fb2ImportException for unsupported encoding")
        } catch (e: Fb2ImportException) {
            assertTrue(e.message.orEmpty().contains("Unsupported FB2 encoding"))
            assertTrue(e.message.orEmpty().contains("x-unsupported-9999"))
        }
    }

    @Test
    fun missingIllustration_importsCleanlyWithFallbackAndRecordsMissingRef() {
        val rawBytes = sampleCyrillicFb2Xml("UTF-8", includeIllustrationBinary = false).toByteArray(Charsets.UTF_8)
        val fb2File = tempFolder.newFile("missing_img.fb2").apply { writeBytes(rawBytes) }
        val outEpub = tempFolder.newFile("missing_img.epub")

        val source = Fb2Importer.readRawFb2File(fb2File)
        val res = Fb2Importer.packageToEpub(source, "missing_img.fb2", outEpub)
        assertTrue(res.missingImageRefs.contains("cover.png"))
        assertTrue(res.missingImageRefs.contains("scene1.png"))

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertNull(meta.coverEntryPath)
        ZipFile(outEpub).use { zip ->
            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            assertTrue(ch1.blocks.none { it.type == BlockType.IMAGE })
            assertTrue(ch1.blocks.any { it.text.contains("Ілюстрація недоступна") })
        }
    }

    @Test
    fun pathTraversalInZip_isRejected() {
        val zipFile = tempFolder.newFile("traversal.fb2.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("../evil.fb2"))
            zos.write(sampleCyrillicFb2Xml("UTF-8").toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        try {
            Fb2Importer.extractSingleFb2FromZip(zipFile)
            fail("Expected Fb2ImportException for path traversal")
        } catch (e: Fb2ImportException) {
            assertTrue(e.message.orEmpty().contains("unsafe path", ignoreCase = true))
        }
    }

    @Test
    fun epubRegression_registryPreservesRawEpubAndSha256Untouched() {
        val epubFile = tempFolder.newFile("normal.epub")
        BookDatabase.buildSingleChapterEpub(epubFile, "Звичайний EPUB", "Перший абзац.\n\nДругий абзац.")
        val unusedTarget = tempFolder.newFile("unused.epub")

        val prepared = BookImportRegistry.prepareStagedFile(
            stagedRawFile = epubFile,
            rawSha256 = "deadbeef1234",
            displayName = "normal.epub",
            packagedEpubTarget = unusedTarget,
        )
        assertEquals(BookImportRegistry.Format.EPUB, prepared.format)
        assertEquals(epubFile, prepared.epubFile)
        assertEquals("deadbeef1234", prepared.contentSha256)
        assertTrue(!prepared.ownsEpubFile)

        val meta = EpubStreamingParser.parsePackage(epubFile)
        assertEquals("Звичайний EPUB", meta.title)
        assertEquals(1, meta.spine.size)
    }

    @Test
    fun inlineNoteRef_emitsCrossFileNoterefAndBacklinkWhilePreservingSourceCoordinates() {
        val rawBytes = sampleCyrillicFb2Xml("UTF-8").toByteArray(Charsets.UTF_8)
        val fb2File = tempFolder.newFile("kobzar_noteref.fb2").apply { writeBytes(rawBytes) }
        val outEpub = tempFolder.newFile("kobzar_noteref.epub")

        val prepared = BookImportRegistry.prepareStagedFile(
            stagedRawFile = fb2File,
            rawSha256 = "ignored",
            displayName = "kobzar_noteref.fb2",
            packagedEpubTarget = outEpub,
        )

        val meta = EpubStreamingParser.parsePackage(outEpub)
        ZipFile(outEpub).use { zip ->
            // Source bytes preserved byte-for-byte
            assertArrayEquals(rawBytes, EpubStreamingParser.extractEntryBytes(zip, Fb2Importer.SOURCE_ENTRY_PATH))
            assertEquals(prepared.contentSha256, BookImportRegistry.prepareStagedFile(fb2File, "ignored-2", "kobzar_noteref.fb2", tempFolder.newFile("det.epub")).contentSha256)

            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            val refBlock = ch1.blocks.first { it.text.contains("Дніпр широкий") }
            val noteRef = refBlock.links.firstOrNull { it.isNoteRef }
            assertNotNull("Expected inline noteref link in FB2 chapter 1", noteRef)
            assertEquals("ch_notes.xhtml#n1", noteRef!!.href)
            assertEquals(refBlock.index, ch1.anchorToBlock["noteref-n1"])

            // Resolve cross-file noteref target from ch0001.xhtml -> ch_notes.xhtml#n1
            val resolvedNote = EpubNavigationHelper.resolveInternalLinkTarget(
                rawHref = noteRef.href,
                currentSpineIndex = 0,
                currentChapterHref = meta.spine[0].href,
                spine = meta.spine,
            )
            assertNotNull(resolvedNote)
            assertEquals(2, resolvedNote!!.spineIndex)
            assertEquals("n1", resolvedNote.fragment)
            assertEquals(false, resolvedNote.isSameChapter)

            val notes = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[resolvedNote.spineIndex])
            val noteBlockIdx = EpubNavigationHelper.resolveFragmentBlock(notes, resolvedNote.fragment)
            assertNotNull(noteBlockIdx)
            val preview = EpubNavigationHelper.extractFootnotePreviewText(notes, noteBlockIdx!!)
            assertTrue(preview.contains("головна річка України"))
            assertTrue(!preview.endsWith("↩"))

            // Semantic backlink resolves back to exact source block in chapter 1
            val noteBlock = notes.blocks[noteBlockIdx]
            val backlink = noteBlock.links.firstOrNull { it.isBacklink }
            assertNotNull("Expected semantic backlink in ch_notes.xhtml", backlink)
            assertEquals("ch0001.xhtml#noteref-n1", backlink!!.href)

            val resolvedBack = EpubNavigationHelper.resolveInternalLinkTarget(
                rawHref = backlink.href,
                currentSpineIndex = 2,
                currentChapterHref = meta.spine[2].href,
                spine = meta.spine,
            )
            assertNotNull(resolvedBack)
            assertEquals(0, resolvedBack!!.spineIndex)
            assertEquals("noteref-n1", resolvedBack.fragment)
            assertEquals(false, resolvedBack.isSameChapter)
            assertEquals(refBlock.index, EpubNavigationHelper.resolveFragmentBlock(ch1, resolvedBack.fragment))

            // External links are ignored by internal link resolver
            assertNull(
                EpubNavigationHelper.resolveInternalLinkTarget(
                    rawHref = "https://example.org/note#n1",
                    currentSpineIndex = 0,
                    currentChapterHref = meta.spine[0].href,
                    spine = meta.spine,
                ),
            )
        }
    }

    @Test
    fun noteIdCollidingWithMainSectionId_resolvesDeterministicallyWithoutBrokenHref() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
  <description><title-info><book-title>Collision Test</book-title><lang>uk</lang></title-info></description>
  <body>
    <section id="n1">
      <title><p>Розділ</p></title>
      <p>Текст із приміткою<a l:href="#n1" type="note">[1]</a>.</p>
    </section>
  </body>
  <body name="notes">
    <title><p>Примітки</p></title>
    <section id="n1">
      <title><p>1</p></title>
      <p>Текст примітки попри збіг id.</p>
    </section>
  </body>
</FictionBook>"""
        val fb2File = tempFolder.newFile("collision.fb2").apply { writeText(xml, Charsets.UTF_8) }
        val outEpub = tempFolder.newFile("collision.epub")
        BookImportRegistry.prepareStagedFile(fb2File, "ignored", "collision.fb2", outEpub)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        ZipFile(outEpub).use { zip ->
            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            val noteRef = ch1.blocks.flatMap { it.links }.first { it.isNoteRef }
            val resolved = EpubNavigationHelper.resolveInternalLinkTarget(noteRef.href, 0, meta.spine[0].href, meta.spine)
            assertNotNull(resolved)
            val notes = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[resolved!!.spineIndex])
            val noteIdx = EpubNavigationHelper.resolveFragmentBlock(notes, resolved.fragment)
            assertNotNull("Expected note fragment to resolve despite main-section id collision", noteIdx)
            assertTrue(notes.blocks[noteIdx!!].text.contains("Текст примітки попри збіг id"))
        }
    }
}
