package com.holos.reader.epub

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HtmlImportException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

sealed class HtmlResourceResult {
    data class Found(
        val bytes: ByteArray,
        val mediaType: String?,
        val canonicalPath: String,
    ) : HtmlResourceResult()

    data class Missing(val normalizedPath: String) : HtmlResourceResult()

    data class Unreadable(val normalizedPath: String, val reason: String) : HtmlResourceResult()

    data class Rejected(val rawPath: String, val reason: String) : HtmlResourceResult()
}

fun interface HtmlResourceResolver {
    fun resolveRelative(relativePath: String, maxBytes: Int): HtmlResourceResult

    companion object {
        val NONE: HtmlResourceResolver = HtmlResourceResolver { relativePath, _ ->
            HtmlResourceResult.Missing(relativePath)
        }
    }
}

/**
 * Resolves relative sibling resources strictly within [rootDir] on the local filesystem.
 * Rejects path traversal (`..` escaping [rootDir]) and absolute paths.
 */
class FileDirectoryResourceResolver(
    private val rootDir: File,
    private val baseDir: File = rootDir,
) : HtmlResourceResolver {

    private val canonicalRoot: File = rootDir.canonicalFile
    private val canonicalBase: File = baseDir.canonicalFile

    override fun resolveRelative(relativePath: String, maxBytes: Int): HtmlResourceResult {
        val normalized = HtmlImporter.normalizeRelativeResourcePath(relativePath)
            ?: return HtmlResourceResult.Rejected(relativePath, "Unsafe or absolute relative path")
        return try {
            val target = File(canonicalBase, normalized).canonicalFile
            val rootPath = canonicalRoot.path
            val targetPath = target.path
            val insideRoot = targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)
            if (!insideRoot) {
                return HtmlResourceResult.Rejected(relativePath, "Path escapes granted directory")
            }
            if (!target.exists()) {
                return HtmlResourceResult.Missing(normalized)
            }
            if (!target.isFile || !target.canRead()) {
                return HtmlResourceResult.Unreadable(normalized, "Sibling resource is not readable")
            }
            val length = target.length()
            if (length <= 0L) {
                return HtmlResourceResult.Unreadable(normalized, "Sibling resource is empty")
            }
            if (length > maxBytes.toLong()) {
                return HtmlResourceResult.Unreadable(normalized, "Sibling resource exceeds $maxBytes byte limit")
            }
            val bytes = target.readBytes()
            val relToRoot = targetPath.removePrefix(rootPath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
            HtmlResourceResult.Found(
                bytes = bytes,
                mediaType = HtmlImporter.guessMediaTypeFromPath(relToRoot),
                canonicalPath = relToRoot,
            )
        } catch (e: Exception) {
            HtmlResourceResult.Unreadable(normalized, e.message ?: "I/O error reading sibling resource")
        }
    }
}

/**
 * Bounded local HTML/XHTML importer & deterministic EPUB 3 packager (#202, #181, #185).
 *
 * - Supports single HTML files (via SAF) and granted-directory imports (`ACTION_OPEN_DOCUMENT_TREE`
 *   or filesystem root) via [HtmlResourceResolver] for relative illustrations and local CSS.
 * - Preserves headings, nested TOC, fragment targets, cross-chapter links, footnotes/backlinks,
 *   `<figure>`/`<figcaption>` captions, lists, tables, `lang`/`dir`, and a safe local CSS subset.
 * - Recovers gracefully from malformed markup, missing or unreadable sibling resources, and
 *   strips active/unsafe elements (`<script>`, `<iframe>`, `<object>`, `<form>`).
 * - External resources (`http://`, `https://`, `//`) are opt-in only (0 network requests by default).
 * - Preserves unmodified source HTML inside `META-INF/holos-source.html` and records both original
 *   (`sourceSha256`) and derived bundle (`bundleSha256`) identities in `META-INF/holos-source-meta.json`.
 */
object HtmlImporter {

    const val MAX_HTML_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_SINGLE_RESOURCE_BYTES: Int = 12 * 1024 * 1024
    const val MAX_TOTAL_RESOURCE_BYTES: Long = 64L * 1024L * 1024L
    const val MAX_CSS_BYTES: Int = 512 * 1024
    const val MAX_CSS_RULES: Int = 2_000
    const val MAX_EMBEDDED_RESOURCES: Int = 512
    const val MAX_CHAPTERS: Int = 2_000

    const val SOURCE_ENTRY_PATH = "META-INF/holos-source.html"
    const val SOURCE_META_ENTRY_PATH = "META-INF/holos-source-meta.json"

    private const val DETECTION_SAMPLE_BYTES = 65_536

    private val SUPPORTED_ENCODINGS = mapOf(
        "utf-8" to "UTF-8",
        "utf8" to "UTF-8",
        "utf-16" to "UTF-16",
        "utf-16le" to "UTF-16LE",
        "utf-16be" to "UTF-16BE",
        "windows-1251" to "windows-1251",
        "cp1251" to "windows-1251",
        "win-1251" to "windows-1251",
        "win1251" to "windows-1251",
        "windows-1252" to "windows-1252",
        "cp1252" to "windows-1252",
        "win-1252" to "windows-1252",
        "win1252" to "windows-1252",
        "koi8-u" to "KOI8-U",
        "koi8-r" to "KOI8-R",
        "iso-8859-1" to "ISO-8859-1",
        "latin1" to "ISO-8859-1",
        "us-ascii" to "US-ASCII",
        "ascii" to "US-ASCII",
    )

    private val LEGACY_CANDIDATES = listOf("windows-1251", "KOI8-U", "windows-1252")

    private val RE_META_CHARSET = Regex(
        """<meta\b[^>]*\bcharset\s*=\s*["']?\s*([A-Za-z0-9._-]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val RE_XML_ENCODING = Regex(
        """<\?xml\b[^>]*\bencoding\s*=\s*["']([A-Za-z0-9._-]+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val RE_CSS_COMMENT = Regex("""/\*[\s\S]*?\*/""")
    private val RE_CSS_IMPORT = Regex("""@import\s+(?:url\(\s*)?["']?([^"')\s;]+)["']?\s*\)?[^;]*;""", RegexOption.IGNORE_CASE)
    private val RE_CSS_URL = Regex("""url\(\s*["']?([^"')]+)["']?\s*\)""", RegexOption.IGNORE_CASE)
    private val RE_CSS_RULE = Regex("""([^{}@]+)\{([^{}]*)\}""")
    private val RE_UNSAFE_CSS_VALUE = Regex("""expression\s*\(|javascript\s*:|vbscript\s*:|behavior\s*:|-moz-binding""", RegexOption.IGNORE_CASE)
    private val RE_WS = Regex("""\s+""")
    private val RE_VALID_ID = Regex("""^[A-Za-z_][A-Za-z0-9_.:-]*$""")

    private val STRIP_ELEMENTS = listOf(
        "script", "noscript", "iframe", "object", "embed", "applet",
        "form", "input", "button", "select", "textarea", "template",
        "canvas", "audio", "video", "source", "track", "map", "area", "base",
    )

    private val SAFE_CSS_PROPERTIES = setOf(
        "font-weight", "font-style", "text-decoration", "text-align", "text-indent",
        "line-height", "margin", "margin-top", "margin-bottom", "margin-left", "margin-right",
        "padding", "padding-left", "padding-right", "padding-top", "padding-bottom",
        "font-size", "font-family", "direction", "white-space", "hyphens",
        "list-style-type", "border-left", "vertical-align",
    )

    private val COMMON_CYRILLIC_FREQ = setOf(
        'о', 'а', 'е', 'и', 'н', 'т', 'і', 'в', 'р', 'с', 'л', 'к', 'м', 'д', 'п', 'у', 'я',
    )
    private val UKRAINIAN_SPECIFIC = setOf('і', 'ї', 'є', 'ґ', 'І', 'Ї', 'Є', 'Ґ')

    data class HtmlImportOptions(
        val charsetOverride: String? = null,
        val allowExternalResources: Boolean = false,
        val externalResourceFetcher: ((url: String, maxBytes: Int) -> HtmlResourceResult)? = null,
    )

    data class ExtractedHtmlSource(
        val rawBytes: ByteArray,
        val sourceSha256: String,
    )

    data class DecodedHtml(
        val html: String,
        val charsetName: String,
        val hadBom: Boolean,
    )

    data class PackagedHtmlResult(
        val sourceSha256: String,
        val bundleSha256: String,
        val charsetName: String,
        val title: String,
        val author: String,
        val language: String,
        val chapterCount: Int,
        val headingCount: Int,
        val embeddedImages: List<String>,
        val embeddedStylesheets: List<String>,
        val missingResources: List<String>,
        val unreadableResources: List<String>,
        val skippedExternalResources: List<String>,
        val cssRulesApplied: Int,
        val allowExternalResources: Boolean,
    )

    private data class EmbeddedAsset(
        val id: String,
        val epubHref: String,
        val mediaType: String,
        val bytes: ByteArray,
        val sha256: String,
        val isRasterImage: Boolean,
    )

    private data class CssRule(
        val selector: String,
        val declarations: Map<String, String>,
    )

    private data class ParsedCssBundle(
        val sanitizedCss: String,
        val rules: List<CssRule>,
        val strippedDirectives: Int,
    )

    private data class TocNode(
        val title: String,
        val href: String,
        val level: Int,
        val children: MutableList<TocNode> = mutableListOf(),
    )

    private data class ChapterBucket(
        val id: String,
        val href: String,
        val title: String,
        val nodes: MutableList<Node> = mutableListOf(),
    )

    private data class HeadingRef(
        val level: Int,
        val title: String,
        val chapterHref: String,
        val anchorId: String,
    )

    fun readRawHtmlFile(file: File): ExtractedHtmlSource {
        if (!file.exists() || !file.isFile) {
            throw HtmlImportException("HTML file does not exist.")
        }
        val len = file.length()
        if (len > MAX_HTML_BYTES) {
            throw HtmlImportException("HTML file exceeds the ${MAX_HTML_BYTES / (1024 * 1024)} MB limit.")
        }
        if (len <= 0L) {
            throw HtmlImportException("HTML file is empty.")
        }
        val raw = file.readBytes()
        if (raw.isEmpty()) {
            throw HtmlImportException("HTML file is empty.")
        }
        rejectBinaryPayload(raw)
        return ExtractedHtmlSource(rawBytes = raw, sourceSha256 = sha256Hex(raw))
    }

    fun decodeHtml(rawBytes: ByteArray, charsetOverride: String? = null): DecodedHtml {
        if (rawBytes.isEmpty()) {
            throw HtmlImportException("HTML file is empty.")
        }
        rejectBinaryPayload(rawBytes)

        if (!charsetOverride.isNullOrBlank()) {
            val canonical = resolveSupportedCharsetName(charsetOverride)
                ?: throw HtmlImportException("Unsupported character encoding: $charsetOverride")
            val (offset, hadBom) = stripMatchingBom(rawBytes, canonical)
            val text = decodeStrict(rawBytes, offset, rawBytes.size - offset, Charset.forName(canonical))
                ?: throw HtmlImportException("HTML payload could not be decoded as $canonical.")
            return DecodedHtml(text, canonical, hadBom)
        }

        // 1. BOM detection
        if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xEF.toByte() && rawBytes[1] == 0xBB.toByte() && rawBytes[2] == 0xBF.toByte()
        ) {
            val text = decodeStrict(rawBytes, 3, rawBytes.size - 3, Charsets.UTF_8)
                ?: decodeLenient(rawBytes, 3, rawBytes.size - 3, Charsets.UTF_8)
            return DecodedHtml(text, "UTF-8", hadBom = true)
        }
        if (rawBytes.size >= 2 && rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte()) {
            val text = decodeLenient(rawBytes, 2, rawBytes.size - 2, Charsets.UTF_16LE)
            return DecodedHtml(text, "UTF-16LE", hadBom = true)
        }
        if (rawBytes.size >= 2 && rawBytes[0] == 0xFE.toByte() && rawBytes[1] == 0xFF.toByte()) {
            val text = decodeLenient(rawBytes, 2, rawBytes.size - 2, Charsets.UTF_16BE)
            return DecodedHtml(text, "UTF-16BE", hadBom = true)
        }

        // 2. Declared <meta charset> / <?xml encoding> sniff in first 4096 bytes
        val headAscii = String(rawBytes, 0, minOf(rawBytes.size, 4096), Charsets.ISO_8859_1)
        val declared = RE_META_CHARSET.find(headAscii)?.groupValues?.getOrNull(1)
            ?: RE_XML_ENCODING.find(headAscii)?.groupValues?.getOrNull(1)
        if (!declared.isNullOrBlank()) {
            val canonical = resolveSupportedCharsetName(declared)
            if (canonical != null) {
                val text = decodeStrict(rawBytes, 0, rawBytes.size, Charset.forName(canonical))
                    ?: decodeLenient(rawBytes, 0, rawBytes.size, Charset.forName(canonical))
                return DecodedHtml(text, canonical, hadBom = false)
            }
        }

        // 3. Strict UTF-8
        decodeStrict(rawBytes, 0, rawBytes.size, Charsets.UTF_8)?.let { utf8 ->
            return DecodedHtml(utf8, "UTF-8", hadBom = false)
        }

        // 4. Legacy single-byte heuristic (windows-1251 / KOI8-U / windows-1252)
        val sampleLen = minOf(rawBytes.size, DETECTION_SAMPLE_BYTES)
        var bestName = "windows-1251"
        var bestScore = Long.MIN_VALUE
        for (candidate in LEGACY_CANDIDATES) {
            val sample = decodeLenient(rawBytes, 0, sampleLen, Charset.forName(candidate))
            val score = scoreDecodedSample(sample)
            if (score > bestScore) {
                bestScore = score
                bestName = candidate
            }
        }
        val text = decodeLenient(rawBytes, 0, rawBytes.size, Charset.forName(bestName))
        return DecodedHtml(text, bestName, hadBom = false)
    }

    fun packageToEpub(
        source: ExtractedHtmlSource,
        displayName: String?,
        outputEpubFile: File,
        resourceResolver: HtmlResourceResolver = HtmlResourceResolver.NONE,
        options: HtmlImportOptions = HtmlImportOptions(),
    ): PackagedHtmlResult {
        val decoded = decodeHtml(source.rawBytes, options.charsetOverride)
        if (decoded.html.isBlank()) {
            throw HtmlImportException("HTML file contains no readable text.")
        }

        val doc = Jsoup.parse(decoded.html)
        doc.outputSettings()
            .syntax(Document.OutputSettings.Syntax.xml)
            .charset(Charsets.UTF_8)
            .prettyPrint(false)

        // Strip active / unsafe elements before CSS or body extraction
        for (tag in STRIP_ELEMENTS) {
            doc.select(tag).remove()
        }

        val fallbackTitle = stripHtmlExtension(displayName)?.takeIf { it.isNotBlank() } ?: "Local HTML"
        val title = extractTitle(doc, fallbackTitle)
        val author = extractMeta(doc, "author")
            .ifBlank { extractMeta(doc, "dc.creator") }
            .ifBlank { "Local HTML" }
        val description = extractMeta(doc, "description")
        val docLang = extractLanguage(doc)
        val docDir = doc.selectFirst("html")?.attr("dir")?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it == "ltr" || it == "rtl" || it == "auto" }

        val embeddedAssets = LinkedHashMap<String, EmbeddedAsset>()
        val embeddedImagePaths = mutableListOf<String>()
        val embeddedStylesheetPaths = mutableListOf<String>()
        val missingResources = linkedSetOf<String>()
        val unreadableResources = linkedSetOf<String>()
        val skippedExternalResources = linkedSetOf<String>()
        var totalResourceBytes = 0L

        // Collect and sanitize local CSS (<style> + relative <link rel="stylesheet">)
        val rawCssChunks = mutableListOf<String>()
        for (styleEl in doc.select("style")) {
            val cssText = styleEl.data()
            if (cssText.isNotBlank()) rawCssChunks.add(cssText)
            styleEl.remove()
        }
        for (linkEl in doc.select("link[rel]")) {
            val relTokens = linkEl.attr("rel").lowercase(Locale.ROOT).split(RE_WS)
            if ("stylesheet" !in relTokens) continue
            val href = linkEl.attr("href").trim()
            if (href.isEmpty()) continue
            when {
                isExternalUrl(href) -> {
                    if (options.allowExternalResources && options.externalResourceFetcher != null) {
                        when (val res = safeExternalFetch(options.externalResourceFetcher, href, MAX_CSS_BYTES)) {
                            is HtmlResourceResult.Found -> {
                                val css = decodeCssBytes(res.bytes)
                                if (css.isNotBlank()) {
                                    rawCssChunks.add(css)
                                    embeddedStylesheetPaths.add(res.canonicalPath)
                                }
                            }
                            is HtmlResourceResult.Missing -> missingResources.add(res.normalizedPath)
                            is HtmlResourceResult.Unreadable -> unreadableResources.add("${res.normalizedPath}: ${res.reason}")
                            is HtmlResourceResult.Rejected -> unreadableResources.add("${res.rawPath}: ${res.reason}")
                        }
                    } else {
                        skippedExternalResources.add(href)
                    }
                }
                isUnsafeScheme(href) -> {
                    unreadableResources.add("$href: Blocked unsafe URI scheme")
                }
                else -> {
                    when (val res = resourceResolver.resolveRelative(href, MAX_CSS_BYTES)) {
                        is HtmlResourceResult.Found -> {
                            val css = decodeCssBytes(res.bytes)
                            if (css.isNotBlank()) {
                                rawCssChunks.add(css)
                                embeddedStylesheetPaths.add(res.canonicalPath)
                            }
                        }
                        is HtmlResourceResult.Missing -> missingResources.add(res.normalizedPath)
                        is HtmlResourceResult.Unreadable -> unreadableResources.add("${res.normalizedPath}: ${res.reason}")
                        is HtmlResourceResult.Rejected -> unreadableResources.add("${res.rawPath}: ${res.reason}")
                    }
                }
            }
            linkEl.remove()
        }

        val cssBundle = parseAndSanitizeCss(
            rawCssChunks = rawCssChunks,
            skippedExternalResources = skippedExternalResources,
        )

        val body = doc.body()
        // Apply safe CSS subset (rules + inline style attributes) to DOM elements
        val cssRulesApplied = applySafeCssSubset(body, cssBundle.rules)

        // Resolve images (<img> and <svg><image>)
        var imageCounter = 0
        fun registerAsset(
            dedupeKey: String,
            bytes: ByteArray,
            mediaTypeHint: String?,
            pathHint: String,
        ): EmbeddedAsset? {
            embeddedAssets[dedupeKey]?.let { return it }
            if (embeddedAssets.size >= MAX_EMBEDDED_RESOURCES) {
                unreadableResources.add("$pathHint: Maximum embedded resource count ($MAX_EMBEDDED_RESOURCES) reached")
                return null
            }
            if (bytes.isEmpty() || bytes.size > MAX_SINGLE_RESOURCE_BYTES) {
                unreadableResources.add("$pathHint: Resource size out of bounds")
                return null
            }
            if (totalResourceBytes + bytes.size > MAX_TOTAL_RESOURCE_BYTES) {
                unreadableResources.add("$pathHint: Total embedded resource budget exceeded")
                return null
            }
            val detectedType = detectImageMediaType(bytes, mediaTypeHint ?: guessMediaTypeFromPath(pathHint))
                ?: run {
                    unreadableResources.add("$pathHint: Unsupported or corrupt image payload")
                    return null
                }
            val ext = extensionForMediaType(detectedType)
            imageCounter++
            val id = "img_%04d".format(Locale.ROOT, imageCounter)
            val epubHref = "images/$id.$ext"
            val asset = EmbeddedAsset(
                id = id,
                epubHref = epubHref,
                mediaType = detectedType,
                bytes = bytes,
                sha256 = sha256Hex(bytes),
                isRasterImage = detectedType != "image/svg+xml",
            )
            embeddedAssets[dedupeKey] = asset
            embeddedImagePaths.add(epubHref)
            totalResourceBytes += bytes.size
            return asset
        }

        val imgElements = body.select("img").toList()
        for (img in imgElements) {
            val rawSrc = img.attr("src").trim()
            val alt = img.attr("alt").trim()
            if (rawSrc.isEmpty()) {
                replaceImageWithFallback(img, alt)
                continue
            }
            val asset: EmbeddedAsset? = when {
                rawSrc.startsWith("data:", ignoreCase = true) -> {
                    val decodedData = decodeDataImageUri(rawSrc, MAX_SINGLE_RESOURCE_BYTES)
                    if (decodedData == null) {
                        unreadableResources.add("data-uri: Invalid or oversized data image URI")
                        null
                    } else {
                        val key = "data:${sha256Hex(decodedData.first)}"
                        registerAsset(key, decodedData.first, decodedData.second, "inline-image")
                    }
                }
                isExternalUrl(rawSrc) -> {
                    if (options.allowExternalResources && options.externalResourceFetcher != null) {
                        when (val res = safeExternalFetch(options.externalResourceFetcher, rawSrc, MAX_SINGLE_RESOURCE_BYTES)) {
                            is HtmlResourceResult.Found -> registerAsset("ext:${res.canonicalPath}", res.bytes, res.mediaType, res.canonicalPath)
                            is HtmlResourceResult.Missing -> {
                                missingResources.add(res.normalizedPath)
                                null
                            }
                            is HtmlResourceResult.Unreadable -> {
                                unreadableResources.add("${res.normalizedPath}: ${res.reason}")
                                null
                            }
                            is HtmlResourceResult.Rejected -> {
                                unreadableResources.add("${res.rawPath}: ${res.reason}")
                                null
                            }
                        }
                    } else {
                        skippedExternalResources.add(rawSrc)
                        null
                    }
                }
                isUnsafeScheme(rawSrc) -> {
                    unreadableResources.add("$rawSrc: Blocked unsafe URI scheme")
                    null
                }
                else -> {
                    when (val res = resourceResolver.resolveRelative(rawSrc, MAX_SINGLE_RESOURCE_BYTES)) {
                        is HtmlResourceResult.Found -> registerAsset("rel:${res.canonicalPath}", res.bytes, res.mediaType, res.canonicalPath)
                        is HtmlResourceResult.Missing -> {
                            missingResources.add(res.normalizedPath)
                            null
                        }
                        is HtmlResourceResult.Unreadable -> {
                            unreadableResources.add("${res.normalizedPath}: ${res.reason}")
                            null
                        }
                        is HtmlResourceResult.Rejected -> {
                            unreadableResources.add("${res.rawPath}: ${res.reason}")
                            null
                        }
                    }
                }
            }
            if (asset != null) {
                img.attr("src", asset.epubHref)
                img.removeAttr("srcset")
                img.removeAttr("loading")
                img.removeAttr("onerror")
                img.removeAttr("onload")
            } else {
                replaceImageWithFallback(img, alt)
            }
        }

        // Normalize legacy <a name="..."> anchors to id attributes
        val usedIds = linkedSetOf<String>()
        for (el in body.select("[id]")) {
            val rawId = el.attr("id").trim()
            if (rawId.isNotEmpty()) {
                val safe = sanitizeAnchorId(rawId, usedIds)
                if (safe != rawId) el.attr("id", safe)
                usedIds.add(safe)
            }
        }
        for (a in body.select("a[name]")) {
            val name = a.attr("name").trim()
            if (name.isNotEmpty() && a.attr("id").isBlank()) {
                val safe = sanitizeAnchorId(name, usedIds)
                a.attr("id", safe)
                usedIds.add(safe)
            }
        }

        // Normalize footnotes, noterefs, and backlinks (#181)
        normalizeFootnotesAndBacklinks(body, usedIds)

        // Strip inline event handlers (on*) and javascript: hrefs
        sanitizeInteractiveAttributes(body)

        // Ensure every heading has a deterministic anchor id
        var headingCounter = 0
        for (h in body.select("h1, h2, h3, h4, h5, h6")) {
            if (h.text().isBlank()) continue
            if (h.attr("id").isBlank()) {
                headingCounter++
                val hid = sanitizeAnchorId("h-$headingCounter", usedIds)
                h.attr("id", hid)
                usedIds.add(hid)
            }
        }

        // Split into coherent chapters (if multiple top-level sections exist)
        val chapters = splitIntoCoherentChapters(body, title)
        if (chapters.isEmpty()) {
            throw HtmlImportException("HTML file contains no readable content.")
        }

        // Build global anchor -> chapterHref map so cross-chapter #fragment links stay coherent
        val anchorToChapterHref = HashMap<String, String>()
        val headingRefs = mutableListOf<HeadingRef>()
        for (chapter in chapters) {
            for (node in chapter.nodes) {
                if (node is Element) {
                    collectAnchorsAndHeadings(node, chapter.href, anchorToChapterHref, headingRefs)
                }
            }
        }

        // Rewrite internal #fragment links across chapters
        for (chapter in chapters) {
            for (node in chapter.nodes) {
                if (node is Element) {
                    rewriteInternalLinks(node, chapter.href, anchorToChapterHref)
                }
            }
        }

        // Build nested TOC from headings (fallback to chapter titles if no headings)
        val tocRoots = buildNestedToc(headingRefs, chapters)

        // Compute bundleSha256 (original HTML + sorted embedded assets + sanitized CSS)
        val bundleSha256 = computeBundleSha256(
            sourceSha256 = source.sourceSha256,
            assets = embeddedAssets.values.toList(),
            sanitizedCss = cssBundle.sanitizedCss,
        )

        val hasCss = cssBundle.sanitizedCss.isNotBlank()
        val language = docLang.ifBlank { inferLanguage(body.text()) }

        // Write deterministic EPUB 3 ZIP
        val coverAsset = embeddedAssets.values.firstOrNull { it.isRasterImage }
        val metaJson = buildSourceMetaJson(
            sourceSha256 = source.sourceSha256,
            bundleSha256 = bundleSha256,
            charsetName = decoded.charsetName,
            title = title,
            author = author,
            language = language,
            chapterCount = chapters.size,
            headingCount = headingRefs.size,
            embeddedImages = embeddedImagePaths,
            embeddedStylesheets = embeddedStylesheetPaths,
            missingResources = missingResources.toList(),
            unreadableResources = unreadableResources.toList(),
            skippedExternalResources = skippedExternalResources.toList(),
            cssRulesApplied = cssRulesApplied,
            cssStrippedDirectives = cssBundle.strippedDirectives,
            allowExternalResources = options.allowExternalResources,
        )

        writeDeterministicEpub(
            outputEpubFile = outputEpubFile,
            sourceBytes = source.rawBytes,
            metaJson = metaJson,
            title = title,
            author = author,
            description = description,
            language = language,
            docDir = docDir,
            bundleSha256 = bundleSha256,
            chapters = chapters,
            tocRoots = tocRoots,
            assets = embeddedAssets.values.toList(),
            coverAsset = coverAsset,
            sanitizedCss = if (hasCss) cssBundle.sanitizedCss else null,
        )

        return PackagedHtmlResult(
            sourceSha256 = source.sourceSha256,
            bundleSha256 = bundleSha256,
            charsetName = decoded.charsetName,
            title = title,
            author = author,
            language = language,
            chapterCount = chapters.size,
            headingCount = headingRefs.size,
            embeddedImages = embeddedImagePaths,
            embeddedStylesheets = embeddedStylesheetPaths,
            missingResources = missingResources.toList(),
            unreadableResources = unreadableResources.toList(),
            skippedExternalResources = skippedExternalResources.toList(),
            cssRulesApplied = cssRulesApplied,
            allowExternalResources = options.allowExternalResources,
        )
    }

    internal fun normalizeRelativeResourcePath(rawPath: String): String? {
        val stripped = rawPath.trim()
            .substringBefore('#')
            .substringBefore('?')
            .trim()
        if (stripped.isEmpty()) return null
        if (isExternalUrl(stripped) || isUnsafeScheme(stripped)) return null
        val decoded = try {
            URLDecoder.decode(stripped, "UTF-8")
        } catch (_: Exception) {
            stripped
        }.replace('\\', '/')
        if (decoded.startsWith("/") || decoded.contains('\u0000')) return null
        if (decoded.length >= 2 && decoded[1] == ':') return null // Windows drive letter
        val parts = ArrayDeque<String>()
        for (seg in decoded.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> continue
                seg == ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeLast()
                }
                else -> parts.addLast(seg)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("/")
    }

    internal fun isExternalUrl(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.ROOT)
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("//")
    }

    private fun isUnsafeScheme(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.ROOT)
        return lower.startsWith("javascript:") ||
            lower.startsWith("vbscript:") ||
            lower.startsWith("file:") ||
            lower.startsWith("content:") ||
            lower.startsWith("ftp:") ||
            lower.startsWith("data:")
    }

    internal fun guessMediaTypeFromPath(path: String): String? {
        val lower = path.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".css") -> "text/css"
            else -> null
        }
    }

    private fun detectImageMediaType(bytes: ByteArray, hint: String?): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) return "image/jpeg"
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
        ) return "image/gif"
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return "image/webp"
        val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8).trimStart()
        if (head.startsWith("<svg", ignoreCase = true) ||
            (head.startsWith("<?xml", ignoreCase = true) && head.contains("<svg", ignoreCase = true))
        ) return "image/svg+xml"
        return null
    }

    private fun extensionForMediaType(mediaType: String): String = when (mediaType) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/svg+xml" -> "svg"
        else -> "bin"
    }

    private fun decodeDataImageUri(uri: String, maxBytes: Int): Pair<ByteArray, String>? {
        val comma = uri.indexOf(',')
        if (comma < 5) return null
        val header = uri.substring(5, comma).lowercase(Locale.ROOT)
        if (!header.contains(";base64")) return null
        val mime = header.substringBefore(';').trim()
        if (!mime.startsWith("image/")) return null
        val payload = uri.substring(comma + 1).replace(RE_WS, "")
        if (payload.isEmpty() || (payload.length * 3L / 4L) > maxBytes.toLong()) return null
        return try {
            val bytes = Base64.getDecoder().decode(payload)
            if (bytes.isEmpty() || bytes.size > maxBytes) null else (bytes to mime)
        } catch (_: Exception) {
            null
        }
    }

    private fun safeExternalFetch(
        fetcher: (String, Int) -> HtmlResourceResult,
        url: String,
        maxBytes: Int,
    ): HtmlResourceResult = try {
        fetcher(url, maxBytes)
    } catch (e: Exception) {
        HtmlResourceResult.Unreadable(url, e.message ?: "External resource fetch failed")
    }

    private fun replaceImageWithFallback(img: Element, alt: String) {
        val inFigure = img.parent()?.normalName() == "figure"
        val hasFigcaption = inFigure && img.parent()?.selectFirst("figcaption")?.text()?.isNotBlank() == true
        if (alt.isNotBlank() && !hasFigcaption) {
            val caption = Element(if (inFigure) "figcaption" else "p")
            caption.addClass("holos-missing-image-caption")
            caption.text(alt)
            img.replaceWith(caption)
        } else {
            img.remove()
        }
    }

    private fun decodeCssBytes(bytes: ByteArray): String {
        val bounded = if (bytes.size > MAX_CSS_BYTES) bytes.copyOf(MAX_CSS_BYTES) else bytes
        return decodeStrict(bounded, 0, bounded.size, Charsets.UTF_8)
            ?: decodeLenient(bounded, 0, bounded.size, Charsets.UTF_8)
    }

    private fun parseAndSanitizeCss(
        rawCssChunks: List<String>,
        skippedExternalResources: MutableSet<String>,
    ): ParsedCssBundle {
        if (rawCssChunks.isEmpty()) return ParsedCssBundle("", emptyList(), 0)
        val combined = rawCssChunks.joinToString("\n").take(MAX_CSS_BYTES)
        val noComments = RE_CSS_COMMENT.replace(combined, " ")

        var strippedDirectives = 0
        val withoutImports = RE_CSS_IMPORT.replace(noComments) { match ->
            val target = match.groupValues[1].trim()
            if (isExternalUrl(target)) {
                skippedExternalResources.add(target)
            }
            strippedDirectives++
            ""
        }

        val rules = mutableListOf<CssRule>()
        val sanitizedOut = StringBuilder()

        for (match in RE_CSS_RULE.findAll(withoutImports)) {
            if (rules.size >= MAX_CSS_RULES) break
            val rawSelectorGroup = match.groupValues[1].trim()
            val rawBody = match.groupValues[2].trim()
            if (rawSelectorGroup.isEmpty() || rawBody.isEmpty()) continue
            if (rawSelectorGroup.startsWith("@")) {
                strippedDirectives++
                continue
            }
            val safeDecls = parseSafeDeclarations(rawBody, skippedExternalResources) { strippedDirectives++ }
            if (safeDecls.isEmpty()) continue

            val selectors = rawSelectorGroup.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val validSelectors = selectors.filter { isSafeSimpleSelector(it) }
            if (validSelectors.isEmpty()) {
                strippedDirectives++
                continue
            }
            for (sel in validSelectors) {
                rules.add(CssRule(sel, safeDecls))
            }
            val cssProps = safeDecls.entries.filter { it.key in SAFE_CSS_PROPERTIES }
            if (cssProps.isNotEmpty()) {
                sanitizedOut.append(validSelectors.joinToString(", "))
                    .append(" { ")
                    .append(cssProps.joinToString("; ") { "${it.key}: ${it.value}" })
                    .append("; }\n")
            }
        }

        return ParsedCssBundle(
            sanitizedCss = sanitizedOut.toString().trim(),
            rules = rules,
            strippedDirectives = strippedDirectives,
        )
    }

    private fun parseSafeDeclarations(
        rawBody: String,
        skippedExternalResources: MutableSet<String>?,
        onStrip: () -> Unit,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in rawBody.split(';')) {
            val colon = part.indexOf(':')
            if (colon <= 0) continue
            val prop = part.substring(0, colon).trim().lowercase(Locale.ROOT)
            val rawVal = part.substring(colon + 1).trim()
                .replace(Regex("""\s*!important\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (prop.isEmpty() || rawVal.isEmpty()) continue
            if (RE_UNSAFE_CSS_VALUE.containsMatchIn(rawVal)) {
                onStrip()
                continue
            }
            val urlMatch = RE_CSS_URL.find(rawVal)
            if (urlMatch != null) {
                val urlTarget = urlMatch.groupValues[1].trim()
                if (isExternalUrl(urlTarget)) {
                    skippedExternalResources?.add(urlTarget)
                }
                onStrip()
                continue
            }
            if (prop in SAFE_CSS_PROPERTIES || prop == "display" || prop == "visibility") {
                out[prop] = rawVal.take(120)
            } else {
                onStrip()
            }
        }
        return out
    }

    private fun isSafeSimpleSelector(selector: String): Boolean {
        if (selector.length > 100) return false
        if (selector.contains('<') || selector.contains('>') || selector.contains(';')) return false
        return Regex("""^[A-Za-z0-9_.\-#\s:]+$""").matches(selector)
    }

    private fun applySafeCssSubset(body: Element, rules: List<CssRule>): Int {
        var applied = 0
        // 1. Apply stylesheet rules
        for (rule in rules) {
            val matched = try {
                body.select(rule.selector).toList()
            } catch (_: Exception) {
                continue
            }
            for (el in matched) {
                if (!el.hasParent()) continue
                if (applyDeclarationsToElement(el, rule.declarations)) {
                    applied++
                }
            }
        }
        // 2. Apply inline style="..." attributes
        for (el in body.select("[style]").toList()) {
            if (!el.hasParent()) continue
            val rawStyle = el.attr("style")
            val decls = parseSafeDeclarations(rawStyle, skippedExternalResources = null, onStrip = {})
            if (decls.isNotEmpty() && applyDeclarationsToElement(el, decls)) {
                applied++
            }
            el.removeAttr("style")
        }
        return applied
    }

    private fun applyDeclarationsToElement(el: Element, decls: Map<String, String>): Boolean {
        val display = decls["display"]?.lowercase(Locale.ROOT)
        val visibility = decls["visibility"]?.lowercase(Locale.ROOT)
        if (display == "none" || visibility == "hidden") {
            el.remove()
            return true
        }
        var changed = false
        decls["direction"]?.lowercase(Locale.ROOT)?.let { dir ->
            if ((dir == "rtl" || dir == "ltr") && el.attr("dir").isBlank()) {
                el.attr("dir", dir)
                changed = true
            }
        }
        val tag = el.normalName()
        if (tag in setOf("img", "hr", "br", "table", "tr", "figure")) return changed

        val wrappers = mutableListOf<String>()
        val weight = decls["font-weight"]?.lowercase(Locale.ROOT).orEmpty()
        if (weight == "bold" || weight == "bolder" || (weight.toIntOrNull()?.let { it >= 600 } == true)) {
            if (tag != "strong" && tag != "b" && !tag.startsWith("h")) wrappers.add("strong")
        }
        val fontStyle = decls["font-style"]?.lowercase(Locale.ROOT).orEmpty()
        if (fontStyle == "italic" || fontStyle == "oblique") {
            if (tag != "em" && tag != "i") wrappers.add("em")
        }
        val deco = decls["text-decoration"]?.lowercase(Locale.ROOT).orEmpty()
        if ("underline" in deco && tag != "u" && tag != "a") wrappers.add("u")
        if ("line-through" in deco && tag != "s" && tag != "del") wrappers.add("s")
        val family = decls["font-family"]?.lowercase(Locale.ROOT).orEmpty()
        if ("monospace" in family && tag != "code" && tag != "pre") wrappers.add("code")
        val valign = decls["vertical-align"]?.lowercase(Locale.ROOT).orEmpty()
        if (valign == "super" && tag != "sup") wrappers.add("sup")
        if (valign == "sub" && tag != "sub") wrappers.add("sub")

        if (wrappers.isNotEmpty() && el.childNodeSize() > 0) {
            val isInlineElement = tag in setOf("span", "a", "em", "i", "b", "strong", "u", "s", "code", "sup", "sub", "small", "mark", "cite", "q")
            if (isInlineElement || el.select("p, div, h1, h2, h3, h4, h5, h6, ul, ol, table, blockquote, figure, aside").isEmpty()) {
                var currentNodes = el.childNodes().toList()
                for (wTag in wrappers) {
                    val wrapper = Element(wTag)
                    for (child in currentNodes) {
                        wrapper.appendChild(child)
                    }
                    currentNodes = listOf(wrapper)
                }
                el.empty()
                for (n in currentNodes) el.appendChild(n)
                changed = true
            }
        }
        return changed
    }

    private fun normalizeFootnotesAndBacklinks(body: Element, usedIds: MutableSet<String>) {
        // Identify explicit footnote containers
        val footnoteTargets = LinkedHashMap<String, Element>()
        for (el in body.select("aside, [epub|type], [role], [class], section.footnotes li, div.footnotes li, ol.footnotes li")) {
            val id = el.attr("id").trim()
            if (id.isEmpty()) continue
            val epubType = el.attr("epub:type").lowercase(Locale.ROOT)
            val role = el.attr("role").lowercase(Locale.ROOT)
            val cls = el.attr("class").lowercase(Locale.ROOT)
            val inFootnotesContainer = el.parents().any { p ->
                val pCls = p.attr("class").lowercase(Locale.ROOT)
                val pRole = p.attr("role").lowercase(Locale.ROOT)
                "footnote" in pCls || "endnote" in pCls || pRole == "doc-endnotes"
            }
            val isFootnote = el.normalName() == "aside" ||
                "footnote" in epubType || "endnote" in epubType ||
                role == "doc-footnote" || role == "doc-endnote" ||
                "footnote" in cls || "endnote" in cls ||
                (el.normalName() == "li" && inFootnotesContainer)
            if (isFootnote) {
                footnoteTargets[id] = el
            }
        }

        // Identify noteref links and link them to footnote targets
        val refToBacklinkTarget = LinkedHashMap<String, String>()
        var refCounter = 0
        for (a in body.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!href.startsWith("#")) continue
            val targetId = href.substring(1).trim()
            if (targetId.isEmpty()) continue
            val epubType = a.attr("epub:type").lowercase(Locale.ROOT)
            val role = a.attr("role").lowercase(Locale.ROOT)
            val cls = a.attr("class").lowercase(Locale.ROOT)
            val inSup = a.parent()?.normalName() == "sup"
            val explicitNoteRef = "noteref" in epubType || role == "doc-noteref" ||
                "noteref" in cls || "footnote-ref" in cls || "fn-ref" in cls
            val targetEl = footnoteTargets[targetId]
                ?: if (explicitNoteRef) body.getElementById(targetId) else null

            if (explicitNoteRef || (inSup && targetEl != null)) {
                a.attr("epub:type", "noteref")
                a.attr("role", "doc-noteref")
                if (targetEl != null) {
                    footnoteTargets[targetId] = targetEl
                    val refId = a.attr("id").trim().ifBlank {
                        refCounter++
                        val generated = sanitizeAnchorId("fnref-$refCounter", usedIds)
                        a.attr("id", generated)
                        usedIds.add(generated)
                        generated
                    }
                    refToBacklinkTarget.putIfAbsent(targetId, refId)
                }
            }
        }

        // Convert footnote elements to <aside epub:type="footnote"> and ensure backlink exists
        for ((fnId, el) in footnoteTargets) {
            if (el.normalName() != "aside") {
                val aside = Element("aside")
                aside.attr("id", fnId)
                aside.attr("epub:type", "footnote")
                aside.attr("role", "doc-footnote")
                el.attr("lang").takeIf { it.isNotBlank() }?.let { aside.attr("lang", it) }
                el.attr("dir").takeIf { it.isNotBlank() }?.let { aside.attr("dir", it) }
                for (child in el.childNodes().toList()) {
                    aside.appendChild(child)
                }
                el.replaceWith(aside)
                ensureFootnoteBacklink(aside, refToBacklinkTarget[fnId])
            } else {
                el.attr("epub:type", "footnote")
                if (el.attr("role").isBlank()) el.attr("role", "doc-footnote")
                ensureFootnoteBacklink(el, refToBacklinkTarget[fnId])
            }
        }
    }

    private fun ensureFootnoteBacklink(aside: Element, refId: String?) {
        var hasBacklink = false
        for (a in aside.select("a[href]")) {
            val href = a.attr("href").trim()
            val epubType = a.attr("epub:type").lowercase(Locale.ROOT)
            val role = a.attr("role").lowercase(Locale.ROOT)
            val cls = a.attr("class").lowercase(Locale.ROOT)
            if ("backlink" in epubType || role == "doc-backlink" || "back" in cls || href.startsWith("#")) {
                a.attr("epub:type", "backlink")
                a.attr("role", "doc-backlink")
                hasBacklink = true
            }
        }
        if (!hasBacklink && !refId.isNullOrBlank()) {
            val back = Element("a")
            back.attr("href", "#$refId")
            back.attr("epub:type", "backlink")
            back.attr("role", "doc-backlink")
            back.text("↩")
            aside.appendText(" ")
            aside.appendChild(back)
        }
    }

    private fun sanitizeInteractiveAttributes(body: Element) {
        for (el in body.allElements) {
            val toRemove = mutableListOf<String>()
            for (attr in el.attributes()) {
                val key = attr.key.lowercase(Locale.ROOT)
                if (key.startsWith("on") || key == "srcdoc") {
                    toRemove.add(attr.key)
                }
            }
            for (key in toRemove) el.removeAttr(key)
            if (el.normalName() == "a") {
                val href = el.attr("href").trim()
                val lower = href.lowercase(Locale.ROOT)
                if (lower.startsWith("javascript:") || lower.startsWith("vbscript:") || lower.startsWith("data:")) {
                    el.removeAttr("href")
                }
            }
        }
    }

    private fun splitIntoCoherentChapters(body: Element, fallbackTitle: String): List<ChapterBucket> {
        // Unwrap single wrapper container (<main>, <article>, <div>) if it holds the entire document
        var contentRoot: Element = body
        while (true) {
            val significantChildren = contentRoot.childNodes().filter { node ->
                when (node) {
                    is TextNode -> node.text().isNotBlank()
                    is Element -> true
                    else -> false
                }
            }
            if (significantChildren.size == 1 && significantChildren[0] is Element) {
                val only = significantChildren[0] as Element
                if (only.normalName() in setOf("main", "article", "div")) {
                    contentRoot = only
                    continue
                }
            }
            break
        }

        val children = contentRoot.childNodes().filter { node ->
            when (node) {
                is TextNode -> node.text().isNotBlank()
                is Element -> true
                else -> false
            }
        }
        if (children.isEmpty()) return emptyList()

        // Decide split tag: split on top-level <section> with heading, or repeated direct <h1>, or repeated direct <h2>
        val directH1Count = children.count { it is Element && it.normalName() == "h1" }
        val directH2Count = children.count { it is Element && it.normalName() == "h2" }
        val directSectionCount = children.count { it is Element && it.normalName() == "section" && it.selectFirst("h1, h2, h3") != null }

        val splitMode = when {
            directSectionCount >= 2 -> "section"
            directH1Count >= 2 -> "h1"
            directH2Count >= 2 -> "h2"
            else -> "single"
        }

        val buckets = mutableListOf<ChapterBucket>()
        fun newBucket(title: String): ChapterBucket {
            val idx = buckets.size + 1
            val b = ChapterBucket(
                id = "ch_%04d".format(Locale.ROOT, idx),
                href = "ch_%04d.xhtml".format(Locale.ROOT, idx),
                title = title.ifBlank { fallbackTitle },
            )
            buckets.add(b)
            return b
        }

        if (splitMode == "single") {
            val b = newBucket(fallbackTitle)
            b.nodes.addAll(children)
            return buckets
        }

        var current: ChapterBucket? = null
        for (node in children) {
            val isSplitPoint = when (splitMode) {
                "section" -> node is Element && node.normalName() == "section" && node.selectFirst("h1, h2, h3") != null
                "h1" -> node is Element && node.normalName() == "h1"
                "h2" -> node is Element && node.normalName() == "h2"
                else -> false
            }
            if (isSplitPoint && buckets.size < MAX_CHAPTERS) {
                val splitTitle = when {
                    node is Element && splitMode == "section" ->
                        node.selectFirst("h1, h2, h3")?.text()?.trim().orEmpty()
                    node is Element -> node.text().trim()
                    else -> ""
                }
                current = newBucket(splitTitle.ifBlank { fallbackTitle })
                current.nodes.add(node)
            } else {
                if (current == null) {
                    current = newBucket(fallbackTitle)
                }
                current.nodes.add(node)
            }
        }
        return buckets.filter { it.nodes.isNotEmpty() }
    }

    private fun collectAnchorsAndHeadings(
        root: Element,
        chapterHref: String,
        anchorToChapterHref: MutableMap<String, String>,
        headingRefs: MutableList<HeadingRef>,
    ) {
        for (el in root.allElements) {
            val id = el.attr("id").trim()
            if (id.isNotEmpty()) {
                anchorToChapterHref.putIfAbsent(id, chapterHref)
            }
            val tag = el.normalName()
            if (tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6') {
                val text = el.text().trim()
                if (text.isNotEmpty() && id.isNotEmpty()) {
                    headingRefs.add(
                        HeadingRef(
                            level = tag[1] - '0',
                            title = text.take(180),
                            chapterHref = chapterHref,
                            anchorId = id,
                        ),
                    )
                }
            }
        }
    }

    private fun rewriteInternalLinks(
        root: Element,
        currentChapterHref: String,
        anchorToChapterHref: Map<String, String>,
    ) {
        for (a in root.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!href.startsWith("#")) continue
            val frag = href.substring(1).trim()
            if (frag.isEmpty()) continue
            val targetChapter = anchorToChapterHref[frag] ?: continue
            val rewritten = if (targetChapter == currentChapterHref) {
                "#$frag"
            } else {
                "$targetChapter#$frag"
            }
            a.attr("href", rewritten)
        }
    }

    private fun buildNestedToc(
        headings: List<HeadingRef>,
        chapters: List<ChapterBucket>,
    ): List<TocNode> {
        if (headings.isEmpty()) {
            return chapters.map { TocNode(it.title, it.href, level = 1) }
        }
        val roots = mutableListOf<TocNode>()
        val stack = ArrayDeque<TocNode>()
        for (h in headings) {
            val node = TocNode(
                title = h.title,
                href = "${h.chapterHref}#${h.anchorId}",
                level = h.level,
            )
            while (stack.isNotEmpty() && stack.last().level >= h.level) {
                stack.removeLast()
            }
            if (stack.isEmpty()) {
                roots.add(node)
            } else {
                stack.last().children.add(node)
            }
            stack.addLast(node)
        }
        return roots
    }

    private fun renderTocList(nodes: List<TocNode>, indent: String = "      "): String {
        if (nodes.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append(indent).append("<ol>\n")
        for (n in nodes) {
            sb.append(indent).append("  <li><a href=\"").append(xmlAttr(n.href)).append("\">")
                .append(xmlText(n.title)).append("</a>")
            if (n.children.isNotEmpty()) {
                sb.append('\n').append(renderTocList(n.children, "$indent    "))
                sb.append(indent).append("  </li>\n")
            } else {
                sb.append("</li>\n")
            }
        }
        sb.append(indent).append("</ol>\n")
        return sb.toString()
    }

    private fun writeDeterministicEpub(
        outputEpubFile: File,
        sourceBytes: ByteArray,
        metaJson: String,
        title: String,
        author: String,
        description: String,
        language: String,
        docDir: String?,
        bundleSha256: String,
        chapters: List<ChapterBucket>,
        tocRoots: List<TocNode>,
        assets: List<EmbeddedAsset>,
        coverAsset: EmbeddedAsset?,
        sanitizedCss: String?,
    ) {
        val navXhtml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\" xml:lang=\"")
            append(xmlAttr(language)).append("\" lang=\"").append(xmlAttr(language)).append("\">\n")
            append("<head><meta charset=\"UTF-8\"/><title>").append(xmlText(title)).append("</title></head>\n")
            append("<body>\n")
            append("  <nav epub:type=\"toc\" id=\"toc\">\n")
            append("    <h1>").append(xmlText(title)).append("</h1>\n")
            append(renderTocList(tocRoots))
            append("  </nav>\n")
            append("  <nav epub:type=\"landmarks\" hidden=\"hidden\">\n")
            append("    <ol>\n")
            append("      <li><a epub:type=\"bodymatter\" href=\"").append(xmlAttr(chapters.first().href))
                .append("\">").append(xmlText(title)).append("</a></li>\n")
            append("    </ol>\n")
            append("  </nav>\n")
            append("</body>\n</html>\n")
        }

        val contentOpf = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"pub-id\">\n")
            append("  <metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n")
            append("    <dc:identifier id=\"pub-id\">urn:sha256:").append(bundleSha256).append("</dc:identifier>\n")
            append("    <dc:title>").append(xmlText(title)).append("</dc:title>\n")
            append("    <dc:creator>").append(xmlText(author)).append("</dc:creator>\n")
            append("    <dc:language>").append(xmlText(language)).append("</dc:language>\n")
            if (description.isNotBlank()) {
                append("    <dc:description>").append(xmlText(description.take(1000))).append("</dc:description>\n")
            }
            append("    <meta property=\"dcterms:modified\">2026-01-01T00:00:00Z</meta>\n")
            append("  </metadata>\n")
            append("  <manifest>\n")
            append("    <item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
            if (sanitizedCss != null) {
                append("    <item id=\"local_css\" href=\"styles/local.css\" media-type=\"text/css\"/>\n")
            }
            for (ch in chapters) {
                append("    <item id=\"").append(xmlAttr(ch.id)).append("\" href=\"")
                    .append(xmlAttr(ch.href)).append("\" media-type=\"application/xhtml+xml\"/>\n")
            }
            for (asset in assets) {
                val props = if (asset === coverAsset) " properties=\"cover-image\"" else ""
                append("    <item id=\"").append(xmlAttr(asset.id)).append("\" href=\"")
                    .append(xmlAttr(asset.epubHref)).append("\" media-type=\"")
                    .append(xmlAttr(asset.mediaType)).append("\"").append(props).append("/>\n")
            }
            append("  </manifest>\n")
            append("  <spine>\n")
            for (ch in chapters) {
                append("    <itemref idref=\"").append(xmlAttr(ch.id)).append("\"/>\n")
            }
            append("  </spine>\n")
            append("</package>\n")
        }

        val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""

        outputEpubFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(outputEpubFile)).use { zos ->
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
                time = 0L
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()

            putUtf8Entry(zos, "META-INF/container.xml", containerXml)
            putBytesEntry(zos, SOURCE_ENTRY_PATH, sourceBytes)
            putUtf8Entry(zos, SOURCE_META_ENTRY_PATH, metaJson)
            putUtf8Entry(zos, "OEBPS/content.opf", contentOpf)
            putUtf8Entry(zos, "OEBPS/nav.xhtml", navXhtml)
            if (sanitizedCss != null) {
                putUtf8Entry(zos, "OEBPS/styles/local.css", sanitizedCss)
            }
            for (asset in assets) {
                putBytesEntry(zos, "OEBPS/${asset.epubHref}", asset.bytes)
            }
            for (ch in chapters) {
                val bodyHtml = ch.nodes.joinToString("\n") { node ->
                    when (node) {
                        is TextNode -> "<p>${xmlText(node.text().trim())}</p>"
                        else -> node.outerHtml()
                    }
                }
                val dirAttr = docDir?.let { " dir=\"${xmlAttr(it)}\"" }.orEmpty()
                val cssLink = if (sanitizedCss != null) {
                    "<link rel=\"stylesheet\" type=\"text/css\" href=\"styles/local.css\"/>"
                } else {
                    ""
                }
                val xhtml = buildString {
                    append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                    append("<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\" xml:lang=\"")
                    append(xmlAttr(language)).append("\" lang=\"").append(xmlAttr(language)).append("\"").append(dirAttr).append(">\n")
                    append("<head><meta charset=\"UTF-8\"/><title>").append(xmlText(ch.title)).append("</title>")
                    append(cssLink).append("</head>\n<body>\n")
                    append(bodyHtml)
                    append("\n</body>\n</html>\n")
                }
                putUtf8Entry(zos, "OEBPS/${ch.href}", xhtml)
            }
        }
    }

    private fun extractTitle(doc: Document, fallback: String): String {
        val rawTitle = doc.title().trim()
        if (rawTitle.isNotBlank()) return rawTitle.take(300)
        val h1El = doc.body().selectFirst("h1")
        val h1 = h1El?.ownText()?.trim()?.ifBlank { h1El.text().trim() }.orEmpty()
        if (h1.isNotBlank()) return h1.take(300)
        val og = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        if (og.isNotBlank()) return og.take(300)
        return fallback.take(300)
    }

    private fun extractMeta(doc: Document, name: String): String =
        doc.select("meta[name]")
            .firstOrNull { it.attr("name").equals(name, ignoreCase = true) }
            ?.attr("content")?.trim().orEmpty()

    private fun extractLanguage(doc: Document): String {
        val raw = doc.selectFirst("html")?.attr("lang")?.trim()
            ?.ifBlank { doc.selectFirst("html")?.attr("xml:lang")?.trim().orEmpty() }
            .orEmpty()
        val norm = raw.substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)
        return if (norm.length in 2..3 && norm.all { it in 'a'..'z' }) norm else ""
    }

    private fun inferLanguage(text: String): String {
        var uk = 0
        var cyr = 0
        var lat = 0
        val limit = minOf(text.length, 4096)
        for (i in 0 until limit) {
            val ch = text[i]
            when {
                ch in UKRAINIAN_SPECIFIC -> { uk++; cyr++ }
                ch in '\u0400'..'\u04FF' -> cyr++
                ch in 'A'..'Z' || ch in 'a'..'z' -> lat++
            }
        }
        return when {
            uk > 0 -> "uk"
            cyr > lat && cyr > 10 -> "uk"
            lat > 0 -> "en"
            else -> "uk"
        }
    }

    private fun sanitizeAnchorId(raw: String, used: Set<String>): String {
        val cleaned = if (RE_VALID_ID.matches(raw)) {
            raw
        } else {
            val mapped = raw.replace(Regex("""[^A-Za-z0-9_.:-]"""), "_")
            if (mapped.isEmpty() || !mapped[0].isLetter() && mapped[0] != '_') "a_$mapped" else mapped
        }
        if (cleaned !in used) return cleaned
        var suffix = 2
        while ("${cleaned}_$suffix" in used) suffix++
        return "${cleaned}_$suffix"
    }

    private fun stripHtmlExtension(displayName: String?): String? {
        if (displayName.isNullOrBlank()) return null
        val lower = displayName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".xhtml") -> displayName.dropLast(6)
            lower.endsWith(".html") -> displayName.dropLast(5)
            lower.endsWith(".htm") -> displayName.dropLast(4)
            else -> displayName
        }
    }

    private fun rejectBinaryPayload(raw: ByteArray) {
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() && raw[2] == 0x03.toByte() && raw[3] == 0x04.toByte()) {
            throw HtmlImportException("File appears to be a ZIP archive, not HTML.")
        }
        if (raw.size >= 4 && raw[0] == 0x89.toByte() && raw[1] == 0x50.toByte() && raw[2] == 0x4E.toByte() && raw[3] == 0x47.toByte()) {
            throw HtmlImportException("File appears to be a PNG image, not HTML.")
        }
        if (raw.size >= 3 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte() && raw[2] == 0xFF.toByte()) {
            throw HtmlImportException("File appears to be a JPEG image, not HTML.")
        }
        if (raw.size >= 5 && raw[0] == '%'.code.toByte() && raw[1] == 'P'.code.toByte() &&
            raw[2] == 'D'.code.toByte() && raw[3] == 'F'.code.toByte() && raw[4] == '-'.code.toByte()
        ) {
            throw HtmlImportException("File appears to be a PDF document, not HTML.")
        }
        // Reject raw binary files with many NUL bytes (excluding UTF-16 BOM)
        val hasUtf16Bom = raw.size >= 2 && (
            (raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) ||
                (raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte())
            )
        if (!hasUtf16Bom) {
            val sampleLen = minOf(raw.size, 4096)
            var nulCount = 0
            for (i in 0 until sampleLen) {
                if (raw[i] == 0.toByte()) nulCount++
            }
            if (nulCount > 4) {
                throw HtmlImportException("File contains binary data and is not valid HTML.")
            }
        }
    }

    private fun resolveSupportedCharsetName(name: String): String? =
        SUPPORTED_ENCODINGS[name.trim().lowercase(Locale.ROOT)]

    private fun stripMatchingBom(raw: ByteArray, canonical: String): Pair<Int, Boolean> = when {
        canonical == "UTF-8" && raw.size >= 3 &&
            raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte() -> 3 to true
        (canonical == "UTF-16LE" || canonical == "UTF-16") && raw.size >= 2 &&
            raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte() -> 2 to true
        (canonical == "UTF-16BE" || canonical == "UTF-16") && raw.size >= 2 &&
            raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte() -> 2 to true
        else -> 0 to false
    }

    private fun decodeStrict(raw: ByteArray, offset: Int, length: Int, charset: Charset): String? = try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val cb: CharBuffer = decoder.decode(ByteBuffer.wrap(raw, offset, length))
        cb.toString()
    } catch (_: Exception) {
        null
    }

    private fun decodeLenient(raw: ByteArray, offset: Int, length: Int, charset: Charset): String {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(raw, offset, length)).toString()
    }

    private fun scoreDecodedSample(sample: String): Long {
        var score = 0L
        for (ch in sample) {
            when {
                ch in COMMON_CYRILLIC_FREQ -> score += 6
                ch in UKRAINIAN_SPECIFIC -> score += 8
                ch in '\u0410'..'\u044F' -> score += 3
                ch in 'a'..'z' || ch in 'A'..'Z' -> score += 1
                ch == '\uFFFD' -> score -= 50
                ch.code in 0x0080..0x009F -> score -= 20
            }
        }
        return score
    }

    private fun computeBundleSha256(
        sourceSha256: String,
        assets: List<EmbeddedAsset>,
        sanitizedCss: String,
    ): String {
        if (assets.isEmpty() && sanitizedCss.isBlank()) return sourceSha256
        val md = MessageDigest.getInstance("SHA-256")
        md.update("html-bundle-v1:".toByteArray(Charsets.UTF_8))
        md.update(sourceSha256.toByteArray(Charsets.UTF_8))
        if (sanitizedCss.isNotBlank()) {
            md.update("|css:".toByteArray(Charsets.UTF_8))
            md.update(sha256Hex(sanitizedCss.toByteArray(Charsets.UTF_8)).toByteArray(Charsets.UTF_8))
        }
        for (asset in assets.sortedBy { it.epubHref }) {
            md.update("|res:${asset.epubHref}:${asset.sha256}".toByteArray(Charsets.UTF_8))
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun buildSourceMetaJson(
        sourceSha256: String,
        bundleSha256: String,
        charsetName: String,
        title: String,
        author: String,
        language: String,
        chapterCount: Int,
        headingCount: Int,
        embeddedImages: List<String>,
        embeddedStylesheets: List<String>,
        missingResources: List<String>,
        unreadableResources: List<String>,
        skippedExternalResources: List<String>,
        cssRulesApplied: Int,
        cssStrippedDirectives: Int,
        allowExternalResources: Boolean,
    ): String = buildString {
        append("{\n")
        append("  \"sourceFormat\": \"html\",\n")
        append("  \"derivedFormat\": \"epub3\",\n")
        append("  \"sourceSha256\": \"").append(jsonEsc(sourceSha256)).append("\",\n")
        append("  \"bundleSha256\": \"").append(jsonEsc(bundleSha256)).append("\",\n")
        append("  \"charset\": \"").append(jsonEsc(charsetName)).append("\",\n")
        append("  \"title\": \"").append(jsonEsc(title)).append("\",\n")
        append("  \"author\": \"").append(jsonEsc(author)).append("\",\n")
        append("  \"language\": \"").append(jsonEsc(language)).append("\",\n")
        append("  \"chapterCount\": ").append(chapterCount).append(",\n")
        append("  \"headingCount\": ").append(headingCount).append(",\n")
        append("  \"allowExternalResources\": ").append(allowExternalResources).append(",\n")
        append("  \"cssRulesApplied\": ").append(cssRulesApplied).append(",\n")
        append("  \"cssStrippedDirectives\": ").append(cssStrippedDirectives).append(",\n")
        append("  \"embeddedImages\": ").append(jsonArray(embeddedImages)).append(",\n")
        append("  \"embeddedStylesheets\": ").append(jsonArray(embeddedStylesheets)).append(",\n")
        append("  \"missingResources\": ").append(jsonArray(missingResources)).append(",\n")
        append("  \"unreadableResources\": ").append(jsonArray(unreadableResources)).append(",\n")
        append("  \"skippedExternalResources\": ").append(jsonArray(skippedExternalResources)).append("\n")
        append("}\n")
    }

    private fun jsonArray(items: List<String>): String =
        items.joinToString(", ", "[", "]") { "\"${jsonEsc(it)}\"" }

    private fun jsonEsc(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    private fun putUtf8Entry(zos: ZipOutputStream, path: String, content: String) {
        putBytesEntry(zos, path, content.toByteArray(Charsets.UTF_8))
    }

    private fun putBytesEntry(zos: ZipOutputStream, path: String, bytes: ByteArray) {
        val entry = ZipEntry(path).apply { time = 0L }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun xmlText(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(ch)
            }
        }
    }

    private fun xmlAttr(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
