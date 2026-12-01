package com.holos.reader.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset
import java.util.zip.ZipFile

class TxtImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleUkrainianMultiChapterText(): String = """
        Невелика передмова перед першим розділом.
        Вона складається з двох рядків, об'єднаних в один абзац.

        Розділ 1. Початок подорожі

        Реве та стогне Дніпр широкий,
        сердитий вітер завива.

        * * *

        Другий абзац першого розділу з українськими літерами: їжак, єдність, ґанок, іскра.

        Розділ 2: Карпатська стежка

        Унікальний маркер пошуку: карпатський водоспад і зоряне небо.

        Епілог

        Фінальний абзац книги зберігає порядок читання.
    """.trimIndent()

    @Test
    fun ukrainianUtf8_parsesParagraphsChaptersTocAnchorsAndPreservesSource() {
        val rawBytes = sampleUkrainianMultiChapterText().toByteArray(Charsets.UTF_8)
        val txtFile = tempFolder.newFile("podorozh_utf8.txt").apply { writeBytes(rawBytes) }
        val outEpub = tempFolder.newFile("podorozh_utf8.epub")

        val prepared = BookImportRegistry.prepareStagedFile(
            stagedRawFile = txtFile,
            rawSha256 = "ignored-for-txt",
            displayName = "podorozh_utf8.txt",
            packagedEpubTarget = outEpub,
        )
        assertEquals(BookImportRegistry.Format.TXT, prepared.format)
        assertTrue(prepared.ownsEpubFile)
        assertEquals("podorozh_utf8", prepared.displayTitleFallback)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals("podorozh_utf8", meta.title)
        assertEquals("uk", meta.language)
        // Front matter + Розділ 1 + Розділ 2 + Епілог = 4 spine items
        assertEquals(4, meta.spine.size)
        assertEquals(4, meta.toc.size)
        assertEquals("podorozh_utf8", meta.toc[0].title)
        assertEquals("Розділ 1. Початок подорожі", meta.toc[1].title)
        assertEquals("Розділ 2: Карпатська стежка", meta.toc[2].title)
        assertEquals("Епілог", meta.toc[3].title)

        ZipFile(outEpub).use { zip ->
            val savedSource = EpubStreamingParser.extractEntryBytes(zip, TxtImporter.SOURCE_ENTRY_PATH)
            assertArrayEquals(rawBytes, savedSource)

            val sourceMetaBytes = EpubStreamingParser.extractEntryBytes(zip, TxtImporter.SOURCE_META_ENTRY_PATH)
            assertNotNull(sourceMetaBytes)
            val sourceMetaJson = String(sourceMetaBytes!!, Charsets.UTF_8)
            assertTrue(sourceMetaJson.contains(""""sourceFormat":"txt""""))
            assertTrue(sourceMetaJson.contains(""""charset":"UTF-8""""))

            val ch0 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            assertTrue(ch0.blocks.any { it.text.contains("Невелика передмова") && it.text.contains("об'єднаних в один абзац") })
            assertTrue(ch0.anchorToBlock.containsKey("p-1"))

            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])
            assertTrue(ch1.blocks.any { it.text.contains("Реве та стогне Дніпр широкий, сердитий вітер завива.") })
            assertTrue(ch1.blocks.any { it.text.contains("їжак, єдність, ґанок, іскра") })
            assertTrue(ch1.anchorToBlock.containsKey("ch-2"))

            val ch2 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[2])
            assertTrue(ch2.blocks.any { it.text.contains("карпатський водоспад") })
        }
    }

    @Test
    fun ukrainianUtf8WithBom_stripsBomAndDecodesCleanly() {
        val text = "Розділ 1\n\nТекст з UTF-8 BOM та літерами є, і, ї, ґ."
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val raw = bom + text.toByteArray(Charsets.UTF_8)

        val decoded = TxtImporter.decodeBytes(raw)
        assertEquals("UTF-8", decoded.charsetName)
        assertTrue(decoded.hadBom)
        assertFalse(decoded.text.startsWith("\uFEFF"))
        assertTrue(decoded.text.contains("є, і, ї, ґ"))
    }

    @Test
    fun windows1251Ukrainian_autoDetectsWithoutBom() {
        val text = """
            Розділ 1. Київський ранок

            Сонце піднімалося над Дніпром, осяваючи золоті бані соборів і тихі вулиці Подолу.
            Перехожі поспішали у своїх справах, відчуваючи свіжий весняний вітер.

            Розділ 2. Вечірня розмова

            У затишній кав'ярні на розі вулиці обговорювали нову книжку та плани на подорож.
        """.trimIndent()
        val cp1251 = Charset.forName("windows-1251")
        val raw = text.toByteArray(cp1251)

        val decoded = TxtImporter.decodeBytes(raw)
        assertEquals("windows-1251", decoded.charsetName)
        assertFalse(decoded.hadBom)
        assertTrue(decoded.text.contains("Київський ранок"))
        assertTrue(decoded.text.contains("кав'ярні"))

        val txtFile = tempFolder.newFile("kyiv_cp1251.txt").apply { writeBytes(raw) }
        val outEpub = tempFolder.newFile("kyiv_cp1251.epub")
        val prepared = BookImportRegistry.prepareStagedFile(txtFile, "ignored", "kyiv_cp1251.txt", outEpub)
        assertEquals(BookImportRegistry.Format.TXT, prepared.format)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals(2, meta.spine.size)
        assertEquals("Розділ 1. Київський ранок", meta.toc[0].title)
        assertEquals("Розділ 2. Вечірня розмова", meta.toc[1].title)

        ZipFile(outEpub).use { zip ->
            assertArrayEquals(raw, EpubStreamingParser.extractEntryBytes(zip, TxtImporter.SOURCE_ENTRY_PATH))
        }
    }

    @Test
    fun koi8uUkrainian_autoDetectsWithoutBom() {
        val text = """
            Розділ 1. Львівська історія

            Старовинні вулиці Львова бережуть спогади про давні часи, майстрів і мандрівників.
            Теплий дощ стукав по бруківці, а в вікнах будинків світилися жовті вогники.
        """.trimIndent()
        val koi8u = Charset.forName("KOI8-U")
        val raw = text.toByteArray(koi8u)

        val decoded = TxtImporter.decodeBytes(raw)
        assertEquals("KOI8-U", decoded.charsetName)
        assertTrue(decoded.text.contains("Львівська історія"))
        assertTrue(decoded.text.contains("бруківці"))
    }

    @Test
    fun cp1252WesternEuropean_autoDetectsWithoutBom() {
        val text = """
            Chapter 1: Café Résumé

            René visited the naïve café in Montréal — “a truly wonderful afternoon,” he remarked.
            The façade looked über-classic in the warm autumn light, costing only €12.
        """.trimIndent()
        val cp1252 = Charset.forName("windows-1252")
        val raw = text.toByteArray(cp1252)

        val decoded = TxtImporter.decodeBytes(raw)
        assertEquals("windows-1252", decoded.charsetName)
        assertTrue(decoded.text.contains("Café Résumé"))
        assertTrue(decoded.text.contains("Montréal"))
        assertTrue(decoded.text.contains("€12"))
    }

    @Test
    fun utf16LeAndUtf16BeBom_decodeUkrainianAndEnglishCleanly() {
        val text = "Chapter 1\n\nПривіт, світ! Ukrainian UTF-16 test.\n\nChapter 2\n\nДругий розділ."

        val leBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val leBytes = leBom + text.toByteArray(Charsets.UTF_16LE)
        val decodedLe = TxtImporter.decodeBytes(leBytes)
        assertEquals("UTF-16LE", decodedLe.charsetName)
        assertTrue(decodedLe.hadBom)
        assertTrue(decodedLe.text.contains("Привіт, світ!"))

        val beBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        val beBytes = beBom + text.toByteArray(Charsets.UTF_16BE)
        val decodedBe = TxtImporter.decodeBytes(beBytes)
        assertEquals("UTF-16BE", decodedBe.charsetName)
        assertTrue(decodedBe.hadBom)
        assertTrue(decodedBe.text.contains("Другий розділ."))

        val txtFile = tempFolder.newFile("utf16le_book.txt").apply { writeBytes(leBytes) }
        val outEpub = tempFolder.newFile("utf16le_book.epub")
        BookImportRegistry.prepareStagedFile(txtFile, "ignored", "utf16le_book.txt", outEpub)
        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals(2, meta.spine.size)
        assertEquals("Chapter 1", meta.toc[0].title)
        assertEquals("Chapter 2", meta.toc[1].title)
    }

    @Test
    fun explicitCharsetOverride_worksAndRejectsUnsupported() {
        val text = "Простий рядок кирилицею"
        val raw = text.toByteArray(Charset.forName("windows-1251"))
        val decoded = TxtImporter.decodeBytes(raw, charsetOverride = "cp1251")
        assertEquals("windows-1251", decoded.charsetName)
        assertEquals(text, decoded.text)

        try {
            TxtImporter.decodeBytes(raw, charsetOverride = "EBCDIC-999")
            fail("Expected TxtImportException for unsupported charset override")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("Unsupported", ignoreCase = true))
        }
    }

    @Test
    fun conservativeChapterHeadings_detectsExplicitAndRomanWithoutFalsePositives() {
        val text = """
            Prologue

            It began on a quiet evening.

            I

            "Yes."

            "Who is there?"

            I walked down the hall without stopping.

            II

            The second Roman section continues the story.

            Chapter 3: The Return

            Everything came together at last.
        """.trimIndent()
        val txtFile = tempFolder.newFile("roman_and_chapters.txt").apply { writeText(text, Charsets.UTF_8) }
        val outEpub = tempFolder.newFile("roman_and_chapters.epub")
        BookImportRegistry.prepareStagedFile(txtFile, "ignored", "roman_and_chapters.txt", outEpub)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals(4, meta.spine.size)
        assertEquals(listOf("Prologue", "I", "II", "Chapter 3: The Return"), meta.toc.map { it.title })
    }

    @Test
    fun singleChapterFallback_doesNotSplitPlainProseOrIsolatedPronounI() {
        val text = """
            Це звичайний текст без жодного заголовка розділу.
            Другий рядок того ж абзацу.

            I

            Коротка репліка не повинна створювати розділ.

            Частина людей пішла додому ще до заходу сонця.
        """.trimIndent()
        val txtFile = tempFolder.newFile("plain_notes.txt").apply { writeText(text, Charsets.UTF_8) }
        val outEpub = tempFolder.newFile("plain_notes.epub")
        val source = TxtImporter.readRawTxtFile(txtFile)
        val res = TxtImporter.packageToEpub(source, "plain_notes.txt", outEpub)

        assertEquals(1, res.chapterCount)
        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals(1, meta.spine.size)
        assertEquals(1, meta.toc.size)
        assertEquals("plain_notes", meta.toc[0].title)
    }

    @Test
    fun malformedEmptyBinaryAndOversizedLineInputs_failCleanly() {
        // 1. Empty file
        val emptyFile = tempFolder.newFile("empty.txt")
        try {
            TxtImporter.readRawTxtFile(emptyFile)
            fail("Expected TxtImportException for empty file")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("empty", ignoreCase = true))
        }

        // 2. Whitespace-only file
        val wsBytes = "   \r\n\t  \n ".toByteArray(Charsets.UTF_8)
        try {
            TxtImporter.decodeBytes(wsBytes)
            fail("Expected TxtImportException for whitespace-only file")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("no readable text", ignoreCase = true))
        }

        // 3. Binary payload with NUL bytes
        val binary = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01, 0x02, 0x03)
        try {
            TxtImporter.decodeBytes(binary)
            fail("Expected TxtImportException for binary payload")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("binary", ignoreCase = true))
        }

        // 4. Malformed odd-byte UTF-16LE BOM
        val oddUtf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41, 0x00, 0x42)
        try {
            TxtImporter.decodeBytes(oddUtf16)
            fail("Expected TxtImportException for odd-length UTF-16LE")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("UTF-16LE", ignoreCase = true))
        }

        // 5. UTF-32 BOM rejected cleanly
        val utf32 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00, 0x41, 0x00, 0x00, 0x00)
        try {
            TxtImporter.decodeBytes(utf32)
            fail("Expected TxtImportException for UTF-32")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("UTF-32", ignoreCase = true))
        }

        // 6. Invalid UTF-8 bytes after UTF-8 BOM
        val badUtf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0xFF.toByte(), 0xFE.toByte())
        try {
            TxtImporter.decodeBytes(badUtf8Bom)
            fail("Expected TxtImportException for corrupt UTF-8 with BOM")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("UTF-8", ignoreCase = true))
        }

        // 7. Excessive line count rejected cleanly
        val tooManyLines = "\n".repeat(TxtImporter.MAX_LINES + 5) + "end"
        val tooManyFile = tempFolder.newFile("too_many_lines.txt").apply { writeText(tooManyLines, Charsets.UTF_8) }
        val tooManyOut = tempFolder.newFile("too_many_lines.epub")
        try {
            TxtImporter.packageToEpub(TxtImporter.readRawTxtFile(tooManyFile), "too_many_lines.txt", tooManyOut)
            fail("Expected TxtImportException for excessive lines")
        } catch (e: TxtImportException) {
            assertTrue(e.message.orEmpty().contains("lines", ignoreCase = true))
        }
    }

    @Test
    fun longUnwrappedParagraph_splitsCleanlyWithinBounds() {
        val longPara = ("слово ".repeat(4_000)).trim() // ~24,000 chars > MAX_PARAGRAPH_CHARS (16,384)
        val txtFile = tempFolder.newFile("long_para.txt").apply { writeText(longPara, Charsets.UTF_8) }
        val outEpub = tempFolder.newFile("long_para.epub")
        val res = TxtImporter.packageToEpub(TxtImporter.readRawTxtFile(txtFile), "long_para.txt", outEpub)

        assertTrue("Expected paragraph to be split into >= 2 chunks", res.paragraphCount >= 2)
        val meta = EpubStreamingParser.parsePackage(outEpub)
        ZipFile(outEpub).use { zip ->
            val ch = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            val bodyBlocks = ch.blocks.filter { it.type == BlockType.PARAGRAPH }
            assertTrue(bodyBlocks.size >= 2)
            assertTrue(bodyBlocks.all { it.text.length <= TxtImporter.MAX_PARAGRAPH_CHARS })
        }
    }

    @Test
    fun registrySupportAndZeroRegressionForEpubAndFb2() {
        assertTrue(BookImportRegistry.PICKER_MIME_TYPES.contains("text/plain"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("story.txt", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("notes", "text/plain"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("book.epub", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("book.fb2", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("book.fb2.zip", null))
        assertFalse(BookImportRegistry.isSupportedFolderImportFile("archive.zip", "application/zip"))
        assertEquals("story", BookImportRegistry.stripKnownExtension("story.txt"))
        assertEquals("book", BookImportRegistry.stripKnownExtension("book.epub"))
        assertEquals("book", BookImportRegistry.stripKnownExtension("book.fb2.zip"))

        val fakeEpub = tempFolder.newFile("corrupt.epub").apply { writeText("not a zip", Charsets.UTF_8) }
        assertEquals(BookImportRegistry.Format.EPUB, BookImportRegistry.detectFormat(fakeEpub, "corrupt.epub"))
    }
}
