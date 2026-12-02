package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ListView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BoundedImageSizing
import com.holos.reader.epub.CbzComicImporter
import com.holos.reader.epub.ComicPageDirection
import com.holos.reader.epub.EpubSession
import com.holos.reader.epub.EpubStreamingParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Live AVD verification for #210 (CBZ & image-folder comic import) routed through
 * [FixedLayoutReaderController] / [FixedLayoutPageView] (#211).
 */
object CbzComicInstrumentedTests {

    private data class PageColorExpectation(
        val label: String,
        val matches: (Int) -> Boolean,
    )

    private val RED_PAGE = PageColorExpectation("RED (Page 1)") { c ->
        Color.red(c) > 150 && Color.green(c) < 100 && Color.blue(c) < 100
    }
    private val GREEN_PAGE = PageColorExpectation("GREEN (Page 2)") { c ->
        Color.green(c) > 130 && Color.red(c) < 100 && Color.blue(c) < 120
    }
    private val BLUE_PAGE = PageColorExpectation("BLUE (Page 3)") { c ->
        Color.blue(c) > 150 && Color.red(c) < 100 && Color.green(c) < 120
    }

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

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                yieldAll(descendants(root.getChildAt(i)))
            }
        }
    }

    private fun waitUntil(timeoutMs: Long, diag: () -> String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(60)
        }
        error("Timed out after ${timeoutMs}ms: ${diag()}")
    }

    private fun sampleDrawnPagePixel(pv: FixedLayoutPageView, spineIndex: Int): Int {
        check(pv.width > 0 && pv.height > 0) { "FixedLayoutPageView not laid out: ${pv.width}x${pv.height}" }
        val rect = checkNotNull(pv.getRenderedPageRect(spineIndex)) {
            "No rendered page rect for spineIndex=$spineIndex (left=${pv.displayedLeftPage?.spineIndex}, right=${pv.displayedRightPage?.spineIndex})"
        }
        check(!rect.isEmpty) { "Empty page rect for spineIndex=$spineIndex" }
        val capture = Bitmap.createBitmap(pv.width, pv.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(capture)
            pv.draw(canvas)
            val sx = rect.centerX().toInt().coerceIn(0, capture.width - 1)
            val sy = rect.centerY().toInt().coerceIn(0, capture.height - 1)
            return capture.getPixel(sx, sy)
        } finally {
            capture.recycle()
        }
    }

    private fun assertDrawnPageMarker(
        pv: FixedLayoutPageView,
        spineIndex: Int,
        expected: PageColorExpectation,
    ) {
        val pixel = sampleDrawnPagePixel(pv, spineIndex)
        check(expected.matches(pixel)) {
            "Drawn pixel for spine=$spineIndex did not match ${expected.label}: " +
                "rgb=(${Color.red(pixel)},${Color.green(pixel)},${Color.blue(pixel)})"
        }
    }

    private fun assertFxlRouteActive(activity: ReaderActivity) {
        val fxl = activity.fixedLayoutController
        check(fxl.isFixedLayoutActive) { "Expected FixedLayoutReaderController active for comic" }
        check(fxl.pageView.visibility == View.VISIBLE && fxl.pageView.isShown) {
            "Expected fxl_page_view VISIBLE and shown"
        }
        check(fxl.pageView.width > 0 && fxl.pageView.height > 0) {
            "Expected non-zero fxl_page_view bounds, got ${fxl.pageView.width}x${fxl.pageView.height}"
        }
        val reflowList = descendants(activity.window.decorView).filterIsInstance<ListView>().firstOrNull { it.isShown }
        check(reflowList == null) {
            "Expected reflow ListView to be hidden (not shown) while fixed-layout comic is active"
        }
    }

    private fun dispatchVisibleTap(view: View, xFrac: Float, yFrac: Float) {
        check(view.isShown && view.width > 0 && view.height > 0) {
            "Cannot tap hidden/unmeasured view: shown=${view.isShown} size=${view.width}x${view.height}"
        }
        val x = view.width * xFrac
        val y = view.height * yFrac
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x, y, 0)
        try {
            view.dispatchTouchEvent(down)
            view.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun isPageDisplayedAndDrawn(
        activity: ReaderActivity,
        spineIndex: Int,
        expectedDescSubstring: String,
        expectedColor: PageColorExpectation,
    ): Boolean {
        val fxl = activity.fixedLayoutController
        val pv = fxl.pageView
        if (!fxl.isFixedLayoutActive || !pv.isShown || pv.width <= 0 || pv.height <= 0) return false
        val doc = when {
            pv.displayedLeftPage?.spineIndex == spineIndex -> pv.displayedLeftPage
            pv.displayedRightPage?.spineIndex == spineIndex -> pv.displayedRightPage
            else -> null
        } ?: return false
        val bmp = when {
            pv.displayedLeftPage?.spineIndex == spineIndex -> pv.displayedLeftBitmap
            pv.displayedRightPage?.spineIndex == spineIndex -> pv.displayedRightBitmap
            else -> null
        } ?: return false
        if (bmp.isRecycled) return false
        if (pv.contentDescription?.toString()?.contains(expectedDescSubstring) != true) return false
        val pixel = sampleDrawnPagePixel(pv, spineIndex)
        return expectedColor.matches(pixel)
    }

    fun verifiesCbzAndFolderImportOrderingBoundedDecodeAndColdResume(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val cbzFile = File(target.cacheDir, "d01_210_comic_${System.currentTimeMillis()}.cbz")
        val folderDir = File(target.cacheDir, "d01_210_folder_${System.currentTimeMillis()}").apply { mkdirs() }
        val folderEpub = File(target.cacheDir, "d01_210_folder_out_${System.currentTimeMillis()}.epub")
        var cbzBookId: String? = null
        var folderBookId: String? = null
        var activity1: ReaderActivity? = null
        var activity2: ReaderActivity? = null
        var activityFolder: ReaderActivity? = null

        try {
            val page1Bytes = pngBytes(400, 600, Color.rgb(200, 50, 50))
            val page2Bytes = pngBytes(2400, 3200, Color.rgb(50, 180, 70)) // oversized page -> bounded decode
            val page10Bytes = pngBytes(400, 600, Color.rgb(50, 70, 210))
            val comicInfo = """
                <ComicInfo>
                  <Title>B11 Manga Volume 1</Title>
                  <Writer>Test Mangaka</Writer>
                  <Manga>YesAndRightToLeft</Manga>
                  <Pages>
                    <Page Image="0" Type="FrontCover" Bookmark="Cover Page One"/>
                    <Page Image="1" Bookmark="Second Page Oversized"/>
                    <Page Image="2" Bookmark="Tenth Page Final"/>
                  </Pages>
                </ComicInfo>
            """.trimIndent()

            // Intentionally write out-of-order entries: page10, page2, page1
            ZipOutputStream(FileOutputStream(cbzFile)).use { zos ->
                fun put(name: String, bytes: ByteArray) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
                put("page10.png", page10Bytes)
                put("page2.png", page2Bytes)
                put("page1.png", page1Bytes)
                put("ComicInfo.xml", comicInfo.toByteArray(Charsets.UTF_8))
            }

            // 1. Fresh CBZ import via BookDatabase.importFromUri
            val record = checkNotNull(db.importFromUri(Uri.fromFile(cbzFile), cbzFile.name)) {
                "Failed to import CBZ comic via BookDatabase"
            }
            cbzBookId = record.id
            check(record.title == "B11 Manga Volume 1") { "Unexpected comic title: ${record.title}" }

            // Verify natural ordering + bounded decode of oversized page2 (2400x3200 -> <= 4MP)
            val storedFile = db.getBookFile(record)
            val meta = EpubStreamingParser.parsePackage(storedFile)
            check(meta.spine.size == 3) { "Expected 3 comic pages, got ${meta.spine.size}" }
            check(meta.rendition.pageProgressionDirection.isRtl()) { "Expected RTL progression for manga CBZ" }
            val p1 = EpubStreamingParser.parseChapterBlocks(storedFile, meta.spine[0]).first()
            val p2 = EpubStreamingParser.parseChapterBlocks(storedFile, meta.spine[1]).first()
            val p3 = EpubStreamingParser.parseChapterBlocks(storedFile, meta.spine[2]).first()
            check(p1.text == "Cover Page One") { "Expected Page 1 first, got ${p1.text}" }
            check(p2.text == "Second Page Oversized") { "Expected Page 2 second, got ${p2.text}" }
            check(p3.text == "Tenth Page Final") { "Expected Page 10 third, got ${p3.text}" }

            EpubSession(storedFile).use { session ->
                val bmp = checkNotNull(session.loadImage(p2.imageEntryPath!!, 1080)) {
                    "Expected oversized comic page 2 to decode"
                }
                val px = bmp.width.toLong() * bmp.height.toLong()
                check(px in 1L..BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS) {
                    "Oversized comic page exceeded 4MP bound: ${bmp.width}x${bmp.height}"
                }
            }

            // 2. Open CBZ in ReaderActivity -> verify FXL route, drawn Page 1 Red, visible/accessible controls
            val intent1 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity1 = instrumentation.startActivitySync(intent1) as ReaderActivity
            waitUntil(8_000L, diag = { "waiting for CBZ page 1 rendered in FixedLayoutPageView" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activity1!!, 0, "Cover Page One", RED_PAGE)
                }
                ok
            }

            // Verify route selection, natural viewport aspect ratio, visible hit/focus targets & a11y actions
            onMain(instrumentation) {
                val act = activity1!!
                assertFxlRouteActive(act)
                val fxl = act.fixedLayoutController
                val pv = fxl.pageView
                check(pv.displayedIsRtl) { "Expected FixedLayoutPageView in RTL mode for manga CBZ" }
                val doc0 = checkNotNull(pv.displayedRightPage ?: pv.displayedLeftPage) { "Missing page 1 doc" }
                check(doc0.viewport.width == 400 && doc0.viewport.height == 600) {
                    "Expected natural 400x600 viewport for CBZ page 1, got ${doc0.viewport}"
                }

                // Visible hit/focus target for Next page (RTL -> positioned on left side)
                val nextBtn = fxl.nextPageButton
                val minTouchPx = (48f * act.resources.displayMetrics.density).toInt() - 1
                check(nextBtn.visibility == View.VISIBLE && nextBtn.isShown) { "Expected visible Next page button" }
                check(nextBtn.isFocusable && nextBtn.isClickable) { "Expected focusable/clickable Next page button" }
                check(nextBtn.width >= minTouchPx && nextBtn.height >= minTouchPx) {
                    "Next button smaller than 48dp hit target: ${nextBtn.width}x${nextBtn.height}"
                }
                check(nextBtn.contentDescription?.toString() == "Next page") {
                    "Unexpected Next button contentDescription: ${nextBtn.contentDescription}"
                }
                check(nextBtn.left < pv.width / 2) {
                    "Expected RTL Next button on left side, got left=${nextBtn.left} width=${pv.width}"
                }
                check(fxl.previousPageButton.visibility == View.GONE) {
                    "Previous button should be GONE on first page"
                }

                // AccessibilityNodeInfo exposes Next page / ACTION_SCROLL_FORWARD
                val info = AccessibilityNodeInfo.obtain()
                try {
                    pv.onInitializeAccessibilityNodeInfo(info)
                    val actionIds = info.actionList.map { it.id }.toSet()
                    check(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actionIds) {
                        "Missing ACTION_SCROLL_FORWARD on FixedLayoutPageView"
                    }
                    check(FixedLayoutPageView.ACTION_NEXT_PAGE_ID in actionIds) {
                        "Missing custom Next page accessibility action on FixedLayoutPageView"
                    }
                } finally {
                    info.recycle()
                }
            }

            // 3. Visible Next gesture (1 -> 2): RTL manga Next is tapping left edge (<25% width, center Y)
            onMain(instrumentation) {
                dispatchVisibleTap(activity1!!.fixedLayoutController.pageView, xFrac = 0.12f, yFrac = 0.50f)
            }
            waitUntil(8_000L, diag = { "waiting for CBZ page 2 after visible RTL Next tap (1 -> 2)" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activity1!!, 1, "Second Page Oversized", GREEN_PAGE)
                }
                ok
            }

            // Negative control: asserting wrong page color (RED) while GREEN page 2 is drawn MUST fail!
            onMain(instrumentation) {
                val pv = activity1!!.fixedLayoutController.pageView
                var negativeFailedAsExpected = false
                try {
                    assertDrawnPageMarker(pv, 1, RED_PAGE)
                } catch (_: IllegalStateException) {
                    negativeFailedAsExpected = true
                }
                check(negativeFailedAsExpected) {
                    "Negative control failed: RED assertion unexpectedly passed on GREEN page 2"
                }
            }

            // 4. Accessible Previous action (2 -> 1)
            onMain(instrumentation) {
                val pv = activity1!!.fixedLayoutController.pageView
                val info = AccessibilityNodeInfo.obtain()
                try {
                    pv.onInitializeAccessibilityNodeInfo(info)
                    val actionIds = info.actionList.map { it.id }.toSet()
                    check(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actionIds) {
                        "Missing ACTION_SCROLL_BACKWARD on page 2"
                    }
                    check(FixedLayoutPageView.ACTION_PREVIOUS_PAGE_ID in actionIds) {
                        "Missing custom Previous page action on page 2"
                    }
                } finally {
                    info.recycle()
                }
                check(pv.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null)) {
                    "ACTION_SCROLL_BACKWARD returned false on page 2"
                }
            }
            waitUntil(8_000L, diag = { "waiting for CBZ page 1 after accessible Previous (2 -> 1)" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activity1!!, 0, "Cover Page One", RED_PAGE)
                }
                ok
            }

            // 5. Visible Next button click (1 -> 2)
            onMain(instrumentation) {
                val nextBtn = activity1!!.fixedLayoutController.nextPageButton
                check(nextBtn.isShown) { "Next button must be shown before click" }
                nextBtn.performClick()
            }
            waitUntil(8_000L, diag = { "waiting for CBZ page 2 after visible Next button click (1 -> 2)" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activity1!!, 1, "Second Page Oversized", GREEN_PAGE)
                }
                ok
            }

            // 6. Rotation survival while on Page 2 (portrait -> landscape -> portrait)
            onMain(instrumentation) {
                val landCfg = Configuration(activity1!!.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                }
                activity1!!.onConfigurationChanged(landCfg)
            }
            waitUntil(8_000L, diag = { "waiting for landscape spread containing CBZ page 2" }) {
                var ok = false
                onMain(instrumentation) {
                    val fxl = activity1!!.fixedLayoutController
                    val slot = fxl.currentSpreadSlot
                    ok = slot != null && 1 in slot.readingOrderSpineIndices &&
                        isPageDisplayedAndDrawn(activity1!!, 1, "Second Page Oversized", GREEN_PAGE)
                }
                ok
            }
            onMain(instrumentation) {
                val portCfg = Configuration(activity1!!.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_PORTRAIT
                }
                activity1!!.onConfigurationChanged(portCfg)
            }
            waitUntil(8_000L, diag = { "waiting for portrait return anchored on CBZ page 2" }) {
                var ok = false
                onMain(instrumentation) {
                    val slot = activity1!!.fixedLayoutController.currentSpreadSlot
                    ok = slot != null && !slot.isTwoPage && slot.readingOrderSpineIndices == listOf(1) &&
                        isPageDisplayedAndDrawn(activity1!!, 1, "Second Page Oversized", GREEN_PAGE)
                }
                ok
            }

            // 7. Delayed decode of Page 1 after navigating to Page 2: stale render must NOT overwrite Page 2
            val page1DecodeStarted = CountDownLatch(1)
            val releasePage1Decode = CountDownLatch(1)
            onMain(instrumentation) {
                activity1!!.fixedLayoutController.beforePageDecodeForTesting = { spineIdx ->
                    if (spineIdx == 0) {
                        page1DecodeStarted.countDown()
                        releasePage1Decode.await(4, TimeUnit.SECONDS)
                    }
                }
                activity1!!.jumpToChapterForTesting(0)
            }
            check(page1DecodeStarted.await(4, TimeUnit.SECONDS)) {
                "Timed out waiting for delayed Page 1 decode to start"
            }
            onMain(instrumentation) {
                activity1!!.jumpToChapterForTesting(1)
            }
            waitUntil(8_000L, diag = { "waiting for Page 2 render while Page 1 decode is delayed" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activity1!!, 1, "Second Page Oversized", GREEN_PAGE)
                }
                ok
            }
            // Now release the stale Page 1 decode and verify it does NOT overwrite active Page 2!
            releasePage1Decode.countDown()
            Thread.sleep(400)
            instrumentation.waitForIdleSync()
            onMain(instrumentation) {
                activity1!!.fixedLayoutController.beforePageDecodeForTesting = null
                assertFxlRouteActive(activity1!!)
                assertDrawnPageMarker(activity1!!.fixedLayoutController.pageView, 1, GREEN_PAGE)
                val slot = activity1!!.fixedLayoutController.currentSpreadSlot
                check(slot?.readingOrderSpineIndices == listOf(1)) {
                    "Stale Page 1 render corrupted active spread slot: $slot"
                }
            }

            // 8. Process-death / cold resume directly to Page 2
            onMain(instrumentation) { activity1?.finish() }
            activity1 = null
            instrumentation.waitForIdleSync()
            waitUntil(4_000L, diag = { "waiting for persisted lastChapterIndex=1" }) {
                db.getBook(record.id)?.lastChapterIndex == 1
            }

            val intent2 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity2 = instrumentation.startActivitySync(intent2) as ReaderActivity
            waitUntil(8_000L, diag = { "waiting for cold-resumed CBZ page 2 in FixedLayoutPageView" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activity2!!, 1, "Second Page Oversized", GREEN_PAGE)
                }
                ok
            }
            onMain(instrumentation) {
                assertFxlRouteActive(activity2!!)
                activity2?.finish()
            }
            activity2 = null
            instrumentation.waitForIdleSync()

            // 9. Image-folder equivalent & existing converted EPUB book (LTR reading order)
            File(folderDir, "10.png").writeBytes(page10Bytes)
            File(folderDir, "2.png").writeBytes(page2Bytes)
            File(folderDir, "1.png").writeBytes(page1Bytes)
            val packagedFolder = CbzComicImporter.packageImageFolderToEpub(folderDir, "Folder Comic", folderEpub)
            check(packagedFolder.pageCount == 3) { "Expected 3 folder comic pages" }
            check(packagedFolder.direction == ComicPageDirection.LTR) { "Default folder comic direction should be LTR" }
            val folderRec = checkNotNull(db.importFromUri(Uri.fromFile(folderEpub), "Folder Comic.epub")) {
                "Failed to import existing converted image-folder comic EPUB"
            }
            folderBookId = folderRec.id

            val intentFolder = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, folderRec.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activityFolder = instrumentation.startActivitySync(intentFolder) as ReaderActivity
            waitUntil(8_000L, diag = { "waiting for LTR folder comic page 1 in FixedLayoutPageView" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activityFolder!!, 0, "Page 1", RED_PAGE)
                }
                ok
            }
            onMain(instrumentation) {
                val fxl = activityFolder!!.fixedLayoutController
                assertFxlRouteActive(activityFolder!!)
                check(!fxl.pageView.displayedIsRtl) { "Expected LTR mode for image-folder comic" }
                check(fxl.nextPageButton.isShown && fxl.nextPageButton.left > fxl.pageView.width / 2) {
                    "Expected LTR Next button on right side, got left=${fxl.nextPageButton.left}"
                }
                // Visible LTR Next gesture: tap right edge (>75% width)
                dispatchVisibleTap(fxl.pageView, xFrac = 0.88f, yFrac = 0.50f)
            }
            waitUntil(8_000L, diag = { "waiting for LTR folder comic page 2 after visible Next tap" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activityFolder!!, 1, "Page 2", GREEN_PAGE)
                }
                ok
            }
            onMain(instrumentation) {
                // Advance to page 3 (BLUE) via visible Next button to verify full 3-page reading order
                activityFolder!!.fixedLayoutController.nextPageButton.performClick()
            }
            waitUntil(8_000L, diag = { "waiting for LTR folder comic page 3 (BLUE)" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = isPageDisplayedAndDrawn(activityFolder!!, 2, "Page 3", BLUE_PAGE)
                }
                ok
            }
            onMain(instrumentation) { activityFolder?.finish() }
            activityFolder = null
        } finally {
            onMain(instrumentation) {
                activity1?.fixedLayoutController?.beforePageDecodeForTesting = null
                activity1?.finish()
                activity2?.finish()
                activityFolder?.finish()
            }
            cbzBookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            folderBookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            cbzFile.delete()
            folderEpub.delete()
            folderDir.deleteRecursively()
        }
    }
}
