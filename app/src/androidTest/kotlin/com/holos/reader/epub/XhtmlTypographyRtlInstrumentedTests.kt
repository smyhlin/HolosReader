package com.holos.reader.epub

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.ui.HighlightTextView
import com.holos.reader.ui.ReaderActivity
import com.holos.reader.ui.RubyAnnotationSpan
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/**
 * Atomic IV C07 on-device AVD verification (#181, #185, #200):
 * - TalkBack heading & table CollectionItemInfo navigation
 * - Visual reading order vs TTS narration order (zero double-speaking of EPUB 2 & EPUB 3 footnotes)
 * - Mixed-direction Ukrainian/Arabic/numeral/Latin UTF-16 ranges vs Layout.getSelectionPath &
 *   HighlightTextView.computeHighlightRectsForRange before and after reflow (font-size change)
 * - Poetry whitespace preservation & Japanese vertical/ruby rendering with intact UTF-16 offsets
 */
object XhtmlTypographyRtlInstrumentedTests {

    fun verifiesXhtmlSemanticsReflowTypographyAndMixedDirectionOnDevice(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val prefs = ReaderPreferences(ctx)
        val savedFontSize = prefs.fontSizeSp
        val savedRespectStyles = prefs.respectPublisherStyles
        val savedBionic = prefs.bionicReading

        val epubFile = File(ctx.cacheDir, "c07_xhtml_rtl_${UUID.randomUUID().toString().take(8)}.epub")
        val db = BookDatabase(ctx)
        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null

        try {
            buildComprehensiveC07Epub(epubFile)
            val meta = EpubStreamingParser.parsePackage(epubFile)
            assertEq(TextDirectionHint.RTL, meta.pageProgressionDirection, "OPF page-progression-direction must be RTL")

            val book = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import C07 synthetic EPUB"
            }
            importedBook = book

            prefs.respectPublisherStyles = true
            prefs.bionicReading = false
            prefs.fontSizeSp = 18f

            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            activity = instrumentation.startActivitySync(intent) as ReaderActivity

            val listView = waitForListViewPopulated(instrumentation, activity, minCount = 12)
            val blocks = readCurrentBlocks(instrumentation, activity)

            // 1. Verify visual block order vs TTS narration order (EPUB 2 & EPUB 3 footnotes excluded from normal queue)
            val headingIdx = blocks.indexOfFirst { it.type == BlockType.HEADING_1 }
            val tableHeaderIdx = blocks.indexOfFirst { it.type == BlockType.TABLE_ROW && it.isTableHeader }
            val tableRow1Idx = blocks.indexOfFirst { it.type == BlockType.TABLE_ROW && !it.isTableHeader && it.tableRowIndex == 1 }
            val cellImgIdx = blocks.indexOfFirst { it.type == BlockType.IMAGE }
            val tableRow2Idx = blocks.indexOfFirst { it.type == BlockType.TABLE_ROW && it.tableRowIndex == 2 }
            val epub2ParaIdx = blocks.indexOfFirst { it.text.contains("EPUB 2 виноскою") }
            val epub3ParaIdx = blocks.indexOfFirst { it.text.contains("EPUB 3 виноскою") }
            val poemIdx = blocks.indexOfFirst { it.text.contains("Реве та стогне") }
            val authorStyledIdx = blocks.indexOfFirst { it.text.contains("Авторський стиль абзацу") }
            val bidiIdx = blocks.indexOfFirst { it.text.contains("Київ 42") && it.text.contains("API v3.5") && it.lang == "ar" }
            val hebrewIdx = blocks.indexOfFirst { it.text.contains("שלום 2026") && it.lang == "he" }
            val jpIdx = blocks.indexOfFirst { it.text.contains("「東京」から『京都』へ") }
            val fnE2Idx = blocks.indexOfFirst { it.type == BlockType.FOOTNOTE && it.text.contains("Примітка EPUB 2") }
            val fnE3Idx = blocks.indexOfFirst { it.type == BlockType.FOOTNOTE && it.text.contains("Примітка EPUB 3") }

            assertTrue(headingIdx >= 0, "Heading block missing")
            assertTrue(tableHeaderIdx > headingIdx, "Table header must follow heading")
            assertTrue(tableRow1Idx > tableHeaderIdx, "Table row 1 must follow table header")
            assertTrue(cellImgIdx > tableRow1Idx && cellImgIdx < tableRow2Idx, "Cell illustration must remain between row 1 and row 2")
            assertTrue(authorStyledIdx > poemIdx, "Author-styled paragraph must follow poem")
            assertTrue(bidiIdx > authorStyledIdx, "Mixed Arabic BiDi paragraph must follow author-styled paragraph")
            assertTrue(hebrewIdx > bidiIdx, "Mixed Hebrew BiDi paragraph must follow Arabic paragraph")
            assertTrue(jpIdx > hebrewIdx, "Japanese ruby paragraph must follow Hebrew BiDi paragraph")
            assertTrue(fnE2Idx >= 0 && fnE3Idx >= 0, "EPUB 2 and EPUB 3 footnote blocks must be parsed")

            val spokenIds = NarrationPlan.spokenBlockIds(blocks)
            assertTrue(headingIdx in spokenIds, "Heading must be spoken")
            assertTrue(epub2ParaIdx in spokenIds, "EPUB 2 body paragraph must be spoken")
            assertTrue(epub3ParaIdx in spokenIds, "EPUB 3 body paragraph must be spoken")
            assertTrue(bidiIdx in spokenIds, "Mixed BiDi paragraph must be spoken")
            assertTrue(jpIdx in spokenIds, "Japanese ruby paragraph must be spoken")
            assertTrue(fnE2Idx !in spokenIds, "Inline EPUB 2 footnote must NOT be double-spoken in TTS order")
            assertTrue(fnE3Idx !in spokenIds, "Inline EPUB 3 footnote must NOT be double-spoken in TTS order")
            assertTrue(spokenIds == spokenIds.sorted(), "TTS narration order must be strictly monotonic in reading order")

            // 2. Verify TalkBack heading, table CollectionItemInfo, cell image alt, and noteref actions on rendered views
            val headingView = renderAdapterView(instrumentation, listView, headingIdx)
            val headingNode = obtainNodeInfo(instrumentation, headingView)
            assertTrue(
                headingView.isAccessibilityHeading || headingNode.isHeading,
                "TalkBack heading node must have isHeading=true (idx=$headingIdx, view=${headingView.javaClass.simpleName}, viewHeading=${headingView.isAccessibilityHeading}, nodeHeading=${headingNode.isHeading}, text='${headingNode.text}', state='${headingNode.stateDescription}')",
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sd = headingView.stateDescription?.toString() ?: headingNode.stateDescription?.toString()
                assertTrue(
                    sd?.contains("1") == true,
                    "Heading level stateDescription missing: viewSd=${headingView.stateDescription}, nodeSd=${headingNode.stateDescription}",
                )
            }

            val thView = renderAdapterView(instrumentation, listView, tableHeaderIdx)
            assertTrue(thView is HorizontalScrollView, "Structured table header row must render inside HorizontalScrollView for 2D scrolling")
            val thNode = obtainNodeInfo(instrumentation, thView)
            val thColInfo = thNode.collectionItemInfo
            assertTrue(thColInfo != null, "Table header must expose CollectionItemInfo for TalkBack")
            assertTrue(thColInfo!!.isHeading, "Table header CollectionItemInfo.isHeading must be true")
            assertEq(0, thColInfo.rowIndex, "Table header rowIndex must be 0")
            assertEq(3, thColInfo.columnSpan, "Table header columnCount must be 3")

            val tr1View = renderAdapterView(instrumentation, listView, tableRow1Idx)
            assertTrue(tr1View is HorizontalScrollView, "Structured table data row must render inside HorizontalScrollView")
            val tr1Node = obtainNodeInfo(instrumentation, tr1View)
            val tr1ColInfo = tr1Node.collectionItemInfo
            assertTrue(tr1ColInfo != null, "Table row 1 must expose CollectionItemInfo")
            assertEq(1, tr1ColInfo!!.rowIndex, "Table row 1 rowIndex must be 1")
            assertEq(2, tr1ColInfo.rowSpan, "Table row 1 rowspan=2 must be exposed to TalkBack")
            val tr1InlineThumb = findFirstImageView(tr1View)
            assertTrue(tr1InlineThumb != null, "Table row 1 must render inline cell illustration thumbnail inside the 2D grid")
            assertTrue(
                tr1InlineThumb!!.contentDescription?.toString()?.contains("Графік у клітинці") == true,
                "Inline cell thumbnail must expose alt-text to TalkBack: ${tr1InlineThumb.contentDescription}",
            )

            val imgView = renderAdapterView(instrumentation, listView, cellImgIdx)
            assertTrue(imgView is ImageView, "Cell illustration must render as ImageView")
            assertTrue(
                imgView.contentDescription?.toString()?.contains("Графік у клітинці") == true,
                "Cell illustration alt-text missing from TalkBack contentDescription: ${imgView.contentDescription}",
            )

            val epub2View = renderAdapterView(instrumentation, listView, epub2ParaIdx)
            val epub2Node = obtainNodeInfo(instrumentation, epub2View)
            assertTrue(
                epub2Node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK },
                "EPUB 2 footnote link paragraph must expose TalkBack ACTION_CLICK",
            )

            // 3. Verify poetry whitespace preservation on rendered TextView
            val poemView = renderAdapterView(instrumentation, listView, poemIdx) as HighlightTextView
            val poemRendered = poemView.text.toString()
            assertTrue(poemRendered.startsWith("  Реве"), "Rendered poetry must keep leading indentation: '$poemRendered'")
            assertTrue(poemRendered.contains("\n    Сердитий"), "Rendered poetry must keep indented second line: '$poemRendered'")

            // 4. Verify mixed-direction UTF-16 ranges vs Layout.getSelectionPath & HighlightTextView BEFORE and AFTER reflow
            val bidiBlock = blocks[bidiIdx]
            val bidiView = renderAdapterView(instrumentation, listView, bidiIdx) as HighlightTextView
            assertEq(View.TEXT_DIRECTION_RTL, bidiView.textDirection, "RTL block must use TEXT_DIRECTION_RTL")
            assertEq(View.LAYOUT_DIRECTION_RTL, bidiView.layoutDirection, "RTL block must use LAYOUT_DIRECTION_RTL")

            val ukStart = bidiBlock.text.indexOf("Київ 42")
            val ukEnd = ukStart + "Київ 42".length
            val enStart = bidiBlock.text.indexOf("API v3.5")
            val enEnd = enStart + "API v3.5".length
            val crossStart = bidiBlock.text.indexOf("2026")
            val crossEnd = ukEnd

            // Measure at width=720px (initial 18sp)
            verifySelectionMatchesHighlights(instrumentation, bidiView, widthPx = 720, textSizeSp = 18f, ranges = listOf(ukStart to ukEnd, enStart to enEnd, crossStart to crossEnd), label = "before-reflow")
            // Reflow at narrower width=420px + larger 28sp (simulating orientation/reflow + large font)
            verifySelectionMatchesHighlights(instrumentation, bidiView, widthPx = 420, textSizeSp = 28f, ranges = listOf(ukStart to ukEnd, enStart to enEnd, crossStart to crossEnd), label = "after-reflow")

            // 4b. Verify Hebrew mixed-direction UTF-16 ranges & paragraph-level textLocale switching
            val heBlock = blocks[hebrewIdx]
            val heView = renderAdapterView(instrumentation, listView, hebrewIdx) as HighlightTextView
            assertEq(View.TEXT_DIRECTION_RTL, heView.textDirection, "Hebrew RTL block must use TEXT_DIRECTION_RTL")
            assertEq("he", heView.textLocale.language.let { if (it == "iw") "he" else it }, "Hebrew block must set textLocale=he")
            assertEq("ar", bidiView.textLocale.language, "Arabic block must set textLocale=ar")
            val heUkStart = heBlock.text.indexOf("Київ 42")
            val heUkEnd = heUkStart + "Київ 42".length
            val heNumStart = heBlock.text.indexOf("2026")
            val heNumEnd = heNumStart + "2026".length
            verifySelectionMatchesHighlights(instrumentation, heView, widthPx = 720, textSizeSp = 18f, ranges = listOf(heUkStart to heUkEnd, heNumStart to heNumEnd), label = "he-before-reflow")
            verifySelectionMatchesHighlights(instrumentation, heView, widthPx = 420, textSizeSp = 28f, ranges = listOf(heUkStart to heUkEnd, heNumStart to heNumEnd), label = "he-after-reflow")

            // 5. Verify Japanese ruby spans, CJK punctuation, textLocale=ja & UTF-16 base offsets before/after reflow
            val jpBlock = blocks[jpIdx]
            assertEq("「東京」から『京都』へ、静かに。", jpBlock.text, "Japanese ruby + CJK punctuation base text must stay clean UTF-16")
            val jpView = renderAdapterView(instrumentation, listView, jpIdx) as HighlightTextView
            assertEq("ja", jpView.textLocale.language, "Japanese block must set textLocale=ja")
            val spanned = jpView.text as android.text.Spanned
            val rubySpans = spanned.getSpans(0, spanned.length, RubyAnnotationSpan::class.java)
            assertEq(2, rubySpans.size, "Expected 2 RubyAnnotationSpan instances on Japanese block")
            val tokyoStart = jpBlock.text.indexOf("東京")
            val kyotoStart = jpBlock.text.indexOf("京都")
            verifySelectionMatchesHighlights(instrumentation, jpView, widthPx = 720, textSizeSp = 18f, ranges = listOf(tokyoStart to (tokyoStart + 2), kyotoStart to (kyotoStart + 2)), label = "jp-before-reflow")
            verifySelectionMatchesHighlights(instrumentation, jpView, widthPx = 360, textSizeSp = 28f, ranges = listOf(tokyoStart to (tokyoStart + 2), kyotoStart to (kyotoStart + 2)), label = "jp-after-reflow")

            // 6. Verify OPF RTL page progression, vertical-rl writing mode diagnostics & typography notice
            var isRtl = false
            var writingMode = WritingModeHint.HORIZONTAL_TB
            var notice: ReaderTypographyNotice.Notice? = null
            instrumentation.runOnMainSync {
                isRtl = activity.isRtlForTest()
                writingMode = activity.currentWritingModeForTest()
                notice = activity.currentTypographyNoticeForTest()
            }
            assertTrue(isRtl, "OPF page-progression-direction='rtl' + vertical-rl must drive isRtlForTest() == true")
            assertEq(WritingModeHint.VERTICAL_RL, writingMode, "Chapter writing mode must surface VERTICAL_RL")
            assertTrue(notice != null && notice!!.hasVerticalFallback, "Vertical writing fallback notice must be surfaced truthfully")

            // 7. Verify author-vs-user precedence (respectPublisherStyles=true vs false)
            val styledAuthorView = renderAdapterView(instrumentation, listView, authorStyledIdx) as HighlightTextView
            val authorPadStart = styledAuthorView.paddingStart
            val authorLineMult = styledAuthorView.lineSpacingMultiplier
            val authorTextSizePx = styledAuthorView.textSize
            assertTrue(authorLineMult >= 1.75f, "Author line-height 1.8 must apply when respectPublisherStyles=true (got $authorLineMult)")

            prefs.respectPublisherStyles = false
            val overriddenView = renderAdapterView(instrumentation, listView, authorStyledIdx) as HighlightTextView
            assertTrue(
                overriddenView.paddingStart < authorPadStart,
                "Disabling respectPublisherStyles must remove author CSS start margin (before=$authorPadStart, after=${overriddenView.paddingStart})",
            )
            assertTrue(
                overriddenView.lineSpacingMultiplier < authorLineMult,
                "Disabling respectPublisherStyles must restore user lineSpacingMult (before=$authorLineMult, after=${overriddenView.lineSpacingMultiplier})",
            )
            assertTrue(
                overriddenView.textSize < authorTextSizePx,
                "Disabling respectPublisherStyles must restore user fontSizeSp over author 1.25em (before=$authorTextSizePx, after=${overriddenView.textSize})",
            )
        } finally {
            activity?.let { act ->
                instrumentation.runOnMainSync { if (!act.isFinishing) act.finish() }
            }
            prefs.fontSizeSp = savedFontSize
            prefs.respectPublisherStyles = savedRespectStyles
            prefs.bionicReading = savedBionic
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            epubFile.delete()
        }
    }

    private fun verifySelectionMatchesHighlights(
        instrumentation: Instrumentation,
        tv: HighlightTextView,
        widthPx: Int,
        textSizeSp: Float,
        ranges: List<Pair<Int, Int>>,
        label: String,
    ) {
        instrumentation.runOnMainSync {
            tv.textSize = textSizeSp
            val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            tv.measure(wSpec, hSpec)
            tv.layout(0, 0, tv.measuredWidth, tv.measuredHeight)

            val lyt = tv.layout ?: throw AssertionError("$label: TextView layout is null")
            val padL = tv.totalPaddingLeft.toFloat()
            val padT = tv.totalPaddingTop.toFloat()

            for ((start, end) in ranges) {
                val rects = tv.computeHighlightRectsForRange(start, end)
                assertTrue(rects.isNotEmpty(), "$label: computeHighlightRectsForRange($start,$end) returned empty")

                val selPath = Path()
                lyt.getSelectionPath(start, end, selPath)
                val rawBounds = RectF()
                selPath.computeBounds(rawBounds, true)
                val clip = android.graphics.Region(
                    minOf(0, kotlin.math.floor(rawBounds.left).toInt()),
                    minOf(0, kotlin.math.floor(rawBounds.top).toInt()),
                    maxOf(lyt.width, kotlin.math.ceil(rawBounds.right).toInt()).coerceAtLeast(1),
                    maxOf(lyt.height, kotlin.math.ceil(rawBounds.bottom).toInt()).coerceAtLeast(1),
                )
                val selRegion = android.graphics.Region().apply { setPath(selPath, clip) }
                val selAreaBounds = RectF(selRegion.bounds)
                selAreaBounds.offset(padL, padT)

                val union = RectF(rects[0])
                for (k in 1 until rects.size) union.union(rects[k])

                assertTrue(
                    abs(union.left - selAreaBounds.left) <= 2.5f &&
                        abs(union.right - selAreaBounds.right) <= 2.5f &&
                        abs(union.top - selAreaBounds.top) <= 2.5f &&
                        abs(union.bottom - selAreaBounds.bottom) <= 2.5f,
                    "$label: highlight union $union diverged from Layout.getSelectionPath area bounds $selAreaBounds for [$start,$end)",
                )
                val startLine = lyt.getLineForOffset(start)
                val endLine = lyt.getLineForOffset((end - 1).coerceAtLeast(start))
                val expectedTop = padT + lyt.getLineTop(startLine)
                val endLineTop = padT + lyt.getLineTop(endLine)
                val expectedBottomMax = padT + lyt.getLineBottom(endLine)
                assertTrue(
                    abs(union.top - expectedTop) <= 2.5f &&
                        union.bottom > endLineTop &&
                        union.bottom <= expectedBottomMax + 2.5f,
                    "$label: highlight vertical span [${union.top},${union.bottom}] diverged from lines $startLine..$endLine [$expectedTop,$expectedBottomMax]",
                )
            }
        }
    }

    private fun renderAdapterView(instrumentation: Instrumentation, listView: ListView, position: Int): View {
        var result: View? = null
        instrumentation.runOnMainSync {
            result = listView.adapter.getView(position, null, listView)
        }
        return checkNotNull(result) { "Adapter returned null for position $position" }
    }

    private fun obtainNodeInfo(instrumentation: Instrumentation, view: View): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        instrumentation.runOnMainSync {
            node = view.createAccessibilityNodeInfo()
        }
        return checkNotNull(node)
    }

    private fun waitForListViewPopulated(
        instrumentation: Instrumentation,
        activity: ReaderActivity,
        minCount: Int,
        timeoutMs: Long = 10_000L,
    ): ListView {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var found: ListView? = null
            instrumentation.runOnMainSync {
                val f = ReaderActivity::class.java.getDeclaredField("blocksListView").apply { isAccessible = true }
                val lv = f.get(activity) as? ListView
                if (lv != null && (lv.adapter?.count ?: 0) >= minCount) {
                    found = lv
                }
            }
            if (found != null) return found!!
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out waiting for ReaderActivity blocksListView to populate >= $minCount items")
    }

    @Suppress("UNCHECKED_CAST")
    private fun readCurrentBlocks(instrumentation: Instrumentation, activity: ReaderActivity): List<ReaderBlock> {
        var blocks: List<ReaderBlock> = emptyList()
        instrumentation.runOnMainSync {
            val f = ReaderActivity::class.java.getDeclaredField("currentBlocks").apply { isAccessible = true }
            blocks = (f.get(activity) as? List<ReaderBlock>).orEmpty()
        }
        return blocks
    }

    private fun buildComprehensiveC07Epub(target: File) {
        val pngBytes = ByteArrayOutputStream().also { out ->
            val bmp = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFF336699.toInt())
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
        }.toByteArray()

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
                <dc:identifier id="uid">urn:uuid:c07-avd-fixture</dc:identifier>
                <dc:title>C07 XHTML Semantics RTL Fixture</dc:title>
                <dc:creator>HolosReader QA</dc:creator>
                <dc:language>uk</dc:language>
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="css" href="styles.css" media-type="text/css"/>
                <item id="img1" href="img/cell.png" media-type="image/png"/>
              </manifest>
              <spine page-progression-direction="rtl">
                <itemref idref="ch1"/>
              </spine>
            </package>
        """.trimIndent()

        val css = """
            .poem { white-space: pre-wrap; margin-left: 1.5em; }
            section.callout div.inner p { margin-left: 2.5em; line-height: 1.8; font-size: 1.25em; }
            .jp-vert { writing-mode: vertical-rl; }
        """.trimIndent()

        val xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="uk" dir="ltr">
            <head><link rel="stylesheet" href="styles.css"/></head>
            <body>
              <h1>Тестовий розділ C07</h1>
              <table>
                <caption>Зведена таблиця</caption>
                <thead><tr><th colspan="2">Зведення</th><th>Графік</th></tr></thead>
                <tbody>
                  <tr>
                    <th scope="row" rowspan="2">Київ</th>
                    <td>2026</td>
                    <td><img src="img/cell.png" alt="Графік у клітинці"/></td>
                  </tr>
                  <tr>
                    <td>2027</td>
                    <td>Другий рядок</td>
                  </tr>
                </tbody>
              </table>
              <ol start="3">
                <li>Перший пункт<ul><li>Вкладений підпункт</li></ul></li>
              </ol>
              <p>Абзац із EPUB 2 виноскою<sup><a id="ref-e2" href="#fn-e2">1</a></sup>.</p>
              <p>Абзац із EPUB 3 виноскою<a id="ref-e3" epub:type="noteref" href="#fn-e3">[2]</a>.</p>
              <div class="poem">  Реве та стогне Дніпр широкий,
                Сердитий вітер завива.</div>
              <section class="callout"><div class="inner"><p>Авторський стиль абзацу з відступом та інтервалом.</p></div></section>
              <p lang="ar" dir="rtl">العدد 2026: <span lang="uk" dir="ltr">Київ 42</span> و <span lang="en" dir="ltr">API v3.5</span> في النص.</p>
              <p lang="he" dir="rtl">שלום 2026: <span lang="uk" dir="ltr">Київ 42</span> בעברית.</p>
              <p class="jp-vert" lang="ja" dir="ltr">「<ruby>東京<rp>(</rp><rt>とうきょう</rt><rp>)</rp></ruby>」から『<ruby>京都<rp>(</rp><rt>きょうと</rt><rp>)</rp></ruby>』へ、静かに。</p>
              <div id="fn-e2" class="footnote"><p>Примітка EPUB 2. <a href="#ref-e2">↩</a></p></div>
              <aside id="fn-e3" epub:type="footnote"><p>Примітка EPUB 3. <a epub:type="backlink" href="#ref-e3">↩</a></p></aside>
            </body></html>
        """.trimIndent()

        ZipOutputStream(FileOutputStream(target)).use { zos ->
            val mime = "application/epub+zip".toByteArray()
            val me = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            }
            zos.putNextEntry(me); zos.write(mime); zos.closeEntry()
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry()
            }
            put("META-INF/container.xml", containerXml.toByteArray())
            put("OEBPS/content.opf", opfXml.toByteArray())
            put("OEBPS/styles.css", css.toByteArray())
            put("OEBPS/ch1.xhtml", xhtml.toByteArray())
            put("OEBPS/img/cell.png", pngBytes)
        }
    }

    fun verifies2dTableGridCellImagesCalloutsCodeAndFontScaleReadability(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val prefs = ReaderPreferences(ctx)
        val savedFontSize = prefs.fontSizeSp
        val savedRespectStyles = prefs.respectPublisherStyles
        val savedBionic = prefs.bionicReading

        val epubFile = File(ctx.cacheDir, "d07_xhtml_grid_${UUID.randomUUID().toString().take(8)}.epub")
        val db = BookDatabase(ctx)
        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null

        try {
            buildD07StructuredEpub(epubFile)
            val book = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import D07 structured XHTML EPUB"
            }
            importedBook = book

            prefs.respectPublisherStyles = true
            prefs.bionicReading = false
            prefs.fontSizeSp = 18f

            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            activity = instrumentation.startActivitySync(intent) as ReaderActivity

            val listView = waitForListViewPopulated(instrumentation, activity, minCount = 10)
            val blocks = readCurrentBlocks(instrumentation, activity)

            val wideHeaderIdx = blocks.indexOfFirst { it.type == BlockType.TABLE_ROW && it.isTableHeader }
            val wideRow1Idx = blocks.indexOfFirst { it.type == BlockType.TABLE_ROW && !it.isTableHeader && it.tableRowIndex == 1 }
            val wideRow2Idx = blocks.indexOfFirst { it.type == BlockType.TABLE_ROW && !it.isTableHeader && it.tableRowIndex == 2 }
            val calloutIdx = blocks.indexOfFirst { it.type == BlockType.BLOCKQUOTE && it.text.contains("Врізка D07") }
            val codeIdx = blocks.indexOfFirst { it.typography.isMonospace && it.text.contains("fun renderGrid") }
            val footnoteIdx = blocks.indexOfFirst { it.type == BlockType.FOOTNOTE && it.text.contains("Примітка D07") }

            assertTrue(wideHeaderIdx >= 0 && wideRow1Idx >= 0 && wideRow2Idx >= 0, "4-column table rows missing")
            assertTrue(calloutIdx >= 0, "Sidebar/callout block missing")
            assertTrue(codeIdx >= 0, "Preformatted code block missing")
            assertTrue(footnoteIdx >= 0, "Footnote block missing")

            // Callout & code remain in TTS order; footnote is excluded
            val spokenIds = NarrationPlan.spokenBlockIds(blocks)
            assertTrue(calloutIdx in spokenIds, "Callout/sidebar must remain in TTS reading order")
            assertTrue(codeIdx in spokenIds, "Code block must remain in TTS reading order")
            assertTrue(footnoteIdx !in spokenIds, "Inline footnote must be excluded from normal TTS reading order")

            val viewportW = (ctx.resources.displayMetrics.widthPixels - (32 * ctx.resources.displayMetrics.density).toInt()).coerceAtLeast(320)
            val fontScale = ctx.resources.configuration.fontScale

            // Measure 4-column table rows at device viewport width (verifies 2D horizontal scroll & zero clipping at 1.0x and 2.0x)
            val headerHsv = renderAdapterView(instrumentation, listView, wideHeaderIdx) as HorizontalScrollView
            val row1Hsv = renderAdapterView(instrumentation, listView, wideRow1Idx) as HorizontalScrollView
            val row2Hsv = renderAdapterView(instrumentation, listView, wideRow2Idx) as HorizontalScrollView

            instrumentation.runOnMainSync {
                val wSpec = View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                for (hsv in listOf(headerHsv, row1Hsv, row2Hsv)) {
                    hsv.measure(wSpec, hSpec)
                    hsv.layout(0, 0, hsv.measuredWidth, hsv.measuredHeight)
                    val inner = hsv.getChildAt(0)
                    assertTrue(hsv.measuredHeight > 0, "Table row measuredHeight must be > 0 (fontScale=$fontScale)")
                    assertTrue(inner.measuredWidth >= viewportW, "4-column 2D table grid must expand >= viewport width for horizontal scrolling (inner=${inner.measuredWidth}, viewport=$viewportW, fontScale=$fontScale)")
                    if (fontScale >= 1.5f) {
                        assertTrue(inner.measuredWidth > viewportW, "At 200% fontScale=$fontScale, 4-column table must overflow horizontally into HorizontalScrollView instead of clipping (inner=${inner.measuredWidth}, viewport=$viewportW)")
                    }
                }
            }

            // Verify inline thumbnail inside cell (col 1) and per-cell TalkBack CollectionItemInfo
            val inlineThumb = findFirstImageView(row1Hsv)
            assertTrue(inlineThumb != null, "Row 1 cell illustration thumbnail missing inside HorizontalScrollView")
            assertTrue(
                inlineThumb!!.contentDescription?.toString()?.contains("Схема клітинки D07") == true,
                "Row 1 cell thumbnail alt-text missing: ${inlineThumb.contentDescription}",
            )
            val row1Inner = row1Hsv.getChildAt(0) as LinearLayout
            val cellNodes = ArrayList<AccessibilityNodeInfo>()
            for (c in 0 until row1Inner.childCount) {
                val child = row1Inner.getChildAt(c)
                if (child is LinearLayout) {
                    cellNodes.add(obtainNodeInfo(instrumentation, child))
                }
            }
            assertEq(4, cellNodes.size, "Row 1 must render 4 structured cell containers")
            assertTrue(cellNodes[0].collectionItemInfo?.isHeading == true, "Row header cell must expose isHeading=true")
            assertEq(2, cellNodes[0].collectionItemInfo?.rowSpan, "Row header cell must expose rowSpan=2")
            assertEq(3, cellNodes[3].collectionItemInfo?.columnIndex, "Image cell must expose columnIndex=3")

            // Verify callout, code, and footnote render cleanly with zero line clipping at current fontScale (1.0x & 2.0x)
            for ((label, idx) in listOf("callout" to calloutIdx, "code" to codeIdx, "footnote" to footnoteIdx)) {
                val tv = renderAdapterView(instrumentation, listView, idx) as TextView
                instrumentation.runOnMainSync {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    tv.measure(wSpec, hSpec)
                    tv.layout(0, 0, tv.measuredWidth, tv.measuredHeight)
                    val lyt = tv.layout ?: throw AssertionError("$label layout is null")
                    assertTrue(tv.measuredHeight >= lyt.height, "$label clipped vertically: measured=${tv.measuredHeight} < layout=${lyt.height} (fontScale=$fontScale)")
                    assertTrue(lyt.lineCount >= 1, "$label must render >= 1 line")
                }
            }
        } finally {
            activity?.let { act ->
                instrumentation.runOnMainSync { if (!act.isFinishing) act.finish() }
            }
            prefs.fontSizeSp = savedFontSize
            prefs.respectPublisherStyles = savedRespectStyles
            prefs.bionicReading = savedBionic
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            epubFile.delete()
        }
    }

    private fun findFirstImageView(root: View): ImageView? {
        if (root is ImageView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findFirstImageView(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun buildD07StructuredEpub(target: File) {
        val pngBytes = ByteArrayOutputStream().also { out ->
            val bmp = Bitmap.createBitmap(64, 40, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFF2E7D32.toInt())
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
        }.toByteArray()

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
                <dc:identifier id="uid">urn:uuid:d07-xhtml-grid-fixture</dc:identifier>
                <dc:title>D07 Structured XHTML Fixture</dc:title>
                <dc:creator>HolosReader QA</dc:creator>
                <dc:language>uk</dc:language>
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="img1" href="img/d07_cell.png" media-type="image/png"/>
              </manifest>
              <spine>
                <itemref idref="ch1"/>
              </spine>
            </package>
        """.trimIndent()

        val xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="uk" dir="ltr">
            <body>
              <h1>Таблиці та структурований вміст D07</h1>
              <table>
                <caption>Чотириколонкова таблиця D07</caption>
                <thead>
                  <tr><th>Регіон</th><th>Ілюстрація</th><th colspan="2">Показники за роками</th></tr>
                </thead>
                <tbody>
                  <tr>
                    <th scope="row" rowspan="2">Київ</th>
                    <td>2026: 120</td>
                    <td>2027: 145</td>
                    <td><img src="img/d07_cell.png" alt="Схема клітинки D07"/></td>
                  </tr>
                  <tr>
                    <td>2026: 130</td>
                    <td>2027: 155</td>
                    <td>Текстова клітинка</td>
                  </tr>
                </tbody>
              </table>
              <aside epub:type="sidebar"><p>Врізка D07: важлива порада для читача, що залишається в порядку читання.</p></aside>
              <pre><code>fun renderGrid(cols: Int) {
    println("cols=${'$'}cols")
}</code></pre>
              <p>Абзац із посиланням на примітку<a id="d07-ref" epub:type="noteref" href="#d07-fn">[1]</a>.</p>
              <aside id="d07-fn" epub:type="footnote"><p>Примітка D07 не повинна дублюватися у звичайному озвученні. <a epub:type="backlink" href="#d07-ref">↩</a></p></aside>
            </body></html>
        """.trimIndent()

        ZipOutputStream(FileOutputStream(target)).use { zos ->
            val mime = "application/epub+zip".toByteArray()
            val me = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            }
            zos.putNextEntry(me); zos.write(mime); zos.closeEntry()
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry()
            }
            put("META-INF/container.xml", containerXml.toByteArray())
            put("OEBPS/content.opf", opfXml.toByteArray())
            put("OEBPS/ch1.xhtml", xhtml.toByteArray())
            put("OEBPS/img/d07_cell.png", pngBytes)
        }
    }

    private fun assertTrue(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError(msg)
    }

    private fun <T> assertEq(expected: T, actual: T, msg: String) {
        if (expected != actual) throw AssertionError("$msg (expected=$expected, actual=$actual)")
    }
}
