package com.holos.reader.opds

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsResilienceAndAuthTest {
    private val source = URI("https://catalog.test/opds/feed")

    @Test
    fun atomFeedParsesFacetsCoversSeriesAlternatesAndUnsupportedProtectedLinks() {
        val feed = OpdsCatalog.feed("""
            <feed xmlns="http://www.w3.org/2005/Atom"
                  xmlns:opds="http://opds-spec.org/2010/catalog"
                  xmlns:thr="http://purl.org/syndication/thread/1.0"
                  xmlns:dcterms="http://purl.org/dc/terms/">
              <title>Starlight Catalog</title>
              <link rel="http://opds-spec.org/facet" href="/opds/all" title="All Books"
                    opds:facetGroup="Series" opds:activeFacet="true" thr:count="3"/>
              <link rel="http://opds-spec.org/facet" href="/opds/series/starlight" title="Starlight Chronicles"
                    opds:facetGroup="Series" thr:count="2"/>
              <entry>
                <title>Dawn Over Kyiv</title>
                <author><name>Olena Koval</name></author>
                <dcterms:isPartOf>Starlight Chronicles</dcterms:isPartOf>
                <link rel="http://opds-spec.org/image/thumbnail" type="image/png" href="/covers/dawn-thumb.png"/>
                <link rel="http://opds-spec.org/image" type="image/png" href="/covers/dawn.png"/>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/books/dawn-mirror.epub"/>
                <link rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip" href="/books/dawn.epub"/>
              </entry>
              <entry>
                <title>Locked Edition</title>
                <author><name>DRM Publisher</name></author>
                <link rel="http://opds-spec.org/acquisition/borrow" type="application/epub+zip" href="/books/locked.epub"/>
              </entry>
              <entry>
                <title>Indirect DRM Edition</title>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/books/indirect.epub">
                  <opds:indirectAcquisition type="application/vnd.adobe.adept+xml"/>
                </link>
              </entry>
            </feed>
        """.trimIndent().byteInputStream(), source)

        assertEquals(2, feed.facets.size)
        assertEquals("Series", feed.facets[0].group)
        assertEquals("All Books", feed.facets[0].title)
        assertTrue(feed.facets[0].active)
        assertEquals(3L, feed.facets[0].count)
        assertEquals(URI("https://catalog.test/opds/series/starlight"), feed.facets[1].href)
        assertFalse(feed.facets[1].active)

        val book = feed.entries.single()
        assertEquals("Dawn Over Kyiv", book.title)
        assertEquals("Starlight Chronicles", book.series)
        assertEquals(URI("https://catalog.test/covers/dawn-thumb.png"), book.cover)
        assertEquals(URI("https://catalog.test/books/dawn.epub"), book.epub)
        assertEquals(listOf(URI("https://catalog.test/books/dawn-mirror.epub")), book.epubAlternates)
        assertEquals(
            listOf(URI("https://catalog.test/books/dawn.epub"), URI("https://catalog.test/books/dawn-mirror.epub")),
            book.allEpubLinks,
        )

        assertEquals(2, feed.unsupported.size)
        assertEquals(OpdsUnsupportedReason.LOAN, feed.unsupported[0].reason)
        assertEquals(OpdsUnsupportedReason.PROTECTED_OR_INDIRECT, feed.unsupported[1].reason)
    }

    @Test
    fun jsonFeedParsesSeriesPositionCoversFacetsAndUnsupportedEntries() {
        val feed = OpdsCatalog.feed("""
            {
              "metadata": {"title": "OPDS 2 Library"},
              "facets": [
                {
                  "metadata": {"title": "Series"},
                  "links": [
                    {"rel": "self", "title": "All", "href": "/opds/v2", "type": "application/opds+json", "properties": {"numberOfItems": 2}},
                    {"title": "Starlight Chronicles", "href": "/opds/v2/starlight", "type": "application/opds+json", "properties": {"numberOfItems": 1}}
                  ]
                }
              ],
              "publications": [
                {
                  "metadata": {
                    "title": "Dusk Over Lviv",
                    "author": {"name": "Olena Koval"},
                    "belongsTo": {"series": {"name": "Starlight Chronicles", "position": 2}}
                  },
                  "images": [{"href": "/covers/dusk.png", "type": "image/png"}],
                  "links": [
                    {"rel": "http://opds-spec.org/acquisition", "href": "/books/dusk-alt.epub", "type": "application/epub+zip"},
                    {"rel": "http://opds-spec.org/acquisition/open-access", "href": "/books/dusk.epub", "type": "application/epub+zip"}
                  ]
                },
                {
                  "metadata": {"title": "Paid Book"},
                  "links": [
                    {"rel": "http://opds-spec.org/acquisition/buy", "href": "/books/paid.epub", "type": "application/epub+zip"}
                  ]
                }
              ]
            }
        """.trimIndent().byteInputStream(), source)

        assertEquals(2, feed.facets.size)
        assertTrue(feed.facets[0].active)
        assertEquals(2L, feed.facets[0].count)
        val book = feed.entries.first { it.epub != null }
        assertEquals("Starlight Chronicles", book.series)
        assertEquals("2", book.seriesPosition)
        assertEquals(URI("https://catalog.test/covers/dusk.png"), book.cover)
        assertEquals(URI("https://catalog.test/books/dusk.epub"), book.epub)
        assertEquals(listOf(URI("https://catalog.test/books/dusk-alt.epub")), book.epubAlternates)
        assertEquals(1, feed.unsupported.size)
        assertEquals(OpdsUnsupportedReason.PURCHASE, feed.unsupported.single().reason)
    }

    @Test
    fun clientParsesOpdsAuthDocumentOn401WithoutLeakingCredentials() {
        val authJson = """
            {
              "id": "https://catalog.test/opds/auth",
              "title": "Private Catalog",
              "description": "Sign in with your library credentials.",
              "authentication": [
                {"type": "http://opds-spec.org/auth/basic"}
              ]
            }
        """.trimIndent().toByteArray()
        val secretPass = "SuperSecretExpiredPass99!"
        val client = OpdsClient(source, "reader", secretPass) { uri ->
            Response(uri, code = 401, contentType = OpdsAuthDocument.MIME, errorBody = authJson)
        }
        val error = assertThrows(OpdsHttpException::class.java) { client.feed(source) }
        assertEquals(401, error.status)
        assertNotNull(error.authDocument)
        assertEquals("Private Catalog", error.authDocument?.title)
        assertTrue(error.authDocument?.supportsBasic == true)
        assertFalse(error.message.orEmpty().contains(secretPass))
    }

    @Test
    fun acquireAnyFallsBackToAlternateEpubLinkOnTransientErrorButNotOn401() {
        val primary = URI("https://catalog.test/books/primary.epub")
        val mirror = URI("https://catalog.test/books/mirror.epub")
        val payload = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val client = OpdsClient(source) { uri ->
            if (uri == primary) Response(uri, code = 503) else Response(uri, code = 200, body = payload)
        }
        val downloaded = client.acquireAny(listOf(primary, mirror)) { it.readBytes() }
        assertArrayEquals(payload, downloaded)

        var mirrorCalled = false
        val authClient = OpdsClient(source) { uri ->
            if (uri == mirror) mirrorCalled = true
            Response(uri, code = 401)
        }
        val err = assertThrows(OpdsHttpException::class.java) {
            authClient.acquireAny(listOf(primary, mirror)) { it.readBytes() }
        }
        assertEquals(401, err.status)
        assertFalse(mirrorCalled)
    }

    @Test
    fun r458_sameOriginEditionChangeStopsImportUntilUserAcquiresRefreshedEntry() {
        val initial = "EPUB-v1".toByteArray()
        val epubPath = "/v1/opds/books/book-id/download"
        val alternate = source.resolve("/books/alternate.epub")
        fun editionUrl(bytes: ByteArray): URI {
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            return source.resolve("$epubPath?sha256=$hash")
        }

        for (replacement in listOf("EPUB-v2", "EPUB-v2-longer").map { it.toByteArray() }) {
            var current = initial
            val requested = mutableListOf<URI>()
            val imported = mutableListOf<ByteArray>()
            val client = OpdsClient(source, "reader", "password") { uri ->
                requested += uri
                val currentUrl = editionUrl(current)
                when (uri) {
                    source -> Response(uri, contentType = "application/atom+xml", body = """
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>Test catalog</title>
                          <link rel="start" href="$source"/>
                          <entry>
                            <id>book-id</id>
                            <title>Book</title>
                            <link rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip" href="$currentUrl"/>
                            <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="$alternate"/>
                          </entry>
                        </feed>
                    """.trimIndent().toByteArray())
                    currentUrl -> Response(uri, contentType = "application/epub+zip", body = current)
                    editionUrl(initial) -> Response(uri, 410, "application/json", errorBody = STALE_EDITION_JSON.toByteArray())
                    alternate -> Response(uri, contentType = "application/epub+zip", body = initial)
                    else -> error("Unexpected catalog request: $uri")
                }
            }

            val browse = client.feed(source)
            val stale = browse.entries.single()
            assertEquals(editionUrl(initial), stale.epub)
            current = replacement
            val error = assertThrows(OpdsHttpException::class.java) {
                client.acquireAny(stale.allEpubLinks) { imported.add(it.readBytes()) }
            }
            assertEquals("opds_edition_changed", error.errorCode)
            assertEquals(stale.epub, error.responseUrl)
            assertTrue(isOpdsStaleEditionAcquisitionError(client.origin, error))
            assertEquals(listOf(source, stale.epub), requested)
            assertTrue(imported.isEmpty())

            val fresh = client.feed(checkNotNull(browse.start)).entries.single()
            assertEquals(editionUrl(replacement), fresh.epub)
            assertTrue(imported.isEmpty())

            client.acquireAny(fresh.allEpubLinks) { imported.add(it.readBytes()) }
            assertArrayEquals(replacement, imported.single())
            assertEquals(listOf(source, stale.epub, source, fresh.epub), requested)
        }
    }

    @Test
    fun r458_editionCodeAtAlternateOriginDoesNotStopFallbackOrReceiveCredentials() {
        val primary = source.resolve("/books/redirected.epub")
        val otherOrigin = URI("https://catalog.test:8443/books/expired.epub")
        val alternate = source.resolve("/books/alternate.epub")
        val payload = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val requests = mutableListOf<Pair<URI, String?>>()
        val client = OpdsClient(source, "reader", "password") { uri ->
            val response = when (uri) {
                primary -> Response(uri, 302, location = otherOrigin)
                otherOrigin -> Response(uri, 410, "application/json", errorBody = STALE_EDITION_JSON.toByteArray())
                alternate -> Response(uri, body = payload)
                else -> error("Unexpected acquisition: $uri")
            }
            response.recordRequest = { requests += uri to it }
            response
        }

        assertArrayEquals(payload, client.acquireAny(listOf(primary, alternate)) { it.readBytes() })
        assertEquals(
            listOf(primary to "Basic cmVhZGVyOnBhc3N3b3Jk", otherOrigin to null, alternate to "Basic cmVhZGVyOnBhc3N3b3Jk"),
            requests,
        )

        val finalError = assertThrows(OpdsHttpException::class.java) {
            client.acquireAny(listOf(primary)) { error("Expired acquisition supplied EPUB bytes") }
        }
        assertEquals(otherOrigin, finalError.responseUrl)
        assertEquals("opds_edition_changed", finalError.errorCode)
        assertFalse(isOpdsStaleEditionAcquisitionError(client.origin, finalError))
    }

    @Test
    fun r458_ordinaryAndNonExact410ResponsesKeepAlternateAcquisition() {
        val primary = source.resolve("/books/gone.epub")
        val alternate = source.resolve("/books/alternate.epub")
        val payload = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        for (body in listOf(
            "<html>opds_edition_changed</html>",
            """{"error":"opds_edition_changed "}""",
            """{"error":"opds_snapshot_expired"}""",
            """{"code":"opds_edition_changed"}""",
        )) {
            val client = OpdsClient(source) { uri ->
                if (uri == primary) Response(uri, 410, "application/json", errorBody = body.toByteArray())
                else Response(uri, body = payload)
            }
            assertArrayEquals(body, payload, client.acquireAny(listOf(primary, alternate)) { it.readBytes() })
        }
    }

    @Test
    fun authDocumentRejectsUnsupportedOnlyFlowCleanly() {
        val doc = OpdsAuthDocument.parse("""
            {"title":"OAuth Library","authentication":[{"type":"http://opds-spec.org/auth/oauth/implicit"}]}
        """.trimIndent())
        assertNotNull(doc)
        assertFalse(doc!!.supportsBasic)
        assertEquals(listOf("http://opds-spec.org/auth/oauth/implicit"), doc.unsupportedFlows)
        assertNull(OpdsAuthDocument.parse("not json"))
    }

    @Test
    fun acquireAnyFallsBackOnSocketTimeoutButAbortsOnExplicitCancel() {
        val primary = URI("https://catalog.test/books/slow-primary.epub")
        val mirror = URI("https://catalog.test/books/mirror.epub")
        val payload = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val timeoutClient = OpdsClient(source) { uri ->
            if (uri == primary) throw java.net.SocketTimeoutException("primary stalled")
            Response(uri, code = 200, body = payload)
        }
        val downloaded = timeoutClient.acquireAny(listOf(primary, mirror)) { it.readBytes() }
        assertArrayEquals(payload, downloaded)

        var mirrorCalled = false
        val request = OpdsRequest()
        val cancelledClient = OpdsClient(source) { uri ->
            if (uri == primary) {
                request.cancel()
                throw java.net.SocketTimeoutException("cancelled while reading")
            }
            mirrorCalled = true
            Response(uri, code = 200, body = payload)
        }
        assertThrows(java.io.InterruptedIOException::class.java) {
            cancelledClient.acquireAny(listOf(primary, mirror), request) { it.readBytes() }
        }
        assertFalse(mirrorCalled)
    }

    @Test
    fun acquireRejectsTruncatedStreamWhenContentLengthExceedsDeliveredBytes() {
        val truncated = URI("https://catalog.test/books/truncated.epub")
        val partial = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x14, 0x00)
        val client = OpdsClient(source) { uri ->
            Response(uri, code = 200, body = partial, declaredLength = 4096L)
        }
        assertThrows(java.io.EOFException::class.java) {
            client.acquire(truncated) { it.readBytes() }
        }
    }

    @Test
    fun atomFeedHandlesMissingMetadataAndNativeServer20AuthDocument() {
        val feed = OpdsCatalog.feed("""
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/books/nameless.epub"/>
              </entry>
            </feed>
        """.trimIndent().byteInputStream(), source)
        assertEquals("", feed.title)
        val entry = feed.entries.single()
        assertEquals("Untitled", entry.title)
        assertTrue(entry.authors.isEmpty())
        assertNull(entry.summary)
        assertEquals(URI("https://catalog.test/books/nameless.epub"), entry.epub)

        val nativeAuth = OpdsAuthDocument.parse(
            """{"error":"unauthorized","id":"urn:holos:opds:auth","title":"Holos Library","authentication":[{"type":"http://opds-spec.org/auth/basic"}]}"""
        )
        assertNotNull(nativeAuth)
        assertEquals("Holos Library", nativeAuth?.title)
        assertTrue(nativeAuth?.supportsBasic == true)
        assertTrue(nativeAuth?.unsupportedFlows.orEmpty().isEmpty())
    }

    private class Response(
        uri: URI,
        private val code: Int = 200,
        private val contentType: String? = null,
        private val body: ByteArray = byteArrayOf(),
        private val errorBody: ByteArray = byteArrayOf(),
        private val declaredLength: Long = -1L,
        private val location: URI? = null,
    ) : HttpsURLConnection(uri.toURL()) {
        var recordRequest: ((String?) -> Unit)? = null
        private var authorization: String? = null

        override fun setRequestProperty(name: String?, value: String?) {
            if (name.equals("Authorization", ignoreCase = true)) authorization = value
        }

        override fun getResponseCode(): Int {
            recordRequest?.invoke(authorization)
            return code
        }

        override fun getHeaderField(name: String?): String? =
            if (name.equals("Location", ignoreCase = true)) location?.toASCIIString() else null
        override fun getContentType() = contentType
        override fun getContentLengthLong() = declaredLength
        override fun getInputStream() = ByteArrayInputStream(body)
        override fun getErrorStream() = if (errorBody.isEmpty()) null else ByteArrayInputStream(errorBody)
        override fun disconnect() = Unit
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    private companion object {
        const val STALE_EDITION_JSON = """{"error":"opds_edition_changed"}"""
    }
}
