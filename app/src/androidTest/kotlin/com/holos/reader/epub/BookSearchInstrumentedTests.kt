package com.holos.reader.epub

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.AudioPlaybackMode
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsPlaybackController
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin
import com.holos.reader.ui.BookSearchDialog
import com.holos.reader.ui.ReaderActivity
import com.holos.reader.ui.ReaderSettingsActivity
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object BookSearchInstrumentedTests {
    private const val TAG = "BookSearchAvdTest"

    fun verifiesDeleteCancelsIndexAtBatchBoundary(context: Context) {
        val db = BookDatabase(context)
        val book = db.importFromPastedText("Concurrent index delete", "Синтетичний текст для перевірки видалення.")
        val atBoundary = CountDownLatch(1)
        val resumeIndex = CountDownLatch(1)
        val deleting = CountDownLatch(1)
        val deletionThread = AtomicReference<Thread>()
        val workers = Executors.newFixedThreadPool(2) { task -> Thread(task, "SearchDeleteTest").apply { isDaemon = true } }
        val batchSize = BookSearchIndex.BATCH_CHAPTERS
        fun index(load: (Int) -> List<ReaderBlock>, progress: (BookSearchProgress) -> Unit = {}) =
            BookSearchIndex.indexBookIncremental(
                db.writableDatabase, book.id, book.contentSha256, book.parserVersion, batchSize + 1,
                AtomicBoolean(false), load,
                isBookCurrent = { db.getBook(book.id) != null },
                onProgress = progress,
            )
        var deletionFinished = false
        try {
            val indexing = workers.submit<BookSearchProgress> {
                index({ chapter -> listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Маркер $chapter")) }) { progress ->
                    if (progress.indexedChapters == batchSize) {
                        atBoundary.countDown()
                        check(resumeIndex.await(6, TimeUnit.SECONDS))
                    }
                }
            }
            check(atBoundary.await(6, TimeUnit.SECONDS))
            val deletion = workers.submit<Unit> {
                deletionThread.set(Thread.currentThread())
                deleting.countDown()
                db.deleteBooks(listOf(book.id))
            }
            check(deleting.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (deletionThread.get().state != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            check(deletionThread.get().state == Thread.State.WAITING) { "Deletion did not wait for the indexing lock" }
            resumeIndex.countDown()
            val stopped = indexing.get(6, TimeUnit.SECONDS)
            deletion.get(6, TimeUnit.SECONDS)
            deletionFinished = true
            check(!stopped.complete && stopped.indexedChapters == batchSize)
            check(db.getBook(book.id) == null)
            check(!index({ error("A stale index worker parsed a deleted book") }).complete)
            check(BookSearchIndex.getProgress(db.readableDatabase, book.id, book.contentSha256, book.parserVersion) == null)
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM book_search_blocks WHERE book_id=?", arrayOf(book.id)).use {
                check(it.moveToFirst() && it.getInt(0) == 0)
            }
        } finally {
            resumeIndex.countDown()
            workers.shutdownNow()
            if (deletionFinished) db.close()
        }
    }

    fun verifiesAuditFortyOneRowPhraseSubstringAndPagination(context: Context) {
        val db = BookDatabase(context)
        val bookId = "test-search-audit-${System.nanoTime()}"
        val book = BookRecord(
            id = bookId, fileName = "$bookId.epub", title = "Audit Search Book", author = "Test",
            chapterCount = 4, contentSha256 = "sha-$bookId", parserVersion = 4,
        )
        val spine = (0..3).map { SpineItem(it, "s$it", "ch$it.xhtml", "application/xhtml+xml") }
        val titles = mapOf(0 to "Ch1", 1 to "Ch2", 2 to "Ch3", 3 to "Ch4")

        try {
            val ch0 = (0 until 40).map { ReaderBlock(it, BlockType.PARAGRAPH, "foo x bar row $it") } +
                ReaderBlock(40, BlockType.PARAGRAPH, "exact foo bar match on row 40")
            val ch1 = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Запашна ка\u0301ва вранці та звичайна кава і кава\u0301 ввечері."),
                ReaderBlock(1, BlockType.PARAGRAPH, "Апостроф м’яч і м'яч у тексті."),
                // 12 hits in a single block (> 8) to verify mid-block (rowId, charOffset) pagination
                ReaderBlock(2, BlockType.PARAGRAPH, (1..12).joinToString(" ") { "маркер$it" }),
            )
            // 205 false-positive candidates for exact-stress "ка́ва" followed by 1 exact match on row 205
            val ch2 = (0 until 205).map { ReaderBlock(it, BlockType.PARAGRAPH, "просто кава рядок $it") } +
                ReaderBlock(205, BlockType.PARAGRAPH, "цільова ка\u0301ва після 205 рядків")

            var failOnce = true
            val errProg = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase, bookId = bookId, contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion, totalChapters = 4, cancelled = AtomicBoolean(false),
                loadChapterBlocks = { idx ->
                    if (idx == 1 && failOnce) { failOnce = false; throw IllegalStateException("injected_io_error") }
                    when (idx) { 0 -> ch0; 1 -> ch1; 2 -> ch2; else -> emptyList() }
                },
            )
            check(errProg.error != null && errProg.indexedChapters == 0 && !errProg.complete) {
                "Expected rollback to committed watermark 0 on error, got $errProg"
            }

            val okProg = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase, bookId = bookId, contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion, totalChapters = 4, cancelled = AtomicBoolean(false),
                loadChapterBlocks = { idx -> when (idx) { 0 -> ch0; 1 -> ch1; 2 -> ch2; else -> emptyList() } },
            )
            check(okProg.complete && okProg.indexedChapters == 4 && okProg.error == null)

            // 1. 41-row exact phrase repro
            val phrasePage = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "foo bar", true, 40, 0L)
            check(phrasePage.hits.size == 1 && phrasePage.hits[0].blockIndex == 40)

            // 2. Exact stress vs relaxed stress (including past 205 false-positive candidates!)
            val strictHits = BookSearchIndex.search(db.readableDatabase, book, spine, titles, "ка\u0301ва", ignoreCombiningAcute = false, limit = 50, offset = 0)
            check(strictHits.size == 2 && strictHits[0].spineIndex == 1 && strictHits[1].spineIndex == 2 && strictHits[1].blockIndex == 205) {
                "Expected 2 strict-stress hits (ch1 + ch2#205), got ${strictHits.size}"
            }
            val relaxedHits = BookSearchIndex.search(db.readableDatabase, book, spine, titles, "ка\u0301ва", ignoreCombiningAcute = true, limit = 5, offset = 0)
            check(relaxedHits.size == 5)

            // 3. Mid-block >8 hits pagination (12 hits paged by 5 -> 5 + 5 + 2)
            val p1 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "маркер", true, 5, 0L, -1)
            check(p1.hits.size == 5 && p1.hasMore)
            val p2 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "маркер", true, 5, p1.nextCursorRowId, p1.nextCursorCharOffset)
            check(p2.hits.size == 5 && p2.hasMore)
            val p3 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "маркер", true, 5, p2.nextCursorRowId, p2.nextCursorCharOffset)
            check(p3.hits.size == 2 && !p3.hasMore)

            // 4. Substring "oo" pagination
            val oo1 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "oo", true, 20, 0L, -1)
            check(oo1.hits.size == 20 && oo1.hasMore)
            val oo2 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "oo", true, 20, oo1.nextCursorRowId, oo1.nextCursorCharOffset)
            check(oo2.hits.size == 20 && oo2.hasMore)
            val oo3 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "oo", true, 20, oo2.nextCursorRowId, oo2.nextCursorCharOffset)
            check(oo3.hits.size == 1 && !oo3.hasMore)
        } finally {
            BookSearchIndex.clearBook(db.writableDatabase, bookId)
        }
    }

    fun benchmarksSixThousandChapterRealEpubAndSqliteOnAvd(context: Context) {
        val db = BookDatabase(context)
        val bookId = "test-6k-epub-${System.nanoTime()}"
        val epubFile = File(context.cacheDir, "$bookId.epub")
        val chapterCount = 6000
        try {
            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED; size = mimeBytes.size.toLong(); compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                })
                zos.write(mimeBytes); zos.closeEntry()
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()
                val manifest = StringBuilder()
                val spineXml = StringBuilder()
                for (i in 0 until chapterCount) {
                    manifest.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""")
                    spineXml.append("""<itemref idref="c$i"/>""")
                }
                zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
                zos.write("""<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Synthetic 6000</dc:title><dc:creator>Benchmark</dc:creator></metadata><manifest>$manifest</manifest><spine>$spineXml</spine></package>""".toByteArray())
                zos.closeEntry()
                for (i in 0 until chapterCount) {
                    zos.putNextEntry(ZipEntry("OEBPS/c$i.xhtml"))
                    val body = if (i == 4999) "<p>Унікальний маяк пошуку в розділі п’ять тисяч.</p>"
                    else if (i == 5999) "<p>Фінальний маяк пошуку в останньому розділі.</p>"
                    else "<p>Звичайний абзац розділу $i для реального бенчмарку SQLite на Android.</p>"
                    zos.write("<?xml version=\"1.0\" encoding=\"utf-8\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><body>$body</body></html>".toByteArray())
                    zos.closeEntry()
                }
            }
            val importStart = System.nanoTime()
            val parsed = EpubStreamingParser.parsePackage(epubFile)
            val importMs = (System.nanoTime() - importStart) / 1_000_000L
            check(parsed.spine.size == chapterCount) { "Expected $chapterCount spine items, got ${parsed.spine.size}" }
            val book = BookRecord(
                id = bookId, fileName = epubFile.name, title = parsed.title, author = parsed.author,
                chapterCount = parsed.spine.size, contentSha256 = "sha-6k-$bookId", parserVersion = 4,
            )
            val titles = parsed.spine.indices.associateWith { "Ch ${it + 1}" }
            val t0 = System.nanoTime()
            ZipFile(epubFile).use { zip ->
                val prog = BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase, bookId = bookId, contentSha256 = book.contentSha256,
                    parserVersion = book.parserVersion, totalChapters = parsed.spine.size,
                    cancelled = AtomicBoolean(false),
                    loadChapterBlocks = { idx -> EpubStreamingParser.parseChapterBlocks(zip, parsed.spine[idx]) },
                )
                check(prog.complete && prog.indexedChapters == chapterCount)
            }
            val indexMs = (System.nanoTime() - t0) / 1_000_000L
            val q0 = System.nanoTime()
            val page = BookSearchIndex.searchPage(db.readableDatabase, book, parsed.spine, titles, "маяк пошуку", true, 40, 0L, -1)
            val warmQueryMs = (System.nanoTime() - q0) / 1_000_000L
            val usedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)
            Log.i(TAG, "AVD_6K_REAL_VALID_EPUB importMs=$importMs indexMs=$indexMs warmQueryMs=$warmQueryMs hits=${page.hits.size} heapMb=$usedMb")
            check(page.hits.size == 2 && page.hits[0].spineIndex == 4999 && page.hits[1].spineIndex == 5999)
        } finally {
            BookSearchIndex.clearBook(db.writableDatabase, bookId)
            epubFile.delete()
        }
    }

    private fun buildUkrainianSearchFixtureEpub(target: File) {
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; size = mimeBytes.size.toLong(); compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            })
            zos.write(mimeBytes); zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
            zos.closeEntry()

            val chapters = ArrayList<Triple<String, String, String>>()
            for (c in 0 until 5) {
                val paras = StringBuilder("<h1>Розділ ${c + 1}: Точність</h1>")
                for (p in 0 until 11) {
                    val word = when (p % 3) {
                        0 -> "Стовідсоткова"
                        1 -> "стовідсотко\u0301ва"
                        else -> "стовідсоткова"
                    }
                    paras.append("<p>Абзац $c-$p: $word перевірка українського пошуку.</p>")
                }
                chapters.add(Triple("ch0$c.xhtml", "Розділ ${c + 1}", paras.toString()))
            }
            // Empty valid XHTML chapter
            chapters.add(Triple("ch05.xhtml", "Розділ 6: Порожній", ""))
            // Маячок chapter (3 occurrences: plain + accented + uppercase; heading uses Сигнал)
            chapters.add(Triple(
                "ch06.xhtml",
                "Розділ 7: Сигнал",
                "<h1>Розділ 7: Сигнал</h1>" +
                    "<p>Перший Маячок світив над затокою.</p>" +
                    "<p>Другий маячо\u0301к подав сигнал.</p>" +
                    "<p>Третій МАЯЧОК підтвердив перехід.</p>",
            ))
            // Stress & apostrophe & distinct letters chapter
            chapters.add(Triple(
                "ch07.xhtml",
                "Розділ 8: Наголоси",
                "<h1>Розділ 8: Наголоси</h1>" +
                    "<p>Старовинний за\u0301мок стояв на скелі, залізний замо\u0301к тримав ворота, і простий замок лежав у скрині.</p>" +
                    "<p>У п\u2019ятницю, п\u02BCятницю та п'ятницю кав\u2019ярня біля ґанку працювала.</p>" +
                    "<p>Біля ґанку сидів кіт, а в морі плив кит; ганок тут інше слово.</p>",
            ))

            val manifest = StringBuilder("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
            val spineXml = StringBuilder()
            val navItems = StringBuilder()
            chapters.forEachIndexed { idx, (href, title, body) ->
                manifest.append("""<item id="c$idx" href="$href" media-type="application/xhtml+xml"/>""")
                spineXml.append("""<itemref idref="c$idx"/>""")
                navItems.append("""<li><a href="$href">$title</a></li>""")
                zos.putNextEntry(ZipEntry("OEBPS/$href"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body>$body</body></html>""".toByteArray())
                zos.closeEntry()
            }
            zos.putNextEntry(ZipEntry("OEBPS/nav.xhtml"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>$navItems</ol></nav></body></html>""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/package.opf"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>W11 Ukrainian Search Fixture</dc:title><dc:creator>W11</dc:creator><dc:language>uk</dc:language></metadata><manifest>$manifest</manifest><spine>$spineXml</spine></package>""".toByteArray())
            zos.closeEntry()
        }
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(15L)
        }
        return predicate()
    }

    fun verifiesUkrainianSearchDialogRacesAndPagination(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val db = BookDatabase(context)
        val prefs = ReaderPreferences(context)
        val epubFile = File(context.cacheDir, "w11-uk-race-${System.nanoTime()}.epub")
        buildUkrainianSearchFixtureEpub(epubFile)
        val book = db.importAcquiredEpub(epubFile.inputStream(), epubFile.name)
        val storedFile = db.getBookFile(book)
        val session = EpubSession(storedFile)
        val intent = Intent(context, ReaderSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent)

        val delayOldActive = AtomicBoolean(false)
        val oldQueryEntered = AtomicReference<CountDownLatch?>(null)
        val releaseOldQuery = AtomicReference<CountDownLatch?>(null)
        var handle: BookSearchDialog.DialogHandle? = null

        try {
            instrumentation.runOnMainSync {
                handle = BookSearchDialog.showInternal(
                    activity = activity,
                    db = db,
                    prefs = prefs,
                    book = book,
                    sessionProvider = { session },
                    onSelectHit = {},
                    debounceMs = 120L,
                    afterQueryHook = { query, _, _ ->
                        if (delayOldActive.get() && query == "стовідсоткова") {
                            oldQueryEntered.get()?.countDown()
                            releaseOldQuery.get()?.await(5, TimeUnit.SECONDS)
                        }
                    },
                )
            }
            val h = checkNotNull(handle)

            // Wait for indexing to complete on the 8-chapter fixture
            check(waitUntil(6000L) {
                var ready = false
                instrumentation.runOnMainSync {
                    val txt = h.indexStatusTv.text.toString()
                    ready = txt.contains("готовий") || txt.contains("ready")
                }
                ready
            }) { "BookSearchDialog index did not reach ready state" }

            // 1. стовідсоткова -> Load more (with rapid double-tap) -> Маячок
            instrumentation.runOnMainSync { h.input.setText("стовідсоткова") }
            check(waitUntil(4000L) {
                var ok = false
                instrumentation.runOnMainSync {
                    ok = h.hitsProvider().size == 40 && h.loadMoreBtn.visibility == View.VISIBLE
                }
                ok
            }) { "Expected 40 hits + visible Load more for стовідсоткова" }

            instrumentation.runOnMainSync {
                h.loadMoreBtn.performClick()
                h.loadMoreBtn.performClick() // rapid double-tap must not duplicate or lose page 2
            }
            check(waitUntil(4000L) {
                var ok = false
                instrumentation.runOnMainSync {
                    val list = h.hitsProvider()
                    val unique = list.map { Triple(it.spineIndex, it.blockIndex, it.startOffset) }.toSet()
                    ok = list.size == 55 && unique.size == 55 && h.loadMoreBtn.visibility == View.GONE
                }
                ok
            }) { "Expected 55 unique hits and hidden Load more after Load more tap" }

            instrumentation.runOnMainSync { h.input.setText("Маячок") }
            check(waitUntil(4000L) {
                var ok = false
                instrumentation.runOnMainSync {
                    val list = h.hitsProvider()
                    ok = list.size == 3 &&
                        list.all { it.spineIndex == 6 } &&
                        h.loadMoreBtn.visibility == View.GONE
                }
                ok
            }) { "Expected exactly 3 Маячок hits in ch6 with zero стовідсоткова leaks" }

            // 2. Delayed old response race: hold стовідсоткова after SQLite query, switch to Маячок, then release
            val enteredLatch = CountDownLatch(1)
            val releaseLatch = CountDownLatch(1)
            oldQueryEntered.set(enteredLatch)
            releaseOldQuery.set(releaseLatch)
            delayOldActive.set(true)

            instrumentation.runOnMainSync { h.input.setText("стовідсоткова") }
            check(enteredLatch.await(4, TimeUnit.SECONDS)) { "Delayed стовідсоткова query did not reach afterQueryHook" }

            // Edit query while old стовідсоткова already computed its 40-hit page and is paused before posting to UI
            instrumentation.runOnMainSync { h.input.setText("Маячок") }
            SystemClock.sleep(180L) // allow debounce for Маячок to queue on queryWorker

            // Release the delayed стовідсоткова response so it posts to mainHandler after invalidation
            delayOldActive.set(false)
            releaseLatch.countDown()
            check(waitUntil(4000L) {
                var ok = false
                instrumentation.runOnMainSync {
                    val list = h.hitsProvider()
                    ok = list.size == 3 && list.all { it.spineIndex == 6 } && h.loadMoreBtn.visibility == View.GONE
                }
                ok
            }) { "Маячок did not settle cleanly after releasing delayed old стовідсоткова response" }
            SystemClock.sleep(200L)
            instrumentation.runOnMainSync {
                val list = h.hitsProvider()
                check(list.size == 3 && list.all { it.spineIndex == 6 } && h.loadMoreBtn.visibility == View.GONE) {
                    "Delayed old стовідсоткова response corrupted Маячок results: size=${list.size}"
                }
            }

            // 3. Toggling ignore-acute BEFORE debounce fires (stale debounce must be cancelled!)
            instrumentation.runOnMainSync {
                h.input.setText("за\u0301мок")
                h.acuteBox.isChecked = false
            }
            SystemClock.sleep(350L) // strictly past 120ms debounce
            instrumentation.runOnMainSync {
                val list = h.hitsProvider()
                check(list.size == 1 && list[0].spineIndex == 7) {
                    "Expected 1 strict-stress hit for за́мок after pre-debounce toggle, got ${list.size}"
                }
            }
            instrumentation.runOnMainSync { h.acuteBox.isChecked = true }
            check(waitUntil(3000L) {
                var ok = false
                instrumentation.runOnMainSync {
                    ok = h.hitsProvider().size == 3 && h.hitsProvider().all { it.spineIndex == 7 }
                }
                ok
            }) { "Expected 3 relaxed-stress hits for за́мок when ignoreAcute=true" }

            // 4. Rapid changes before debounce
            instrumentation.runOnMainSync {
                h.input.setText("стовідсоткова")
                h.input.setText("за")
                h.input.setText("замок")
                h.input.setText("Маячок")
            }
            SystemClock.sleep(350L)
            instrumentation.runOnMainSync {
                val list = h.hitsProvider()
                check(list.size == 3 && list.all { it.spineIndex == 6 } && h.loadMoreBtn.visibility == View.GONE) {
                    "Rapid pre-debounce edits did not settle cleanly on Маячок: size=${list.size}"
                }
            }
            Log.i(TAG, "W11_UK_DIALOG_RACES_PASS")
        } finally {
            releaseOldQuery.get()?.countDown()
            instrumentation.runOnMainSync { handle?.dialog?.dismiss() }
            activity.finish()
            session.close()
            db.deleteBooks(listOf(book.id))
            db.close()
            epubFile.delete()
        }
    }

    fun verifiesInterruptedIndexingResumeWithoutDuplicates(context: Context) {
        val db = BookDatabase(context)
        val bookId = "test-interrupt-resume-${System.nanoTime()}"
        val total = 120
        val book = BookRecord(
            id = bookId, fileName = "$bookId.epub", title = "Interrupt Resume", author = "W11",
            chapterCount = total, contentSha256 = "sha-$bookId", parserVersion = 4,
        )
        val spine = (0 until total).map { SpineItem(it, "s$it", "ch$it.xhtml", "application/xhtml+xml") }
        val titles = spine.indices.associateWith { "Ch ${it + 1}" }
        try {
            val cancelFirst = AtomicBoolean(false)
            val partial = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase,
                bookId = bookId,
                contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion,
                totalChapters = total,
                cancelled = cancelFirst,
                loadChapterBlocks = { ch ->
                    listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Розділ $ch містить маркер Маячок у тексті."))
                },
                onProgress = { prog ->
                    if (prog.indexedChapters >= BookSearchIndex.BATCH_CHAPTERS) {
                        cancelFirst.set(true)
                    }
                },
            )
            check(!partial.complete && partial.indexedChapters == BookSearchIndex.BATCH_CHAPTERS) {
                "Expected partial stop at ${BookSearchIndex.BATCH_CHAPTERS}, got $partial"
            }

            // Reopen with fresh cancelled flag -> must resume cleanly from 50 to 120 with zero duplicate rows
            val resumed = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase,
                bookId = bookId,
                contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion,
                totalChapters = total,
                cancelled = AtomicBoolean(false),
                loadChapterBlocks = { ch ->
                    check(ch >= BookSearchIndex.BATCH_CHAPTERS) {
                        "Resume re-parsed already committed chapter $ch"
                    }
                    listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Розділ $ch містить маркер Маячок у тексті."))
                },
            )
            check(resumed.complete && resumed.indexedChapters == total && resumed.error == null) {
                "Expected clean resume to $total, got $resumed"
            }
            var rowCount = 0
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM book_search_blocks WHERE book_id=?", arrayOf(bookId)).use {
                if (it.moveToFirst()) rowCount = it.getInt(0)
            }
            check(rowCount == total) { "Expected exactly $total rows without duplicates, got $rowCount" }
            val allHits = BookSearchIndex.search(db.readableDatabase, book, spine, titles, "Маячок", true, limit = 200, offset = 0)
            check(allHits.size == total) { "Expected $total hits after resume, got ${allHits.size}" }
            Log.i(TAG, "W11_INTERRUPT_RESUME_PASS rows=$rowCount hits=${allHits.size}")
        } finally {
            BookSearchIndex.clearBook(db.writableDatabase, bookId)
            db.close()
        }
    }

    fun verifiesDamagedEpubEmptyAndMissingChapters(context: Context, externalEpubPath: String? = null) {
        val db = BookDatabase(context)
        val bookId = "test-damaged-${System.nanoTime()}"
        val tempFile = File(context.cacheDir, "$bookId.epub")
        val epubFile = if (!externalEpubPath.isNullOrBlank() && File(externalEpubPath).exists()) {
            File(externalEpubPath)
        } else {
            ZipOutputStream(FileOutputStream(tempFile)).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED; size = mimeBytes.size.toLong(); compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                })
                zos.write(mimeBytes); zos.closeEntry()
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/package.opf"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Damaged Fixture</dc:title><dc:creator>W08</dc:creator></metadata><manifest><item id="c0" href="ch1_ok.xhtml" media-type="application/xhtml+xml"/><item id="c1" href="ch2_empty.xhtml" media-type="application/xhtml+xml"/><item id="c2" href="ch3_missing.xhtml" media-type="application/xhtml+xml"/><item id="c3" href="ch4_ok.xhtml" media-type="application/xhtml+xml"/><item id="c4" href="ch5_ok.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c0"/><itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/><itemref idref="c4"/></spine></package>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch1_ok.xhtml"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Контрольний компас і baseline beacon.</p></body></html>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch2_empty.xhtml"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body></body></html>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch4_ok.xhtml"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Резервний формат тексту.</p></body></html>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch5_ok.xhtml"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Фінальний маяк після відсутнього розділу.</p></body></html>""".toByteArray())
                zos.closeEntry()
            }
            tempFile
        }
        try {
            val parsed = EpubStreamingParser.parsePackage(epubFile)
            check(parsed.spine.size == 5) { "Expected 5 spine items in damaged EPUB, got ${parsed.spine.size}" }
            val book = BookRecord(
                id = bookId, fileName = epubFile.name, title = parsed.title, author = parsed.author,
                chapterCount = parsed.spine.size, contentSha256 = "sha-dmg-$bookId", parserVersion = 4,
            )
            val titles = parsed.spine.indices.associateWith { "Ch ${it + 1}" }
            ZipFile(epubFile).use { zip ->
                val prog = BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase, bookId = bookId, contentSha256 = book.contentSha256,
                    parserVersion = book.parserVersion, totalChapters = parsed.spine.size,
                    cancelled = AtomicBoolean(false),
                    loadChapterBlocks = { idx ->
                        val chapter = EpubStreamingParser.parseChapterWithAnchors(zip, parsed.spine[idx])
                        if (chapter.missingResource) throw MissingChapterResourceException(idx)
                        chapter.blocks
                    },
                )
                check(!prog.complete && prog.indexedChapters == 5 && prog.missingChapters == 1 && prog.error == "missing_chapters:1") {
                    "Expected incomplete missing_chapters:1, got $prog"
                }
                fun blockRowCount(spineIdx: Int? = null): Int {
                    val sql = if (spineIdx == null) {
                        "SELECT COUNT(*) FROM book_search_blocks WHERE book_id=?"
                    } else {
                        "SELECT COUNT(*) FROM book_search_blocks WHERE book_id=? AND spine_idx=?"
                    }
                    val args = if (spineIdx == null) arrayOf(bookId) else arrayOf(bookId, spineIdx.toString())
                    return db.readableDatabase.rawQuery(sql, args).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    }
                }
                val rowsBeforeReopen = blockRowCount()
                check(rowsBeforeReopen > 0 && blockRowCount(1) == 0 && blockRowCount(2) == 0) {
                    "Expected indexed non-empty chapters with 0 rows for empty ch1 and missing ch2, got total=$rowsBeforeReopen"
                }

                // Reopen must report missing_chapters:1 without re-parsing scanned chapters or duplicating rows
                val reopen = BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase, bookId = bookId, contentSha256 = book.contentSha256,
                    parserVersion = book.parserVersion, totalChapters = parsed.spine.size,
                    cancelled = AtomicBoolean(false),
                    loadChapterBlocks = { error("Should not re-parse already scanned chapters") },
                )
                check(!reopen.complete && reopen.indexedChapters == 5 && reopen.missingChapters == 1 && reopen.error == "missing_chapters:1") {
                    "Expected missing_chapters:1 on reopen, got $reopen"
                }
                val rowsAfterReopen = blockRowCount()
                check(rowsAfterReopen == rowsBeforeReopen) {
                    "Expected zero duplicate rows on reopen ($rowsBeforeReopen), got $rowsAfterReopen"
                }
            }
            val compassHits = BookSearchIndex.search(db.readableDatabase, book, parsed.spine, titles, "компас", true)
            val mayakHits = BookSearchIndex.search(db.readableDatabase, book, parsed.spine, titles, "маяк", true)
            check(compassHits.size == 1 && compassHits[0].spineIndex == 0) { "Expected компас in ch0, got $compassHits" }
            check(mayakHits.size == 1 && mayakHits[0].spineIndex == 4) { "Expected маяк in ch4, got $mayakHits" }
            Log.i(TAG, "W11_DAMAGED_EPUB_PASS source=${epubFile.name} missingChapters=1 compassHits=${compassHits.size} mayakHits=${mayakHits.size}")
        } finally {
            BookSearchIndex.clearBook(db.writableDatabase, bookId)
            db.close()
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun benchmarksLargePublicationOnAvd(instrumentation: Instrumentation, epubPath: String, runs: Int = 3) {
        val context = instrumentation.targetContext
        val epubFile = File(epubPath)
        check(epubFile.exists()) { "Missing benchmark EPUB at $epubPath" }
        val fixtureBytes = epubFile.length()

        fun sampleMemory(): Triple<Double, Double, Double> {
            val rt = Runtime.getRuntime()
            val dalvikMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
            val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
            val mi = Debug.MemoryInfo()
            Debug.getMemoryInfo(mi)
            val pssMb = mi.totalPss / 1024.0
            return Triple(dalvikMb, nativeMb, pssMb)
        }

        val db = BookDatabase(context)
        try {
            for (run in 1..runs) {
                // --- COLD RUN ---
                System.gc()
                val tImport0 = System.nanoTime()
                val book = db.importAcquiredEpub(epubFile.inputStream(), epubFile.name)
                val coldImportMs = (System.nanoTime() - tImport0) / 1_000_000L

                val spine = db.getAllSpineHrefs(book.id).mapIndexed { idx, href -> SpineItem(idx, "s$idx", href, "application/xhtml+xml") }
                val titles = db.queryToc(book.id).associate { it.spineIndex to it.title }
                val storedFile = db.getBookFile(book)

                // Cold open + first visible chapter
                val tOpen0 = System.nanoTime()
                val intent = Intent(context, ReaderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val activity = instrumentation.startActivitySync(intent) as ReaderActivity
                check(waitUntil(15_000L) {
                    var ok = false
                    instrumentation.runOnMainSync { ok = activity.isChapterCommittedForTest(0) }
                    ok
                }) { "ReaderActivity did not commit ch0 on cold open" }
                val coldOpenFirstChapterMs = (System.nanoTime() - tOpen0) / 1_000_000L

                // Cold index -> searchable state
                val tIdx0 = System.nanoTime()
                ZipFile(storedFile).use { zip ->
                    val prog = BookSearchIndex.indexBookIncremental(
                        db = db.writableDatabase, bookId = book.id, contentSha256 = book.contentSha256,
                        parserVersion = book.parserVersion, totalChapters = spine.size,
                        cancelled = AtomicBoolean(false),
                        loadChapterBlocks = { idx -> EpubStreamingParser.parseChapterBlocks(zip, spine[idx]) },
                    )
                    check(prog.complete && prog.indexedChapters == spine.size) { "Cold index incomplete: $prog" }
                }
                val coldIndexMs = (System.nanoTime() - tIdx0) / 1_000_000L

                // Cold query (Маячок + стовідсоткова page1 + Load more)
                val tQ0 = System.nanoTime()
                val mayakPage = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "Маячок", true, 40, 0L, -1)
                val coldQueryMayakMs = (System.nanoTime() - tQ0) / 1_000_000L
                check(mayakPage.hits.size == 2 && mayakPage.hits.last().spineIndex == 5999) {
                    "Expected 2 Маячок hits ending at ch5999, got ${mayakPage.hits.size}"
                }

                val tQ1 = System.nanoTime()
                val stoP1 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "стовідсоткова", true, 40, 0L, -1)
                val coldQueryPage1Ms = (System.nanoTime() - tQ1) / 1_000_000L
                val tQ2 = System.nanoTime()
                val stoP2 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "стовідсоткова", true, 40, stoP1.nextCursorRowId, stoP1.nextCursorCharOffset)
                val coldQueryLoadMoreMs = (System.nanoTime() - tQ2) / 1_000_000L
                check(stoP1.hits.size == 40 && stoP1.hasMore && stoP2.hits.size == 9 && !stoP2.hasMore) {
                    "Expected 40+9 стовідсоткова hits, got ${stoP1.hits.size}+${stoP2.hits.size}"
                }

                // Jump to ch5999
                val targetHit = mayakPage.hits.last()
                val tJump0 = System.nanoTime()
                instrumentation.runOnMainSync { activity.jumpToSearchHitForTest(targetHit) }
                check(waitUntil(10_000L) {
                    var ok = false
                    instrumentation.runOnMainSync { ok = activity.isChapterCommittedForTest(5999) }
                    ok
                }) { "Jump to ch5999 did not commit" }
                val coldJumpMs = (System.nanoTime() - tJump0) / 1_000_000L

                // Sustained scroll across 35 blocks on ReaderActivity ListView
                val tScroll0 = System.nanoTime()
                for (step in 1..35) {
                    instrumentation.runOnMainSync {
                        activity.getBlocksListViewForTest().setSelectionFromTop(step, 0)
                    }
                    instrumentation.waitForIdleSync()
                }
                val coldScrollMs = (System.nanoTime() - tScroll0) / 1_000_000L
                val (coldDalvikMb, coldNativeMb, coldPssMb) = sampleMemory()
                activity.finish()
                instrumentation.waitForIdleSync()

                // --- WARM RUN (book already imported & indexed; reopen ReaderActivity) ---
                val tWarmImport0 = System.nanoTime()
                val warmBook = db.importAcquiredEpub(epubFile.inputStream(), epubFile.name)
                val warmImportMs = (System.nanoTime() - tWarmImport0) / 1_000_000L
                check(warmBook.id == book.id) { "Warm re-import did not deduplicate by SHA-256" }

                val tWarmOpen0 = System.nanoTime()
                val warmIntent = Intent(context, ReaderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val warmActivity = instrumentation.startActivitySync(warmIntent) as ReaderActivity
                check(waitUntil(15_000L) {
                    var ok = false
                    instrumentation.runOnMainSync { ok = warmActivity.isChapterCommittedForTest(5999) || warmActivity.isChapterCommittedForTest(0) }
                    ok
                }) { "ReaderActivity did not commit on warm open" }
                val warmOpenFirstChapterMs = (System.nanoTime() - tWarmOpen0) / 1_000_000L

                val tWarmIdx0 = System.nanoTime()
                val warmProg = BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase, bookId = book.id, contentSha256 = book.contentSha256,
                    parserVersion = book.parserVersion, totalChapters = spine.size,
                    cancelled = AtomicBoolean(false),
                    loadChapterBlocks = { error("Warm index must not re-parse chapters") },
                )
                val warmIndexMs = (System.nanoTime() - tWarmIdx0) / 1_000_000L
                check(warmProg.complete)

                val tWQ0 = System.nanoTime()
                val wMayak = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "Маячок", true, 40, 0L, -1)
                val warmQueryMayakMs = (System.nanoTime() - tWQ0) / 1_000_000L
                val tWQ1 = System.nanoTime()
                val wStoP1 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "стовідсоткова", true, 40, 0L, -1)
                val warmQueryPage1Ms = (System.nanoTime() - tWQ1) / 1_000_000L
                val tWQ2 = System.nanoTime()
                val wStoP2 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, titles, "стовідсоткова", true, 40, wStoP1.nextCursorRowId, wStoP1.nextCursorCharOffset)
                val warmQueryLoadMoreMs = (System.nanoTime() - tWQ2) / 1_000_000L
                check(wMayak.hits.size == 2 && wStoP1.hits.size == 40 && wStoP2.hits.size == 9)

                // Jump to ch3000 (different chapter from ch5999)
                val midHit = wMayak.hits.first()
                val tWJump0 = System.nanoTime()
                instrumentation.runOnMainSync { warmActivity.jumpToSearchHitForTest(midHit) }
                check(waitUntil(10_000L) {
                    var ok = false
                    instrumentation.runOnMainSync { ok = warmActivity.isChapterCommittedForTest(3000) }
                    ok
                }) { "Warm jump to ch3000 did not commit" }
                val warmJumpMs = (System.nanoTime() - tWJump0) / 1_000_000L

                // Jump to ch5999 (44 blocks) and sustained scroll 35 blocks
                val tailHit = wMayak.hits.last()
                instrumentation.runOnMainSync { warmActivity.jumpToSearchHitForTest(tailHit) }
                check(waitUntil(10_000L) {
                    var ok = false
                    instrumentation.runOnMainSync { ok = warmActivity.isChapterCommittedForTest(5999) }
                    ok
                })
                val tWScroll0 = System.nanoTime()
                for (step in 1..35) {
                    instrumentation.runOnMainSync {
                        warmActivity.getBlocksListViewForTest().setSelectionFromTop(step, 0)
                    }
                    instrumentation.waitForIdleSync()
                }
                val warmScrollMs = (System.nanoTime() - tWScroll0) / 1_000_000L
                val (warmDalvikMb, warmNativeMb, warmPssMb) = sampleMemory()
                warmActivity.finish()
                instrumentation.waitForIdleSync()

                Log.i(
                    TAG,
                    "W11_BENCH_JSON: {" +
                        "\"run\":$run,\"chapters\":${spine.size},\"fixtureBytes\":$fixtureBytes," +
                        "\"cold\":{\"importMs\":$coldImportMs,\"openFirstVisibleMs\":$coldOpenFirstChapterMs,\"indexMs\":$coldIndexMs," +
                        "\"queryMayakMs\":$coldQueryMayakMs,\"queryPage1Ms\":$coldQueryPage1Ms,\"queryLoadMoreMs\":$coldQueryLoadMoreMs," +
                        "\"jumpMs\":$coldJumpMs,\"sustainedScrollMs\":$coldScrollMs," +
                        "\"dalvikHeapMb\":${"%.2f".format(java.util.Locale.US, coldDalvikMb)}," +
                        "\"nativeHeapMb\":${"%.2f".format(java.util.Locale.US, coldNativeMb)}," +
                        "\"totalPssMb\":${"%.2f".format(java.util.Locale.US, coldPssMb)}}," +
                        "\"warm\":{\"importMs\":$warmImportMs,\"openFirstVisibleMs\":$warmOpenFirstChapterMs,\"indexMs\":$warmIndexMs," +
                        "\"queryMayakMs\":$warmQueryMayakMs,\"queryPage1Ms\":$warmQueryPage1Ms,\"queryLoadMoreMs\":$warmQueryLoadMoreMs," +
                        "\"jumpMs\":$warmJumpMs,\"sustainedScrollMs\":$warmScrollMs," +
                        "\"dalvikHeapMb\":${"%.2f".format(java.util.Locale.US, warmDalvikMb)}," +
                        "\"nativeHeapMb\":${"%.2f".format(java.util.Locale.US, warmNativeMb)}," +
                        "\"totalPssMb\":${"%.2f".format(java.util.Locale.US, warmPssMb)}}" +
                        "}",
                )

                // Clean up book before next cold run
                db.deleteBooks(listOf(book.id))
            }
        } finally {
            db.close()
        }
    }

    /**
     * F10 (HolosReader #188): 6,000-chapter sustained scroll, FrameMetrics p50/p95 without & with
     * active narration, memory (Dalvik/Native/PSS), and scroll/reflow (font size + rotation) anchor survival.
     */
    fun benchmarksSixThousandChapterSustainedScrollAndReflowOnAvd(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val prefs = ReaderPreferences(context)
        val savedFontSize = prefs.fontSizeSp
        val savedAudioMode = prefs.audioPlaybackMode
        val serverSettings = ReaderServerSettings(context)
        val savedNarrationEndpoint = serverSettings.forNarration()
        val db = BookDatabase(context)
        val bookIdTag = "f10-6k-${System.nanoTime()}"
        val epubFile = File(context.cacheDir, "$bookIdTag.epub")
        val chapterCount = 6000
        val startedAtEpochMs = System.currentTimeMillis()
        val timestampUtc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(startedAtEpochMs))
        var activity: ReaderActivity? = null
        var warmActivity: ReaderActivity? = null
        var savedOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        var importedBook: BookRecord? = null
        var tmpWavFile: File? = null
        val seededWavs = mutableListOf<File>()
        val frameThread = HandlerThread("F10FrameMetrics").apply { start() }
        val frameHandler = Handler(frameThread.looper)

        fun descendants(root: View): Sequence<View> = sequence {
            yield(root)
            if (root is ViewGroup) {
                for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
            }
        }

        fun visibleAnchor(act: ReaderActivity): Pair<Int, String> {
            var pos = -1
            var text = ""
            instrumentation.runOnMainSync {
                val list = act.getBlocksListViewForTest()
                val firstPos = list.firstVisiblePosition
                val childCount = list.childCount
                var pickedChildIndex = 0
                for (i in 0 until childCount) {
                    val c = list.getChildAt(i)
                    if (c != null && c.bottom > list.paddingTop) {
                        pickedChildIndex = i
                        break
                    }
                }
                pos = if (childCount > 0) firstPos + pickedChildIndex else firstPos
                val child = list.getChildAt(pickedChildIndex)
                if (child != null) {
                    text = descendants(child)
                        .filterIsInstance<TextView>()
                        .joinToString(" ") { it.text.toString() }
                        .trim()
                }
            }
            return pos to text
        }

        fun queryDisplayRefreshRateHz(act: ReaderActivity): Float {
            var rate = 0f
            instrumentation.runOnMainSync {
                val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    act.display
                } else {
                    @Suppress("DEPRECATION")
                    act.windowManager.defaultDisplay
                }
                rate = display?.refreshRate ?: 0f
            }
            check(rate > 0f && rate.isFinite()) { "Unable to read valid Display.refreshRate: $rate" }
            return rate
        }

        fun sampleMemory(): Triple<Double, Double, Double> {
            val rt = Runtime.getRuntime()
            val dalvikMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
            val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
            val mi = Debug.MemoryInfo()
            Debug.getMemoryInfo(mi)
            val pssMb = mi.totalPss / 1024.0
            return Triple(dalvikMb, nativeMb, pssMb)
        }

        fun percentileMs(sortedNs: List<Long>, pct: Double): Double {
            require(sortedNs.isNotEmpty()) { "Cannot compute percentile on empty FrameMetrics sample set" }
            val rank = ceil(pct * sortedNs.size).toInt().coerceIn(1, sortedNs.size) - 1
            return sortedNs[rank] / 1_000_000.0
        }

        fun measureSustainedScroll(
            act: ReaderActivity,
            label: String,
            displayRefreshRateHz: Float,
            steps: Int = 48,
            warmupSteps: Int = 6,
        ): Map<String, Any> {
            // Warm up ListView recycling, text layout, and RenderThread before attaching FrameMetrics capture.
            instrumentation.runOnMainSync {
                val lv = act.getBlocksListViewForTest()
                lv.setSelectionFromTop(0, -lv.paddingTop)
            }
            instrumentation.waitForIdleSync()
            for (w in 0 until warmupSteps) {
                instrumentation.runOnMainSync {
                    val lv = act.getBlocksListViewForTest()
                    val delta = (lv.height * 0.30f).toInt().coerceAtLeast(160) * (if (w < warmupSteps / 2) 1 else -1)
                    lv.smoothScrollBy(delta, 90)
                }
                SystemClock.sleep(105L)
            }
            instrumentation.runOnMainSync {
                val lv = act.getBlocksListViewForTest()
                lv.setSelectionFromTop(0, -lv.paddingTop)
            }
            instrumentation.waitForIdleSync()

            val durationsNs = java.util.Collections.synchronizedList(ArrayList<Long>(512))
            val droppedReports = AtomicInteger(0)
            val listener = Window.OnFrameMetricsAvailableListener { _, frameMetrics, dropCountSinceLastInvocation ->
                if (dropCountSinceLastInvocation > 0) {
                    droppedReports.addAndGet(dropCountSinceLastInvocation)
                }
                val totalNs = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)
                if (totalNs > 0L) durationsNs.add(totalNs)
            }

            var listenerAttached = false
            val captureStartEpochMs: Long
            val captureEndEpochMs: Long
            val intervalMs: Long
            try {
                instrumentation.runOnMainSync {
                    act.window.addOnFrameMetricsAvailableListener(listener, frameHandler)
                    listenerAttached = true
                }
                instrumentation.waitForIdleSync()
                durationsNs.clear()
                droppedReports.set(0)

                captureStartEpochMs = System.currentTimeMillis()
                val t0 = SystemClock.elapsedRealtime()
                for (step in 0 until steps) {
                    val down = (step / 12) % 2 == 0
                    instrumentation.runOnMainSync {
                        val lv = act.getBlocksListViewForTest()
                        val delta = (lv.height * 0.35f).toInt().coerceAtLeast(180) * (if (down) 1 else -1)
                        lv.smoothScrollBy(delta, 110)
                    }
                    SystemClock.sleep(125L)
                }
                instrumentation.waitForIdleSync()
                intervalMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                captureEndEpochMs = System.currentTimeMillis()
            } finally {
                if (listenerAttached) {
                    runCatching {
                        instrumentation.runOnMainSync {
                            act.window.removeOnFrameMetricsAvailableListener(listener)
                        }
                    }
                }
            }

            // Flush any already-queued FrameMetrics callbacks on frameHandler before snapshotting.
            val drainLatch = CountDownLatch(1)
            if (frameHandler.post { drainLatch.countDown() }) {
                drainLatch.await(1_000L, TimeUnit.MILLISECONDS)
            }

            val snapshot = synchronized(durationsNs) { durationsNs.toList() }.sorted()
            check(snapshot.isNotEmpty()) {
                "Expected non-empty FrameMetrics sample set during sustained scroll ($label)"
            }
            val displayFrameBudgetMs = 1000.0 / displayRefreshRateHz.toDouble()
            val displayFrameBudgetNs = (1_000_000_000.0 / displayRefreshRateHz.toDouble()).toLong()
            val framesOverDisplayBudget = snapshot.count { it > displayFrameBudgetNs }
            val framesOver16_67msBucket = snapshot.count { it > 16_666_667L }
            val p50 = percentileMs(snapshot, 0.50)
            val p95 = percentileMs(snapshot, 0.95)
            val max = snapshot.last() / 1_000_000.0
            return mapOf(
                "sampleCount" to snapshot.size,
                "droppedReports" to droppedReports.get(),
                "warmupSteps" to warmupSteps,
                "samplingIntervalMs" to intervalMs,
                "captureStartEpochMs" to captureStartEpochMs,
                "captureEndEpochMs" to captureEndEpochMs,
                "displayRefreshRateHz" to displayRefreshRateHz.toDouble(),
                "displayFrameBudgetMs" to displayFrameBudgetMs,
                "p50Ms" to p50,
                "p95Ms" to p95,
                "maxMs" to max,
                "framesOverDisplayBudget" to framesOverDisplayBudget,
                "framesOver16_67msBucket" to framesOver16_67msBucket,
            )
        }

        try {
            prefs.fontSizeSp = 18f
            prefs.audioPlaybackMode = AudioPlaybackMode.SYNTHESIZED_TTS
            serverSettings.disableNarration()

            // Build deterministic 6,000-chapter EPUB with 60-paragraph scroll bodies at ch0, ch2999, ch5999
            val tBuild0 = System.nanoTime()
            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                })
                zos.write(mimeBytes)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()

                val manifest = StringBuilder(chapterCount * 76)
                val spineXml = StringBuilder(chapterCount * 28)
                for (i in 0 until chapterCount) {
                    manifest.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""")
                    spineXml.append("""<itemref idref="c$i"/>""")
                }
                zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
                zos.write("""<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>F10 6000-Chapter Scroll Bench</dc:title><dc:creator>HolosScale</dc:creator></metadata><manifest>$manifest</manifest><spine>$spineXml</spine></package>""".toByteArray())
                zos.closeEntry()

                for (i in 0 until chapterCount) {
                    zos.putNextEntry(ZipEntry("OEBPS/c$i.xhtml"))
                    val body = if (i == 0 || i == 2999 || i == 5999) {
                        val sb = StringBuilder("<h1>Розділ ${i + 1}</h1>")
                        for (p in 1..60) {
                            sb.append("<p>Розділ ${i + 1} абзац $p: довгий рядок українського тексту для перевірки плавного прокручування, збереження позиції та перерахунку верстки на шість тисяч розділів.</p>")
                        }
                        sb.toString()
                    } else {
                        "<p>Розділ ${i + 1}: короткий абзац для масштабу шість тисяч розділів.</p>"
                    }
                    zos.write("<?xml version=\"1.0\" encoding=\"utf-8\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><body>$body</body></html>".toByteArray())
                    zos.closeEntry()
                }
            }
            val fixtureBuildMs = (System.nanoTime() - tBuild0) / 1_000_000L
            val datasetBytes = epubFile.length()
            val digest = MessageDigest.getInstance("SHA-256")
            epubFile.inputStream().use { ins ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val datasetSha256 = digest.digest().joinToString("") { "%02x".format(it) }

            // Cold import
            System.gc()
            val tImp0 = System.nanoTime()
            val book = db.importAcquiredEpub(epubFile.inputStream(), epubFile.name)
            importedBook = book
            val coldImportMs = (System.nanoTime() - tImp0) / 1_000_000L
            check(book.chapterCount == chapterCount) { "Expected $chapterCount chapters, got ${book.chapterCount}" }

            // Cold open ReaderActivity
            val tOpen0 = System.nanoTime()
            val intent = Intent(context, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val act = instrumentation.startActivitySync(intent) as ReaderActivity
            activity = act
            instrumentation.runOnMainSync { savedOrientation = act.requestedOrientation }
            check(waitUntil(15_000L) {
                var ok = false
                instrumentation.runOnMainSync { ok = act.isChapterCommittedForTest(0) }
                ok
            }) { "ReaderActivity did not commit ch0 on cold open" }
            val coldOpenMs = (System.nanoTime() - tOpen0) / 1_000_000L
            val displayRefreshRateHz = queryDisplayRefreshRateHz(act)
            val displayFrameBudgetMs = 1000.0 / displayRefreshRateHz.toDouble()

            // Jump to ch5999
            val tJump0 = System.nanoTime()
            instrumentation.runOnMainSync { act.jumpToChapterForTesting(5999) }
            check(waitUntil(10_000L) {
                var ok = false
                instrumentation.runOnMainSync { ok = act.isChapterCommittedForTest(5999) }
                ok
            }) { "ReaderActivity did not commit ch5999" }
            val jumpCh5999Ms = (System.nanoTime() - tJump0) / 1_000_000L

            // 1) Sustained scroll WITHOUT narration
            val noNarration = measureSustainedScroll(act, "withoutNarration", displayRefreshRateHz, steps = 48)
            val (noNarDalvikMb, noNarNativeMb, noNarPssMb) = sampleMemory()

            // 2) Seed offline WAV for ch5999 and run sustained scroll WITH active narration
            lateinit var speakableIds: List<Int>
            instrumentation.runOnMainSync {
                speakableIds = NarrationPlan.spokenBlockIds(act.currentBlocksForTest())
            }
            check(speakableIds.size >= 10) { "Expected >=10 speakable blocks in ch5999, got ${speakableIds.size}" }
            val sampleRate = 16_000
            val samplesPerBlock = 8_000 // 0.5s per block -> ~30s total audio
            val targetWav = TtsPlaybackController.offlineChapterFile(context, book.id, 5999, prefs)
            targetWav.parentFile?.mkdirs()
            val tmpWav = File(targetWav.path + ".part")
            tmpWavFile = tmpWav
            val dataBytes = speakableIds.size.toLong() * samplesPerBlock.toLong() * 2L
            val entries = mutableListOf<OfflineAudioCache.BlockEntry>()
            FileOutputStream(tmpWav).use { fos ->
                val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray(Charsets.US_ASCII))
                    putInt((36L + dataBytes).toInt())
                    put("WAVE".toByteArray(Charsets.US_ASCII))
                    put("fmt ".toByteArray(Charsets.US_ASCII))
                    putInt(16); putShort(1); putShort(1); putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
                    put("data".toByteArray(Charsets.US_ASCII)); putInt(dataBytes.toInt())
                }
                fos.write(hdr.array())
                val blkBytes = ByteArray(samplesPerBlock * 2)
                val bb = ByteBuffer.wrap(blkBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (s in 0 until samplesPerBlock) {
                    bb.putShort((sin(2.0 * PI * 220.0 * s / sampleRate) * 1800.0).toInt().toShort())
                }
                var offset = 0L
                for (blkId in speakableIds) {
                    entries.add(OfflineAudioCache.BlockEntry(blkId, offset, samplesPerBlock.toLong()))
                    fos.write(blkBytes)
                    offset += samplesPerBlock.toLong()
                }
            }
            OfflineAudioCache.publishAtomically(tmpWav, entries, sampleRate, dataBytes, targetWav)
            tmpWavFile = null
            seededWavs.add(targetWav)

            instrumentation.runOnMainSync { act.startPlaybackForTest(0) }
            var lastDiagSnap: ReaderActivity.GestureDiagnosticSnapshot? = null
            check(waitUntil(10_000L) {
                var ok = false
                instrumentation.runOnMainSync {
                    val s = act.captureGestureDiagnosticSnapshot()
                    lastDiagSnap = s
                    ok = s.isPlaying && !s.isPaused && s.consumedFrames >= 1_600L
                }
                ok
            }) { "Active narration did not start in ch5999: $lastDiagSnap" }

            var framesBeforeScroll = 0L
            var activeBlockBeforeScroll = -1
            instrumentation.runOnMainSync {
                val s = act.captureGestureDiagnosticSnapshot()
                framesBeforeScroll = s.consumedFrames
                activeBlockBeforeScroll = s.activeBlockIndex
            }
            val withNarration = measureSustainedScroll(act, "withNarration", displayRefreshRateHz, steps = 48)
            var framesAfterScroll = 0L
            var activeBlockAfterScroll = -1
            var stillPlaying = false
            instrumentation.runOnMainSync {
                val s = act.captureGestureDiagnosticSnapshot()
                framesAfterScroll = s.consumedFrames
                activeBlockAfterScroll = s.activeBlockIndex
                stillPlaying = s.isPlaying && !s.isPaused
                act.stopPlaybackForTest()
            }
            val narrationHeadDeltaFrames = framesAfterScroll - framesBeforeScroll
            check(stillPlaying && narrationHeadDeltaFrames > 0L) {
                "Narration head did not advance across sustained scroll (stillPlaying=$stillPlaying, " +
                    "frames=$framesBeforeScroll->$framesAfterScroll, delta=$narrationHeadDeltaFrames, " +
                    "activeBlock=$activeBlockBeforeScroll->$activeBlockAfterScroll)"
            }
            val (narDalvikMb, narNativeMb, narPssMb) = sampleMemory()

            // 3) Scroll / reflow anchor survival round trip (font size 18 -> 26 -> 18 + landscape -> portrait)
            val targetAnchorBlock = 20
            val expectedAnchorMarker = "Розділ 6000 абзац $targetAnchorBlock:"
            instrumentation.runOnMainSync {
                val lv = act.getBlocksListViewForTest()
                lv.setSelectionFromTop(targetAnchorBlock, -lv.paddingTop)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(150L)
            val (anchorPosInitial, anchorTextInitial) = visibleAnchor(act)
            check(anchorPosInitial == targetAnchorBlock && anchorTextInitial.contains(expectedAnchorMarker)) {
                "Initial anchor mismatch: pos=$anchorPosInitial (expected $targetAnchorBlock), text='${anchorTextInitial.take(60)}'"
            }

            // Font size reflow round trip via user-facing committed font-size path
            instrumentation.runOnMainSync { act.setFontSizeForTest(26f) }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200L)
            val (anchorPosFontUp, anchorTextFontUp) = visibleAnchor(act)
            check(anchorPosFontUp == anchorPosInitial && anchorTextFontUp == anchorTextInitial) {
                "Content anchor drifted after font-size 18->26 reflow: pos $anchorPosInitial->$anchorPosFontUp, " +
                    "text '${anchorTextInitial.take(40)}'->'${anchorTextFontUp.take(40)}'"
            }
            instrumentation.runOnMainSync { act.setFontSizeForTest(18f) }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200L)
            val (anchorPosFontBack, anchorTextFontBack) = visibleAnchor(act)
            check(anchorPosFontBack == anchorPosInitial && anchorTextFontBack == anchorTextInitial) {
                "Content anchor drifted after font-size 26->18 round trip: pos $anchorPosInitial->$anchorPosFontBack, " +
                    "text '${anchorTextInitial.take(40)}'->'${anchorTextFontBack.take(40)}'"
            }

            // Orientation rotation round trip
            instrumentation.runOnMainSync { act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            check(waitUntil(8_000L) {
                var landscape = false
                instrumentation.runOnMainSync {
                    val lv = act.getBlocksListViewForTest()
                    landscape = lv.width > lv.height && lv.width > 400
                }
                landscape
            }) { "Activity did not rotate to landscape" }
            SystemClock.sleep(200L)
            val (anchorPosLandscape, anchorTextLandscape) = visibleAnchor(act)
            check(anchorPosLandscape == anchorPosInitial && anchorTextLandscape == anchorTextInitial) {
                "Content anchor drifted after portrait->landscape rotation: pos $anchorPosInitial->$anchorPosLandscape, " +
                    "text '${anchorTextInitial.take(40)}'->'${anchorTextLandscape.take(40)}'"
            }

            instrumentation.runOnMainSync { act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            check(waitUntil(8_000L) {
                var portrait = false
                instrumentation.runOnMainSync {
                    val lv = act.getBlocksListViewForTest()
                    portrait = lv.height > lv.width && lv.height > 400
                }
                portrait
            }) { "Activity did not rotate back to portrait" }
            SystemClock.sleep(200L)
            val (anchorPosPortraitBack, anchorTextFinal) = visibleAnchor(act)
            check(anchorPosPortraitBack == anchorPosInitial && anchorTextFinal == anchorTextInitial) {
                "Content anchor drifted after landscape->portrait round trip: pos $anchorPosInitial->$anchorPosPortraitBack, " +
                    "text '${anchorTextInitial.take(40)}'->'${anchorTextFinal.take(40)}'"
            }

            // 4) Warm reopen: require ch5999 and the same content anchor after reopen
            instrumentation.runOnMainSync { act.finish() }
            check(waitUntil(8_000L) {
                val saved = db.getBookForReader(book.id)
                act.isDestroyed && saved?.lastChapterIndex == 5999 && saved.lastBlockIndex == anchorPosInitial
            }) {
                val saved = db.getBookForReader(book.id)
                "ReaderActivity did not finish & persist ch5999 block $anchorPosInitial before reopen: " +
                    "destroyed=${act.isDestroyed}, savedCh=${saved?.lastChapterIndex}, savedBlock=${saved?.lastBlockIndex}"
            }
            activity = null

            val tWarm0 = System.nanoTime()
            val warmIntent = Intent(context, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val wAct = instrumentation.startActivitySync(warmIntent) as ReaderActivity
            warmActivity = wAct
            check(waitUntil(15_000L) {
                var ok = false
                instrumentation.runOnMainSync { ok = wAct.isChapterCommittedForTest(5999) }
                ok
            }) { "Warm reopen did not restore ch5999" }
            check(waitUntil(5_000L) {
                val (pos, txt) = visibleAnchor(wAct)
                pos == anchorPosInitial && txt == anchorTextInitial
            }) {
                val (pos, txt) = visibleAnchor(wAct)
                "Warm reopen did not restore content anchor: pos $anchorPosInitial->$pos, " +
                    "text '${anchorTextInitial.take(40)}'->'${txt.take(40)}'"
            }
            val warmOpenMs = (System.nanoTime() - tWarm0) / 1_000_000L
            val (warmPos, warmAnchorText) = visibleAnchor(wAct)
            val finishedAtEpochMs = System.currentTimeMillis()

            val fmt = Locale.US
            Log.i(
                TAG,
                "F10_6K_BENCH_JSON: {" +
                    "\"timestampUtc\":\"$timestampUtc\",\"startedAtEpochMs\":$startedAtEpochMs,\"finishedAtEpochMs\":$finishedAtEpochMs," +
                    "\"chapters\":$chapterCount,\"datasetBytes\":$datasetBytes,\"datasetSha256\":\"$datasetSha256\"," +
                    "\"displayRefreshRateHz\":${"%.2f".format(fmt, displayRefreshRateHz)}," +
                    "\"displayFrameBudgetMs\":${"%.2f".format(fmt, displayFrameBudgetMs)}," +
                    "\"fixtureBuildMs\":$fixtureBuildMs,\"coldImportMs\":$coldImportMs,\"coldOpenMs\":$coldOpenMs," +
                    "\"jumpCh5999Ms\":$jumpCh5999Ms,\"warmOpenMs\":$warmOpenMs,\"warmRestoredPos\":$warmPos," +
                    "\"withoutNarration\":{" +
                    "\"sampleCount\":${noNarration["sampleCount"]},\"droppedReports\":${noNarration["droppedReports"]}," +
                    "\"warmupSteps\":${noNarration["warmupSteps"]},\"samplingIntervalMs\":${noNarration["samplingIntervalMs"]}," +
                    "\"captureStartEpochMs\":${noNarration["captureStartEpochMs"]},\"captureEndEpochMs\":${noNarration["captureEndEpochMs"]}," +
                    "\"displayRefreshRateHz\":${"%.2f".format(fmt, noNarration["displayRefreshRateHz"])}," +
                    "\"displayFrameBudgetMs\":${"%.2f".format(fmt, noNarration["displayFrameBudgetMs"])}," +
                    "\"p50Ms\":${"%.2f".format(fmt, noNarration["p50Ms"])},\"p95Ms\":${"%.2f".format(fmt, noNarration["p95Ms"])}," +
                    "\"maxMs\":${"%.2f".format(fmt, noNarration["maxMs"])}," +
                    "\"framesOverDisplayBudget\":${noNarration["framesOverDisplayBudget"]}," +
                    "\"framesOver16_67msBucket\":${noNarration["framesOver16_67msBucket"]}," +
                    "\"dalvikHeapMb\":${"%.2f".format(fmt, noNarDalvikMb)},\"nativeHeapMb\":${"%.2f".format(fmt, noNarNativeMb)},\"totalPssMb\":${"%.2f".format(fmt, noNarPssMb)}}," +
                    "\"withNarration\":{" +
                    "\"sampleCount\":${withNarration["sampleCount"]},\"droppedReports\":${withNarration["droppedReports"]}," +
                    "\"warmupSteps\":${withNarration["warmupSteps"]},\"samplingIntervalMs\":${withNarration["samplingIntervalMs"]}," +
                    "\"captureStartEpochMs\":${withNarration["captureStartEpochMs"]},\"captureEndEpochMs\":${withNarration["captureEndEpochMs"]}," +
                    "\"displayRefreshRateHz\":${"%.2f".format(fmt, withNarration["displayRefreshRateHz"])}," +
                    "\"displayFrameBudgetMs\":${"%.2f".format(fmt, withNarration["displayFrameBudgetMs"])}," +
                    "\"p50Ms\":${"%.2f".format(fmt, withNarration["p50Ms"])},\"p95Ms\":${"%.2f".format(fmt, withNarration["p95Ms"])}," +
                    "\"maxMs\":${"%.2f".format(fmt, withNarration["maxMs"])}," +
                    "\"framesOverDisplayBudget\":${withNarration["framesOverDisplayBudget"]}," +
                    "\"framesOver16_67msBucket\":${withNarration["framesOver16_67msBucket"]}," +
                    "\"consumedFramesBefore\":$framesBeforeScroll,\"consumedFramesAfter\":$framesAfterScroll," +
                    "\"narrationHeadDeltaFrames\":$narrationHeadDeltaFrames," +
                    "\"activeBlockBefore\":$activeBlockBeforeScroll,\"activeBlockAfter\":$activeBlockAfterScroll," +
                    "\"dalvikHeapMb\":${"%.2f".format(fmt, narDalvikMb)},\"nativeHeapMb\":${"%.2f".format(fmt, narNativeMb)},\"totalPssMb\":${"%.2f".format(fmt, narPssMb)}}," +
                    "\"anchorSurvival\":{" +
                    "\"initialPos\":$anchorPosInitial,\"fontUpPos\":$anchorPosFontUp,\"fontBackPos\":$anchorPosFontBack," +
                    "\"landscapePos\":$anchorPosLandscape,\"portraitBackPos\":$anchorPosPortraitBack,\"warmReopenPos\":$warmPos," +
                    "\"allContentAnchorsMatched\":true," +
                    "\"initialTextSample\":\"${anchorTextInitial.take(40).replace("\"", "'")}\"," +
                    "\"finalTextSample\":\"${anchorTextFinal.take(40).replace("\"", "'")}\"," +
                    "\"warmReopenTextSample\":\"${warmAnchorText.take(40).replace("\"", "'")}\"}" +
                    "}",
            )
        } finally {
            activity?.let { a ->
                runCatching {
                    instrumentation.runOnMainSync {
                        runCatching { a.stopPlaybackForTest() }
                        runCatching { a.requestedOrientation = savedOrientation }
                        if (!a.isFinishing && !a.isDestroyed) a.finish()
                    }
                }
            }
            warmActivity?.let { a ->
                runCatching {
                    instrumentation.runOnMainSync {
                        runCatching { a.requestedOrientation = savedOrientation }
                        if (!a.isFinishing && !a.isDestroyed) a.finish()
                    }
                }
            }
            runCatching {
                frameThread.quitSafely()
                frameThread.join(2_000L)
            }
            runCatching { prefs.fontSizeSp = savedFontSize }
            runCatching { prefs.audioPlaybackMode = savedAudioMode }
            runCatching {
                if (savedNarrationEndpoint != null) {
                    serverSettings.enableNarration(savedNarrationEndpoint)
                } else {
                    serverSettings.disableNarration()
                }
            }
            runCatching { tmpWavFile?.delete() }
            seededWavs.forEach { w ->
                runCatching { w.delete() }
                runCatching { OfflineAudioCache.indexFileFor(w).delete() }
                runCatching { OfflineAudioCache.readyFileFor(w).delete() }
                runCatching { OfflineAudioCache.timingSidecarFileFor(w).delete() }
            }
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            runCatching { epubFile.delete() }
            runCatching { db.close() }
        }
    }
}
