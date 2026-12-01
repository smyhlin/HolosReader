package com.holos.reader.epub

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-JVM helper for EPUB SVG content documents, SVG wrappers, viewBox scaling,
 * local-vs-remote URI filtering, and HTML image maps (#189).
 */
data class ImageMapArea(
    val label: String,
    val href: String,
    val shape: String = "",
    val coords: String = "",
)

data class SvgViewBox(
    val minX: Float,
    val minY: Float,
    val width: Float,
    val height: Float,
)

data class SvgSizeSpec(
    val viewBox: SvgViewBox?,
    val widthPx: Float?,
    val heightPx: Float?,
)

data class BoundedCanvasSize(
    val width: Int,
    val height: Int,
    val viewBox: SvgViewBox,
)

object EpubSvgAndImageHelper {

    private val RE_REMOTE_SCHEME = Regex("""^(?:[a-zA-Z][a-zA-Z0-9+.-]*:|//)""")
    private val RE_SVG_OPEN = Regex("""<svg\b([^>]*)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val RE_SVG_TITLE = Regex("""<title\b[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val RE_SVG_DESC = Regex("""<desc\b[^>]*>(.*?)</desc>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val RE_ATTR = Regex("""([a-zA-Z_:][a-zA-Z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val RE_MAP_BLOCK = Regex("""<map\b([^>]*)>(.*?)</map>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val RE_AREA_TAG = Regex("""<area\b([^>]*)/?>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val RE_TAG_STRIP = Regex("""<[^>]+>""")
    private val RE_WS = Regex("""\s+""")
    private val RE_NUM_SEPARATORS = Regex("""[\s,]+""")

    /**
     * Returns true for any remote or non-local asset URI (`http:`, `https:`, `//`, `file:`, `ftp:`,
     * `javascript:`, `mailto:`, `data:`, etc.) so publication image loading stays strictly local
     * to the EPUB archive with zero unwanted network requests (#189).
     */
    fun isRemoteOrUnsafeUri(rawHref: String?): Boolean {
        val trimmed = rawHref?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        if (trimmed.startsWith("#")) return false
        return RE_REMOTE_SCHEME.containsMatchIn(trimmed)
    }

    /** Returns true when an EPUB entry path or payload represents an SVG image/document. */
    fun isSvgEntry(entryPath: String, bytes: ByteArray? = null): Boolean {
        if (entryPath.endsWith(".svg", ignoreCase = true) || entryPath.endsWith(".svgz", ignoreCase = true)) {
            return true
        }
        if (bytes != null && bytes.isNotEmpty()) {
            val headLen = min(bytes.size, 512)
            val head = String(bytes, 0, headLen, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (head.startsWith("<svg", ignoreCase = true) ||
                (head.startsWith("<?xml", ignoreCase = true) && head.contains("<svg", ignoreCase = true))
            ) {
                return true
            }
        }
        return false
    }

    fun parseSvgLengthPx(raw: String?): Float? {
        val s = raw?.trim()?.lowercase().orEmpty()
        if (s.isEmpty() || s.endsWith("%")) return null
        val unitScale = when {
            s.endsWith("px") -> 1f
            s.endsWith("pt") -> 96f / 72f
            s.endsWith("pc") -> 16f
            s.endsWith("in") -> 96f
            s.endsWith("cm") -> 96f / 2.54f
            s.endsWith("mm") -> 96f / 25.4f
            s.endsWith("em") || s.endsWith("rem") -> 16f
            else -> 1f
        }
        val numPart = s.replace(Regex("[a-z]+$"), "").trim()
        val v = numPart.toFloatOrNull() ?: return null
        if (!v.isFinite() || v <= 0f) return null
        return v * unitScale
    }

    fun parseViewBox(raw: String?): SvgViewBox? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val parts = s.split(RE_NUM_SEPARATORS).filter { it.isNotEmpty() }
        if (parts.size != 4) return null
        val minX = parts[0].toFloatOrNull() ?: return null
        val minY = parts[1].toFloatOrNull() ?: return null
        val w = parts[2].toFloatOrNull() ?: return null
        val h = parts[3].toFloatOrNull() ?: return null
        if (!minX.isFinite() || !minY.isFinite() || !w.isFinite() || !h.isFinite()) return null
        if (w <= 0f || h <= 0f) return null
        return SvgViewBox(minX, minY, w, h)
    }

    fun parseSvgSizeSpec(svgXml: String): SvgSizeSpec {
        val match = RE_SVG_OPEN.find(svgXml) ?: return SvgSizeSpec(null, null, null)
        val attrs = parseAttrs(match.groupValues[1])
        val vb = parseViewBox(attrs["viewbox"])
        val w = parseSvgLengthPx(attrs["width"])
        val h = parseSvgLengthPx(attrs["height"])
        return SvgSizeSpec(viewBox = vb, widthPx = w, heightPx = h)
    }

    /**
     * Computes finite, memory-bounded output dimensions for rasterizing an SVG document while
     * preserving its `viewBox` (or intrinsic width/height) aspect ratio.
     */
    fun computeBoundedSvgCanvas(
        spec: SvgSizeSpec,
        maxWidthPx: Int,
        maxHeightPx: Int,
        maxPixels: Long = BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS,
    ): BoundedCanvasSize {
        val safeMaxW = maxWidthPx.coerceIn(64, 2048)
        val safeMaxH = maxHeightPx.coerceIn(64, 4096)
        val safeMaxPx = maxPixels.coerceAtLeast(16_384L)

        val vb = spec.viewBox ?: SvgViewBox(
            minX = 0f,
            minY = 0f,
            width = spec.widthPx ?: 400f,
            height = spec.heightPx ?: 300f,
        )

        val intrinsicW = (spec.widthPx ?: vb.width).coerceAtLeast(1f)
        val intrinsicH = (spec.heightPx ?: vb.height).coerceAtLeast(1f)
        val aspect = (vb.width / vb.height).coerceIn(0.05f, 20f)

        // Scale to fit maxWidthPx while respecting maxHeightPx and avoiding tiny blurry vectors
        var targetW = max(intrinsicW, safeMaxW.toFloat()).coerceAtMost(safeMaxW.toFloat())
        var targetH = targetW / aspect
        if (targetH > safeMaxH) {
            targetH = safeMaxH.toFloat()
            targetW = targetH * aspect
        }
        val pixels = targetW.toDouble() * targetH.toDouble()
        if (pixels > safeMaxPx.toDouble()) {
            val scale = sqrt(safeMaxPx.toDouble() / pixels)
            targetW = (targetW * scale).toFloat()
            targetH = (targetH * scale).toFloat()
        }

        val outW = targetW.roundToInt().coerceIn(1, safeMaxW)
        val outH = targetH.roundToInt().coerceIn(1, safeMaxH)
        return BoundedCanvasSize(width = outW, height = outH, viewBox = vb)
    }

    /**
     * Extracts accessible description text from an SVG document or wrapper (`aria-label`, `<title>`, `<desc>`),
     * avoiding duplicate text when `<title>` and `<desc>` are identical.
     */
    fun extractSvgAccessibleDescription(svgXml: String): String {
        val openMatch = RE_SVG_OPEN.find(svgXml)
        val attrs = openMatch?.let { parseAttrs(it.groupValues[1]) }.orEmpty()
        val ariaLabel = cleanText(attrs["aria-label"].orEmpty())
        val title = RE_SVG_TITLE.find(svgXml)?.groupValues?.get(1)?.let { cleanText(it) }.orEmpty()
        val desc = RE_SVG_DESC.find(svgXml)?.groupValues?.get(1)?.let { cleanText(it) }.orEmpty()

        val parts = ArrayList<String>(3)
        fun addUnique(s: String) {
            if (s.isNotEmpty() && parts.none { it.equals(s, ignoreCase = true) }) {
                parts.add(s)
            }
        }
        addUnique(ariaLabel)
        addUnique(title)
        addUnique(desc)
        return parts.joinToString(". ")
    }

    /**
     * Parses HTML `<map name="..."><area alt="..." href="..."/></map>` blocks into a lowercase
     * map-name lookup. Remote/unsafe area hrefs are filtered out to prevent unwanted network requests.
     */
    fun parseImageMaps(rawHtml: String): Map<String, List<ImageMapArea>> {
        if (!rawHtml.contains("<map", ignoreCase = true)) return emptyMap()
        val result = LinkedHashMap<String, List<ImageMapArea>>()
        for (m in RE_MAP_BLOCK.findAll(rawHtml)) {
            val mapAttrs = parseAttrs(m.groupValues[1])
            val mapName = (mapAttrs["name"] ?: mapAttrs["id"])?.trim()?.lowercase().orEmpty()
            if (mapName.isEmpty()) continue
            val areas = ArrayList<ImageMapArea>()
            for (am in RE_AREA_TAG.findAll(m.groupValues[2])) {
                val aAttrs = parseAttrs(am.groupValues[1])
                val href = decodeBasicEntities(aAttrs["href"].orEmpty()).trim()
                if (href.isEmpty() || isRemoteOrUnsafeUri(href)) continue
                val label = cleanText(aAttrs["alt"] ?: aAttrs["title"] ?: aAttrs["aria-label"] ?: "")
                    .ifEmpty { href.substringAfter('#').ifEmpty { href } }
                val shape = aAttrs["shape"]?.trim()?.lowercase().orEmpty()
                val coords = aAttrs["coords"]?.trim().orEmpty()
                areas.add(ImageMapArea(label = label, href = href, shape = shape, coords = coords))
            }
            if (areas.isNotEmpty()) {
                result[mapName] = areas
            }
        }
        return result
    }

    fun resolveImageMapAreas(
        usemapAttr: String?,
        mapsByName: Map<String, List<ImageMapArea>>,
    ): List<ImageMapArea> {
        val key = usemapAttr?.trim()?.removePrefix("#")?.lowercase().orEmpty()
        if (key.isEmpty()) return emptyList()
        return mapsByName[key].orEmpty()
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in RE_ATTR.findAll(raw)) {
            val key = m.groupValues[1].lowercase()
            val value = m.groupValues[2].ifEmpty { m.groupValues[3] }
            out[key] = decodeBasicEntities(value)
        }
        return out
    }

    private fun cleanText(raw: String): String {
        val noTags = RE_TAG_STRIP.replace(raw, " ")
        return RE_WS.replace(decodeBasicEntities(noTags), " ").trim()
    }

    private fun decodeBasicEntities(s: String): String {
        if ('&' !in s) return s
        return s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
    }
}
