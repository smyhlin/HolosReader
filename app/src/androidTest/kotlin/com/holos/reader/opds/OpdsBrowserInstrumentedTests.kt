package com.holos.reader.opds

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.OpdsLibraryDialog
import com.holos.reader.ui.OpdsRetainedPage
import com.holos.reader.ui.OpdsRetainedSession
import com.holos.reader.ui.ReaderSettingsActivity
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

internal object OpdsBrowserInstrumentedTests {
    private const val CATALOG_PATH = "/v1/opds/catalog.xml"

    fun toolbarRefreshRecoversExpiredPageAfterSignIn(instrumentation: Instrumentation) {
        val oldPage = "$CATALOG_PATH?page=2&rev=0000000000000001"
        val newPage = "$CATALOG_PATH?page=2&rev=0000000000000002"
        val account = "fixture-reader"
        val oldPassword = "old-fixture-password"
        val renewedPassword = "new-fixture-password"
        val oldAuth = basic(account, oldPassword)
        val renewedAuth = basic(account, renewedPassword)
        val phase = AtomicInteger()
        val requests = CopyOnWriteArrayList<Pair<String, Boolean>>()
        LoopbackCatalog { path, authorization ->
            requests += path to (authorization == renewedAuth)
            if (authorization != (if (phase.get() == 4) renewedAuth else oldAuth)) {
                Reply(401, "application/json", "{}".toByteArray())
            } else when (path) {
                CATALOG_PATH -> when (phase.get()) {
                    4 -> atom("New page one", next = newPage)
                    else -> atom("Old page one", next = oldPage)
                }
                oldPage, "$CATALOG_PATH?page=2" -> when (phase.get()) {
                    0 -> atom("Old page two", previous = CATALOG_PATH)
                    1 -> atom("Page two refreshed in place", previous = CATALOG_PATH)
                    2 -> Reply(503, "application/json", "{}".toByteArray())
                    3 -> atom("Page two retried in place", previous = CATALOG_PATH)
                    else -> Reply(410, "application/json", "{\"error\":\"opds_revision_expired\"}".toByteArray())
                }
                newPage -> atom("New page two", previous = CATALOG_PATH)
                else -> Reply(404)
            }
        }.use { server ->
            Browser(instrumentation).use { browser ->
                browser.show(server.client(account, oldPassword))
                browser.awaitText("Old page one")
                browser.click(browser.label("Наступна", "Next") + " →")
                browser.awaitText("Old page two")

                val refresh = browser.label("Оновити", "Refresh")
                phase.set(1)
                browser.click(refresh)
                browser.awaitText("Page two refreshed in place")

                phase.set(2)
                browser.click(refresh)
                val retry = browser.label("Повторити", "Retry")
                browser.awaitText(retry)
                phase.set(3)
                browser.click(retry)
                browser.awaitText("Page two retried in place")

                phase.set(4)
                browser.click(refresh)
                val signIn = browser.label("Увійти", "Sign in")
                browser.click(signIn)
                browser.setField(browser.label("Пароль", "Password"), renewedPassword)
                browser.click(signIn)
                browser.click(browser.label("Оновити каталог", "Refresh catalog"))
                browser.awaitText("New page one")
                browser.click(browser.label("Наступна", "Next") + " →")
                browser.awaitText("New page two")
            }
        }
        val refreshedPage = "$CATALOG_PATH?page=2"
        val expected = listOf(CATALOG_PATH to false, oldPage to false) + List(4) { refreshedPage to false } +
            listOf(refreshedPage to true, CATALOG_PATH to true, newPage to true)
        check(requests == expected) { "Unexpected toolbar request sequence: $requests" }
    }

    fun editionPinnedFeedReusesPersistedBookHistory(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val browserPrefs = context.getSharedPreferences(OpdsCatalogStore.PREFS_NAME, Context.MODE_PRIVATE)
        val historyPref = "acquisitions_v1"
        val startingHistory = browserPrefs.getString(historyPref, null)
        val uniqueness = UUID.randomUUID().toString()
        val original = epubBytes("$uniqueness-orig")
        val replacement = epubBytes("$uniqueness-next")
        val originalDigest = sha256(original)
        val replacementDigest = sha256(replacement)
        check(original.size == replacement.size && originalDigest != replacementDigest)
        val bookId = "0123456789abcdef".repeat(2)
        val epubPath = "/v1/opds/books/$bookId/download"
        val digest = AtomicReference<String?>(null)
        val acquisitionCount = AtomicInteger()
        val importedId = AtomicReference<String?>()
        val openedBook = AtomicReference<BookRecord?>()
        var db = BookDatabase(context).apply { onBookImportedCallback = { _, _ -> } }
        val title = "OPDS edition fixture"
        try {
            LoopbackCatalog { path, _ ->
                when (path) {
                    CATALOG_PATH -> {
                        val url = epubPath + digest.get()?.let { "?sha256=$it" }.orEmpty()
                        atom("Edition catalog", entry = """
                            <entry><id>urn:holos:opds:book:$bookId</id><title>$title</title>
                              <updated>2026-12-07T10:00:00Z</updated><summary>Same synopsis</summary>
                              <link rel="http://opds-spec.org/acquisition" href="$url" type="application/epub+zip" length="${original.size}"/>
                            </entry>
                        """.trimIndent())
                    }
                    epubPath -> {
                        acquisitionCount.incrementAndGet()
                        Reply(200, "application/epub+zip", original)
                    }
                    else -> Reply(404)
                }
            }.use { server ->
                Browser(instrumentation).use { browser ->
                    fun show() {
                        val bookDb = db
                        browser.show(
                            server.client("fixture-reader", ""),
                            importEpub = { input, name ->
                                bookDb.importAcquiredEpubWithStatus(input, name).also { importedId.set(it.book.id) }
                            },
                            listBooks = { bookDb.listBooks() },
                            openBook = openedBook::set,
                            isAvailable = { bookDb.getBookFile(it).isFile },
                        )
                    }
                    val download = browser.label("Завантажити EPUB · $title", "Download EPUB · $title")
                    val open = browser.label("Відкрити", "Open")
                    show()
                    browser.click(download)
                    browser.awaitText(open)
                    browser.closeDialog()

                    val localId = checkNotNull(importedId.get())
                    check(db.getBook(localId)?.contentSha256 == originalDigest)
                    db.updateProgress(localId, 0, 1)
                    db.close()
                    db = BookDatabase(context).apply { onBookImportedCallback = { _, _ -> } }
                    digest.set(originalDigest)
                    show()
                    browser.click(open)
                    browser.await("opening the original local EPUB") { openedBook.get() != null }
                    check(openedBook.get()?.let { it.id == localId && it.lastBlockIndex == 1 } == true)
                    val client = server.client("fixture-reader", "")
                    val pinned = client.feed(client.origin).entries.single()
                    val exactKey = checkNotNull(computeOpdsAcquisitionKey(client.origin.toASCIIString(), client.accountName, pinned))
                    check(OpdsCatalogStore(browserPrefs).downloadedBookId(exactKey) == localId)
                    browser.closeDialog()

                    // A new browser reads the persisted binding; a later byte replacement stays a download.
                    openedBook.set(null)
                    show()
                    browser.click(open)
                    browser.await("reopening the persisted EPUB") { openedBook.get()?.id == localId }
                    digest.set(replacementDigest)
                    browser.click(browser.label("Оновити", "Refresh"))
                    browser.awaitText(download)
                    check(acquisitionCount.get() == 1) { "History re-association must not download the EPUB" }
                }
            }
        } finally {
            try {
                db.use { database -> importedId.get()?.let { database.deleteBooks(listOf(it)) } }
            } finally {
                val restore = browserPrefs.edit()
                if (startingHistory == null) restore.remove(historyPref) else restore.putString(historyPref, startingHistory)
                check(restore.commit())
            }
        }
    }

    private class Browser(private val instrumentation: Instrumentation) : AutoCloseable {
        private val activity: Activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, ReaderSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        private val worker: ExecutorService = Executors.newSingleThreadExecutor()
        private var dialog: OpdsLibraryDialog? = null

        fun show(
            client: OpdsClient,
            importEpub: (InputStream, String) -> BookDatabase.ImportedBook = { _, _ -> error("Unexpected acquisition") },
            listBooks: () -> List<BookRecord> = { emptyList() },
            openBook: ((BookRecord) -> Unit)? = null,
            isAvailable: (BookRecord) -> Boolean = { true },
        ) {
            val catalog = client.origin
            val initial = OpdsRetainedPage(catalog, client.feed(catalog), reload = { current, request -> current.feed(catalog, request) })
            instrumentation.runOnMainSync {
                val retained = OpdsRetainedSession().apply {
                    activeClient = client
                    currentUsername = client.accountName
                    history.addLast(initial)
                }
                dialog = OpdsLibraryDialog(
                    activity, ReaderTheme.LIGHT, worker, importEpub, {}, listBooks, openBook, isAvailable, retained,
                ).also { it.restoreFromRetained() }
            }
        }

        fun label(uk: String, en: String): String = AppStrings.t(activity, uk, en)

        fun await(description: String, predicate: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            do {
                if (predicate()) return
                SystemClock.sleep(35L)
            } while (SystemClock.elapsedRealtime() < deadline)
            error("Timed out waiting for $description")
        }

        fun awaitText(label: String) = await("$label to become visible") { find(label) != null }

        fun click(label: String) = await("$label to become clickable") {
            find(label, clickable = true)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }

        fun setField(hint: String, value: String) = await("$hint to become editable") {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
            find(hint, editable = true)?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        }

        private fun find(label: String, clickable: Boolean = false, editable: Boolean = false): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (node.isVisibleToUser && (!clickable || node.isClickable)) {
                    if (editable) {
                        if (node.isEditable && node.hintText?.toString() == label) return node
                    } else if (node.text?.toString()?.equals(label, ignoreCase = true) == true ||
                        node.contentDescription?.toString() == label
                    ) return node
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    visit(child)?.let { return it }
                }
                return null
            }
            return instrumentation.uiAutomation.rootInActiveWindow?.let(::visit)
        }

        fun closeDialog() {
            instrumentation.runOnMainSync {
                dialog?.close()
                dialog = null
            }
            worker.submit {}.get(5, TimeUnit.SECONDS)
        }

        override fun close() {
            try {
                closeDialog()
            } finally {
                worker.shutdownNow()
                instrumentation.runOnMainSync { activity.finish() }
            }
        }
    }

    private data class Reply(val status: Int, val contentType: String = "text/plain", val body: ByteArray = ByteArray(0))

    private class LoopbackCatalog(handler: (String, String?) -> Reply) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val origin = URI("https://catalog.test:${server.localPort}$CATALOG_PATH")
        private val serving = thread(name = "OpdsBrowserFixture", isDaemon = true) {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                try {
                    client.use { socket ->
                        socket.soTimeout = 2_000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val path = reader.readLine()?.split(' ')?.getOrNull(1) ?: return@use
                        var authorization: String? = null
                        while (true) {
                            val line = reader.readLine()?.takeUnless(String::isEmpty) ?: break
                            if (line.substringBefore(':').equals("Authorization", ignoreCase = true)) {
                                authorization = line.substringAfter(':').trim()
                            }
                        }
                        val reply = handler(path, authorization)
                        val header = "HTTP/1.1 ${reply.status} Fixture\r\nConnection: close\r\n" +
                            "Content-Type: ${reply.contentType}\r\nContent-Length: ${reply.body.size}\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(header.toByteArray(Charsets.ISO_8859_1))
                            write(reply.body)
                            flush()
                        }
                    }
                } catch (_: IOException) {
                    // The client may cancel while a response is in flight.
                }
            }
        }

        // Only the socket is mapped to diagnostic loopback. The real client still parses HTTPS
        // links and makes authorization and recovery decisions using the catalog's logical origin.
        fun client(user: String, password: String): OpdsClient = OpdsClient(origin, user, password, connect = { url ->
            check(isSameOrigin(origin, url)) { "Unexpected fixture destination" }
            val query = url.rawQuery?.let { "?$it" }.orEmpty()
            URI("http://127.0.0.1:${server.localPort}${url.rawPath}$query").toURL().openConnection() as HttpURLConnection
        })

        override fun close() {
            server.close()
            serving.join(3_000)
        }
    }

    private fun atom(title: String, next: String? = null, previous: String? = null, entry: String = ""): Reply {
        fun link(rel: String, url: String?): String = url?.let {
            "<link rel=\"$rel\" href=\"${it.replace("&", "&amp;")}\"/>"
        }.orEmpty()
        val feed = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>$title</title>${link("start", CATALOG_PATH)}${link("next", next)}${link("previous", previous)}
              $entry
            </feed>
        """.trimIndent()
        return Reply(200, "application/atom+xml", feed.toByteArray())
    }

    private fun basic(user: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun epubBytes(comment: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.setComment(comment)
            fun write(path: String, text: String) {
                val bytes = text.toByteArray()
                zip.putNextEntry(ZipEntry(path).apply {
                    time = 0L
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
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent())
            write("book.opf", """
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:test:opds</dc:identifier>
                    <dc:title>OPDS edition fixture</dc:title><dc:language>en</dc:language></metadata>
                  <manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="chapter"/></spine>
                </package>
            """.trimIndent())
            write("chapter.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>First paragraph.</p><p>Second paragraph.</p></body></html>")
        }
        return output.toByteArray()
    }
}
