package com.holos.reader.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset
import java.util.zip.ZipFile

class MarkdownImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val tinyPngBytes: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x04, 0x00, 0x00, 0x00, 0xB5.toByte(), 0x1C, 0x0C,
        0x02, 0x00, 0x00, 0x00, 0x0B, 0x49, 0x44, 0x41,
        0x54, 0x78, 0xDA.toByte(), 0x63, 0x64, 0xF8.toByte(), 0x0F, 0x00,
        0x01, 0x05, 0x01, 0x02, 0x27, 0x1E, 0x3F, 0xE3.toByte(),
        0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
    )

    @Test
    fun nestedHeadingsRepeatedAnchorsTocOrderAndDeterministicPackaging() {
        val md = """
            ---
            title: Architecture Handbook
            author: Jane Doe
            lang: en
            ---

            # Overview

            Intro paragraph with a [jump to second overview](#overview-2).

            ## Details

            First details body.

            ### Deep Note

            Three-level nesting check.

            # Overview

            Second overview body.

            ## Details

            Second details body.
        """.trimIndent()

        val mdFile = tempFolder.newFile("handbook.md").apply { writeText(md, Charsets.UTF_8) }
        val out1 = tempFolder.newFile("handbook_1.epub")
        val out2 = tempFolder.newFile("handbook_2.epub")

        val source = MarkdownImporter.readRawMarkdownFile(mdFile)
        val res1 = MarkdownImporter.packageToEpub(source, "handbook.md", out1)
        val res2 = MarkdownImporter.packageToEpub(source, "handbook.md", out2)

        assertEquals(res1.sourceSha256, res2.sourceSha256)
        assertArrayEquals("Packaged EPUB must be byte-for-byte deterministic", out1.readBytes(), out2.readBytes())
        assertEquals("Architecture Handbook", res1.title)
        assertEquals("Jane Doe", res1.author)
        assertEquals("en", res1.language)
        assertEquals(5, res1.headingCount)

        val pkg = EpubStreamingParser.parsePackage(out1)
        assertEquals("Architecture Handbook", pkg.title)
        assertEquals("Jane Doe", pkg.author)
        assertEquals(2, pkg.spine.size)
        assertEquals(5, pkg.toc.size)

        // Verify nested TOC hierarchy & exact order
        assertEquals(listOf("Overview", "Details", "Deep Note", "Overview", "Details"), pkg.toc.map { it.title })
        assertEquals(listOf(0, 1, 2, 0, 1), pkg.toc.map { it.depth })

        // Repeated headings MUST receive distinct anchors
        val fragments = pkg.toc.map { it.effectiveFragment() }
        assertEquals(listOf("overview", "details", "deep-note", "overview-2", "details-2"), fragments)
        assertEquals(fragments.size, fragments.toSet().size)

        // Verify preserved original bytes, source identity urn:holos:md:<sha256>, and anchor resolution
        ZipFile(out1).use { zip ->
            val preserved = EpubStreamingParser.extractEntryBytes(zip, MarkdownImporter.SOURCE_ENTRY_PATH)
            assertNotNull(preserved)
            assertArrayEquals(md.toByteArray(Charsets.UTF_8), preserved)

            val opf = String(EpubStreamingParser.extractEntryBytes(zip, "OEBPS/package.opf")!!, Charsets.UTF_8)
            assertTrue(opf.contains("urn:holos:md:${source.sourceSha256}"))

            val ch0 = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[0])
            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[1])
            assertTrue(ch0.anchorToBlock.containsKey("overview"))
            assertTrue(ch0.anchorToBlock.containsKey("details"))
            assertTrue(ch0.anchorToBlock.containsKey("deep-note"))
            assertTrue(ch1.anchorToBlock.containsKey("overview-2"))
            assertTrue(ch1.anchorToBlock.containsKey("details-2"))

            // Internal link resolved across chapters to ch0002.xhtml#overview-2
            val link = ch0.blocks.flatMap { it.links }.firstOrNull { it.href.endsWith("#overview-2") }
            assertNotNull("Expected internal anchor link to resolve to #overview-2", link)
            assertEquals("ch0002.xhtml#overview-2", link!!.href)
        }
    }

    @Test
    fun literalFormattingCharactersCodeSpansAndFencedCodeBlocks() {
        val md = """
            # Literal & Code Test

            Math 2 * 3 * 4 and snake_case_identifier and \*not italic\* and \_not em\_ and 5 < 10 & 10 > 5.

            Inline `code *with* _literal_ [chars]` and ``double `tick` with **stars**``.

            ```kotlin
            // # Not a heading
            val expr = a * b + foo_bar_baz
            ```
        """.trimIndent()

        val mdFile = tempFolder.newFile("literal.md").apply { writeText(md, Charsets.UTF_8) }
        val out = tempFolder.newFile("literal.epub")
        val source = MarkdownImporter.readRawMarkdownFile(mdFile)
        val res = MarkdownImporter.packageToEpub(source, "literal.md", out)
        assertEquals(1, res.headingCount) // `# Not a heading` inside code fence must NOT become a heading

        val pkg = EpubStreamingParser.parsePackage(out)
        ZipFile(out).use { zip ->
            val chHtml = String(EpubStreamingParser.extractEntryBytes(zip, pkg.spine[0].href)!!, Charsets.UTF_8)
            assertFalse("Intraword underscores must not create <em>", chHtml.contains("snake<em>case</em>"))
            assertFalse("Math asterisks must not create <em>", chHtml.contains("2 <em>"))
            assertFalse("Escaped asterisks must not create <em>", chHtml.contains("<em>not italic</em>"))
            assertTrue(chHtml.contains("<code>code *with* _literal_ [chars]</code>"))
            assertTrue(chHtml.contains("<code>double `tick` with **stars**</code>"))
            assertTrue(chHtml.contains("// # Not a heading"))

            val parsed = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[0])
            val allText = parsed.blocks.joinToString("\n") { it.text }
            assertTrue(allText.contains("2 * 3 * 4"))
            assertTrue(allText.contains("snake_case_identifier"))
            assertTrue(allText.contains("*not italic*"))
            assertTrue(allText.contains("_not em_"))
            assertTrue(allText.contains("5 < 10 & 10 > 5"))
            assertTrue(allText.contains("double `tick` with **stars**"))
        }
    }

    @Test
    fun paragraphsVsWrappedLinesListsEmphasisLinksAndFootnotes() {
        val md = """
            # Розділ 1

            М'яко перенесений
            рядок має злитися
            в єдиний абзац[^note1].

            Жорсткий перенос  
            на новому рядку.

            - **Жирний** і *курсив* та ~~закреслений~~
              - Вкладений пункт із [посиланням][ref1]
            - [x] Виконане завдання

            1. Перший нумерований
            2. Другий з <https://example.org/test> та [небезпечним](javascript:alert(1))

            > Цитата з Карпат.

            [^note1]: Пояснення до першого абзацу.
            [ref1]: https://example.org/docs "Документація"
        """.trimIndent()

        val mdFile = tempFolder.newFile("features.md").apply { writeText(md, Charsets.UTF_8) }
        val out = tempFolder.newFile("features.epub")
        val res = MarkdownImporter.packageToEpub(MarkdownImporter.readRawMarkdownFile(mdFile), "features.md", out)
        assertEquals("uk", res.language)
        assertEquals(1, res.footnoteCount)
        assertEquals(2, res.chapterCount) // ch0001 + ch_notes

        val pkg = EpubStreamingParser.parsePackage(out)
        ZipFile(out).use { zip ->
            val ch0Html = String(EpubStreamingParser.extractEntryBytes(zip, pkg.spine[0].href)!!, Charsets.UTF_8)
            assertTrue("Soft-wrapped lines should join with spaces", ch0Html.contains("М'яко перенесений рядок має злитися в єдиний абзац"))
            assertTrue("Hard line break should emit <br/>", ch0Html.contains("Жорсткий перенос<br/>на новому рядку."))
            assertTrue(ch0Html.contains("<strong>Жирний</strong>"))
            assertTrue(ch0Html.contains("<em>курсив</em>"))
            assertTrue(ch0Html.contains("<del>закреслений</del>"))
            assertTrue(ch0Html.contains("☑ Виконане завдання"))
            assertTrue(ch0Html.contains("""href="https://example.org/docs""""))
            assertTrue(ch0Html.contains("""href="https://example.org/test""""))
            assertFalse("javascript: URLs must be stripped", ch0Html.contains("javascript:"))
            assertTrue(ch0Html.contains("""epub:type="noteref""""))

            val notesHtml = String(EpubStreamingParser.extractEntryBytes(zip, pkg.spine[1].href)!!, Charsets.UTF_8)
            assertTrue(notesHtml.contains("""epub:type="footnote""""))
            assertTrue(notesHtml.contains("Пояснення до першого абзацу."))
            assertTrue(notesHtml.contains("""epub:type="backlink""""))

            val parsedCh0 = EpubStreamingParser.parseChapterWithAnchors(zip, pkg.spine[0])
            assertTrue(parsedCh0.blocks.any { it.type == BlockType.LIST_ITEM })
            assertTrue(parsedCh0.blocks.any { it.type == BlockType.BLOCKQUOTE })
            assertTrue(parsedCh0.blocks.flatMap { it.links }.any { it.isNoteRef })
        }
    }

    @Test
    fun localResourceMappingUnavailableRelativeAndExternalImagesWithoutFetch() {
        val md = """
            # Resources Test

            ![Embedded chart](images/chart.png)

            ![Missing diagram](images/missing_diagram.png)

            ![Traversal blocked](../outside/secret.png)

            ![Remote blocked](https://example.invalid/should-never-fetch.png)
        """.trimIndent()

        val mdFile = tempFolder.newFile("resources.md").apply { writeText(md, Charsets.UTF_8) }
        val out = tempFolder.newFile("resources.epub")
        var resolverCalls = 0
        val res = MarkdownImporter.packageToEpub(
            source = MarkdownImporter.readRawMarkdownFile(mdFile),
            displayName = "resources.md",
            outFile = out,
            localResourceResolver = { relPath ->
                resolverCalls++
                if (relPath == "images/chart.png") tinyPngBytes else null
            },
        )

        assertEquals(1, res.embeddedResourceCount)
        assertEquals(2, resolverCalls) // chart.png + missing_diagram.png; traversal & external never passed to resolver
        assertTrue(res.missingResourceRefs.contains("images/missing_diagram.png"))
        assertTrue(res.missingResourceRefs.contains("../outside/secret.png"))
        assertEquals(listOf("https://example.invalid/should-never-fetch.png"), res.skippedExternalRefs)

        val pkg = EpubStreamingParser.parsePackage(out)
        ZipFile(out).use { zip ->
            val embeddedBytes = EpubStreamingParser.extractEntryBytes(zip, "OEBPS/images/res_001.png")
            assertNotNull(embeddedBytes)
            assertArrayEquals(tinyPngBytes, embeddedBytes)

            val chHtml = String(EpubStreamingParser.extractEntryBytes(zip, pkg.spine[0].href)!!, Charsets.UTF_8)
            assertTrue(chHtml.contains("""<img src="images/res_001.png" alt="Embedded chart"/>"""))
            assertFalse("External image URL must not appear in <img src>", chHtml.contains("<img src=\"https://"))
            assertTrue(chHtml.contains("Missing diagram"))
            assertTrue(chHtml.contains("Remote blocked"))

            val metaJson = String(EpubStreamingParser.extractEntryBytes(zip, MarkdownImporter.SOURCE_META_ENTRY_PATH)!!, Charsets.UTF_8)
            assertTrue(metaJson.contains("images/missing_diagram.png"))
            assertTrue(metaJson.contains("https://example.invalid/should-never-fetch.png"))
        }
    }

    @Test
    fun cyrillicCp1251RepeatedHeadingsAndRegistryRouting() {
        val text = "# Подорож\n\n## Вступ\n\nКириличний текст у windows-1251.\n\n## Вступ\n\nДругий розділ.\n"
        val raw = text.toByteArray(Charset.forName("windows-1251"))
        val mdFile = tempFolder.newFile("cp1251_notes.md").apply { writeBytes(raw) }
        val out = tempFolder.newFile("cp1251_notes.epub")

        val prepared = BookImportRegistry.prepareStagedFile(mdFile, "ignored", "cp1251_notes.md", out)
        assertEquals(BookImportRegistry.Format.MARKDOWN, prepared.format)
        assertTrue(prepared.ownsEpubFile)
        assertEquals("cp1251_notes", prepared.displayTitleFallback)
        assertTrue(BookImportRegistry.PICKER_MIME_TYPES.contains("text/markdown"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("notes.md", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("guide.markdown", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("readme", "text/markdown"))

        val pkg = EpubStreamingParser.parsePackage(out)
        val tocFrags = pkg.toc.map { it.effectiveFragment() }
        assertTrue(tocFrags.contains("vstup"))
        assertTrue(tocFrags.contains("vstup-2"))
        assertNotEquals(tocFrags.indexOf("vstup"), tocFrags.indexOf("vstup-2"))

        ZipFile(out).use { zip ->
            val preserved = EpubStreamingParser.extractEntryBytes(zip, MarkdownImporter.SOURCE_ENTRY_PATH)
            assertArrayEquals(raw, preserved)
        }
    }

    @Test(expected = MarkdownImportException::class)
    fun rejectsBinaryNulPayload() {
        val bad = tempFolder.newFile("binary.md").apply { writeBytes(byteArrayOf(0x23, 0x20, 0x00, 0x41, 0x42)) }
        val out = tempFolder.newFile("binary.epub")
        MarkdownImporter.packageToEpub(MarkdownImporter.readRawMarkdownFile(bad), "binary.md", out)
    }

    @Test(expected = MarkdownImportException::class)
    fun rejectsEmptyPayload() {
        val empty = tempFolder.newFile("empty.md")
        MarkdownImporter.readRawMarkdownFile(empty)
    }
}
