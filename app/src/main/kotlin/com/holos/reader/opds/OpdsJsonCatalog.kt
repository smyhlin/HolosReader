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
        fun collect(collection: Map<*, *>, section: String?) {
            collection.objects("navigation").forEach { link ->
                navigation(link, source, section)?.let(entries::add)
            }
            collection.objects("publications").forEach { item ->
                publication(item, source, section)?.let(entries::add)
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
                facet.objects("links").forEach { link ->
                    if (!link.rel("self")) navigation(link, source, section)?.let(entries::add)
                }
            }
        } else {
            // A partial publication may lead to its full OPDS publication document.
            entries += publication(root, source, null)
                ?: throw IllegalArgumentException("Expected an OPDS feed or downloadable publication")
        }
        val links = root.objects("links")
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
        )
    }

    private fun navigation(link: Map<*, *>, source: URI, section: String?): OpdsEntry? {
        if (link.mime() !in catalogs || link["templated"] == true) return null
        val href = link.href(source) ?: return null
        val title = localized(link["title"])?.takeIf(String::isNotBlank) ?: return null
        return OpdsEntry(title, emptyList(), null, href, null, section)
    }

    private fun publication(publication: Map<*, *>, source: URI, section: String?): OpdsEntry? {
        val metadata = publication.obj("metadata") ?: return null
        val title = localized(metadata["title"])?.takeIf(String::isNotBlank) ?: return null
        val links = publication.objects("links")
        val epub = links.firstNotNullOfOrNull { link ->
            if (link.mime() !in setOf("application/epub+zip", "application/x-epub+zip") ||
                link["templated"] == true || downloads.none { link.rel(it) } ||
                link.obj("properties")?.containsKey("indirectAcquisition") == true ||
                link.obj("properties")?.containsKey("price") == true
            ) null else link.href(source)
        }
        val catalog = links.firstNotNullOfOrNull { link ->
            if (link.mime() !in catalogs || link["templated"] == true ||
                (!link.rel("alternate") && !link.rel("self") && !link.rel("subsection"))
            ) null else link.href(source)?.takeIf { it != source }
        }
        if (epub == null && catalog == null) return null
        val contributors = when (val author = metadata["author"]) {
            is List<*> -> author
            null -> emptyList<Any?>()
            else -> listOf(author)
        }.mapNotNull { author ->
            localized(if (author is Map<*, *>) author["name"] else author)?.takeIf(String::isNotBlank)
        }
        return OpdsEntry(title, contributors, localized(metadata["description"]), catalog, epub, section)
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

    private fun localized(value: Any?): String? = when (value) {
        is String -> value.trim()
        is Map<*, *> -> {
            val language = Locale.getDefault().language
            (value[language] as? String ?: value["en"] as? String ?: value.values.filterIsInstance<String>().firstOrNull())?.trim()
        }
        else -> null
    }
}
