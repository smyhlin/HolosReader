package com.holos.reader.web

import android.util.Xml
import com.holos.reader.opds.OpdsClient
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.resolveWebUri
import com.holos.reader.util.BoundedJson
import org.jsoup.Jsoup
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayInputStream
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal data class FeedEntry(
    val key: String,
    val url: URI?,
    val title: String,
    val summary: String,
    val body: String?,
    val html: Boolean,
    val language: String,
    val externalId: String? = null,
    val publishedAt: Long? = null,
    val updatedAt: Long? = null,
    val editionDigest: String = computeEditionDigest(title, summary, body, updatedAt),
)

internal data class FeedPage(
    val title: String,
    val entries: List<FeedEntry>,
    val next: URI? = null,
    val etag: String? = null,
    val modified: String? = null,
    val duplicateCount: Int = 0,
)

internal fun computeEditionDigest(title: String, summary: String, body: String?, updatedAt: Long?): String {
    val payload = if (!body.isNullOrBlank()) {
        "body:${body.trim()}"
    } else {
        val meta = "${summary.trim()}\n${updatedAt ?: ""}".trim()
        if (meta.isNotEmpty()) "meta:$meta" else "title:${title.trim()}"
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(payload.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal object WebFeeds {
    private const val ATOM = "http://www.w3.org/2005/Atom"
    private const val CONTENT = "http://purl.org/rss/1.0/modules/content/"
    private const val ACCEPT = "application/feed+json, application/rss+xml, application/atom+xml, application/json, application/xml, text/xml"
    internal const val MAX_ENTRIES = 2_500
    private const val MAX_PAGES = 25
    private const val MAX_FEED_BYTES = 8L * 1024 * 1024
    private const val MAX_BODY = 128_000

    fun fetch(
        source: URI,
        request: OpdsRequest,
        etag: String? = null,
        modified: String? = null,
        allowLoopbackHttp: Boolean = false,
    ): FeedPage? = webRequest {
        val visited = mutableSetOf<URI>()
        val combined = LinkedHashMap<String, FeedEntry>()
        var duplicates = 0
        var first: FeedPage? = null
        var next = source
        repeat(MAX_PAGES) { pageIndex ->
            if (!visited.add(next)) throw WebImportException(WebProblem.UNSUPPORTED)
            val conditional = pageIndex == 0
            val page = OpdsClient(source, allowLoopbackHttp = allowLoopbackHttp).document(
                next,
                ACCEPT,
                request,
                etag.takeIf { conditional },
                modified.takeIf { conditional },
                maxBytes = MAX_FEED_BYTES,
            ) { input, effective, response ->
                if (response.status == 304) null else {
                    val parsed = parseDocument(input.readBytes(), effective, response.contentType, allowLoopbackHttp)
                    parsed.copy(etag = response.etag, modified = response.lastModified)
                }
            } ?: return@webRequest null
            if (first == null) first = page
            duplicates += page.duplicateCount
            page.entries.forEach { entry ->
                if (combined.containsKey(entry.key)) {
                    duplicates++
                } else if (combined.size < MAX_ENTRIES) {
                    combined[entry.key] = entry
                }
            }
            val following = page.next
            if (following == null || combined.size >= MAX_ENTRIES || pageIndex == MAX_PAGES - 1) {
                if (combined.isEmpty()) throw WebImportException(WebProblem.UNSUPPORTED)
                val initial = checkNotNull(first)
                // Only a single-page feed can be refreshed with its first-page validators.
                return@webRequest initial.copy(
                    entries = combined.values.toList(),
                    next = null,
                    etag = initial.etag.takeIf { initial.next == null },
                    modified = initial.modified.takeIf { initial.next == null },
                    duplicateCount = duplicates,
                )
            }
            if (!sameOrigin(source, following) || following in visited) throw WebImportException(WebProblem.UNSUPPORTED)
            next = following
        }
        error("Feed page bound exceeded")
    }

    internal fun parseDocument(
        bytes: ByteArray,
        url: URI,
        mime: String?,
        allowLoopbackHttp: Boolean = false,
    ): FeedPage =
        when {
            mime?.contains("json") == true ||
                bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t').startsWith("{") ->
                json(jsonText(bytes), url, allowLoopbackHttp)
            else -> xml(bytes, url, allowLoopbackHttp)
        }

    private fun jsonText(bytes: ByteArray): String = try {
        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw WebImportException(WebProblem.UNSUPPORTED)
    }

    private fun json(text: String, url: URI, allowLoopbackHttp: Boolean): FeedPage {
        val root = BoundedJson(text, maxValues = 120_000).read()
        val version = root["version"] as? String
        if (version != "https://jsonfeed.org/version/1" && version != "https://jsonfeed.org/version/1.1") {
            throw WebImportException(WebProblem.UNSUPPORTED)
        }
        val title = (root["title"] as? String).orEmpty()
        val language = (root["language"] as? String).orEmpty()
        val items = root["items"] as? List<*> ?: throw WebImportException(WebProblem.UNSUPPORTED)
        val dedup = LinkedHashMap<String, FeedEntry>()
        var duplicates = 0
        for (raw in items) {
            val item = raw as? Map<*, *> ?: continue
            val html = (item["content_html"] as? String)?.takeIf(String::isNotBlank)
            val body = html ?: item["content_text"] as? String
            val parsed = entry(
                id = item["id"] as? String,
                link = feedLink(url, item["url"] as? String, allowLoopbackHttp),
                title = (item["title"] as? String).orEmpty(),
                summary = (item["summary"] as? String).orEmpty(),
                body = body,
                html = html != null,
                language = item["language"] as? String ?: language,
                publishedAt = parseTimestamp(item["date_published"] as? String),
                updatedAt = parseTimestamp(item["date_modified"] as? String),
            ) ?: continue
            if (dedup.containsKey(parsed.key)) {
                duplicates++
            } else if (dedup.size < MAX_ENTRIES) {
                dedup[parsed.key] = parsed
            }
        }
        return FeedPage(
            title = display(title).ifBlank { url.host },
            entries = dedup.values.toList(),
            next = (root["next_url"] as? String)?.let { resolveWebUri(url, it, allowLoopbackHttp) },
            duplicateCount = duplicates,
        )
    }

    private class Node(
        val name: String, val namespace: String, val attributes: Map<String, String>,
        val base: URI?, val allowLoopbackHttp: Boolean, val pieces: MutableList<Any> = mutableListOf(),
    ) {
        val children: List<Node> get() = pieces.filterIsInstance<Node>()
        fun child(name: String, ns: String = namespace): Node? = children.firstOrNull { it.name == name && it.namespace == ns }
        fun value(): String = buildString { for (piece in pieces) append(if (piece is Node) piece.value() else piece) }.trim()
        fun url(): URI? = feedLink(base, attributes["href"], allowLoopbackHttp)
        fun html(): String = buildString {
            val structure = setOf("p", "div", "h1", "h2", "h3", "h4", "ul", "ol", "li", "blockquote", "pre", "br")
            if (name in setOf("script", "style", "iframe", "nav", "form")) return@buildString
            if (name in structure) append('<').append(name).append('>')
            for (piece in pieces) if (piece is Node) append(piece.html()) else {
                append(piece.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
            }
            if (name in structure && name != "br") append("</").append(name).append('>')
        }
    }

    private fun xml(bytes: ByteArray, url: URI, allowLoopbackHttp: Boolean): FeedPage {
        val root = try { xmlRoot(bytes, url, allowLoopbackHttp) } catch (_: XmlPullParserException) {
            throw WebImportException(WebProblem.UNSUPPORTED)
        }
        if (root.name == "feed" && root.namespace == ATOM) {
            val rows = root.children.asSequence().filter { it.name == "entry" && it.namespace == ATOM }
            val dedup = LinkedHashMap<String, FeedEntry>()
            var duplicates = 0
            for (node in rows) {
                val content = node.child("content")?.takeUnless { "src" in it.attributes }
                val type = content?.attributes?.get("type").orEmpty()
                val body = when (type) {
                    "xhtml" -> content?.html()
                    "", "text", "html", "text/html", "text/plain" -> content?.value()
                    else -> null
                }
                val parsed = entry(
                    id = node.child("id")?.value(),
                    link = atomLink(node, "alternate"),
                    title = node.child("title")?.value().orEmpty(),
                    summary = node.child("summary")?.value().orEmpty(),
                    body = body,
                    html = type in setOf("xhtml", "html", "text/html"),
                    language = node.attributes["xml:lang"] ?: root.attributes["xml:lang"].orEmpty(),
                    publishedAt = parseTimestamp(node.child("published")?.value()),
                    updatedAt = parseTimestamp(node.child("updated")?.value()),
                ) ?: continue
                if (dedup.containsKey(parsed.key)) {
                    duplicates++
                } else if (dedup.size < MAX_ENTRIES) {
                    dedup[parsed.key] = parsed
                }
            }
            return FeedPage(
                title = display(root.child("title")?.value().orEmpty()).ifBlank { url.host },
                entries = dedup.values.toList(),
                next = atomLink(root, "next"),
                duplicateCount = duplicates,
            )
        }
        val channel = if (root.name == "rss" && root.namespace.isEmpty()) root.child("channel") else null
        channel ?: throw WebImportException(WebProblem.UNSUPPORTED)
        val language = channel.child("language")?.value().orEmpty()
        val dedup = LinkedHashMap<String, FeedEntry>()
        var duplicates = 0
        for (node in channel.children.asSequence().filter { it.name == "item" && it.namespace.isEmpty() }) {
            val link = node.child("link")
            val summary = node.child("description")?.value().orEmpty()
            val pubTs = parseTimestamp(node.child("pubDate")?.value())
            val parsed = entry(
                id = node.child("guid")?.value(),
                link = link?.let { feedLink(it.base, it.value(), allowLoopbackHttp) },
                title = node.child("title")?.value().orEmpty(),
                summary = summary,
                body = node.child("encoded", CONTENT)?.value()
                    ?: summary.takeIf { node.child("link")?.value().isNullOrBlank() },
                html = true,
                language = language,
                publishedAt = pubTs,
                updatedAt = pubTs,
            ) ?: continue
            if (dedup.containsKey(parsed.key)) {
                duplicates++
            } else if (dedup.size < MAX_ENTRIES) {
                dedup[parsed.key] = parsed
            }
        }
        return FeedPage(
            title = display(channel.child("title")?.value().orEmpty()).ifBlank { url.host },
            entries = dedup.values.toList(),
            next = atomLink(channel, "next"),
            duplicateCount = duplicates,
        )
    }

    private fun xmlRoot(bytes: ByteArray, url: URI, allowLoopbackHttp: Boolean): Node {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(ByteArrayInputStream(bytes), null)
        val stack = ArrayDeque<Node>()
        var root: Node? = null
        var nodes = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> return root ?: throw WebImportException(WebProblem.UNSUPPORTED)
                XmlPullParser.DOCDECL -> throw WebImportException(WebProblem.UNSUPPORTED)
                XmlPullParser.START_TAG -> {
                    if (++nodes > 120_000 || stack.size >= 32) throw WebImportException(WebProblem.TOO_LARGE)
                    val outer = stack.lastOrNull()
                    val attrs = (0 until parser.attributeCount).associate { index ->
                        val prefix = parser.getAttributePrefix(index)
                        val name = parser.getAttributeName(index)
                        (if (prefix.isNullOrEmpty()) name else "$prefix:$name") to parser.getAttributeValue(index)
                    }
                    val parent = if (outer == null) url else outer.base
                    val base = if ("xml:base" in attrs) feedLink(parent, attrs["xml:base"], allowLoopbackHttp) else parent
                    val node = Node(parser.name, parser.namespace.orEmpty(), attrs, base, allowLoopbackHttp)
                    if (outer == null) root = node else outer.pieces.add(node)
                    stack.addLast(node)
                }
                XmlPullParser.END_TAG -> stack.removeLast()
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                    val text = parser.text ?: throw WebImportException(WebProblem.UNSUPPORTED)
                    stack.lastOrNull()?.pieces?.add(text)
                }
            }
        }
    }

    private fun atomLink(node: Node, rel: String): URI? = node.children.asSequence()
        .filter { it.namespace == ATOM && it.name == "link" && (it.attributes["rel"] ?: "alternate") == rel }
        .firstNotNullOfOrNull(Node::url)

    private fun entry(
        id: String?,
        link: URI?,
        title: String,
        summary: String,
        body: String?,
        html: Boolean,
        language: String,
        publishedAt: Long? = null,
        updatedAt: Long? = null,
    ): FeedEntry? {
        val actual = body?.takeIf { it.length in 1..MAX_BODY }
        val cleanTitle = display(title).ifBlank { link?.host.orEmpty() }
        if (cleanTitle.isBlank() || (link == null && actual == null)) return null
        val cleanSummary = display(summary).take(600)
        val cleanId = id?.trim()?.takeIf(String::isNotEmpty)?.take(512)
        // Prefer the page URL when available. Feed IDs are used for entries without a page link.
        val identity = link?.normalize()?.toASCIIString()?.let { "url:$it" }
            ?: cleanId?.let { "id:$it" }
            ?: "body:$cleanTitle\n$actual"
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val digest = computeEditionDigest(cleanTitle, cleanSummary, actual, updatedAt)
        return FeedEntry(
            key = key,
            url = link,
            title = cleanTitle,
            summary = cleanSummary,
            body = actual,
            html = html,
            language = language.take(48),
            externalId = cleanId,
            publishedAt = publishedAt,
            updatedAt = updatedAt,
            editionDigest = digest,
        )
    }

    private fun parseTimestamp(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun display(text: String): String = Jsoup.parseBodyFragment(text.take(8_000)).text().trim().take(400)

    private fun feedLink(base: URI?, value: String?, allowLoopbackHttp: Boolean): URI? =
        value?.trim()?.substringBefore('#')?.takeIf { it.length in 1..4096 }?.let { resolveWebUri(base, it, allowLoopbackHttp) }

    private fun sameOrigin(a: URI, b: URI): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> 443
    }
}
