package com.holos.reader.epub

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.holos.reader.tts.ProgressEvent
import com.holos.reader.web.FeedStore
import com.holos.reader.web.WebArticles
import com.holos.reader.web.WebFeeds
import com.holos.reader.web.WebImportException
import com.holos.reader.web.WebProblem
import java.net.URI
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real SQLite, ContentResolver and EPUB parser checks; all book data is synthetic and isolated. */
object BookDatabaseInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(context: Context): List<Case> {
        fun case(name: String, body: (Fixture) -> Unit) = Case(name) { Fixture(context).use(body) }
        return listOf(
            case("validUriImportDeduplicatesAndIndexes", ::validUriImportDeduplicatesAndIndexes),
            case("reviewedWebArticleCreatesOneOfflineBookPerContent", ::reviewedWebArticleCreatesOneOfflineBookPerContent),
            case("feedFormatsAndReadStateSurviveRefreshAndRestart", ::feedFormatsAndReadStateSurviveRefreshAndRestart),
            case("malformedInputsLeaveTheLibraryUnchanged", ::malformedInputsLeaveTheLibraryUnchanged),
            case("cancellationDuringAcquiredCopyRemovesStaging", ::cancellationDuringAcquiredCopyRemovesStaging),
            case("batchCancellationIsDistinctFromFailure", ::batchCancellationIsDistinctFromFailure),
            case("detachedReimportPreservesIdentityAndProgress", ::detachedReimportPreservesIdentityAndProgress),
            case("explicitRelinkRejectsMismatchAndRestoresOriginal", ::explicitRelinkRejectsMismatchAndRestoresOriginal),
            case("concurrentIdenticalImportsCreateOneBook", ::concurrentIdenticalImportsCreateOneBook),
            case("freshAndUpgradedLibrariesKeepTheContentHashIndex", ::freshAndUpgradedLibrariesKeepTheContentHashIndex),
            case("reconcilesGeneratedTocWithoutChangingIdenticallyNamedAuthoredTitles", ::reconcilesGeneratedTocWithoutChangingIdenticallyNamedAuthoredTitles),
        )
    }

    private fun reviewedWebArticleCreatesOneOfflineBookPerContent(f: Fixture) {
        val source = URI("https://example.invalid/novel?chapter=1")
        val html = """<html lang="en"><body><article><h1>Chapter</h1>
            <p>A long example paragraph makes it through extraction and into an offline book.</p>
            <p>Drop this paragraph from the review.</p></article></body></html>"""
        val article = WebArticles.parseHtml(html.byteInputStream(), source)
        val selected = article.blocks.dropLast(1)
        val (book, duplicate) = f.db.importReviewedArticle(article, "Edited chapter", selected)
        ensure(!duplicate, "The first article should create a book")
        val (same, again) = f.db.importReviewedArticle(article.copy(source = URI("https://alias.invalid/novel")), "Other title", selected)
        ensure(again && book.id == same.id, "Identical reviewed content must retain existing book identity")
        equal("Edited chapter", same.title, "Duplicate must not overwrite title")
        f.reopenDatabase()
        val epub = f.db.getBookFile(checkNotNull(f.db.getBook(book.id)))
        val spine = f.db.getSpineItem(book.id, 0) ?: error("Missing article spine")
        EpubSession(epub).use { session ->
            val text = checkNotNull(session.borrowZip { EpubStreamingParser.parseChapterWithAnchors(it, spine) })
                .blocks.joinToString(" ") { it.text }
            ensure("into an offline book" in text && "Drop this paragraph" !in text, "Offline EPUB must match the reviewed content")
        }
    }

    private fun feedFormatsAndReadStateSurviveRefreshAndRestart(f: Fixture) {
        val source = URI("https://example.invalid/feed")
        val rss = """<rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/"><channel>
            <title>Sample</title><item><title>First</title><guid>a</guid>
            <content:encoded><![CDATA[<p>A saved feed paragraph.</p>]]></content:encoded></item>
            <item><title>Second</title><link>https://example.invalid/two</link></item></channel></rss>"""
        val atom = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Sample Atom</title><entry><id>a</id>
            <title>First</title><content type="text">A feed paragraph.</content></entry></feed>"""
        val parsed = WebFeeds.parseDocument(rss.encodeToByteArray(), source, "application/rss+xml")
        val related = WebFeeds.parseDocument(atom.encodeToByteArray(), source, "application/atom+xml")
        equal(2, parsed.entries.size, "RSS entries")
        equal("A feed paragraph.", related.entries.single().body, "Atom text content")
        val declaration = """<!DOCTYPE rss [<!ENTITY x SYSTEM "https://example.invalid/entity">]>"""
        ensure(runCatching {
            WebFeeds.parseDocument((declaration + rss).encodeToByteArray(), source, "application/rss+xml")
        }.exceptionOrNull() is WebImportException, "External XML entity declarations must be rejected")
        FeedStore(f.testContext).use { store ->
            store.add(source, parsed)
            val feed = store.sources().single()
            val rows = store.entries(feed)
            equal(2, feed.unread, "New entries must stay unread after subscribe")
            store.saved(rows.first().ref)
            store.refreshFailed(feed, WebProblem.TIMEOUT)
            equal(2, store.entries(feed).size, "An unsuccessful refresh must preserve cached entries")
            store.refreshed(feed, parsed.copy(entries = parsed.entries.reversed()))
        }
        FeedStore(f.testContext).use { store ->
            val feed = store.sources().single()
            val entries = store.entries(feed)
            equal(listOf("Second", "First"), entries.map { it.title }, "Refresh keeps feed ordering")
            ensure(!entries.first().seen && entries.last().seen && entries.last().saved, "Restart must preserve seen and saved state")
            equal("A saved feed paragraph.", store.article(entries.last())?.blocks?.single()?.text, "Saved feed content remains locally readable")
            store.remove(feed)
            ensure(store.sources().isEmpty(), "Unsubscribe removes the feed")
        }
    }

    private fun reconcilesGeneratedTocWithoutChangingIdenticallyNamedAuthoredTitles(f: Fixture) {
        fun import(authored: Boolean): BookRecord {
            val bytes = epubBytes(title = if (authored) "Authored" else "Generated", authoredFallbackLabels = authored,
                navigation = authored)
            return ByteArrayInputStream(bytes).use { f.db.importAcquiredEpub(it, "chapter.epub") }
        }
        val authored = import(true)
        val generated = import(false)
        val sqlite = f.db.writableDatabase
        sqlite.execSQL("UPDATE books SET parser_version=3")
        sqlite.execSQL("UPDATE toc SET title='Розділ ' || (spine_idx+1) WHERE book_id=?", arrayOf(generated.id))
        for (book in listOf(authored, generated)) f.db.reconcileTocTitles(checkNotNull(f.db.getBook(book.id)))

        equal(listOf("Розділ 1", "Розділ 2"), f.db.queryToc(authored.id, generatedPrefix = "Chapter ").map { it.title },
            "Authored titles that look like fallback labels must remain unchanged")
        equal(listOf("Chapter 1", "Chapter 2"), f.db.queryToc(generated.id, generatedPrefix = "Chapter ").map { it.title },
            "Legacy spine fallback labels should be localized")
        equal(listOf("Chapter 2"), f.db.queryToc(generated.id, "Chapter 2", "Chapter ").map { it.title },
            "Search should use the displayed fallback label")
        equal(null, f.db.getChapterTitle(generated.id, 0), "Reader must generate the localized chapter heading")
        equal("Розділ 1", f.db.getChapterTitle(authored.id, 0), "Reader must preserve the authored heading")
    }

    private fun validUriImportDeduplicatesAndIndexes(f: Fixture) {
        val source = f.epub("source.epub")
        val first = f.db.importFromUri(Uri.fromFile(source), "source.epub")
        val renamed = File(f.sources, "renamed.epub").apply { writeBytes(source.readBytes()) }
        val duplicate = f.db.importFromUri(Uri.fromFile(renamed), "renamed.epub")
        equal(first.id, duplicate.id, "Content identity must survive a filename change")
        equal("Regression Novel", first.title, "Package metadata title")
        equal("Synthetic Author", first.author, "Package metadata author")
        equal(2, first.chapterCount, "Chapter count")
        equal(sha256(source.readBytes()), first.contentSha256, "Content digest")
        equal(listOf("OEBPS/one.xhtml", "OEBPS/two.xhtml"), f.db.getAllSpineHrefs(first.id), "Ordered spine")
        equal(listOf("First", "Second"), f.db.queryToc(first.id).map { it.title }, "Indexed table of contents")
        equal(1L, f.count("books"), "Duplicate import must not create a row")
        equal(2L, f.count("spine"), "Duplicate import must not duplicate spine rows")
        equal(2L, f.count("toc"), "Duplicate import must not duplicate TOC rows")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(first).readBytes()), "Imported EPUB bytes changed")
        f.assertLibraryFiles(1)
    }

    private fun malformedInputsLeaveTheLibraryUnchanged(f: Fixture) {
        val good = f.importBook()
        val before = f.db.getBook(good.id)
        val candidates = listOf(ByteArray(0), "not an EPUB".toByteArray(), epubBytes(emptySpine = true))
        for (candidate in candidates) {
            val error = runCatching {
                ByteArrayInputStream(candidate).use { f.db.importAcquiredEpub(it, "broken.epub") }
            }.exceptionOrNull()
            ensure(error != null, "Malformed/empty EPUB was accepted")
            equal(before, f.db.getBook(good.id), "A malformed import changed the existing book")
            equal(1L, f.count("books"), "Malformed import left a database row")
            equal(2L, f.count("spine"), "Malformed import left spine rows")
            f.assertLibraryFiles(1)
        }
    }

    private fun cancellationDuringAcquiredCopyRemovesStaging(f: Fixture) {
        val existing = f.importBook()
        val input = PausingInputStream(epubBytes("Cancelled Novel"))
        val outcome = AtomicReference<Throwable?>()
        val finished = CountDownLatch(1)
        val worker = Thread({
            try {
                input.use { f.db.importAcquiredEpub(it, "cancelled.epub") }
            } catch (error: Throwable) {
                outcome.set(error)
            } finally {
                Thread.interrupted()
                finished.countDown()
            }
        }, "ImportCancellationRegression")
        try {
            worker.start()
            ensure(input.blocked.await(5, TimeUnit.SECONDS), "Import did not reach the blocked copy")
            ensure(f.books.listFiles().orEmpty().any { it.name.endsWith(".part") && it.length() > 0 }, "Test must interrupt an actual staged copy")
            worker.interrupt()
            input.release.countDown()
            ensure(finished.await(5, TimeUnit.SECONDS), "Cancelled import did not finish")
            ensure(outcome.get() is InterruptedIOException, "Cancellation must remain cancellation, got ${outcome.get()?.javaClass?.simpleName}")
            equal(listOf(existing.id), f.db.listBooks().map { it.id }, "Cancelled import changed library membership")
            equal(2L, f.count("spine"), "Cancelled import left indexed content")
            f.assertLibraryFiles(1)
        } finally {
            worker.interrupt()
            input.release.countDown()
            worker.join(5_000)
        }
    }

    private fun batchCancellationIsDistinctFromFailure(f: Fixture) {
        val result = BookDatabase.BatchImportResult()
        val valid = f.epub("valid.epub")
        val bad = File(f.sources, "bad.epub").apply { writeText("invalid ZIP") }
        f.db.importBatchFile(Uri.fromFile(valid), valid.name, result)
        f.db.importBatchFile(Uri.fromFile(valid), valid.name, result)
        f.db.importBatchFile(Uri.fromFile(bad), bad.name, result)
        equal(1, result.added, "New import count")
        equal(1, result.duplicates, "Duplicate count")
        equal(1, result.failed, "Malformed import count")
        ensure(!result.cancelled, "A malformed file must not cancel the batch")
        val failuresBefore = result.failureDetails.toList()
        val worker = Thread {
            Thread.currentThread().interrupt()
            try {
                f.db.importBatchFile(Uri.fromFile(valid), "cancelled.epub", result)
            } finally {
                Thread.interrupted()
            }
        }
        worker.start()
        worker.join(5_000)
        ensure(!worker.isAlive, "Interrupted batch import did not finish")
        ensure(result.cancelled, "Interrupted batch did not report cancellation")
        equal(3, result.processed, "Cancellation must not count as another processed file")
        equal(1, result.failed, "Cancellation must not count as a failure")
        equal(failuresBefore, result.failureDetails, "Cancellation polluted failure details")
        f.assertLibraryFiles(1)
    }

    private fun detachedReimportPreservesIdentityAndProgress(f: Fixture) {
        val source = f.epub("original.epub")
        val original = f.db.importFromUri(Uri.fromFile(source), source.name)
        f.recordProgress(original)
        val saved = f.db.getBook(original.id)
        val bookmarks = f.db.listBookmarks(original.id)
        ensure(f.db.getBookFile(original).delete(), "Could not detach the synthetic book")
        ensure(f.db.isDetached(original), "Synthetic book must be detached")
        val result = BookDatabase.BatchImportResult()
        f.db.importBatchFile(Uri.fromFile(source), source.name, result)
        equal(1, result.reattached, "Exact reimport must be reported as reattachment")
        equal(0, result.added, "Reattachment must not be reported as a new book")
        equal(saved, f.db.getBook(original.id), "Reattachment changed identity/progress/metadata")
        equal(bookmarks, f.db.listBookmarks(original.id), "Reattachment lost bookmarks")
        ensure(!f.db.isDetached(original), "Original book file was not restored")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(original).readBytes()), "Restored file differs")
        f.assertLibraryFiles(1)
    }

    private fun explicitRelinkRejectsMismatchAndRestoresOriginal(f: Fixture) {
        val source = f.epub("original.epub")
        val different = f.epub("other.epub", "Different Novel")
        val original = f.db.importFromUri(Uri.fromFile(source), source.name)
        f.recordProgress(original)
        val saved = f.db.getBook(original.id)
        val bookmarks = f.db.listBookmarks(original.id)
        ensure(f.db.getBookFile(original).delete(), "Could not detach the synthetic book")
        ensure(runCatching { f.db.relinkBookFile(original.id, Uri.fromFile(different)) }.isFailure, "Relink accepted a different EPUB")
        equal(saved, f.db.getBook(original.id), "Rejected relink changed progress")
        ensure(f.db.isDetached(original), "Rejected relink published the wrong file")
        f.assertLibraryFiles(0)
        val restored = f.db.relinkBookFile(original.id, Uri.fromFile(source))
        equal(saved, restored, "Relink changed the existing book record")
        equal(bookmarks, f.db.listBookmarks(original.id), "Relink lost bookmarks")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(restored).readBytes()), "Relink did not restore the original EPUB")
        equal(1L, f.count("books"), "Relink created a second book")
        f.assertLibraryFiles(1)
    }

    private fun concurrentIdenticalImportsCreateOneBook(f: Fixture) {
        val payload = epubBytes()
        val start = CountDownLatch(1)
        val ids = arrayOfNulls<String>(2)
        val errors = arrayOfNulls<Throwable>(2)
        val workers = (0..1).map { index ->
            Thread({
                try {
                    start.await()
                    ids[index] = ByteArrayInputStream(payload).use { f.db.importAcquiredEpub(it, "copy-$index.epub").id }
                } catch (error: Throwable) {
                    errors[index] = error
                }
            }, "ConcurrentImport-$index")
        }
        try {
            workers.forEach { it.start() }
            start.countDown()
            workers.forEach { it.join(10_000) }
            ensure(workers.none { it.isAlive }, "Concurrent imports did not finish")
            errors.filterNotNull().firstOrNull()?.let { throw AssertionError("Concurrent import failed", it) }
            ensure(ids.all { it != null }, "An import produced no book")
            equal(ids[0], ids[1], "Concurrent identical imports created different identities")
            equal(1L, f.count("books"), "Concurrent imports duplicated database rows")
            equal(2L, f.count("spine"), "Concurrent imports duplicated spine rows")
            equal(2L, f.count("toc"), "Concurrent imports duplicated TOC rows")
            f.assertLibraryFiles(1)
        } finally {
            start.countDown()
            workers.forEach { if (it.isAlive) it.interrupt() }
            workers.forEach { it.join(5_000) }
        }
    }

    private fun freshAndUpgradedLibrariesKeepTheContentHashIndex(f: Fixture) {
        fun assertHashIndex() {
            val columns = f.db.readableDatabase.rawQuery("PRAGMA index_info(idx_books_sha256)", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
            }
            equal(listOf("content_sha256"), columns, "Content identity index must exist on the correct column")
            val plan = f.db.readableDatabase.rawQuery(
                "EXPLAIN QUERY PLAN SELECT id FROM books WHERE content_sha256=?",
                arrayOf("synthetic-checksum"),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("detail")))
                }.joinToString(" ")
            }
            ensure(plan.contains("idx_books_sha256"), "Dedup query must use the content hash index: $plan")
        }

        assertHashIndex()
        val currentVersion = f.db.readableDatabase.version
        ensure(currentVersion >= 7, "Content hash index repair requires schema version 7 or later")
        val book = f.importBook()
        f.recordProgress(book)
        val saved = f.db.getBook(book.id)
        val bookmarks = f.db.listBookmarks(book.id)
        f.db.writableDatabase.execSQL("DROP INDEX idx_books_sha256")
        f.db.writableDatabase.version = 6
        f.reopenDatabase()
        equal(currentVersion, f.db.readableDatabase.version, "Legacy version 6 did not migrate")
        assertHashIndex()
        equal(saved, f.db.getBook(book.id), "Index migration changed the existing book or reading progress")
        equal(bookmarks, f.db.listBookmarks(book.id), "Index migration changed bookmarks")
        equal(1L, f.count("books"), "Index migration changed library membership")
        f.assertLibraryFiles(1)
    }

    private class Fixture(base: Context) : Closeable {
        val root = File(base.cacheDir, "import-regression-${UUID.randomUUID()}").apply { mkdirs() }
        private val isolated = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(root, "databases/$name").apply { parentFile?.mkdirs() }
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
            override fun deleteDatabase(name: String): Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
        }
        var db = BookDatabase(isolated)
            private set
        val books = File(isolated.filesDir, "books")
        val sources = File(root, "sources").apply { mkdirs() }

        fun epub(name: String, title: String = "Regression Novel"): File =
            File(sources, name).apply { writeBytes(epubBytes(title)) }

        val testContext: Context get() = isolated

        fun reopenDatabase() {
            db.close()
            db = BookDatabase(isolated)
        }

        fun importBook(): BookRecord {
            val source = epub("existing.epub")
            return db.importFromUri(Uri.fromFile(source), source.name)
        }

        fun recordProgress(book: BookRecord) {
            db.updateProgress(book.id, 1, 4, addSeconds = 37L, event = ProgressEvent.CHECKPOINT, recordedAtMs = 1_700_000_000_000L)
            db.addBookmark(book.id, 1, 4, "Synthetic bookmark")
        }

        fun count(table: String): Long = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
            it.moveToFirst()
            it.getLong(0)
        }

        fun assertLibraryFiles(expectedBooks: Int) {
            val files = books.listFiles().orEmpty()
            equal(expectedBooks, files.count { it.name.endsWith(".epub") }, "Stored EPUB count")
            ensure(files.none { it.name.endsWith(".part") }, "An abandoned partial EPUB remains")
            ensure(File(isolated.filesDir, "covers").listFiles().orEmpty().isEmpty(), "Cover/staging debris remains")
        }

        override fun close() {
            db.close()
            ensure(root.deleteRecursively(), "Could not remove isolated regression data")
        }
    }

    /** The read returns after interruption so the production loop must observe the interrupt itself. */
    private class PausingInputStream(private val bytes: ByteArray) : InputStream() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        private var offset = 0
        private var readCount = 0
        override fun read(): Int = error("The import should use bounded bulk reads")
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (readCount++ == 1) {
                blocked.countDown()
                try {
                    ensure(release.await(5, TimeUnit.SECONDS), "Copy was never released")
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (offset >= bytes.size) return -1
            val count = minOf(len, 64, bytes.size - offset)
            bytes.copyInto(buffer, off, offset, offset + count)
            offset += count
            return count
        }
    }

    private fun equal(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) throw AssertionError("$message: expected <$expected>, got <$actual>")
    }

    private fun ensure(condition: Boolean, message: String) {
        if (!condition) throw AssertionError(message)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Independent EPUB fixture, deliberately not produced by the app's EPUB builder. */
    private fun epubBytes(
        title: String = "Regression Novel",
        emptySpine: Boolean = false,
        authoredFallbackLabels: Boolean = false,
        navigation: Boolean = true,
    ): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            fun entry(name: String, text: String, stored: Boolean = false) {
                val bytes = text.toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry(name).apply {
                    time = 0L
                    if (stored) {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(bytes) }.value
                    }
                })
                zip.write(bytes)
                zip.closeEntry()
            }
            entry("mimetype", "application/epub+zip", stored = true)
            entry("META-INF/container.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent())
            val spine = if (emptySpine) "" else "<itemref idref=\"one\"/><itemref idref=\"two\"/>"
            entry("OEBPS/content.opf", """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:holos:regression:fixture</dc:identifier>
                    <dc:title>$title</dc:title><dc:creator>Synthetic Author</dc:creator><dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>
                    <item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>$spine</spine>
                </package>
            """.trimIndent())
            val first = if (authoredFallbackLabels) "Розділ 1" else "First"
            val second = if (authoredFallbackLabels) "Розділ 2" else "Second"
            if (navigation) entry("OEBPS/nav.xhtml", """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <body><nav epub:type="toc"><ol>
                    <li><a href="one.xhtml">$first</a></li><li><a href="two.xhtml">$second</a></li>
                  </ol></nav></body>
                </html>
            """.trimIndent())
            for (chapter in listOf("one", "two")) {
                val paragraphs = (0..7).joinToString("") { "<p>Синтетичний абзац $it для перевірки імпорту.</p>" }
                entry("OEBPS/$chapter.xhtml", """
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>$chapter</title></head>
                    <body><h1>$chapter</h1>$paragraphs</body></html>
                """.trimIndent())
            }
        }
        return result.toByteArray()
    }
}
