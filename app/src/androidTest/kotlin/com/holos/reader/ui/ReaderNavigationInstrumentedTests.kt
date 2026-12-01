package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation tests for EPUB 3 landmarks & print page-list,
 * EPUB 2 NCX page targets, repeated hrefs/labels, lowercase Roman numerals,
 * non-linear spine, missing targets, books without page metadata, font-size change,
 * cold reopen, return-back navigation, and legacy locators without `occ` (#186, #187).
 */
object ReaderNavigationInstrumentedTests {

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                yieldAll(descendants(root.getChildAt(i)))
            }
        }
    }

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
        error("Timed out after ${timeoutMs}ms waiting for Reader UI condition$extra")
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

    private fun containerXml(opfPath: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent()

    private fun visibleFirstBlockText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
            ?: return ""
        val firstPos = list.firstVisiblePosition
        if (firstPos < 0 || firstPos >= (list.adapter?.count ?: 0)) return ""
        val child = list.getChildAt(0) ?: return ""
        return descendants(child).filterIsInstance<TextView>().map { it.text.toString() }.joinToString(" ")
    }

    private fun visibleFirstPosition(activity: ReaderActivity): Int {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
            ?: return -1
        return list.firstVisiblePosition
    }

    private fun openStockTocSheet(instrumentation: Instrumentation, activity: ReaderActivity) {
        onMain(instrumentation) {
            val tocBtn = descendants(activity.window.decorView).firstOrNull { v ->
                val cd = v.contentDescription?.toString().orEmpty()
                cd.contains("Contents and bookmarks", ignoreCase = true) ||
                    cd.contains("Зміст і закладки", ignoreCase = true)
            } ?: error("Stock TOC button not found in ReaderActivity")
            tocBtn.performClick()
        }
        waitUntil {
            var visible = false
            onMain(instrumentation) {
                visible = activity.window.decorView.findViewWithTag<View>("toc_tab_contents")?.isShown == true
            }
            visible
        }
    }

    fun epub3LandmarksPrintPagesJumpReturnFontChangeAndColdReopen(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val originalFontSize = prefs.fontSizeSp
        val originalFooterHidden = prefs.footerTapHidden
        val tempEpub = File(target.cacheDir, "w07-epub3-nav-fixture.epub")
        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null
        var reopened: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.fontSizeSp = 18f
            prefs.footerTapHidden = false

            writeSyntheticEpub(
                tempEpub,
                mapOf(
                    "META-INF/container.xml" to containerXml("EPUB/package.opf"),
                    "EPUB/package.opf" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <package xmlns="http://www.idpf.org/2007/opf" version="3.3">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>W07 Print Pages Fixture</dc:title>
                            <dc:creator>Holos QA</dc:creator>
                            <dc:language>en</dc:language>
                          </metadata>
                          <manifest>
                            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                            <item id="title" href="text/title.xhtml" media-type="application/xhtml+xml"/>
                            <item id="preface" href="text/preface.xhtml" media-type="application/xhtml+xml"/>
                            <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                            <item id="notes" href="text/notes.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine>
                            <itemref idref="title"/>
                            <itemref idref="preface"/>
                            <itemref idref="ch1"/>
                            <itemref idref="notes" linear="no"/>
                          </spine>
                        </package>
                    """.trimIndent(),
                    "EPUB/nav.xhtml" to """
                        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                          <nav epub:type="toc"><ol>
                            <li><a href="text/title.xhtml">Title Page</a></li>
                            <li><a href="text/preface.xhtml">Preface</a></li>
                            <li><a href="text/ch1.xhtml">Chapter 1</a></li>
                            <li><a href="text/notes.xhtml">Endnotes</a></li>
                          </ol></nav>
                          <nav epub:type="page-list"><ol>
                            <li><a href="text/preface.xhtml#p-iv">iv</a></li>
                            <li><a href="text/preface.xhtml#p-dup-front">1</a></li>
                            <li><a href="text/ch1.xhtml#p-1">1</a></li>
                            <li><a href="text/ch1.xhtml#p-2">2</a></li>
                            <li><a href="text/notes.xhtml#p-99">99</a></li>
                            <li><a href="text/missing.xhtml#p-404">404</a></li>
                          </ol></nav>
                          <nav epub:type="landmarks"><ol>
                            <li><a epub:type="frontmatter" href="text/preface.xhtml">Preface Landmark</a></li>
                            <li><a epub:type="bodymatter chapter" href="text/ch1.xhtml#body-start">Start of Main Story</a></li>
                            <li><a epub:type="backmatter" href="text/notes.xhtml#notes-top">Endnotes Landmark</a></li>
                          </ol></nav>
                        </body></html>
                    """.trimIndent(),
                    "EPUB/text/title.xhtml" to "<html><body><h1>Title Page</h1><p>Unnumbered front matter paragraph.</p></body></html>",
                    "EPUB/text/preface.xhtml" to buildString {
                        append("<html><body>")
                        append("<span id=\"p-iv\" epub:type=\"pagebreak\" title=\"iv\"/><h2>Preface Heading</h2>")
                        append("<p>Roman preface paragraph one with enough prose to create realistic vertical layout.</p>")
                        append("<p>Roman preface paragraph two with enough prose to create realistic vertical layout.</p>")
                        append("<p id=\"p-dup-front\">Front matter duplicate page one block.</p>")
                        repeat(45) { i -> append("<p>Preface filler paragraph #$i to make the chapter comfortably scrollable on every screen size.</p>") }
                        append("</body></html>")
                    },
                    "EPUB/text/ch1.xhtml" to buildString {
                        append("<html><body>")
                        append("<p>Epigraph before main content.</p>")
                        append("<h1 id=\"body-start\"><span id=\"p-1\" epub:type=\"pagebreak\" title=\"1\"/>Chapter One Main Start</h1>")
                        append("<p>First narrative paragraph on printed page one.</p>")
                        append("<p>Second narrative paragraph on printed page one.</p>")
                        append("<p>Third narrative paragraph on printed page one.</p>")
                        append("<p id=\"p-2\"><span epub:type=\"pagebreak\" title=\"2\"/>Exact block for printed page two.</p>")
                        repeat(45) { i -> append("<p>Chapter one trailing filler paragraph #$i ensuring exact scroll positioning at block five.</p>") }
                        append("</body></html>")
                    },
                    "EPUB/text/notes.xhtml" to buildString {
                        append("<html><body>")
                        append("<h2 id=\"notes-top\">Endnotes Heading</h2>")
                        append("<p id=\"p-99\">Non-linear printed page ninety-nine block.</p>")
                        repeat(45) { i -> append("<p>Endnotes filler paragraph #$i ensuring non-linear chapter scrolls to block one.</p>") }
                        append("</body></html>")
                    },
                ),
            )

            importedBook = db.importFromUri(android.net.Uri.fromFile(tempEpub), tempEpub.name)
            val book = checkNotNull(importedBook)

            // Add a legacy bookmark JSON without "occ" pointing to spine 1, block 3 ("Front matter duplicate page one block.")
            val legacyLocator = """{"v":1,"pub":"${book.id}","si":1,"href":"EPUB/text/preface.xhtml","bi":3,"unit":"utf16_code_unit","s":0,"e":12,"q":"Front matter"}"""
            db.addBookmark(book.id, 1, 3, "Front matter duplicate page one block.", legacyLocator)

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)

            // 1. Wait for Title Page (spine 0) and verify unnumbered front matter uses Approximate description
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val text = visibleFirstBlockText(reader)
                    val footer = reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    val a11y = footer?.contentDescription?.toString().orEmpty()
                    ok = text.contains("Title Page") && a11y.contains("Approximate page") && !a11y.contains("Printed page")
                }
                ok
            }

            // 2. Open stock TOC sheet -> verify Pages & Landmarks tabs + "Start of main content" row
            openStockTocSheet(instrumentation, reader)
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val pagesTab = reader.window.decorView.findViewWithTag<View>("toc_tab_pages")
                    val lmTab = reader.window.decorView.findViewWithTag<View>("toc_tab_landmarks")
                    val startRow = reader.window.decorView.findViewWithTag<View>("toc_start_main_content")
                    ok = pagesTab?.visibility == View.VISIBLE &&
                        lmTab?.visibility == View.VISIBLE &&
                        startRow != null
                }
                ok
            }

            // 3. Tap "Start of main content" -> verify jump to Spine 2, block 1 (body-start) + printed page 1 (2/2)
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ?: error("toc_list_view not found")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) {
                    val footer = reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    val chip = reader.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    s = "pos=${visibleFirstPosition(reader)} text='${visibleFirstBlockText(reader).take(60)}' footer='${footer?.text}' a11y='${footer?.contentDescription}' chipVis=${chip?.visibility}"
                }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val pos = visibleFirstPosition(reader)
                    val text = visibleFirstBlockText(reader)
                    val footer = reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    val footerText = footer?.text?.toString().orEmpty()
                    val footerA11y = footer?.contentDescription?.toString().orEmpty()
                    val chip = reader.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    ok = pos == 1 &&
                        text.contains("Chapter One Main Start") &&
                        footerText.contains("p. 1 (2/2)") &&
                        footerA11y.contains("Printed page 1, match 2 of 2") &&
                        footerA11y.contains("Approximate page") &&
                        chip?.visibility == View.VISIBLE
                }
                ok
            }

            // 4. Tap Return chip -> verify clean return back to Spine 0, block 0 (Title Page)
            onMain(instrumentation) {
                val chip = reader.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    ?: error("reader_return_nav_chip not found")
                chip.performClick()
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(reader) == 0 && visibleFirstBlockText(reader).contains("Title Page")
                }
                ok
            }

            // 5. Open TOC -> Pages tab -> jump to lowercase Roman numeral "iv"
            openStockTocSheet(instrumentation, reader)
            onMain(instrumentation) {
                reader.window.decorView.findViewWithTag<View>("toc_tab_pages").performClick()
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val banner = reader.window.decorView.findViewWithTag<TextView>("toc_section_banner")
                    ok = banner?.visibility == View.VISIBLE && banner.text.toString().contains("Publisher print pages")
                }
                ok
            }
            onMain(instrumentation) {
                val input = reader.window.decorView.findViewWithTag<EditText>("toc_search_input")
                input.setText("iv")
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) == 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val footer = reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    ok = visibleFirstBlockText(reader).contains("Preface Heading") &&
                        footer?.text?.toString().orEmpty().contains("p. iv") &&
                        footer?.contentDescription?.toString().orEmpty().contains("Printed page iv")
                }
                ok
            }

            // 6. Open TOC -> Pages tab -> jump to non-linear spine fragment "99"
            openStockTocSheet(instrumentation, reader)
            onMain(instrumentation) {
                reader.window.decorView.findViewWithTag<View>("toc_tab_pages").performClick()
                reader.window.decorView.findViewWithTag<EditText>("toc_search_input").setText("99")
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) == 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(reader) == 1 &&
                        visibleFirstBlockText(reader).contains("Non-linear printed page ninety-nine block")
                }
                ok
            }

            // 7. Missing target ("404") must fail gracefully without moving from spine 3 block 1
            openStockTocSheet(instrumentation, reader)
            onMain(instrumentation) {
                reader.window.decorView.findViewWithTag<View>("toc_tab_pages").performClick()
                reader.window.decorView.findViewWithTag<EditText>("toc_search_input").setText("404")
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) == 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            SystemClock.sleep(250L)
            onMain(instrumentation) {
                check(visibleFirstPosition(reader) == 1) { "Missing target mutated visible block position" }
                check(visibleFirstBlockText(reader).contains("Non-linear printed page ninety-nine block")) {
                    "Missing target mutated visible chapter"
                }
            }

            // 8. Legacy bookmark without `occ` navigates cleanly to spine 1 block 3
            openStockTocSheet(instrumentation, reader)
            onMain(instrumentation) {
                reader.window.decorView.findViewWithTag<View>("toc_tab_bookmarks").performClick()
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) >= 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(reader) == 3 &&
                        visibleFirstBlockText(reader).contains("Front matter duplicate page one block")
                }
                ok
            }

            // 9. Jump to printed page "2" (ch1.xhtml#p-2, block 5), change font size, then cold-reopen ReaderActivity
            openStockTocSheet(instrumentation, reader)
            onMain(instrumentation) {
                reader.window.decorView.findViewWithTag<View>("toc_tab_pages").performClick()
                reader.window.decorView.findViewWithTag<EditText>("toc_search_input").setText("2")
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) == 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val footer = reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    ok = visibleFirstPosition(reader) == 5 &&
                        visibleFirstBlockText(reader).contains("Exact block for printed page two") &&
                        footer?.text?.toString().orEmpty().contains("p. 2")
                }
                ok
            }

            // Font-size change while on printed page 2
            onMain(instrumentation) { prefs.fontSizeSp = 26f }
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                val footer = reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                check(visibleFirstPosition(reader) == 5) {
                    "Font-size change drifted block position from 5 to ${visibleFirstPosition(reader)}"
                }
                check(footer?.text?.toString().orEmpty().contains("p. 2")) {
                    "Font-size change lost printed page 2 indicator: ${footer?.text}"
                }
            }

            // Cold reopen ReaderActivity
            onMain(instrumentation) { reader.finish() }
            SystemClock.sleep(400L)
            activity = null
            reopened = instrumentation.startActivitySync(intent) as ReaderActivity
            val coldReader = checkNotNull(reopened)
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) {
                    val footer = coldReader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    s = "cold pos=${visibleFirstPosition(coldReader)} text='${visibleFirstBlockText(coldReader).take(60)}' footer='${footer?.text}' a11y='${footer?.contentDescription}'"
                }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val footer = coldReader.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    ok = visibleFirstPosition(coldReader) == 5 &&
                        visibleFirstBlockText(coldReader).contains("Exact block for printed page two") &&
                        footer?.text?.toString().orEmpty().contains("p. 2")
                }
                ok
            }
        } finally {
            onMain(instrumentation) {
                activity?.finish()
                reopened?.finish()
            }
            prefs.appLanguage = originalLang
            prefs.fontSizeSp = originalFontSize
            prefs.footerTapHidden = originalFooterHidden
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            tempEpub.delete()
        }
    }

    fun epub2NcxPageTargetsAndNoMetadataBook(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val epub2File = File(target.cacheDir, "w07-epub2-ncx-fixture.epub")
        val noMetaFile = File(target.cacheDir, "w07-no-meta-fixture.epub")
        var epub2Book: BookRecord? = null
        var noMetaBook: BookRecord? = null
        var activity: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN

            // Part A: EPUB 2 NCX pageList
            writeSyntheticEpub(
                epub2File,
                mapOf(
                    "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                    "OEBPS/content.opf" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>W07 EPUB2 NCX Fixture</dc:title>
                            <dc:creator>Holos QA</dc:creator>
                            <dc:language>en</dc:language>
                          </metadata>
                          <manifest>
                            <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                            <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine toc="ncx">
                            <itemref idref="c1"/>
                            <itemref idref="c2"/>
                          </spine>
                        </package>
                    """.trimIndent(),
                    "OEBPS/toc.ncx" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                          <navMap>
                            <navPoint id="n1" playOrder="1"><navLabel><text>Part One</text></navLabel><content src="ch1.xhtml"/></navPoint>
                            <navPoint id="n2" playOrder="2"><navLabel><text>Part Two</text></navLabel><content src="ch2.xhtml"/></navPoint>
                          </navMap>
                          <pageList>
                            <pageTarget id="pt1" type="front" value="i"><navLabel><text>i</text></navLabel><content src="ch1.xhtml#pg-i"/></pageTarget>
                            <pageTarget id="pt2" type="normal" value="12"><navLabel><text>12</text></navLabel><content src="ch2.xhtml#pg-12"/></pageTarget>
                          </pageList>
                        </ncx>
                    """.trimIndent(),
                    "OEBPS/ch1.xhtml" to "<html><body><h1 id=\"pg-i\">EPUB2 Intro</h1><p>Opening paragraph.</p></body></html>",
                    "OEBPS/ch2.xhtml" to buildString {
                        append("<html><body><h1>Part Two</h1><p>Lead-in paragraph.</p><p id=\"pg-12\">EPUB2 printed page twelve target.</p>")
                        repeat(45) { i -> append("<p>EPUB2 chapter two filler paragraph #$i ensuring exact scroll positioning at block two.</p>") }
                        append("</body></html>")
                    },
                ),
            )
            epub2Book = db.importFromUri(android.net.Uri.fromFile(epub2File), epub2File.name)
            val b2 = checkNotNull(epub2Book)
            val intent2 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, b2.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent2) as ReaderActivity
            val reader2 = checkNotNull(activity)

            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader2).contains("EPUB2 Intro")
                }
                ok
            }
            openStockTocSheet(instrumentation, reader2)
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val pagesTab = reader2.window.decorView.findViewWithTag<View>("toc_tab_pages")
                    val lmTab = reader2.window.decorView.findViewWithTag<View>("toc_tab_landmarks")
                    ok = pagesTab?.visibility == View.VISIBLE && lmTab?.visibility == View.GONE
                }
                ok
            }
            onMain(instrumentation) {
                reader2.window.decorView.findViewWithTag<View>("toc_tab_pages").performClick()
                reader2.window.decorView.findViewWithTag<EditText>("toc_search_input").setText("12")
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader2.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) == 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader2.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) {
                    val footer = reader2.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    s = "pos=${visibleFirstPosition(reader2)} text='${visibleFirstBlockText(reader2).take(60)}' footer='${footer?.text}' a11y='${footer?.contentDescription}'"
                }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val footer = reader2.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    ok = visibleFirstPosition(reader2) == 2 &&
                        visibleFirstBlockText(reader2).contains("EPUB2 printed page twelve target") &&
                        footer?.text?.toString().orEmpty().contains("p. 12")
                }
                ok
            }
            onMain(instrumentation) { reader2.finish() }
            SystemClock.sleep(300L)
            activity = null

            // Part B: Book without page-list or landmarks metadata
            writeSyntheticEpub(
                noMetaFile,
                mapOf(
                    "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                    "OEBPS/package.opf" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>W07 Plain Book</dc:title>
                            <dc:creator>Holos QA</dc:creator>
                            <dc:language>en</dc:language>
                          </metadata>
                          <manifest>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine><itemref idref="c1"/></spine>
                        </package>
                    """.trimIndent(),
                    "OEBPS/ch1.xhtml" to "<html><body><h1>Plain Chapter</h1><p>No print pages or landmarks here.</p></body></html>",
                ),
            )
            noMetaBook = db.importFromUri(android.net.Uri.fromFile(noMetaFile), noMetaFile.name)
            val bPlain = checkNotNull(noMetaBook)
            val intentPlain = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, bPlain.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intentPlain) as ReaderActivity
            val readerPlain = checkNotNull(activity)

            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val footer = readerPlain.window.decorView.findViewWithTag<TextView>("reader_footer_counter")
                    val a11y = footer?.contentDescription?.toString().orEmpty()
                    ok = visibleFirstBlockText(readerPlain).contains("Plain Chapter") &&
                        a11y.contains("Approximate page") &&
                        !a11y.contains("Printed page")
                }
                ok
            }
            openStockTocSheet(instrumentation, readerPlain)
            SystemClock.sleep(250L)
            onMain(instrumentation) {
                val pagesTab = readerPlain.window.decorView.findViewWithTag<View>("toc_tab_pages")
                val lmTab = readerPlain.window.decorView.findViewWithTag<View>("toc_tab_landmarks")
                val startRow = readerPlain.window.decorView.findViewWithTag<View>("toc_start_main_content")
                check(pagesTab?.visibility == View.GONE) { "Pages tab must be GONE when book has no page metadata" }
                check(lmTab?.visibility == View.GONE) { "Landmarks tab must be GONE when book has no landmarks" }
                check(startRow == null) { "Start of main content row must not appear without landmarks" }
            }
        } finally {
            onMain(instrumentation) { activity?.finish() }
            prefs.appLanguage = originalLang
            epub2Book?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            noMetaBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            epub2File.delete()
            noMetaFile.delete()
        }
    }
}
