package com.holos.reader.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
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
    private val onVisibilityChanged: ((Boolean) -> Unit)? = null,
) {
    private val density: Float = context.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(1)

    val pageView: FixedLayoutPageView = FixedLayoutPageView(context).apply {
        tag = "fxl_page_view"
        visibility = View.GONE
        onRequestNextSpread = { stepSpread(+1) }
        onRequestPreviousSpread = { stepSpread(-1) }
        onToggleChrome = { this@FixedLayoutReaderController.onToggleChrome() }
    }

    private val buttonA11yDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
        }
    }

    private fun makeNavPill(tagName: String, a11yLabel: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            tag = tagName
            contentDescription = a11yLabel
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.WHITE)
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isFocusable = true
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityDelegate = buttonA11yDelegate
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.argb(176, 20, 22, 28))
                setStroke(dp(1), Color.argb(96, 255, 255, 255))
            }
            setOnClickListener { onClick() }
        }

    val previousPageButton: TextView = makeNavPill("fxl_prev_button", "Previous page") {
        stepSpread(-1)
    }

    val nextPageButton: TextView = makeNavPill("fxl_next_button", "Next page") {
        stepSpread(+1)
    }

    val rootView: FrameLayout = FrameLayout(context).apply {
        tag = "fxl_root_view"
        visibility = View.GONE
        addView(
            pageView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(
            previousPageButton,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.LEFT,
            ).apply {
                leftMargin = dp(8)
                topMargin = dp(8)
            },
        )
        addView(
            nextPageButton,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.RIGHT,
            ).apply {
                rightMargin = dp(8)
                topMargin = dp(8)
            },
        )
    }

    private var meta: ParsedEpubMeta? = null
    private var session: EpubSession? = null
    private var activeSpineIndex: Int = -1
    private var currentSpread: FixedSpreadSlot? = null
    private var chromeVisible: Boolean = true
    private var isLandscape: Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val renderGen = AtomicInteger(0)

    internal var beforePageDecodeForTesting: ((spineIndex: Int) -> Unit)? = null

    val isFixedLayoutActive: Boolean
        get() = pageView.visibility == View.VISIBLE

    val currentSpreadSlot: FixedSpreadSlot?
        get() = currentSpread

    fun setChromeVisible(visible: Boolean) {
        chromeVisible = visible
        updateNavControls()
    }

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

    private fun updateNavControls() {
        val m = meta
        val slot = currentSpread
        if (!isFixedLayoutActive || m == null || slot == null) {
            previousPageButton.visibility = View.GONE
            nextPageButton.visibility = View.GONE
            pageView.canNavigatePrevious = false
            pageView.canNavigateNext = false
            return
        }
        val slots = EpubFixedLayout.planSpreads(m, isLandscape)
        val canPrev = slot.spreadIndex > 0
        val canNext = slot.spreadIndex < slots.lastIndex
        val isRtl = m.rendition.pageProgressionDirection.isRtl()

        pageView.canNavigatePrevious = canPrev
        pageView.canNavigateNext = canNext

        val prevLp = previousPageButton.layoutParams as FrameLayout.LayoutParams
        val nextLp = nextPageButton.layoutParams as FrameLayout.LayoutParams
        if (isRtl) {
            // RTL reading direction: Next is on the left, Previous is on the right.
            nextLp.gravity = Gravity.TOP or Gravity.LEFT
            nextLp.leftMargin = dp(8)
            nextLp.rightMargin = 0
            prevLp.gravity = Gravity.TOP or Gravity.RIGHT
            prevLp.rightMargin = dp(8)
            prevLp.leftMargin = 0
            nextPageButton.text = "← Next"
            previousPageButton.text = "Prev →"
        } else {
            prevLp.gravity = Gravity.TOP or Gravity.LEFT
            prevLp.leftMargin = dp(8)
            prevLp.rightMargin = 0
            nextLp.gravity = Gravity.TOP or Gravity.RIGHT
            nextLp.rightMargin = dp(8)
            nextLp.leftMargin = 0
            previousPageButton.text = "← Prev"
            nextPageButton.text = "Next →"
        }
        previousPageButton.layoutParams = prevLp
        nextPageButton.layoutParams = nextLp

        previousPageButton.isEnabled = canPrev
        nextPageButton.isEnabled = canNext
        previousPageButton.visibility = if (chromeVisible && canPrev) View.VISIBLE else View.GONE
        nextPageButton.visibility = if (chromeVisible && canNext) View.VISIBLE else View.GONE
    }

    private fun syncChapter(spineIndex: Int, resetTransform: Boolean) {
        val m = meta
        val spineItem = m?.spine?.getOrNull(spineIndex)
        if (m == null || spineItem == null || !EpubFixedLayout.isSpinePrePaginated(m.rendition, spineItem)) {
            renderGen.incrementAndGet()
            currentSpread = null
            rootView.visibility = View.GONE
            pageView.visibility = View.GONE
            updateNavControls()
            if (onVisibilityChanged != null) {
                onVisibilityChanged.invoke(false)
            } else {
                reflowHostView.visibility = View.VISIBLE
            }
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
        rootView.visibility = View.VISIBLE
        pageView.visibility = View.VISIBLE
        onVisibilityChanged?.invoke(true)
        updateNavControls()

        val epub = session ?: return
        val gen = renderGen.incrementAndGet()
        val dm = context.resources.displayMetrics
        val vw = if (pageView.width > 0) pageView.width else dm.widthPixels.coerceAtLeast(720)
        val vh = if (pageView.height > 0) pageView.height else dm.heightPixels.coerceAtLeast(1080)
        val (maxW, maxH) = EpubFixedLayout.computeDecodeBounds(vw, vh, slot.isTwoPage)

        bgExecutor.execute {
            if (renderGen.get() != gen) return@execute
            beforePageDecodeForTesting?.invoke(spineIndex)
            if (renderGen.get() != gen) return@execute
            val leftRendered = slot.leftSpineIndex?.let { idx -> loadRenderedPage(epub, m, idx, maxW, maxH) }
            if (renderGen.get() != gen) return@execute
            val rightRendered = slot.rightSpineIndex?.let { idx -> loadRenderedPage(epub, m, idx, maxW, maxH) }
            runOnUi(Runnable {
                if (renderGen.get() != gen || !isFixedLayoutActive || activeSpineIndex !in slot.readingOrderSpineIndices) {
                    return@Runnable
                }
                pageView.setSpread(
                    slot = slot,
                    left = leftRendered,
                    right = rightRendered,
                    isRtl = m.rendition.pageProgressionDirection.isRtl(),
                    resetTransform = resetTransform,
                )
                updateNavControls()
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
