package com.holos.reader.epub

import android.content.Context
import android.util.Log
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
}
