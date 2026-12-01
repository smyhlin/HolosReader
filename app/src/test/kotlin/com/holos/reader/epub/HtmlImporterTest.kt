package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

class HtmlImporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Minimal valid 1x1 PNG
    private val tinyPngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    @Test
    fun directoryHtmlImportResolvesRelativeImagesCaptionsCssAndCrossChapterNotes() {
        val root = tmp.newFolder("html_book")
        val imagesDir = File(root, "images").apply { mkdirs() }
        val stylesDir = File(root, "styles").apply { mkdirs() }

        File(imagesDir, "carpathians.png").writeBytes(tinyPngBytes)
        File(stylesDir, "book.css").writeText(
            """
            @import url("https://cdn.example.com/blocked.css");
            .lead { font-weight: 700; font-style: italic; }
            .mono { font-family: monospace; }
            .secret-banner { display: none; }
            .unsafe { background-image: url("https://tracker.example.com/pixel.png"); width: expression(alert(1)); }
            .rtl-quote { direction: rtl; }
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val html = """
            <!DOCTYPE html>
            <html lang="uk">
            <head>
              <meta charset="UTF-8">
              <title>Карпатський Щоденник</title>
              <meta name="author" content="Олена Коваленко">
              <link rel="stylesheet" href="styles/book.css">
              <link rel="stylesheet" href="https://cdn.example.com/remote.css">
              <script>alert('xss')</script>
            </head>
            <body>
              <section id="sec-1">
                <h1 id="ch1">Розділ 1. Гірська стежка</h1>
                <p class="secret-banner">THIS HIDDEN BANNER MUST NOT APPEAR</p>
                <p>Перший абзац із <span class="lead">важливим акцентом</span> та приміткою<sup><a id="ref-1" href="#fn-1">1</a></sup>.</p>
                <p>Код маршруту: <span class="mono">UA-CARP-202</span>.</p>
                <figure id="fig-1">
                  <img src="images/carpathians.png" alt="Світанок у Карпатах">
                  <figcaption>Рис. 1. Світанок над хребтом Чорногора.</figcaption>
                </figure>
                <h2 id="sub-1-1">1.1. Підйом на полонину</h2>
                <p>Перейти до <a href="#ch2">другого розділу</a> або <a href="https://example.org/ext">зовнішнього ресурсу</a>.</p>
                <img src="https://cdn.example.com/remote-photo.png" alt="Дистанційна ілюстрація">
              </section>
              <section id="sec-2">
                <h1 id="ch2">Розділ 2. Вечірній табір</h1>
                <p class="rtl-quote">שלום עולם</p>
                <p>Унікальний маркер пошуку: карпатський кришталевий перевал.</p>
                <aside id="fn-1" epub:type="footnote">
                  Примітка 1: Чорногора — найвищий гірський масив Українських Карпат.
                </aside>
              </section>
            </body>
            </html>
        """.trimIndent()

        val htmlFile = File(root, "journal.html").apply { writeText(html, Charsets.UTF_8) }
        val outEpub = tmp.newFile("journal.epub")
        val externalFetchCount = AtomicInteger(0)

        val source = HtmlImporter.readRawHtmlFile(htmlFile)
        val result = HtmlImporter.packageToEpub(
            source = source,
            displayName = htmlFile.name,
            outputEpubFile = outEpub,
            resourceResolver = FileDirectoryResourceResolver(rootDir = root),
            options = HtmlImporter.HtmlImportOptions(
                allowExternalResources = false,
                externalResourceFetcher = { _, _ ->
                    externalFetchCount.incrementAndGet()
                    error("Must never invoke external fetcher in offline mode")
                },
            ),
        )

        assertEquals(0, externalFetchCount.get())
        assertEquals("Карпатський Щоденник", result.title)
        assertEquals("Олена Коваленко", result.author)
        assertEquals("uk", result.language)
        assertEquals(2, result.chapterCount)
        assertEquals(3, result.headingCount)
        assertEquals(1, result.embeddedImages.size)
        assertEquals(listOf("styles/book.css"), result.embeddedStylesheets)
        assertTrue(result.cssRulesApplied >= 4)
        assertTrue(result.skippedExternalResources.contains("https://cdn.example.com/remote.css"))
        assertTrue(result.skippedExternalResources.contains("https://cdn.example.com/blocked.css"))
        assertTrue(result.skippedExternalResources.contains("https://tracker.example.com/pixel.png"))
        assertTrue(result.skippedExternalResources.contains("https://cdn.example.com/remote-photo.png"))
        assertNotEquals(result.sourceSha256, result.bundleSha256)

        ZipFile(outEpub).use { zip ->
            val preservedSource = zip.getInputStream(zip.getEntry(HtmlImporter.SOURCE_ENTRY_PATH)).readBytes()
            assertEquals(html, String(preservedSource, Charsets.UTF_8))

            val metaJson = zip.getInputStream(zip.getEntry(HtmlImporter.SOURCE_META_ENTRY_PATH)).bufferedReader().readText()
            assertTrue(metaJson.contains("\"sourceFormat\": \"html\""))
            assertTrue(metaJson.contains(result.sourceSha256))
            assertTrue(metaJson.contains(result.bundleSha256))

            val localCss = zip.getInputStream(zip.getEntry("OEBPS/styles/local.css")).bufferedReader().readText()
            assertTrue(localCss.contains("font-weight: 700"))
            assertFalse(localCss.contains("tracker.example.com"))
            assertFalse(localCss.contains("expression("))
            assertFalse(localCss.contains("@import"))
        }

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals("Карпатський Щоденник", meta.title)
        assertEquals(2, meta.spine.size)
        assertEquals(3, meta.toc.size)
        assertEquals(0, meta.toc[0].depth)
        assertEquals(1, meta.toc[1].depth)
        assertEquals("sub-1-1", meta.toc[1].fragment)

        val (ch1, ch2) = ZipFile(outEpub).use { zip ->
            EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0]) to
                EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])
        }

        assertFalse(ch1.blocks.any { it.text.contains("THIS HIDDEN BANNER") })
        assertFalse(ch1.blocks.any { it.text.contains("alert('xss')") })

        val imgBlock = ch1.blocks.firstOrNull { it.type == BlockType.IMAGE }
        assertNotNull("Expected embedded relative image block", imgBlock)
        assertTrue(imgBlock!!.imageEntryPath!!.endsWith(".png"))
        val captionBlock = ch1.blocks.firstOrNull { it.type == BlockType.CAPTION }
        assertNotNull("Expected figcaption block", captionBlock)
        assertTrue(captionBlock!!.text.contains("Чорногора"))

        val leadBlock = ch1.blocks.first { it.text.contains("важливим акцентом") }
        assertTrue(leadBlock.spans.any { it.style == SpanStyle.BOLD })
        assertTrue(leadBlock.spans.any { it.style == SpanStyle.ITALIC })
        val monoBlock = ch1.blocks.first { it.text.contains("UA-CARP-202") }
        assertTrue(monoBlock.spans.any { it.style == SpanStyle.CODE })

        val noteRefLink = leadBlock.links.firstOrNull { it.isNoteRef }
        assertNotNull("Expected noteref link in chapter 1", noteRefLink)
        val resolvedNote = EpubNavigationHelper.resolveInternalLinkTarget(
            rawHref = noteRefLink!!.href,
            currentSpineIndex = 0,
            currentChapterHref = meta.spine[0].href,
            spine = meta.spine,
        )
        assertNotNull(resolvedNote)
        assertEquals(1, resolvedNote!!.spineIndex)
        assertEquals("fn-1", resolvedNote.fragment)
        val fnBlockIdx = EpubNavigationHelper.resolveFragmentBlock(ch2, resolvedNote.fragment)
        assertNotNull(fnBlockIdx)
        val preview = EpubNavigationHelper.extractFootnotePreviewText(ch2, fnBlockIdx!!)
        assertTrue(preview.contains("Чорногора"))

        val backLink = ch2.blocks[fnBlockIdx].links.firstOrNull { it.isBacklink }
        assertNotNull("Expected backlink in footnote", backLink)
        val resolvedBack = EpubNavigationHelper.resolveInternalLinkTarget(
            rawHref = backLink!!.href,
            currentSpineIndex = 1,
            currentChapterHref = meta.spine[1].href,
            spine = meta.spine,
        )
        assertNotNull(resolvedBack)
        assertEquals(0, resolvedBack!!.spineIndex)
        assertEquals("ref-1", resolvedBack.fragment)

        val extBlock = ch1.blocks.first { it.text.contains("зовнішнього ресурсу") }
        val extLink = extBlock.links.first { it.href.startsWith("https://") }
        assertNull(
            EpubNavigationHelper.resolveInternalLinkTarget(
                rawHref = extLink.href,
                currentSpineIndex = 0,
                currentChapterHref = meta.spine[0].href,
                spine = meta.spine,
            ),
        )

        val rtlBlock = ch2.blocks.first { it.text.contains("שלום") }
        assertEquals(TextDirectionHint.RTL, rtlBlock.dir)
    }

    @Test
    fun singleFileSafImportHandlesMissingUnreadableAndTraversalSiblingsGracefully() {
        val root = tmp.newFolder("sandbox_dir")
        val secretOutside = File(tmp.root, "secret.png").apply { writeBytes(tinyPngBytes) }
        val corruptSibling = File(root, "corrupt.png").apply { writeText("not-a-real-png-binary") }

        val html = """
            <html>
            <body>
              <h1>Single File Test</h1>
              <p>Text before images.</p>
              <img src="missing.png" alt="Missing illustration description">
              <img src="corrupt.png" alt="Corrupt illustration fallback">
              <img src="../${secretOutside.name}" alt="Traversal blocked">
            </body>
            </html>
        """.trimIndent()

        val htmlFile = File(root, "single.html").apply { writeText(html, Charsets.UTF_8) }
        val outSingle = tmp.newFile("single.epub")
        val source = HtmlImporter.readRawHtmlFile(htmlFile)

        val singleRes = HtmlImporter.packageToEpub(
            source = source,
            displayName = htmlFile.name,
            outputEpubFile = outSingle,
            resourceResolver = HtmlResourceResolver.NONE,
        )
        assertEquals(0, singleRes.embeddedImages.size)
        assertTrue(singleRes.missingResources.contains("missing.png"))
        assertTrue(singleRes.missingResources.contains("corrupt.png"))

        val outDir = tmp.newFile("dir.epub")
        val dirRes = HtmlImporter.packageToEpub(
            source = source,
            displayName = htmlFile.name,
            outputEpubFile = outDir,
            resourceResolver = FileDirectoryResourceResolver(rootDir = root),
        )
        assertEquals(0, dirRes.embeddedImages.size)
        assertTrue(dirRes.missingResources.contains("missing.png"))
        assertTrue(dirRes.unreadableResources.any { it.contains("corrupt.png") })
        assertTrue(dirRes.unreadableResources.any { it.contains("secret.png") })
        assertTrue(corruptSibling.exists())

        val meta = EpubStreamingParser.parsePackage(outDir)
        val ch = ZipFile(outDir).use { EpubStreamingParser.parseChapterWithAnchors(it, meta.spine[0]) }
        assertTrue(ch.blocks.any { it.text.contains("Missing illustration description") })
        assertTrue(ch.blocks.any { it.text.contains("Corrupt illustration fallback") })
    }

    @Test
    fun recoversMalformedMarkupAndLegacyWindows1251Encoding() {
        val malformedCp1251 = """
            <meta http-equiv="Content-Type" content="text/html; charset=windows-1251">
            <h1>Незакритий заголовок
            <p>Перший абзац з <b><i>перехрещеними тегами</b></i> та <a name="legacy-mark">якорем</a>
            <p>Другий абзац: Київська осінь — без закриваючого тегу.
            <iframe src="https://evil.example.com"></iframe>
        """.trimIndent()
        val raw = malformedCp1251.toByteArray(Charset.forName("windows-1251"))
        val htmlFile = tmp.newFile("malformed.htm").apply { writeBytes(raw) }
        val outEpub = tmp.newFile("malformed.epub")

        val source = HtmlImporter.readRawHtmlFile(htmlFile)
        val result = HtmlImporter.packageToEpub(source, htmlFile.name, outEpub)

        assertEquals("windows-1251", result.charsetName)
        assertEquals("Незакритий заголовок", result.title)
        val meta = EpubStreamingParser.parsePackage(outEpub)
        val ch = ZipFile(outEpub).use { EpubStreamingParser.parseChapterWithAnchors(it, meta.spine[0]) }
        assertTrue(ch.blocks.any { it.text.contains("Київська осінь") })
        assertTrue(ch.anchorToBlock.containsKey("legacy-mark"))
        assertFalse(ch.blocks.any { it.text.contains("evil.example.com") })
    }

    @Test
    fun optInExternalResourcesFetchesWhenEnabledAndDegradesOnFailure() {
        val html = """
            <html><body>
              <h1>Opt-In External Test</h1>
              <img src="https://assets.example.com/ok.png" alt="OK remote">
              <img src="https://assets.example.com/fail.png" alt="Failed remote fallback">
            </body></html>
        """.trimIndent()
        val htmlFile = tmp.newFile("optin.html").apply { writeText(html, Charsets.UTF_8) }
        val outEpub = tmp.newFile("optin.epub")
        val calls = AtomicInteger(0)

        val result = HtmlImporter.packageToEpub(
            source = HtmlImporter.readRawHtmlFile(htmlFile),
            displayName = htmlFile.name,
            outputEpubFile = outEpub,
            options = HtmlImporter.HtmlImportOptions(
                allowExternalResources = true,
                externalResourceFetcher = { url, _ ->
                    calls.incrementAndGet()
                    if (url.endsWith("ok.png")) {
                        HtmlResourceResult.Found(tinyPngBytes, "image/png", url)
                    } else {
                        throw java.io.IOException("Simulated network timeout")
                    }
                },
            ),
        )

        assertEquals(2, calls.get())
        assertEquals(1, result.embeddedImages.size)
        assertTrue(result.unreadableResources.any { it.contains("fail.png") && it.contains("Simulated network timeout") })
    }

    @Test
    fun rejectsBinaryPayloadMasqueradingAsHtml() {
        val fakeHtml = tmp.newFile("fake.html").apply { writeBytes(tinyPngBytes) }
        try {
            HtmlImporter.readRawHtmlFile(fakeHtml)
            fail("Expected HtmlImportException for PNG bytes masquerading as .html")
        } catch (expected: HtmlImportException) {
            assertTrue(expected.message!!.contains("PNG", ignoreCase = true))
        }
    }

    @Test
    fun bookImportRegistryDetectsAndPreparesHtmlWithoutRegressingOtherFormats() {
        val htmlFile = tmp.newFile("sample.html").apply {
            writeText("<!DOCTYPE html><html><head><title>Reg Test</title></head><body><h1>Hello</h1><p>Body</p></body></html>")
        }
        val sniffFile = tmp.newFile("unnamed.dat").apply {
            writeText("<!DOCTYPE html><html><body><p>Sniffed</p></body></html>")
        }
        assertEquals(BookImportRegistry.Format.HTML, BookImportRegistry.detectFormat(htmlFile, "sample.html"))
        assertEquals(BookImportRegistry.Format.HTML, BookImportRegistry.detectFormat(sniffFile, "unnamed.dat"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("index.html", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("chapter.htm", "text/html"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("doc.xhtml", "application/xhtml+xml"))
        assertTrue(BookImportRegistry.PICKER_MIME_TYPES.contains("text/html"))
        assertTrue(BookImportRegistry.PICKER_MIME_TYPES.contains("application/xhtml+xml"))
        assertEquals("book", BookImportRegistry.stripKnownExtension("book.html"))
        assertEquals("book", BookImportRegistry.stripKnownExtension("book.htm"))
        assertEquals("book", BookImportRegistry.stripKnownExtension("book.xhtml"))

        val packaged = tmp.newFile("reg_out.epub")
        val prepared = BookImportRegistry.prepareStagedFile(
            stagedRawFile = htmlFile,
            rawSha256 = "dummy",
            displayName = "sample.html",
            packagedEpubTarget = packaged,
        )
        assertEquals(BookImportRegistry.Format.HTML, prepared.format)
        assertTrue(prepared.ownsEpubFile)
        assertTrue(packaged.length() > 0L)
    }
}
