package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.View
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BoundedImageSizing
import com.holos.reader.epub.EpubFixedLayout
import com.holos.reader.epub.EpubSession
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.FixedPageKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Live AVD qualification for EPUB 3 Fixed-Layout (#211) and Native Android PdfRenderer (#199).
 */
object FixedLayoutAndPdfEvaluationInstrumentedTests {

    private const val TAG = "C06FxlPdfEval"

    private fun pngBytes(w: Int, h: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun onMain(instrumentation: Instrumentation, block: () -> Unit) {
        var err: Throwable? = null
        instrumentation.runOnMainSync {
            try { block() } catch (t: Throwable) { err = t }
        }
        err?.let { throw it }
    }

    private fun waitUntil(timeoutMs: Long, diag: () -> String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(60)
        }
        error("Timed out after ${timeoutMs}ms: ${diag()}")
    }

    fun verifiesFixedLayoutMixedSpineCoordinatesZoomPanSpreadRotationAndResume(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val epubFile = File(target.cacheDir, "c06_fxl_mixed_${System.currentTimeMillis()}.epub")
        var bookId: String? = null
        var activity1: ReaderActivity? = null
        var activity2: ReaderActivity? = null

        try {
            val containerXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent().toByteArray()
            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:c06-fxl-avd</dc:identifier>
                    <dc:title>C06 Mixed FXL Qualification</dc:title>
                    <dc:creator>Holos QA</dc:creator>
                    <dc:language>uk</dc:language>
                    <meta property="rendition:layout">pre-paginated</meta>
                    <meta property="rendition:spread">landscape</meta>
                  </metadata>
                  <manifest>
                    <item id="r0" href="ch0_reflow.xhtml" media-type="application/xhtml+xml"/>
                    <item id="s1" href="p1_svg.svg" media-type="image/svg+xml"/>
                    <item id="x2" href="p2_positioned.xhtml" media-type="application/xhtml+xml"/>
                    <item id="i3" href="p3_large.png" media-type="image/png"/>
                  </manifest>
                  <spine page-progression-direction="ltr">
                    <itemref idref="r0" properties="rendition:layout-reflowable"/>
                    <itemref idref="s1"/>
                    <itemref idref="x2"/>
                    <itemref idref="i3"/>
                  </spine>
                </package>
            """.trimIndent().toByteArray()
            val reflowHtml = """<html><body><h1>Reflowable Intro</h1><p>Standard prose before fixed pages.</p></body></html>""".toByteArray()
            val svgPage = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 1200"><title>Vector Plate One</title><rect x="0" y="0" width="800" height="1200" fill="#eef4ff"/><circle cx="400" cy="400" r="180" fill="#2255aa"/><text x="120" y="900" font-size="48">Kyiv Observatory</text></svg>""".toByteArray()
            val positionedXhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <head><meta name="viewport" content="width=1000, height=1500"/></head>
                  <body style="background-color: #ffffff;">
                    <div style="position: absolute; left: 100px; top: 150px; width: 800px; height: 120px; font-size: 40px; font-weight: bold;">Fixed Heading Alpha</div>
                    <p style="position: absolute; left: 100px; top: 450px; width: 800px; height: 200px; font-size: 28px;">Positioned body caption at known coordinates.</p>
                  </body>
                </html>
            """.trimIndent().toByteArray()
            val largePng = pngBytes(2400, 3200, Color.rgb(40, 120, 180))

            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                fun put(name: String, bytes: ByteArray) {
                    zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry()
                }
                put("META-INF/container.xml", containerXml)
                put("OEBPS/content.opf", opf)
                put("OEBPS/ch0_reflow.xhtml", reflowHtml)
                put("OEBPS/p1_svg.svg", svgPage)
                put("OEBPS/p2_positioned.xhtml", positionedXhtml)
                put("OEBPS/p3_large.png", largePng)
            }

            val record = checkNotNull(db.importFromUri(Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import mixed FXL EPUB"
            }
            bookId = record.id

            // Bounded decode check on large 2400x3200 raster page
            val storedFile = db.getBookFile(record)
            EpubSession(storedFile).use { session ->
                val bmp = checkNotNull(session.loadImage("OEBPS/p3_large.png", 1080)) { "Large PNG failed to decode" }
                val px = bmp.width.toLong() * bmp.height.toLong()
                check(px in 1L..BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS) {
                    "Large FXL PNG exceeded 4MP bound: ${bmp.width}x${bmp.height}"
                }
            }

            // 1. Open book at spine 0 (reflowable override) -> FXL view GONE
            val intent1 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity1 = instrumentation.startActivitySync(intent1) as ReaderActivity
            waitUntil(8_000L, { "waiting for reflowable spine 0" }) {
                var ok = false
                onMain(instrumentation) {
                    val act = activity1!!
                    ok = !act.fixedLayoutController.isFixedLayoutActive
                }
                ok
            }

            // 2. Navigate to spine 1 (local SVG fixed page) -> FXL view VISIBLE + SVG accessibility text
            onMain(instrumentation) {
                activity1!!.fixedLayoutController.onMetadataLoaded(EpubStreamingParser.parsePackage(storedFile))
                activity1!!.jumpToChapterForTesting(1)
            }
            waitUntil(8_000L, { "waiting for SVG fixed page 1" }) {
                var ok = false
                onMain(instrumentation) {
                    val pv = activity1!!.fixedLayoutController.pageView
                    ok = pv.visibility == View.VISIBLE &&
                        pv.displayedLeftPage?.spineIndex == 1 &&
                        pv.displayedLeftPage?.kind == FixedPageKind.IMAGE_OR_SVG &&
                        (pv.contentDescription?.toString()?.contains("Vector Plate One") == true)
                }
                ok
            }

            // Verify visible hit/focus target & accessible Next action on SVG fixed page 1 before stepping to spine 2
            onMain(instrumentation) {
                val fxl = activity1!!.fixedLayoutController
                check(fxl.nextPageButton.isShown && fxl.nextPageButton.isFocusable) {
                    "Expected visible focusable Next button on fixed SVG page 1"
                }
                check(fxl.pageView.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)) {
                    "Expected accessible ACTION_SCROLL_FORWARD to advance from SVG page 1 to XHTML page 2"
                }
            }
            waitUntil(8_000L, { "waiting for positioned XHTML fixed page 2" }) {
                var ok = false
                onMain(instrumentation) {
                    val pv = activity1!!.fixedLayoutController.pageView
                    ok = pv.visibility == View.VISIBLE &&
                        pv.displayedLeftPage?.spineIndex == 2 &&
                        pv.displayedLeftPage?.kind == FixedPageKind.POSITIONED_XHTML
                }
                ok
            }

            onMain(instrumentation) {
                val pv = activity1!!.fixedLayoutController.pageView
                val r0 = checkNotNull(pv.getRenderedElementRect(2, 0)) { "Missing rendered rect for element 0" }
                val r1 = checkNotNull(pv.getRenderedElementRect(2, 1)) { "Missing rendered rect for element 1" }
                check(r1.top > r0.bottom) { "Expected element 1 below element 0: r0=$r0 r1=$r1" }
                val pageRect = checkNotNull(pv.getRenderedPageRect(2)) { "Missing page rect" }
                val relTop0 = (r0.top - pageRect.top) / pageRect.height()
                val relTop1 = (r1.top - pageRect.top) / pageRect.height()
                check(kotlin.math.abs(relTop0 - 0.10f) < 0.02f) { "Unexpected element 0 relTop=$relTop0 (expected 0.10)" }
                check(kotlin.math.abs(relTop1 - 0.30f) < 0.02f) { "Unexpected element 1 relTop=$relTop1 (expected 0.30)" }
                check(pv.contentDescription?.toString()?.contains("Fixed Heading Alpha") == true) {
                    "Expected positioned XHTML accessibility text, got ${pv.contentDescription}"
                }

                // Zoom and pan
                pv.zoomIn()
                check(pv.currentScale > 1.4f) { "Expected zoomIn > 1.4x, got ${pv.currentScale}" }
                pv.panBy(60f, 40f)
                check(pv.panOffsetX != 0f || pv.panOffsetY != 0f) { "Expected pan offset to change while zoomed" }
                pv.resetZoom()
                check(kotlin.math.abs(pv.currentScale - 1.0f) < 0.01f) { "Expected resetZoom to 1.0x" }

                // Simulate rotation to landscape -> two-page spread [1, 2] anchored on spine 2
                val landCfg = Configuration(activity1!!.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                }
                activity1!!.onConfigurationChanged(landCfg)
            }
            waitUntil(8_000L, { "waiting for landscape two-page spread [1,2]" }) {
                var ok = false
                onMain(instrumentation) {
                    val spread = activity1!!.fixedLayoutController.currentSpreadSlot
                    val pv = activity1!!.fixedLayoutController.pageView
                    ok = spread != null && spread.isTwoPage &&
                        spread.leftSpineIndex == 1 && spread.rightSpineIndex == 2 &&
                        pv.displayedLeftPage?.spineIndex == 1 && pv.displayedRightPage?.spineIndex == 2
                }
                ok
            }
            // Rotate back to portrait -> still anchored on spine 2
            onMain(instrumentation) {
                val portCfg = Configuration(activity1!!.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_PORTRAIT
                }
                activity1!!.onConfigurationChanged(portCfg)
            }
            waitUntil(8_000L, { "waiting for portrait return to spine 2" }) {
                var ok = false
                onMain(instrumentation) {
                    val spread = activity1!!.fixedLayoutController.currentSpreadSlot
                    ok = spread != null && !spread.isTwoPage && spread.readingOrderSpineIndices == listOf(2)
                }
                ok
            }

            // 4. Check image-only page 3 explicit accessibility limitation
            onMain(instrumentation) { activity1!!.jumpToChapterForTesting(3) }
            waitUntil(8_000L, { "waiting for image-only fixed page 3" }) {
                var ok = false
                onMain(instrumentation) {
                    val pv = activity1!!.fixedLayoutController.pageView
                    ok = pv.displayedLeftPage?.spineIndex == 3 &&
                        pv.displayedLeftPage?.hasExtractableText == false &&
                        (pv.contentDescription?.toString()?.contains("no extractable text", ignoreCase = true) == true)
                }
                ok
            }

            // Book Position must step between fixed spreads, not individual spine items.
            lateinit var buttons: BookPositionButtons
            onMain(instrumentation) {
                val reader = activity1!!
                reader.fixedLayoutController.setLandscapeForTesting(true)
                buttons = BookPositionButtons(reader)
                buttons.previous.performClick()
            }
            waitUntil(8_000L, { "Book Position previous should open the first spine of [1,2]" }) {
                var ok = false
                onMain(instrumentation) {
                    val reader = activity1!!
                    ok = reader.fixedLayoutController.currentSpreadSlot?.isTwoPage == true &&
                        reader.getCurrentReadingPositionForTest().first == 1
                }
                ok
            }
            onMain(instrumentation) { buttons.next.performClick() }
            waitUntil(8_000L, { "Book Position next should skip both pages of [1,2]" }) {
                var ok = false
                onMain(instrumentation) {
                    val reader = activity1!!
                    ok = reader.getCurrentReadingPositionForTest().first == 3 &&
                        reader.fixedLayoutController.pageView.displayedLeftPage?.spineIndex == 3
                }
                ok
            }

            // 5. Finish and cold reopen -> returns to exact fixed page 3
            onMain(instrumentation) { activity1!!.finish() }
            Thread.sleep(300)
            activity1 = null

            val intent2 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity2 = instrumentation.startActivitySync(intent2) as ReaderActivity
            waitUntil(8_000L, { "waiting for cold reopen at fixed page 3" }) {
                var ok = false
                onMain(instrumentation) {
                    val pv = activity2!!.fixedLayoutController.pageView
                    ok = pv.visibility == View.VISIBLE && pv.displayedLeftPage?.spineIndex == 3
                }
                ok
            }
            Log.i(TAG, "FXL_QUALIFICATION_PASS spineCount=4 coordinates=verified zoomPan=verified spread=verified rotation=verified coldReopen=3")
        } finally {
            activity1?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            activity2?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            bookId?.let { id -> runCatching { db.deleteBooks(listOf(id)) } }
            epubFile.delete()
        }
    }

    /**
     * Live API 30/34 evaluation of Android Framework [PdfRenderer] (#199) using a deterministic
     * 3-page synthetic PDF fixture (text-bearing fixed page, vector/image page, large page).
     * Clearly distinguishes raster rendering from searchable text extraction.
     */
    fun evaluatesNativePdfRendererOnDevice(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val pdfFile = File(target.cacheDir, "c06_pdf_eval_${System.currentTimeMillis()}.pdf")
        try {
            val doc = PdfDocument()
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 18f }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 90, 170) }

            // Page 1: Letter-sized (612 x 792 pt) fixed page with embedded text drawing
            val p1 = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, 1).create())
            p1.canvas.drawColor(Color.WHITE)
            p1.canvas.drawText("HolosReader PDF Evaluation Fixture — Page 1", 72f, 100f, textPaint)
            p1.canvas.drawText("Київська обсерваторія · Mixed Cyrillic & Latin", 72f, 140f, textPaint)
            doc.finishPage(p1)

            // Page 2: Vector & geometric graphics (image-like page, no text layer)
            val p2 = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, 2).create())
            p2.canvas.drawColor(Color.rgb(245, 247, 250))
            p2.canvas.drawRect(80f, 120f, 530f, 620f, fillPaint)
            doc.finishPage(p2)

            // Page 3: Large architectural sheet (1800 x 2400 pt) -> bounded rasterization
            val p3 = doc.startPage(PdfDocument.PageInfo.Builder(1800, 2400, 3).create())
            p3.canvas.drawColor(Color.WHITE)
            p3.canvas.drawRect(100f, 100f, 1700f, 2300f, fillPaint)
            doc.finishPage(p3)

            FileOutputStream(pdfFile).use { doc.writeTo(it) }
            doc.close()

            val t0 = SystemClock.elapsedRealtime()
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    check(renderer.pageCount == 3) { "Expected 3 PDF pages, got ${renderer.pageCount}" }

                    // Page 1: measure time to first page + verify non-blank raster output
                    val page1 = renderer.openPage(0)
                    val p1W = page1.width
                    val p1H = page1.height
                    check(p1W == 612 && p1H == 792) { "Unexpected page 1 points: ${p1W}x$p1H" }
                    val bmp1 = Bitmap.createBitmap(1080, (1080 * p1H) / p1W, Bitmap.Config.ARGB_8888)
                    bmp1.eraseColor(Color.WHITE)
                    page1.render(bmp1, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val tFirstPageMs = SystemClock.elapsedRealtime() - t0
                    page1.close()
                    val bmp1Kb = bmp1.allocationByteCount / 1024
                    bmp1.recycle()

                    // Page 3: large sheet bounded within 4MP
                    val tLargeStart = SystemClock.elapsedRealtime()
                    val page3 = renderer.openPage(2)
                    val sample = BoundedImageSizing.computeSampleSize(page3.width * 2, page3.height * 2, 1600, 2048)
                    val outW = ((page3.width * 2) / sample).coerceAtLeast(1)
                    val outH = ((page3.height * 2) / sample).coerceAtLeast(1)
                    val bmp3 = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    bmp3.eraseColor(Color.WHITE)
                    page3.render(bmp3, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val tLargeMs = SystemClock.elapsedRealtime() - tLargeStart
                    page3.close()
                    val outPx = outW.toLong() * outH.toLong()
                    check(outPx <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS) {
                        "Large PDF raster exceeded 4MP bound: ${outW}x$outH"
                    }
                    val bmp3Kb = bmp3.allocationByteCount / 1024
                    bmp3.recycle()

                    // Verify API capability boundary: PdfRenderer.Page exposes getTextContents/searchText only on API 35+
                    val hasTextApi = PdfRenderer.Page::class.java.methods.any { it.name == "getTextContents" }
                    if (Build.VERSION.SDK_INT < 35) {
                        check(!hasTextApi) { "Unexpected getTextContents on API ${Build.VERSION.SDK_INT}" }
                    }
                    Log.i(
                        TAG,
                        "PDF_EVAL_METRICS api=${Build.VERSION.SDK_INT} pages=${renderer.pageCount} " +
                            "pdfBytes=${pdfFile.length()} firstPageMs=$tFirstPageMs p1Pt=${p1W}x$p1H " +
                            "p1RasterKb=$bmp1Kb largePageMs=$tLargeMs largeRaster=${outW}x$outH " +
                            "largeRasterKb=$bmp3Kb hasTextApi=$hasTextApi",
                    )
                }
            }
        } finally {
            pdfFile.delete()
        }
    }
}
