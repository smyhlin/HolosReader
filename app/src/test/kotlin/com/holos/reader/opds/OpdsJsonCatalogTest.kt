package com.holos.reader.opds

import java.net.URI
import java.nio.charset.CharacterCodingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsJsonCatalogTest {
    private val source = URI("https://catalog.test/opds/feed?page=2")

    @Test
    fun groupsMetadataPaginationAndDirectEpubDownloadsRemainInCatalogOrder() {
        val feed = parse("""
            {
              "metadata":{"title":"Library","numberOfItems":100},
              "links":[
                {"rel":["first","previous"],"href":"?page=1","type":"application/opds+json"},
                {"rel":"next","href":"?page=3","type":"application/opds+json"},
                {"rel":"search","href":"search{?query,title,author}","type":"application/opds+json","templated":true}
              ],
              "navigation":[{"title":"Authors","href":"/authors","type":"application/opds+json"}],
              "groups":[
                {"metadata":{"title":"Featured"},"publications":[
                  {"metadata":{"title":"Лісова пісня","author":[{"name":"Леся Українка"},"Editor"],"description":"A book."},
                   "links":[
                     {"rel":"preview","href":"/sample.epub","type":"application/epub+zip"},
                     {"rel":["download","alternate"],"href":"/book.epub","type":"application/epub+zip"}
                   ]}
                ]},
                {"metadata":{"title":"Browse"},"navigation":[{"title":"New","href":"/new","type":"application/atom+xml"}]}
              ]
            }
        """)
        assertEquals("Library", feed.title)
        assertEquals(100L, feed.total)
        assertEquals(URI("https://catalog.test/opds/feed?page=1"), feed.previous)
        assertEquals(URI("https://catalog.test/opds/feed?page=3"), feed.next)
        assertEquals(listOf("Authors", "Лісова пісня", "New"), feed.entries.map { it.title })
        assertEquals("Featured", feed.entries[1].section)
        assertEquals(listOf("Леся Українка", "Editor"), feed.entries[1].authors)
        assertEquals("A book.", feed.entries[1].summary)
        assertEquals(URI("https://catalog.test/book.epub"), feed.entries[1].epub)
        assertTrue(feed.search is OpdsSearch.UriTemplate)
    }

    @Test
    fun supportsPublicationDetailsHistoricalRelationsAndFacetNavigation() {
        val details = parse("""
            {"metadata":{"title":"Book","author":{"name":"Author"}},
             "links":[{"rel":"http://opds-spec.org/acquisition","href":"book.epub","type":"application/epub+zip"}]}
        """)
        assertEquals(listOf("Author"), details.entries.single().authors)
        assertEquals(URI("https://catalog.test/opds/book.epub"), details.entries.single().epub)
        val facets = parse("""
            {"metadata":{"title":"Books"},"publications":[],"facets":[
              {"metadata":{"title":"Language"},"links":[
                {"rel":"self","title":"All","href":"/all","type":"application/opds+json"},
                {"title":"Ukrainian","href":"/uk","type":"application/opds+json"}
              ]}
            ]}
        """)
        assertEquals("Language", facets.entries.single().section)
        assertEquals("Ukrainian", facets.entries.single().title)
    }

    @Test
    fun unsupportedTransactionsUnsafeLinksAndSelfLoopsNeverBecomeDownloadActions() {
        val feed = parse("""
            {"metadata":{"title":"Books"},"publications":[
              {"metadata":{"title":"Loan"},"links":[{"rel":"borrow","href":"/loan","type":"application/epub+zip"}]},
              {"metadata":{"title":"Purchase"},"links":[{"rel":"buy","href":"/buy","type":"application/epub+zip"}]},
              {"metadata":{"title":"Paid generic"},"links":[{"rel":"acquisition","href":"/buy","type":"application/epub+zip","properties":{"price":{"value":1,"currency":"USD"}}}]},
              {"metadata":{"title":"Unsafe"},"links":[{"rel":"download","href":"http://catalog.test/book","type":"application/epub+zip"}]},
              {"metadata":{"title":"Credentials"},"links":[{"rel":"download","href":"https://user:password@catalog.test/book","type":"application/epub+zip"}]},
              {"metadata":{"title":"Loop"},"links":[{"rel":"self","href":"?page=2","type":"application/opds-publication+json"}]},
              {"metadata":{"title":"Preview"},"links":[{"rel":"preview","href":"/sample","type":"application/epub+zip"}]}
            ]}
        """)
        assertTrue(feed.entries.isEmpty())
    }

    @Test
    fun keywordSearchUsesUriTemplateEncodingAndOmitsUnsetAdvancedFilters() {
        assertEquals(
            URI("https://catalog.test/opds/search?query=%D0%BB%D1%96%D1%81%20%26%20%23%2F"),
            OpdsJsonCatalog.searchUrl(source, "search{?query,title,author}", "ліс & #/"),
        )
        assertEquals(
            URI("https://catalog.test/search?lang=uk&query=space%20word"),
            OpdsJsonCatalog.searchUrl(source, "/search?lang=uk{&query,author}", "space word"),
        )
        assertEquals(URI("https://catalog.test/search/hello%2Fthere"), OpdsJsonCatalog.searchUrl(source, "/search/{query}", "hello/there"))
        assertNull(OpdsJsonCatalog.searchUrl(source, "/search{?title}", "hello"))
        assertNull(OpdsJsonCatalog.searchUrl(source, "/search{+query}", "hello"))
        assertNull(OpdsJsonCatalog.searchUrl(source, "http://catalog.test/{query}", "hello"))
    }

    @Test
    fun dispatchAcceptsUtf8BomButRejectsMalformedUtf8InsteadOfLosingText() {
        val feed = parse("\uFEFF" + """{"metadata":{"title":"Українська"},"publications":[]}""")
        assertEquals("Українська", feed.title)
        val malformed = """{"metadata":{"title":"""".toByteArray() + byteArrayOf(0xc3.toByte(), 0x28) +
            """"},"publications":[]}""".toByteArray()
        assertThrows(CharacterCodingException::class.java) { OpdsCatalog.feed(malformed.inputStream(), source) }
    }

    @Test
    fun rejectsMalformedAmbiguousAndExcessivelyNestedJson() {
        val invalid = listOf(
            """{"metadata":{"title":"a","title":"b"},"publications":[]}""",
            """{"metadata":{"title":"a"},"publications":[],}""",
            """{"metadata":{"title":"a"},"publications":[]} trailing""",
            """{"metadata":{"title":"a"},"publications":[],"n":01}""",
            """{"metadata":{"title":"a"},"publications":[],"n":1.}""",
            """{"metadata":{"title":"a"},"publications":[],"n":1e}""",
            """{"metadata":{"title":"\uD800"},"publications":[]}""",
            """{"metadata":{"title":"\u+041"},"publications":[]}""",
            """{"metadata":{"title":"a"},"unrelated":[]}""",
            """{"metadata":{"title":"a"},"publications":[],"x":""" + "[".repeat(40) + "0" + "]".repeat(40) + "}",
        )
        invalid.forEach { json -> assertThrows(json, IllegalArgumentException::class.java) { parse(json) } }
        assertEquals("😀", parse("""{"metadata":{"title":"\uD83D\uDE00"},"publications":[]}""").title)
    }

    @Test
    fun completeAtomEntriesAndPreviousLinksKeepWorkingAlongsideJson() {
        val entry = OpdsCatalog.feed("""
            <entry xmlns="http://www.w3.org/2005/Atom"><title>Book</title>
              <link rel="self" type="application/atom+xml" href="?page=2"/>
              <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="book.epub"/>
            </entry>
        """.trimIndent().byteInputStream(), source).entries.single()
        assertNull(entry.catalog)
        assertEquals(URI("https://catalog.test/opds/book.epub"), entry.epub)
    }

    @Test
    fun r588_standaloneUnsupportedOpds2PublicationsKeepSpecificReasonWithoutSelfLink() {
        val catalogUrl = URI("https://catalog.example/catalog")
        val pubUrl = URI("https://catalog.example/p")
        val pubObject = """
            {
              "metadata": {"title": "Blue Lake", "author": "Nat"},
              "links": [
                {"rel":"self","type":"application/opds-publication+json","href":"/p"},
                {"rel":"http://opds-spec.org/acquisition/borrow","type":"text/html","href":"/loan"}
              ]
            }
        """.trimIndent()

        // 1. At catalog URL, publication navigates to its self link /p.
        val catalogFeed = OpdsCatalog.feed(
            """{"metadata":{"title":"Library"},"publications":[$pubObject]}""".byteInputStream(),
            catalogUrl,
        )
        val navEntry = catalogFeed.entries.single()
        assertEquals("Blue Lake", navEntry.title)
        assertEquals(pubUrl, navEntry.catalog)
        assertNull(navEntry.epub)

        // 2. At /p, standalone borrow publication renders as informational LOAN row with no self-link or download.
        val loanFeed = OpdsCatalog.feed(pubObject.byteInputStream(), pubUrl)
        assertTrue(loanFeed.entries.isEmpty())
        val loanItem = loanFeed.unsupported.single()
        assertEquals("Blue Lake", loanItem.title)
        assertEquals(listOf("Nat"), loanItem.authors)
        assertEquals(OpdsUnsupportedReason.LOAN, loanItem.reason)

        // 3. Purchase, subscription, and indirect-only standalone publications keep their specific reasons.
        val cases = listOf(
            """{"rel":"http://opds-spec.org/acquisition/buy","type":"text/html","href":"/buy"}""" to OpdsUnsupportedReason.PURCHASE,
            """{"rel":"http://opds-spec.org/acquisition/subscribe","type":"text/html","href":"/sub"}""" to OpdsUnsupportedReason.PURCHASE,
            """{"rel":"http://opds-spec.org/acquisition","type":"text/html","href":"/drm","properties":{"indirectAcquisition":[{"type":"application/epub+zip"}]}}""" to OpdsUnsupportedReason.PROTECTED_OR_INDIRECT,
        )
        for ((linkJson, expectedReason) in cases) {
            val doc = """
                {
                  "metadata": {"title": "Blue Lake", "author": "Nat"},
                  "links": [
                    {"rel":"self","type":"application/opds-publication+json","href":"/p"},
                    $linkJson
                  ]
                }
            """.trimIndent()
            val feed = OpdsCatalog.feed(doc.byteInputStream(), pubUrl)
            assertTrue(feed.entries.isEmpty())
            assertEquals(expectedReason, feed.unsupported.single().reason)
        }

        // 4. Standalone direct EPUB still resolves normally, and unrelated JSON is still rejected.
        val directDoc = """
            {
              "metadata": {"title": "Blue Lake", "author": "Nat"},
              "links": [
                {"rel":"self","type":"application/opds-publication+json","href":"/p"},
                {"rel":"http://opds-spec.org/acquisition/open-access","type":"application/epub+zip","href":"/book.epub"}
              ]
            }
        """.trimIndent()
        val directFeed = OpdsCatalog.feed(directDoc.byteInputStream(), pubUrl)
        assertEquals(URI("https://catalog.example/book.epub"), directFeed.entries.single().epub)
        assertTrue(directFeed.unsupported.isEmpty())

        assertThrows(IllegalArgumentException::class.java) {
            OpdsCatalog.feed("""{"metadata":{"title":"Not a pub"},"links":[{"rel":"self","type":"text/html","href":"/x"}]}""".byteInputStream(), pubUrl)
        }
    }

    private fun parse(json: String) = OpdsCatalog.feed(json.trimIndent().byteInputStream(), source)
}
