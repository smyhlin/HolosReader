package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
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
import com.holos.reader.epub.RtfImporter
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.io.InterruptedIOException
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/**
 * End-to-end AVD instrumentation test for bounded RTF import (#202):
 * preview & cancellation -> real `.rtf` import -> preserved `META-INF/holos-source.rtf` ->
 * open in [ReaderActivity] -> TOC navigation -> in-book search -> screen rotation ->
 * cold offline reopen (in-process and cross-process after `am force-stop`).
 */
object RtfImportInstrumentedTests {

    private const val STAGED_BOOK_ID_FILE = "b07_rtf_e2e_book_id.txt"
    private const val UNIQUE_SEARCH_MARKER = "сріблястий потік"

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
        error("Timed out after ${timeoutMs}ms waiting for RTF Reader UI condition$extra")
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

    private fun cp1251Hex(text: String): String {
        val bytes = text.toByteArray(Charset.forName("windows-1251"))
        return buildString {
            for (raw in bytes) {
                val b = raw.toInt() and 0xFF
                if (b in 0x20..0x7E && b != '\\'.code && b != '{'.code && b != '}'.code) {
                    append(b.toChar())
                } else {
                    append("\\'%02x".format(b))
                }
            }
        }
    }

    private fun sampleUkrainianRtfBytes(): ByteArray = buildString {
        append("""{\rtf1\ansi\ansicpg1251\deff0""")
        append("""{\fonttbl{\f0\fnil\fcharset204 Georgia;}}""")
        append("""{\colortbl ;\red0\green0\blue0;}""")
        append("""{\stylesheet{\s0 Normal;}}""")
        append("""{\*\generator B07 AVD Fixture;}""")
        append("""{\pict\pngblip 89504e470d0a1a0a}""")
        append("""{\info{\title ${cp1251Hex("Карпатський щоденник")}}{\author ${cp1251Hex("Олена Коваленко")}}}""")
        append("""\pard\plain ${cp1251Hex("Розділ 1. Початок подорожі")}\par""")
        append("""\pard\plain ${cp1251Hex("Реве та стогне ")}{\b ${cp1251Hex("Дніпр широкий")}}${cp1251Hex(", сердитий вітер завива.")}\par""")
        repeat(10) { i ->
            append("""\pard\plain ${cp1251Hex("Перший розділ, абзац №${i + 1}: дорога веде через ліси та поля.")}\par""")
        }
        append("""\pard\plain ${cp1251Hex("Розділ 2. Гірський перевал")}\par""")
        append("""\pard\plain ${cp1251Hex("Другий розділ відкриває гірський перевал та чисте повітря.")}\par""")
        repeat(10) { i ->
            append("""\pard\plain ${cp1251Hex("Другий розділ, абзац №${i + 1}: мандрівники піднімаються вище до полонини.")}\par""")
        }
        append("""\pard\plain ${cp1251Hex("Розділ 3. Зоряна ніч")}\par""")
        append("""\pard\plain ${cp1251Hex("Наприкінці шляху мандрівники побачили ")}{\i ${cp1251Hex(UNIQUE_SEARCH_MARKER)}}${cp1251Hex(" під зоряним небом.")}\par""")
        repeat(10) { i ->
            append("""\pard\plain ${cp1251Hex("Третій розділ, абзац №${i + 1}: тиша ночі зберегла всі враження подорожі.")}\par""")
        }
        append("}")
    }.toByteArray(Charsets.US_ASCII)

    fun rtfImportPreviewCancelSearchRotateAndReopen(
        instrumentation: Instrumentation,
        leaveForColdReopen: Boolean = false,
    ) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val tempRtf = File(target.cacheDir, "b07_karpaty_fixture.rtf")
        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null
        var reopened: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            val rawBytes = sampleUkrainianRtfBytes()
            tempRtf.writeBytes(rawBytes)
            val rtfUri = Uri.fromFile(tempRtf)

            // 1. Preview & cancellation via LibraryImportSession (leaves library untouched)
            val session = LibraryImportSession(target)
            try {
                val previewRef = AtomicReference<LibraryImportSession.RtfDraft?>(null)
                val errRef = AtomicReference<String?>(null)
                onMain(instrumentation) {
                    session.attach { st ->
                        if (!st.running) {
                            val out = session.consumeOutcome()
                            if (out?.rtfPreview != null) previewRef.set(session.reviewRtf(out.rtfPreview))
                            if (out?.error != null) errRef.set(out.error)
                        }
                    }
                }
                check(session.importUris(listOf(rtfUri))) { "Failed to start RTF preview session" }
                waitUntil(diag = { "err=${errRef.get()}" }) { previewRef.get() != null || errRef.get() != null }
                val draft = checkNotNull(previewRef.get()) { "RTF preview failed: ${errRef.get()}" }
                check(draft.preview.title == "Карпатський щоденник") { "Unexpected preview title: ${draft.preview.title}" }
                check(draft.preview.charsetName == "windows-1251") { "Unexpected charset: ${draft.preview.charsetName}" }
                check(draft.preview.skippedDestinations.contains("fonttbl")) { "Expected skipped fonttbl" }
                check(draft.preview.skippedDestinations.contains("pict")) { "Expected skipped pict" }

                // Cancel preview -> discard draft & verify zero books imported
                session.discardRtf(draft)
                check(session.rtfDraft == null) { "Expected rtfDraft cleared after cancel" }
                check(db.listBooks().none { it.contentSha256 == draft.preview.sourceSha256 }) {
                    "Cancelled RTF preview must not import a book into BookDatabase"
                }

                // Cooperative cancellation mid-parse
                val src = RtfImporter.readRawRtfFile(tempRtf)
                val cancelledOk = try {
                    RtfImporter.preview(src, tempRtf.name, isCancelled = { true })
                    false
                } catch (_: InterruptedIOException) {
                    true
                }
                check(cancelledOk) { "Expected InterruptedIOException when preview is cancelled" }
            } finally {
                session.close()
            }

            // 2. Real .rtf import through BookDatabase -> BookImportRegistry -> RtfImporter
            importedBook = db.importFromUri(rtfUri, tempRtf.name)
            val book = checkNotNull(importedBook)
            check(book.title == "Карпатський щоденник") { "Unexpected RTF book title: ${book.title}" }

            // Verify exact preserved META-INF/holos-source.rtf bytes + stable anchors
            val epubFile = db.getBookFile(book)
            val parsed = EpubStreamingParser.parsePackage(epubFile)
            check(parsed.spine.size == 3) { "Expected 3 chapters in RTF spine, got ${parsed.spine.size}" }
            ZipFile(epubFile).use { zip ->
                val preserved = EpubStreamingParser.extractEntryBytes(zip, RtfImporter.SOURCE_ENTRY_PATH)
                check(preserved != null && preserved.contentEquals(rawBytes)) {
                    "Expected exact preserved META-INF/holos-source.rtf bytes"
                }
                val ch0 = EpubStreamingParser.parseChapterWithAnchors(zip, parsed.spine[0])
                check(ch0.anchorToBlock.containsKey("ch-1") && ch0.anchorToBlock.containsKey("p-1")) {
                    "Expected stable ch-1 and p-1 anchors in Chapter 1"
                }
            }

            // 3. Open in ReaderActivity and verify Chapter 1 renders without skipped destination leaks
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
                    ok = txt.contains("Розділ 1") && txt.contains("Дніпр широкий") && !txt.contains("Georgia")
                }
                ok
            }

            // 4. TOC navigation -> Chapter 2
            openTocSheet(instrumentation, reader)
            clickTocRowContaining(instrumentation, reader, "Розділ 2")
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 2") && txt.contains("гірський перевал")
                }
                ok
            }

            // 5. In-book search via BookSearchIndex -> locate Chapter 3 marker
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

            // Navigate to Chapter 3 via TOC
            openTocSheet(instrumentation, reader)
            clickTocRowContaining(instrumentation, reader, "Розділ 3")
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 3") && txt.contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }

            // 6. Screen rotation: Landscape -> verify Chapter 3 intact -> Portrait -> verify intact
            onMain(instrumentation) { reader.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            SystemClock.sleep(500L)
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 3") && txt.contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }
            onMain(instrumentation) { reader.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            SystemClock.sleep(500L)
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reader)
                    ok = txt.contains("Розділ 3") && txt.contains(UNIQUE_SEARCH_MARKER)
                }
                ok
            }

            // Persist reading position on finish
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

            // 7. In-process offline reopen verification
            reopened = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader2 = checkNotNull(reopened)
            waitUntil {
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
            tempRtf.delete()
        }
    }

    fun verifyColdReopenAfterForceStop(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val markerFile = File(target.filesDir, STAGED_BOOK_ID_FILE)
        check(markerFile.exists()) { "Missing staged RTF book id file for cold reopen verification" }
        val bookId = markerFile.readText(Charsets.UTF_8).trim()
        var activity: ReaderActivity? = null
        try {
            val book = checkNotNull(db.getBook(bookId)) { "Staged RTF book $bookId missing from DB after force-stop" }
            check(book.lastChapterIndex == 2) { "Expected persisted chapter index 2, got ${book.lastChapterIndex}" }

            // Verify preserved META-INF/holos-source.rtf still intact on disk
            ZipFile(db.getBookFile(book)).use { zip ->
                val preserved = EpubStreamingParser.extractEntryBytes(zip, RtfImporter.SOURCE_ENTRY_PATH)
                check(preserved != null && RtfImporter.looksLikeRtfHeader(preserved)) {
                    "Missing or corrupt META-INF/holos-source.rtf after cold reopen"
                }
            }

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)
            waitUntil {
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
