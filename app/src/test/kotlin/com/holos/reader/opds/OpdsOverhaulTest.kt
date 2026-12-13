package com.holos.reader.opds

import com.holos.reader.epub.BookRecord

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsOverhaulTest {

    private class InMemoryPrefsBackend(
        initialStringSet: Map<String, Set<String>> = emptyMap(),
    ) : OpdsPrefsBackend {
        private val strings = mutableMapOf<String, String>()
        private val stringSets = initialStringSet.toMutableMap()

        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String) {
            strings[key] = value
        }
        override fun getStringSet(key: String): Set<String> = stringSets[key].orEmpty()
        override fun remove(key: String) {
            strings.remove(key)
            stringSets.remove(key)
        }
    }

    private class FakeCipher : OpdsCredentialCipher {
        override fun encrypt(plaintext: String): String =
            "iv:" + Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

        override fun decrypt(ciphertext: String): String? {
            if (!ciphertext.startsWith("iv:")) return null
            return String(Base64.getDecoder().decode(ciphertext.removePrefix("iv:")), Charsets.UTF_8)
        }
    }

    @Test
    fun catalogStoreMigratesLegacyUrlsAndPersistsMultipleCatalogsWithEncryptedCredentials() {
        val backend = InMemoryPrefsBackend(
            initialStringSet = mapOf(
                OpdsCatalogStore.KEY_LEGACY_URLS to setOf(
                    "https://legacy.example.org/opds",
                ),
            ),
        )
        val store = OpdsCatalogStore(backend, FakeCipher())

        // Legacy URL migrated on first read and legacy key cleared
        val migrated = store.listCatalogs()
        assertEquals(1, migrated.size)
        assertEquals("https://legacy.example.org/opds", migrated[0].url)
        assertEquals("legacy.example.org", migrated[0].name)
        assertFalse(migrated[0].saveCredentials)
        assertTrue(backend.getStringSet(OpdsCatalogStore.KEY_LEGACY_URLS).isEmpty())

        // Add second catalog with saved encrypted credentials
        val ranobe = store.saveCatalog(
            name = "Ranobe Workspace",
            url = "https://uck-g2-plus.tailnet-0edd.ts.net:10000/opds",
            username = "reader",
            password = "super-secret-password",
            saveCredentials = true,
            lastOpenedAtMs = 2000L,
        )
        assertTrue(ranobe.hasSavedPassword)
        assertNotNull(ranobe.encryptedPassword)
        assertFalse(ranobe.encryptedPassword!!.contains("super-secret-password"))
        assertEquals("super-secret-password", store.decryptPassword(ranobe))

        // Verify persisted JSON never contains plaintext password
        val rawJson = backend.getString(OpdsCatalogStore.KEY_CATALOGS_V1)!!
        assertFalse(rawJson.contains("super-secret-password"))

        // Re-reading from fresh store instance preserves order (most recently opened first)
        val reloaded = OpdsCatalogStore(backend, FakeCipher()).listCatalogs()
        assertEquals(2, reloaded.size)
        assertEquals("Ranobe Workspace", reloaded[0].name)
        assertEquals("super-secret-password", store.decryptPassword(reloaded[0]))

        // Editing with blank password keeps existing encrypted password when saveCredentials stays true
        val renamed = store.saveCatalog(
            id = ranobe.id,
            name = "Ranobe UA",
            url = ranobe.url,
            username = "reader",
            password = null,
            saveCredentials = true,
            preserveExistingPasswordIfBlank = true,
            lastOpenedAtMs = 3000L,
        )
        assertEquals("Ranobe UA", renamed.name)
        assertEquals("super-secret-password", store.decryptPassword(renamed))

        // Unchecking saveCredentials immediately wipes stored ciphertext & username
        val wiped = store.saveCatalog(
            id = ranobe.id,
            name = "Ranobe UA",
            url = ranobe.url,
            username = "reader",
            password = null,
            saveCredentials = false,
            lastOpenedAtMs = 4000L,
        )
        assertFalse(wiped.saveCredentials)
        assertNull(wiped.encryptedPassword)
        assertEquals("", wiped.username)
        assertEquals("", store.decryptPassword(wiped))

        // Deleting removes catalog
        assertTrue(store.deleteCatalog(ranobe.id))
        assertEquals(1, store.listCatalogs().size)
    }

    @Test
    fun remembersCredentialsOnlyForTheSameLoginAndOrigin() {
        val store = OpdsCatalogStore(InMemoryPrefsBackend(), FakeCipher())
        val original = store.saveCatalog(name = "Catalog", url = "https://a.example/opds",
            username = "reader", password = "demo", saveCredentials = true)
        val sameOrigin = store.saveCatalog(id = original.id, name = "Catalog",
            url = "https://a.example:443/new", username = "reader", saveCredentials = true)
        assertEquals("demo", store.decryptPassword(sameOrigin))
        val differentUser = store.updateCredentials(original.id, "guest", null, true)!!
        assertFalse(differentUser.hasSavedPassword)
        store.updateCredentials(original.id, "reader", "demo", true)
        val differentOrigin = store.saveCatalog(id = original.id, name = "Catalog",
            url = "https://a.example:8443/opds", username = "reader", saveCredentials = true)
        assertFalse(differentOrigin.hasSavedPassword)
    }

    @Test
    fun remembersOnlyTheImportedIdForEachAcquisition() {
        val backend = InMemoryPrefsBackend()
        val store = OpdsCatalogStore(backend, FakeCipher())
        store.rememberDownload("first-edition", "book-1")
        store.rememberDownload("second-edition", "book-2")
        val reopened = OpdsCatalogStore(backend, FakeCipher())
        assertEquals("book-1", reopened.downloadedBookId("first-edition"))
        assertEquals("book-2", reopened.downloadedBookId("second-edition"))
        assertNull(reopened.downloadedBookId("third-edition"))
    }

    @Test
    fun editionPinReassociatesOnlyTheOriginalHistoryAndSurvivesReopen() {
        val backend = InMemoryPrefsBackend()
        val store = OpdsCatalogStore(backend)
        val sameEdition = "a".repeat(64)
        val replacement = "b".repeat(64)
        val book = BookRecord("local-id", "local.epub", "Edition", "", lastBlockIndex = 7, contentSha256 = sameEdition)
        val lookup: (String) -> BookRecord? = { book.takeIf { b -> b.id == it } }
        val legacy = editionFeed().entries.single()
        val pinned = editionFeed(sameEdition)
        val pinnedEntry = pinned.entries.single()
        val replaced = editionFeed(replacement)
        val oldKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", legacy))
        val pinnedKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", pinnedEntry))

        store.rememberDownload(oldKey, book.id)
        assertEquals(book, store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, legacy, lookup))
        assertNull(store.downloadedBookId(pinnedKey))
        assertEquals(book, store.findDownloadedBook(editionCatalog, "Alice", pinned.sourceUrl, pinnedEntry, lookup))

        val reopened = OpdsCatalogStore(backend)
        assertEquals(book.id, reopened.downloadedBookId(oldKey))
        assertEquals(book.id, reopened.downloadedBookId(pinnedKey))
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", pinned.sourceUrl, pinnedEntry, lookup))
        assertEquals(pinnedEntry.copy(epub = replaced.entries.single().epub), replaced.entries.single())
        assertNull(reopened.findDownloadedBook(editionCatalog, "Alice", replaced.sourceUrl, replaced.entries.single(), lookup))
        assertNull(reopened.findDownloadedBook(editionCatalog, "Alice", pinned.sourceUrl, pinnedEntry) {
            lookup(it)?.copy(contentSha256 = replacement)
        })
    }

    @Test
    fun legacyEditionRecoveryRequiresScopeAndKnownAvailableContentNotSourceHash() {
        val digest = "a".repeat(64)
        val pinnedEntry = editionFeed(digest).entries.single()
        val legacyEntry = editionFeed().entries.single()
        val store = OpdsCatalogStore(InMemoryPrefsBackend())
        val book = BookRecord("local-id", "local.epub", "Edition", "", contentSha256 = digest)
        val lookup: (String) -> BookRecord? = { book.takeIf { b -> b.id == it } }
        val otherOrigin = URI("https://other.test")
        val otherPort = URI("https://catalog.test:8443")
        val oldKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", legacyEntry))
        val pinnedKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", pinnedEntry))
        store.rememberDownload(oldKey, book.id)
        for (account in listOf("alice", "Bob", "")) {
            assertNull(store.findDownloadedBook(editionCatalog, account, editionCatalog, pinnedEntry, lookup))
        }
        for (differentCatalog in listOf(otherOrigin, otherPort, editionCatalog.resolve("/other-catalog"))) {
            assertNull(store.findDownloadedBook(differentCatalog, "Alice", differentCatalog, pinnedEntry, lookup))
        }
        // A redirected feed cannot establish origin by claiming a same-origin rel=self.
        val redirected = editionFeed(digest, source = otherOrigin, acquisitionOrigin = editionCatalog)
        assertEquals(editionCatalog, redirected.self)
        assertNull(store.findDownloadedBook(editionCatalog, "Alice", redirected.sourceUrl, redirected.entries.single(), lookup))

        val foreignLink = editionFeed(digest, acquisitionOrigin = otherOrigin).entries.single()
        val foreignLegacy = editionFeed(acquisitionOrigin = otherOrigin).entries.single()
        store.rememberDownload(checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", foreignLegacy)), book.id)
        assertNull(store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, foreignLink, lookup))

        assertNull(store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, pinnedEntry) {
            book.copy(contentSha256 = null, sourceSha256 = digest)
        })
        assertNull(store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, pinnedEntry) { null })
        assertNull(store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, pinnedEntry.copy(summary = "Different synopsis"), lookup))
        assertNull(store.downloadedBookId(pinnedKey))
    }

    @Test
    fun nonHolosAcquisitionsStillOpenByExactLegacyKeyWithoutContentDigest() {
        val store = OpdsCatalogStore(InMemoryPrefsBackend())
        val book = BookRecord("third-party", "third-party.epub", "Edition", "")
        val thirdParty = editionFeed().entries.single().copy(id = "urn:third-party:book", epub = URI("https://cdn.test/edition.epub"))
        val legacyKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "", thirdParty))
        store.rememberDownload(legacyKey, book.id)
        assertEquals(book, store.findDownloadedBook(editionCatalog, "", editionCatalog, thirdParty) { book })
        val otherUrl = thirdParty.copy(epub = URI("${thirdParty.epub}?sha256=${"a".repeat(64)}"))
        assertNull(store.findDownloadedBook(editionCatalog, "", editionCatalog, otherUrl) { book.copy(contentSha256 = "a".repeat(64)) })
    }

    @Test
    fun pinnedHolosEditionKeepsOpenAcrossTitleSummaryAndTimestampChanges() {
        val backend = InMemoryPrefsBackend()
        val store = OpdsCatalogStore(backend)
        val sameEdition = "c".repeat(64)
        val replacement = "d".repeat(64)
        val book = BookRecord("local-id", "local.epub", "Edition", "", lastBlockIndex = 42, contentSha256 = sameEdition)
        val lookup: (String) -> BookRecord? = { book.takeIf { b -> b.id == it } }
        val baseEntry = editionFeed(sameEdition).entries.single()
        val pinnedKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", baseEntry))
        store.rememberDownload(pinnedKey, book.id)

        val reopened = OpdsCatalogStore(backend)
        // 1. Adding a same-title neighboring edition changes summary (edition disambiguation label).
        val withEditionLabel = baseEntry.copy(summary = "Edition: ${baseEntry.id} · Synopsis")
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, withEditionLabel, lookup))
        // 2. Removing that neighbor reverts summary.
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, baseEntry, lookup))
        // 3. Updating file mtime changes Atom updated timestamp.
        val updatedTimestamp = baseEntry.copy(updated = "2026-12-11T12:34:56Z")
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, updatedTimestamp, lookup))
        // 4. Changing title alone also keeps Open for the same digest-pinned edition.
        val renamedTitle = baseEntry.copy(title = "Edition (Revised Title)")
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, renamedTitle, lookup))

        // Scope and digest checks remain enforced.
        assertNull(reopened.findDownloadedBook(editionCatalog, "Bob", editionCatalog, baseEntry, lookup))
        assertNull(reopened.findDownloadedBook(URI("https://other.test/v1/opds/catalog.xml"), "Alice", URI("https://other.test/v1/opds/catalog.xml"), baseEntry, lookup))
        val replacedEntry = editionFeed(replacement).entries.single()
        assertNull(reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, replacedEntry, lookup))
        assertNull(reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, baseEntry) {
            lookup(it)?.copy(contentSha256 = replacement)
        })
    }

    @Test
    fun pre481MetadataBoundPinnedHistoryMigratesAndSurvivesSubsequentMetadataChanges() {
        val backend = InMemoryPrefsBackend()
        val store = OpdsCatalogStore(backend)
        val digest = "e".repeat(64)
        val book = BookRecord("local-id", "local.epub", "Edition", "", lastBlockIndex = 42, contentSha256 = digest)
        val lookup: (String) -> BookRecord? = { book.takeIf { b -> b.id == it } }
        val original = editionFeed(digest).entries.single()

        store.rememberDownload(pre481Key(original), book.id)

        val reopened = OpdsCatalogStore(backend)
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, original, lookup))
        val newStableKey = checkNotNull(computeOpdsAcquisitionKey(editionCatalog.toString(), "Alice", original))
        assertEquals(book.id, reopened.downloadedBookId(newStableKey))
        val afterMetadataChange = original.copy(summary = "Edition: ${original.id}", updated = "2026-12-12T00:00:00Z")
        assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, afterMetadataChange, lookup))
    }

    @Test
    fun firstRefreshWithChangedLegacyMetadataRequiresExplicitScopedLocalReuse() {
        val digest = "e".repeat(64)
        val book = BookRecord("local-id", "local.epub", "Edition", "", lastBlockIndex = 42, contentSha256 = digest)
        val lookup: (String) -> BookRecord? = { book.takeIf { b -> b.id == it } }
        val original = editionFeed(digest).entries.single()
        val foreign = URI("https://foreign.test/opds")
        val otherCatalog = editionCatalog.resolve("?lang=uk")

        for (changed in listOf(original.copy(updated = "2026-12-12T00:00:00Z"), original.copy(summary = "Edition label"))) {
            val backend = InMemoryPrefsBackend()
            val oldKey = pre481Key(original)
            backend.putString("acquisitions_v1", """{"$oldKey":"${book.id}"}""")
            val store = OpdsCatalogStore(backend)

            assertNull(store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, changed, lookup))
            assertNull(store.findDownloadedBook(editionCatalog, "Bob", editionCatalog, changed, lookup))
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", foreign, changed, book) { true })
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", null, changed, book) { true })
            val foreignLink = editionFeed(digest, acquisitionOrigin = foreign).entries.single()
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, foreignLink, book) { true })
            val malformed = changed.copy(epub = URI(checkNotNull(changed.epub).toASCIIString().dropLast(1)))
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, malformed, book) { true })
            val thirdParty = changed.copy(id = "third-party-entry")
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, thirdParty, book) { true })
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, changed, book) { false })
            val otherEdition = editionFeed("f".repeat(64)).entries.single()
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, otherEdition, book) { true })
            val sourceOnly = book.copy(contentSha256 = null, sourceSha256 = digest)
            assertNull(store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, changed, sourceOnly) { true })
            assertNull(store.findDownloadedBook(editionCatalog, "Alice", editionCatalog, changed, lookup))

            assertEquals(book, store.reuseLocalEdition(editionCatalog, "Alice", editionCatalog, changed, book) { true })
            val reopened = OpdsCatalogStore(backend)
            val refreshed = changed.copy(summary = "New summary", updated = "2026-12-13T00:00:00Z")
            assertEquals(book, reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, refreshed, lookup))
            assertNull(reopened.findDownloadedBook(editionCatalog, "Bob", editionCatalog, refreshed, lookup))
            assertNull(reopened.findDownloadedBook(otherCatalog, "Alice", otherCatalog, refreshed, lookup))
            assertNull(reopened.findDownloadedBook(editionCatalog, "Alice", editionCatalog, refreshed) { null })
            assertEquals(book.id, reopened.downloadedBookId(oldKey))
        }
    }

    // Key format written before #481 for the metadata-sensitive pinned URL.
    private fun pre481Key(original: OpdsEntry): String {
        val fields = listOf(
            editionCatalog.toString(),
            "Alice",
            checkNotNull(original.epub).toASCIIString(),
            original.id.orEmpty(),
            original.updated.orEmpty(),
            original.title.trim(),
            original.summary.orEmpty().trim(),
            original.epubLength?.toString().orEmpty(),
        )
        val identity = fields.joinToString("") { "${it.length}:$it" }
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val editionCatalog = URI("https://catalog.test/v1/opds/catalog.xml?lang=en")

    private fun editionFeed(
        digest: String? = null,
        source: URI = editionCatalog,
        acquisitionOrigin: URI = editionCatalog,
    ): OpdsFeed {
        val serverBookId = "0123456789abcdef".repeat(2)
        val download = acquisitionOrigin.resolve("/v1/opds/books/$serverBookId/download${digest?.let { "?sha256=$it" }.orEmpty()}")
        return OpdsCatalog.feed("""
            <feed xmlns="http://www.w3.org/2005/Atom">
              <link rel="self" href="$editionCatalog"/>
              <entry>
                <id>urn:holos:opds:book:$serverBookId</id>
                <title>Edition</title><summary>Synopsis</summary><updated>2026-12-07T10:00:00Z</updated>
                <link rel="http://opds-spec.org/acquisition" href="$download" type="application/epub+zip" length="1209"/>
              </entry>
            </feed>
        """.trimIndent().byteInputStream(), source)
    }

    @Test
    fun ranobeWorkspaceAtomFixtureParsesSubsectionsRelativeAcquisitionCoverLanguageAndSummary() {
        val base = URI("https://uck-g2-plus.tailnet-0edd.ts.net:10000/opds")
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom"
                  xmlns:dc="http://purl.org/dc/elements/1.1/">
              <id>urn:ranobe-workspace:opds:root</id>
              <title>Ranobe Workspace — Готові переклади (UA)</title>
              <updated>2026-12-03T18:10:00Z</updated>
              <link rel="self" href="/opds" type="application/atom+xml;profile=opds-catalog;kind=acquisition"/>
              <link rel="start" href="/opds" type="application/atom+xml;profile=opds-catalog;kind=acquisition"/>
              <link rel="subsection" href="/opds/all" type="application/atom+xml;profile=opds-catalog;kind=acquisition"
                    title="Усі переклади (включно з чернетками)"/>
              <entry>
                <id>urn:ranobe-workspace:edition:mount-hua-ua</id>
                <title>Повернення секти гори Хуа</title>
                <updated>2026-12-01T14:22:11Z</updated>
                <author><name>Biga</name></author>
                <dc:language>uk</dc:language>
                <summary>Return_Of_The_Mount_Hua_Sect_c1-491_UA.epub</summary>
                <link rel="http://opds-spec.org/acquisition"
                      href="/opds/download/mount-hua?version_id=491"
                      type="application/epub+zip"
                      title="Return_Of_The_Mount_Hua_Sect_c1-491_UA.epub"/>
                <link rel="http://opds-spec.org/image"
                      href="https://uck-g2-plus.tailnet-0edd.ts.net:10000/api/files/cover-1/download?version_id=491"
                      type="image/jpeg"/>
              </entry>
            </feed>
        """.trimIndent()

        val feed = OpdsCatalog.feed(xml.byteInputStream(), base)
        assertEquals("Ranobe Workspace — Готові переклади (UA)", feed.title)
        assertEquals(base, feed.self)
        assertEquals(base, feed.start)
        assertEquals(1, feed.subsections.size)
        assertEquals("Усі переклади (включно з чернетками)", feed.subsections[0].title)
        assertEquals(URI("https://uck-g2-plus.tailnet-0edd.ts.net:10000/opds/all"), feed.subsections[0].href)

        val entry = feed.entries.single()
        assertEquals("urn:ranobe-workspace:edition:mount-hua-ua", entry.id)
        assertEquals("Повернення секти гори Хуа", entry.title)
        assertEquals(listOf("Biga"), entry.authors)
        assertEquals("uk", entry.language)
        assertEquals("2026-12-01", formatOpdsUpdatedDate(entry.updated))
        assertEquals("Return_Of_The_Mount_Hua_Sect_c1-491_UA.epub", entry.summary)
        assertEquals("Return_Of_The_Mount_Hua_Sect_c1-491_UA.epub", entry.acquisitionTitle)
        assertEquals(
            URI("https://uck-g2-plus.tailnet-0edd.ts.net:10000/opds/download/mount-hua?version_id=491"),
            entry.epub,
        )
        assertEquals(
            URI("https://uck-g2-plus.tailnet-0edd.ts.net:10000/api/files/cover-1/download?version_id=491"),
            entry.cover,
        )
        assertEquals(entry.cover, entry.detailCover)
    }

    @Test
    fun opds2JsonFeedParsesSubsectionsLanguageUpdatedAndAcquisitionTitle() {
        val base = URI("https://catalog.example.org/opds2/root.json")
        val json = """
            {
              "metadata": {"title": "OPDS 2 Root", "numberOfItems": 1},
              "links": [
                {"rel": "self", "href": "/opds2/root.json", "type": "application/opds+json"},
                {"rel": "start", "href": "/opds2/root.json", "type": "application/opds+json"},
                {"rel": "subsection", "href": "/opds2/drafts.json", "type": "application/opds+json", "title": "Drafts"}
              ],
              "publications": [
                {
                  "metadata": {
                    "identifier": "urn:book:42",
                    "title": "5 Centimeters per Second",
                    "author": [{"name": "Makoto Shinkai"}],
                    "language": ["uk"],
                    "modified": "2026-12-04T01:00:00Z",
                    "description": "Translated edition"
                  },
                  "images": [
                    {"href": "/covers/thumb.jpg", "type": "image/jpeg"},
                    {"href": "/covers/full.jpg", "type": "image/jpeg"}
                  ],
                  "links": [
                    {"rel": "http://opds-spec.org/acquisition", "href": "/books/5cm.epub", "type": "application/epub+zip", "title": "5cm_UA.epub"}
                  ]
                }
              ]
            }
        """.trimIndent()

        val feed = OpdsCatalog.feed(json.byteInputStream(), base)
        assertEquals(1, feed.subsections.size)
        assertEquals("Drafts", feed.subsections[0].title)
        assertEquals(URI("https://catalog.example.org/opds2/drafts.json"), feed.subsections[0].href)

        val entry = feed.entries.single()
        assertEquals("urn:book:42", entry.id)
        assertEquals("uk", entry.language)
        assertEquals("2026-12-04", formatOpdsUpdatedDate(entry.updated))
        assertEquals("5cm_UA.epub", entry.acquisitionTitle)
        assertEquals(URI("https://catalog.example.org/covers/thumb.jpg"), entry.cover)
        assertEquals(URI("https://catalog.example.org/covers/full.jpg"), entry.detailCover)
    }

    @Test
    fun coverImageRequestsAttachBasicAuthOnlyOnSameOrigin() {
        val origin = URI("https://uck-g2-plus.tailnet-0edd.ts.net:10000/opds")
        val seenAuthHeaders = mutableMapOf<URI, String?>()
        val fakeImageBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

        val client = OpdsClient(
            origin = origin,
            username = "alice",
            password = "secret",
            connect = { uri ->
                object : HttpURLConnection(uri.toURL()) {
                    private val headers = mutableMapOf<String, String>()
                    override fun setRequestProperty(key: String?, value: String?) {
                        if (key != null && value != null) headers[key] = value
                    }
                    override fun getResponseCode(): Int {
                        seenAuthHeaders[uri] = headers["Authorization"]
                        return 200
                    }
                    override fun getContentType(): String = "image/jpeg"
                    override fun getContentLengthLong(): Long = fakeImageBytes.size.toLong()
                    override fun getInputStream(): InputStream = ByteArrayInputStream(fakeImageBytes)
                    override fun disconnect() {}
                    override fun usingProxy(): Boolean = false
                    override fun connect() {}
                }
            },
        )

        val sameOriginCover = URI("https://uck-g2-plus.tailnet-0edd.ts.net:10000/api/files/1/download?version_id=2")
        val differentPortCover = URI("https://uck-g2-plus.tailnet-0edd.ts.net:10443/covers/1.jpg")
        val thirdPartyCover = URI("https://cdn.other-domain.example/covers/1.jpg")

        assertArrayEquals(fakeImageBytes, client.fetchImageBytes(sameOriginCover))
        assertArrayEquals(fakeImageBytes, client.fetchImageBytes(differentPortCover))
        assertArrayEquals(fakeImageBytes, client.fetchImageBytes(thirdPartyCover))

        assertTrue(isSameOrigin(origin, sameOriginCover))
        assertFalse(isSameOrigin(origin, differentPortCover))
        assertFalse(isSameOrigin(origin, thirdPartyCover))

        assertNotNull("Expected Authorization header on same-origin cover", seenAuthHeaders[sameOriginCover])
        assertTrue(seenAuthHeaders[sameOriginCover]!!.startsWith("Basic "))
        assertNull("Must NOT send Authorization header to different port", seenAuthHeaders[differentPortCover])
        assertNull("Must NOT send Authorization header to third-party domain", seenAuthHeaders[thirdPartyCover])
    }

    @Test
    fun clientSideFilterMatchesTitleAuthorSummarySeriesAndLanguage() {
        val entries = listOf(
            OpdsEntry(
                title = "Повернення секти гори Хуа",
                authors = listOf("Biga"),
                summary = "Return_Of_The_Mount_Hua_Sect_c1-491_UA.epub",
                catalog = null,
                epub = URI("https://catalog.test/1.epub"),
                language = "uk",
            ),
            OpdsEntry(
                title = "5 Centimeters per Second",
                authors = listOf("Makoto Shinkai"),
                summary = "Three interconnected tales",
                catalog = null,
                epub = URI("https://catalog.test/2.epub"),
                series = "Shinkai Works",
                language = "en",
            ),
        )

        assertEquals(2, filterOpdsEntries(entries, "").size)
        assertEquals(1, filterOpdsEntries(entries, "хуа").size)
        assertEquals("Повернення секти гори Хуа", filterOpdsEntries(entries, "mount hua")[0].title)
        assertEquals("5 Centimeters per Second", filterOpdsEntries(entries, "shinkai en")[0].title)
        assertEquals(0, filterOpdsEntries(entries, "nonexistent").size)
    }

    @Test
    fun r651_clientSideFilterMatchesCanonicalNfcAndNfdEquivalentsWithoutConflatingDistinctLetters() {
        val nfdTitle = "Украі\u0308нські казки" // NFD і + U+0308
        val nfcTitle = "Київські легенди"     // NFC ї
        val plainITitle = "Книга про місто"   // plain і without diaeresis
        val nfdAuthor = "Іван Франко-Киі\u0308в"
        val nfcAuthor = "Олена Їжак"
        val epub1 = URI("https://catalog.test/nfd.epub")
        val epub2 = URI("https://catalog.test/nfc.epub")
        val epub3 = URI("https://catalog.test/plain-i.epub")

        val entries = listOf(
            OpdsEntry(title = nfdTitle, authors = listOf(nfdAuthor), summary = null, catalog = null, epub = epub1),
            OpdsEntry(title = nfcTitle, authors = listOf(nfcAuthor), summary = null, catalog = null, epub = epub2),
            OpdsEntry(title = plainITitle, authors = listOf("Автор"), summary = null, catalog = null, epub = epub3),
        )
        val unsupported = listOf(
            OpdsUnsupportedEntry(title = "Аудіо Украі\u0308на", authors = listOf(nfcAuthor), reason = OpdsUnsupportedReason.PROTECTED_OR_INDIRECT),
            OpdsUnsupportedEntry(title = "Київський архів", authors = listOf(nfdAuthor), reason = OpdsUnsupportedReason.PURCHASE),
        )

        // NFC query matches NFD title and preserves original display text & link identity
        val nfcHits = filterOpdsEntries(entries, "українські")
        assertEquals(1, nfcHits.size)
        assertEquals(nfdTitle, nfcHits[0].title)
        assertEquals(epub1, nfcHits[0].epub)

        // NFD query matches NFC title
        val nfdHits = filterOpdsEntries(entries, "Киі\u0308вські")
        assertEquals(1, nfdHits.size)
        assertEquals(nfcTitle, nfdHits[0].title)
        assertEquals(epub2, nfdHits[0].epub)

        // Multi-token cross-field query across NFD title + NFC query + NFD author
        val crossHits = filterOpdsEntries(entries, "українські київ")
        assertEquals(1, crossHits.size)
        assertEquals(epub1, crossHits[0].epub)

        // Unsupported entries match in both NFC <-> NFD directions
        assertEquals(1, filterOpdsUnsupportedEntries(unsupported, "україна").size)
        assertEquals(1, filterOpdsUnsupportedEntries(unsupported, "Киі\u0308вський").size)

        // Distinct letters: ї must NOT match plain і, and plain і must NOT match ї
        assertEquals(0, filterOpdsEntries(listOf(entries[2]), "ї").size)
        assertEquals(0, filterOpdsEntries(listOf(entries[0]), "украінські").size)
    }

    @Test
    fun r657_holosOpdsMountPrefixRecognizesTerminalRouteAcrossOverlappingMounts() {
        val bookId = "a".repeat(32)
        val sha = "b".repeat(64)
        val cases = listOf(
            "https://lib.example/v1/opds/catalog.xml" to "",
            "https://lib.example/shelf/v1/opds/catalog.xml" to "/shelf",
            "https://lib.example/tenant/v1/opds-archive/v1/opds/catalog.xml" to "/tenant/v1/opds-archive",
            "https://lib.example/tenant/v1/opds/archive/v1/opds/catalog.xml" to "/tenant/v1/opds/archive",
            "https://lib.example/v1/opds/shelf/v1/opds/catalog.xml" to "/v1/opds/shelf",
            "https://lib.example/tenant/v1/opds/archive/v1/opds" to "/tenant/v1/opds/archive",
            "https://lib.example/tenant/v1/opds/archive/v1/opds/" to "/tenant/v1/opds/archive",
        )
        for ((catalogUrlStr, expectedPrefix) in cases) {
            val catalogUrl = URI(catalogUrlStr)
            assertEquals("mount for $catalogUrlStr", expectedPrefix, holosOpdsMountPrefix(catalogUrl))

            val acqUrl = URI("https://lib.example$expectedPrefix/v1/opds/books/$bookId/download?sha256=$sha")
            val entry = OpdsEntry(
                title = "Original Title",
                authors = listOf("Author"),
                summary = null,
                catalog = null,
                epub = acqUrl,
                id = "urn:holos:opds:book:$bookId",
            )
            assertEquals(sha, entry.selectedHolosEditionDigest(catalogUrl, catalogUrl))

            // Explicit Refresh on page 2 drops `rev` while keeping `page` and `page_size`
            val page2 = URI("https://lib.example$expectedPrefix/v1/opds/catalog.xml?page=2&page_size=20&rev=abc123")
            val feed = OpdsFeed(
                title = "Holos Library",
                entries = listOf(entry),
                next = null,
                search = null,
                start = URI("https://lib.example$expectedPrefix/v1/opds/catalog.xml"),
            )
            val refreshed = resolveHolosRefreshUrl(catalogUrl, page2, feed)
            assertEquals("https://lib.example$expectedPrefix/v1/opds/catalog.xml?page=2&page_size=20", refreshed.toASCIIString())

            // History lookup survives a display-title-only change when edition SHA matches
            val renamed = entry.copy(title = "Updated Display Title")
            assertEquals(sha, renamed.selectedHolosEditionDigest(catalogUrl, catalogUrl))
        }

        // Third-party feed Refresh remains unchanged
        val thirdPartyOrigin = URI("https://third.example/opds/catalog.xml")
        val thirdPartyPage = URI("https://third.example/opds/catalog.xml?page=2&rev=keepme")
        val thirdPartyFeed = OpdsFeed(title = "Other", entries = emptyList(), next = null, search = null)
        assertEquals(thirdPartyPage, resolveHolosRefreshUrl(thirdPartyOrigin, thirdPartyPage, thirdPartyFeed))
    }

    @Test
    fun coverInSampleSizeDownsamplesLargeImagesSafely() {
        assertEquals(1, OpdsCoverLoader.computeInSampleSize(120, 180, 144, 210))
        assertEquals(8, OpdsCoverLoader.computeInSampleSize(1600, 2400, 144, 210))
        assertEquals(1, OpdsCoverLoader.computeInSampleSize(0, 0, 144, 210))
    }
}
