package com.holos.reader.opds

import java.io.IOException
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.SAXException

class OpdsCatalogTest {
    private val source = URI("https://catalog.test/opds/feed?before=1")

    @Test
    fun navigationAndStandardMetadataResolveAgainstFeedAndXmlBase() {
        val result = parse("""
            <title>Catalog</title>
            <link rel="next" href="?page=2"/>
            <link rel="search" type="application/opensearchdescription+xml" href="search.xml"/>
            <entry>
                <title>By author</title>
                <link rel="subsection" type="application/atom+xml;profile=opds-catalog" href="authors"/>
            </entry>
            <entry xml:base="/books/">
                <title>Лісова пісня</title>
                <author><name>Леся Українка</name></author>
                <summary type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml">A <b>book</b>.</div></summary>
                <link rel="http://opds-spec.org/acquisition/sample" type="application/epub+zip" href="sample.epub"/>
                <link rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip" href="book.epub"/>
            </entry>
            <entry>
                <title>Unsupported book</title>
                <link rel="http://opds-spec.org/acquisition" type="application/pdf" href="book.pdf"/>
            </entry>
        """)
        assertEquals("Catalog", result.title)
        assertEquals(URI("https://catalog.test/opds/feed?page=2"), result.next)
        assertEquals(OpdsSearch.Description(URI("https://catalog.test/opds/search.xml")), result.search)
        assertEquals(2, result.entries.size)
        assertEquals(URI("https://catalog.test/opds/authors"), result.entries[0].catalog)
        val book = result.entries[1]
        assertEquals("Лісова пісня", book.title)
        assertEquals(listOf("Леся Українка"), book.authors)
        assertEquals("A book.", book.summary)
        assertEquals(URI("https://catalog.test/books/book.epub"), book.epub)
    }

    @Test
    fun openSearchEncodesTermsWithoutChangingTheUrlStructure() {
        val input = """
            <OpenSearchDescription xmlns="http://a9.com/-/spec/opensearch/1.1/">
              <Url type="text/html" template="/web?q={searchTerms}"/>
              <Url type="application/atom+xml;profile=opds-catalog" template="results?q={searchTerms}&amp;lang={language?}"/>
            </OpenSearchDescription>
        """.trimIndent().byteInputStream()
        assertEquals(
            URI("https://catalog.test/opds/results?q=%D0%BB%D1%96%D1%81%20%26%20%23&lang="),
            OpdsCatalog.search(input, source, "ліс & #"),
        )
    }

    @Test
    fun calibreSearchTemplateLoadsResultsDirectly() {
        val feed = parse("""<link rel="search" href="/opds/search/{searchTerms}?library_id=books"/>""")
        val expected = URI("https://catalog.test/opds/search/sea%20%2F%20sky?library_id=books")
        val client = OpdsClient(source) { url ->
            assertEquals(expected, url)
            Response(url, 200, body = atom("<title>Search results</title>").toByteArray())
        }
        assertEquals("Search results", client.search(requireNotNull(feed.search), "sea / sky").title)
    }

    @Test
    fun malformedFeedsAndUnsafeLinksFailClosed() {
        assertThrows(SAXException::class.java) {
            OpdsCatalog.feed("""<!DOCTYPE feed [<!ENTITY external SYSTEM "file:///secret">]>
                <feed xmlns="http://www.w3.org/2005/Atom"><title>&external;</title></feed>
            """.trimIndent().byteInputStream(), source)
        }
        assertThrows(SAXException::class.java) {
            OpdsCatalog.feed("<feed>".byteInputStream(), source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpdsCatalog.feed("<html/>".byteInputStream(), source)
        }
        assertTrue(parse("""
            <entry>
                <title>Unsafe</title>
                <link type="application/atom+xml" href="https://user:password@catalog.test/feed"/>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="http://catalog.test/file"/>
            </entry>
        """).entries.isEmpty())
    }

    @Test
    fun tlsCredentialsStayOnTheConfiguredOriginAcrossRedirects() {
        val first = Response(source, 302, "/opds/login")
        val second = Response(URI("https://catalog.test/opds/login"), 307, "https://downloads.test/feed")
        val third = Response(URI("https://downloads.test/feed"), 200, body = atom("<title>Books</title>").toByteArray())
        val replies = ArrayDeque(listOf(first, second, third))
        val client = OpdsClient(source, "reader", "secret") { url ->
            replies.removeFirst().also { assertEquals(it.url.toURI(), url) }
        }
        assertEquals("Books", client.feed(source).title)
        assertEquals("Basic cmVhZGVyOnNlY3JldA==", first.getRequestProperty("Authorization"))
        assertEquals(first.getRequestProperty("Authorization"), second.getRequestProperty("Authorization"))
        assertNull(third.getRequestProperty("Authorization"))
        assertTrue(listOf(first, second, third).all { it.disconnected && !it.instanceFollowRedirects })
    }

    @Test
    fun rejectsDowngradesAndOversizedFeedsAndStreamsEpubBytesToImporter() {
        val insecure = Response(source, 302, "http://catalog.test/opds")
        assertThrows(IOException::class.java) { OpdsClient(source) { insecure }.feed(source) }

        val oversized = Response(source, 200, body = ByteArray(2 * 1024 * 1024 + 1) { ' '.code.toByte() })
        assertThrows(IOException::class.java) { OpdsClient(source) { oversized }.feed(source) }
        assertTrue(oversized.disconnected)

        val bytes = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val epub = Response(source, 200, body = bytes)
        assertArrayEquals(bytes, OpdsClient(source) { epub }.acquire(source) { it.readBytes() })
        assertTrue(epub.disconnected)
    }

    @Test
    fun r589_localFilterMatchesInformationalAndAcquisitionRowsAcrossAtomAndOpds2() {
        val atomLoanOnly = parse("""
            <title>Library</title>
            <entry>
              <title>Blue Lake</title>
              <author><name>Nat</name></author>
              <link rel="http://opds-spec.org/acquisition/borrow" type="text/html" href="/loan"/>
            </entry>
        """.trimIndent())
        assertEquals(0, atomLoanOnly.entries.size)
        assertEquals(1, opdsVisibleListingCount(atomLoanOnly))

        for (query in listOf("", "Blue Lake", "Nat", "lake NAT", "  bLuE  ")) {
            val page = filterOpdsFeedPage(atomLoanOnly, query)
            assertFalse("Expected match for '$query'", page.isEmpty)
            assertTrue(page.entries.isEmpty())
            val item = page.unsupported.single()
            assertEquals("Blue Lake", item.title)
            assertEquals(listOf("Nat"), item.authors)
            assertEquals(OpdsUnsupportedReason.LOAN, item.reason)
        }
        assertTrue(filterOpdsFeedPage(atomLoanOnly, "Red River").isEmpty)
        assertEquals(1, filterOpdsFeedPage(atomLoanOnly, "").visibleCount)

        val opds2Mixed = OpdsCatalog.feed(
            """
            {
              "metadata": {"title": "Mixed"},
              "publications": [
                {
                  "metadata": {"title": "Blue Lake Guide", "author": "Ava"},
                  "links": [{"rel": "http://opds-spec.org/acquisition/open-access", "type": "application/epub+zip", "href": "/guide.epub"}]
                },
                {
                  "metadata": {"title": "Blue Lake", "author": "Nat"},
                  "links": [{"rel": "http://opds-spec.org/acquisition/borrow", "type": "text/html", "href": "/loan"}]
                },
                {
                  "metadata": {"title": "Silver Ridge", "author": "Nat"},
                  "links": [{"rel": "http://opds-spec.org/acquisition/buy", "type": "text/html", "href": "/buy"}]
                }
              ]
            }
            """.trimIndent().byteInputStream(),
            source,
        )
        assertEquals(3, opdsVisibleListingCount(opds2Mixed))

        val byTitle = filterOpdsFeedPage(opds2Mixed, "BLUE lake")
        assertEquals(listOf("Blue Lake Guide"), byTitle.entries.map { it.title })
        assertEquals(listOf("Blue Lake"), byTitle.unsupported.map { it.title })
        assertEquals(OpdsUnsupportedReason.LOAN, byTitle.unsupported.single().reason)

        val byAuthorAndTitle = filterOpdsFeedPage(opds2Mixed, "nat ridge")
        assertTrue(byAuthorAndTitle.entries.isEmpty())
        assertEquals(listOf("Silver Ridge"), byAuthorAndTitle.unsupported.map { it.title })
        assertEquals(OpdsUnsupportedReason.PURCHASE, byAuthorAndTitle.unsupported.single().reason)

        assertTrue(filterOpdsFeedPage(opds2Mixed, "nonexistent token").isEmpty)
        assertEquals(3, filterOpdsFeedPage(opds2Mixed, "").visibleCount)
    }

    private fun atom(body: String) = """<feed xmlns="http://www.w3.org/2005/Atom">$body</feed>"""
    private fun parse(body: String) = OpdsCatalog.feed(atom(body).byteInputStream(), source)

    private class Response(
        uri: URI,
        private val code: Int,
        private val target: String? = null,
        private val body: ByteArray = byteArrayOf(),
    ) : HttpsURLConnection(uri.toURL()) {
        var disconnected = false
        override fun getResponseCode() = code
        override fun getHeaderField(name: String) = target.takeIf { name == "Location" }
        override fun getInputStream() = body.inputStream()
        override fun disconnect() { disconnected = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    @Test
    fun r749_groupsComposedAndDecomposedUkrainianSeriesNames() {
        val feed = """
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:dcterms="http://purl.org/dc/terms/">
              <title>Test</title>
              <entry>
                <id>u1</id><title>Київ — Том 1</title>
                <author><name>Автор</name></author>
                <dcterms:isPartOf>Київ</dcterms:isPartOf>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/1.epub"/>
              </entry>
              <entry>
                <id>u2</id><title>Київ — Том 2</title>
                <author><name>Автор</name></author>
                <dcterms:isPartOf>Київ</dcterms:isPartOf>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/2.epub"/>
              </entry>
              <entry>
                <id>u3</id><title>Киів — Том 1</title>
                <author><name>Автор</name></author>
                <dcterms:isPartOf>Киів</dcterms:isPartOf>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/3.epub"/>
              </entry>
            </feed>
        """.trimIndent()
        val parsed = OpdsCatalog.feed(feed.byteInputStream(), URI("https://example.org/catalog.xml"))
        val k1 = parseOpdsVolume(parsed.entries[0])!!.seriesKey
        val k2 = parseOpdsVolume(parsed.entries[1])!!.seriesKey
        val k3 = parseOpdsVolume(parsed.entries[2])!!.seriesKey
        assertEquals("NFC-equal composed and decomposed series must share key", k1, k2)
        assertTrue("Distinct letter і vs ї must stay separate", k1 != k3)
    }

    @Test
    fun r702_wordBoundariesMatchSubtitlesAndExtrasWithoutMatchingSubstrings() {
        val feed = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Test</title>
              <entry>
                <id>r1</id><title>River Vol. 1: Dawn</title>
                <author><name>Author</name></author>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/r1.epub"/>
              </entry>
              <entry>
                <id>r2</id><title>River — Epilogue</title>
                <author><name>Author</name></author>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/r2.epub"/>
              </entry>
              <entry>
                <id>r3</id><title>River — Bookcase</title>
                <author><name>Author</name></author>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/r3.epub"/>
              </entry>
            </feed>
        """.trimIndent()
        val parsed = OpdsCatalog.feed(feed.byteInputStream(), URI("https://example.org/catalog.xml"))
        assertEquals("river|by:author", parseOpdsVolume(parsed.entries[0])?.seriesKey)
        assertEquals("river|by:author", parseOpdsVolume(parsed.entries[1])?.seriesKey)
        assertNull("Bookcase must not match 'book' extra keyword", parseOpdsVolume(parsed.entries[2]))
    }

    @Test
    fun r699_separatesSameNamedSeriesByDifferentAuthors() {
        val feed = """
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:calibre="http://calibre.kovidgoyal.net/2009/metadata">
              <title>Test</title>
              <entry><id>a1</id><title>Ocean</title><author><name>Ari</name></author><calibre:series>The Academy</calibre:series><calibre:series_index>1</calibre:series_index><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/a1.epub"/></entry>
              <entry><id>a2</id><title>Rivers</title><author><name>Ari</name></author><calibre:series>The Academy</calibre:series><calibre:series_index>2</calibre:series_index><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/a2.epub"/></entry>
              <entry><id>b1</id><title>Shadow</title><author><name>Bea</name></author><calibre:series>The Academy</calibre:series><calibre:series_index>1</calibre:series_index><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/b1.epub"/></entry>
              <entry><id>b2</id><title>Light</title><author><name>Bea</name></author><calibre:series>The Academy</calibre:series><calibre:series_index>2</calibre:series_index><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/b2.epub"/></entry>
            </feed>
        """.trimIndent()
        val parsed = OpdsCatalog.feed(feed.byteInputStream(), URI("https://example.org/catalog.xml"))
        val groups = groupOpdsEntries(parsed.entries).filterIsInstance<OpdsGroupedItem.Series>()
        assertEquals(2, groups.size)
        assertEquals(listOf("Ocean", "Rivers"), groups[0].volumes.map { it.entry.title })
        assertEquals(listOf("Shadow", "Light"), groups[1].volumes.map { it.entry.title })
    }

    @Test
    fun r713_doesNotTurnBareTrailingNumbersIntoVolumePositions() {
        val feed = """
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:calibre="http://calibre.kovidgoyal.net/2009/metadata">
              <title>Test</title>
              <entry><id>t1</id><title>Room 66</title><author><name>Ari</name></author><calibre:series>Travel Tales</calibre:series><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/t1.epub"/></entry>
              <entry><id>t2</id><title>Route 66</title><author><name>Ari</name></author><calibre:series>Travel Tales</calibre:series><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/t2.epub"/></entry>
              <entry><id>t3</id><title>Vol. 6.5 Interlude</title><author><name>Ari</name></author><calibre:series>Travel Tales</calibre:series><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="https://example.org/t3.epub"/></entry>
            </feed>
        """.trimIndent()
        val parsed = OpdsCatalog.feed(feed.byteInputStream(), URI("https://example.org/catalog.xml"))
        assertNull(parseOpdsVolume(parsed.entries[0])?.volumeNumber)
        assertNull(parseOpdsVolume(parsed.entries[1])?.volumeNumber)
        assertEquals(6.5, parseOpdsVolume(parsed.entries[2])?.volumeNumber)
    }
}
