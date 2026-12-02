package com.holos.reader.web

import com.holos.reader.opds.OpdsClient
import com.holos.reader.opds.OpdsHttpException
import com.holos.reader.opds.OpdsLimitException
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.resolveWebUri
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal enum class WebProblem { URL, OFFLINE, TLS, TIMEOUT, HTTP, TOO_LARGE, UNSUPPORTED, NETWORK }

internal class WebImportException(
    val problem: WebProblem,
    val httpStatus: Int? = null,
    val retryAfterMillis: Long? = null,
) : IOException()

internal fun webImportUrl(value: String, allowLoopbackHttp: Boolean = false): URI =
    value.trim().takeIf { it.length <= 4096 }?.let { resolveWebUri(null, it.substringBefore('#'), allowLoopbackHttp) }
        ?: throw WebImportException(WebProblem.URL)

internal fun <T> webRequest(action: () -> T): T = try {
    action()
} catch (error: WebImportException) {
    throw error
} catch (error: SocketTimeoutException) {
    throw WebImportException(WebProblem.TIMEOUT)
} catch (error: java.io.InterruptedIOException) {
    throw error
} catch (error: SSLException) {
    throw WebImportException(WebProblem.TLS)
} catch (error: UnknownHostException) {
    throw WebImportException(WebProblem.OFFLINE)
} catch (error: OpdsHttpException) {
    throw WebImportException(WebProblem.HTTP, error.status, error.retryAfterMillis)
} catch (error: OpdsLimitException) {
    throw WebImportException(WebProblem.TOO_LARGE)
} catch (error: IOException) {
    throw WebImportException(WebProblem.NETWORK)
} catch (error: IllegalArgumentException) {
    throw WebImportException(WebProblem.UNSUPPORTED)
}

internal data class WebArticle(val source: URI, val title: String, val language: String, val blocks: List<Block>, val sources: List<URI> = listOf(source)) {
    enum class Kind(val tag: String) {
        HEADING("h2"), SUBHEADING("h3"), PARAGRAPH("p"), QUOTE("blockquote"),
        ORDERED_ITEM("li"), UNORDERED_ITEM("li"),
    }

    data class Block(val kind: Kind, val text: String)
}

internal object WebArticles {
    private const val MAX_BLOCKS = 350
    private const val MAX_TEXT = 400_000
    private val languageTag = Regex("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8}){0,5}")
    private val contentTags = setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "li", "blockquote", "pre")
    private const val NOISE = "header,script,style,noscript,template,iframe,object,embed,form,button,input," +
        "nav,aside,footer,svg,video,audio,[hidden],[aria-hidden=true],[role=navigation],[role=banner]," +
        "[role=complementary],[role=contentinfo],.advertisement,.ad,.ads,.cookie-banner"

    fun pageUrls(input: String): List<URI> {
        val urls = input.lineSequence().map(String::trim).filter(String::isNotEmpty).map(::webImportUrl).toList()
        if (urls.size !in 1..5 || urls.distinct().size != urls.size) throw WebImportException(WebProblem.URL)
        return urls
    }

    fun fetchPages(urls: List<URI>, request: OpdsRequest): WebArticle {
        if (urls.size == 1) return fetch(urls.single(), request)
        require(urls.size in 2..5)
        val sources = linkedSetOf<URI>()
        val blocks = mutableListOf<WebArticle.Block>()
        var first: WebArticle? = null
        var length = 0
        for (url in urls) {
            val page = fetch(url, request)
            if (!sources.add(page.source)) throw WebImportException(WebProblem.URL)
            if (first == null) first = page
            val heading = WebArticle.Block(WebArticle.Kind.HEADING, page.title)
            if (page.blocks.firstOrNull() != heading) {
                blocks.add(heading)
                length += heading.text.length
            }
            blocks.addAll(page.blocks)
            length += page.blocks.sumOf { it.text.length }
            if (blocks.size > MAX_BLOCKS || length > MAX_TEXT) throw WebImportException(WebProblem.TOO_LARGE)
        }
        return checkNotNull(first).copy(blocks = blocks, sources = sources.toList())
    }

    fun fetch(source: URI, request: OpdsRequest, allowLoopbackHttp: Boolean = false): WebArticle = webRequest {
        OpdsClient(source, allowLoopbackHttp = allowLoopbackHttp).document(
            source, "text/html, application/xhtml+xml", request,
        ) { input, effective, response ->
            if (response.contentType != "text/html" && response.contentType != "application/xhtml+xml") throw WebImportException(WebProblem.UNSUPPORTED)
            parseHtml(input, effective)
        }
    }

    internal fun parseHtml(input: InputStream, source: URI): WebArticle {
        val page = Jsoup.parse(input, null, source.toASCIIString())
        val language = page.selectFirst("html")?.attr("lang").orEmpty()
        val headline = page.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        page.select(NOISE).remove()
        val candidates = page.select("[itemprop=articleBody], article, main, [role=main]")
        val root = candidates.firstOrNull { it.select("p").isNotEmpty() } ?: page.body()
        val title = root.selectFirst("h1")?.text().orEmpty().ifBlank { headline.ifBlank { page.title() } }
        // Content is extracted as plain text from selected DOM blocks. Nothing can load a subresource.
        val blocks = extract(root)
        if (blocks.sumOf { it.text.length } < 60 || title.isBlank()) throw WebImportException(WebProblem.UNSUPPORTED)
        return article(source, title, language, blocks)
    }

    fun fromFeed(source: URI, title: String, language: String, body: String, html: Boolean): WebArticle {
        val blocks = if (html) {
            val root = Jsoup.parseBodyFragment(body).body()
            root.select(NOISE).remove()
            extract(root)
        } else {
            body.lineSequence().map(String::trim).filter(String::isNotEmpty)
                .map { WebArticle.Block(WebArticle.Kind.PARAGRAPH, it) }.toList()
        }
        return article(source, title, language, blocks)
    }

    private fun article(source: URI, title: String, language: String, blocks: List<WebArticle.Block>): WebArticle {
        if (blocks.isEmpty()) throw WebImportException(WebProblem.UNSUPPORTED)
        if (blocks.size > MAX_BLOCKS || blocks.sumOf { it.text.length } > MAX_TEXT) {
            throw WebImportException(WebProblem.TOO_LARGE)
        }
        return WebArticle(source, title.trim().take(400), language.takeIf(languageTag::matches) ?: "und", blocks)
    }

    private fun extract(root: Element): List<WebArticle.Block> {
        val blocks = ArrayList<WebArticle.Block>()
        var chars = 0
        for (element in root.select(contentTags.joinToString(","))) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val tag = element.normalName()
            val container = element.parents().firstOrNull { it.normalName() in contentTags }
            if (container != null && (tag != "li" || container.normalName() != "li")) continue
            val text = if (tag == "li") element.clone().also { it.select("ol,ul").remove() }.text() else element.text()
            if (text.isBlank()) continue
            val kind = when (tag) {
                "h1", "h2" -> WebArticle.Kind.HEADING
                "h3", "h4", "h5", "h6" -> WebArticle.Kind.SUBHEADING
                "blockquote" -> WebArticle.Kind.QUOTE
                "li" -> if (element.parent()?.normalName() == "ol") WebArticle.Kind.ORDERED_ITEM
                    else WebArticle.Kind.UNORDERED_ITEM
                else -> WebArticle.Kind.PARAGRAPH
            }
            chars += text.length
            if (blocks.size >= MAX_BLOCKS || chars > MAX_TEXT) throw WebImportException(WebProblem.TOO_LARGE)
            blocks += WebArticle.Block(kind, text)
        }
        return blocks.ifEmpty {
            root.ownText().takeIf(String::isNotBlank)?.let { listOf(WebArticle.Block(WebArticle.Kind.PARAGRAPH, it)) }
                ?: emptyList()
        }
    }
}
