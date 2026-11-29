package com.holos.reader.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.URI

class WebFeedTest {
    private val source = URI("https://example.invalid/feeds/index.json")
    private fun parse(items: String, version: String = "https://jsonfeed.org/version/1.1") =
        WebFeeds.parseDocument(
            """{"version":"$version","title":"Synthetic News","items":$items,"next_url":"page2.json"}""".encodeToByteArray(),
            source, "application/feed+json",
        )

    @Test
    fun relativeLinksKeepTheirQueryAndReusedIdsDoNotCollapseDifferentPages() {
        val page = parse("""[
            {"id":"chapter","title":"A","url":"../novel.html?chapter=1"},
            {"id":"chapter","title":"B","url":"../novel.html?chapter=2"}
        ]""")
        assertEquals(source.resolve("page2.json"), page.next)
        assertEquals(listOf("chapter=1", "chapter=2"), page.entries.map { it.url?.query })
        assertNotEquals(page.entries[0].key, page.entries[1].key)
    }

    @Test
    fun linklessEntriesKeepTheirBodyAndDistinctIdentity() {
        val page = parse("""[
            {"id":"one","title":"A","content_text":"First text"},
            {"id":"two","title":"B","content_html":"<p>Second text</p>"}
        ]""")
        assertNull(page.entries[0].url)
        assertNull(page.entries[1].url)
        assertEquals(listOf("First text", "<p>Second text</p>"), page.entries.map { it.body })
        assertNotEquals(page.entries[0].key, page.entries[1].key)
    }

    @Test
    fun doesNotAcceptUnknownJsonFeedVersion() {
        assertThrows(WebImportException::class.java) { parse("[]", "https://jsonfeed.org/version/2") }
    }
}
