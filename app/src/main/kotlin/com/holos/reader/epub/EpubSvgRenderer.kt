package com.holos.reader.epub

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import kotlin.math.max

/**
 * Lightweight, bounded local SVG rasterizer for EPUB SVG content documents and `<img src="*.svg">`
 * resources (#189).
 *
 * Supports:
 * - `viewBox` and `width`/`height` scaling into a finite, memory-bounded ARGB_8888 bitmap
 * - Basic shapes: `<rect>`, `<circle>`, `<ellipse>`, `<line>`, `<polyline>`, `<polygon>`, `<path>`
 * - `<text>` labels and `<g>` style/transform inheritance (`translate`, `scale`)
 * - Local `<image href="..." / xlink:href="...">` embedded raster or nested local SVG assets
 *   resolved strictly from the EPUB archive (remote URIs are rejected with zero network access).
 *
 * Known limitations (documented for #189):
 * - External/internal `<style>` CSS selectors, SVG filters, masks, clipPaths, gradients,
 *   animations (`<animate>`), and `<use>` symbol indirection are not evaluated.
 */
object EpubSvgRenderer {

    private const val TAG = "EpubSvgRenderer"
    private const val MAX_NESTED_SVG_DEPTH = 2

    private data class DrawStyle(
        val fillColor: Int? = Color.BLACK,
        val strokeColor: Int? = null,
        val strokeWidth: Float = 1f,
        val opacity: Float = 1f,
    )

    fun renderSvgToBitmap(
        svgBytes: ByteArray,
        svgEntryPath: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
        maxPixels: Long = BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS,
        loadLocalAsset: (String) -> ByteArray?,
        depth: Int = 0,
    ): Bitmap? {
        if (depth > MAX_NESTED_SVG_DEPTH || svgBytes.isEmpty()) return null
        val svgXml = try {
            String(svgBytes, Charsets.UTF_8)
        } catch (_: Throwable) {
            return null
        }
        val spec = EpubSvgAndImageHelper.parseSvgSizeSpec(svgXml)
        val canvasSpec = EpubSvgAndImageHelper.computeBoundedSvgCanvas(
            spec = spec,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            maxPixels = maxPixels,
        )
        val bmp = try {
            Bitmap.createBitmap(canvasSpec.width, canvasSpec.height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed allocating SVG bitmap ${canvasSpec.width}x${canvasSpec.height}: ${t.message}")
            return null
        }

        val canvas = Canvas(bmp)
        val vb = canvasSpec.viewBox
        canvas.save()
        canvas.scale(canvasSpec.width.toFloat() / vb.width, canvasSpec.height.toFloat() / vb.height)
        canvas.translate(-vb.minX, -vb.minY)

        val svgDir = svgEntryPath.lastIndexOf('/').let { if (it >= 0) svgEntryPath.substring(0, it) else "" }
        val styleStack = ArrayDeque<DrawStyle>()
        styleStack.addLast(DrawStyle())
        val saveDepthStack = ArrayDeque<Boolean>()

        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(svgXml))

            var skipDepth = 0
            var pendingTextAttrs: Map<String, String>? = null
            val pendingTextBuf = StringBuilder()

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.substringAfter(':').lowercase()
                        if (skipDepth > 0 || tag == "defs" || tag == "style" || tag == "script" || tag == "title" || tag == "desc" || tag == "metadata") {
                            skipDepth++
                        } else {
                            val attrs = extractAttrs(parser)
                            val parentStyle = styleStack.last()
                            val curStyle = inheritStyle(parentStyle, attrs)
                            styleStack.addLast(curStyle)

                            val transform = attrs["transform"]
                            val didSave = !transform.isNullOrBlank()
                            if (didSave) {
                                canvas.save()
                                applySimpleTransform(canvas, transform)
                            }
                            saveDepthStack.addLast(didSave)

                            when (tag) {
                                "rect" -> drawRect(canvas, attrs, curStyle)
                                "circle" -> drawCircle(canvas, attrs, curStyle)
                                "ellipse" -> drawEllipse(canvas, attrs, curStyle)
                                "line" -> drawLine(canvas, attrs, curStyle)
                                "polyline" -> drawPoly(canvas, attrs, curStyle, close = false)
                                "polygon" -> drawPoly(canvas, attrs, curStyle, close = true)
                                "path" -> drawPath(canvas, attrs, curStyle)
                                "image" -> drawEmbeddedImage(
                                    canvas = canvas,
                                    attrs = attrs,
                                    svgDir = svgDir,
                                    vb = vb,
                                    maxWidthPx = canvasSpec.width,
                                    maxHeightPx = canvasSpec.height,
                                    maxPixels = maxPixels,
                                    loadLocalAsset = loadLocalAsset,
                                    depth = depth,
                                )
                                "text" -> {
                                    pendingTextAttrs = attrs
                                    pendingTextBuf.setLength(0)
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (skipDepth == 0 && pendingTextAttrs != null) {
                            pendingTextBuf.append(parser.text.orEmpty())
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.substringAfter(':').lowercase()
                        if (skipDepth > 0) {
                            skipDepth--
                        } else {
                            if (tag == "text" && pendingTextAttrs != null) {
                                val textStr = pendingTextBuf.toString().trim()
                                if (textStr.isNotEmpty()) {
                                    drawText(canvas, pendingTextAttrs, textStr, styleStack.last())
                                }
                                pendingTextAttrs = null
                                pendingTextBuf.setLength(0)
                            }
                            if (saveDepthStack.isNotEmpty()) {
                                if (saveDepthStack.removeLast()) {
                                    canvas.restore()
                                }
                            }
                            if (styleStack.size > 1) {
                                styleStack.removeLast()
                            }
                        }
                    }
                }
                event = parser.next()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SVG parse warning for $svgEntryPath: ${t.message}")
        } finally {
            canvas.restore()
        }
        return bmp
    }

    private fun extractAttrs(parser: XmlPullParser): Map<String, String> {
        val count = parser.attributeCount
        if (count <= 0) return emptyMap()
        val map = LinkedHashMap<String, String>(count * 2)
        for (i in 0 until count) {
            val name = parser.getAttributeName(i).lowercase()
            val value = parser.getAttributeValue(i).orEmpty()
            map[name] = value
            if (':' in name) {
                map.putIfAbsent(name.substringAfter(':'), value)
            }
        }
        val inlineStyle = map["style"]
        if (!inlineStyle.isNullOrBlank()) {
            for (decl in inlineStyle.split(';')) {
                val idx = decl.indexOf(':')
                if (idx > 0) {
                    val k = decl.substring(0, idx).trim().lowercase()
                    val v = decl.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) {
                        map[k] = v
                    }
                }
            }
        }
        return map
    }

    private fun inheritStyle(parent: DrawStyle, attrs: Map<String, String>): DrawStyle {
        val fill = if (attrs.containsKey("fill")) parseSvgColor(attrs["fill"]) else parent.fillColor
        val stroke = if (attrs.containsKey("stroke")) parseSvgColor(attrs["stroke"]) else parent.strokeColor
        val sw = attrs["stroke-width"]?.let { EpubSvgAndImageHelper.parseSvgLengthPx(it) } ?: parent.strokeWidth
        val op = attrs["opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f)?.let { parent.opacity * it } ?: parent.opacity
        return DrawStyle(fillColor = fill, strokeColor = stroke, strokeWidth = sw, opacity = op)
    }

    private fun makeFillPaint(style: DrawStyle): Paint? {
        val c = style.fillColor ?: return null
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.FILL
            color = applyOpacity(c, style.opacity)
        }
    }

    private fun makeStrokePaint(style: DrawStyle): Paint? {
        val c = style.strokeColor ?: return null
        if (style.strokeWidth <= 0f) return null
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            color = applyOpacity(c, style.opacity)
            strokeWidth = style.strokeWidth
        }
    }

    private fun applyOpacity(color: Int, opacity: Float): Int {
        val a = (Color.alpha(color) * opacity).toInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun drawRect(canvas: Canvas, attrs: Map<String, String>, style: DrawStyle) {
        val x = attrs["x"]?.toFloatOrNull() ?: 0f
        val y = attrs["y"]?.toFloatOrNull() ?: 0f
        val w = EpubSvgAndImageHelper.parseSvgLengthPx(attrs["width"]) ?: return
        val h = EpubSvgAndImageHelper.parseSvgLengthPx(attrs["height"]) ?: return
        val rx = attrs["rx"]?.toFloatOrNull() ?: 0f
        val ry = attrs["ry"]?.toFloatOrNull() ?: rx
        val rect = RectF(x, y, x + w, y + h)
        makeFillPaint(style)?.let { canvas.drawRoundRect(rect, rx, ry, it) }
        makeStrokePaint(style)?.let { canvas.drawRoundRect(rect, rx, ry, it) }
    }

    private fun drawCircle(canvas: Canvas, attrs: Map<String, String>, style: DrawStyle) {
        val cx = attrs["cx"]?.toFloatOrNull() ?: 0f
        val cy = attrs["cy"]?.toFloatOrNull() ?: 0f
        val r = attrs["r"]?.toFloatOrNull() ?: return
        if (r <= 0f) return
        makeFillPaint(style)?.let { canvas.drawCircle(cx, cy, r, it) }
        makeStrokePaint(style)?.let { canvas.drawCircle(cx, cy, r, it) }
    }

    private fun drawEllipse(canvas: Canvas, attrs: Map<String, String>, style: DrawStyle) {
        val cx = attrs["cx"]?.toFloatOrNull() ?: 0f
        val cy = attrs["cy"]?.toFloatOrNull() ?: 0f
        val rx = attrs["rx"]?.toFloatOrNull() ?: return
        val ry = attrs["ry"]?.toFloatOrNull() ?: return
        if (rx <= 0f || ry <= 0f) return
        val rect = RectF(cx - rx, cy - ry, cx + rx, cy + ry)
        makeFillPaint(style)?.let { canvas.drawOval(rect, it) }
        makeStrokePaint(style)?.let { canvas.drawOval(rect, it) }
    }

    private fun drawLine(canvas: Canvas, attrs: Map<String, String>, style: DrawStyle) {
        val x1 = attrs["x1"]?.toFloatOrNull() ?: 0f
        val y1 = attrs["y1"]?.toFloatOrNull() ?: 0f
        val x2 = attrs["x2"]?.toFloatOrNull() ?: 0f
        val y2 = attrs["y2"]?.toFloatOrNull() ?: 0f
        makeStrokePaint(style)?.let { canvas.drawLine(x1, y1, x2, y2, it) }
    }

    private fun drawPoly(canvas: Canvas, attrs: Map<String, String>, style: DrawStyle, close: Boolean) {
        val nums = parseFloatList(attrs["points"].orEmpty())
        if (nums.size < 4) return
        val path = Path()
        path.moveTo(nums[0], nums[1])
        var i = 2
        while (i + 1 < nums.size) {
            path.lineTo(nums[i], nums[i + 1])
            i += 2
        }
        if (close) path.close()
        makeFillPaint(style)?.let { canvas.drawPath(path, it) }
        makeStrokePaint(style)?.let { canvas.drawPath(path, it) }
    }

    private fun drawPath(canvas: Canvas, attrs: Map<String, String>, style: DrawStyle) {
        val d = attrs["d"]?.trim().orEmpty()
        if (d.isEmpty()) return
        val path = parseSimplePath(d)
        makeFillPaint(style)?.let { canvas.drawPath(path, it) }
        makeStrokePaint(style)?.let { canvas.drawPath(path, it) }
    }

    private fun drawText(canvas: Canvas, attrs: Map<String, String>, text: String, style: DrawStyle) {
        val x = attrs["x"]?.toFloatOrNull() ?: 0f
        val y = attrs["y"]?.toFloatOrNull() ?: 0f
        val fontSize = EpubSvgAndImageHelper.parseSvgLengthPx(attrs["font-size"]) ?: 16f
        val paint = makeFillPaint(style) ?: Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        paint.textSize = fontSize.coerceIn(4f, 512f)
        paint.textAlign = when (attrs["text-anchor"]?.lowercase()) {
            "middle" -> Paint.Align.CENTER
            "end" -> Paint.Align.RIGHT
            else -> Paint.Align.LEFT
        }
        canvas.drawText(text, x, y, paint)
    }

    private fun drawEmbeddedImage(
        canvas: Canvas,
        attrs: Map<String, String>,
        svgDir: String,
        vb: SvgViewBox,
        maxWidthPx: Int,
        maxHeightPx: Int,
        maxPixels: Long,
        loadLocalAsset: (String) -> ByteArray?,
        depth: Int,
    ) {
        val rawHref = attrs["xlink:href"] ?: attrs["href"] ?: return
        if (EpubSvgAndImageHelper.isRemoteOrUnsafeUri(rawHref)) return
        val localRel = EpubStreamingParser.splitRawHref(rawHref).first
        if (localRel.isEmpty()) return
        val resolved = resolveLocalPath(svgDir, localRel)
        val childBytes = loadLocalAsset(resolved) ?: return

        val x = attrs["x"]?.toFloatOrNull() ?: vb.minX
        val y = attrs["y"]?.toFloatOrNull() ?: vb.minY
        val w = EpubSvgAndImageHelper.parseSvgLengthPx(attrs["width"]) ?: vb.width
        val h = EpubSvgAndImageHelper.parseSvgLengthPx(attrs["height"]) ?: vb.height
        val dest = RectF(x, y, x + w, y + h)

        val childBmp = if (EpubSvgAndImageHelper.isSvgEntry(resolved, childBytes)) {
            renderSvgToBitmap(
                svgBytes = childBytes,
                svgEntryPath = resolved,
                maxWidthPx = maxWidthPx,
                maxHeightPx = maxHeightPx,
                maxPixels = maxPixels,
                loadLocalAsset = loadLocalAsset,
                depth = depth + 1,
            )
        } else {
            decodeBoundedRaster(childBytes, maxWidthPx, maxHeightPx, maxPixels)
        } ?: return

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(childBmp, null, dest, paint)
    }

    private fun decodeBoundedRaster(bytes: ByteArray, maxW: Int, maxH: Int, maxPixels: Long): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sample = BoundedImageSizing.computeSampleSize(
                srcWidth = bounds.outWidth,
                srcHeight = bounds.outHeight,
                maxWidthPx = max(64, maxW),
                maxHeightPx = max(64, maxH),
                maxPixels = maxPixels,
            )
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveLocalPath(baseDir: String, href: String): String {
        val combined = if (baseDir.isEmpty()) href else "$baseDir/$href"
        val stack = ArrayDeque<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    private fun applySimpleTransform(canvas: Canvas, transform: String) {
        val re = Regex("""(translate|scale)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)
        for (m in re.findAll(transform)) {
            val fn = m.groupValues[1].lowercase()
            val nums = parseFloatList(m.groupValues[2])
            if (fn == "translate" && nums.isNotEmpty()) {
                canvas.translate(nums[0], nums.getOrElse(1) { 0f })
            } else if (fn == "scale" && nums.isNotEmpty()) {
                val sx = nums[0]
                val sy = nums.getOrElse(1) { sx }
                canvas.scale(sx, sy)
            }
        }
    }

    private fun parseSvgColor(raw: String?): Int? {
        val s = raw?.trim()?.lowercase().orEmpty()
        if (s.isEmpty() || s == "none" || s == "transparent") return null
        if (s.startsWith("#")) {
            val hex = s.substring(1)
            return try {
                when (hex.length) {
                    3 -> {
                        val r = hex[0].digitToInt(16) * 17
                        val g = hex[1].digitToInt(16) * 17
                        val b = hex[2].digitToInt(16) * 17
                        Color.rgb(r, g, b)
                    }
                    6, 8 -> Color.parseColor(s)
                    else -> null
                }
            } catch (_: Throwable) {
                null
            }
        }
        if (s.startsWith("rgb(") && s.endsWith(")")) {
            val nums = parseFloatList(s.substring(4, s.length - 1))
            if (nums.size >= 3) {
                return Color.rgb(
                    nums[0].toInt().coerceIn(0, 255),
                    nums[1].toInt().coerceIn(0, 255),
                    nums[2].toInt().coerceIn(0, 255),
                )
            }
        }
        return try {
            Color.parseColor(s)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseFloatList(raw: String): List<Float> {
        val re = Regex("""[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""")
        return re.findAll(raw).mapNotNull { it.value.toFloatOrNull() }.toList()
    }

    private fun parseSimplePath(d: String): Path {
        val path = Path()
        val tokenRe = Regex("""([MmLlHhVvCcQqZz])|([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)""")
        val tokens = tokenRe.findAll(d).map { it.value }.toList()
        var idx = 0
        var cmd = ' '
        var curX = 0f
        var curY = 0f
        var startX = 0f
        var startY = 0f

        fun nextNum(): Float? = if (idx < tokens.size) tokens[idx].toFloatOrNull()?.also { idx++ } else null

        while (idx < tokens.size) {
            val t = tokens[idx]
            if (t.length == 1 && t[0].isLetter()) {
                cmd = t[0]
                idx++
            }
            when (cmd) {
                'M', 'm' -> {
                    val x = nextNum() ?: break
                    val y = nextNum() ?: break
                    if (cmd == 'm') { curX += x; curY += y } else { curX = x; curY = y }
                    path.moveTo(curX, curY)
                    startX = curX; startY = curY
                    cmd = if (cmd == 'm') 'l' else 'L'
                }
                'L', 'l' -> {
                    val x = nextNum() ?: break
                    val y = nextNum() ?: break
                    if (cmd == 'l') { curX += x; curY += y } else { curX = x; curY = y }
                    path.lineTo(curX, curY)
                }
                'H', 'h' -> {
                    val x = nextNum() ?: break
                    curX = if (cmd == 'h') curX + x else x
                    path.lineTo(curX, curY)
                }
                'V', 'v' -> {
                    val y = nextNum() ?: break
                    curY = if (cmd == 'v') curY + y else y
                    path.lineTo(curX, curY)
                }
                'C', 'c' -> {
                    val x1 = nextNum() ?: break; val y1 = nextNum() ?: break
                    val x2 = nextNum() ?: break; val y2 = nextNum() ?: break
                    val x = nextNum() ?: break; val y = nextNum() ?: break
                    if (cmd == 'c') {
                        path.cubicTo(curX + x1, curY + y1, curX + x2, curY + y2, curX + x, curY + y)
                        curX += x; curY += y
                    } else {
                        path.cubicTo(x1, y1, x2, y2, x, y)
                        curX = x; curY = y
                    }
                }
                'Q', 'q' -> {
                    val x1 = nextNum() ?: break; val y1 = nextNum() ?: break
                    val x = nextNum() ?: break; val y = nextNum() ?: break
                    if (cmd == 'q') {
                        path.quadTo(curX + x1, curY + y1, curX + x, curY + y)
                        curX += x; curY += y
                    } else {
                        path.quadTo(x1, y1, x, y)
                        curX = x; curY = y
                    }
                }
                'Z', 'z' -> {
                    path.close()
                    curX = startX; curY = startY
                    cmd = ' '
                }
                else -> idx++
            }
        }
        return path
    }
}
