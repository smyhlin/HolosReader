package com.holos.reader.epub

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object BookSearchInstrumentedTests {

    fun verifiesAuditFortyOneRowPhraseSubstringAndPagination(context: Context) {
        val db = BookDatabase(context)
        val bookId = "search-audit-41"
        val spine = (0 until 45).map { SpineItem(it, "s$it", "ch$it.xhtml", "application/xhtml+xml") }
        val book = BookRecord(bookId, "audit.epub", "Audit", "Test", chapterCount = spine.size, contentSha256 = "sha-41", parserVersion = 4)
        BookSearchIndex.clearBook(db.writableDatabase, bookId)
        try {
            val prog = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase,
                bookId = bookId,
                contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion,
                totalChapters = spine.size,
                cancelled = AtomicBoolean(false),
                loadChapterBlocks = { ch ->
                    when {
                        ch < 40 -> listOf(ReaderBlock(0, BlockType.PARAGRAPH, "foo x bar chapter $ch"))
                        ch == 40 -> listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Exact match foo bar and second foo bar here."))
                        else -> listOf(ReaderBlock(0, BlockType.PARAGRAPH, "П\u2019ятнадцятого ка\u0301ва chapter $ch"))
                    }
                },
            )
            check(prog.complete && prog.indexedChapters == 45 && prog.error == null)

            // 1. Audit 41-row repro: "foo bar" must be found on page 1 (both occurrences in chapter 40)
            val phrasePage = BookSearchIndex.searchPage(db.readableDatabase, book, spine, emptyMap(), "foo bar", limit = 40)
            check(phrasePage.hits.size == 2) { "Expected 2 hits for 'foo bar', got ${phrasePage.hits.size}" }
            check(phrasePage.hits[0].spineIndex == 40 && phrasePage.hits[0].startOffset == 12 && phrasePage.hits[0].endOffset == 19)
            check(phrasePage.hits[1].spineIndex == 40 && phrasePage.hits[1].startOffset == 31 && phrasePage.hits[1].endOffset == 38)

            // 2. Substring "oo" must return hits across chapters and paginate cleanly across >1 page
            val p1 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, emptyMap(), "oo", limit = 25, afterRowId = 0L)
            check(p1.hits.size == 25 && p1.hasMore) { "Page 1 expected 25+more, got ${p1.hits.size} hasMore=${p1.hasMore}" }
            val p2 = BookSearchIndex.searchPage(db.readableDatabase, book, spine, emptyMap(), "oo", limit = 25, afterRowId = p1.nextCursorRowId)
            check(p2.hits.isNotEmpty() && p2.hits.first().spineIndex > p1.hits.last().spineIndex)

            // 3. Apostrophe & combining acute normalization on Android SQLite
            val uaPage = BookSearchIndex.searchPage(db.readableDatabase, book, spine, emptyMap(), "п'ятнадцятого кава", ignoreCombiningAcute = true)
            check(uaPage.hits.size == 4) { "Expected 4 UA hits, got ${uaPage.hits.size}" }

            // 4. Chapter-read error must NOT advance indexed_chapters
            val errId = "search-audit-err"
            BookSearchIndex.clearBook(db.writableDatabase, errId)
            val errProg = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase, bookId = errId, contentSha256 = "sha-err", parserVersion = 4,
                totalChapters = 5, cancelled = AtomicBoolean(false),
                loadChapterBlocks = { ch -> if (ch == 2) throw IllegalStateException("corrupt") else listOf(ReaderBlock(0, BlockType.PARAGRAPH, "ok $ch")) },
            )
            check(!errProg.complete && errProg.error != null && BookSearchIndex.getProgress(db.readableDatabase, errId, "sha-err", 4) == null)
        } finally {
            BookSearchIndex.clearBook(db.writableDatabase, bookId)
        }
    }

    fun benchmarksSixThousandChapterRealEpubAndSqliteOnAvd(context: Context) {
        val db = BookDatabase(context)
        val bookId = "search-bench-6k"
        val total = 6000
        val epub = File(context.cacheDir, "synthetic-6k.epub")
        BookSearchIndex.clearBook(db.writableDatabase, bookId)
        try {
            ZipOutputStream(epub.outputStream()).use { zos ->
                val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED; size = mime.size.toLong(); compressedSize = mime.size.toLong()
                    crc = CRC32().apply { update(mime) }.value
                })
                zos.write(mime); zos.closeEntry()
                for (i in 0 until total) {
                    zos.putNextEntry(ZipEntry("c$i.xhtml"))
                    val body = if (i == 5997 || i == 12) "<p>Артефа\u0301кт знайдено у розділі $i.</p>" else "<p>Звичайний текст розділу $i.</p>"
                    zos.write("<html><body>$body</body></html>".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }
            val spine = (0 until total).map { SpineItem(it, "s$it", "c$it.xhtml", "application/xhtml+xml") }
            val book = BookRecord(bookId, epub.name, "6k Bench", "Test", chapterCount = total, contentSha256 = "sha-6k", parserVersion = 4)
            val session = EpubSession(epub)
            val tIndex0 = System.nanoTime()
            val prog = BookSearchIndex.indexBookIncremental(
                db = db.writableDatabase, bookId = bookId, contentSha256 = book.contentSha256,
                parserVersion = book.parserVersion, totalChapters = total, cancelled = AtomicBoolean(false),
                loadChapterBlocks = { ch -> session.borrowZip { z -> EpubStreamingParser.parseChapterBlocks(z, spine[ch]) } ?: error("zip closed") },
            )
            val indexMs = (System.nanoTime() - tIndex0) / 1_000_000L
            session.close()
            check(prog.complete && prog.indexedChapters == total)

            val tQuery0 = System.nanoTime()
            val res = BookSearchIndex.searchPage(db.readableDatabase, book, spine, emptyMap(), "артефакт", ignoreCombiningAcute = true)
            val queryMs = (System.nanoTime() - tQuery0) / 1_000_000L
            check(res.hits.size == 2 && res.hits[0].spineIndex == 12 && res.hits[1].spineIndex == 5997)
            android.util.Log.i("HolosBench", "AVD_6K_REAL_EPUB_SQLITE indexMs=$indexMs warmQueryMs=$queryMs hits=${res.hits.size}")
        } finally {
            BookSearchIndex.clearBook(db.writableDatabase, bookId)
            epub.delete()
        }
    }
}
