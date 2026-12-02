package com.holos.reader.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.View
import com.holos.reader.epub.EpubFixedLayout
import com.holos.reader.epub.EpubSession
import com.holos.reader.epub.FixedPageDocument
import com.holos.reader.epub.FixedPageElement
import com.holos.reader.epub.FixedSpreadSlot
import com.holos.reader.epub.ParsedEpubMeta
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicInteger

/**
 * Modular controller bridging [ReaderActivity] and [FixedLayoutPageView] (#211).
 *
 * Keeps [ReaderActivity] changes minimal while supporting:
 * - Mixed reflowable / fixed-layout spines (automatic view toggle per spine item)
 * - Single-page portrait and LTR/RTL two-page landscape spreads
 * - Bounded image/SVG decoding via [EpubSession.loadImage]
 * - Rotation survival anchored to the active spine index
 */
class FixedLayoutReaderController(
    private val context: Context,
    private val reflowHostView: View,
    private val bgExecutor: ExecutorService,
    private val runOnUi: (Runnable) -> Unit,
    private val onNavigateToChapter: (Int) -> Unit,
    private val onToggleChrome: () -> Unit,
) {
    val pageView: FixedLayoutPageView = FixedLayoutPageView(context).apply {
        tag = "fxl_page_view"
        visibility = View.GONE
        onRequestNextSpread = { stepSpread(+1) }
        onRequestPreviousSpread = { stepSpread(-1) }
        onToggleChrome = { this@FixedLayoutReaderController.onToggleChrome() }
    }

    private var meta: ParsedEpubMeta? = null
    private var session: EpubSession? = null
    private var activeSpineIndex: Int = -1
    private var currentSpread: FixedSpreadSlot? = null
    private var isLandscape: Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val renderGen = AtomicInteger(0)

    val isFixedLayoutActive: Boolean
        get() = pageView.visibility == View.VISIBLE

    val currentSpreadSlot: FixedSpreadSlot?
        get() = currentSpread

    fun bindSession(epubSession: EpubSession?) {
        session = epubSession
    }

    fun onMetadataLoaded(parsedMeta: ParsedEpubMeta) {
        meta = parsedMeta
        if (activeSpineIndex >= 0) {
            syncChapter(activeSpineIndex, resetTransform = false)
        }
    }

    fun onChapterCommitted(spineIndex: Int, parsedMeta: ParsedEpubMeta?) {
        if (parsedMeta != null) meta = parsedMeta
        activeSpineIndex = spineIndex
        syncChapter(spineIndex, resetTransform = true)
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        val nextLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (nextLandscape != isLandscape) {
            isLandscape = nextLandscape
            if (activeSpineIndex >= 0) {
                syncChapter(activeSpineIndex, resetTransform = false)
            }
        }
    }

    fun setLandscapeForTesting(landscape: Boolean) {
        isLandscape = landscape
        if (activeSpineIndex >= 0) {
            syncChapter(activeSpineIndex, resetTransform = false)
        }
    }

    fun stepSpread(delta: Int) {
        val m = meta ?: return
        val slots = EpubFixedLayout.planSpreads(m, isLandscape)
        val cur = currentSpread ?: EpubFixedLayout.findSpreadForSpineIndex(slots, activeSpineIndex) ?: return
        val targetSlot = slots.getOrNull(cur.spreadIndex + delta) ?: return
        val targetSpine = targetSlot.readingOrderSpineIndices.firstOrNull() ?: return
        if (targetSpine != activeSpineIndex) {
            onNavigateToChapter(targetSpine)
        }
    }

    private fun syncChapter(spineIndex: Int, resetTransform: Boolean) {
        val m = meta
        val spineItem = m?.spine?.getOrNull(spineIndex)
        if (m == null || spineItem == null || !EpubFixedLayout.isSpinePrePaginated(m.rendition, spineItem)) {
            currentSpread = null
            pageView.visibility = View.GONE
            reflowHostView.visibility = View.VISIBLE
            return
        }

        val slots = EpubFixedLayout.planSpreads(m, isLandscape)
        val slot = EpubFixedLayout.findSpreadForSpineIndex(slots, spineIndex) ?: FixedSpreadSlot(
            spreadIndex = 0,
            leftSpineIndex = if (m.rendition.pageProgressionDirection.isRtl()) null else spineIndex,
            rightSpineIndex = if (m.rendition.pageProgressionDirection.isRtl()) spineIndex else null,
            readingOrderSpineIndices = listOf(spineIndex),
        )
        currentSpread = slot
        reflowHostView.visibility = View.GONE
        pageView.visibility = View.VISIBLE

        val epub = session ?: return
        val gen = renderGen.incrementAndGet()
        val dm = context.resources.displayMetrics
        val vw = if (pageView.width > 0) pageView.width else dm.widthPixels.coerceAtLeast(720)
        val vh = if (pageView.height > 0) pageView.height else dm.heightPixels.coerceAtLeast(1080)
        val (maxW, maxH) = EpubFixedLayout.computeDecodeBounds(vw, vh, slot.isTwoPage)

        bgExecutor.execute {
            val leftRendered = slot.leftSpineIndex?.let { idx -> loadRenderedPage(epub, m, idx, maxW, maxH) }
            val rightRendered = slot.rightSpineIndex?.let { idx -> loadRenderedPage(epub, m, idx, maxW, maxH) }
            runOnUi(Runnable {
                if (renderGen.get() != gen) return@Runnable
                pageView.setSpread(
                    slot = slot,
                    left = leftRendered,
                    right = rightRendered,
                    isRtl = m.rendition.pageProgressionDirection.isRtl(),
                    resetTransform = resetTransform,
                )
            })
        }
    }

    private fun loadRenderedPage(
        epub: EpubSession,
        m: ParsedEpubMeta,
        spineIndex: Int,
        maxW: Int,
        maxH: Int,
    ): FixedLayoutPageView.RenderedPage? {
        val item = m.spine.getOrNull(spineIndex) ?: return null
        val doc: FixedPageDocument = epub.borrowZip { z ->
            EpubFixedLayout.parseFixedPage(z, item, m.rendition)
        } ?: return null

        val primaryBmp: Bitmap? = doc.primaryImageEntryPath?.let { path ->
            epub.loadImage(path, maxW, maxH)
        }
        val elementBitmaps = HashMap<String, Bitmap>()
        for (el in doc.elements) {
            if (el is FixedPageElement.ImageBox && !elementBitmaps.containsKey(el.entryPath)) {
                epub.loadImage(el.entryPath, maxW, maxH)?.let { bmp ->
                    elementBitmaps[el.entryPath] = bmp
                }
            }
        }
        return FixedLayoutPageView.RenderedPage(
            document = doc,
            primaryBitmap = primaryBmp,
            elementBitmaps = elementBitmaps,
        )
    }
}
