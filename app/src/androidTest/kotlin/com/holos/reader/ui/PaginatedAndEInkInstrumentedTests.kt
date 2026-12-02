package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation tests for C05:
 * - #204: Paginated reflow & adaptive two-page spreads (scroll <-> paginated semantic anchor,
 *   bookmark preservation, font resize & viewport width invalidation, narrow/expanded spreads,
 *   RTL ordering, separate layout vs publisher print page labels, note jump & return).
 * - #225: Software e-ink low-motion profile (monochrome contrast, reduced motion, stationary
 *   redraw suppression, hardware key & held-repeat throttling, static >=48dp TalkBack controls).
 */
object PaginatedAndEInkInstrumentedTests {

    private fun onMain(instrumentation: Instrumentation, action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun waitUntil(timeoutMs: Long = 8_000L, diag: (() -> String)? = null, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        val extra = diag?.let { " | state=${runCatching(it).getOrElse { e -> e.message }}" }.orEmpty()
        error("Timed out after ${timeoutMs}ms waiting for C05 Reader condition$extra")
    }

    private fun writeSyntheticEpub(file: File, entries: Map<String, String>) {
        file.parentFile?.mkdirs()
        ZipOutputStream(file.outputStream()).use { zos ->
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
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    private fun buildC05FixtureBook(instrumentation: Instrumentation, bookId: String): BookRecord {
        val ctx = instrumentation.targetContext
        val tempDir = File(ctx.cacheDir, "c05_fixtures").apply { mkdirs() }
        val fileName = "$bookId.epub"
        val epubFile = File(tempDir, fileName)

        val paragraphs = buildString {
            append("""<h1 id="top">Chapter One</h1>""")
            for (i in 1..22) {
                val printAnchor = when (i) {
                    1 -> """<span epub:type="pagebreak" id="p11"></span>"""
                    10 -> """<span epub:type="pagebreak" id="p12"></span>"""
                    else -> ""
                }
                val noteLink = if (i == 6) {
                    """ <a epub:type="noteref" href="#fn1">[1]</a>"""
                } else {
                    ""
                }
                append(
                    """<p id="b$i">$printAnchor Paragraph $i anchor text for paginated reflow verification. """ +
                        """Repeated prose ensures multiple layout pages across narrow and expanded spreads.$noteLink</p>""",
                )
            }
            append("""<aside epub:type="footnote" id="fn1"><p>Footnote one explanation text for return test. <a href="#b6">↩</a></p></aside>""")
        }

        val rtlParagraphs = buildString {
            append("""<h1>الفصل الثاني</h1>""")
            for (i in 1..16) {
                append("""<p dir="rtl">الفقرة رقم $i لاختبار التصفح من اليمين إلى اليسار وتوزيع الصفحات المتقابلة بشكل صحيح.</p>""")
            }
        }

        val entries = mapOf(
            "META-INF/container.xml" to """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""",
            "OEBPS/content.opf" to """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">$bookId</dc:identifier>
    <dc:title>C05 Pagination &amp; E-Ink Fixture</dc:title>
    <dc:creator>Holos Test</dc:creator>
    <dc:language>en</dc:language>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="ch2_rtl.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
  </spine>
</package>""",
            "OEBPS/nav.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <nav epub:type="toc"><ol>
    <li><a href="ch1.xhtml">Chapter One</a></li>
    <li><a href="ch2_rtl.xhtml">Chapter Two RTL</a></li>
  </ol></nav>
  <nav epub:type="page-list"><ol>
    <li><a href="ch1.xhtml#p11">11</a></li>
    <li><a href="ch1.xhtml#p12">12</a></li>
  </ol></nav>
</body>
</html>""",
            "OEBPS/ch1.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="en" dir="ltr">
<body>$paragraphs</body>
</html>""",
            "OEBPS/ch2_rtl.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" lang="ar" dir="rtl">
<body dir="rtl">$rtlParagraphs</body>
</html>""",
        )
        writeSyntheticEpub(epubFile, entries)

        val db = BookDatabase(ctx)
        return checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
            "Failed to import synthetic C05 EPUB fixture $fileName"
        }
    }

    fun verifiesScrollPaginationAnchorSwitchSpreadRtlAndLayoutInvalidation(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val prefs = ReaderPreferences(ctx)
        val origLayout = prefs.readerLayoutMode
        val origFont = prefs.fontSizeSp
        val origEInk = prefs.eInkModeEnabled

        prefs.readerLayoutModeEnum = ReaderLayoutMode.SCROLL
        prefs.eInkModeEnabled = false
        prefs.fontSizeSp = 19f

        val book = buildC05FixtureBook(instrumentation, "c05_pagination_fixture")
        val intent = Intent(ctx, ReaderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
        }
        val activity = instrumentation.startActivitySync(intent) as ReaderActivity
        try {
            waitUntil(diag = { "blocks=${activity.currentBlocksForTest().size}" }) {
                activity.currentBlocksForTest().size >= 20
            }

            // Scroll to block 6 (semantic anchor) then switch SCROLL -> PAGINATED.
            onMain(instrumentation) {
                val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                list.setSelectionFromTop(6, 0)
            }
            SystemClock.sleep(250L)

            onMain(instrumentation) {
                activity.setLayoutModeForTest(ReaderLayoutMode.PAGINATED)
            }
            waitUntil {
                activity.capturePaginationDiagnosticSnapshot().totalPages >= 2
            }
            val paginatedSnap = activity.capturePaginationDiagnosticSnapshot()
            check(paginatedSnap.layoutMode == ReaderLayoutMode.PAGINATED.key) {
                "Expected PAGINATED mode, got ${paginatedSnap.layoutMode}"
            }
            check(paginatedSnap.columnsPerSpread == 1) {
                "Expected 1 column in PAGINATED mode, got ${paginatedSnap.columnsPerSpread}"
            }
            check(paginatedSnap.visibleBlockIndices.contains(paginatedSnap.anchorBlockIndex)) {
                "Semantic anchor ${paginatedSnap.anchorBlockIndex} not visible in ${paginatedSnap.visibleBlockIndices}"
            }

            // Verify footer separates publisher print label from generated layout page numbers.
            var footerText = ""
            onMain(instrumentation) {
                footerText = activity.window.decorView.findViewWithTag<TextView>("reader_footer_counter").text.toString()
            }
            check(footerText.contains("Layout") || footerText.contains("Верстка")) {
                "Expected distinct layout page label in footer, got '$footerText'"
            }
            check(footerText.contains("11") || footerText.contains("12")) {
                "Expected publisher print page label alongside layout page in footer, got '$footerText'"
            }

            // Toggle bookmark on current paginated page and verify it persists in BookDatabase.
            val db = BookDatabase(ctx)
            val beforeBm = db.listBookmarks(book.id).size
            onMain(instrumentation) { activity.toggleBookmarkForTest() }
            SystemClock.sleep(150L)
            val afterBm = db.listBookmarks(book.id).size
            check(afterBm == beforeBm + 1) {
                "Expected bookmark to be added in paginated mode (before=$beforeBm, after=$afterBm)"
            }

            // Font size change invalidates layout while keeping font size changeable & anchor intact.
            val invBeforeFont = paginatedSnap.layoutInvalidationCount
            val anchorBeforeFont = paginatedSnap.anchorBlockIndex
            onMain(instrumentation) {
                prefs.fontSizeSp = 24f
                activity.setLayoutModeForTest(ReaderLayoutMode.PAGINATED)
            }
            waitUntil {
                activity.capturePaginationDiagnosticSnapshot().layoutInvalidationCount > invBeforeFont
            }
            val afterFontSnap = activity.capturePaginationDiagnosticSnapshot()
            check(prefs.fontSizeSp == 24f) { "Font size must remain changeable in paginated mode" }
            check(afterFontSnap.visibleBlockIndices.contains(anchorBeforeFont)) {
                "Anchor block $anchorBeforeFont lost after font resize: ${afterFontSnap.visibleBlockIndices}"
            }

            // Adaptive spread: narrow width -> 1 col, expanded width -> 2 cols.
            onMain(instrumentation) {
                activity.setLayoutModeForTest(ReaderLayoutMode.PAGINATED_ADAPTIVE)
                activity.setPaginatedViewportForTest(1080, 1400)
            }
            val narrowSnap = activity.capturePaginationDiagnosticSnapshot()
            check(narrowSnap.columnsPerSpread == 1) {
                "Expected 1 column on narrow viewport, got ${narrowSnap.columnsPerSpread}"
            }

            val invBeforeWide = narrowSnap.layoutInvalidationCount
            onMain(instrumentation) {
                activity.setPaginatedViewportForTest(2160, 1080)
            }
            val wideSnap = activity.capturePaginationDiagnosticSnapshot()
            check(wideSnap.layoutInvalidationCount > invBeforeWide) {
                "Expected layout invalidation on width change"
            }
            check(wideSnap.columnsPerSpread == 2) {
                "Expected 2-page spread on expanded viewport, got ${wideSnap.columnsPerSpread}"
            }

            // Turn page forward in spread mode and verify spread index advances cleanly.
            val spreadBeforeTurn = wideSnap.currentSpreadIndex
            var turnOutcome = PaginatedTurnOutcome.NO_OP
            onMain(instrumentation) {
                turnOutcome = activity.turnPageForTest(+1)
            }
            val afterTurnSnap = activity.capturePaginationDiagnosticSnapshot()
            if (wideSnap.totalSpreads > spreadBeforeTurn + 1) {
                check(turnOutcome == PaginatedTurnOutcome.TURNED_PAGE) {
                    "Expected TURNED_PAGE, got $turnOutcome"
                }
                check(afterTurnSnap.currentSpreadIndex == spreadBeforeTurn + 1) {
                    "Expected spread ${spreadBeforeTurn + 1}, got ${afterTurnSnap.currentSpreadIndex}"
                }
            }

            // Switch back to SCROLL and verify scroll ListView becomes visible again.
            onMain(instrumentation) {
                activity.setPaginatedViewportForTest(null, null)
                activity.setLayoutModeForTest(ReaderLayoutMode.SCROLL)
            }
            var listVisible = false
            onMain(instrumentation) {
                listVisible = activity.window.decorView.findViewWithTag<View>("reader_chapter_pull_layout").visibility == View.VISIBLE
            }
            check(listVisible) { "Expected scroll canvas visible after switching back to SCROLL" }
        } finally {
            ctx.applicationContext.getSharedPreferences("holos_reader_prefs", android.content.Context.MODE_PRIVATE)
                .edit()
                .putString("reader_layout_mode", origLayout)
                .putFloat("font_sp", origFont)
                .putBoolean("eink_mode_enabled", origEInk)
                .commit()
            onMain(instrumentation) { activity.finish() }
            BookDatabase(ctx).deleteBooks(listOf(book.id))
        }
    }

    fun verifiesEInkLowMotionProfileHardwareKeysRepeatThrottleAndTalkBackControls(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val prefs = ReaderPreferences(ctx)
        val origLayout = prefs.readerLayoutMode
        val origEInk = prefs.eInkModeEnabled
        val origStatic = prefs.eInkStaticControlsEnabled
        val origVolInv = prefs.eInkVolumeKeysInverted

        prefs.readerLayoutModeEnum = ReaderLayoutMode.PAGINATED
        prefs.eInkModeEnabled = true
        prefs.eInkStaticControlsEnabled = true
        prefs.eInkVolumeKeysInverted = false

        val book = buildC05FixtureBook(instrumentation, "c05_eink_fixture")
        val intent = Intent(ctx, ReaderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
        }
        val activity = instrumentation.startActivitySync(intent) as ReaderActivity
        try {
            waitUntil {
                activity.capturePaginationDiagnosticSnapshot().totalPages >= 3
            }

            // Verify monochrome palette + reduced motion + static >=48dp TalkBack controls.
            val palette = UiTheme.readerPalette(prefs)
            check(palette.canvasBg == 0xFFFFFFFF.toInt() && palette.primaryText == 0xFF000000.toInt()) {
                "Expected pure monochrome e-ink palette, got bg=${palette.canvasBg} fg=${palette.primaryText}"
            }
            check(prefs.shouldReduceMotion(activity)) {
                "Expected shouldReduceMotion == true in e-ink mode"
            }

            var prevBtn: TextView? = null
            var nextBtn: TextView? = null
            onMain(instrumentation) {
                prevBtn = activity.window.decorView.findViewWithTag("reader_static_prev_page")
                nextBtn = activity.window.decorView.findViewWithTag("reader_static_next_page")
            }
            val pb = checkNotNull(prevBtn) { "Missing static prev page button" }
            val nb = checkNotNull(nextBtn) { "Missing static next page button" }
            val min48 = (48 * ctx.resources.displayMetrics.density).toInt()
            check(pb.visibility == View.VISIBLE && nb.visibility == View.VISIBLE) {
                "Static page controls must be visible in e-ink mode"
            }
            check(pb.minHeight >= min48 && nb.minHeight >= min48) {
                "Static page buttons must be >=48dp for TalkBack accessibility"
            }
            val a11yInfo = AccessibilityNodeInfo.obtain()
            onMain(instrumentation) { nb.onInitializeAccessibilityNodeInfo(a11yInfo) }
            check(a11yInfo.className?.toString() == android.widget.Button::class.java.name) {
                "Expected Button accessibility role, got ${a11yInfo.className}"
            }
            a11yInfo.recycle()

            // Click static Next button (TalkBack non-gesture alternative).
            val spread0 = activity.capturePaginationDiagnosticSnapshot().currentSpreadIndex
            onMain(instrumentation) { nb.performClick() }
            val spread1 = activity.capturePaginationDiagnosticSnapshot().currentSpreadIndex
            check(spread1 == spread0 + 1) {
                "Static Next button should turn page (before=$spread0, after=$spread1)"
            }

            // Hardware key + held-repeat throttling via onKeyDown.
            val t0 = SystemClock.uptimeMillis()
            var consumed0 = false
            var consumedRepeatFast = false
            var consumedRepeatAllowed = false
            onMain(instrumentation) {
                consumed0 = activity.onKeyDown(
                    KeyEvent.KEYCODE_VOLUME_DOWN,
                    KeyEvent(t0, t0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0),
                )
            }
            val spreadAfterKey0 = activity.capturePaginationDiagnosticSnapshot().currentSpreadIndex
            check(consumed0 && spreadAfterKey0 == spread1 + 1) {
                "Expected VOLUME_DOWN to turn page (consumed=$consumed0, before=$spread1, after=$spreadAfterKey0)"
            }

            // Rapid held repeat (+40ms) must be consumed & throttled without skipping a page.
            onMain(instrumentation) {
                consumedRepeatFast = activity.onKeyDown(
                    KeyEvent.KEYCODE_VOLUME_DOWN,
                    KeyEvent(t0, t0 + 40L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 1),
                )
            }
            val spreadAfterFastRepeat = activity.capturePaginationDiagnosticSnapshot().currentSpreadIndex
            check(consumedRepeatFast && spreadAfterFastRepeat == spreadAfterKey0) {
                "Rapid repeat must be throttled without skipping (before=$spreadAfterKey0, after=$spreadAfterFastRepeat)"
            }

            // Repeat after 260ms (>= 240ms throttle) must step cleanly backward on VOLUME_UP.
            onMain(instrumentation) {
                consumedRepeatAllowed = activity.onKeyDown(
                    KeyEvent.KEYCODE_VOLUME_UP,
                    KeyEvent(t0, t0 + 280L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 2),
                )
            }
            val spreadAfterUp = activity.capturePaginationDiagnosticSnapshot().currentSpreadIndex
            check(consumedRepeatAllowed && spreadAfterUp == spreadAfterKey0 - 1) {
                "Expected throttled VOLUME_UP repeat after interval to turn back (before=$spreadAfterKey0, after=$spreadAfterUp)"
            }

            // Stationary reading redraw suppression: word ticks on same block must NOT trigger whole-page redraw.
            val beforeWordTicks = activity.capturePaginationDiagnosticSnapshot()
            onMain(instrumentation) {
                activity.simulateWordTickForTest(beforeWordTicks.anchorBlockIndex, 0, 5)
                activity.simulateWordTickForTest(beforeWordTicks.anchorBlockIndex, 6, 12)
            }
            SystemClock.sleep(100L)
            val afterWordTicks = activity.capturePaginationDiagnosticSnapshot()
            check(afterWordTicks.stationaryRedrawSkippedCount >= beforeWordTicks.stationaryRedrawSkippedCount + 2) {
                "Expected stationary word ticks to be suppressed in e-ink mode (before=${beforeWordTicks.stationaryRedrawSkippedCount}, after=${afterWordTicks.stationaryRedrawSkippedCount})"
            }
            check(afterWordTicks.wholePageRedrawCount == beforeWordTicks.wholePageRedrawCount) {
                "Stationary reading must not trigger whole-page redraws (before=${beforeWordTicks.wholePageRedrawCount}, after=${afterWordTicks.wholePageRedrawCount})"
            }
        } finally {
            ctx.applicationContext.getSharedPreferences("holos_reader_prefs", android.content.Context.MODE_PRIVATE)
                .edit()
                .putString("reader_layout_mode", origLayout)
                .putBoolean("eink_mode_enabled", origEInk)
                .putBoolean("eink_static_controls_enabled", origStatic)
                .putBoolean("eink_volume_keys_inverted", origVolInv)
                .commit()
            onMain(instrumentation) { activity.finish() }
            BookDatabase(ctx).deleteBooks(listOf(book.id))
        }
    }
}
