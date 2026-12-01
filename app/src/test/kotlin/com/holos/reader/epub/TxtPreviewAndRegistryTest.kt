package com.holos.reader.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class TxtPreviewAndRegistryTest {

    private fun tempFile(name: String, bytes: ByteArray): File {
        val dir = Files.createTempDirectory("holos-b04-test-").toFile()
        return File(dir, name).apply { writeBytes(bytes) }
    }

    private fun minimalEpubBytes(): ByteArray {
        val tmp = Files.createTempFile("holos-b04-epub-", ".epub").toFile()
        ZipOutputStream(FileOutputStream(tmp)).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
        }
        return tmp.readBytes().also { tmp.delete() }
    }

    @Test
    fun previewCoversUtf8Utf16BomAmbiguousCyrillicAndCp1252() {
        val bilingual = "Розділ 1. Заповіт\n\nЯк умру, то поховайте мене на могилі.\n\nChapter 2. Sun\n\nThe North Wind blew.\n"

        // 1. UTF-8 without BOM
        val utf8File = tempFile("utf8.txt", bilingual.toByteArray(Charsets.UTF_8))
        val utf8Preview = TxtImporter.previewFile(utf8File)
        assertEquals("UTF-8", utf8Preview.detectedCharset)
        assertEquals("UTF-8", utf8Preview.selectedCharset)
        assertFalse(utf8Preview.hadBom)
        assertFalse(utf8Preview.isAmbiguous)
        assertNull(utf8Preview.decodeError)
        assertTrue(utf8Preview.previewText.contains("Заповіт"))
        assertEquals(2, utf8Preview.estimatedChapterCount)

        // 2. UTF-16LE with BOM
        val utf16LeBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + bilingual.toByteArray(Charsets.UTF_16LE)
        val utf16LePreview = TxtImporter.previewFile(tempFile("utf16le.txt", utf16LeBytes))
        assertEquals("UTF-16LE", utf16LePreview.detectedCharset)
        assertTrue(utf16LePreview.hadBom)
        assertFalse(utf16LePreview.isAmbiguous)
        assertTrue(utf16LePreview.previewText.contains("Заповіт"))

        // 3. UTF-16BE with BOM
        val utf16BeBytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + bilingual.toByteArray(Charsets.UTF_16BE)
        val utf16BePreview = TxtImporter.previewFile(tempFile("utf16be.txt", utf16BeBytes))
        assertEquals("UTF-16BE", utf16BePreview.detectedCharset)
        assertTrue(utf16BePreview.hadBom)
        assertTrue(utf16BePreview.previewText.contains("The North Wind blew."))

        // 4. Short ambiguous legacy Cyrillic (KOI8-U bytes) + manual override switching
        val ambigText = "Слово 1\n\nПривіт світ! Їжак і ґава у гаю.\n"
        val ambigBytes = ambigText.toByteArray(Charset.forName("KOI8-U"))
        val ambigFile = tempFile("ambig.txt", ambigBytes)
        val ambigAuto = TxtImporter.previewFile(ambigFile)
        assertTrue("Short 8-bit Cyrillic sample should flag ambiguity", ambigAuto.isAmbiguous)

        val koi8Preview = TxtImporter.previewFile(ambigFile, charsetOverride = "KOI8-U")
        assertEquals("KOI8-U", koi8Preview.selectedCharset)
        assertTrue(koi8Preview.isManualOverride)
        assertNull(koi8Preview.decodeError)
        assertTrue(koi8Preview.previewText.contains("Привіт світ! Їжак і ґава у гаю."))

        val cp1251Preview = TxtImporter.previewFile(ambigFile, charsetOverride = "windows-1251")
        assertEquals("windows-1251", cp1251Preview.selectedCharset)
        assertNull(cp1251Preview.decodeError)
        assertNotEquals(koi8Preview.previewText, cp1251Preview.previewText)

        // Invalid strict UTF-8 override on legacy 8-bit bytes reports decodeError cleanly
        val badUtf8Override = TxtImporter.previewFile(ambigFile, charsetOverride = "UTF-8")
        assertNotNull(badUtf8Override.decodeError)
        assertEquals("", badUtf8Override.previewText)

        // 5. Western CP1252 control
        val cp1252Text = "Chapter 1. Café Notes\n\n“This naïve résumé,” she said — sipping café au lait — costs 5€.\n"
        val cp1252File = tempFile("western.txt", cp1252Text.toByteArray(Charset.forName("windows-1252")))
        val cp1252Preview = TxtImporter.previewFile(cp1252File)
        assertEquals("windows-1252", cp1252Preview.detectedCharset)
        assertTrue(cp1252Preview.previewText.contains("naïve résumé"))
        assertTrue(cp1252Preview.previewText.contains("café au lait"))
    }

    @Test
    fun previewIsBoundedForLargeFilesAndHandlesUtf8MultiByteBoundary() {
        val line = "Український рядок з літерами ї, є, ґ та довгим текстом для перевірки межі.\n"
        val repeated = line.repeat(2_000).toByteArray(Charsets.UTF_8) // > 200 KB
        assertTrue(repeated.size > TxtImporter.PREVIEW_MAX_BYTES)
        val largeFile = tempFile("large.txt", repeated)
        val preview = TxtImporter.previewFile(largeFile)
        assertEquals("UTF-8", preview.detectedCharset)
        assertTrue(preview.truncated)
        assertEquals(repeated.size.toLong(), preview.byteSize)
        assertNull(preview.decodeError)
        assertTrue(preview.previewText.length <= TxtImporter.PREVIEW_MAX_CHARS + 1)
    }

    @Test
    fun sameBytesDifferentInterpretationsPreserveSourceAndProduceDistinctDerivedIdentities() {
        val text = "Слово 1\n\nПривіт світ! Їжак і ґава у гаю.\n"
        val rawBytes = text.toByteArray(Charset.forName("KOI8-U"))
        val rawFile = tempFile("ambiguous.txt", rawBytes)

        val outKoi8 = Files.createTempFile("out-koi8-", ".epub").toFile()
        val outCp1251 = Files.createTempFile("out-1251-", ".epub").toFile()
        val outKoi8Repeat = Files.createTempFile("out-koi8-2-", ".epub").toFile()

        val source = TxtImporter.readRawTxtFile(rawFile)
        val pkgKoi8 = TxtImporter.packageToEpub(source, "ambiguous.txt", outKoi8, charsetOverride = "KOI8-U")
        val pkgCp1251 = TxtImporter.packageToEpub(source, "ambiguous.txt", outCp1251, charsetOverride = "windows-1251")
        val pkgKoi8Repeat = TxtImporter.packageToEpub(source, "ambiguous.txt", outKoi8Repeat, charsetOverride = "KOI8-U")

        // Same source SHA-256 across all interpretations
        assertEquals(pkgKoi8.sourceSha256, pkgCp1251.sourceSha256)
        assertEquals(pkgKoi8.sourceSha256, pkgKoi8Repeat.sourceSha256)

        // Reproducible derived SHA-256 for repeated import with same interpretation
        assertEquals(pkgKoi8.derivedSha256, pkgKoi8Repeat.derivedSha256)
        assertEquals(
            TxtImporter.derivedIdentitySha256(source.sourceSha256, "KOI8-U"),
            pkgKoi8.derivedSha256,
        )

        // Distinct derived SHA-256 for different interpretation of the exact same bytes
        assertNotEquals(pkgKoi8.derivedSha256, pkgCp1251.derivedSha256)

        // Both EPUBs preserve exact unmodified original bytes in META-INF/holos-source.txt
        ZipFile(outKoi8).use { z ->
            assertArrayEquals(rawBytes, z.getInputStream(z.getEntry(TxtImporter.SOURCE_ENTRY_PATH)).readBytes())
            val metaJson = z.getInputStream(z.getEntry(TxtImporter.SOURCE_META_ENTRY_PATH)).bufferedReader().readText()
            assertTrue(metaJson.contains("\"charset\":\"KOI8-U\""))
            assertTrue(metaJson.contains("\"charsetOverride\":true"))
            assertTrue(metaJson.contains("\"derivedSha256\":\"${pkgKoi8.derivedSha256}\""))
            val opf = z.getInputStream(z.getEntry("OEBPS/package.opf")).bufferedReader().readText()
            assertTrue(opf.contains("urn:holos:txt:${pkgKoi8.derivedSha256}"))
            assertTrue(opf.contains("urn:holos:source:sha256:${pkgKoi8.sourceSha256}"))
        }
        ZipFile(outCp1251).use { z ->
            assertArrayEquals(rawBytes, z.getInputStream(z.getEntry(TxtImporter.SOURCE_ENTRY_PATH)).readBytes())
        }

        // Visible paragraph anchors preserved
        val parsed = EpubStreamingParser.parsePackage(outKoi8)
        ZipFile(outKoi8).use { z ->
            val ch1 = EpubStreamingParser.parseChapterWithAnchors(z, parsed.spine.first())
            assertTrue(ch1.anchorToBlock.containsKey("p-1"))
            assertTrue(ch1.blocks.any { it.text.contains("Привіт світ! Їжак і ґава у гаю.") })
        }
    }

    @Test
    fun registryHandlesMisleadingMimeExtensionAndDotTextFolderFilter() {
        // 1. Misleading .txt extension on actual EPUB bytes -> Format.EPUB
        val epubAsTxt = tempFile("disguised.txt", minimalEpubBytes())
        assertEquals(
            BookImportRegistry.Format.EPUB,
            BookImportRegistry.detectFormat(epubAsTxt, "disguised.txt", "text/plain"),
        )
        assertFalse(BookImportRegistry.isTextImportCandidate(epubAsTxt, "disguised.txt", "text/plain"))

        // 2. Misleading .txt extension on actual FB2 XML -> Format.FB2
        val fb2Bytes = """<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"><body><p>Hi</p></body></FictionBook>"""
            .toByteArray(Charsets.UTF_8)
        val fb2AsTxt = tempFile("book.txt", fb2Bytes)
        assertEquals(
            BookImportRegistry.Format.FB2,
            BookImportRegistry.detectFormat(fb2AsTxt, "book.txt", "text/plain"),
        )
        assertFalse(BookImportRegistry.isTextImportCandidate(fb2AsTxt, "book.txt", "text/plain"))

        // 3. Misleading .bin extension with text/plain MIME -> Format.TXT
        val txtAsBin = tempFile("document.bin", "Hello world\n\nSecond paragraph.".toByteArray(Charsets.UTF_8))
        assertEquals(
            BookImportRegistry.Format.TXT,
            BookImportRegistry.detectFormat(txtAsBin, "document.bin", "text/plain; charset=utf-8"),
        )
        assertTrue(BookImportRegistry.isTextImportCandidate(txtAsBin, "document.bin", "text/plain"))

        // 4. .text extension detection, folder filter, and title stripping alongside .txt
        val dotText = tempFile("novel.text", "Chapter 1\n\nSome prose.".toByteArray(Charsets.UTF_8))
        assertEquals(BookImportRegistry.Format.TXT, BookImportRegistry.detectFormat(dotText, "novel.text"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("novel.text", "application/octet-stream"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("novel.txt", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("unknown.bin", "text/plain; charset=utf-8"))
        assertFalse(BookImportRegistry.isSupportedFolderImportFile("archive.zip", "application/zip"))
        assertEquals("novel", BookImportRegistry.stripKnownExtension("novel.text"))
        assertEquals("novel", BookImportRegistry.stripKnownExtension("novel.txt"))

        // 5. Picker MIME table includes #202 document MIME types
        val mimes = BookImportRegistry.PICKER_MIME_TYPES.toSet()
        assertTrue("text/plain" in mimes)
        assertTrue("text/markdown" in mimes)
        assertTrue("text/html" in mimes)
        assertTrue("application/rtf" in mimes)
        assertTrue("text/rtf" in mimes)
    }
}
