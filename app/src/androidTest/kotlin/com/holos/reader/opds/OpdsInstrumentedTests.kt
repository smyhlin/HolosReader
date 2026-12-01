package com.holos.reader.opds

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.ReadingStatus
import com.holos.reader.epub.EpubStreamingParser
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Runs against Android's ICU regexes, XML parser and task/main-thread runtime without networking. */
object OpdsInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(): List<Case> = listOf(
        Case("coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid", ::coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid),
        Case("parserInitializationFailureReachesMainThreadCompletion", ::parserInitializationFailureReachesMainThreadCompletion),
    )

    private fun coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid() {
        val source = URI("https://catalog.test/opds/feed")
        // This must be the first OpdsCatalog access in the instrumentation process. Desktop
        // Java accepts a bare closing brace that Android ICU rejects during object initialization.
        val atom = OpdsCatalog.feed("""
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom catalog</title>
              <link rel="search" type="application/atom+xml" href="search?q={searchTerms?}&amp;lang={language?}"/>
              <entry><title>Authors</title><link type="application/atom+xml" href="authors"/></entry>
              <entry xml:base="/books/"><title>Лісова пісня</title><author><name>Леся Українка</name></author>
                <link rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip" href="book.epub"/>
              </entry>
            </feed>
        """.trimIndent().byteInputStream(), source)
        equal("Atom catalog", atom.title, "Atom title")
        equal(URI("https://catalog.test/opds/authors"), atom.entries[0].catalog, "Atom navigation")
        equal(URI("https://catalog.test/books/book.epub"), atom.entries[1].epub, "Atom XML base")
        equal(listOf("Леся Українка"), atom.entries[1].authors, "Atom author")
        val template = atom.search as? OpdsSearch.Template ?: error("Missing Atom search")
        equal(
            URI("https://catalog.test/opds/search?q=sea%20%2F%20sky%20%26&lang="),
            OpdsCatalog.searchUrl(template.base, template.href, "sea / sky &"),
            "Optional Atom search term and parameter",
        )
        val description = """
            <OpenSearchDescription xmlns="http://a9.com/-/spec/opensearch/1.1/">
              <Url type="application/atom+xml" template="search?q={searchTerms}&amp;lang={language?}"/>
            </OpenSearchDescription>
        """.trimIndent().byteInputStream()
        equal(
            URI("https://catalog.test/opds/search?q=%D0%BB%D1%96%D1%81%20%26%20%23&lang="),
            OpdsCatalog.search(description, source, "ліс & #"),
            "Required Atom search term and UTF-8 encoding",
        )

        val json = OpdsCatalog.feed("""
            {"metadata":{"title":"JSON catalog","numberOfItems":2},
             "links":[{"rel":"search","href":"search{?query,title,author}","templated":true,"type":"application/opds+json"}],
             "navigation":[{"title":"Authors","href":"/authors","type":"application/opds+json"}],
             "publications":[{"metadata":{"title":"Book","author":{"name":"Author"}},
                "links":[{"rel":"http://opds-spec.org/acquisition","href":"book.epub","type":"application/epub+zip"}]}]}
        """.trimIndent().byteInputStream(), source)
        equal("JSON catalog", json.title, "JSON title")
        equal(2L, json.total, "JSON numberOfItems")
        equal(URI("https://catalog.test/authors"), json.entries[0].catalog, "JSON navigation")
        equal(URI("https://catalog.test/opds/book.epub"), json.entries[1].epub, "JSON EPUB")
        val jsonTemplate = json.search as? OpdsSearch.UriTemplate ?: error("Missing JSON search")
        equal(
            URI("https://catalog.test/opds/search?query=sea%20%2F%20sky"),
            OpdsJsonCatalog.searchUrl(jsonTemplate.base, jsonTemplate.href, "sea / sky"),
            "JSON query expansion omits unset filters",
        )
        equal(
            URI("https://catalog.test/find?lang=uk&query=two%20words"),
            OpdsJsonCatalog.searchUrl(source, "/find?lang=uk{&query,author}", "two words"),
            "JSON query continuation",
        )
        equal(
            URI("https://catalog.test/find/sea%2Fsky"),
            OpdsJsonCatalog.searchUrl(source, "/find/{query}", "sea/sky"),
            "JSON path expansion",
        )
        equal(null, OpdsJsonCatalog.searchUrl(source, "/find{+query}", "unsafe/value"), "Unsupported expansion")
    }

    private fun parserInitializationFailureReachesMainThreadCompletion() {
        val worker = Executors.newSingleThreadExecutor()
        val main = Handler(Looper.getMainLooper())
        try {
            for (expected in listOf(ExceptionInInitializerError::class.java, NoClassDefFoundError::class.java)) {
                val finished = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                val deliveredOnMain = AtomicBoolean()
                val task = OpdsTask({ BrokenCatalog.value }) { result ->
                    check(main.post {
                        deliveredOnMain.set(Looper.myLooper() === Looper.getMainLooper())
                        failure.set(result.exceptionOrNull())
                        finished.countDown()
                    })
                }
                worker.execute(task)
                check(finished.await(5, TimeUnit.SECONDS)) { "Parser failure left completion pending" }
                check(expected.isInstance(failure.get())) { "Expected ${expected.simpleName}, got ${failure.get()}" }
                check(deliveredOnMain.get()) { "Completion did not reach the main thread" }
                check(task.isDone) { "Failed operation is still pending" }
            }
        } finally {
            worker.shutdown()
            check(worker.awaitTermination(5, TimeUnit.SECONDS)) { "Catalog worker did not finish" }
        }
    }

    private object BrokenCatalog {
        val value: String = initialize()
        private fun initialize(): String = throw IllegalArgumentException("Synthetic parser initialization failure")
    }

    fun verifiesEndToEndOpdsCatalogAcquisitionOfflineAndCredentials(
        context: Context,
        originUrl: String,
        username: String,
        validPassword: String,
        expiredPassword: String,
    ) {
        val feedUri = requireHttps(URI(originUrl))

        // 1. Disallowed embedded credentials in URL must fail closed.
        val embeddedFailed = try {
            requireHttps(URI("https://$username:$validPassword@${feedUri.host}:${feedUri.port}${feedUri.rawPath}"))
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        check(embeddedFailed) { "Embedded credentials in OPDS URL must be rejected" }

        // 2. Unauthenticated & expired credentials must fail with 401 + OPDS Auth Document and zero credential leaks.
        val unauthError = try {
            OpdsClient(feedUri).feed(feedUri)
            error("Unauthenticated OPDS feed should have failed with 401")
        } catch (e: OpdsHttpException) {
            e
        }
        equal(401, unauthError.status, "Unauthenticated status")
        check(unauthError.authDocument?.supportsBasic == true) { "Expected OPDS Auth Document supporting Basic" }

        val expiredError = try {
            OpdsClient(feedUri, username, expiredPassword).feed(feedUri)
            error("Expired OPDS credentials should have failed with 401")
        } catch (e: OpdsHttpException) {
            e
        }
        equal(401, expiredError.status, "Expired credential status")
        check(!expiredError.message.orEmpty().contains(expiredPassword)) { "Expired password leaked in exception" }

        // 3. Valid credentials: fetch page 1 -> facets -> page 2 (shared series, covers, unsupported protected entry).
        val client = OpdsClient(feedUri, username, validPassword)
        val page1 = client.feed(feedUri)
        check(page1.entries.isNotEmpty()) { "Page 1 has no entries" }
        check(page1.next != null) { "Page 1 missing next pagination link" }
        check(page1.facets.size >= 2) { "Page 1 missing OPDS facets" }
        check(page1.unsupported.isNotEmpty()) { "Page 1 missing unsupported protected entry notice" }
        val book1Entry = page1.entries.first { it.epub != null }
        check(book1Entry.cover != null) { "Book 1 missing cover URL" }
        check(!book1Entry.series.isNullOrBlank()) { "Book 1 missing series metadata" }

        // Exercise facet filter navigation.
        val seriesFacet = page1.facets.first { !it.active }
        val filtered = client.feed(seriesFacet.href)
        check(filtered.entries.any { it.title == book1Entry.title }) { "Facet filter did not include Book 1" }

        // Exercise pagination to page 2.
        val page2 = client.feed(checkNotNull(page1.next))
        check(page2.previous != null) { "Page 2 missing previous link" }
        val book2Entry = page2.entries.first { it.epub != null }
        check(book2Entry.title != book1Entry.title) { "Page 2 must have a distinct title" }
        equal(book1Entry.series, book2Entry.series, "Page 1 and Page 2 books should share series")
        check(book2Entry.cover != null) { "Book 2 missing cover URL" }
        check(book2Entry.allEpubLinks.size >= 2) { "Book 2 should expose alternate acquisition links" }

        val db = BookDatabase(context)
        var book1Id: String? = null
        var book2Id: String? = null
        try {
            val initialCount = db.listBooks().size

            // 4. Acquire Book 1 & Book 2 (Book 2 tests alternate link fallback after primary 503).
            val imported1 = client.acquireAny(book1Entry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, book1Entry.title)
            }
            equal(BookDatabase.ImportStatus.CREATED, imported1.status, "Book 1 initial import status")
            val b1 = imported1.book
            book1Id = b1.id
            val cover1 = checkNotNull(db.getCoverFile(b1)) { "Book 1 cover was not persisted" }
            check(cover1.isFile && cover1.length() > 0L) { "Book 1 cover file is empty" }

            val imported2 = client.acquireAny(book2Entry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, book2Entry.title)
            }
            equal(BookDatabase.ImportStatus.CREATED, imported2.status, "Book 2 initial import status")
            val b2 = imported2.book
            book2Id = b2.id
            check(b2.id != b1.id && b2.contentSha256 != b1.contentSha256) { "Distinct books must have distinct identities" }
            val cover2 = checkNotNull(db.getCoverFile(b2)) { "Book 2 cover was not persisted" }
            check(cover2.isFile && cover2.length() > 0L) { "Book 2 cover file is empty" }
            equal(initialCount + 2, db.listBooks().size, "Library count after 2 acquisitions")

            // 5. Open Book 1, record reading status, position, and bookmark.
            val book1File = db.getBookFile(b1)
            val parsed1 = EpubStreamingParser.parsePackage(book1File)
            check(parsed1.spine.isNotEmpty()) { "Book 1 has empty spine" }
            val ch0 = EpubStreamingParser.parseChapterBlocks(book1File, parsed1.spine.first())
            check(ch0.isNotEmpty()) { "Book 1 chapter 0 has no text blocks" }
            db.updateStatus(listOf(b1.id), ReadingStatus.READING)
            db.updateProgress(b1.id, 0, 1)
            db.addBookmark(b1.id, 0, 1, "OPDS test bookmark")

            // 6. Duplicate acquisition: must deduplicate and preserve status, position, bookmark, and cover.
            val dup = client.acquireAny(book1Entry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, book1Entry.title)
            }
            equal(BookDatabase.ImportStatus.DUPLICATE, dup.status, "Duplicate acquisition status")
            equal(b1.id, dup.book.id, "Duplicate acquisition preserved book ID")
            equal(initialCount + 2, db.listBooks().size, "Duplicate acquisition must not create extra library row")
            val reloaded1 = checkNotNull(db.getBook(b1.id))
            equal(ReadingStatus.READING, reloaded1.status, "Duplicate preserved reading status")
            equal(1, reloaded1.lastBlockIndex, "Duplicate preserved reading position")
            check(db.listBookmarks(b1.id).any { it.excerpt == "OPDS test bookmark" }) { "Duplicate preserved bookmark" }
            check(db.getCoverFile(reloaded1)?.isFile == true) { "Duplicate preserved cover" }

            // 7. Interrupted download: must fail cleanly with zero leftover .part files and unchanged library count.
            val interruptedUri = feedUri.resolve("/opds/interrupted.epub")
            val interruptedFailed = try {
                client.acquire(interruptedUri) { input -> db.importAcquiredEpubWithStatus(input, "Interrupted") }
                false
            } catch (_: Exception) {
                true
            }
            check(interruptedFailed) { "Interrupted EPUB download must fail" }
            equal(initialCount + 2, db.listBooks().size, "Interrupted download must not add library row")
            val booksDir = File(context.filesDir, "books")
            val leftovers = booksDir.listFiles { f -> f.name.endsWith(".part") }.orEmpty()
            check(leftovers.isEmpty()) { "Interrupted download left .part files: ${leftovers.map { it.name }}" }

            // 8. Simulate restart + offline reopen (fresh BookDatabase instance, no network client).
            db.close()
            val restartedDb = BookDatabase(context)
            try {
                val persisted1 = checkNotNull(restartedDb.getBook(b1.id)) { "Book 1 missing after restart" }
                val persisted2 = checkNotNull(restartedDb.getBook(b2.id)) { "Book 2 missing after restart" }
                equal(b1.contentSha256, persisted1.contentSha256, "Book 1 SHA-256 persisted across restart")
                equal(b2.contentSha256, persisted2.contentSha256, "Book 2 SHA-256 persisted across restart")
                equal(ReadingStatus.READING, persisted1.status, "Book 1 status persisted across restart")
                equal(1, persisted1.lastBlockIndex, "Book 1 position persisted across restart")
                check(restartedDb.listBookmarks(b1.id).any { it.excerpt == "OPDS test bookmark" }) { "Bookmark persisted across restart" }
                check(restartedDb.getCoverFile(persisted1)?.length() == cover1.length()) { "Book 1 cover persisted across restart" }
                check(restartedDb.getCoverFile(persisted2)?.length() == cover2.length()) { "Book 2 cover persisted across restart" }

                // Reopen offline directly from local EPUB storage.
                val offlineFile = restartedDb.getBookFile(persisted1)
                val offlinePkg = EpubStreamingParser.parsePackage(offlineFile)
                val offlineCh = EpubStreamingParser.parseChapterBlocks(offlineFile, offlinePkg.spine.first())
                check(offlineCh.isNotEmpty()) { "Offline reopen failed to parse chapter blocks" }

                // 9. Zero leaked credentials in SharedPreferences, SQLite records, or basic auth tokens.
                val basicToken = Base64.getEncoder().encodeToString("$username:$validPassword".toByteArray(Charsets.UTF_8))
                val expiredToken = Base64.getEncoder().encodeToString("$username:$expiredPassword".toByteArray(Charsets.UTF_8))
                val secrets = listOf(validPassword, expiredPassword, basicToken, expiredToken)
                val prefsDump = context.getSharedPreferences("opds_catalogs", Context.MODE_PRIVATE).all.toString()
                for (secret in secrets) {
                    check(!prefsDump.contains(secret)) { "Secret leaked into opds_catalogs SharedPreferences" }
                    check(!persisted1.toString().contains(secret)) { "Secret leaked into Book 1 record" }
                    check(!persisted2.toString().contains(secret)) { "Secret leaked into Book 2 record" }
                }
            } finally {
                val ids = listOfNotNull(book1Id, book2Id)
                if (ids.isNotEmpty()) runCatching { restartedDb.deleteBooks(ids) }
                restartedDb.close()
            }
        } catch (t: Throwable) {
            val ids = listOfNotNull(book1Id, book2Id)
            if (ids.isNotEmpty()) runCatching { db.deleteBooks(ids) }
            runCatching { db.close() }
            throw t
        }
    }

    private fun equal(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) throw AssertionError("$message: expected <$expected>, actual <$actual>")
    }
}
