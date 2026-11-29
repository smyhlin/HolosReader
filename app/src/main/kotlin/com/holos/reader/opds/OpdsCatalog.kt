package com.holos.reader.opds

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2

private const val ATOM = "http://www.w3.org/2005/Atom"
private const val OPENSEARCH = "http://a9.com/-/spec/opensearch/1.1/"
private const val ACQUISITION = "http://opds-spec.org/acquisition"

internal data class OpdsEntry(
    val title: String,
    val authors: List<String>,
    val summary: String?,
    val catalog: URI?,
    val epub: URI?,
    val section: String? = null,
)

internal data class OpdsFeed(
    val title: String,
    val entries: List<OpdsEntry>,
    val next: URI?,
    val search: OpdsSearch?,
    val previous: URI? = null,
    val total: Long? = null,
)

internal sealed interface OpdsSearch {
    data class Description(val url: URI) : OpdsSearch
    data class Template(val base: URI, val href: String) : OpdsSearch
    data class UriTemplate(val base: URI, val href: String) : OpdsSearch
}

internal object OpdsCatalog {
    fun feed(input: InputStream, url: URI): OpdsFeed {
        val bytes = boundedDocument(input)
        val prefix = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (prefix.startsWith('{')) {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
            return OpdsJsonCatalog.feed(text, url)
        }
        val root = xml(bytes.inputStream(), url)
        require(root.namespace == ATOM && root.name in listOf("feed", "entry")) { "Expected an OPDS Atom feed or entry" }
        val publications = if (root.name == "entry") listOf(root) else root.children.filter { it.namespace == ATOM && it.name == "entry" }
        val entries = publications.mapNotNull { entry ->
            val links = entry.links()
            val epub = links.firstNotNullOfOrNull { link ->
                link.href().takeIf {
                    mime(link["type"]) in listOf("application/epub+zip", "application/x-epub+zip") &&
                        (link.rel(ACQUISITION) || link.rel("$ACQUISITION/open-access"))
                }
            }
            val catalog = links.firstNotNullOfOrNull { link ->
                link.href().takeIf {
                    mime(link["type"]) in listOf("application/atom+xml", "application/opds+json") && !link.rel("self")
                }
            }
            if (catalog == null && epub == null) return@mapNotNull null
            OpdsEntry(
                entry.atom("title")?.value()?.ifBlank { "Untitled" } ?: "Untitled",
                entry.children.filter { it.namespace == ATOM && it.name == "author" }
                    .mapNotNull { it.atom("name")?.value()?.takeIf(String::isNotBlank) },
                (entry.atom("summary") ?: entry.atom("content"))?.value()?.takeIf(String::isNotBlank),
                catalog,
                epub,
            )
        }
        return OpdsFeed(
            root.atom("title")?.value().orEmpty(),
            entries,
            root.links().firstNotNullOfOrNull { if (it.rel("next")) it.href() else null },
            root.links().firstNotNullOfOrNull { link ->
                if (!link.rel("search")) return@firstNotNullOfOrNull null
                when (mime(link["type"])) {
                    "application/opensearchdescription+xml" -> link.href()?.let(OpdsSearch::Description)
                    null, "application/atom+xml", "application/opds+json" -> {
                        val base = link.base ?: return@firstNotNullOfOrNull null
                        val href = link["href"] ?: return@firstNotNullOfOrNull null
                        if (searchUrl(base, href, "test") == null) null else OpdsSearch.Template(base, href)
                    }
                    else -> null
                }
            },
            previous = root.links().firstNotNullOfOrNull { if (it.rel("previous") || it.rel("prev")) it.href() else null },
        )
    }

    fun search(input: InputStream, url: URI, query: String): URI {
        val root = xml(input, url)
        require(root.name == "OpenSearchDescription" && root.namespace == OPENSEARCH) { "Expected an OpenSearch description" }
        for (child in root.children) {
            if (child.namespace != OPENSEARCH || child.name != "Url" || mime(child["type"]) !in listOf("application/atom+xml", "application/opds+json")) continue
            val template = child["template"] ?: continue
            searchUrl(child.base, template, query)?.let { return it }
        }
        throw IllegalArgumentException("No supported OPDS search template")
    }

    // Android uses ICU regexes, which require literal closing braces to be escaped.
    private val searchTerms = Regex("""\{searchTerms\??\}""")
    private val optionalParameters = Regex("""\{[\w:]+\?\}""")

    fun searchUrl(base: URI?, template: String, query: String): URI? {
        if (!searchTerms.containsMatchIn(template)) return null
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name()).replace("+", "%20")
        return resolveHttps(base, searchTerms.replace(template, encoded).replace(optionalParameters, ""))
    }

    private fun boundedDocument(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("OPDS request cancelled")
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > 2 * 1024 * 1024) throw OpdsLimitException()
            output.write(buffer, 0, count)
        }
    }

    private fun mime(type: String?): String? = type?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)

    private class Node(val namespace: String, val name: String, val base: URI?, val attributes: Map<String, String>) {
        val pieces = mutableListOf<Any>()
        val children get() = pieces.filterIsInstance<Node>()
        operator fun get(name: String) = attributes[name]
        fun atom(name: String): Node? = children.firstOrNull { it.namespace == ATOM && it.name == name }
        fun links() = children.filter { it.namespace == ATOM && it.name == "link" }
        fun href(): URI? = this["href"]?.let { resolveHttps(base, it) }
        fun rel(value: String) = this["rel"]?.split(Regex("\\s+"))?.contains(value) == true
        fun value(): String = buildString {
            for (piece in pieces) append(if (piece is Node) piece.value() else piece)
        }.trim()
    }

    private fun xml(input: InputStream, url: URI): Node {
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        val handler = object : DefaultHandler2() {
            val stack = ArrayDeque<Node>()
            var root: Node? = null
            var nodes = 0
            override fun startDTD(name: String?, publicId: String?, systemId: String?) {
                throw SAXException("DOCTYPE is forbidden in OPDS")
            }

            override fun startElement(namespace: String, localName: String, qName: String, attributes: Attributes) {
                if (++nodes > 20_000 || stack.size >= 32) throw SAXException("OPDS document exceeds structural limits")
                val parent = stack.lastOrNull()
                val base = if (parent == null) url else parent.base
                val declared = attributes.getValue("http://www.w3.org/XML/1998/namespace", "base")
                val node = Node(
                    namespace,
                    localName,
                    if (declared == null) base else resolveHttps(base, declared),
                    (0 until attributes.length).filter { attributes.getURI(it).isEmpty() }
                        .associate { attributes.getLocalName(it) to attributes.getValue(it) },
                )
                if (parent == null) root = node else parent.pieces.add(node)
                stack.addLast(node)
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                stack.lastOrNull()?.pieces?.add(String(ch, start, length))
            }

            override fun endElement(uri: String, localName: String, qName: String) {
                stack.removeLast()
            }
        }
        parser.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        parser.contentHandler = handler
        parser.errorHandler = handler
        parser.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("External XML entities are forbidden") }
        parser.parse(InputSource(input))
        return requireNotNull(handler.root) { "Empty OPDS document" }
    }
}

internal fun requireHttps(uri: URI): URI {
    require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null && uri.rawUserInfo == null &&
        uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)
    ) { "Expected an HTTPS URL without embedded credentials or fragment" }
    return uri
}

internal fun resolveHttps(base: URI?, href: String): URI? = try {
    val path = URI(href.trim())
    val resolved = if (path.rawPath == "" && path.rawQuery != null && path.rawAuthority == null && !path.isAbsolute) {
        base?.let { URI(it.toASCIIString().substringBefore('?') + "?" + path.rawQuery) }
    } else {
        base?.resolve(path) ?: path
    }
    resolved?.let(::requireHttps)
} catch (_: IllegalArgumentException) {
    null
} catch (_: java.net.URISyntaxException) {
    null
}
