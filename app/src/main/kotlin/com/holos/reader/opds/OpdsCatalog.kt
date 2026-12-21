package com.holos.reader.opds

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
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
private const val OPDS_NS = "http://opds-spec.org/2010/catalog"
private const val THR_NS = "http://purl.org/syndication/thread/1.0"
private const val CALIBRE_NS = "http://calibre.kovidgoyal.net/2009/metadata"
private const val DCTERMS_NS = "http://purl.org/dc/terms/"
private const val DC_ELEMENTS_NS = "http://purl.org/dc/elements/1.1/"
private const val ACQUISITION = "http://opds-spec.org/acquisition"
private const val FACET = "http://opds-spec.org/facet"
private const val IMAGE = "http://opds-spec.org/image"
private const val THUMBNAIL = "http://opds-spec.org/image/thumbnail"

internal data class OpdsFacet(
    val group: String,
    val title: String,
    val href: URI,
    val active: Boolean = false,
    val count: Long? = null,
)

internal data class OpdsLink(
    val title: String,
    val href: URI,
    val rel: String = "subsection",
    val type: String? = null,
)

internal enum class OpdsUnsupportedReason {
    PROTECTED_OR_INDIRECT,
    PURCHASE,
    LOAN,
}

internal data class OpdsUnsupportedEntry(
    val title: String,
    val authors: List<String>,
    val reason: OpdsUnsupportedReason,
)

internal data class OpdsEntry(
    val title: String,
    val authors: List<String>,
    val summary: String?,
    val catalog: URI?,
    val epub: URI?,
    val section: String? = null,
    val cover: URI? = null,
    val series: String? = null,
    val seriesPosition: String? = null,
    val epubAlternates: List<URI> = emptyList(),
    val id: String? = null,
    val language: String? = null,
    val updated: String? = null,
    val acquisitionTitle: String? = null,
    val fullCover: URI? = null,
    val epubLength: Long? = null,
    val numberOfItems: Long? = null,
) {
    val allEpubLinks: List<URI> get() = if (epub == null) emptyList() else (listOf(epub) + epubAlternates).distinct()
    val detailCover: URI? get() = fullCover ?: cover
}

internal data class OpdsFeed(
    val title: String,
    val entries: List<OpdsEntry>,
    val next: URI?,
    val search: OpdsSearch?,
    val previous: URI? = null,
    val total: Long? = null,
    val facets: List<OpdsFacet> = emptyList(),
    val unsupported: List<OpdsUnsupportedEntry> = emptyList(),
    val subsections: List<OpdsLink> = emptyList(),
    val start: URI? = null,
    val self: URI? = null,
    val sourceUrl: URI? = null,
    val up: URI? = null,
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
        val unsupported = mutableListOf<OpdsUnsupportedEntry>()
        val entries = publications.mapNotNull { entry ->
            val links = entry.links()
            val directEpubNodes = links.filter { link ->
                mime(link["type"]) in listOf("application/epub+zip", "application/x-epub+zip") &&
                    (link.rel(ACQUISITION) || link.rel("$ACQUISITION/open-access")) &&
                    !link.hasIndirectOrPrice()
            }.sortedByDescending { it.rel("$ACQUISITION/open-access") }
            // R431: Keep each direct EPUB link's title and valid byte length bound to that link.
            val directEpubLinks = directEpubNodes.mapNotNull { link ->
                val href = link.href() ?: return@mapNotNull null
                val linkTitle = link["title"]?.trim()?.takeIf(String::isNotBlank)
                val linkLength = link["length"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                Triple(href, linkTitle, linkLength)
            }.distinctBy { it.first }
            val directEpubs = directEpubLinks.map { it.first }
            val epub = directEpubs.firstOrNull()
            val acquisitionTitle = directEpubLinks.firstOrNull()?.second
            val epubLength = directEpubLinks.firstOrNull()?.third
            val catalog = links.firstNotNullOfOrNull { link ->
                link.href().takeIf {
                    mime(link["type"]) in listOf("application/atom+xml", "application/opds+json") && !link.rel("self")
                }
            }
            val title = entry.atom("title")?.value()?.ifBlank { "Untitled" } ?: "Untitled"
            val authors = entry.children.filter { it.namespace == ATOM && it.name == "author" }
                .mapNotNull { it.atom("name")?.value()?.takeIf(String::isNotBlank) }
            if (catalog == null && epub == null) {
                val reason = links.firstNotNullOfOrNull { link ->
                    when {
                        link.rel("$ACQUISITION/borrow") -> OpdsUnsupportedReason.LOAN
                        link.rel("$ACQUISITION/buy") || link.rel("$ACQUISITION/subscribe") -> OpdsUnsupportedReason.PURCHASE
                        link.hasIndirectOrPrice() -> OpdsUnsupportedReason.PROTECTED_OR_INDIRECT
                        else -> null
                    }
                }
                if (reason != null) unsupported += OpdsUnsupportedEntry(title, authors, reason)
                return@mapNotNull null
            }
            val fullImage = links.firstNotNullOfOrNull { link ->
                link.href().takeIf { link.rel(IMAGE) && mime(link["type"])?.startsWith("image/") == true }
            }
            val thumbnailImage = links.firstNotNullOfOrNull { link ->
                link.href().takeIf { link.rel(THUMBNAIL) && mime(link["type"])?.startsWith("image/") == true }
            }
            val cover = thumbnailImage ?: fullImage
            val calibreSeries = entry.children.firstOrNull {
                (it.namespace == CALIBRE_NS || it.namespace?.contains("calibre", ignoreCase = true) == true) &&
                    it.name == "series"
            }?.value()?.takeIf(String::isNotBlank)
            val calibreSeriesIndex = entry.children.firstOrNull {
                (it.namespace == CALIBRE_NS || it.namespace?.contains("calibre", ignoreCase = true) == true) &&
                    it.name == "series_index"
            }?.value()?.takeIf(String::isNotBlank)
            val collectionTitle = links.firstOrNull { it.rel("collection") }
                ?.get("title")?.trim()?.takeIf(String::isNotBlank)
            val series = calibreSeries
                ?: entry.children.firstOrNull { it.namespace == DCTERMS_NS && it.name == "isPartOf" }
                    ?.value()?.takeIf(String::isNotBlank)
                ?: entry.children.firstOrNull {
                    it.namespace == ATOM && it.name == "category" &&
                        it["scheme"]?.lowercase(Locale.ROOT)?.contains("series") == true
                }?.let { (it["label"] ?: it["term"])?.trim()?.takeIf(String::isNotBlank) }
                ?: collectionTitle
            val navCount = links.firstNotNullOfOrNull { link ->
                if (mime(link["type"]) in listOf("application/atom+xml", "application/opds+json") && !link.rel("self")) {
                    link.nsAttr(THR_NS, "count")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
                } else null
            }
            val language = entry.children.firstOrNull {
                (it.namespace == DC_ELEMENTS_NS || it.namespace == DCTERMS_NS) && it.name == "language"
            }?.value()?.takeIf(String::isNotBlank)
            val updated = entry.atom("updated")?.value()?.takeIf(String::isNotBlank)
            val entryId = entry.atom("id")?.value()?.takeIf(String::isNotBlank)
            OpdsEntry(
                title = title,
                authors = authors,
                summary = (entry.atom("summary") ?: entry.atom("content"))?.value()?.takeIf(String::isNotBlank),
                catalog = catalog,
                epub = epub,
                cover = cover,
                series = series,
                seriesPosition = calibreSeriesIndex,
                epubAlternates = directEpubs.drop(1),
                id = entryId,
                language = language,
                updated = updated,
                acquisitionTitle = acquisitionTitle,
                fullCover = fullImage,
                epubLength = epubLength,
                numberOfItems = navCount,
            )
        }
        val rootLinks = root.links()
        val selfLink = rootLinks.firstNotNullOfOrNull { if (it.rel("self")) it.href() else null }
        val startLink = rootLinks.firstNotNullOfOrNull { if (it.rel("start")) it.href() else null }
        val upLink = rootLinks.firstNotNullOfOrNull { if (it.rel("up")) it.href() else null }
        val facets = rootLinks.mapNotNull { link ->
            if (!link.rel(FACET)) return@mapNotNull null
            val href = link.href() ?: return@mapNotNull null
            val facetTitle = link["title"]?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val group = link.nsAttr(OPDS_NS, "facetGroup")?.trim()?.takeIf(String::isNotBlank) ?: "Filter"
            val active = link.nsAttr(OPDS_NS, "activeFacet").equals("true", ignoreCase = true)
            val count = link.nsAttr(THR_NS, "count")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            OpdsFacet(group, facetTitle, href, active, count)
        }
        val subsections = rootLinks.mapNotNull { link ->
            if (!link.rel("subsection")) return@mapNotNull null
            val type = mime(link["type"])
            if (type != null && type !in listOf("application/atom+xml", "application/opds+json", "application/xml", "text/xml")) {
                return@mapNotNull null
            }
            val href = link.href() ?: return@mapNotNull null
            val linkTitle = link["title"]?.trim()?.takeIf(String::isNotBlank)
                ?: href.path?.trim('/')?.substringAfterLast('/')?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            OpdsLink(title = linkTitle, href = href, rel = "subsection", type = type)
        }.distinctBy { it.href }
        return OpdsFeed(
            title = root.atom("title")?.value().orEmpty(),
            entries = entries,
            next = rootLinks.firstNotNullOfOrNull { if (it.rel("next")) it.href() else null },
            search = rootLinks.firstNotNullOfOrNull { link ->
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
            previous = rootLinks.firstNotNullOfOrNull { if (it.rel("previous") || it.rel("prev")) it.href() else null },
            facets = facets,
            unsupported = unsupported,
            subsections = subsections,
            start = startLink,
            self = selfLink,
            sourceUrl = url,
            up = upLink,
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

    private class Node(
        val namespace: String,
        val name: String,
        val base: URI?,
        val attributes: Map<String, String>,
        val namespacedAttributes: Map<Pair<String, String>, String> = emptyMap(),
    ) {
        val pieces = mutableListOf<Any>()
        val children get() = pieces.filterIsInstance<Node>()
        operator fun get(name: String) = attributes[name]
        fun nsAttr(ns: String, localName: String) = namespacedAttributes[ns to localName]
        fun atom(name: String): Node? = children.firstOrNull { it.namespace == ATOM && it.name == name }
        fun links() = children.filter { it.namespace == ATOM && it.name == "link" }
        fun href(): URI? = this["href"]?.let { resolveHttps(base, it) }
        fun rel(value: String) = this["rel"]?.split(Regex("\\s+"))?.contains(value) == true
        fun hasIndirectOrPrice(): Boolean = children.any {
            it.namespace == OPDS_NS && (it.name == "indirectAcquisition" || it.name == "price")
        }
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
                    (0 until attributes.length).filter { attributes.getURI(it).isNotEmpty() }
                        .associate { (attributes.getURI(it) to attributes.getLocalName(it)) to attributes.getValue(it) },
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

internal fun isLoopbackHost(host: String?): Boolean =
    host.equals("127.0.0.1", ignoreCase = true) ||
        host.equals("localhost", ignoreCase = true) ||
        host.equals("::1", ignoreCase = true) ||
        host.equals("[::1]", ignoreCase = true)

internal fun requireWebUri(uri: URI, allowLoopbackHttp: Boolean = false): URI {
    if (!allowLoopbackHttp) return requireHttps(uri)
    val schemeOk = uri.scheme.equals("https", ignoreCase = true) ||
        (uri.scheme.equals("http", ignoreCase = true) && isLoopbackHost(uri.host))
    require(schemeOk && uri.host != null && uri.rawUserInfo == null &&
        uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)
    ) { "Expected an HTTPS (or loopback HTTP) URL without embedded credentials or fragment" }
    return uri
}

internal fun resolveHttps(base: URI?, href: String): URI? = resolveWebUri(base, href, allowLoopbackHttp = false)

internal fun resolveWebUri(base: URI?, href: String, allowLoopbackHttp: Boolean = false): URI? = try {
    val path = URI(href.trim())
    val resolved = if (path.rawPath == "" && path.rawQuery != null && path.rawAuthority == null && !path.isAbsolute) {
        base?.let { URI(it.toASCIIString().substringBefore('?') + "?" + path.rawQuery) }
    } else {
        base?.resolve(path) ?: path
    }
    resolved?.let { requireWebUri(it, allowLoopbackHttp) }
} catch (_: IllegalArgumentException) {
    null
} catch (_: java.net.URISyntaxException) {
    null
}

internal data class OpdsFilteredPage(
    val entries: List<OpdsEntry>,
    val unsupported: List<OpdsUnsupportedEntry>,
) {
    val isEmpty: Boolean get() = entries.isEmpty() && unsupported.isEmpty()
    val visibleCount: Int get() = entries.size + unsupported.size
}

private fun normalizeOpdsFilterText(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)

private fun tokenizeOpdsFilter(query: String): List<String> =
    normalizeOpdsFilterText(query.trim()).split(Regex("\\s+")).filter { it.isNotEmpty() }

internal fun filterOpdsEntries(
    entries: List<OpdsEntry>,
    query: String,
    isSeriesView: Boolean = false,
): List<OpdsEntry> {
    val tokens = tokenizeOpdsFilter(query)
    if (tokens.isEmpty()) return entries
    return entries.filter { entry ->
        val haystack = normalizeOpdsFilterText(buildString {
            append(entry.title).append(' ')
            entry.authors.forEach { append(it).append(' ') }
            entry.summary?.let { append(it).append(' ') }
            entry.series?.let { append(it).append(' ') }
            entry.seriesPosition?.let { append(it).append(' ') }
            entry.section?.let { append(it).append(' ') }
            entry.language?.let { append(it).append(' ') }
            entry.acquisitionTitle?.let { append(it).append(' ') }
            // R816: Include displayed localized volume labels when filtering inside a series view.
            if (isSeriesView) {
                val parsed = parseOpdsVolume(entry)
                val volNum = parsed?.volumeNumber
                if (volNum != null) {
                    val formatted = formatOpdsVolumeNumber(volNum)
                    append("Volume ").append(formatted).append(' ')
                    append("Том ").append(formatted).append(' ')
                }
                parsed?.volumeSuffix?.takeIf(String::isNotBlank)?.let { append(it).append(' ') }
            }
        })
        tokens.all { it in haystack }
    }
}

internal fun filterOpdsUnsupportedEntries(
    entries: List<OpdsUnsupportedEntry>,
    query: String,
): List<OpdsUnsupportedEntry> {
    val tokens = tokenizeOpdsFilter(query)
    if (tokens.isEmpty()) return entries
    return entries.filter { entry ->
        val haystack = normalizeOpdsFilterText(buildString {
            append(entry.title).append(' ')
            entry.authors.forEach { append(it).append(' ') }
        })
        tokens.all { it in haystack }
    }
}

internal fun filterOpdsFeedPage(
    feed: OpdsFeed,
    query: String,
    isSeriesView: Boolean = false,
): OpdsFilteredPage = OpdsFilteredPage(
    entries = filterOpdsEntries(feed.entries, query, isSeriesView = isSeriesView),
    unsupported = filterOpdsUnsupportedEntries(feed.unsupported, query),
)

internal fun opdsVisibleListingCount(feed: OpdsFeed): Int = feed.entries.size + feed.unsupported.size

internal fun formatOpdsUpdatedDate(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val match = Regex("^(\\d{4}-\\d{2}-\\d{2})").find(trimmed)
    return match?.groupValues?.getOrNull(1)
}


internal data class OpdsParsedVolume(
    val entry: OpdsEntry,
    val seriesTitle: String,
    val seriesKey: String,
    val volumeNumber: Double?,
    val volumeSuffix: String?,
)

internal sealed interface OpdsGroupedItem {
    data class Single(val entry: OpdsEntry, val parsed: OpdsParsedVolume?) : OpdsGroupedItem
    data class Series(
        val seriesKey: String,
        val title: String,
        val authors: List<String>,
        val coverEntry: OpdsEntry,
        val volumes: List<OpdsParsedVolume>,
        val latestUpdated: String?,
    ) : OpdsGroupedItem
}

private val OPDS_VOL_TOKEN_REGEX = Regex(
    """(?i)(?:^|[\s_\-.(\[])(?:vol(?:ume)?|v|том|т|book|bk|part|pt|книга|ч|ch(?:apter)?)\.?\s*0*(\d+(?:[.,]\d+)?)(?=$|[\s_\-.)\]])"""
)
private val OPDS_HASH_VOL_REGEX = Regex("""#0*(\d+(?:[.,]\d+)?)(?=$|[\s_\-.)\]])""")
private val OPDS_INLINE_SUFFIX_REGEX = Regex(
    """(?i)(?:\s*[,:\-–—]\s*|\s+)(?:vol(?:ume)?|том|т\.|book|книга|#)\.?\s*0*(\d+(?:[.,]\d+)?)(?:\b.*)?$"""
)
private val OPDS_TRAILING_NUM_REGEX = Regex(
    """(?i)(?:^|[\s_\-.])0*(\d+(?:[.,]\d+)?)(?:[\s_\-.]*(?:ua|uk|en|ru|jp|epub|final|v\d+|rev\d+))*$"""
)
private val OPDS_DASH_SPLIT_REGEX = Regex("""\s+[—–]\s+""")

internal fun formatOpdsVolumeNumber(num: Double): String {
    val asLong = num.toLong()
    return if (num == asLong.toDouble()) {
        asLong.toString()
    } else {
        String.format(Locale.ROOT, "%.2f", num).trimEnd('0').trimEnd('.')
    }
}

private fun normalizeOpdsSeriesKey(raw: String): String =
    java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC).lowercase(Locale.ROOT)
        .replace(Regex("""[\s ]+"""), " ")
        .trim()
        .trimEnd(':', '-', '–', '—', ',', '.')
        .trim()

private fun normalizeOpdsAuthorKey(authors: List<String>): String =
    authors.map { normalizeOpdsSeriesKey(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .joinToString(",")

private fun scopedOpdsSeriesKey(labelKey: String, authors: List<String>): String {
    val authorKey = normalizeOpdsAuthorKey(authors)
    return if (authorKey.isEmpty()) labelKey else "$labelKey|by:$authorKey"
}

private fun extractOpdsExplicitVolumeMarker(text: String?): Double? {
    if (text.isNullOrBlank()) return null
    val cleaned = text.trim().removeSuffix(".epub").removeSuffix(".EPUB")
    val match = OPDS_VOL_TOKEN_REGEX.find(cleaned) ?: OPDS_HASH_VOL_REGEX.find(cleaned)
    val raw = match?.groupValues?.getOrNull(1)?.replace(',', '.') ?: return null
    val parsed = raw.toDoubleOrNull() ?: return null
    return if (parsed in 0.0..9999.0) parsed else null
}

private fun extractOpdsVolumeNumber(text: String?): Double? {
    if (text.isNullOrBlank()) return null
    val cleaned = text.trim().removeSuffix(".epub").removeSuffix(".EPUB")
    val match = OPDS_VOL_TOKEN_REGEX.find(cleaned)
        ?: OPDS_HASH_VOL_REGEX.find(cleaned)
        ?: OPDS_TRAILING_NUM_REGEX.find(cleaned)
    val raw = match?.groupValues?.getOrNull(1)?.replace(',', '.') ?: return null
    val parsed = raw.toDoubleOrNull() ?: return null
    return if (parsed in 0.0..9999.0) parsed else null
}

private fun cleanOpdsVolumeSuffix(raw: String): String {
    return raw.trim()
        .removeSuffix(".epub")
        .removeSuffix(".EPUB")
        .replace('_', ' ')
        .replace(Regex("""\s+"""), " ")
        .trim()
}

internal fun parseOpdsVolume(entry: OpdsEntry): OpdsParsedVolume? {
    if (entry.epub == null) return null

    // 1. Explicit OPDS series metadata
    val explicitSeries = entry.series?.trim()?.takeIf { it.isNotBlank() }
    if (explicitSeries != null) {
        val labelKey = normalizeOpdsSeriesKey(explicitSeries)
        if (labelKey.length >= 2) {
            val scopedKey = scopedOpdsSeriesKey(labelKey, entry.authors)
            val volNum = entry.seriesPosition?.replace(',', '.')?.toDoubleOrNull()
                ?: extractOpdsExplicitVolumeMarker(entry.title)
                ?: extractOpdsExplicitVolumeMarker(entry.acquisitionTitle)
            return OpdsParsedVolume(
                entry = entry,
                seriesTitle = explicitSeries,
                seriesKey = scopedKey,
                volumeNumber = volNum,
                volumeSuffix = entry.seriesPosition?.takeIf { it.isNotBlank() },
            )
        }
    }

    val title = entry.title.trim()

    // 2. Em-dash / en-dash split: "<Series Title> — <Volume/File>" (e.g. Ranobe Workspace)
    val dashMatches = OPDS_DASH_SPLIT_REGEX.findAll(title).toList()
    if (dashMatches.isNotEmpty()) {
        val split = dashMatches.last()
        val left = title.substring(0, split.range.first).trim()
        val right = title.substring(split.range.last + 1).trim()
        val volNum = extractOpdsVolumeNumber(right) ?: extractOpdsVolumeNumber(entry.acquisitionTitle)
        val looksLikeVolOrFile = volNum != null ||
            right.contains('_') ||
            right.endsWith(".epub", ignoreCase = true) ||
            Regex("""(?i)\b(vol|volume|том|book|part|ss|ex|extra|prologue|epilogue|side|afterword|bonus)\b""").containsMatchIn(right)
        val labelKey = normalizeOpdsSeriesKey(left)
        if (labelKey.length >= 2 && right.isNotBlank() && looksLikeVolOrFile) {
            return OpdsParsedVolume(
                entry = entry,
                seriesTitle = left,
                seriesKey = scopedOpdsSeriesKey(labelKey, entry.authors),
                volumeNumber = volNum,
                volumeSuffix = cleanOpdsVolumeSuffix(right),
            )
        }
    }

    // 3. Inline volume suffix: "<Series Title> Vol. 11" / "<Series Title> Том 3" / "<Series Title> #04"
    val inlineMatch = OPDS_INLINE_SUFFIX_REGEX.find(title)
    if (inlineMatch != null) {
        val left = title.substring(0, inlineMatch.range.first).trim().trimEnd(',', ':', '-', '–', '—').trim()
        val right = title.substring(inlineMatch.range.first).trim().trimStart(',', ':', '-', '–', '—').trim()
        val volNum = inlineMatch.groupValues.getOrNull(1)?.replace(',', '.')?.toDoubleOrNull()
        val labelKey = normalizeOpdsSeriesKey(left)
        if (labelKey.length >= 2 && volNum != null && volNum in 0.0..9999.0) {
            return OpdsParsedVolume(
                entry = entry,
                seriesTitle = left,
                seriesKey = scopedOpdsSeriesKey(labelKey, entry.authors),
                volumeNumber = volNum,
                volumeSuffix = cleanOpdsVolumeSuffix(right),
            )
        }
    }

    return null
}

internal fun groupOpdsEntries(entries: List<OpdsEntry>): List<OpdsGroupedItem> {
    if (entries.isEmpty()) return emptyList()
    val parsedByIndex = entries.map(::parseOpdsVolume)
    val buckets = LinkedHashMap<String, MutableList<OpdsParsedVolume>>()
    for (parsed in parsedByIndex) {
        if (parsed != null) {
            buckets.getOrPut(parsed.seriesKey) { mutableListOf() }.add(parsed)
        }
    }

    val emittedSeries = HashSet<String>()
    val result = ArrayList<OpdsGroupedItem>(entries.size)
    for (i in entries.indices) {
        val entry = entries[i]
        val parsed = parsedByIndex[i]
        if (parsed == null) {
            result += OpdsGroupedItem.Single(entry, null)
            continue
        }
        val bucket = buckets[parsed.seriesKey]
        if (bucket == null || bucket.size < 2) {
            result += OpdsGroupedItem.Single(entry, parsed)
            continue
        }
        if (!emittedSeries.add(parsed.seriesKey)) continue

        val sortedVolumes = bucket.sortedWith(
            compareBy<OpdsParsedVolume>(
                { it.volumeNumber == null },
                { it.volumeNumber ?: Double.MAX_VALUE },
                { it.volumeSuffix?.lowercase(Locale.ROOT).orEmpty() },
                { it.entry.title.lowercase(Locale.ROOT) },
            )
        )
        val coverEntry = sortedVolumes.firstOrNull { it.entry.cover != null }?.entry
            ?: sortedVolumes.first().entry
        val authors = sortedVolumes.flatMap { it.entry.authors }.distinct()
        val latestUpdated = sortedVolumes.mapNotNull { it.entry.updated?.takeIf(String::isNotBlank) }.maxOrNull()
        val displayTitle = sortedVolumes.first().seriesTitle
        result += OpdsGroupedItem.Series(
            seriesKey = parsed.seriesKey,
            title = displayTitle,
            authors = authors,
            coverEntry = coverEntry,
            volumes = sortedVolumes,
            latestUpdated = latestUpdated,
        )
    }
    return result
}

internal fun countOpdsGroupedSeries(entries: List<OpdsEntry>): Int =
    groupOpdsEntries(entries).count { it is OpdsGroupedItem.Series }
