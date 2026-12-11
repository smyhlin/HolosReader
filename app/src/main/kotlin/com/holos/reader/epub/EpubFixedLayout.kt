package com.holos.reader.epub

import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/**
 * EPUB 3 Fixed-Layout (FXL) metadata, per-spine override resolution, viewport/coordinate parsing,
 * two-page spread planning, and accessibility text extraction (#211).
 *
 * Pure Kotlin (no Android framework dependencies) so all parsing, spread ordering, and coordinate
 * invariants run deterministically in JVM unit tests and on Android.
 */
enum class RenditionLayout {
    REFLOWABLE,
    PRE_PAGINATED;

    companion object {
        fun parse(raw: String?): RenditionLayout? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "pre-paginated" -> PRE_PAGINATED
            "reflowable" -> REFLOWABLE
            else -> null
        }
    }
}

enum class RenditionOrientation {
    AUTO,
    LANDSCAPE,
    PORTRAIT;

    companion object {
        fun parse(raw: String?): RenditionOrientation? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "landscape" -> LANDSCAPE
            "portrait" -> PORTRAIT
            "auto" -> AUTO
            else -> null
        }
    }
}

enum class RenditionSpread {
    AUTO,
    NONE,
    LANDSCAPE,
    PORTRAIT,
    BOTH;

    companion object {
        fun parse(raw: String?): RenditionSpread? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "none" -> NONE
            "landscape" -> LANDSCAPE
            "portrait" -> PORTRAIT
            "both" -> BOTH
            "auto" -> AUTO
            else -> null
        }
    }
}

enum class PageProgressionDirection {
    DEFAULT,
    LTR,
    RTL;

    fun isRtl(): Boolean = this == RTL

    companion object {
        fun parse(raw: String?): PageProgressionDirection = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "rtl" -> RTL
            "ltr" -> LTR
            else -> DEFAULT
        }
    }
}

enum class SpineSpreadPosition {
    AUTO,
    LEFT,
    RIGHT,
    CENTER,
}

data class FixedViewport(
    val width: Int,
    val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "FixedViewport dimensions must be positive: ${width}x$height" }
    }

    val aspectRatio: Float get() = width.toFloat() / height.toFloat()
}

data class RenditionMetadata(
    val layout: RenditionLayout = RenditionLayout.REFLOWABLE,
    val orientation: RenditionOrientation = RenditionOrientation.AUTO,
    val spread: RenditionSpread = RenditionSpread.AUTO,
    val pageProgressionDirection: PageProgressionDirection = PageProgressionDirection.DEFAULT,
    val viewport: FixedViewport? = null,
)

data class SpineRenditionOverride(
    val layout: RenditionLayout? = null,
    val orientation: RenditionOrientation? = null,
    val spread: RenditionSpread? = null,
    val spreadPosition: SpineSpreadPosition = SpineSpreadPosition.AUTO,
    val rawProperties: List<String> = emptyList(),
)

enum class FixedTextAlign {
    LEFT,
    CENTER,
    RIGHT,
}

sealed class FixedPageElement {
    abstract val x: Float
    abstract val y: Float
    abstract val width: Float
    abstract val height: Float
    abstract val zIndex: Int

    data class TextBox(
        override val x: Float,
        override val y: Float,
        override val width: Float,
        override val height: Float,
        val text: String,
        val fontSizePx: Float = 24f,
        val textColorArgb: Int = 0xFF1A1A1A.toInt(),
        val backgroundColorArgb: Int? = null,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val align: FixedTextAlign = FixedTextAlign.LEFT,
        override val zIndex: Int = 0,
        val lang: String? = null,
        val dir: TextDirectionHint? = null,
    ) : FixedPageElement()

    data class ImageBox(
        override val x: Float,
        override val y: Float,
        override val width: Float,
        override val height: Float,
        val entryPath: String,
        val altText: String = "",
        val isDecorative: Boolean = false,
        override val zIndex: Int = 0,
    ) : FixedPageElement()
}

enum class FixedPageKind {
    IMAGE_OR_SVG,
    POSITIONED_XHTML,
    FALLBACK_FLOW,
}

data class FixedPageDocument(
    val spineIndex: Int,
    val href: String,
    val kind: FixedPageKind,
    val viewport: FixedViewport,
    val backgroundColorArgb: Int = 0xFFFFFFFF.toInt(),
    val primaryImageEntryPath: String? = null,
    val elements: List<FixedPageElement> = emptyList(),
    val accessibilityText: String? = null,
    val missingResource: Boolean = false,
) {
    val hasExtractableText: Boolean
        get() = !accessibilityText.isNullOrBlank()
}

data class FixedSpreadSlot(
    val spreadIndex: Int,
    val leftSpineIndex: Int?,
    val rightSpineIndex: Int?,
    val readingOrderSpineIndices: List<Int>,
) {
    val isTwoPage: Boolean get() = leftSpineIndex != null && rightSpineIndex != null
}

object EpubFixedLayout {

    val DEFAULT_VIEWPORT = FixedViewport(1000, 1400)
    private const val MIN_VIEWPORT_DIM = 64
    private const val MAX_VIEWPORT_DIM = 16_384

    fun effectiveLayout(packageMeta: RenditionMetadata, spineItem: SpineItem): RenditionLayout =
        spineItem.renditionOverride.layout ?: packageMeta.layout

    fun isSpinePrePaginated(packageMeta: RenditionMetadata, spineItem: SpineItem): Boolean =
        effectiveLayout(packageMeta, spineItem) == RenditionLayout.PRE_PAGINATED

    fun hasAnyFixedLayoutPage(meta: ParsedEpubMeta): Boolean =
        meta.rendition.layout == RenditionLayout.PRE_PAGINATED ||
            meta.spine.any { it.renditionOverride.layout == RenditionLayout.PRE_PAGINATED }

    fun effectiveSpread(packageMeta: RenditionMetadata, spineItem: SpineItem): RenditionSpread =
        spineItem.renditionOverride.spread ?: packageMeta.spread

    fun parseSpineProperties(rawProperties: String?): SpineRenditionOverride {
        if (rawProperties.isNullOrBlank()) return SpineRenditionOverride()
        val tokens = rawProperties.trim().split(RE_WHITESPACE).filter { it.isNotEmpty() }
        var layout: RenditionLayout? = null
        var orientation: RenditionOrientation? = null
        var spread: RenditionSpread? = null
        var spreadPosition = SpineSpreadPosition.AUTO

        for (token in tokens) {
            when (token.lowercase(Locale.ROOT)) {
                "rendition:layout-pre-paginated" -> layout = RenditionLayout.PRE_PAGINATED
                "rendition:layout-reflowable" -> layout = RenditionLayout.REFLOWABLE
                "rendition:orientation-landscape" -> orientation = RenditionOrientation.LANDSCAPE
                "rendition:orientation-portrait" -> orientation = RenditionOrientation.PORTRAIT
                "rendition:orientation-auto" -> orientation = RenditionOrientation.AUTO
                "rendition:spread-none" -> spread = RenditionSpread.NONE
                "rendition:spread-landscape" -> spread = RenditionSpread.LANDSCAPE
                "rendition:spread-portrait" -> spread = RenditionSpread.PORTRAIT
                "rendition:spread-both" -> spread = RenditionSpread.BOTH
                "rendition:spread-auto" -> spread = RenditionSpread.AUTO
                "page-spread-left", "rendition:page-spread-left" -> spreadPosition = SpineSpreadPosition.LEFT
                "page-spread-right", "rendition:page-spread-right" -> spreadPosition = SpineSpreadPosition.RIGHT
                "rendition:page-spread-center", "page-spread-center" -> spreadPosition = SpineSpreadPosition.CENTER
            }
        }
        return SpineRenditionOverride(
            layout = layout,
            orientation = orientation,
            spread = spread,
            spreadPosition = spreadPosition,
            rawProperties = tokens,
        )
    }

    fun parseViewportContent(content: String?): FixedViewport? {
        if (content.isNullOrBlank()) return null
        val w = RE_VIEWPORT_WIDTH.find(content)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.roundToInt()
        val h = RE_VIEWPORT_HEIGHT.find(content)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.roundToInt()
        if (w == null || h == null || w <= 0 || h <= 0) return null
        return FixedViewport(
            width = w.coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
            height = h.coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
        )
    }

    fun extractHtmlViewport(html: String): FixedViewport? {
        for (match in RE_META_TAG.findAll(html)) {
            val tag = match.value
            val name = extractAttr(tag, "name")
            if (name.equals("viewport", ignoreCase = true)) {
                val content = extractAttr(tag, "content")
                parseViewportContent(content)?.let { return it }
            }
        }
        return null
    }

    fun parseFixedPage(
        zip: ZipFile,
        spineItem: SpineItem,
        packageRendition: RenditionMetadata = RenditionMetadata(),
    ): FixedPageDocument {
        val href = spineItem.href
        val mt = spineItem.mediaType.lowercase(Locale.ROOT)
        val isSvg = mt == "image/svg+xml" || href.endsWith(".svg", ignoreCase = true)
        val isRasterImage = mt.startsWith("image/") && !isSvg

        if (isRasterImage) {
            val bytes = EpubStreamingParser.extractEntryBytes(zip, href)
                ?: return FixedPageDocument(
                    spineIndex = spineItem.index,
                    href = href,
                    kind = FixedPageKind.IMAGE_OR_SVG,
                    viewport = packageRendition.viewport ?: DEFAULT_VIEWPORT,
                    missingResource = true,
                )
            val dims = probeRasterDimensions(bytes) ?: packageRendition.viewport ?: DEFAULT_VIEWPORT
            return FixedPageDocument(
                spineIndex = spineItem.index,
                href = href,
                kind = FixedPageKind.IMAGE_OR_SVG,
                viewport = dims,
                primaryImageEntryPath = href,
                accessibilityText = null,
            )
        }

        val text = EpubStreamingParser.readEntryText(zip, href)
            ?: return FixedPageDocument(
                spineIndex = spineItem.index,
                href = href,
                kind = FixedPageKind.IMAGE_OR_SVG,
                viewport = packageRendition.viewport ?: DEFAULT_VIEWPORT,
                missingResource = true,
            )

        if (isSvg) {
            val svgSpec = EpubSvgAndImageHelper.parseSvgSizeSpec(text)
            val vp = when {
                svgSpec.viewBox != null -> FixedViewport(
                    svgSpec.viewBox.width.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                    svgSpec.viewBox.height.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                )
                svgSpec.widthPx != null && svgSpec.heightPx != null -> FixedViewport(
                    svgSpec.widthPx.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                    svgSpec.heightPx.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                )
                else -> packageRendition.viewport ?: DEFAULT_VIEWPORT
            }
            val desc = EpubSvgAndImageHelper.extractSvgAccessibleDescription(text)
            val svgText = extractSvgTextNodes(text)
            val combinedA11y = listOf(desc, svgText)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("\n")
                .takeIf { it.isNotBlank() }

            return FixedPageDocument(
                spineIndex = spineItem.index,
                href = href,
                kind = FixedPageKind.IMAGE_OR_SVG,
                viewport = vp,
                primaryImageEntryPath = href,
                accessibilityText = combinedA11y,
            )
        }

        val parsed = parseFixedXhtml(
            html = text,
            spineIndex = spineItem.index,
            href = href,
            packageRendition = packageRendition,
        )
        if (parsed.kind == FixedPageKind.IMAGE_OR_SVG &&
            parsed.primaryImageEntryPath != null &&
            parsed.viewport == DEFAULT_VIEWPORT &&
            packageRendition.viewport == null &&
            extractHtmlViewport(text) == null
        ) {
            val imgBytes = EpubStreamingParser.extractEntryBytes(zip, parsed.primaryImageEntryPath)
            val naturalDims = imgBytes?.let(::probeRasterDimensions)
            if (naturalDims != null) {
                return parsed.copy(viewport = naturalDims)
            }
        }
        return parsed
    }

    fun parseFixedXhtml(
        html: String,
        spineIndex: Int,
        href: String,
        packageRendition: RenditionMetadata = RenditionMetadata(),
    ): FixedPageDocument {
        val docDir = href.lastIndexOf('/').let { if (it >= 0) href.substring(0, it) else "" }
        val htmlViewport = extractHtmlViewport(html)
        val doc = org.jsoup.Jsoup.parse(html)
        val cssRules = parseSimpleCssRules(doc.select("style").joinToString("\n") { it.data() })
        val bodyStyle = resolveElementStyle(doc.body(), cssRules)
        val bgColor = parseCssColor(bodyStyle["background-color"] ?: bodyStyle["background"]) ?: 0xFFFFFFFF.toInt()
        val bodyViewport = run {
            val bw = parseCssLengthPx(bodyStyle["width"], 0f)?.roundToInt()
            val bh = parseCssLengthPx(bodyStyle["height"], 0f)?.roundToInt()
            if (bw != null && bh != null && bw >= MIN_VIEWPORT_DIM && bh >= MIN_VIEWPORT_DIM) {
                FixedViewport(bw.coerceAtMost(MAX_VIEWPORT_DIM), bh.coerceAtMost(MAX_VIEWPORT_DIM))
            } else null
        }
        val svgEl: org.jsoup.nodes.Element? = doc.select("svg").firstOrNull()
        val svgViewport = svgEl?.let { el ->
            val spec = EpubSvgAndImageHelper.parseSvgSizeSpec(el.outerHtml())
            when {
                spec.viewBox != null -> FixedViewport(
                    spec.viewBox.width.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                    spec.viewBox.height.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                )
                spec.widthPx != null && spec.heightPx != null -> FixedViewport(
                    spec.widthPx.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                    spec.heightPx.roundToInt().coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM),
                )
                else -> null
            }
        }
        val viewport = htmlViewport ?: bodyViewport ?: svgViewport ?: packageRendition.viewport ?: DEFAULT_VIEWPORT
        val elements = ArrayList<FixedPageElement>()
        val body = doc.body()
        if (body != null) collectPositionedElements(body, docDir, viewport, cssRules, elements)
        val sortedElements = elements.withIndex()
            .sortedWith(compareBy<IndexedValue<FixedPageElement>> { it.value.zIndex }.thenBy { it.index })
            .map { it.value }
        val textBoxes = sortedElements.filterIsInstance<FixedPageElement.TextBox>()
        val imageBoxes = sortedElements.filterIsInstance<FixedPageElement.ImageBox>()
        if (textBoxes.isEmpty() && imageBoxes.size == 1) {
            val img = imageBoxes.first()
            val ariaBody = body?.attr("aria-label")?.trim().orEmpty()
            val a11y = listOf(img.altText.takeUnless { img.isDecorative }.orEmpty(), ariaBody)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n").takeIf { it.isNotBlank() }
            return FixedPageDocument(
                spineIndex = spineIndex, href = href, kind = FixedPageKind.IMAGE_OR_SVG,
                viewport = viewport, backgroundColorArgb = bgColor,
                primaryImageEntryPath = img.entryPath, elements = sortedElements, accessibilityText = a11y,
            )
        }
        if (sortedElements.isNotEmpty()) {
            val a11yParts = ArrayList<String>()
            val orderedForA11y = sortedElements.sortedWith(
                compareBy<FixedPageElement> { (it.y / 8f).roundToInt() }.thenBy { it.x },
            )
            for (el in orderedForA11y) {
                when (el) {
                    is FixedPageElement.TextBox -> if (el.text.isNotBlank()) a11yParts.add(el.text.trim())
                    is FixedPageElement.ImageBox -> if (!el.isDecorative && el.altText.isNotBlank()) a11yParts.add(el.altText.trim())
                }
            }
            return FixedPageDocument(
                spineIndex = spineIndex, href = href, kind = FixedPageKind.POSITIONED_XHTML,
                viewport = viewport, backgroundColorArgb = bgColor,
                elements = sortedElements, accessibilityText = a11yParts.joinToString("\n").takeIf { it.isNotBlank() },
            )
        }
        val firstImg: org.jsoup.nodes.Element? = body?.select("img[src]")?.firstOrNull()
        if (firstImg != null && body.text().isBlank()) {
            val src = firstImg.attr("src").trim()
            if (!EpubSvgAndImageHelper.isRemoteOrUnsafeUri(src)) {
                val alt = firstImg.attr("alt").trim()
                val decorative = firstImg.hasAttr("alt") && alt.isEmpty()
                return FixedPageDocument(
                    spineIndex = spineIndex, href = href, kind = FixedPageKind.IMAGE_OR_SVG,
                    viewport = viewport, backgroundColorArgb = bgColor,
                    primaryImageEntryPath = resolveRelativePath(docDir, src),
                    accessibilityText = alt.takeIf { !decorative && it.isNotEmpty() },
                )
            }
        }
        val svgImage: org.jsoup.nodes.Element? = svgEl?.select("image")?.firstOrNull()
        if (svgImage != null && body?.text().isNullOrBlank()) {
            val rawHref = svgImage.attr("xlink:href").ifBlank { svgImage.attr("href") }.trim()
            if (rawHref.isNotEmpty() && !EpubSvgAndImageHelper.isRemoteOrUnsafeUri(rawHref)) {
                val desc = EpubSvgAndImageHelper.extractSvgAccessibleDescription(svgEl.outerHtml())
                return FixedPageDocument(
                    spineIndex = spineIndex, href = href, kind = FixedPageKind.IMAGE_OR_SVG,
                    viewport = viewport, backgroundColorArgb = bgColor,
                    primaryImageEntryPath = resolveRelativePath(docDir, rawHref),
                    accessibilityText = desc.takeIf { it.isNotBlank() },
                )
            }
        }
        val fallbackText = body?.text()?.trim().orEmpty()
        val fallbackElements = if (fallbackText.isNotEmpty()) {
            val margin = (viewport.width * 0.06f).coerceAtLeast(16f)
            listOf(
                FixedPageElement.TextBox(
                    x = margin, y = margin,
                    width = (viewport.width - margin * 2f).coerceAtLeast(64f),
                    height = (viewport.height - margin * 2f).coerceAtLeast(64f),
                    text = fallbackText, fontSizePx = (viewport.width * 0.032f).coerceIn(16f, 48f),
                ),
            )
        } else emptyList()
        return FixedPageDocument(
            spineIndex = spineIndex, href = href, kind = FixedPageKind.FALLBACK_FLOW,
            viewport = viewport, backgroundColorArgb = bgColor,
            elements = fallbackElements, accessibilityText = fallbackText.takeIf { it.isNotBlank() },
        )
    }

    fun planSpreads(meta: ParsedEpubMeta, isLandscape: Boolean): List<FixedSpreadSlot> {
        val spine = meta.spine
        if (spine.isEmpty()) return emptyList()
        val rtl = meta.rendition.pageProgressionDirection.isRtl()
        val slots = ArrayList<FixedSpreadSlot>(spine.size)
        var i = 0
        while (i < spine.size) {
            val first = spine[i]
            val firstFixed = isSpinePrePaginated(meta.rendition, first)
            val allowTwoPageFirst = firstFixed && allowsSpreadInOrientation(effectiveSpread(meta.rendition, first), isLandscape)
            val firstPos = first.renditionOverride.spreadPosition
            if (!allowTwoPageFirst || firstPos == SpineSpreadPosition.CENTER) {
                slots.add(FixedSpreadSlot(slots.size, if (rtl) null else first.index, if (rtl) first.index else null, listOf(first.index)))
                i++; continue
            }
            if ((!rtl && firstPos == SpineSpreadPosition.RIGHT) || (rtl && firstPos == SpineSpreadPosition.LEFT)) {
                slots.add(FixedSpreadSlot(
                    slots.size,
                    if (firstPos == SpineSpreadPosition.LEFT) first.index else null,
                    if (firstPos == SpineSpreadPosition.RIGHT) first.index else null,
                    listOf(first.index),
                ))
                i++; continue
            }
            val second = spine.getOrNull(i + 1)
            val secondCanPair = second != null &&
                isSpinePrePaginated(meta.rendition, second) &&
                allowsSpreadInOrientation(effectiveSpread(meta.rendition, second), isLandscape) &&
                second.renditionOverride.spreadPosition != SpineSpreadPosition.CENTER &&
                ((!rtl && second.renditionOverride.spreadPosition != SpineSpreadPosition.LEFT) ||
                    (rtl && second.renditionOverride.spreadPosition != SpineSpreadPosition.RIGHT))
            if (secondCanPair && second != null) {
                slots.add(FixedSpreadSlot(slots.size, if (rtl) second.index else first.index, if (rtl) first.index else second.index, listOf(first.index, second.index)))
                i += 2
            } else {
                slots.add(FixedSpreadSlot(slots.size, if (firstPos == SpineSpreadPosition.RIGHT) null else first.index, if (firstPos == SpineSpreadPosition.RIGHT) first.index else null, listOf(first.index)))
                i++
            }
        }
        return slots
    }

    fun findSpreadForSpineIndex(slots: List<FixedSpreadSlot>, spineIndex: Int): FixedSpreadSlot? =
        slots.firstOrNull { spineIndex in it.readingOrderSpineIndices }

    fun computeDecodeBounds(viewportWidthPx: Int, viewportHeightPx: Int, isTwoPageSpread: Boolean): Pair<Int, Int> {
        val slotW = (if (isTwoPageSpread) viewportWidthPx / 2 else viewportWidthPx).coerceIn(256, 2048)
        val slotH = viewportHeightPx.coerceIn(256, 2048)
        return slotW to slotH
    }

    private fun allowsSpreadInOrientation(spread: RenditionSpread, isLandscape: Boolean): Boolean = when (spread) {
        RenditionSpread.NONE -> false
        RenditionSpread.LANDSCAPE, RenditionSpread.AUTO -> isLandscape
        RenditionSpread.PORTRAIT -> !isLandscape
        RenditionSpread.BOTH -> true
    }

    private fun collectPositionedElements(
        node: org.jsoup.nodes.Element,
        docDir: String,
        viewport: FixedViewport,
        cssRules: Map<String, Map<String, String>>,
        out: MutableList<FixedPageElement>,
    ) {
        for (child in node.children()) {
            val tag = child.tagName().lowercase(Locale.ROOT)
            if (tag == "script" || tag == "style" || tag == "head" || tag == "meta" || tag == "link") continue
            val style = resolveElementStyle(child, cssRules)
            val pos = style["position"]?.lowercase(Locale.ROOT)
            val hasExplicitCoords = pos == "absolute" || pos == "fixed" ||
                (style.containsKey("left") && style.containsKey("top"))

            if (tag == "img") {
                val src = child.attr("src").trim()
                if (src.isNotEmpty() && !EpubSvgAndImageHelper.isRemoteOrUnsafeUri(src)) {
                    val x = parseCssLengthPx(style["left"], viewport.width.toFloat()) ?: 0f
                    val y = parseCssLengthPx(style["top"], viewport.height.toFloat()) ?: 0f
                    val w = parseCssLengthPx(style["width"], viewport.width.toFloat())
                        ?: child.attr("width").toFloatOrNull() ?: viewport.width.toFloat()
                    val h = parseCssLengthPx(style["height"], viewport.height.toFloat())
                        ?: child.attr("height").toFloatOrNull() ?: viewport.height.toFloat()
                    val alt = child.attr("alt").trim()
                    val decorative = child.hasAttr("alt") && alt.isEmpty()
                    out.add(FixedPageElement.ImageBox(
                        x = x, y = y, width = w.coerceAtLeast(1f), height = h.coerceAtLeast(1f),
                        entryPath = resolveRelativePath(docDir, src), altText = alt,
                        isDecorative = decorative, zIndex = style["z-index"]?.toIntOrNull() ?: 0,
                    ))
                }
                continue
            }
            if (tag == "svg") {
                val img: org.jsoup.nodes.Element? = child.select("image").firstOrNull()
                if (img != null) {
                    val rawHref = img.attr("xlink:href").ifBlank { img.attr("href") }.trim()
                    if (rawHref.isNotEmpty() && !EpubSvgAndImageHelper.isRemoteOrUnsafeUri(rawHref)) {
                        val x = parseCssLengthPx(style["left"], viewport.width.toFloat()) ?: 0f
                        val y = parseCssLengthPx(style["top"], viewport.height.toFloat()) ?: 0f
                        val w = parseCssLengthPx(style["width"], viewport.width.toFloat()) ?: viewport.width.toFloat()
                        val h = parseCssLengthPx(style["height"], viewport.height.toFloat()) ?: viewport.height.toFloat()
                        val desc = EpubSvgAndImageHelper.extractSvgAccessibleDescription(child.outerHtml())
                        out.add(FixedPageElement.ImageBox(
                            x = x, y = y, width = w.coerceAtLeast(1f), height = h.coerceAtLeast(1f),
                            entryPath = resolveRelativePath(docDir, rawHref), altText = desc,
                            isDecorative = false, zIndex = style["z-index"]?.toIntOrNull() ?: 0,
                        ))
                        continue
                    }
                }
            }
            if (hasExplicitCoords) {
                val hasPositionedChildren = child.children().any { gc ->
                    val gcStyle = resolveElementStyle(gc, cssRules)
                    val gcPos = gcStyle["position"]?.lowercase(Locale.ROOT)
                    gcPos == "absolute" || gcPos == "fixed" || gc.tagName().equals("img", ignoreCase = true)
                }
                if (hasPositionedChildren) {
                    collectPositionedElements(child, docDir, viewport, cssRules, out)
                    continue
                }
                val text = child.text().trim()
                if (text.isNotEmpty()) {
                    val x = parseCssLengthPx(style["left"], viewport.width.toFloat()) ?: 0f
                    val y = parseCssLengthPx(style["top"], viewport.height.toFloat()) ?: 0f
                    val w = parseCssLengthPx(style["width"], viewport.width.toFloat()) ?: (viewport.width - x).coerceAtLeast(64f)
                    val h = parseCssLengthPx(style["height"], viewport.height.toFloat()) ?: (viewport.height - y).coerceAtLeast(32f)
                    val fontSize = parseCssLengthPx(style["font-size"], viewport.width.toFloat()) ?: 24f
                    val textColor = parseCssColor(style["color"]) ?: 0xFF1A1A1A.toInt()
                    val bgColor = parseCssColor(style["background-color"] ?: style["background"])
                    val weight = style["font-weight"]?.lowercase(Locale.ROOT).orEmpty()
                    val bold = tag in setOf("h1", "h2", "h3", "b", "strong") || weight == "bold" || (weight.toIntOrNull() ?: 400) >= 600
                    val italic = tag in setOf("i", "em") || style["font-style"]?.equals("italic", ignoreCase = true) == true
                    val align = when (style["text-align"]?.lowercase(Locale.ROOT)) {
                        "center" -> FixedTextAlign.CENTER
                        "right", "end" -> FixedTextAlign.RIGHT
                        else -> FixedTextAlign.LEFT
                    }
                    val lang = child.attr("xml:lang").ifBlank { child.attr("lang") }.takeIf { it.isNotBlank() }
                    val dir = when (child.attr("dir").lowercase(Locale.ROOT)) {
                        "rtl" -> TextDirectionHint.RTL
                        "ltr" -> TextDirectionHint.LTR
                        "auto" -> TextDirectionHint.AUTO
                        else -> null
                    }
                    out.add(FixedPageElement.TextBox(
                        x = x, y = y, width = w.coerceAtLeast(1f), height = h.coerceAtLeast(1f),
                        text = text, fontSizePx = fontSize.coerceIn(8f, 240f),
                        textColorArgb = textColor, backgroundColorArgb = bgColor,
                        bold = bold, italic = italic, align = align,
                        zIndex = style["z-index"]?.toIntOrNull() ?: 0, lang = lang, dir = dir,
                    ))
                    continue
                }
            }
            collectPositionedElements(child, docDir, viewport, cssRules, out)
        }
    }

    private fun parseSimpleCssRules(css: String): Map<String, Map<String, String>> {
        if (css.isBlank()) return emptyMap()
        val clean = RE_CSS_COMMENT.replace(css, "")
        val rules = LinkedHashMap<String, MutableMap<String, String>>()
        for (m in RE_CSS_RULE.findAll(clean)) {
            val selectors = m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val decls = parseInlineStyle(m.groupValues[2])
            if (decls.isEmpty()) continue
            for (sel in selectors) rules.getOrPut(sel) { LinkedHashMap() }.putAll(decls)
        }
        return rules
    }

    private fun resolveElementStyle(el: org.jsoup.nodes.Element?, cssRules: Map<String, Map<String, String>>): Map<String, String> {
        if (el == null) return emptyMap()
        val merged = LinkedHashMap<String, String>()
        cssRules[el.tagName().lowercase(Locale.ROOT)]?.let { merged.putAll(it) }
        for (cls in el.classNames()) cssRules[".$cls"]?.let { merged.putAll(it) }
        val id = el.id()
        if (id.isNotBlank()) cssRules["#$id"]?.let { merged.putAll(it) }
        merged.putAll(parseInlineStyle(el.attr("style")))
        return merged
    }

    private fun parseInlineStyle(styleAttr: String): Map<String, String> {
        if (styleAttr.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in styleAttr.split(';')) {
            val colon = part.indexOf(':')
            if (colon <= 0) continue
            val k = part.substring(0, colon).trim().lowercase(Locale.ROOT)
            val v = part.substring(colon + 1).trim().removeSuffix("!important").trim()
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun parseCssLengthPx(raw: String?, refPx: Float): Float? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim().lowercase(Locale.ROOT)
        return when {
            s.endsWith("px") -> s.removeSuffix("px").trim().toFloatOrNull()
            s.endsWith("%") && refPx > 0f -> s.removeSuffix("%").trim().toFloatOrNull()?.let { it / 100f * refPx }
            s.endsWith("pt") -> s.removeSuffix("pt").trim().toFloatOrNull()?.let { it * 1.3333f }
            s.endsWith("em") -> s.removeSuffix("em").trim().toFloatOrNull()?.let { it * 16f }
            else -> s.toFloatOrNull()
        }
    }

    private fun parseCssColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim().lowercase(Locale.ROOT)
        if (s.startsWith("#")) {
            val hex = s.substring(1)
            return when (hex.length) {
                3 -> {
                    val r = hex[0].digitToIntOrNull(16) ?: return null
                    val g = hex[1].digitToIntOrNull(16) ?: return null
                    val b = hex[2].digitToIntOrNull(16) ?: return null
                    (0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
                }
                6 -> hex.toIntOrNull(16)?.let { (0xFF shl 24) or it }
                8 -> hex.toLongOrNull(16)?.toInt()
                else -> null
            }
        }
        return when (s) {
            "white" -> 0xFFFFFFFF.toInt()
            "black" -> 0xFF000000.toInt()
            "red" -> 0xFFFF0000.toInt()
            "blue" -> 0xFF0000FF.toInt()
            "green" -> 0xFF008000.toInt()
            "yellow" -> 0xFFFFFF00.toInt()
            "transparent" -> 0x00000000
            else -> {
                val m = RE_RGB.matchEntire(s) ?: return null
                val r = m.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
                val g = m.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
                val b = m.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: return null
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun probeRasterDimensions(bytes: ByteArray): FixedViewport? {
        if (bytes.size >= 24 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            val w = readBeInt(bytes, 16)
            val h = readBeInt(bytes, 20)
            if (w > 0 && h > 0) {
                return FixedViewport(w.coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM), h.coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM))
            }
        }
        if (bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var pos = 2
            while (pos + 9 < bytes.size) {
                if (bytes[pos] != 0xFF.toByte()) break
                val marker = bytes[pos + 1].toInt() and 0xFF
                if (marker == 0xD9 || marker == 0xDA) break
                val segLen = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                if (segLen < 2) break
                if (marker == 0xC0 || marker == 0xC2) {
                    val h = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                    val w = ((bytes[pos + 7].toInt() and 0xFF) shl 8) or (bytes[pos + 8].toInt() and 0xFF)
                    if (w > 0 && h > 0) {
                        return FixedViewport(w.coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM), h.coerceIn(MIN_VIEWPORT_DIM, MAX_VIEWPORT_DIM))
                    }
                    break
                }
                pos += 2 + segLen
            }
        }
        return null
    }

    private fun readBeInt(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)

    private fun extractSvgTextNodes(svgXml: String): String {
        val parts = ArrayList<String>()
        for (m in RE_SVG_TEXT.findAll(svgXml)) {
            val cleaned = m.groupValues[1].replace(RE_ANY_TAG, " ").trim()
            if (cleaned.isNotEmpty()) parts.add(cleaned)
        }
        return parts.joinToString(" ")
    }

    private fun extractAttr(tag: String, attrName: String): String? {
        val regex = Regex("""\b$attrName\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
        val m = regex.find(tag) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }
    }

    private fun resolveRelativePath(baseDir: String, relPath: String): String {
        val clean = relPath.substringBefore('#').substringBefore('?').replace('\\', '/')
        val combined = if (clean.startsWith("/")) clean.removePrefix("/")
        else if (baseDir.isEmpty()) clean
        else "$baseDir/$clean"
        val stack = ArrayDeque<String>()
        for (seg in combined.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return stack.joinToString("/")
    }

    private val RE_WHITESPACE = Regex("""\s+""")
    private val RE_VIEWPORT_WIDTH = Regex("""\bwidth\s*=\s*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
    private val RE_VIEWPORT_HEIGHT = Regex("""\bheight\s*=\s*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
    private val RE_META_TAG = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val RE_CSS_COMMENT = Regex("""/\*[\s\S]*?\*/""")
    private val RE_CSS_RULE = Regex("""([^{]+)\{([^}]*)\}""")
    private val RE_RGB = Regex("""rgb\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*\)""")
    private val RE_SVG_TEXT = Regex("""<text\b[^>]*>([\s\S]*?)</text>""", RegexOption.IGNORE_CASE)
    private val RE_ANY_TAG = Regex("""<[^>]+>""")
}
