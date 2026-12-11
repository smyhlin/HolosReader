package com.holos.reader.epub

import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.tts.HolosSafeSynthesizer
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.RemoteLiveBlockRunner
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

/**
 * Atomic IV C07 verification tests covering:
 * - #181: Table th / rowspan / colspan / illustrations in cells / EPUB 2 & EPUB 3 footnotes / TalkBack / TTS order
 * - #185: Reflow typography, linked/embedded CSS subset, poetry whitespace, ruby, unsupported CSS diagnostics
 * - #200: OPF RTL progression, Ukrainian/Arabic/numeral/Latin BiDi UTF-16 ranges, Japanese ruby & vertical writing fallback
 */
class XhtmlTypographyAndRtlTest {

    @Test
    fun issue181_tableHeadersRowspanColspanAndIllustrationsInCells() {
        val xhtml = """
            <html xml:lang="uk"><body>
              <table>
                <caption>Таблиця показників</caption>
                <thead>
                  <tr><th colspan="2">Зведення</th><th>Ілюстрація</th></tr>
                </thead>
                <tbody>
                  <tr>
                    <th scope="row" rowspan="2">Київ</th>
                    <td>2026</td>
                    <td><img src="img/chart.png" alt="Графік температури"/></td>
                  </tr>
                  <tr>
                    <td>2027</td>
                    <td>Примітка без зображення</td>
                  </tr>
                </tbody>
              </table>
            </body></html>
        """.trimIndent()

        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml, chapterDir = "OEBPS")
        val caption = chapter.blocks.firstOrNull { it.type == BlockType.CAPTION }
        assertNotNull(caption)
        assertEquals("Таблиця показників", caption!!.text)

        val tableRows = chapter.blocks.filter { it.type == BlockType.TABLE_ROW }
        assertEquals(3, tableRows.size)

        // Row 0: header with colspan=2 + 3rd column header
        val r0 = tableRows[0]
        assertTrue(r0.isTableHeader)
        assertEquals(0, r0.tableRowIndex)
        assertEquals(3, r0.tableRowCount)
        assertEquals(3, r0.tableColumnCount)
        assertEquals(2, r0.tableCells.size)
        assertEquals(0, r0.tableCells[0].colIndex)
        assertEquals(2, r0.tableCells[0].colSpan)
        assertTrue(r0.tableCells[0].isHeader)
        assertEquals(2, r0.tableCells[1].colIndex)
        assertEquals(1, r0.tableCells[1].colSpan)

        // TalkBack semantics on header row with colspan
        val r0A11y = ReaderAccessibilitySemantics.textBlockSemantics(r0, en = true)
        assertNotNull(r0A11y.tableRowInfo)
        assertTrue(r0A11y.tableRowInfo!!.isHeader)
        assertEquals(2, r0A11y.tableRowInfo!!.maxColSpan)
        assertTrue(r0A11y.stateDescription!!.contains("Table header, row 1 of 3"))
        assertTrue(r0A11y.stateDescription!!.contains("spans 2 columns"))

        // Row 1: row header with rowspan=2, data cell, and cell illustration emitted in document order
        val r1 = tableRows[1]
        assertFalse(r1.isTableHeader) // mixed th + td
        assertEquals(1, r1.tableRowIndex)
        assertTrue(r1.tableCells[0].isHeader)
        assertEquals("row", r1.tableCells[0].scope)
        assertEquals(2, r1.tableCells[0].rowSpan)
        assertEquals(0, r1.tableCells[0].colIndex)
        assertEquals(1, r1.tableCells[1].colIndex)

        val r1A11y = ReaderAccessibilitySemantics.textBlockSemantics(r1, en = true)
        assertTrue(r1A11y.tableRowInfo!!.isHeader) // row contains a <th scope="row">
        assertEquals(2, r1A11y.tableRowInfo!!.maxRowSpan)
        assertTrue(r1A11y.stateDescription!!.contains("spans 2 rows"))

        // Illustration inside cell is emitted as BlockType.IMAGE in exact document order between row 1 and row 2
        val imgIdx = chapter.blocks.indexOfFirst { it.type == BlockType.IMAGE }
        assertTrue(imgIdx > r1.index)
        assertTrue(imgIdx < tableRows[2].index)
        assertEquals("OEBPS/img/chart.png", chapter.blocks[imgIdx].imageEntryPath)
        assertEquals("Графік температури", chapter.blocks[imgIdx].text)
        val gallery = ReaderAccessibilitySemantics.extractGalleryItems(chapter.blocks)
        assertEquals(1, gallery.size)
        assertEquals("OEBPS/img/chart.png", gallery[0].entryPath)

        // Row 2: col 0 is occupied by rowspan=2 from Row 1, so "2027" lands at colIndex=1, "Примітка..." at colIndex=2!
        val r2 = tableRows[2]
        assertEquals(2, r2.tableRowIndex)
        assertEquals(2, r2.tableCells.size)
        assertEquals(1, r2.tableCells[0].colIndex)
        assertEquals("2027", r2.tableCells[0].text)
        assertEquals(2, r2.tableCells[1].colIndex)
        assertEquals("Примітка без зображення", r2.tableCells[1].text)
    }

    @Test
    fun issue181_epub2LinksAndEpub3NoterefsWithoutDoubleSpeakingNotes() {
        val xhtml = """
            <html xml:lang="uk"><body>
              <h1>Розділ про примітки</h1>
              <p>Перший абзац із EPUB 2 виноскою<sup><a id="ref-e2" href="#fn-e2">1</a></sup> у тексті.</p>
              <p>Другий абзац із EPUB 3 виноскою<a id="ref-e3" epub:type="noteref" href="#fn-e3">[2]</a> у тексті.</p>
              <div id="fn-e2" class="footnote">
                <p>Текст примітки EPUB 2. <a href="#ref-e2">↩</a></p>
              </div>
              <aside id="fn-e3" epub:type="footnote">
                <p>Текст примітки EPUB 3. <a epub:type="backlink" href="#ref-e3">↩</a></p>
              </aside>
            </body></html>
        """.trimIndent()

        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml)
        val p1 = chapter.blocks.first { it.text.contains("EPUB 2 виноскою") }
        val p2 = chapter.blocks.first { it.text.contains("EPUB 3 виноскою") }
        val fnE2 = chapter.blocks[chapter.anchorToBlock["fn-e2"]!!]
        val fnE3 = chapter.blocks[chapter.anchorToBlock["fn-e3"]!!]

        // Both EPUB 2 and EPUB 3 targets become BlockType.FOOTNOTE
        assertEquals(BlockType.FOOTNOTE, fnE2.type)
        assertEquals(BlockType.FOOTNOTE, fnE3.type)

        // EPUB 2 link promoted to isNoteRef = true; EPUB 3 noteref already isNoteRef = true
        val e2Link = p1.links.firstOrNull { it.href == "#fn-e2" }
        assertNotNull(e2Link)
        assertTrue("EPUB 2 footnote link must be promoted to isNoteRef", e2Link!!.isNoteRef)
        assertEquals("1", p1.text.substring(e2Link.start, e2Link.end))

        val e3Link = p2.links.firstOrNull { it.href == "#fn-e3" }
        assertNotNull(e3Link)
        assertTrue(e3Link!!.isNoteRef)
        assertEquals("[2]", p2.text.substring(e3Link.start, e3Link.end))

        // Backlinks preserved on both footnote blocks
        assertTrue(fnE2.links.any { it.isBacklink && it.href == "#ref-e2" })
        assertTrue(fnE3.links.any { it.isBacklink && it.href == "#ref-e3" })

        // PublisherNoteExtractor also resolves both EPUB 2 and EPUB 3 refs/targets
        val extractedRefs = PublisherNoteExtractor.extractNoteRefs(xhtml)
        val extractedTargets = PublisherNoteExtractor.extractNoteTargets(xhtml)
        assertEquals(2, extractedRefs.size)
        assertNotNull(extractedTargets["fn-e2"])
        assertNotNull(extractedTargets["fn-e3"])

        // TTS narration order: heading, p1, p2 — neither footnote is spoken in normal reading order
        val spokenIds = NarrationPlan.spokenBlockIds(chapter.blocks)
        assertEquals(listOf(0, p1.index, p2.index), spokenIds)
        assertFalse(fnE2.index in spokenIds)
        assertFalse(fnE3.index in spokenIds)
    }

    @Test
    fun issue185_cssTypographyPoetryWhitespaceAndUnsupportedCssDiagnostics() {
        val css = """
            .epigraph { text-align: right; font-style: italic; margin-left: 2em; line-height: 1.6; hyphens: none; }
            p.first { text-indent: 0; }
            .poem { white-space: pre-wrap; margin-left: 1.5em; }
            .unsupported-grid { display: grid; position: absolute; float: left; }
            @font-face { font-family: "CustomBook"; src: url("fonts/book.woff2"); }
        """.trimIndent()

        val epub = buildCustomEpub(
            opfSpineAttrs = """page-progression-direction="ltr"""",
            cssContent = css,
            encryptionXml = """
                <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                            xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                  <enc:EncryptedData>
                    <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
                  </enc:EncryptedData>
                </encryption>
            """.trimIndent(),
            chapterXhtml = """
                <html xml:lang="uk">
                <head><link rel="stylesheet" href="styles.css"/></head>
                <body>
                  <p class="epigraph">Вогонь запеклих не пече.</p>
                  <p class="first">Перший абзац без відступу.</p>
                  <div class="poem">  Реве та стогне Дніпр широкий,
    Сердитий вітер завива.</div>
                  <pre>fun hello() {
    println("Київ")
}</pre>
                </body></html>
            """.trimIndent(),
        )

        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(TextDirectionHint.LTR, meta.pageProgressionDirection)
            ZipFile(epub).use { zip ->
                val ch = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])

                val epigraph = ch.blocks.first { it.text.contains("Вогонь") }
                assertEquals(TextAlignmentHint.END, epigraph.typography.textAlign)
                assertTrue(epigraph.typography.isItalic)
                assertEquals(2f, epigraph.typography.marginStartEm!!, 0.01f)
                assertEquals(1.6f, epigraph.typography.lineHeightMult!!, 0.01f)
                assertTrue(epigraph.typography.hyphensNone)

                val firstP = ch.blocks.first { it.text.contains("Перший абзац") }
                assertEquals(0f, firstP.typography.textIndentEm!!, 0.01f)

                // Poetry whitespace & indentation preserved verbatim!
                val poem = ch.blocks.first { it.text.contains("Реве та стогне") }
                assertEquals(WhiteSpaceHint.PRE_WRAP, poem.typography.whiteSpace)
                assertEquals(1.5f, poem.typography.marginStartEm!!, 0.01f)
                assertTrue("Poem must preserve leading spaces", poem.text.startsWith("  Реве"))
                assertTrue("Poem must preserve indented second line", poem.text.contains("\n    Сердитий"))

                // <pre> code preserves monospace + indentation + newlines
                val code = ch.blocks.first { it.text.contains("fun hello()") }
                assertEquals(WhiteSpaceHint.PRE, code.typography.whiteSpace)
                assertTrue(code.typography.isMonospace)
                assertTrue(code.text.contains("\n    println(\"Київ\")\n}"))

                // Unsupported CSS constructs accurately reported in diagnostics
                assertTrue(ch.cssDiagnostics.parsedRulesCount >= 4)
                assertTrue(ch.cssDiagnostics.hasFontObfuscation)
                assertTrue(ch.cssDiagnostics.unsupportedProperties.any { it.contains("display: grid") })
                assertTrue(ch.cssDiagnostics.unsupportedProperties.any { it.contains("position: absolute") })
                assertTrue(ch.cssDiagnostics.unsupportedProperties.any { it.contains("float: left") })
                assertTrue(ch.cssDiagnostics.unsupportedProperties.contains("@font-face"))
            }
        } finally {
            epub.delete()
        }
    }

    @Test
    fun issue200_rtlSpineMixedUkrainianArabicNumeralsAndJapaneseRubyVerticalFallback() {
        val verticalCss = """
            .jp-vertical { writing-mode: vertical-rl; }
        """.trimIndent()
        val epub = buildCustomEpub(
            opfSpineAttrs = """page-progression-direction="rtl"""",
            cssContent = verticalCss,
            chapterXhtml = """
                <html xml:lang="ar" dir="rtl">
                <head><link rel="stylesheet" href="styles.css"/></head>
                <body>
                  <p id="bidi-mix" dir="rtl">العدد 2026: <span lang="uk" dir="ltr">Київ 42</span> و <span lang="en" dir="ltr">API v3.5</span> في النص.</p>
                  <p id="jp-ruby" class="jp-vertical" lang="ja" dir="ltr"><ruby>東京<rp>(</rp><rt>とうきょう</rt><rp>)</rp></ruby>から<ruby>京都<rp>(</rp><rt>きょうと</rt><rp>)</rp></ruby>へ。</p>
                </body></html>
            """.trimIndent(),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(TextDirectionHint.RTL, meta.pageProgressionDirection)

            ZipFile(epub).use { zip ->
                val ch = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
                assertEquals("ar", ch.documentLang)
                assertEquals(TextDirectionHint.RTL, ch.documentDir)

                // Unsupported vertical-rl writing mode accurately surfaced while preserving horizontal reflow blocks
                assertEquals(WritingModeHint.VERTICAL_RL, ch.writingMode)
                assertTrue(ch.cssDiagnostics.hasVerticalWritingMode)
                assertTrue(ch.cssDiagnostics.unsupportedProperties.any { it.contains("writing-mode: vertical-rl") })

                // Mixed Ukrainian / Arabic / numerals / Latin spans preserve exact UTF-16 ranges
                val bidi = ch.blocks[ch.anchorToBlock["bidi-mix"]!!]
                assertEquals(TextDirectionHint.RTL, bidi.dir)
                val ukSpan = bidi.langSpans.first { it.lang == "uk" }
                val enSpan = bidi.langSpans.first { it.lang == "en" }
                assertEquals("Київ 42", bidi.text.substring(ukSpan.start, ukSpan.end))
                assertEquals("API v3.5", bidi.text.substring(enSpan.start, enSpan.end))

                // Locator round-trip on mixed-direction numerals/Latin span stays Exact
                val loc = PublicationLocatorResolver.capture(
                    publicationId = "c07-rtl",
                    contentSha256 = "sha-c07",
                    spine = meta.spine,
                    spineIndex = 0,
                    blocks = ch.blocks,
                    blockIndex = bidi.index,
                    startOffset = enSpan.start,
                    endOffset = enSpan.end,
                )
                val resolved = PublicationLocatorResolver.resolve(loc, "c07-rtl", "sha-c07", meta.spine) { ch.blocks }
                assertTrue(resolved is LocatorResolution.Exact)
                val ex = resolved as LocatorResolution.Exact
                assertEquals("API v3.5", bidi.text.substring(ex.startOffset, ex.endOffset))

                // TTS narration order preserves Arabic -> Ukrainian -> English segments cleanly
                val ttsSpans = HolosSafeSynthesizer.prepareSupertonicSpansForBlock(
                    rawText = bidi.text,
                    blockLang = bidi.lang,
                    inlineLangSpans = bidi.langSpans,
                    bookLang = "ar",
                    englishPronunciation = false,
                )
                assertTrue(ttsSpans.any { it.lang == "ar" && it.text.contains("2026") })
                assertTrue(ttsSpans.any { it.lang == "uk" && it.text.contains("Київ") })
                assertTrue(ttsSpans.any { it.lang == "en" && it.text.contains("API v3.5") })

                // Japanese ruby: base text stays clean (no `<rp>` parens, no duplicated `<rt>` in text)
                val jp = ch.blocks[ch.anchorToBlock["jp-ruby"]!!]
                assertEquals("東京から京都へ。", jp.text)
                assertEquals(WritingModeHint.VERTICAL_RL, jp.typography.writingMode)
                assertEquals(2, jp.rubySpans.size)
                assertEquals("東京", jp.text.substring(jp.rubySpans[0].start, jp.rubySpans[0].end))
                assertEquals("とうきょう", jp.rubySpans[0].rubyText)
                assertEquals("京都", jp.text.substring(jp.rubySpans[1].start, jp.rubySpans[1].end))
                assertEquals("きょうと", jp.rubySpans[1].rubyText)
            }
        } finally {
            epub.delete()
        }
    }

    @Test
    fun issue185_idpfAndAdobeFontObfuscationRoundTripAndCorruptFallback() {
        val encXml = """
            <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                        xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
              <!-- comment ignored -->
              <enc:EncryptedData>
                <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
                <enc:CipherData><enc:CipherReference URI="OEBPS/fonts/BookRegular.ttf"/></enc:CipherData>
              </enc:EncryptedData>
              <enc:EncryptedData>
                <enc:EncryptionMethod Algorithm="http://ns.adobe.com/pdf/enc#RC"/>
                <enc:CipherData><enc:CipherReference URI="OEBPS/fonts/BookDisplay.otf"/></enc:CipherData>
              </enc:EncryptedData>
            </encryption>
        """.trimIndent()

        val map = EpubFontObfuscation.parseObfuscatedFontMap(encXml)
        assertEquals(EpubFontObfuscation.Algorithm.IDPF, map["oebps/fonts/bookregular.ttf"])
        assertEquals(EpubFontObfuscation.Algorithm.ADOBE, map["oebps/fonts/bookdisplay.otf"])

        // Synthetic TrueType (0x00010000) payload > 1040 bytes
        val ttfPayload = ByteArray(1200) { i -> ((i * 31) and 0xFF).toByte() }
        ttfPayload[0] = 0x00; ttfPayload[1] = 0x01; ttfPayload[2] = 0x00; ttfPayload[3] = 0x00
        assertTrue(EpubFontObfuscation.isValidSfntHeader(ttfPayload))

        val idpfUid = "  urn:uuid: 550e8400-e29b-41d4-a716-446655440000 \n"
        val idpfObf = EpubFontObfuscation.transformFontBytes(ttfPayload, EpubFontObfuscation.Algorithm.IDPF, idpfUid)!!
        assertFalse("IDPF obfuscated header must differ from raw SFNT", EpubFontObfuscation.isValidSfntHeader(idpfObf))
        // Bytes past 1040 must remain untouched
        assertEquals(ttfPayload[1040], idpfObf[1040])
        assertEquals(ttfPayload[1199], idpfObf[1199])
        val idpfRestored = EpubFontObfuscation.transformFontBytes(
            idpfObf,
            EpubFontObfuscation.Algorithm.IDPF,
            "urn:uuid:550e8400-e29b-41d4-a716-446655440000",
        )!!
        assertTrue("IDPF deobfuscated bytes must match original verbatim", ttfPayload.contentEquals(idpfRestored))

        // Synthetic OpenType ('OTTO') payload > 1024 bytes for Adobe algorithm
        val otfPayload = ByteArray(1100) { i -> ((i * 17) and 0xFF).toByte() }
        otfPayload[0] = 'O'.code.toByte(); otfPayload[1] = 'T'.code.toByte()
        otfPayload[2] = 'T'.code.toByte(); otfPayload[3] = 'O'.code.toByte()
        assertTrue(EpubFontObfuscation.isValidSfntHeader(otfPayload))

        val adobeUid = "urn:uuid:550e8400-e29b-41d4-a716-446655440000"
        val adobeObf = EpubFontObfuscation.transformFontBytes(otfPayload, EpubFontObfuscation.Algorithm.ADOBE, adobeUid)!!
        assertFalse(EpubFontObfuscation.isValidSfntHeader(adobeObf))
        assertEquals(otfPayload[1024], adobeObf[1024])
        val adobeRestored = EpubFontObfuscation.transformFontBytes(adobeObf, EpubFontObfuscation.Algorithm.ADOBE, adobeUid)!!
        assertTrue("Adobe deobfuscated bytes must match original verbatim", otfPayload.contentEquals(adobeRestored))

        // Corrupt / wrong key must fail SFNT header check so reader falls back safely
        val wrongKey = EpubFontObfuscation.transformFontBytes(idpfObf, EpubFontObfuscation.Algorithm.IDPF, "urn:uuid:wrong")!!
        assertFalse(EpubFontObfuscation.isValidSfntHeader(wrongKey))
    }

    @Test
    fun issue185_nestedThreeLevelCssSelectorsRelativeFontSizeAndTypographyNotice() {
        val css = """
            section.poetry div.stanza p { font-size: 0.9em; margin-left: 2em; font-style: italic; }
            .oversized { font-size: 3.5em; }
            .grid-box { display: grid; }
        """.trimIndent()
        val xhtml = """
            <html xml:lang="uk">
            <head><link rel="stylesheet" href="styles.css"/></head>
            <body>
              <section class="poetry">
                <div class="stanza">
                  <p>Вкладений віршовий рядок.</p>
                </div>
              </section>
              <p class="oversized">Завеликий текст має обмежуватись.</p>
            </body></html>
        """.trimIndent()

        val ch = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml, externalCss = listOf(css))
        val verse = ch.blocks.first { it.text.contains("Вкладений віршовий") }
        assertEquals(0.9f, verse.typography.fontSizeEm!!, 0.01f)
        assertEquals(2.0f, verse.typography.marginStartEm!!, 0.01f)
        assertTrue(verse.typography.isItalic)

        val clamped = ch.blocks.first { it.text.contains("Завеликий текст") }
        assertEquals(1.4f, clamped.typography.fontSizeEm!!, 0.01f)

        // Typography notice surfaces vertical fallback, complex CSS, and font fallback truthfully
        val noticeFull = ReaderTypographyNotice.build(
            writingMode = WritingModeHint.VERTICAL_RL,
            diagnostics = ch.cssDiagnostics.copy(hasVerticalWritingMode = true),
            embeddedFontFallbackUsed = true,
            respectPublisherStyles = true,
            en = true,
        )
        assertNotNull(noticeFull)
        assertTrue(noticeFull!!.hasVerticalFallback)
        assertTrue(noticeFull.hasComplexCssFallback)
        assertTrue(noticeFull.hasFontFallback)
        assertTrue(noticeFull.summary.contains("vertical-rl"))
        assertTrue(noticeFull.summary.contains("display: grid"))
        assertTrue(noticeFull.summary.contains("Embedded font unavailable"))

        // When user overrides publisher styles, complex CSS/font notices clear while vertical fallback still explains layout
        val noticeOverride = ReaderTypographyNotice.build(
            writingMode = WritingModeHint.HORIZONTAL_TB,
            diagnostics = ch.cssDiagnostics,
            embeddedFontFallbackUsed = true,
            respectPublisherStyles = false,
            en = true,
        )
        assertEquals(null, noticeOverride)
    }

    @Test
    fun issue200_hebrewArabicUkrainianMixedBidiParagraphLangSwitchAndCjkPunctuation() {
        val xhtml = """
            <html xml:lang="uk" dir="ltr"><body>
              <p id="p-uk" lang="uk" dir="ltr">Український абзац із переходом мови.</p>
              <p id="p-he" lang="he" dir="rtl">שלום 2026: <span lang="uk" dir="ltr">Київ 42</span> וגם <span lang="en" dir="ltr">API v3.5</span> בעברית.</p>
              <p id="p-ar" lang="ar" dir="rtl">العدد 2026 مع <span lang="he" dir="rtl">עברית</span> و <span lang="en" dir="ltr">LTR</span>.</p>
              <p id="p-ja" lang="ja" dir="ltr">「<ruby>東京<rp>(</rp><rt>とうきょう</rt><rp>)</rp></ruby>」から『<ruby>京都<rp>(</rp><rt>きょうと</rt><rp>)</rp></ruby>』へ、静かに。</p>
            </body></html>
        """.trimIndent()

        val ch = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml)
        val pUk = ch.blocks[ch.anchorToBlock["p-uk"]!!]
        val pHe = ch.blocks[ch.anchorToBlock["p-he"]!!]
        val pAr = ch.blocks[ch.anchorToBlock["p-ar"]!!]
        val pJa = ch.blocks[ch.anchorToBlock["p-ja"]!!]

        assertEquals("uk", pUk.lang)
        assertEquals(TextDirectionHint.LTR, pUk.dir)

        assertEquals("he", pHe.lang)
        assertEquals(TextDirectionHint.RTL, pHe.dir)
        val heUkSpan = pHe.langSpans.first { it.lang == "uk" }
        val heEnSpan = pHe.langSpans.first { it.lang == "en" }
        assertEquals("Київ 42", pHe.text.substring(heUkSpan.start, heUkSpan.end))
        assertEquals("API v3.5", pHe.text.substring(heEnSpan.start, heEnSpan.end))

        assertEquals("ar", pAr.lang)
        assertEquals(TextDirectionHint.RTL, pAr.dir)
        assertTrue(pAr.langSpans.any { it.lang == "he" && pAr.text.substring(it.start, it.end) == "עברית" })

        // CJK corner brackets, ideographic comma/full stop preserved verbatim around ruby spans
        assertEquals("ja", pJa.lang)
        assertEquals("「東京」から『京都』へ、静かに。", pJa.text)
        assertEquals(2, pJa.rubySpans.size)
        assertEquals("東京", pJa.text.substring(pJa.rubySpans[0].start, pJa.rubySpans[0].end))
        assertEquals("京都", pJa.text.substring(pJa.rubySpans[1].start, pJa.rubySpans[1].end))

        // Narration order matches visual paragraph order strictly
        assertEquals(listOf(pUk.index, pHe.index, pAr.index, pJa.index), NarrationPlan.spokenBlockIds(ch.blocks))
    }

    @Test
    fun issue181_tableGridSlotsColumnWidthsCellImagesAndTtsPauseClarity() {
        val xhtml = """
            <html xml:lang="uk"><body>
              <table>
                <caption>Порівняльна таблиця</caption>
                <thead>
                  <tr><th>Місто</th><th>Схема</th><th colspan="2">Показники 2026–2027</th></tr>
                </thead>
                <tbody>
                  <tr>
                    <th scope="row" rowspan="2">Київ</th>
                    <td><img src="img/mid.png" alt="Схема у середній клітинці"/></td>
                    <td>120</td>
                    <td>145</td>
                  </tr>
                  <tr>
                    <td>Опис без фото</td>
                    <td>130</td>
                    <td>155</td>
                  </tr>
                </tbody>
              </table>
            </body></html>
        """.trimIndent()

        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml, chapterDir = "OEBPS")
        val tableRows = chapter.blocks.filter { it.type == BlockType.TABLE_ROW }
        assertEquals("Middle-cell image preserves #55 document order (before/img/after) + header + row 2", 4, tableRows.size)

        val r0 = tableRows[0]
        val r1 = tableRows[1]
        val r1After = tableRows[2]
        val r2 = tableRows[3]

        // Row 1 fragment retains the middle cell illustration metadata; continuation holds cols 2..3 after IMAGE (#55)
        assertEquals(2, r1.tableCells.size)
        assertEquals(2, r1After.tableCells.size)
        assertEquals(2, r1After.tableCells[0].colIndex)
        val imgCell = r1.tableCells[1]
        assertEquals(1, imgCell.colIndex)
        assertTrue(imgCell.hasImage)
        assertEquals("OEBPS/img/mid.png", imgCell.imageEntryPath)
        assertEquals("Схема у середній клітинці", imgCell.imageAlt)
        assertFalse(imgCell.isDecorativeImage)

        val r1Semantics = ReaderAccessibilitySemantics.textBlockSemantics(r1, en = true)
        assertTrue(r1Semantics.tableRowInfo!!.hasImageInRow)

        // Cell image is also emitted as BlockType.IMAGE right after row 1 and before row 2
        val imgIdx = chapter.blocks.indexOfFirst { it.type == BlockType.IMAGE }
        assertTrue(imgIdx > r1.index && imgIdx < r2.index)

        // Row 2 slots insert a RowSpanSpacer at col 0 for Kyiv's rowspan=2
        val r2Slots = ReaderAccessibilitySemantics.buildTableGridSlots(r2)
        assertEquals(4, r2Slots.size)
        assertTrue(r2Slots[0] is ReaderAccessibilitySemantics.TableGridSlot.RowSpanSpacer)
        val spacer = r2Slots[0] as ReaderAccessibilitySemantics.TableGridSlot.RowSpanSpacer
        assertEquals(0, spacer.colIndex)
        assertEquals(1, spacer.colSpan)
        assertEquals("Опис без фото", (r2Slots[1] as ReaderAccessibilitySemantics.TableGridSlot.Cell).cell.text)

        // Column widths scale cleanly for 200% font scale (2D scroll prevents clipping)
        val w1x = ReaderAccessibilitySemantics.computeTableColumnWidthsDp(chapter.blocks, r0.index, fontSizeSp = 18f, fontScale = 1.0f)
        val w2x = ReaderAccessibilitySemantics.computeTableColumnWidthsDp(chapter.blocks, r0.index, fontSizeSp = 18f, fontScale = 2.0f)
        assertEquals(4, w1x.size)
        assertEquals(4, w2x.size)
        assertTrue("200% font scale total grid width must exceed 1.0x width", w2x.sum() > w1x.sum())
        assertTrue("Image column must reserve >= 96dp", w1x[1] >= 96)

        // Per-cell TalkBack description exposes header/row/col/span and image alt
        val cellDescEn = ReaderAccessibilitySemantics.tableCellContentDescription(imgCell, rowCount = 3, columnCount = 4, en = true)
        assertTrue(cellDescEn.contains("Row 2 of 3, column 2 of 4"))
        assertTrue(cellDescEn.contains("Illustration: Схема у середній клітинці"))
        val headerCellDescUk = ReaderAccessibilitySemantics.tableCellContentDescription(r0.tableCells[2], rowCount = 3, columnCount = 4, en = false)
        assertTrue(headerCellDescUk.contains("Заголовок"))
        assertTrue(headerCellDescUk.contains("об'єднує 2 стовпці"))

        // TTS normalization replaces table pipe delimiters with prosodic pauses
        val spokenHeader = UkrainianTextNormalizer.normalize(r0.text)
        assertFalse("Raw pipe delimiter must not leak into TTS text: '$spokenHeader'", spokenHeader.contains('|'))
        assertTrue("TTS text should pause cleanly between cells: '$spokenHeader'", spokenHeader.contains(";"))
    }

    @Test
    fun issue181_calloutsAndSidebarAsidesStayInReadingOrderWhileFootnotesStayExcluded() {
        val xhtml = """
            <html xml:lang="uk"><body>
              <h1>Структурований розділ</h1>
              <p>Основний абзац із приміткою<a epub:type="noteref" href="#fn1">[1]</a>.</p>
              <aside epub:type="sidebar"><p>Врізка для уважного читача.</p></aside>
              <div class="callout warning"><p>Увага: перевірте налаштування.</p></div>
              <pre><code>val x = 42</code></pre>
              <aside id="fn1" epub:type="footnote"><p>Примітка, що не має дублюватися.</p></aside>
            </body></html>
        """.trimIndent()

        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml)
        val sidebar = chapter.blocks.first { it.text.contains("Врізка для уважного") }
        val callout = chapter.blocks.first { it.text.contains("Увага: перевірте") }
        val code = chapter.blocks.first { it.text.contains("val x = 42") }
        val footnote = chapter.blocks.first { it.text.contains("Примітка, що не має") }

        assertEquals(BlockType.BLOCKQUOTE, sidebar.type)
        assertEquals(BlockType.BLOCKQUOTE, callout.type)
        assertTrue(code.typography.isMonospace)
        assertEquals(WhiteSpaceHint.PRE, code.typography.whiteSpace)
        assertEquals(BlockType.FOOTNOTE, footnote.type)

        val spokenIds = NarrationPlan.spokenBlockIds(chapter.blocks)
        assertTrue(sidebar.index in spokenIds)
        assertTrue(callout.index in spokenIds)
        assertTrue(code.index in spokenIds)
        assertFalse(footnote.index in spokenIds)

        // Live runner also skips inline footnotes during continuous reading in mixed chapters
        val liveSpoken = ArrayList<Int>()
        RemoteLiveBlockRunner.run(
            generation = 1L,
            isCurrent = { true },
            consentStillCurrent = { true },
            cancel = ReaderRequestCancellation(),
            blocks = chapter.blocks,
            startIdx = 0,
            sampleRate = 24000,
            abLoopBounds = { -1 to -1 },
            streamBlock = { idx, _, feed, _ ->
                liveSpoken.add(idx)
                feed(FloatArray(16))
                true
            },
            onAudio = { _, _ -> },
            onBlockComplete = { _, _, _ -> },
            onChapterEnd = {},
        )
        assertEquals(spokenIds, liveSpoken)
        assertFalse(footnote.index in liveSpoken)

        // Starting directly on the footnote block explicitly speaks that footnote
        val explicitFnSpoken = ArrayList<Int>()
        RemoteLiveBlockRunner.run(
            generation = 1L,
            isCurrent = { true },
            consentStillCurrent = { true },
            cancel = ReaderRequestCancellation(),
            blocks = chapter.blocks,
            startIdx = footnote.index,
            sampleRate = 24000,
            abLoopBounds = { -1 to -1 },
            streamBlock = { idx, _, feed, _ ->
                explicitFnSpoken.add(idx)
                feed(FloatArray(16))
                true
            },
            onAudio = { _, _ -> },
            onBlockComplete = { _, _, _ -> },
            onChapterEnd = {},
        )
        assertEquals(listOf(footnote.index), explicitFnSpoken)
    }

    private fun buildCustomEpub(
        opfSpineAttrs: String = "",
        cssContent: String? = null,
        encryptionXml: String? = null,
        chapterXhtml: String,
    ): File {
        val file = File.createTempFile("c07-fixture-", ".epub")
        val containerXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent()
        val cssManifest = if (cssContent != null) """<item id="css" href="styles.css" media-type="text/css"/>""" else ""
        val opfXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:c07-fixture</dc:identifier>
                <dc:title>C07 Fixture</dc:title>
                <dc:creator>HolosReader QA</dc:creator>
                <dc:language>uk</dc:language>
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                $cssManifest
              </manifest>
              <spine $opfSpineAttrs>
                <itemref idref="ch1"/>
              </spine>
            </package>
        """.trimIndent()

        ZipOutputStream(FileOutputStream(file)).use { zos ->
            val mime = "application/epub+zip".toByteArray()
            val me = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            }
            zos.putNextEntry(me); zos.write(mime); zos.closeEntry()
            fun put(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name)); zos.write(content.toByteArray()); zos.closeEntry()
            }
            put("META-INF/container.xml", containerXml)
            if (encryptionXml != null) put("META-INF/encryption.xml", encryptionXml)
            put("OEBPS/content.opf", opfXml)
            put("OEBPS/ch1.xhtml", chapterXhtml)
            if (cssContent != null) put("OEBPS/styles.css", cssContent)
        }
        return file
    }
}
