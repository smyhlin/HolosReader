package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.BookSearchIndex
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.TxtImporter
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * End-to-end AVD instrumentation test for structured TXT import (#202):
 * real `.txt` import -> preserved `META-INF/holos-source.txt` -> open in [ReaderActivity] ->
 * TOC navigation -> in-book search -> cold reopen (both in-process and cross-process after `am force-stop`).
 */
object TxtImportInstrumentedTests {

    private const val STAGED_BOOK_ID_FILE = "a13_txt_e2e_book_id.txt"
    private const val UNIQUE_SEARCH_MARKER = "карпатський водоспад"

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

    private fun waitUntil(timeoutMs: Long = 10_000L, diag: (() -> String)? = null, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        val extra = diag?.let { " | state=${runCatching(it).getOrElse { e -> e.message }}" }.orEmpty()
        error("Timed out after ${timeoutMs}ms waiting for TXT Reader UI condition$extra")
    }

    private fun visibleBlocksText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
            ?: return ""
        val sb = StringBuilder()
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            descendants(child).filterIsInstance<TextView>().forEach { tv ->
                sb.append(tv.text).append('\n')
            }
        }
        return sb.toString()
    }

    private fun openTocSheet(instrumentation: Instrumentation, activity: ReaderActivity) {
        onMain(instrumentation) {
            val tocBtn = descendants(activity.window.decorView).firstOrNull { v ->
                val cd = v.contentDescription?.toString().orEmpty()
                cd.contains("Contents and bookmarks", ignoreCase = true) ||
                    cd.contains("Зміст і закладки", ignoreCase = true)
            } ?: error("TOC button not found in ReaderActivity")
            tocBtn.performClick()
        }
        waitUntil {
            var visible = false
            onMain(instrumentation) {
                val tabShown = activity.window.decorView.findViewWithTag<View>("toc_tab_contents")?.isShown == true
                val list = activity.window.decorView.findViewWithTag<ListView>("toc_list_view")
                visible = tabShown && list != null && list.childCount >= 3
            }
            visible
        }
    }

    private fun clickTocRowContaining(instrumentation: Instrumentation, activity: ReaderActivity, needle: String) {
        onMain(instrumentation) {
            val tocList = activity.window.decorView.findViewWithTag<ListView>("toc_list_view")
                ?: error("toc_list_view not found")
            val firstPos = tocList.firstVisiblePosition
            for (i in 0 until tocList.childCount) {
                val child = tocList.getChildAt(i) ?: continue
                val rowText = descendants(child).filterIsInstance<TextView>().joinToString(" ") { it.text.toString() }
                if (rowText.contains(needle, ignoreCase = true)) {
                    val adapterPos = firstPos + i
                    tocList.performItemClick(child, adapterPos, tocList.adapter.getItemId(adapterPos))
                    return@onMain
                }
            }
            error("TOC row containing '$needle' not found among ${tocList.childCount} visible rows")
        }
    }

    private fun sampleStructuredTxt(): String = buildString {
        appendLine("Розділ 1. Початок подорожі")
        appendLine()
        appendLine("Реве та стогне Дніпр широкий, сердитий вітер завива.")
        appendLine()
        repeat(15) { i ->
            appendLine("Перший розділ, абзац №${i + 1}: дорога веде через ліси та поля.")
            appendLine()
        }
        appendLine("Розділ 2. Карпатська стежка")
        appendLine()
        appendLine("Другий розділ відкриває гірський перевал та чисте повітря.")
        appendLine()
        repeat(15) { i ->
            appendLine("Другий розділ, абзац №${i + 1}: мандрівники піднімаються вище до полонини.")
            appendLine()
        }
        appendLine("Розділ 3. Зоряна ніч")
        appendLine()
        appendLine("Наприкінці шляху мандрівники побачили $UNIQUE_SEARCH_MARKER під зоряним небом.")
        appendLine()
        repeat(15) { i ->
            appendLine("Третій розділ, абзац №${i + 1}: тиша ночі зберегла всі враження подорожі.")
            appendLine()
        }
    }

    /**
     * Self-contained instrumentation case runnable via `testFilter=txtImportEndToEnd`.
     * When [leaveForColdReopen] is true, leaves the imported book and saved chapter-3 position
     * on disk so an external `am force-stop` followed by [verifyColdReopenAfterForceStop] can
     * prove true cross-process cold reopen.
     */
    fun txtImportOpenTocSearchAndReopen(
        instrumentation: Instrumentation,
        leaveForColdReopen: Boolean = false,
    ) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val tempTxt = File(target.cacheDir, "a13_karpaty_fixture.txt")
        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null
        var reopened: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            val rawBytes = sampleStructuredTxt().toByteArray(Charsets.UTF_8)
            tempTxt.writeBytes(rawBytes)

            // 1. Real .txt import through BookDatabase -> BookImportRegistry -> TxtImporter
            importedBook = db.importFromUri(Uri.fromFile(tempTxt), tempTxt.name)
            val book = checkNotNull(importedBook)
            check(book.title == "a13_karpaty_fixture") { "Unexpected TXT book title: ${book.title}" }

            // Verify preserved META-INF/holos-source.txt inside packaged EPUB
            val epubFile = db.getBookFile(book)
            ZipFile(epubFile).use { zip ->
                val preserved = EpubStreamingParser.extractEntryBytes(zip, TxtImporter.SOURCE_ENTRY_PATH)
                check(preserved != null && preserved.contentEquals(rawBytes)) {
                    "Expected exact preserved META-INF/holos-source.txt bytes in packaged EPUB"
                }
            }

            // 2. Open in ReaderActivity and verify Chapter 1 renders
            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)

            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader).take(120) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 1") && txt.contains("Дніпр широкий")
                }
                ok
            }

            // 3. TOC navigation -> tap Chapter 2 ("Розділ 2. Карпатська стежка")
            openTocSheet(instrumentation, reader)
            clickTocRowContaining(instrumentation, reader, "Розділ 2")
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader).take(120) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 2") && txt.contains("гірський перевал")
                }
                ok
            }

            // 4. In-book search via BookSearchIndex -> locate Chapter 3 marker
            val parsed = EpubStreamingParser.parsePackage(epubFile)
            val titles = parsed.spine.indices.associateWith { idx -> "Ch ${idx + 1}" }
            ZipFile(epubFile).use { zip ->
                BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase,
                    bookId = book.id,
                    contentSha256 = book.contentSha256,
                    parserVersion = book.parserVersion,
                    totalChapters = parsed.spine.size,
                    cancelled = AtomicBoolean(false),
                    loadChapterBlocks = { idx -> EpubStreamingParser.parseChapterWithAnchors(zip, parsed.spine[idx]).blocks },
                )
            }
            val hits = BookSearchIndex.search(
                db = db.readableDatabase,
                book = book,
                spine = parsed.spine,
                chapterTitles = titles,
                query = UNIQUE_SEARCH_MARKER,
                ignoreCombiningAcute = true,
            )
            check(hits.isNotEmpty() && hits.first().spineIndex == 2) {
                "Expected search hit for '$UNIQUE_SEARCH_MARKER' in chapter index 2, got $hits"
            }

            // Navigate to Chapter 3 via TOC to persist Chapter 3 position in DB
            openTocSheet(instrumentation, reader)
            clickTocRowContaining(instrumentation, reader, "Розділ 3")
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader).take(120) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 3") && txt.contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }

            // Allow ReaderActivity to flush saved position on pause/finish
            onMain(instrumentation) { reader.finish() }
            SystemClock.sleep(400L)
            activity = null

            val savedAfterFinish = db.getBook(book.id)
            check(savedAfterFinish != null && savedAfterFinish.lastChapterIndex == 2) {
                "Expected persisted lastChapterIndex=2 after finishing ReaderActivity, got ${savedAfterFinish?.lastChapterIndex}"
            }

            if (leaveForColdReopen) {
                File(target.filesDir, STAGED_BOOK_ID_FILE).writeText(book.id, Charsets.UTF_8)
                return
            }

            // 5. In-process reopen verification
            reopened = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader2 = checkNotNull(reopened)
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader2).take(120) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader2)
                    ok = txt.contains("Розділ 3") && txt.contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }
        } finally {
            activity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            reopened?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            if (!leaveForColdReopen) {
                importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
                prefs.appLanguage = originalLang
            }
            tempTxt.delete()
        }
    }

    /**
     * Phase 2 after `am force-stop com.holos.reader.diagnostic`: verifies that the previously
     * imported `.txt` book opens cold directly at Chapter 3 with full text intact, then cleans up.
     */
    fun verifyColdReopenAfterForceStop(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val markerFile = File(target.filesDir, STAGED_BOOK_ID_FILE)
        check(markerFile.exists()) { "Missing staged TXT book id file for cold reopen verification" }
        val bookId = markerFile.readText(Charsets.UTF_8).trim()
        var activity: ReaderActivity? = null
        try {
            val book = db.getBook(bookId) ?: error("Staged TXT book $bookId missing after force-stop")
            check(book.lastChapterIndex == 2) {
                "Expected lastChapterIndex=2 after force-stop, got ${book.lastChapterIndex}"
            }
            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader).take(120) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 3") && txt.contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }
        } finally {
            activity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            runCatching { db.deleteBooks(listOf(bookId)) }
            markerFile.delete()
        }
    }
}
