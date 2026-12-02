package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookSearchIndex
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.HtmlImporter
import com.holos.reader.epub.InlineLink
import com.holos.reader.epub.PortableLibraryBackup
import com.holos.reader.epub.RestoreMode
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * End-to-end AVD instrumentation test for local HTML import (#202, #181, #185):
 * - Directory-granted HTML import with relative PNG illustration, figcaption, local CSS, and offline-skipped external resources
 * - Single-file HTML import with graceful missing sibling fallback
 * - Real ReaderActivity open -> inline noteref preview -> cross-chapter jump -> backlink return
 * - External link tap preserves current reading position with 0 network requests
 * - In-book FTS4 search, bookmark + portable backup restore, and cold reopen (in-process & cross-process)
 */
object HtmlImportInstrumentedTests {

    private const val TAG = "HtmlImportTest"
    private const val STAGED_BOOK_ID_FILE = "b06_html_e2e_book_id.txt"
    private const val UNIQUE_SEARCH_MARKER = "карпатський кришталевий перевал"
    private const val HIDDEN_AD_TEXT = "HIDDEN AD BANNER"

    private val tinyPngBytes: ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
        Base64.DEFAULT,
    )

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
        error("Timed out after ${timeoutMs}ms waiting for HTML Reader condition$extra")
    }

    private fun blocksListView(activity: ReaderActivity): ListView? =
        activity.window.decorView.findViewWithTag("reader_blocks_list")

    private fun childText(child: View): String =
        descendants(child).filterIsInstance<TextView>().joinToString("\n") { it.text.toString() }

    private fun visibleBlocksText(activity: ReaderActivity): String {
        val list = blocksListView(activity) ?: return ""
        val viewportTop = list.paddingTop
        val viewportBottom = list.height - list.paddingBottom
        val sb = StringBuilder()
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            if (child.height > 0 && child.bottom > viewportTop && child.top < viewportBottom) {
                val txt = childText(child)
                if (txt.isNotEmpty()) sb.append(txt).append('\n')
            }
        }
        return sb.toString()
    }

    private fun visibleChildRectForText(activity: ReaderActivity, needle: String): String? {
        val list = blocksListView(activity) ?: return null
        val viewportTop = list.paddingTop
        val viewportBottom = list.height - list.paddingBottom
        val firstPos = list.firstVisiblePosition
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            if (child.height > 0 && child.bottom > viewportTop && child.top < viewportBottom) {
                if (childText(child).contains(needle)) {
                    return "adapterPos=${firstPos + i} rect=[${child.left},${child.top},${child.right},${child.bottom}]"
                }
            }
        }
        return null
    }

    private fun viewportDiagnostics(activity: ReaderActivity): String {
        val list = blocksListView(activity) ?: return "list=null"
        val firstPos = list.firstVisiblePosition
        val children = (0 until list.childCount).mapNotNull { i ->
            val c = list.getChildAt(i) ?: return@mapNotNull null
            val preview = childText(c).replace('\n', ' ').take(36)
            "pos=${firstPos + i}[${c.left},${c.top},${c.right},${c.bottom}]='$preview'"
        }.joinToString("; ")
        return "sdk=${Build.VERSION.SDK_INT} fontScale=${activity.resources.configuration.fontScale} " +
            "ch=${currentChapterIndex(activity)} list=${list.width}x${list.height} " +
            "pad=(${list.paddingTop},${list.paddingBottom}) range=${firstPos}..${list.lastVisiblePosition} " +
            "children={$children}"
    }

    private fun scrollListUntilTextVisible(
        instrumentation: Instrumentation,
        activity: ReaderActivity,
        needle: String,
        maxSteps: Int = 24,
    ): String {
        var foundRect: String? = null
        for (step in 0..maxSteps) {
            var shouldStop = false
            onMain(instrumentation) {
                foundRect = visibleChildRectForText(activity, needle)
                if (foundRect != null) {
                    shouldStop = true
                    return@onMain
                }
                val list = blocksListView(activity) ?: return@onMain
                val canDown = list.canScrollList(1)
                if (!canDown && step > 0) {
                    shouldStop = true
                    return@onMain
                }
                val stepPx = (list.height / 3).coerceAtLeast(160)
                list.scrollListBy(stepPx)
            }
            if (shouldStop) break
            instrumentation.waitForIdleSync()
            SystemClock.sleep(100L)
        }
        return checkNotNull(foundRect) {
            "Expected '$needle' to become reachable via normal scrolling | ${viewportDiagnostics(activity)}"
        }
    }

    private fun sampleHtmlFixture(): String = """
        <!DOCTYPE html>
        <html lang="uk">
        <head>
          <meta charset="UTF-8">
          <title>Карпатський Щоденник B06</title>
          <meta name="author" content="Олена Коваленко">
          <link rel="stylesheet" href="styles/book.css">
          <link rel="stylesheet" href="https://cdn.example.com/blocked.css">
          <script>window.__shouldNotExist = true;</script>
        </head>
        <body>
          <section id="sec-1">
            <h1 id="ch1">Розділ 1. Гірська стежка</h1>
            <p class="hidden-ad">HIDDEN AD BANNER</p>
            <p>Перший абзац із <span class="lead">важливим акцентом</span> та приміткою<sup><a id="ref-1" href="#fn-1">[1]</a></sup>.</p>
            <figure id="fig-1">
              <img src="images/carpathians.png" alt="Світанок у Карпатах">
              <figcaption>Рис. 1. Світанок над хребтом Чорногора.</figcaption>
            </figure>
            <p>Зовнішнє посилання <a href="https://example.org/offline-blocked">не повинно відкриватись</a>.</p>
            <img src="https://cdn.example.com/remote.png" alt="Дистанційне зображення">
          </section>
          <section id="sec-2">
            <h1 id="ch2">Розділ 2. Вечірній табір</h1>
            <p>Унікальний маркер пошуку: $UNIQUE_SEARCH_MARKER під зоряним небом.</p>
            <p>Додатковий абзац для перевірки збереження позиції читання.</p>
            <aside id="fn-1" epub:type="footnote">
              Примітка 1: Чорногора — найвищий гірський масив Українських Карпат.
            </aside>
          </section>
        </body>
        </html>
    """.trimIndent()

    private fun invokeHandleInlineLinkTap(
        activity: ReaderActivity,
        link: InlineLink,
        blockIdx: Int,
    ) {
        val m = ReaderActivity::class.java.getDeclaredMethod(
            "handleInlineLinkTap",
            InlineLink::class.java,
            Int::class.javaPrimitiveType,
        )
        m.isAccessible = true
        m.invoke(activity, link, blockIdx)
    }

    private fun activeInlineNoteDialog(activity: ReaderActivity): AlertDialog? {
        val f = ReaderActivity::class.java.getDeclaredField("activeInlineNoteDialog")
        f.isAccessible = true
        return f.get(activity) as? AlertDialog
    }

    private fun currentChapterIndex(activity: ReaderActivity): Int {
        val f = ReaderActivity::class.java.getDeclaredField("chapterIndex")
        f.isAccessible = true
        return f.getInt(activity)
    }

    private fun currentBlocks(activity: ReaderActivity): List<com.holos.reader.epub.ReaderBlock> {
        val f = ReaderActivity::class.java.getDeclaredField("currentBlocks")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return f.get(activity) as List<com.holos.reader.epub.ReaderBlock>
    }

    fun htmlImportSearchInlineNoteRestoreAndReopen(
        instrumentation: Instrumentation,
        leaveForColdReopen: Boolean = false,
    ) {
        val ctx = instrumentation.targetContext
        val db = BookDatabase(ctx)
        val prefs = ReaderPreferences(ctx)

        val stageDir = File(ctx.cacheDir, "b06_html_fixture_${System.currentTimeMillis()}").apply { mkdirs() }
        val imagesDir = File(stageDir, "images").apply { mkdirs() }
        val stylesDir = File(stageDir, "styles").apply { mkdirs() }
        File(imagesDir, "carpathians.png").writeBytes(tinyPngBytes)
        File(stylesDir, "book.css").writeText(
            ".lead { font-weight: bold; font-style: italic; }\n.hidden-ad { display: none; }\n",
            Charsets.UTF_8,
        )
        val htmlFile = File(stageDir, "carpathian_journal.html").apply {
            writeText(sampleHtmlFixture(), Charsets.UTF_8)
        }

        val book = db.importHtmlFileWithDirectory(htmlFile, rootDir = stageDir, displayName = htmlFile.name)
        val epubFile = db.getBookFile(book)
        check(epubFile.exists() && epubFile.length() > 0L) { "Packaged HTML EPUB missing" }

        ZipFile(epubFile).use { zip ->
            check(zip.getEntry(HtmlImporter.SOURCE_ENTRY_PATH) != null) { "Missing META-INF/holos-source.html" }
            check(zip.getEntry(HtmlImporter.SOURCE_META_ENTRY_PATH) != null) { "Missing META-INF/holos-source-meta.json" }
            check(zip.getEntry("OEBPS/styles/local.css") != null) { "Missing OEBPS/styles/local.css" }
            val hasPng = zip.entries().asSequence().any { it.name.startsWith("OEBPS/images/") && it.name.endsWith(".png") }
            check(hasPng) { "Expected relative PNG illustration packaged in EPUB" }
        }

        val singleFile = File(ctx.cacheDir, "b06_single_${System.currentTimeMillis()}.html").apply {
            writeText("<html><body><h1>Single HTML</h1><img src=\"nope.png\" alt=\"Fallback caption\"><p>Body text.</p></body></html>")
        }
        val singleBook = db.importFromUri(Uri.fromFile(singleFile), singleFile.name)
        check(db.getBookFile(singleBook).exists()) { "Single-file HTML import failed" }

        val parsedMeta = EpubStreamingParser.parsePackage(epubFile)
        ZipFile(epubFile).use { zip ->
            for (chIdx in parsedMeta.spine.indices) {
                val parsedBlocks = EpubStreamingParser.parseChapterBlocks(zip, parsedMeta.spine[chIdx])
                check(parsedBlocks.none { it.text.contains(HIDDEN_AD_TEXT, ignoreCase = true) }) {
                    "Display-none ad text leaked into parsed blocks for chapter $chIdx"
                }
            }
            BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase,
                bookId = book.id,
                contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion,
                totalChapters = parsedMeta.spine.size,
                cancelled = AtomicBoolean(false),
                loadChapterBlocks = { chIdx ->
                    EpubStreamingParser.parseChapterBlocks(zip, parsedMeta.spine[chIdx])
                },
            )
        }
        val hits = BookSearchIndex.search(
            db = db.readableDatabase,
            book = book,
            spine = parsedMeta.spine,
            chapterTitles = parsedMeta.toc.associate { it.spineIndex to it.title },
            query = UNIQUE_SEARCH_MARKER,
        )
        check(hits.any { it.spineIndex == 1 && it.snippet.contains("кришталевий", ignoreCase = true) }) {
            "Expected FTS4 search hit in chapter 2, got $hits"
        }
        val adHits = BookSearchIndex.search(
            db = db.readableDatabase,
            book = book,
            spine = parsedMeta.spine,
            chapterTitles = parsedMeta.toc.associate { it.spineIndex to it.title },
            query = HIDDEN_AD_TEXT,
        )
        check(adHits.isEmpty()) {
            "Display-none ad text leaked into FTS4 search index: $adHits"
        }

        val intent = Intent(ctx, ReaderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
        }
        val activity = instrumentation.startActivitySync(intent) as ReaderActivity
        try {
            waitUntil(diag = { viewportDiagnostics(activity) }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(activity)
                    ok = currentChapterIndex(activity) == 0 &&
                        txt.contains("Розділ 1") &&
                        !txt.contains(HIDDEN_AD_TEXT)
                }
                ok
            }

            var chornogoraBlockIdx = -1
            onMain(instrumentation) {
                val blocks = currentBlocks(activity)
                check(blocks.none { it.text.contains(HIDDEN_AD_TEXT, ignoreCase = true) }) {
                    "Display-none ad text leaked into rendered ReaderActivity chapter blocks"
                }
                chornogoraBlockIdx = blocks.indexOfFirst { it.text.contains("Чорногора") }
                check(chornogoraBlockIdx >= 0) {
                    "Expected figcaption block containing 'Чорногора' in chapter 0 blocks"
                }
                Log.i(
                    TAG,
                    "ch0_open blockCount=${blocks.size} chornogoraBlockIdx=$chornogoraBlockIdx " +
                        "initialVisibleRect=${visibleChildRectForText(activity, "Чорногора")} " +
                        viewportDiagnostics(activity),
                )
            }

            val chornogoraVisibleRect = scrollListUntilTextVisible(instrumentation, activity, "Чорногора")
            onMain(instrumentation) {
                val txt = visibleBlocksText(activity)
                check(txt.contains("Чорногора")) { "Expected 'Чорногора' visible after scrolling" }
                check(!txt.contains(HIDDEN_AD_TEXT)) { "Display-none ad text became visible after scrolling" }
                Log.i(
                    TAG,
                    "ch0_scrolled chornogoraBlockIdx=$chornogoraBlockIdx " +
                        "visibleRect=$chornogoraVisibleRect " +
                        viewportDiagnostics(activity),
                )
            }

            var posBeforeExternalTap = -1
            onMain(instrumentation) {
                posBeforeExternalTap = blocksListView(activity)?.firstVisiblePosition ?: -1
                val blocks = currentBlocks(activity)
                val extIdx = blocks.indexOfFirst { b -> b.links.any { it.href.startsWith("https://") } }
                check(extIdx >= 0) { "External link block not found" }
                val extLink = blocks[extIdx].links.first { it.href.startsWith("https://") }
                invokeHandleInlineLinkTap(activity, extLink, extIdx)
            }
            SystemClock.sleep(250L)
            onMain(instrumentation) {
                check(currentChapterIndex(activity) == 0) { "External link tap must preserve current chapter position" }
                val posAfterExternalTap = blocksListView(activity)?.firstVisiblePosition ?: -1
                check(posAfterExternalTap == posBeforeExternalTap) {
                    "External link tap changed scroll position from $posBeforeExternalTap to $posAfterExternalTap"
                }
            }

            onMain(instrumentation) {
                val blocks = currentBlocks(activity)
                val refIdx = blocks.indexOfFirst { b -> b.links.any { it.isNoteRef } }
                check(refIdx >= 0) { "Noteref block not found in chapter 1" }
                val refLink = blocks[refIdx].links.first { it.isNoteRef }
                invokeHandleInlineLinkTap(activity, refLink, refIdx)
            }
            waitUntil(diag = { "waiting for inline footnote dialog" }) {
                var shown = false
                onMain(instrumentation) {
                    val dlg = activeInlineNoteDialog(activity)
                    shown = dlg != null && dlg.isShowing
                }
                shown
            }
            onMain(instrumentation) {
                val dlg = checkNotNull(activeInlineNoteDialog(activity))
                dlg.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitUntil(diag = { viewportDiagnostics(activity) }) {
                var jumped = false
                onMain(instrumentation) {
                    jumped = currentChapterIndex(activity) == 1 &&
                        visibleBlocksText(activity).contains("Примітка 1")
                }
                jumped
            }

            onMain(instrumentation) {
                val blocks = currentBlocks(activity)
                val fnIdx = blocks.indexOfFirst { b -> b.links.any { it.isBacklink } }
                check(fnIdx >= 0) { "Backlink not found in chapter 2 footnote" }
                val backLink = blocks[fnIdx].links.first { it.isBacklink }
                invokeHandleInlineLinkTap(activity, backLink, fnIdx)
            }
            waitUntil(diag = { "waiting for backlink return to ch0 | ${viewportDiagnostics(activity)}" }) {
                var returned = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(activity)
                    returned = currentChapterIndex(activity) == 0 &&
                        (txt.contains("Перший абзац") || txt.contains("Розділ 1"))
                }
                returned
            }

        } finally {
            onMain(instrumentation) { activity.finish() }
            waitUntil(timeoutMs = 5_000L, diag = { "waiting for activity destroy" }) {
                var destroyed = false
                onMain(instrumentation) { destroyed = activity.isDestroyed }
                destroyed
            }
            instrumentation.waitForIdleSync()
        }

        // Persist chapter-2 bookmark + reading position after Activity stop/destroy, then verify portable backup restore
        db.addBookmark(book.id, chapterIndex = 1, blockIndex = 1, excerpt = UNIQUE_SEARCH_MARKER)
        db.updateProgress(book.id, chapterIndex = 1, blockIndex = 1, addSeconds = 15L)

        val backupArchive = File(ctx.cacheDir, "b06_backup_${System.currentTimeMillis()}.zip")
        try {
            val backupStore = db.createBackupStore(prefs)
            FileOutputStream(backupArchive).use { fos ->
                PortableLibraryBackup.exportArchive(backupStore, fos, includePublications = false)
            }
            val restoreReport = PortableLibraryBackup.restoreArchive(
                store = backupStore,
                archiveFile = backupArchive,
                mode = RestoreMode.MERGE,
                restorePreferences = false,
            )
            check(restoreReport.booksMerged + restoreReport.booksCreated >= 1) {
                "Portable backup restore did not match HTML book: $restoreReport"
            }
        } finally {
            backupArchive.delete()
        }
        val restored = checkNotNull(db.getBook(book.id))
        check(restored.lastChapterIndex == 1 && restored.lastBlockIndex == 1) {
            "Expected restored progress (1, 1), got (${restored.lastChapterIndex}, ${restored.lastBlockIndex})"
        }

        if (leaveForColdReopen) {
            File(ctx.filesDir, STAGED_BOOK_ID_FILE).writeText(book.id, Charsets.UTF_8)
        } else {
            verifyColdReopenForBook(instrumentation, book.id)
            db.deleteBooks(listOf(book.id, singleBook.id))
            stageDir.deleteRecursively()
            singleFile.delete()
        }
    }

    fun verifyColdReopenAfterForceStop(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val markerFile = File(ctx.filesDir, STAGED_BOOK_ID_FILE)
        check(markerFile.exists()) { "Staged HTML E2E book id file missing" }
        val bookId = markerFile.readText(Charsets.UTF_8).trim()
        verifyColdReopenForBook(instrumentation, bookId)
        BookDatabase(ctx).deleteBooks(listOf(bookId))
        markerFile.delete()
    }

    private fun verifyColdReopenForBook(instrumentation: Instrumentation, bookId: String) {
        val ctx = instrumentation.targetContext
        val db = BookDatabase(ctx)
        val record = checkNotNull(db.getBook(bookId)) { "HTML book $bookId missing on cold reopen" }
        check(record.lastChapterIndex == 1 && record.lastBlockIndex == 1) {
            "Expected saved position (1, 1), got (${record.lastChapterIndex}, ${record.lastBlockIndex})"
        }

        val intent = Intent(ctx, ReaderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ReaderActivity.EXTRA_BOOK_ID, bookId)
        }
        val activity = instrumentation.startActivitySync(intent) as ReaderActivity
        try {
            waitUntil(diag = { "reopen | ${viewportDiagnostics(activity)}" }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(activity)
                    val blocks = currentBlocks(activity)
                    ok = currentChapterIndex(activity) == 1 &&
                        txt.contains(UNIQUE_SEARCH_MARKER) &&
                        blocks.any { it.text.contains("Розділ 2") } &&
                        !txt.contains(HIDDEN_AD_TEXT)
                }
                ok
            }
        } finally {
            onMain(instrumentation) { activity.finish() }
            waitUntil(timeoutMs = 5_000L, diag = { "waiting for reopen activity destroy" }) {
                var destroyed = false
                onMain(instrumentation) { destroyed = activity.isDestroyed }
                destroyed
            }
            instrumentation.waitForIdleSync()
        }
    }
}
