package com.holos.reader.opds

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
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
    ) : HttpsURLConnection(uri.toURL()) {
        override fun getResponseCode() = code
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
}
