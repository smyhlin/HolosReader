package com.holos.reader.opds

import com.holos.reader.util.BoundedJson
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** OPDS 2 collections and direct EPUB acquisitions (https://specs.opds.io/opds-2.0). */
internal object OpdsJsonCatalog {
    private val catalogs = setOf("application/opds+json", "application/atom+xml", "application/opds-publication+json")
    private val downloads = setOf(
        "download", "acquisition",
        "http://opds-spec.org/acquisition", "http://opds-spec.org/acquisition/open-access",
    )

    fun feed(text: String, source: URI): OpdsFeed {
        val root = BoundedJson(text).read()
        val metadata = root.obj("metadata") ?: throw IllegalArgumentException("Missing OPDS metadata")
        val title = localized(metadata["title"]).orEmpty()
        require(title.isNotBlank()) { "Missing OPDS title" }
        val entries = mutableListOf<OpdsEntry>()
        val facets = mutableListOf<OpdsFacet>()
        val unsupported = mutableListOf<OpdsUnsupportedEntry>()
        fun collect(collection: Map<*, *>, section: String?) {
            collection.objects("navigation").forEach { link ->
                navigation(link, source, section)?.let(entries::add)
            }
            collection.objects("publications").forEach { item ->
                publication(item, source, section, unsupported)?.let(entries::add)
            }
        }
        val hasCollection = listOf("navigation", "publications", "groups").any { root[it] is List<*> }
        if (hasCollection) {
            collect(root, null)
            root.objects("groups").forEach { group ->
                val section = localized(group.obj("metadata")?.get("title"))
                collect(group, section)
                group.objects("links").firstOrNull { it.rel("self") }?.let { link ->
                    navigation(link + mapOf("title" to section), source, section)?.let { entry ->
                        if (entry.catalog != source) entries += entry
                    }
                }
            }
            root.objects("facets").forEach { facet ->
                val section = localized(facet.obj("metadata")?.get("title"))
                val group = section ?: "Filter"
                facet.objects("links").forEach { link ->
                    val href = link.href(source)
                    val facetTitle = localized(link["title"])?.takeIf(String::isNotBlank)
                    val count = (link.obj("properties")?.get("numberOfItems") as? BigDecimal)?.let {
                        try { it.longValueExact().takeIf { c -> c >= 0 } } catch (_: ArithmeticException) { null }
                    }
                    if (href != null && facetTitle != null && link.mime() in catalogs && link["templated"] != true) {
                        facets += OpdsFacet(group, facetTitle, href, active = link.rel("self"), count = count)
                    }
                    if (!link.rel("self")) navigation(link, source, section)?.let(entries::add)
                }
            }
        } else {
            // A partial publication may lead to its full OPDS publication document, or resolve to
            // a recognized informational loan/purchase/indirect-only publication.
            val entry = publication(root, source, null, unsupported)
            if (entry != null) {
                entries += entry
            } else if (unsupported.isEmpty()) {
                throw IllegalArgumentException("Expected an OPDS feed or downloadable publication")
            }
        }
        val links = root.objects("links")
        val subsections = links.mapNotNull { link ->
            if (!link.rel("subsection") || link["templated"] == true) return@mapNotNull null
            val mimeType = link.mime()
            if (mimeType != null && mimeType !in catalogs) return@mapNotNull null
            val href = link.href(source) ?: return@mapNotNull null
            val linkTitle = localized(link["title"])?.takeIf(String::isNotBlank)
                ?: href.path?.trim('/')?.substringAfterLast('/')?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            OpdsLink(title = linkTitle, href = href, rel = "subsection", type = mimeType)
        }.distinctBy { it.href }
        return OpdsFeed(
            title = title,
            entries = entries.distinctBy { listOf(it.title, it.catalog, it.epub, it.section) },
            next = links.firstNotNullOfOrNull { if (it.rel("next")) it.href(source) else null },
            search = links.firstNotNullOfOrNull { link ->
                val href = link["href"] as? String
                if (!link.rel("search") || link["templated"] != true || href == null || link.mime() !in catalogs) null
                else if (searchUrl(source, href, "test") == null) null
                else OpdsSearch.UriTemplate(source, href)
            },
            previous = links.firstNotNullOfOrNull { if (it.rel("previous") || it.rel("prev")) it.href(source) else null },
            total = (metadata["numberOfItems"] as? BigDecimal)?.let {
                try { it.longValueExact().takeIf { count -> count >= 0 } } catch (_: ArithmeticException) { null }
            },
            facets = facets,
            unsupported = unsupported,
            subsections = subsections,
            start = links.firstNotNullOfOrNull { if (it.rel("start")) it.href(source) else null },
            sourceUrl = source,
            self = links.firstNotNullOfOrNull { if (it.rel("self")) it.href(source) else null },
            up = links.firstNotNullOfOrNull { if (it.rel("up")) it.href(source) else null },
        )
    }

    private fun navigation(link: Map<*, *>, source: URI, section: String?): OpdsEntry? {
        if (link.mime() !in catalogs || link["templated"] == true) return null
        val href = link.href(source) ?: return null
        val title = localized(link["title"])?.takeIf(String::isNotBlank) ?: return null
        val props = link.obj("properties")
        val numberOfItems = ((props?.get("numberOfItems") ?: link["numberOfItems"]) as? BigDecimal)?.let {
            try { it.longValueExact().takeIf { c -> c >= 0 } } catch (_: ArithmeticException) { null }
        }
        val cover = extractLinkThumbnail(link, props, source)
        val summary = localized(link["description"])?.takeIf(String::isNotBlank)
            ?: localized(props?.get("description"))?.takeIf(String::isNotBlank)
        return OpdsEntry(
            title = title,
            authors = emptyList(),
            summary = summary,
            catalog = href,
            epub = null,
            section = section,
            cover = cover,
            fullCover = cover,
            numberOfItems = numberOfItems,
        )
    }

    private fun extractLinkThumbnail(link: Map<*, *>, props: Map<*, *>?, source: URI): URI? {
        fun parseThumb(raw: Any?): URI? = when (raw) {
            is String -> resolveHttps(source, raw)
            is Map<*, *> -> raw.href(source)
            is List<*> -> raw.firstNotNullOfOrNull { parseThumb(it) }
            else -> null
        }
        return parseThumb(link["thumbnail"])
            ?: parseThumb(props?.get("thumbnail"))
            ?: link.objects("images").firstNotNullOfOrNull { img ->
                if (img.mime()?.startsWith("image/") != false) img.href(source) else null
            }
    }

    private fun publication(
        publication: Map<*, *>,
        source: URI,
        section: String?,
        unsupported: MutableList<OpdsUnsupportedEntry>,
    ): OpdsEntry? {
        val metadata = publication.obj("metadata") ?: return null
        val title = localized(metadata["title"])?.takeIf(String::isNotBlank) ?: return null
        val links = publication.objects("links")
        val directEpubLinks = links.filter { link ->
            link.mime() in setOf("application/epub+zip", "application/x-epub+zip") &&
                link["templated"] != true && downloads.any { link.rel(it) } &&
                link.obj("properties")?.containsKey("indirectAcquisition") != true &&
                link.obj("properties")?.containsKey("price") != true
        }.sortedByDescending { it.rel("http://opds-spec.org/acquisition/open-access") }
            .mapNotNull { link ->
                link.href(source)?.let { href ->
                    Triple(href, localized(link["title"])?.takeIf(String::isNotBlank), parsePositiveByteCount(link["size"]))
                }
            }.distinctBy { it.first }
        val directEpubs = directEpubLinks.map { it.first }
        val epub = directEpubs.firstOrNull()
        val acquisitionTitle = directEpubLinks.firstOrNull()?.second
        val epubLength = directEpubLinks.firstOrNull()?.third
        val catalog = links.firstNotNullOfOrNull { link ->
            if (link.mime() !in catalogs || link["templated"] == true ||
                (!link.rel("alternate") && !link.rel("self") && !link.rel("subsection"))
            ) null else link.href(source)?.takeIf { it != source }
        }
        val contributors = when (val author = metadata["author"]) {
            is List<*> -> author
            null -> emptyList<Any?>()
            else -> listOf(author)
        }.mapNotNull { author ->
            localized(if (author is Map<*, *>) author["name"] else author)?.takeIf(String::isNotBlank)
        }
        if (epub == null && catalog == null) {
            val reason = links.firstNotNullOfOrNull { link ->
                when {
                    link.rel("borrow") || link.rel("http://opds-spec.org/acquisition/borrow") -> OpdsUnsupportedReason.LOAN
                    link.rel("buy") || link.rel("http://opds-spec.org/acquisition/buy") ||
                        link.rel("subscribe") || link.rel("http://opds-spec.org/acquisition/subscribe") ||
                        link.obj("properties")?.containsKey("price") == true -> OpdsUnsupportedReason.PURCHASE
                    link.obj("properties")?.containsKey("indirectAcquisition") == true -> OpdsUnsupportedReason.PROTECTED_OR_INDIRECT
                    else -> null
                }
            }
            if (reason != null) unsupported += OpdsUnsupportedEntry(title, contributors, reason)
            return null
        }
        val imageLinks = publication.objects("images").mapNotNull { image ->
            if (image.mime()?.startsWith("image/") == true) image.href(source) else null
        }
        val cover = imageLinks.firstOrNull()
        val fullCover = imageLinks.lastOrNull()
        val (series, seriesPosition) = parseSeries(metadata.obj("belongsTo")?.get("series"))
        val language = when (val rawLang = metadata["language"]) {
            is String -> rawLang.trim().takeIf(String::isNotBlank)
            is List<*> -> rawLang.filterIsInstance<String>().firstOrNull()?.trim()?.takeIf(String::isNotBlank)
            else -> null
        }
        val updated = (metadata["modified"] as? String ?: metadata["published"] as? String)?.trim()?.takeIf(String::isNotBlank)
        val identifier = (metadata["identifier"] as? String)?.trim()?.takeIf(String::isNotBlank)
        return OpdsEntry(
            title = title,
            authors = contributors,
            summary = localized(metadata["description"]),
            catalog = catalog,
            epub = epub,
            section = section,
            cover = cover,
            series = series,
            seriesPosition = seriesPosition,
            epubAlternates = directEpubs.drop(1),
            id = identifier,
            language = language,
            updated = updated,
            epubLength = epubLength,
            acquisitionTitle = acquisitionTitle,
            fullCover = fullCover,
        )
    }

    private fun parseSeries(raw: Any?): Pair<String?, String?> {
        val item = when (raw) {
            is List<*> -> raw.firstOrNull()
            else -> raw
        } ?: return null to null
        return when (item) {
            is String -> item.trim().takeIf(String::isNotBlank) to null
            is Map<*, *> -> {
                val name = localized(item["name"])?.takeIf(String::isNotBlank) ?: return null to null
                val pos = when (val p = item["position"]) {
                    is BigDecimal -> p.stripTrailingZeros().toPlainString()
                    is Number -> p.toString()
                    is String -> p.trim().takeIf(String::isNotBlank)
                    else -> null
                }
                name to pos
            }
            else -> null to null
        }
    }

    /** Expands the keyword subset of RFC 6570 used by OPDS. Unset advanced filters are omitted. */
    fun searchUrl(base: URI, template: String, query: String): URI? {
        var hasQuery = false
        var valid = true
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name()).replace("+", "%20")
        val expanded = Regex("""\{([^{}]+)\}""").replace(template) { match ->
            val expression = match.groupValues[1]
            when {
                expression.startsWith('?') || expression.startsWith('&') -> {
                    val names = expression.drop(1).split(',')
                    if (names.any { !it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }) valid = false
                    if ("query" in names) {
                        hasQuery = true
                        "${expression.first()}query=$encoded"
                    } else ""
                }
                expression == "query" -> { hasQuery = true; encoded }
                else -> { valid = false; "" }
            }
        }
        if (!valid || !hasQuery || '{' in expanded || '}' in expanded) return null
        return resolveHttps(base, expanded)
    }

    private fun Map<*, *>.obj(key: String) = this[key] as? Map<*, *>
    private fun Map<*, *>.objects(key: String) = (this[key] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
    private fun Map<*, *>.mime() = (this["type"] as? String)?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    private fun Map<*, *>.href(source: URI) = (this["href"] as? String)?.let { resolveHttps(source, it) }
    private fun Map<*, *>.rel(relation: String): Boolean = when (val value = this["rel"]) {
        is String -> value == relation
        is List<*> -> relation in value
        else -> false
    }

    private fun parsePositiveByteCount(raw: Any?): Long? = when (raw) {
        is BigDecimal -> try {
            val stripped = raw.stripTrailingZeros()
            if (stripped.scale() > 0) null else stripped.longValueExact().takeIf { it > 0L }
        } catch (_: ArithmeticException) {
            null
        }
        is Long -> raw.takeIf { it > 0L }
        is Int -> raw.toLong().takeIf { it > 0L }
        is Short -> raw.toLong().takeIf { it > 0L }
        is Byte -> raw.toLong().takeIf { it > 0L }
        else -> null
    }

    /** R864: Match full locale tag case-insensitively first (e.g. uk-UA), then language, then en, then first non-blank. */
    private fun localized(value: Any?): String? = when (value) {
        is String -> value.trim()
        is Map<*, *> -> {
            val locale = Locale.getDefault()
            val fullTag = locale.toLanguageTag().replace('_', '-').lowercase(Locale.ROOT)
            val language = locale.language.lowercase(Locale.ROOT)
            val entries = value.entries.mapNotNull { (k, v) ->
                val key = (k as? String)?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                val text = (v as? String)?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                key to text
            }
            entries.firstOrNull { it.first == fullTag }?.second
                ?: entries.firstOrNull { it.first == language }?.second
                ?: entries.firstOrNull { it.first.startsWith("$language-") }?.second
                ?: entries.firstOrNull { it.first == "en" }?.second
                ?: entries.firstOrNull { it.first.startsWith("en-") }?.second
                ?: entries.firstOrNull()?.second
        }
        else -> null
    }
}
