package com.holos.reader.opds

import android.app.Instrumentation
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.ReadingStatus
import com.holos.reader.epub.EpubStreamingParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Runs OPDS parser and browser regressions against the Android runtime. */
object OpdsInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(instrumentation: Instrumentation): List<Case> = listOf(
        Case("coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid", ::coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid),
        Case("parserInitializationFailureReachesMainThreadCompletion", ::parserInitializationFailureReachesMainThreadCompletion),
        Case("toolbarRefreshRecoversExpiredPageAfterSignIn") {
            OpdsBrowserInstrumentedTests.toolbarRefreshRecoversExpiredPageAfterSignIn(instrumentation)
        },
        Case("editionPinnedFeedReusesPersistedBookHistory") {
            OpdsBrowserInstrumentedTests.editionPinnedFeedReusesPersistedBookHistory(instrumentation)
        },
        Case("changedLegacyEditionCanBeExplicitlyReusedOffline") {
            changedLegacyEditionCanBeExplicitlyReusedOffline(instrumentation.targetContext)
        },
    )

    private fun changedLegacyEditionCanBeExplicitlyReusedOffline(context: Context) {
        val prefsName = "opds-legacy-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val catalog = URI("https://catalog.test/opds")
        val foreign = URI("https://foreign.test/opds")
        val serverId = "0123456789abcdef".repeat(2)
        val account = "reader"
        val db = BookDatabase(context)
        var bookId: String? = null
        try {
            val epub = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zip ->
                    zip.setComment(prefsName)
                    fun write(path: String, text: String) {
                        val bytes = text.toByteArray()
                        zip.putNextEntry(ZipEntry(path).apply {
                            if (path == "mimetype") {
                                method = ZipEntry.STORED
                                size = bytes.size.toLong()
                                crc = CRC32().apply { update(bytes) }.value
                            }
                        })
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                    write("mimetype", "application/epub+zip")
                    write("META-INF/container.xml", """
                        <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                          <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                        </container>
                    """.trimIndent())
                    write("book.opf", """
                        <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:identifier id="id">urn:test:legacy</dc:identifier>
                            <dc:title>Legacy EPUB</dc:title><dc:language>en</dc:language>
                          </metadata>
                          <manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest>
                          <spine><itemref idref="chapter"/></spine>
                        </package>
                    """.trimIndent())
                    write("chapter.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Excerpt.</p><p>Next paragraph.</p></body></html>""")
                }
            }.toByteArray()
            val book = db.importAcquiredEpubWithStatus(epub.inputStream(), "Legacy EPUB").book
            bookId = book.id
            db.updateProgress(book.id, 0, 1)
            val noteId = db.addAnnotation(BookAnnotation(
                bookId = book.id, kind = AnnotationKind.NOTE, colorHex = AnnotationColor.YELLOW.hex,
                noteText = "Keep this note", quote = "Excerpt", spineIndex = 0, blockIndex = 0,
                startOffset = 0, endOffset = 7,
            ))
            check(noteId > 0)
            val digest = MessageDigest.getInstance("SHA-256").digest(epub).joinToString("") { "%02x".format(it) }
            equal(digest, book.contentSha256, "Acquired EPUB content digest")
            val acquisition = catalog.resolve("/v1/opds/books/$serverId/download?sha256=$digest")
            fun feed(updated: String, summary: String) = OpdsCatalog.feed("""
                <feed xmlns="http://www.w3.org/2005/Atom">
                  <entry><id>urn:holos:opds:book:$serverId</id><title>Legacy EPUB</title>
                    <updated>$updated</updated><summary>$summary</summary>
                    <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="$acquisition" length="${epub.size}"/>
                  </entry>
                </feed>
            """.trimIndent().byteInputStream(), catalog)
            val oldFeed = feed("2026-12-07T10:00:00Z", "Original summary")
            val original = oldFeed.entries.single()
            val fields = listOf(
                catalog.toASCIIString(), account, acquisition.toASCIIString(), original.id.orEmpty(),
                original.updated.orEmpty(), original.title.trim(), original.summary.orEmpty().trim(),
                original.epubLength?.toString().orEmpty(),
            )
            val legacyKey = MessageDigest.getInstance("SHA-256")
                .digest(fields.joinToString("") { "${it.length}:$it" }.toByteArray())
                .joinToString("") { "%02x".format(it) }
            check(prefs.edit().putString("acquisitions_v1", """{"$legacyKey":"${book.id}"}""").commit())

            val refreshed = feed("2026-12-08T10:00:00Z", "Edition: $serverId")
            val entry = refreshed.entries.single()
            val store = OpdsCatalogStore(prefs)
            fun available(id: String) = db.getBook(id)?.takeUnless(db::isDetached)
            equal(null, store.findDownloadedBook(catalog, account, refreshed.sourceUrl, entry, ::available), "Opaque history must not auto-link")
            equal(null, store.reuseLocalEdition(catalog, account, foreign, entry, book) { true }, "Foreign feed")
            val foreignEntry = entry.copy(epub = foreign.resolve(acquisition.rawPath + "?" + acquisition.rawQuery))
            equal(null, store.reuseLocalEdition(catalog, account, catalog, foreignEntry, book) { true }, "Foreign acquisition")
            val wrongDigest = (if (digest.first() == '0') "1" else "0") + digest.drop(1)
            val wrongEdition = entry.copy(epub = catalog.resolve("${acquisition.rawPath}?sha256=$wrongDigest"))
            equal(null, store.reuseLocalEdition(catalog, account, catalog, wrongEdition, book) { true }, "Different edition")
            val localFile = db.getBookFile(book)
            val moved = File(localFile.parentFile, localFile.name + ".opds-test")
            check(localFile.renameTo(moved))
            try {
                equal(null, store.reuseLocalEdition(catalog, account, catalog, entry, book) { !db.isDetached(it) }, "Missing local EPUB")
            } finally {
                check(moved.renameTo(localFile))
            }
            equal(book.id, store.reuseLocalEdition(catalog, account, refreshed.sourceUrl, entry, checkNotNull(available(book.id))) {
                !db.isDetached(it)
            }?.id, "Explicit reuse keeps the local ID")

            db.close()
            BookDatabase(context).use { reopenedDb ->
                val reopenedStore = OpdsCatalogStore(context.getSharedPreferences(prefsName, Context.MODE_PRIVATE))
                val newer = feed("2026-12-09T10:00:00Z", "Another summary")
                fun find(accountName: String) = reopenedStore.findDownloadedBook(
                    catalog, accountName, newer.sourceUrl, newer.entries.single(),
                ) { reopenedDb.getBook(it)?.takeUnless(reopenedDb::isDetached) }
                val reopenedBook = checkNotNull(find(account))
                equal(book.id, reopenedBook.id, "Reopened association")
                equal(1, reopenedBook.lastBlockIndex, "Preserved progress")
                equal("Keep this note", reopenedDb.listAnnotations(book.id).single().noteText, "Preserved annotation")
                equal(null, find("another-reader"), "Another account has no association")
            }
        } finally {
            BookDatabase(context).use { cleanup -> bookId?.let { cleanup.deleteBooks(listOf(it)) } }
            db.close()
            context.deleteSharedPreferences(prefsName)
        }
    }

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

            // 5. Open Book 2 (paginated + fallback-linked title), record reading status, nonzero progress, bookmark, and note.
            val book2File = db.getBookFile(b2)
            val parsed2 = EpubStreamingParser.parsePackage(book2File)
            check(parsed2.spine.isNotEmpty()) { "Book 2 has empty spine" }
            val ch0 = EpubStreamingParser.parseChapterBlocks(book2File, parsed2.spine.first())
            check(ch0.isNotEmpty()) { "Book 2 chapter 0 has no text blocks" }
            db.updateStatus(listOf(b2.id), ReadingStatus.READING)
            db.updateProgress(b2.id, 0, 1)
            db.addBookmark(b2.id, 0, 1, "OPDS test bookmark")
            val noteId = db.addAnnotation(
                BookAnnotation(
                    bookId = b2.id,
                    kind = AnnotationKind.NOTE,
                    colorHex = AnnotationColor.YELLOW.hex,
                    noteText = "OPDS personal reading note",
                    quote = ch0.first().text.take(40).ifBlank { "Excerpt" },
                    spineIndex = 0,
                    blockIndex = 0,
                    startOffset = 0,
                    endOffset = ch0.first().text.length.coerceAtMost(10).coerceAtLeast(1),
                ),
            )
            check(noteId > 0L) { "Failed to seed note annotation" }

            // 6. Mid-stream drop on a different authorized download, then cancel & retry via client flow.
            val interruptedUri = feedUri.resolve("/opds/interrupted.epub")
            val interruptedFailed = try {
                client.acquire(interruptedUri) { input -> db.importAcquiredEpubWithStatus(input, "Interrupted") }
                false
            } catch (_: IOException) {
                true
            }
            check(interruptedFailed) { "Interrupted EPUB download must fail with IOException" }
            equal(initialCount + 2, db.listBooks().size, "Interrupted download must not add library row")
            assertZeroPartLeftovers(context)

            // Slow download cancelled mid-flight via OpdsRequest.cancel(), then retried cleanly.
            val slowUri = feedUri.resolve("/opds/slow-retry.epub")
            val cancelReq = OpdsRequest()
            val cancelThread = Thread({
                Thread.sleep(150)
                cancelReq.cancel()
            }, "A15CancelTrigger")
            cancelThread.start()
            val cancelledCleanly = try {
                client.acquire(slowUri, cancelReq) { input -> db.importAcquiredEpubWithStatus(input, "Cancelled") }
                false
            } catch (_: InterruptedIOException) {
                true
            } catch (_: IOException) {
                cancelReq.isCancelled()
            }
            cancelThread.join(3_000)
            check(cancelledCleanly) { "User-cancelled download must abort cleanly" }
            equal(initialCount + 2, db.listBooks().size, "Cancelled download must not add library row")
            assertZeroPartLeftovers(context)

            // Retry the same slow/missing-metadata title via normal client flow.
            var book3Id: String? = null
            val retryEntry = page2.entries.firstOrNull { it.epub != null && it.title != book2Entry.title }
            val retryLinks = retryEntry?.allEpubLinks ?: listOf(feedUri.resolve("/opds/retry-ok.epub"))
            val retryTitle = retryEntry?.title ?: "Untitled"
            val imported3 = client.acquireAny(retryLinks) { input ->
                db.importAcquiredEpubWithStatus(input, retryTitle)
            }
            equal(BookDatabase.ImportStatus.CREATED, imported3.status, "Retry acquisition status")
            book3Id = imported3.book.id
            equal(initialCount + 3, db.listBooks().size, "Library count after retry acquisition")
            assertZeroPartLeftovers(context)

            // 7. Reacquire seeded Book 2 under pagination with fallback link: assert 100% state preserved and zero duplicates.
            val dup = client.acquireAny(book2Entry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, book2Entry.title)
            }
            equal(BookDatabase.ImportStatus.DUPLICATE, dup.status, "Duplicate acquisition status")
            equal(b2.id, dup.book.id, "Duplicate acquisition preserved book ID")
            equal(initialCount + 3, db.listBooks().size, "Duplicate acquisition must not create extra library row")
            val reloaded2 = checkNotNull(db.getBook(b2.id))
            equal(ReadingStatus.READING, reloaded2.status, "Duplicate preserved reading status")
            equal(1, reloaded2.lastBlockIndex, "Duplicate preserved reading position")
            check(db.listBookmarks(b2.id).any { it.excerpt == "OPDS test bookmark" }) { "Duplicate preserved bookmark" }
            check(db.listAnnotations(b2.id).any { it.kind == AnnotationKind.NOTE && it.noteText == "OPDS personal reading note" }) {
                "Duplicate preserved note"
            }
            check(db.getCoverFile(reloaded2)?.isFile == true) { "Duplicate preserved cover" }
            assertZeroPartLeftovers(context)

            // 8. Simulate restart + offline reopen (fresh BookDatabase instance, no network client).
            db.close()
            val restartedDb = BookDatabase(context)
            try {
                val persisted1 = checkNotNull(restartedDb.getBook(b1.id)) { "Book 1 missing after restart" }
                val persisted2 = checkNotNull(restartedDb.getBook(b2.id)) { "Book 2 missing after restart" }
                val persisted3 = checkNotNull(restartedDb.getBook(book3Id)) { "Retry Book 3 missing after restart" }
                equal(b1.contentSha256, persisted1.contentSha256, "Book 1 SHA-256 persisted across restart")
                equal(b2.contentSha256, persisted2.contentSha256, "Book 2 SHA-256 persisted across restart")
                equal(ReadingStatus.READING, persisted2.status, "Book 2 status persisted across restart")
                equal(1, persisted2.lastBlockIndex, "Book 2 position persisted across restart")
                check(restartedDb.listBookmarks(b2.id).any { it.excerpt == "OPDS test bookmark" }) { "Bookmark persisted across restart" }
                check(restartedDb.listAnnotations(b2.id).any { it.kind == AnnotationKind.NOTE && it.noteText == "OPDS personal reading note" }) {
                    "Note persisted across restart"
                }
                check(restartedDb.getCoverFile(persisted1)?.length() == cover1.length()) { "Book 1 cover persisted across restart" }
                check(restartedDb.getCoverFile(persisted2)?.length() == cover2.length()) { "Book 2 cover persisted across restart" }

                // Reopen offline directly from local EPUB storage.
                val offlineFile = restartedDb.getBookFile(persisted2)
                val offlinePkg = EpubStreamingParser.parsePackage(offlineFile)
                val offlineCh = EpubStreamingParser.parseChapterBlocks(offlineFile, offlinePkg.spine.first())
                check(offlineCh.isNotEmpty()) { "Offline reopen failed to parse chapter blocks" }

                // 9. Zero leaked credentials in SharedPreferences, SQLite records, or basic auth tokens.
                assertZeroCredentialLeaks(context, username, validPassword, expiredPassword, listOf(persisted1, persisted2, persisted3))
            } finally {
                val ids = listOfNotNull(book1Id, book2Id, book3Id)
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

    fun verifiesNativeServer20OpdsResilienceAndPreservedState(
        context: Context,
        originUrl: String,
        username: String,
        validPassword: String,
        expiredPassword: String,
        dropUrl: String,
    ) {
        val feedUri = requireHttps(URI(originUrl))
        val dropUri = requireHttps(URI(dropUrl))

        // 1. Embedded credentials rejected.
        val embeddedFailed = try {
            requireHttps(URI("https://$username:$validPassword@${feedUri.host}:${feedUri.port}${feedUri.rawPath}"))
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        check(embeddedFailed) { "Embedded credentials must be rejected" }

        // 2. Unauthenticated & expired Basic auth -> 401 + native Server #20 OPDS Auth Document.
        val unauth = try {
            OpdsClient(feedUri).feed(feedUri)
            error("Native Server #20 unauthenticated request must return 401")
        } catch (e: OpdsHttpException) { e }
        equal(401, unauth.status, "Native Server #20 unauthenticated status")
        check(unauth.authDocument?.supportsBasic == true) { "Native Server #20 missing Basic Auth Document" }

        val expired = try {
            OpdsClient(feedUri, username, expiredPassword).feed(feedUri)
            error("Native Server #20 expired credentials must return 401")
        } catch (e: OpdsHttpException) { e }
        equal(401, expired.status, "Native Server #20 expired status")
        check(expired.authDocument?.supportsBasic == true) { "Native Server #20 expired missing Basic Auth Document" }
        check(!expired.message.orEmpty().contains(expiredPassword)) { "Expired password leaked in exception" }

        // 3. Valid Basic auth -> Page 1 -> rel="next" -> Page 2.
        val client = OpdsClient(feedUri, username, validPassword)
        val page1 = client.feed(feedUri)
        check(page1.entries.size >= 2) { "Native Server #20 page 1 expected >=2 entries, got ${page1.entries.size}" }
        val nextUrl = checkNotNull(page1.next) { "Native Server #20 page 1 missing next link" }
        val page2 = client.feed(nextUrl)
        check(page2.previous != null) { "Native Server #20 page 2 missing previous link" }
        val missingMetaEntry = page1.entries.firstOrNull { it.authors.isEmpty() && it.epub != null }
            ?: page2.entries.firstOrNull { it.authors.isEmpty() && it.epub != null }
            ?: error("Native Server #20 missing-metadata entry not found")
        val targetPage2Entry = page2.entries.first { it.epub != null }
        val otherEntry = page1.entries.first { it.epub != null && it.epub != missingMetaEntry.epub }

        val db = BookDatabase(context)
        val createdIds = mutableListOf<String>()
        try {
            val initialCount = db.listBooks().size

            // 4. Acquire Page 2 title and seed personal state (bookmark + nonzero progress + note).
            val seeded = client.acquireAny(targetPage2Entry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, targetPage2Entry.title)
            }
            equal(BookDatabase.ImportStatus.CREATED, seeded.status, "Native seeded initial status")
            val seededBook = seeded.book
            createdIds += seededBook.id
            db.updateStatus(listOf(seededBook.id), ReadingStatus.READING)
            db.updateProgress(seededBook.id, 0, 1)
            db.addBookmark(seededBook.id, 0, 1, "Native Server #20 bookmark")
            db.addAnnotation(
                BookAnnotation(
                    bookId = seededBook.id,
                    kind = AnnotationKind.NOTE,
                    colorHex = AnnotationColor.GREEN.hex,
                    noteText = "Native Server #20 personal note",
                    quote = "Paragraph",
                    spineIndex = 0,
                    blockIndex = 1,
                    startOffset = 0,
                    endOffset = 9,
                ),
            )

            // 5. Mid-stream connection drop on a different download -> zero .part leftovers -> retry succeeds.
            val dropFailed = try {
                client.acquire(dropUri) { input -> db.importAcquiredEpubWithStatus(input, "DroppedNative") }
                false
            } catch (_: IOException) {
                true
            }
            check(dropFailed) { "Mid-stream drop against native Server #20 must fail" }
            equal(initialCount + 1, db.listBooks().size, "Mid-stream drop must not add row")
            assertZeroPartLeftovers(context)

            val retried = client.acquireAny(otherEntry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, otherEntry.title)
            }
            equal(BookDatabase.ImportStatus.CREATED, retried.status, "Retry against native Server #20 status")
            createdIds += retried.book.id

            // 6. Acquire missing-metadata EPUB from native Server #20.
            val missingImported = client.acquireAny(missingMetaEntry.allEpubLinks) { input ->
                db.importAcquiredEpubWithStatus(input, missingMetaEntry.title)
            }
            equal(BookDatabase.ImportStatus.CREATED, missingImported.status, "Missing-metadata native import status")
            createdIds += missingImported.book.id
            check(missingImported.book.title.isNotBlank()) { "Missing-metadata book must have fallback title" }

            // 7. Reacquire seeded Page 2 title with fallback link [dropUri -> nativeUrl]: assert 100% preservation + zero duplicates.
            val fallbackList = listOf(dropUri, checkNotNull(targetPage2Entry.epub))
            val dup = client.acquireAny(fallbackList) { input ->
                db.importAcquiredEpubWithStatus(input, targetPage2Entry.title)
            }
            equal(BookDatabase.ImportStatus.DUPLICATE, dup.status, "Native reacquire status")
            equal(seededBook.id, dup.book.id, "Native reacquire book ID")
            equal(initialCount + 3, db.listBooks().size, "Native reacquire must not create duplicate row")
            assertZeroPartLeftovers(context)

            // 8. Restart DB + verify 100% preserved state + zero credential leaks.
            db.close()
            val restarted = BookDatabase(context)
            try {
                val persisted = checkNotNull(restarted.getBook(seededBook.id))
                equal(ReadingStatus.READING, persisted.status, "Native persisted status")
                equal(1, persisted.lastBlockIndex, "Native persisted progress")
                check(restarted.listBookmarks(seededBook.id).any { it.excerpt == "Native Server #20 bookmark" }) {
                    "Native bookmark preserved"
                }
                check(restarted.listAnnotations(seededBook.id).any { it.kind == AnnotationKind.NOTE && it.noteText == "Native Server #20 personal note" }) {
                    "Native note preserved"
                }
                assertZeroCredentialLeaks(
                    context, username, validPassword, expiredPassword,
                    createdIds.mapNotNull { restarted.getBook(it) },
                )
            } finally {
                if (createdIds.isNotEmpty()) runCatching { restarted.deleteBooks(createdIds) }
                restarted.close()
            }
        } catch (t: Throwable) {
            if (createdIds.isNotEmpty()) runCatching { db.deleteBooks(createdIds) }
            runCatching { db.close() }
            throw t
        }
    }

    private fun assertZeroPartLeftovers(context: Context) {
        val booksDir = File(context.filesDir, "books")
        val coversDir = File(context.filesDir, "covers")
        val bookParts = booksDir.listFiles { f -> f.name.endsWith(".part") }.orEmpty()
        val coverParts = coversDir.listFiles { f -> f.name.endsWith(".part") }.orEmpty()
        check(bookParts.isEmpty()) { "Leftover .part files in books/: ${bookParts.map { it.name }}" }
        check(coverParts.isEmpty()) { "Leftover .part files in covers/: ${coverParts.map { it.name }}" }
    }

    private fun assertZeroCredentialLeaks(
        context: Context,
        username: String,
        validPassword: String,
        expiredPassword: String,
        records: List<Any>,
    ) {
        val basicToken = Base64.getEncoder().encodeToString("$username:$validPassword".toByteArray(Charsets.UTF_8))
        val expiredToken = Base64.getEncoder().encodeToString("$username:$expiredPassword".toByteArray(Charsets.UTF_8))
        val secrets = listOf(validPassword, expiredPassword, basicToken, expiredToken)
        val prefsDump = context.getSharedPreferences("opds_catalogs", Context.MODE_PRIVATE).all.toString()
        val dbBytes = context.getDatabasePath("holos_reader.db").takeIf { it.isFile }?.readBytes()?.toString(Charsets.ISO_8859_1).orEmpty()
        for (secret in secrets) {
            check(!prefsDump.contains(secret)) { "Secret leaked into opds_catalogs SharedPreferences" }
            check(!dbBytes.contains(secret)) { "Secret leaked into holos_reader.db SQLite file" }
            for (rec in records) {
                check(!rec.toString().contains(secret)) { "Secret leaked into BookRecord" }
            }
        }
    }

    private fun equal(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) throw AssertionError("$message: expected <$expected>, actual <$actual>")
    }
}
