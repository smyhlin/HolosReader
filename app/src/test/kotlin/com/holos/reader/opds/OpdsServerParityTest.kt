package com.holos.reader.opds

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.net.URI

class OpdsServerParityTest {

    @Test
    fun parsesOpds12CalibreSeriesCollectionUpAndOpenSearch() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom"
                  xmlns:opds="http://opds-spec.org/2010/catalog"
                  xmlns:calibre="http://calibre.kovidgoyal.net/2009/metadata">
              <title>Series: Test LN</title>
              <link rel="self" href="/opds/series/42" type="application/atom+xml;profile=opds-catalog;kind=acquisition"/>
              <link rel="start" href="/opds" type="application/atom+xml;profile=opds-catalog;kind=navigation"/>
              <link rel="up" href="/opds/series" type="application/atom+xml;profile=opds-catalog;kind=navigation"/>
              <link rel="subsection" href="/opds/recent" title="Останні оновлення" type="application/atom+xml;profile=opds-catalog;kind=acquisition"/>
              <link rel="search" href="/opds/opensearch.xml" type="application/opensearchdescription+xml"/>
              <entry>
                <id>urn:holos:vol:10</id>
                <title>Test LN Vol. 10</title>
                <author><name>Author A</name></author>
                <calibre:series>Test LN</calibre:series>
                <calibre:series_index>10</calibre:series_index>
                <link rel="collection" href="/opds/series/42" title="Test LN" type="application/atom+xml;profile=opds-catalog;kind=acquisition"/>
                <link rel="http://opds-spec.org/acquisition/open-access" href="/files/vol10.epub" type="application/epub+zip"/>
                <link rel="http://opds-spec.org/image/thumbnail" href="/covers/42.jpg" type="image/jpeg"/>
              </entry>
            </feed>
        """.trimIndent()

        val source = URI.create("https://example.org/opds/series/42")
        val feed = OpdsCatalog.feed(xml.byteInputStream(), source)

        assertEquals(URI.create("https://example.org/opds/series"), feed.up)
        assertEquals(URI.create("https://example.org/opds"), feed.start)
        assertEquals(1, feed.subsections.size)
        assertEquals("Останні оновлення", feed.subsections[0].title)
        assertNotNull(feed.search)
        assertEquals(1, feed.entries.size)
        val entry = feed.entries[0]
        assertEquals("Test LN", entry.series)
        assertEquals("10", entry.seriesPosition)
        assertEquals(URI.create("https://example.org/opds/series/42"), entry.catalog)
        assertEquals(URI.create("https://example.org/files/vol10.epub"), entry.epub)
        assertEquals(URI.create("https://example.org/covers/42.jpg"), entry.cover)
    }

    @Test
    fun parsesOpds20GroupsNavigationThumbnailsNumberOfItemsBelongsToAndRfc6570Search() {
        val json = """
            {
              "metadata": { "title": "Ranobe Workspace" },
              "links": [
                { "rel": "self", "href": "/opds/v2", "type": "application/opds+json" },
                { "rel": "up", "href": "/opds/v2/root", "type": "application/opds+json" },
                { "rel": "search", "href": "/opds/v2/search{?query}", "type": "application/opds+json", "templated": true }
              ],
              "groups": [
                {
                  "metadata": { "title": "Серії" },
                  "navigation": [
                    {
                      "title": "Re:Zero",
                      "href": "/opds/v2/series/7",
                      "type": "application/opds+json",
                      "thumbnail": "/covers/7.jpg",
                      "properties": { "numberOfItems": 12 }
                    }
                  ]
                },
                {
                  "metadata": { "title": "Останні оновлення" },
                  "publications": [
                    {
                      "metadata": {
                        "title": "Re:Zero Vol. 12",
                        "author": { "name": "Tappei Nagatsuki" },
                        "belongsTo": {
                          "series": { "name": "Re:Zero", "position": 12 }
                        }
                      },
                      "links": [
                        { "rel": "http://opds-spec.org/acquisition/open-access", "href": "/files/rz12.epub", "type": "application/epub+zip" }
                      ],
                      "images": [
                        { "href": "/covers/7.jpg", "type": "image/jpeg" }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val source = URI.create("https://example.org/opds/v2")
        val feed = OpdsJsonCatalog.feed(json, source)

        assertEquals(URI.create("https://example.org/opds/v2/root"), feed.up)
        val search = feed.search as OpdsSearch.UriTemplate
        assertEquals(
            URI.create("https://example.org/opds/v2/search?query=Re%3AZero"),
            OpdsJsonCatalog.searchUrl(search.base, search.href, "Re:Zero"),
        )
        assertEquals(2, feed.entries.size)

        val navEntry = feed.entries[0]
        assertEquals("Re:Zero", navEntry.title)
        assertEquals("Серії", navEntry.section)
        assertEquals(12L, navEntry.numberOfItems)
        assertEquals(URI.create("https://example.org/covers/7.jpg"), navEntry.cover)

        val pubEntry = feed.entries[1]
        assertEquals("Re:Zero Vol. 12", pubEntry.title)
        assertEquals("Re:Zero", pubEntry.series)
        assertEquals("12", pubEntry.seriesPosition)
        assertEquals(URI.create("https://example.org/files/rz12.epub"), pubEntry.epub)
    }
}
