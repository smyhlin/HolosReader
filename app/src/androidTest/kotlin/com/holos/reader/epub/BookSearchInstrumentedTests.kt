package com.holos.reader.epub

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.View
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.ui.BookSearchDialog
import com.holos.reader.ui.ReaderActivity
import com.holos.reader.ui.ReaderSettingsActivity
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
}
