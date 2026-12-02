package com.holos.reader.epub

import com.holos.reader.tts.HolosSafeSynthesizer
import com.holos.reader.tts.NarrationPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class XhtmlSemanticsAndLanguageTest {

    @Test
    fun syntheticEpub_nestedOrderedListsFootnotesCaptionsLangDirAndChapterBoundaryNarration() {
        val epub = buildSyntheticSemanticsEpub()
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("uk", meta.language)
            assertEquals(2, meta.spine.size)

            ZipFile(epub).use { zip ->
                val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
                val ch2 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])

                assertEquals("uk", ch1.documentLang)
                assertEquals(TextDirectionHint.LTR, ch1.documentDir)
                assertEquals("en-US", ch2.documentLang)
                assertEquals(TextDirectionHint.LTR, ch2.documentDir)

                assertEquals((0 until ch1.blocks.size).toList(), ch1.blocks.map { it.index })
                assertEquals((0 until ch2.blocks.size).toList(), ch2.blocks.map { it.index })

                val listBlocks = ch1.blocks.filter { it.type == BlockType.LIST_ITEM }
                assertEquals(6, listBlocks.size)
                assertEquals("5. П'ятий крок у плані", listBlocks[0].text)
                assertEquals(0, listBlocks[0].listDepth)
                assertEquals("10. Десятий крок із підсписком", listBlocks[1].text)
                assertEquals(0, listBlocks[1].listDepth)
                assertEquals("3. Вкладений пункт три", listBlocks[2].text)
                assertEquals(1, listBlocks[2].listDepth)
                assertEquals("4. Вкладений пункт чотири", listBlocks[3].text)
                assertEquals(1, listBlocks[3].listDepth)
                assertEquals("• Маркований підпункт", listBlocks[4].text)
                assertEquals(2, listBlocks[4].listDepth)
                assertEquals("11. Одинадцятий крок після повернення", listBlocks[5].text)
                assertEquals(0, listBlocks[5].listDepth)

                val boldSpan = listBlocks[0].spans.firstOrNull { it.style == SpanStyle.BOLD }
                assertNotNull(boldSpan)
                assertEquals("крок", listBlocks[0].text.substring(boldSpan!!.start, boldSpan.end))

                val tableCaption = ch1.blocks.firstOrNull { it.type == BlockType.CAPTION && it.text.contains("Таблиця 1") }
                assertNotNull(tableCaption)
                val headerRow = ch1.blocks.firstOrNull { it.type == BlockType.TABLE_ROW && it.isTableHeader }
                assertNotNull(headerRow)
                assertTrue(headerRow!!.text.contains("Параметр") && headerRow.text.contains("Значення"))
                val dataRow = ch1.blocks.firstOrNull { it.type == BlockType.TABLE_ROW && !it.isTableHeader }
                assertNotNull(dataRow)
                assertTrue(dataRow!!.text.contains("2026"))
                assertTrue(ch1.blocks.any { it.type == BlockType.CAPTION && it.text == "Рисунок 1. Схема потоку" })

                val refBlockIdx = ch1.anchorToBlock["ref1"]!!
                val fnBlockIdx = ch1.anchorToBlock["fn1"]!!
                val refBlock = ch1.blocks[refBlockIdx]
                val fnBlock = ch1.blocks[fnBlockIdx]
                assertEquals(BlockType.FOOTNOTE, fnBlock.type)

                val noteRefLink = refBlock.links.firstOrNull { it.isNoteRef && it.href == "#fn1" }
                assertNotNull(noteRefLink)
                assertEquals("[1]", refBlock.text.substring(noteRefLink!!.start, noteRefLink.end))

                val backLink = fnBlock.links.firstOrNull { it.isBacklink && it.href == "#ref1" }
                assertNotNull(backLink)
                assertEquals("↩", fnBlock.text.substring(backLink!!.start, backLink.end))

                val ch1SpokenIds = NarrationPlan.spokenBlockIds(ch1.blocks)
                assertTrue(refBlock.index in ch1SpokenIds)
                assertFalse(fnBlock.index in ch1SpokenIds)

                val mixedInlinePara = ch1.blocks.first { it.text.contains("Shadow Step") }
                assertEquals("uk", mixedInlinePara.lang)
                assertEquals(TextDirectionHint.LTR, mixedInlinePara.dir)
                val enSpan = mixedInlinePara.langSpans.firstOrNull { it.lang == "en" }
                assertNotNull(enSpan)
                assertEquals("Shadow Step", mixedInlinePara.text.substring(enSpan!!.start, enSpan.end))

                val rtlBlock = ch1.blocks.first { it.dir == TextDirectionHint.RTL }
                assertEquals("ar", rtlBlock.lang)
                val ltrSubSpan = rtlBlock.langSpans.firstOrNull { it.dir == TextDirectionHint.LTR }
                assertNotNull(ltrSubSpan)
                assertEquals("API 2026", rtlBlock.text.substring(ltrSubSpan!!.start, ltrSubSpan.end))
                assertTrue(rtlBlock.text.contains("Київ 42"))

                val mixedNarrationSpans = HolosSafeSynthesizer.prepareSupertonicSpansForBlock(
                    rawText = mixedInlinePara.text,
                    blockLang = mixedInlinePara.lang,
                    inlineLangSpans = mixedInlinePara.langSpans,
                    bookLang = meta.language,
                    englishPronunciation = false,
                )
                assertTrue(mixedNarrationSpans.any { it.lang == "en" && it.text == "Shadow Step" })
                assertTrue(mixedNarrationSpans.any { it.lang == "uk" })

                val rtlNarrationSpans = HolosSafeSynthesizer.prepareSupertonicSpansForBlock(
                    rawText = rtlBlock.text,
                    blockLang = rtlBlock.lang,
                    inlineLangSpans = rtlBlock.langSpans,
                    bookLang = meta.language,
                    englishPronunciation = false,
                )
                assertTrue(rtlNarrationSpans.any { it.lang == "ar" })
                assertTrue(rtlNarrationSpans.any { it.lang == "en" && it.text == "API 2026" })

                val hebrewBlock = ch1.blocks.first { it.lang == "he" }
                val hebrewSpans = HolosSafeSynthesizer.prepareSupertonicSpansForBlock(
                    rawText = hebrewBlock.text,
                    blockLang = hebrewBlock.lang,
                    inlineLangSpans = hebrewBlock.langSpans,
                    bookLang = meta.language,
                    englishPronunciation = false,
                )
                assertEquals(listOf("uk"), hebrewSpans.map { it.lang })

                val ch2Para = ch2.blocks.first { it.type == BlockType.PARAGRAPH && it.text.contains("Chapter two") }
                assertEquals("en-US", ch2Para.lang)
                val ch2Spans = HolosSafeSynthesizer.prepareSupertonicSpansForBlock(
                    rawText = ch2Para.text,
                    blockLang = ch2Para.lang,
                    inlineLangSpans = ch2Para.langSpans,
                    bookLang = meta.language,
                    englishPronunciation = false,
                )
                assertEquals("en", ch2Spans[0].lang)
                assertTrue(ch2Spans.any { it.lang == "uk" })
            }
        } finally {
            epub.delete()
        }
    }

    @Test
    fun compatibilityCheck_existingLocatorsAndNotesSurviveSemanticExtraction() {
        val epub = buildSyntheticSemanticsEpub()
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            ZipFile(epub).use { zip ->
                val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
                val blocks = ch1.blocks

                val ulBlock = blocks.first { it.type == BlockType.LIST_ITEM && it.text.startsWith("• ") }
                val ulQuote = "Маркований"
                val ulStart = ulBlock.text.indexOf(ulQuote)
                val ulLocator = PublicationLocatorResolver.capture(
                    publicationId = "pub-w09",
                    contentSha256 = "sha-w09",
                    spine = meta.spine,
                    spineIndex = 0,
                    blocks = blocks,
                    blockIndex = ulBlock.index,
                    startOffset = ulStart,
                    endOffset = ulStart + ulQuote.length,
                )
                val ulRes = PublicationLocatorResolver.resolve(ulLocator, "pub-w09", "sha-w09", meta.spine) { blocks }
                assertTrue("Unordered list locator must stay Exact, got $ulRes", ulRes is LocatorResolution.Exact)

                val olBlock = blocks.first { it.text == "5. П'ятий крок у плані" }
                val legacyOlLocator = PublicationLocator(
                    publicationId = "pub-w09",
                    contentSha256 = "sha-w09",
                    spineIndex = 0,
                    spineHref = meta.spine[0].href,
                    blockIndex = olBlock.index,
                    startOffset = 2,
                    endOffset = 13,
                    quote = "П'ятий крок",
                    prefixContext = "• ",
                    suffixContext = " у плані",
                )
                val olRes = PublicationLocatorResolver.resolve(legacyOlLocator, "pub-w09", "sha-w09", meta.spine) { blocks }
                assertTrue("Legacy ordered-list locator should relocate cleanly, got $olRes", olRes is LocatorResolution.Relocated)
                val reloc = olRes as LocatorResolution.Relocated
                assertEquals(olBlock.index, reloc.blockIndex)
                assertEquals("П'ятий крок", olBlock.text.substring(reloc.startOffset, reloc.endOffset))

                val rtlBlock = blocks.first { it.dir == TextDirectionHint.RTL }
                val rtlStart = rtlBlock.text.indexOf("API 2026")
                val rtlLocator = PublicationLocatorResolver.capture(
                    publicationId = "pub-w09",
                    contentSha256 = "sha-w09",
                    spine = meta.spine,
                    spineIndex = 0,
                    blocks = blocks,
                    blockIndex = rtlBlock.index,
                    startOffset = rtlStart,
                    endOffset = rtlStart + "API 2026".length,
                )
                val roundTripped = PublicationLocator.fromJson(rtlLocator.toJson())
                assertNotNull(roundTripped)
                val rtlRes = PublicationLocatorResolver.resolve(roundTripped!!, "pub-w09", "sha-w09", meta.spine) { blocks }
                assertTrue(rtlRes is LocatorResolution.Exact)
                val exact = rtlRes as LocatorResolution.Exact
                assertEquals("API 2026", rtlBlock.text.substring(exact.startOffset, exact.endOffset))
            }
        } finally {
            epub.delete()
        }
    }

    @Test
    fun reversedOrderedListAndMultipleParagraphsPerListItem() {
        val xhtml = """
            <html xml:lang="uk"><body>
              <ol start="3" reversed>
                <li><p>Третій абзац 1.</p><p>Третій абзац 2.</p></li>
                <li>Другий.</li>
                <li value="1">Перший.</li>
              </ol>
            </body></html>
        """.trimIndent()
        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(xhtml)
        assertEquals(4, blocks.size)
        assertEquals("3. Третій абзац 1.", blocks[0].text)
        assertEquals("Третій абзац 2.", blocks[1].text)
        assertEquals("2. Другий.", blocks[2].text)
        assertEquals("1. Перший.", blocks[3].text)
    }

    companion object {
        fun buildSyntheticSemanticsEpub(targetFile: File = File.createTempFile("w09-semantics-", ".epub")): File {
            val containerXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent()

            val opfXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:w09-semantics-fixture</dc:identifier>
                    <dc:title>W09 Semantic XHTML Fixture</dc:title>
                    <dc:creator>HolosReader QA</dc:creator>
                    <dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>
            """.trimIndent()

            val navXhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="uk">
                <body>
                  <nav epub:type="toc"><ol>
                    <li><a href="ch1.xhtml">Розділ 1: Семантика та списки</a></li>
                    <li><a href="ch2.xhtml">Chapter 2: English Boundary</a></li>
                  </ol></nav>
                </body>
                </html>
            """.trimIndent()

            val ch1Xhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="uk" dir="ltr">
                <body>
                  <h1>Розділ 1: Семантика</h1>
                  <p>Основний абзац із приміткою<a id="ref1" epub:type="noteref" href="#fn1">[1]</a> та битим посиланням<a epub:type="noteref" href="#missing">[2]</a>.</p>
                  <p>Вбудований термін <span xml:lang="en">Shadow Step</span> і наголос у слові за́мок 2026.</p>
                  <ol start="5">
                    <li>П'ятий <b>крок</b> у плані</li>
                    <li value="10">Десятий крок із підсписком
                      <ol start="3">
                        <li>Вкладений пункт три</li>
                        <li>Вкладений пункт чотири
                          <ul>
                            <li>Маркований підпункт</li>
                          </ul>
                        </li>
                      </ol>
                    </li>
                    <li>Одинадцятий крок після повернення</li>
                  </ol>
                  <table>
                    <caption>Таблиця 1. Параметри</caption>
                    <thead><tr><th>Параметр</th><th>Значення</th></tr></thead>
                    <tbody><tr><td>Рік</td><td>2026</td></tr></tbody>
                  </table>
                  <figure>
                    <figcaption>Рисунок 1. Схема потоку</figcaption>
                  </figure>
                  <p dir="rtl" lang="ar">مرحبا <span dir="ltr" lang="en">API 2026</span> та Київ 42</p>
                  <p dir="rtl" lang="he">שלום 123</p>
                  <aside id="fn1" epub:type="footnote"><p>Примітка видавця до розділу. <a epub:type="backlink" href="#ref1">↩</a></p></aside>
                </body>
                </html>
            """.trimIndent()

            val ch2Xhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="en-US" dir="ltr">
                <body>
                  <h1>Chapter 2: English Boundary</h1>
                  <p>Chapter two switches narration language automatically, with <em xml:lang="uk">українською</em> phrase inside.</p>
                </body>
                </html>
            """.trimIndent()

            ZipOutputStream(FileOutputStream(targetFile)).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                }
                zos.putNextEntry(mimeEntry)
                zos.write(mimeBytes)
                zos.closeEntry()

                fun addEntry(path: String, content: String) {
                    zos.putNextEntry(ZipEntry(path))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                addEntry("META-INF/container.xml", containerXml)
                addEntry("OEBPS/content.opf", opfXml)
                addEntry("OEBPS/nav.xhtml", navXhtml)
                addEntry("OEBPS/ch1.xhtml", ch1Xhtml)
                addEntry("OEBPS/ch2.xhtml", ch2Xhtml)
            }
            return targetFile
        }
    }
}
