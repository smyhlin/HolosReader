package com.holos.reader.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class WebArticleTest {
    private val source = URI("https://example.invalid/chapter?id=2")
    @Test
    fun extractsOrderedTextWithoutActiveOrNavigationContent() {
        val html = """<html lang="uk"><body><nav><p>menu</p></nav><article>
            <h1>Розділ 2</h1><p>A narrator reads a deliberately long chapter from a synthetic book.</p>
            <script>this must be omitted</script><p hidden>hidden</p>
            <ol><li>First</li><li>Second</li></ol><blockquote>Quote</blockquote>
            </article></body></html>"""
        val article = WebArticles.parseHtml(html.byteInputStream(), source)
        assertEquals(source, article.source)
        assertEquals("Розділ 2", article.title)
        assertEquals("uk", article.language)
        assertEquals(listOf(WebArticle.Kind.HEADING, WebArticle.Kind.PARAGRAPH, WebArticle.Kind.ORDERED_ITEM,
            WebArticle.Kind.ORDERED_ITEM, WebArticle.Kind.QUOTE), article.blocks.map { it.kind })
        assertEquals(listOf("First", "Second"), article.blocks.filter { it.kind == WebArticle.Kind.ORDERED_ITEM }.map { it.text })
    }

    @Test
    fun refusesDowngradeAndPreservesMeaningfulQuery() {
        assertEquals(source, webImportUrl(source.toString() + "#paragraph"))
        assertTrue(runCatching { webImportUrl("http://example.invalid/chapter") }.exceptionOrNull() is WebImportException)
        assertTrue(runCatching { webImportUrl("https://name:password@example.invalid/chapter") }.exceptionOrNull() is WebImportException)
    }
}
