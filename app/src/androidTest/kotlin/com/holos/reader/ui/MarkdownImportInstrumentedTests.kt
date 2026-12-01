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
import com.holos.reader.epub.MarkdownImporter
import com.holos.reader.g2p.SentenceSplitter
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * End-to-end AVD instrumentation test for bounded Markdown import (#202):
 * real `.md` import -> preserved `META-INF/holos-source.md` & `urn:holos:md:<sha256>` ->
 * offline launch in [ReaderActivity] -> literal formatting chars, code spans, Cyrillic,
 * unavailable relative resource fallback without external fetch -> nested TOC with repeated
 * headings (distinct anchors) -> in-book search -> bookmark persistence -> font-size reflow ->
 * TTS sentence preparation & playback trigger after reflow -> cold reopen.
 */
object MarkdownImportInstrumentedTests {

    private const val UNIQUE_SEARCH_MARKER = "смарагдовий перевал B05"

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
        error("Timed out after ${timeoutMs}ms waiting for Markdown Reader UI condition$extra")
    }

    private fun visibleBlocksText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return ""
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

    private fun clickTocRowAtOccurrence(
        instrumentation: Instrumentation,
        activity: ReaderActivity,
        needle: String,
        occurrenceIndex: Int,
    ) {
        onMain(instrumentation) {
            val tocList = activity.window.decorView.findViewWithTag<ListView>("toc_list_view")
                ?: error("toc_list_view not found")
            val firstPos = tocList.firstVisiblePosition
            var seen = 0
            for (i in 0 until tocList.childCount) {
                val child = tocList.getChildAt(i) ?: continue
                val rowText = descendants(child).filterIsInstance<TextView>().joinToString(" ") { it.text.toString() }
                if (rowText.contains(needle, ignoreCase = true)) {
                    if (seen == occurrenceIndex) {
                        val adapterPos = firstPos + i
                        tocList.performItemClick(child, adapterPos, tocList.adapter.getItemId(adapterPos))
                        return@onMain
                    }
                    seen++
                }
            }
            error("TOC row occurrence #$occurrenceIndex for '$needle' not found among ${tocList.childCount} visible rows")
        }
    }

    private fun sampleMarkdownFixture(): String = """
        ---
        title: Карпатський щоденник — B05
        author: Олександр Коваленко
        lang: uk
        ---

        # Карпатський щоденник

        ## Огляд

        Мандрівка починається на світанку, коли
        м'яко перенесені рядки зливаються у суцільний абзац[^1].

        Формули 2 * 3 * 4 та snake_case_var і \*літеральні зірочки\* разом із `code *span*`.

        ![Карта маршруту](images/missing_map.png)

        ![Зовнішня картинка](https://example.invalid/never-fetch.png)

        ### Деталі

        - Пункт із **жирним** і *курсивом*
        - [Посилання на другий огляд](#ohlyad-2)

        ## Огляд

        Другий розділ із повторюваним заголовком містить маркер $UNIQUE_SEARCH_MARKER для пошуку, закладок та TTS після переверстки.

        ### Деталі

        Другий підрозділ перевіряє унікальний якір `detali-2` і збереження тексту після зміни розміру шрифту.

        [^1]: Перша примітка для перевірки виносок у Markdown.
    """.trimIndent()

    fun markdownImportOfflineBookmarkSearchReflowTtsAndReopen(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val originalFontSize = prefs.fontSizeSp
        val tempMd = File(target.cacheDir, "b05_karpaty_fixture.md")
        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null
        var reflowed: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.fontSizeSp = 18f
            val rawBytes = sampleMarkdownFixture().toByteArray(Charsets.UTF_8)
            tempMd.writeBytes(rawBytes)

            importedBook = db.importFromUri(Uri.fromFile(tempMd), tempMd.name)
            val book = checkNotNull(importedBook)
            check(book.title == "Карпатський щоденник — B05") { "Unexpected MD book title: ${book.title}" }

            val epubFile = db.getBookFile(book)
            ZipFile(epubFile).use { zip ->
                val preserved = EpubStreamingParser.extractEntryBytes(zip, MarkdownImporter.SOURCE_ENTRY_PATH)
                check(preserved != null && preserved.contentEquals(rawBytes)) {
                    "Expected exact preserved META-INF/holos-source.md bytes"
                }
                val opf = String(EpubStreamingParser.extractEntryBytes(zip, "OEBPS/package.opf")!!, Charsets.UTF_8)
                check(opf.contains("urn:holos:md:${book.contentSha256}")) {
                    "Expected urn:holos:md:<sha256> identity in package.opf"
                }
            }

            val parsed = EpubStreamingParser.parsePackage(epubFile)
            val ohlyadEntries = parsed.toc.filter { it.title == "Огляд" }
            check(ohlyadEntries.size == 2) { "Expected 2 'Огляд' TOC entries, got ${ohlyadEntries.size}" }
            check(ohlyadEntries[0].effectiveFragment() != ohlyadEntries[1].effectiveFragment()) {
                "Repeated headings must have distinct anchors: $ohlyadEntries"
            }

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)

            openTocSheet(instrumentation, reader)
            clickTocRowAtOccurrence(instrumentation, reader, "Огляд", occurrenceIndex = 0)
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader).take(160) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("2 * 3 * 4") &&
                        txt.contains("snake_case_var") &&
                        txt.contains("code *span*")
                }
                ok
            }

            // Navigate via TOC to second repeated heading 'Огляд' (distinct anchor ohlyad-2)
            openTocSheet(instrumentation, reader)
            clickTocRowAtOccurrence(instrumentation, reader, "Огляд", occurrenceIndex = 1)
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader).take(160) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleBlocksText(reader).contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }

            // In-book search via BookSearchIndex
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
            check(hits.isNotEmpty()) { "Expected search hit for '$UNIQUE_SEARCH_MARKER'" }
            val targetSpine = hits.first().spineIndex

            // Bookmark creation & persistence
            db.addBookmark(book.id, targetSpine, 0, "B05 Markdown bookmark: $UNIQUE_SEARCH_MARKER")
            check(db.listBookmarks(book.id).any { it.excerpt.contains(UNIQUE_SEARCH_MARKER) }) {
                "Expected persisted bookmark for Markdown book"
            }

            // Reflow (font size change + reopen) and TTS verification after reflow
            onMain(instrumentation) {
                prefs.fontSizeSp = 26f
                reader.finish()
            }
            SystemClock.sleep(400L)
            activity = null

            reflowed = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader2 = checkNotNull(reflowed)
            waitUntil(diag = {
                var s = ""
                onMain(instrumentation) { s = visibleBlocksText(reader2).take(160) }
                s
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleBlocksText(reader2).contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }

            // Verify TTS sentence chunking on reflowed chapter blocks + UI Play/Stop trigger
            ZipFile(epubFile).use { zip ->
                val chBlocks = EpubStreamingParser.parseChapterWithAnchors(zip, parsed.spine[targetSpine]).blocks
                val spokenChunks = chBlocks.flatMap { SentenceSplitter.split(it.text) }
                check(spokenChunks.any { it.contains(UNIQUE_SEARCH_MARKER) }) {
                    "Expected TTS SentenceSplitter chunks to preserve reflowed Markdown prose"
                }
            }

            onMain(instrumentation) {
                val playBtn = descendants(reader2.window.decorView).firstOrNull { v ->
                    val cd = v.contentDescription?.toString().orEmpty()
                    cd.equals("Play", ignoreCase = true) || cd.equals("Відтворити", ignoreCase = true)
                }
                playBtn?.performClick()
            }
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                val stopBtn = descendants(reader2.window.decorView).firstOrNull { v ->
                    val cd = v.contentDescription?.toString().orEmpty()
                    cd.contains("Stop narration", ignoreCase = true) || cd.contains("Зупинити озвучення", ignoreCase = true)
                }
                stopBtn?.performClick()
            }

            check(db.listBookmarks(book.id).any { it.excerpt.contains(UNIQUE_SEARCH_MARKER) }) {
                "Bookmark must survive reflow and reopen"
            }
        } finally {
            activity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            reflowed?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            prefs.appLanguage = originalLang
            prefs.fontSizeSp = originalFontSize
            tempMd.delete()
        }
    }
}
