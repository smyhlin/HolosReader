package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.AnnotationStore
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.BookSearchIndex
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.RtfImporter
import com.holos.reader.tts.ReaderPreferences
import org.json.JSONArray
import org.json.JSONObject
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

    private fun sampleUkrainianRtfBytes(generatorTag: String = "B07 AVD Fixture"): ByteArray = buildString {
        append("""{\rtf1\ansi\ansicpg1251\deff0""")
        append("""{\fonttbl{\f0\fnil\fcharset204 Georgia;}}""")
        append("""{\colortbl ;\red0\green0\blue0;}""")
        append("""{\stylesheet{\s0 Normal;}}""")
        append("""{\*\generator $generatorTag;}""")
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
        val negativeControlRtf = File(target.cacheDir, "d02_negative_control_${java.util.UUID.randomUUID()}.rtf")
        var importedBook: BookRecord? = null
        var existedBeforeImport = false
        var activity: ReaderActivity? = null
        var reopened: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            val rawBytes = sampleUkrainianRtfBytes()
            tempRtf.writeBytes(rawBytes)
            val rtfUri = Uri.fromFile(tempRtf)
            val negativeControlBytes = sampleUkrainianRtfBytes("D02 NegCtrl ${java.util.UUID.randomUUID()}")
            negativeControlRtf.writeBytes(negativeControlBytes)
            val negativeControlUri = Uri.fromFile(negativeControlRtf)

            // 1. Preview & cancellation via LibraryImportSession:
            //    assert before/after DB, note, and backing-file equality (tolerating pre-existing books)
            //    AND verify a unique-nonce negative control catches any unwanted new row on cancel.
            val session = LibraryImportSession(target)
            try {
                val beforePreview = captureState(target, db, session)
                val draft = previewViaSession(instrumentation, session, rtfUri)
                existedBeforeImport = beforePreview.books.any {
                    it.contentSha256 == draft.preview.sourceSha256 || it.sourceSha256 == draft.preview.sourceSha256
                }
                check(draft.preview.title == "Карпатський щоденник") { "Unexpected preview title: ${draft.preview.title}" }
                check(draft.preview.charsetName == "windows-1251") { "Unexpected charset: ${draft.preview.charsetName}" }
                check(draft.preview.skippedDestinations.contains("fonttbl")) { "Expected skipped fonttbl" }
                check(draft.preview.skippedDestinations.contains("pict")) { "Expected skipped pict" }
                val afterPreview = captureState(target, db, session)
                check(afterPreview.persistentEquals(beforePreview)) {
                    "RTF preview must not mutate BookDatabase, annotations, or backing files"
                }

                // Cancel preview -> discard draft & verify exact before/after DB & note equality
                session.discardRtf(draft)
                check(session.rtfDraft == null) { "Expected rtfDraft cleared after cancel" }
                val afterCancel = captureState(target, db, session)
                check(afterCancel.persistentEquals(beforePreview)) {
                    "Cancelled RTF preview must leave BookDatabase, annotations, and backing files identical to pre-preview state"
                }

                // Negative control: fresh unique-SHA RTF must never create a row on cancel
                val negDraft = previewViaSession(instrumentation, session, negativeControlUri)
                check(beforePreview.books.none { it.contentSha256 == negDraft.preview.sourceSha256 || it.sourceSha256 == negDraft.preview.sourceSha256 }) {
                    "Negative-control RTF nonce unexpectedly existed before preview"
                }
                session.discardRtf(negDraft)
                check(session.rtfDraft == null) { "Expected rtfDraft cleared after negative-control cancel" }
                val afterNegCancel = captureState(target, db, session)
                check(afterNegCancel.persistentEquals(beforePreview)) {
                    "Cancelled negative-control RTF preview mutated persistent state"
                }
                check(afterNegCancel.books.none { it.contentSha256 == negDraft.preview.sourceSha256 || it.sourceSha256 == negDraft.preview.sourceSha256 }) {
                    "Cancelled RTF preview must not import a new book into BookDatabase"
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
                if (!existedBeforeImport) {
                    importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
                }
                prefs.appLanguage = originalLang
            }
            tempRtf.delete()
            negativeControlRtf.delete()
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

    private data class BookRowSnapshot(
        val id: String,
        val fileName: String,
        val title: String,
        val author: String,
        val language: String,
        val chapterCount: Int,
        val contentSha256: String?,
        val sourceSha256: String?,
        val sourceCharset: String?,
        val lastChapterIndex: Int,
        val lastBlockIndex: Int,
        val status: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("fileName", fileName)
            .put("title", title)
            .put("author", author)
            .put("language", language)
            .put("chapterCount", chapterCount)
            .put("contentSha256", contentSha256 ?: JSONObject.NULL)
            .put("sourceSha256", sourceSha256 ?: JSONObject.NULL)
            .put("sourceCharset", sourceCharset ?: JSONObject.NULL)
            .put("lastChapterIndex", lastChapterIndex)
            .put("lastBlockIndex", lastBlockIndex)
            .put("status", status)
    }

    private data class AnnotationSnapshot(
        val id: Long,
        val bookId: String,
        val kind: String,
        val colorHex: String,
        val noteText: String,
        val quote: String,
        val spineIndex: Int,
        val blockIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val locatorJson: String?,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("bookId", bookId)
            .put("kind", kind)
            .put("colorHex", colorHex)
            .put("noteText", noteText)
            .put("quote", quote)
            .put("spineIndex", spineIndex)
            .put("blockIndex", blockIndex)
            .put("startOffset", startOffset)
            .put("endOffset", endOffset)
            .put("locatorJson", locatorJson ?: JSONObject.NULL)
    }

    private data class LibraryStateSnapshot(
        val books: List<BookRowSnapshot>,
        val annotations: List<AnnotationSnapshot>,
        val backingFiles: List<String>,
        val previewTempFiles: List<String>,
        val hasRtfDraft: Boolean,
        val rtfDraftSourceSha256: String?,
    ) {
        fun persistentEquals(other: LibraryStateSnapshot): Boolean =
            books == other.books &&
                annotations == other.annotations &&
                backingFiles == other.backingFiles &&
                previewTempFiles == other.previewTempFiles

        fun toJson(): JSONObject = JSONObject()
            .put("bookCount", books.size)
            .put("books", JSONArray(books.map { it.toJson() }))
            .put("annotationCount", annotations.size)
            .put("annotations", JSONArray(annotations.map { it.toJson() }))
            .put("backingFiles", JSONArray(backingFiles))
            .put("previewTempFiles", JSONArray(previewTempFiles))
            .put("hasRtfDraft", hasRtfDraft)
            .put("rtfDraftSourceSha256", rtfDraftSourceSha256 ?: JSONObject.NULL)
    }

    private fun captureState(
        target: android.content.Context,
        db: BookDatabase,
        session: LibraryImportSession?,
    ): LibraryStateSnapshot {
        val books = db.listBooks()
            .sortedBy { it.id }
            .map { b ->
                BookRowSnapshot(
                    id = b.id,
                    fileName = b.fileName,
                    title = b.title,
                    author = b.author,
                    language = b.language,
                    chapterCount = b.chapterCount,
                    contentSha256 = b.contentSha256,
                    sourceSha256 = b.sourceSha256,
                    sourceCharset = b.sourceCharset,
                    lastChapterIndex = b.lastChapterIndex,
                    lastBlockIndex = b.lastBlockIndex,
                    status = b.status.code,
                )
            }
        val annotations = AnnotationStore.listAll(db.readableDatabase)
            .sortedBy { it.id }
            .map { a ->
                AnnotationSnapshot(
                    id = a.id,
                    bookId = a.bookId,
                    kind = a.kind.code,
                    colorHex = a.colorHex,
                    noteText = a.noteText,
                    quote = a.quote,
                    spineIndex = a.spineIndex,
                    blockIndex = a.blockIndex,
                    startOffset = a.startOffset,
                    endOffset = a.endOffset,
                    locatorJson = a.locatorJson,
                )
            }
        val backingFiles = db.booksDirectory().listFiles().orEmpty()
            .sortedBy { it.name }
            .map { "${it.name}:${it.length()}" }
        val previewTempFiles = target.cacheDir.listFiles().orEmpty()
            .filter { it.name.startsWith("rtf-preview-") && it.name.endsWith(".part") }
            .sortedBy { it.name }
            .map { "${it.name}:${it.length()}" }
        val draft = session?.rtfDraft
        return LibraryStateSnapshot(
            books = books,
            annotations = annotations,
            backingFiles = backingFiles,
            previewTempFiles = previewTempFiles,
            hasRtfDraft = draft != null,
            rtfDraftSourceSha256 = draft?.preview?.sourceSha256,
        )
    }

    private fun previewViaSession(
        instrumentation: Instrumentation,
        session: LibraryImportSession,
        uri: Uri,
    ): LibraryImportSession.RtfDraft {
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
        check(session.importUris(listOf(uri))) { "Failed to start RTF preview session" }
        waitUntil(diag = { "err=${errRef.get()}" }) { previewRef.get() != null || errRef.get() != null }
        return checkNotNull(previewRef.get()) { "RTF preview failed: ${errRef.get()}" }
    }

    private fun getRtfDialog(activity: LibraryActivity): AlertDialog? {
        val f = LibraryActivity::class.java.getDeclaredField("rtfPreviewDialog")
        f.isAccessible = true
        return f.get(activity) as? AlertDialog
    }

    private fun getImportSession(activity: LibraryActivity): LibraryImportSession? {
        val f = LibraryActivity::class.java.getDeclaredField("importSession")
        f.isAccessible = true
        return f.get(activity) as? LibraryImportSession
    }

    private fun inspectDialogButtons(activity: LibraryActivity, dialog: AlertDialog): JSONObject {
        val dm = activity.resources.displayMetrics
        val fontScale = activity.resources.configuration.fontScale
        val decor = dialog.window?.decorView
        val decorRect = Rect()
        decor?.getWindowVisibleDisplayFrame(decorRect)
        val screenW = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.windowManager.currentWindowMetrics.bounds.width()
        } else {
            dm.widthPixels
        }
        val screenH = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.windowManager.currentWindowMetrics.bounds.height()
        } else {
            dm.heightPixels
        }

        fun btnInfo(which: Int): JSONObject {
            val btn = dialog.getButton(which)
            val rect = Rect()
            val visible = btn != null && btn.getGlobalVisibleRect(rect)
            val loc = IntArray(2)
            btn?.getLocationOnScreen(loc)
            val onScreen = visible &&
                rect.width() > 0 &&
                rect.height() > 0 &&
                btn != null &&
                rect.width() >= btn.width - 2 &&
                rect.height() >= btn.height - 2 &&
                loc[0] >= 0 &&
                loc[1] >= 0 &&
                (loc[0] + rect.width()) <= screenW + 2 &&
                (loc[1] + rect.height()) <= screenH + 2
            return JSONObject()
                .put("present", btn != null)
                .put("text", btn?.text?.toString() ?: JSONObject.NULL)
                .put("isShown", btn?.isShown == true)
                .put("isEnabled", btn?.isEnabled == true)
                .put("isClickable", btn?.isClickable == true)
                .put("globalVisibleRect", "${rect.left},${rect.top},${rect.right},${rect.bottom}")
                .put("screenXY", "${loc[0]},${loc[1]}")
                .put("widthPx", rect.width())
                .put("heightPx", rect.height())
                .put("withinScreenBounds", onScreen)
        }

        return JSONObject()
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("fontScale", fontScale.toDouble())
            .put("screenWidthPx", screenW)
            .put("screenHeightPx", screenH)
            .put("dialogVisibleFrame", "${decorRect.left},${decorRect.top},${decorRect.right},${decorRect.bottom}")
            .put("negativeButton", btnInfo(AlertDialog.BUTTON_NEGATIVE))
            .put("positiveButton", btnInfo(AlertDialog.BUTTON_POSITIVE))
    }

    /**
     * D02 discriminating control matrix covering all four RTF cancellation integrity scenarios:
     * (a) Clean install (empty library) -> preview -> cancel -> relaunch
     * (b) Same RTF already accepted in library WITH a user note & locator -> preview -> cancel -> relaunch
     * (c) Preceding attempt interrupted after staging / commit -> preview -> cancel -> relaunch
     * (d) Two successive cancel/confirm flows + regular Library UI Cancel/Back button reachability at 200% font scale
     */
    fun rtfCancellationIntegrityControlMatrix(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val originalOpenLast = prefs.openLastBookOnStart
        val tempRtf = File(target.cacheDir, "d02_control_karpaty.rtf")
        val rawBytes = sampleUkrainianRtfBytes()
        tempRtf.writeBytes(rawBytes)
        val rtfUri = Uri.fromFile(tempRtf)
        val expectedRawSha256 = RtfImporter.readRawRtfFile(tempRtf).sourceSha256
        val evidence = JSONObject()
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("fontScale", target.resources.configuration.fontScale.toDouble())
            .put("expectedRawSha256", expectedRawSha256)

        val db = BookDatabase(target)
        var libActivity: LibraryActivity? = null
        var readerActivity: ReaderActivity? = null
        val createdBookIds = mutableListOf<String>()

        fun resetLibraryForCleanScenario() {
            val existing = db.listBooks().map { it.id }
            if (existing.isNotEmpty()) db.deleteBooks(existing)
            db.booksDirectory().listFiles().orEmpty().forEach { it.delete() }
            target.cacheDir.listFiles().orEmpty()
                .filter { it.name.startsWith("rtf-preview-") && it.name.endsWith(".part") }
                .forEach { it.delete() }
        }

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.openLastBookOnStart = false

            // === Scenario (a): Clean install (empty library) -> preview -> cancel -> relaunch ===
            resetLibraryForCleanScenario()
            val scenarioA = JSONObject()
            val sessionA = LibraryImportSession(target)
            try {
                val beforeA = captureState(target, db, sessionA)
                check(beforeA.books.isEmpty() && beforeA.annotations.isEmpty() && beforeA.backingFiles.isEmpty()) {
                    "Scenario (a) requires empty library before preview"
                }
                val draftA = previewViaSession(instrumentation, sessionA, rtfUri)
                check(draftA.preview.sourceSha256 == expectedRawSha256) { "Scenario (a) sourceSha256 mismatch" }
                val afterPreviewA = captureState(target, db, sessionA)
                check(afterPreviewA.persistentEquals(beforeA)) { "Scenario (a): preview mutated persistent state" }
                check(afterPreviewA.hasRtfDraft) { "Scenario (a): expected rtfDraft active after preview" }

                sessionA.discardRtf(draftA)
                val afterCancelA = captureState(target, db, sessionA)
                check(!afterCancelA.hasRtfDraft) { "Scenario (a): rtfDraft not cleared after cancel" }
                check(afterCancelA.persistentEquals(beforeA)) { "Scenario (a): cancel mutated persistent state" }
                // Negative control: empty library must still have zero matching rows
                check(afterCancelA.books.none { it.contentSha256 == expectedRawSha256 || it.sourceSha256 == expectedRawSha256 }) {
                    "Scenario (a) negative control failed: unexpected book row after cancel"
                }
                scenarioA.put("before_preview", beforeA.toJson())
                scenarioA.put("after_preview", afterPreviewA.toJson())
                scenarioA.put("after_cancel", afterCancelA.toJson())
            } finally {
                sessionA.close()
            }
            val relaunchDbA = BookDatabase(target)
            val relaunchSessionA = LibraryImportSession(target)
            try {
                val afterRelaunchA = captureState(target, relaunchDbA, relaunchSessionA)
                check(afterRelaunchA.books.isEmpty() && afterRelaunchA.annotations.isEmpty() && afterRelaunchA.backingFiles.isEmpty()) {
                    "Scenario (a): relaunch state not clean"
                }
                scenarioA.put("after_relaunch", afterRelaunchA.toJson())
                scenarioA.put("verdict", "PASS_NO_WRITE")
            } finally {
                relaunchSessionA.close()
                relaunchDbA.close()
            }
            evidence.put("scenario_a_clean_cancel", scenarioA)

            // === Scenario (b): Same RTF already accepted in library WITH a user note & locator -> preview -> cancel -> relaunch ===
            val scenarioB = JSONObject()
            val seededBook = db.importFromUri(rtfUri, tempRtf.name)
            createdBookIds.add(seededBook.id)
            check(seededBook.contentSha256 == expectedRawSha256 && seededBook.sourceSha256 == expectedRawSha256) {
                "Scenario (b): expected contentSha256 == sourceSha256 == $expectedRawSha256, got content=${seededBook.contentSha256} source=${seededBook.sourceSha256}"
            }
            db.updateProgress(seededBook.id, chapterIndex = 1, blockIndex = 3)
            val noteLocatorJson = """{"href":"chapter-1.xhtml","anchor":"p-1","blockIndex":1,"startOffset":0,"endOffset":13}"""
            val noteId = AnnotationStore.insert(
                db.writableDatabase,
                BookAnnotation(
                    bookId = seededBook.id,
                    kind = AnnotationKind.NOTE,
                    colorHex = AnnotationColor.BLUE.hex,
                    noteText = "D02 user note must survive RTF preview cancellation",
                    quote = "Дніпр широкий",
                    spineIndex = 0,
                    blockIndex = 1,
                    startOffset = 0,
                    endOffset = 13,
                    locatorJson = noteLocatorJson,
                ),
            )
            check(noteId > 0L) { "Scenario (b): failed to insert user note" }

            val sessionB = LibraryImportSession(target)
            val beforeB: LibraryStateSnapshot
            try {
                beforeB = captureState(target, db, sessionB)
                check(beforeB.books.size == 1 && beforeB.annotations.size == 1 && beforeB.backingFiles.size == 1) {
                    "Scenario (b): expected 1 seeded book, 1 note, 1 backing file"
                }
                val draftB = previewViaSession(instrumentation, sessionB, rtfUri)
                val afterPreviewB = captureState(target, db, sessionB)
                check(afterPreviewB.persistentEquals(beforeB)) { "Scenario (b): preview mutated existing book/note" }
                check(afterPreviewB.hasRtfDraft) { "Scenario (b): expected rtfDraft active after preview" }

                sessionB.discardRtf(draftB)
                val afterCancelB = captureState(target, db, sessionB)
                check(!afterCancelB.hasRtfDraft) { "Scenario (b): rtfDraft not cleared after cancel" }
                check(afterCancelB.persistentEquals(beforeB)) {
                    "Scenario (b): cancel altered pre-existing book, locator, note, or backing file"
                }
                // Explicitly confirm the old naive assertion WOULD have falsely fired here
                val legacyNaiveNoneCheckWouldFail = afterCancelB.books.any { it.contentSha256 == draftB.preview.sourceSha256 }
                scenarioB.put("before_preview", beforeB.toJson())
                scenarioB.put("after_preview", afterPreviewB.toJson())
                scenarioB.put("after_cancel", afterCancelB.toJson())
                scenarioB.put("legacyNaiveNoneCheckWouldFail", legacyNaiveNoneCheckWouldFail)
            } finally {
                sessionB.close()
            }
            val relaunchDbB = BookDatabase(target)
            val relaunchSessionB = LibraryImportSession(target)
            try {
                val afterRelaunchB = captureState(target, relaunchDbB, relaunchSessionB)
                check(afterRelaunchB.persistentEquals(beforeB)) {
                    "Scenario (b): relaunch state diverged from pre-preview book & note"
                }
                scenarioB.put("after_relaunch", afterRelaunchB.toJson())
                scenarioB.put("verdict", "PASS_EXISTING_BOOK_AND_NOTE_INTACT")
            } finally {
                relaunchSessionB.close()
                relaunchDbB.close()
            }
            evidence.put("scenario_b_existing_with_note_cancel", scenarioB)

            // === Scenario (c): Preceding attempt interrupted after staging / commit ===
            val scenarioC = JSONObject()
            // (c1) Interrupted mid-staging (cooperative cancellation + leftover .part file in booksDir)
            val abortedOut = File(target.cacheDir, "d02_aborted_pkg.epub")
            abortedOut.delete()
            val midPackageCancelled = try {
                RtfImporter.packageToEpub(
                    source = RtfImporter.readRawRtfFile(tempRtf),
                    displayName = tempRtf.name,
                    outFile = abortedOut,
                    isCancelled = { true },
                )
                false
            } catch (_: InterruptedIOException) {
                true
            }
            check(midPackageCancelled && !abortedOut.exists()) {
                "Scenario (c1): interrupted packageToEpub must throw InterruptedIOException and not write output"
            }
            val stalePart = File(db.booksDirectory(), "interrupted-stage.raw.part").apply {
                writeText("partial-staging-bytes")
            }
            // (c2) Committed row from preceding interrupted run is STILL in BookDatabase (seededBook from above)
            val sessionC = LibraryImportSession(target)
            val beforeC: LibraryStateSnapshot
            try {
                beforeC = captureState(target, db, sessionC)
                val draftC = previewViaSession(instrumentation, sessionC, rtfUri)
                val afterPreviewC = captureState(target, db, sessionC)
                check(afterPreviewC.persistentEquals(beforeC)) { "Scenario (c): preview mutated state" }
                sessionC.discardRtf(draftC)
                val afterCancelC = captureState(target, db, sessionC)
                check(!afterCancelC.hasRtfDraft) { "Scenario (c): rtfDraft not cleared after cancel" }
                check(afterCancelC.persistentEquals(beforeC)) { "Scenario (c): cancel mutated state" }
                scenarioC.put("midPackageCancelledCleanly", midPackageCancelled)
                scenarioC.put("stalePartPresentBeforeCancel", stalePart.exists())
                scenarioC.put("before_preview", beforeC.toJson())
                scenarioC.put("after_preview", afterPreviewC.toJson())
                scenarioC.put("after_cancel", afterCancelC.toJson())
            } finally {
                sessionC.close()
                stalePart.delete()
            }
            val relaunchDbC = BookDatabase(target)
            val relaunchSessionC = LibraryImportSession(target)
            try {
                val afterRelaunchC = captureState(target, relaunchDbC, relaunchSessionC)
                check(afterRelaunchC.books == beforeC.books && afterRelaunchC.annotations == beforeC.annotations) {
                    "Scenario (c): relaunch DB/notes diverged"
                }
                scenarioC.put("after_relaunch", afterRelaunchC.toJson())
                scenarioC.put("verdict", "PASS_INTERRUPTED_PREDECESSOR_ISOLATED")
            } finally {
                relaunchSessionC.close()
                relaunchDbC.close()
            }
            evidence.put("scenario_c_interrupted_predecessor", scenarioC)

            // === Scenario (d): Two successive cancel/confirm flows + regular Library UI Cancel/Back button reachability ===
            resetLibraryForCleanScenario()
            createdBookIds.clear()
            val scenarioD = JSONObject()
            evidence.put("scenario_d_ui_flows_and_reachability", scenarioD)
            val launchIntent = Intent(target, LibraryActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(rtfUri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val beforeD = captureState(target, db, null)
            scenarioD.put("before_preview", beforeD.toJson())

            libActivity = instrumentation.startActivitySync(launchIntent) as LibraryActivity
            val lib = checkNotNull(libActivity)

            fun waitForRtfDialog(): AlertDialog {
                var shown: AlertDialog? = null
                waitUntil(timeoutMs = 10_000L, diag = { "waiting for rtfPreviewDialog" }) {
                    onMain(instrumentation) {
                        val d = getRtfDialog(lib)
                        if (d != null && d.isShowing) shown = d
                    }
                    shown != null
                }
                return checkNotNull(shown)
            }

            fun waitForDialogDismissed() {
                waitUntil(timeoutMs = 5_000L, diag = { "waiting for rtfPreviewDialog dismissal" }) {
                    var gone = false
                    onMain(instrumentation) {
                        val d = getRtfDialog(lib)
                        gone = d == null || !d.isShowing
                    }
                    gone
                }
            }

            // Flow 1: Library UI Cancel button click + reachability metrics
            val dialog1 = waitForRtfDialog()
            SystemClock.sleep(200L)
            var btnMetrics1 = JSONObject()
            onMain(instrumentation) { btnMetrics1 = inspectDialogButtons(lib, dialog1) }
            scenarioD.put("ui_buttons_flow1", btnMetrics1)
            val neg1 = btnMetrics1.getJSONObject("negativeButton")
            val pos1 = btnMetrics1.getJSONObject("positiveButton")
            check(neg1.getBoolean("present") && neg1.getBoolean("isShown") && neg1.getBoolean("isClickable") && neg1.getBoolean("withinScreenBounds")) {
                "Scenario (d) Flow 1: Cancel button unreachable at fontScale=${btnMetrics1.getDouble("fontScale")}: $neg1"
            }
            check(pos1.getBoolean("present") && pos1.getBoolean("isShown") && pos1.getBoolean("isClickable") && pos1.getBoolean("withinScreenBounds")) {
                "Scenario (d) Flow 1: Import button unreachable at fontScale=${btnMetrics1.getDouble("fontScale")}: $pos1"
            }
            val afterPreviewD1 = captureState(target, db, getImportSession(lib))
            scenarioD.put("after_preview_flow1", afterPreviewD1.toJson())
            check(afterPreviewD1.persistentEquals(beforeD) && afterPreviewD1.hasRtfDraft) {
                "Scenario (d) Flow 1: preview state mismatch"
            }

            onMain(instrumentation) { dialog1.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
            waitForDialogDismissed()
            val afterCancelD1 = captureState(target, db, getImportSession(lib))
            scenarioD.put("after_cancel_flow1", afterCancelD1.toJson())
            check(!afterCancelD1.hasRtfDraft && afterCancelD1.persistentEquals(beforeD)) {
                "Scenario (d) Flow 1: UI Cancel left draft or mutated DB"
            }

            // Flow 2: Second preview -> Back / dialog.cancel() (onCancelListener)
            val secondIntent = Intent(target, LibraryActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(rtfUri)
            onMain(instrumentation) { instrumentation.callActivityOnNewIntent(lib, secondIntent) }
            val dialog2 = waitForRtfDialog()
            SystemClock.sleep(150L)
            onMain(instrumentation) { dialog2.cancel() }
            waitForDialogDismissed()
            val afterBackD2 = captureState(target, db, getImportSession(lib))
            scenarioD.put("after_back_cancel_flow2", afterBackD2.toJson())
            check(!afterBackD2.hasRtfDraft && afterBackD2.persistentEquals(beforeD)) {
                "Scenario (d) Flow 2: Back/onCancel left draft or mutated DB"
            }

            // Flow 3: Third preview -> Confirm (Import button)
            val readerMonitor = instrumentation.addMonitor(ReaderActivity::class.java.name, null, false)
            val thirdIntent = Intent(target, LibraryActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(rtfUri)
            onMain(instrumentation) { instrumentation.callActivityOnNewIntent(lib, thirdIntent) }
            val dialog3 = waitForRtfDialog()
            SystemClock.sleep(150L)
            onMain(instrumentation) { dialog3.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
            waitUntil(timeoutMs = 10_000L, diag = { "waiting for confirmed RTF import" }) {
                db.listBooks().any { it.contentSha256 == expectedRawSha256 }
            }
            // Wait for auto-opened ReaderActivity to settle and finish it cleanly before snapshotting Flow 4
            val autoOpenedReader = instrumentation.waitForMonitorWithTimeout(readerMonitor, 5_000L) as? ReaderActivity
            instrumentation.removeMonitor(readerMonitor)
            if (autoOpenedReader != null) {
                readerActivity = autoOpenedReader
                SystemClock.sleep(300L)
                onMain(instrumentation) { autoOpenedReader.finish() }
                SystemClock.sleep(300L)
                readerActivity = null
            }
            val afterConfirmD3 = captureState(target, db, getImportSession(lib))
            check(afterConfirmD3.books.size == 1 && !afterConfirmD3.hasRtfDraft) {
                "Scenario (d) Flow 3: expected 1 confirmed book and cleared draft"
            }
            val confirmedBook = afterConfirmD3.books.first()
            createdBookIds.add(confirmedBook.id)
            AnnotationStore.insert(
                db.writableDatabase,
                BookAnnotation(
                    bookId = confirmedBook.id,
                    kind = AnnotationKind.NOTE,
                    colorHex = AnnotationColor.YELLOW.hex,
                    noteText = "D02 flow3 confirmed note",
                    quote = "Початок подорожі",
                    spineIndex = 0,
                    blockIndex = 0,
                    startOffset = 0,
                    endOffset = 10,
                ),
            )
            onMain(instrumentation) { lib.finish() }
            SystemClock.sleep(300L)
            libActivity = null
            val beforeFlow4 = captureState(target, db, null)
            scenarioD.put("after_confirm_flow3_with_note", beforeFlow4.toJson())

            val fourthIntent = Intent(target, LibraryActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(rtfUri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            libActivity = instrumentation.startActivitySync(fourthIntent) as LibraryActivity
            val lib2 = checkNotNull(libActivity)
            var shown4: AlertDialog? = null
            waitUntil(timeoutMs = 10_000L, diag = { "waiting for flow4 rtfPreviewDialog" }) {
                onMain(instrumentation) {
                    val d = getRtfDialog(lib2)
                    if (d != null && d.isShowing) shown4 = d
                }
                shown4 != null
            }
            val dialog4 = checkNotNull(shown4)
            SystemClock.sleep(150L)
            onMain(instrumentation) { dialog4.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
            waitUntil(timeoutMs = 5_000L) {
                var gone = false
                onMain(instrumentation) {
                    val d = getRtfDialog(lib2)
                    gone = d == null || !d.isShowing
                }
                gone
            }
            val afterCancelFlow4 = captureState(target, db, getImportSession(lib2))
            scenarioD.put("after_cancel_flow4", afterCancelFlow4.toJson())
            check(!afterCancelFlow4.hasRtfDraft && afterCancelFlow4.persistentEquals(beforeFlow4)) {
                "Scenario (d) Flow 4: cancelling re-preview mutated confirmed book or note | draft=${afterCancelFlow4.hasRtfDraft} | before=${beforeFlow4.toJson()} | after=${afterCancelFlow4.toJson()}"
            }

            onMain(instrumentation) { lib2.finish() }
            SystemClock.sleep(250L)
            libActivity = null

            val relaunchDbD = BookDatabase(target)
            try {
                val afterRelaunchD = captureState(target, relaunchDbD, null)
                check(afterRelaunchD.persistentEquals(beforeFlow4)) {
                    "Scenario (d): relaunch state diverged after Flow 4"
                }
                scenarioD.put("after_relaunch", afterRelaunchD.toJson())
                scenarioD.put("verdict", "PASS_UI_CANCEL_BACK_CONFIRM_FLOWS")
            } finally {
                relaunchDbD.close()
            }
            evidence.put("scenario_d_ui_flows_and_reachability", scenarioD)

            File(target.filesDir, "d02_control_evidence.json").writeText(evidence.toString(2), Charsets.UTF_8)
        } finally {
            runCatching {
                File(target.filesDir, "d02_control_evidence.json").writeText(evidence.toString(2), Charsets.UTF_8)
            }
            libActivity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            readerActivity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            if (createdBookIds.isNotEmpty()) runCatching { db.deleteBooks(createdBookIds) }
            prefs.appLanguage = originalLang
            prefs.openLastBookOnStart = originalOpenLast
            tempRtf.delete()
        }
    }
}
