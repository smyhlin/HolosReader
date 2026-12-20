package com.holos.reader.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.EpubNavigationHelper
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.ReaderPreferences
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PaginatedTurnOutcome {
    TURNED_PAGE,
    CHAPTER_PREVIOUS,
    CHAPTER_NEXT,
    NO_OP,
}

data class PaginatedDiagnosticSnapshot(
    val layoutMode: String,
    val columnsPerSpread: Int,
    val totalPages: Int,
    val totalSpreads: Int,
    val currentSpreadIndex: Int,
    val primaryPageNumber: Int,
    val secondaryPageNumber: Int?,
    val anchorBlockIndex: Int,
    val visibleBlockIndices: List<Int>,
    val isRtl: Boolean,
    val layoutInvalidationCount: Int,
    val layoutKey: String,
    val viewportWidthPx: Int,
    val viewportHeightPx: Int,
    val eInkModeEnabled: Boolean,
    val staticControlsVisible: Boolean,
    val stationaryRedrawSkippedCount: Int,
    val wholePageRedrawCount: Int,
)

/**
 * Self-contained Android Framework UI controller for paginated reflow, adaptive two-page spreads
 * (#204), and static e-ink / TalkBack page controls (#225).
 *
 * Keeps [ReaderActivity] minimal and modular by encapsulating spread layout, pagination cache
 * invalidation, touch/swipe page turns, and accessible focus management.
 */
class PaginatedReaderController(
    private val context: Context,
    private val prefs: ReaderPreferences,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun isRtl(): Boolean
        fun isEnglish(): Boolean
        fun isAudioPlaying(): Boolean
        fun currentActiveBlockIndex(): Int
        fun bindBlockView(blockIndex: Int, block: ReaderBlock, palette: UiPalette): View
        fun updateBlockHighlightInPlace(view: View, blockIndex: Int, palette: UiPalette)
        fun onSpreadChanged(spread: LayoutSpread, anchorBlockIndex: Int, fromUserGesture: Boolean)
        fun onBoundaryChapterTurn(delta: Int)
        fun onToggleChrome()
        fun onUserInteraction()
    }

    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private fun d(v: Int): Int = (v * density).roundToInt()

    private var blocks: List<ReaderBlock> = emptyList()
    private var pagination: PaginationResult? = null
    private var currentSpreadIndex: Int = 0
    private var currentAnchorBlock: Int = 0
    private var layoutInvalidationCount: Int = 0
    private var wholePageRedrawCount: Int = 0
    private var a11yFocusGen: Long = 0L
    private var stationaryRedrawSkippedCount: Int = 0
    private var renderedBlockViews: MutableMap<Int, View> = LinkedHashMap()
    private var overrideViewportSize: Pair<Int, Int>? = null

    private val gutterDivider: View
    private val leftPane: ScrollView
    private val rightPane: ScrollView
    private val leftColumn: LinearLayout
    private val rightColumn: LinearLayout
    private val spreadContainer: LinearLayout
    val staticControlsBar: LinearLayout
    private val prevPageBtn: TextView
    private val nextPageBtn: TextView
    private val pageStatusTv: TextView

    val rootView: LinearLayout

    // Touch gesture tracking for paginated tap zones & horizontal page swipes.
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var trackingSwipe = false
    private var selectionOwnedGesture = false
    private var velocityTracker: VelocityTracker? = null

    init {
        leftColumn = LinearLayout(context).apply {
            tag = "reader_paginated_col_left"
            orientation = LinearLayout.VERTICAL
        }
        rightColumn = LinearLayout(context).apply {
            tag = "reader_paginated_col_right"
            orientation = LinearLayout.VERTICAL
        }
        leftPane = ScrollView(context).apply {
            tag = "reader_paginated_pane_left"
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(leftColumn, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        rightPane = ScrollView(context).apply {
            tag = "reader_paginated_pane_right"
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
            addView(rightColumn, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        gutterDivider = View(context).apply {
            tag = "reader_paginated_gutter"
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        spreadContainer = object : LinearLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                handleTouchIntercept(ev)
                return super.onInterceptTouchEvent(ev)
            }

            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    selectionOwnedGesture = hasActiveTextSelection()
                }
                val handled = super.dispatchTouchEvent(ev)
                if (hasActiveTextSelection()) {
                    selectionOwnedGesture = true
                }
                handleTouchEventTracking(ev)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    selectionOwnedGesture = false
                }
                return handled
            }
        }.apply {
            tag = "reader_paginated_spread"
            orientation = LinearLayout.HORIZONTAL
            addView(leftPane, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(gutterDivider, LinearLayout.LayoutParams(d(1).coerceAtLeast(1), MATCH_PARENT).apply {
                leftMargin = d(12)
                rightMargin = d(12)
                topMargin = d(16)
                bottomMargin = d(16)
            })
            addView(rightPane, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }

        val buttonDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }

        prevPageBtn = TextView(context).apply {
            tag = "reader_static_prev_page"
            gravity = Gravity.CENTER
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            minHeight = d(48)
            minWidth = d(72)
            setPadding(d(14), d(10), d(14), d(10))
            isFocusable = true
            accessibilityDelegate = buttonDelegate
            setOnClickListener {
                callbacks.onUserInteraction()
                turnPage(-1, fromUserGesture = true, announceForA11y = true)
            }
        }

        pageStatusTv = TextView(context).apply {
            tag = "reader_static_page_status"
            gravity = Gravity.CENTER
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(d(8), d(6), d(8), d(6))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        nextPageBtn = TextView(context).apply {
            tag = "reader_static_next_page"
            gravity = Gravity.CENTER
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            minHeight = d(48)
            minWidth = d(72)
            setPadding(d(14), d(10), d(14), d(10))
            isFocusable = true
            accessibilityDelegate = buttonDelegate
            setOnClickListener {
                callbacks.onUserInteraction()
                turnPage(+1, fromUserGesture = true, announceForA11y = true)
            }
        }

        staticControlsBar = LinearLayout(context).apply {
            tag = "reader_static_page_controls"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(14), d(4), d(14), d(4))
            visibility = View.GONE
            addView(prevPageBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(pageStatusTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(nextPageBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        rootView = LinearLayout(context).apply {
            tag = "reader_paginated_root"
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(spreadContainer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(staticControlsBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        spreadContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (rootView.visibility == View.VISIBLE && newW > 0 && newH > 0 && (newW != oldW || newH != oldH)) {
                recomputePagination(blocks, currentAnchorBlock, force = false)
            }
        }
    }

    private fun handleTouchIntercept(ev: MotionEvent) {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = ev.x
            downY = ev.y
            downTimeMs = ev.eventTime
            trackingSwipe = false
            velocityTracker?.recycle()
            velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
        }
    }

    private fun handleTouchEventTracking(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (selectionOwnedGesture || hasActiveTextSelection()) {
                    selectionOwnedGesture = true
                    trackingSwipe = false
                    return
                }
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!trackingSwipe && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.4f) {
                    trackingSwipe = true
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null

                val dx = ev.x - downX
                val dy = ev.y - downY
                val width = spreadContainer.width
                val height = spreadContainer.height
                if (selectionOwnedGesture || hasActiveTextSelection()) {
                    trackingSwipe = false
                    return
                }

                if (trackingSwipe) {
                    val dir = ChapterSwipePolicy.resolveCommittedDirection(
                        dx = dx,
                        dy = dy,
                        velocityXPxPerSec = vx,
                        viewportWidth = width,
                        density = density,
                        isRtl = callbacks.isRtl(),
                        cancelled = false,
                        hasActiveSelection = false,
                    )
                    when (dir) {
                        ChapterSwipeDirection.NEXT -> {
                            callbacks.onUserInteraction()
                            turnPage(+1, fromUserGesture = true, announceForA11y = false)
                        }
                        ChapterSwipeDirection.PREVIOUS -> {
                            callbacks.onUserInteraction()
                            turnPage(-1, fromUserGesture = true, announceForA11y = false)
                        }
                        ChapterSwipeDirection.NONE -> Unit
                    }
                } else if (abs(dx) <= touchSlop && abs(dy) <= touchSlop && (ev.eventTime - downTimeMs) < 350L) {
                    val tapAction = PaginatedReflowEngine.classifyPaginatedTap(
                        x = ev.x,
                        y = ev.y,
                        width = width,
                        height = height,
                        isRtl = callbacks.isRtl(),
                        hasActiveSelection = false,
                    )
                    when (tapAction) {
                        TapZoneAction.PAGE_DOWN -> {
                            callbacks.onUserInteraction()
                            turnPage(+1, fromUserGesture = true, announceForA11y = false)
                        }
                        TapZoneAction.PAGE_UP -> {
                            callbacks.onUserInteraction()
                            turnPage(-1, fromUserGesture = true, announceForA11y = false)
                        }
                        TapZoneAction.TOGGLE_CHROME -> callbacks.onToggleChrome()
                        TapZoneAction.NONE -> Unit
                    }
                }
                trackingSwipe = false
            }
            MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.recycle()
                velocityTracker = null
                trackingSwipe = false
            }
        }
    }

    fun isTalkBackActive(): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        return am.isEnabled && am.isTouchExplorationEnabled
    }

    fun applyTheme(palette: UiPalette) {
        rootView.setBackgroundColor(Color.TRANSPARENT)
        spreadContainer.setBackgroundColor(Color.TRANSPARENT)
        gutterDivider.setBackgroundColor(palette.divider)
        staticControlsBar.setBackgroundColor(palette.canvasBg)

        val en = callbacks.isEnglish()
        val isRtl = callbacks.isRtl()
        prevPageBtn.text = if (isRtl) {
            if (en) "Prev →" else "Назад →"
        } else {
            if (en) "← Prev" else "← Назад"
        }
        nextPageBtn.text = if (isRtl) {
            if (en) "← Next" else "← Далі"
        } else {
            if (en) "Next →" else "Далі →"
        }
        prevPageBtn.contentDescription = if (en) "Previous page" else "Попередня сторінка"
        nextPageBtn.contentDescription = if (en) "Next page" else "Наступна сторінка"

        val strokePx = if (prefs.eInkModeEnabled) d(1).coerceAtLeast(1) else 0
        val strokeColor = if (prefs.eInkModeEnabled) palette.primaryText else Color.TRANSPARENT
        prevPageBtn.background = UiTheme.rounded(palette.cardBg, d(10).toFloat(), strokeColor, strokePx)
        nextPageBtn.background = UiTheme.rounded(palette.cardBg, d(10).toFloat(), strokeColor, strokePx)
        prevPageBtn.setTextColor(palette.primaryText)
        nextPageBtn.setTextColor(palette.primaryText)
        pageStatusTv.setTextColor(palette.secondaryText)

        syncStaticControlsVisibility()
    }

    fun syncStaticControlsVisibility() {
        val show = EInkProfilePolicy.shouldShowStaticPageControls(
            eInkModeEnabled = prefs.eInkModeEnabled,
            staticControlsPref = prefs.eInkStaticControlsEnabled,
            layoutMode = prefs.readerLayoutModeEnum,
            talkBackEnabled = isTalkBackActive(),
        )
        staticControlsBar.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** Optional test hook to simulate narrow/expanded viewport widths deterministically on AVD. */
    internal fun setViewportOverrideForTest(widthPx: Int?, heightPx: Int?) {
        overrideViewportSize = if (widthPx != null && heightPx != null && widthPx > 0 && heightPx > 0) {
            widthPx to heightPx
        } else {
            null
        }
        if (blocks.isNotEmpty() && rootView.visibility == View.VISIBLE) {
            recomputePagination(blocks, currentAnchorBlock, force = true)
        }
    }

    fun setChapterBlocks(newBlocks: List<ReaderBlock>, anchorBlockIndex: Int) {
        blocks = newBlocks
        currentAnchorBlock = anchorBlockIndex.coerceIn(0, (newBlocks.size - 1).coerceAtLeast(0))
        recomputePagination(newBlocks, currentAnchorBlock, force = true)
    }

    fun invalidateLayout(anchorBlockIndex: Int = currentAnchorBlock) {
        currentAnchorBlock = anchorBlockIndex.coerceIn(0, (blocks.size - 1).coerceAtLeast(0))
        recomputePagination(blocks, currentAnchorBlock, force = true)
    }

    fun currentResult(): PaginationResult? = pagination
    fun currentSpreadIndex(): Int = currentSpreadIndex
    fun currentAnchorBlockIndex(): Int = currentAnchorBlock
    fun currentSpread(): LayoutSpread? = pagination?.spreadAt(currentSpreadIndex)

    fun recomputePagination(
        chapterBlocks: List<ReaderBlock>,
        anchorBlockIndex: Int,
        force: Boolean = false,
    ) {
        blocks = chapterBlocks
        val (vw, vh) = resolveViewportSizePx()
        val viewport = PaginationViewport(
            widthPx = vw,
            heightPx = vh,
            density = density,
            fontSizeSp = prefs.fontSizeSp,
            lineSpacingMult = prefs.lineSpacingMult,
            sideMarginDp = prefs.sideMarginDp,
            paragraphMarginDp = prefs.paragraphMarginDp,
            layoutMode = prefs.readerLayoutModeEnum,
            isRtl = callbacks.isRtl(),
        )
        val expectedKey = viewport.cacheKey(chapterBlocks.size, PaginatedReflowEngine.contentSignature(chapterBlocks))
        if (!force && pagination?.layoutKey == expectedKey) {
            return
        }

        val measurePaint = TextPaint().apply {
            isAntiAlias = true
            textSize = prefs.fontSizeSp * context.resources.displayMetrics.scaledDensity
        }
        val result = PaginatedReflowEngine.paginate(
            blocks = chapterBlocks,
            viewport = viewport,
            measureBlockHeightPx = { blk, colWidth ->
                measureBlockHeight(blk, colWidth, viewport, measurePaint)
            },
        )
        pagination = result
        layoutInvalidationCount++
        val targetAnchor = anchorBlockIndex.coerceIn(0, (chapterBlocks.size - 1).coerceAtLeast(0))
        currentSpreadIndex = result.spreadIndexForBlock(targetAnchor)
        currentAnchorBlock = result.spreadAt(currentSpreadIndex)?.let { spread ->
            if (spread.containsBlock(targetAnchor)) targetAnchor else spread.anchorBlockIndex
        } ?: targetAnchor

        renderCurrentSpread(fromUserGesture = false, announceForA11y = false)
    }

    private fun resolveViewportSizePx(): Pair<Int, Int> {
        overrideViewportSize?.let { return it }
        val dm = context.resources.displayMetrics
        val w = spreadContainer.width.takeIf { it > 0 } ?: dm.widthPixels
        val h = spreadContainer.height.takeIf { it > 0 } ?: (dm.heightPixels * 0.72f).roundToInt()
        return w.coerceAtLeast(240) to h.coerceAtLeast(200)
    }

    private fun measureBlockHeight(
        block: ReaderBlock,
        columnWidthPx: Int,
        viewport: PaginationViewport,
        basePaint: TextPaint,
    ): Int {
        val paraGapPx = (viewport.paragraphMarginDp * density * 2f).roundToInt().coerceAtLeast(4)
        return when (block.type) {
            BlockType.HR, BlockType.IMAGE ->
                PaginatedReflowEngine.estimateBlockHeightPx(block, columnWidthPx, viewport)
            else -> {
                val scale = when (block.type) {
                    BlockType.HEADING_1 -> 1.35f
                    BlockType.HEADING_2 -> 1.2f
                    BlockType.HEADING_3 -> 1.1f
                    else -> 1.0f
                }
                val paint = TextPaint(basePaint).apply {
                    textSize = basePaint.textSize * scale
                }
                val safeWidth = columnWidthPx.coerceAtLeast(60)
                val layout = StaticLayout.Builder
                    .obtain(block.text.ifEmpty { " " }, 0, block.text.ifEmpty { " " }.length, paint, safeWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, viewport.lineSpacingMult)
                    .setIncludePad(true)
                    .build()
                val extra = if (PaginatedReflowEngine.isHeading(block.type)) d(16) else if (block.type == BlockType.TABLE_ROW) d(12) else 0
                layout.height + extra + paraGapPx
            }
        }
    }

    fun goToBlock(blockIndex: Int, focusAccessibility: Boolean = false) {
        val result = pagination ?: return
        if (result.spreads.isEmpty()) return
        val clamped = blockIndex.coerceIn(0, (blocks.size - 1).coerceAtLeast(0))
        val targetSpread = result.spreadIndexForBlock(clamped)
        currentAnchorBlock = clamped
        val changed = targetSpread != currentSpreadIndex
        currentSpreadIndex = targetSpread
        if (changed || renderedBlockViews.isEmpty()) {
            renderCurrentSpread(fromUserGesture = false, announceForA11y = false)
        }
        if (focusAccessibility) {
            focusBlockForAccessibility(clamped)
        }
    }

    fun turnPage(
        delta: Int,
        fromUserGesture: Boolean = true,
        announceForA11y: Boolean = false,
    ): PaginatedTurnOutcome {
        val result = pagination ?: return PaginatedTurnOutcome.NO_OP
        if (result.spreads.isEmpty() || delta == 0) return PaginatedTurnOutcome.NO_OP
        val nextSpread = currentSpreadIndex + delta
        return when {
            nextSpread < 0 -> {
                callbacks.onBoundaryChapterTurn(-1)
                PaginatedTurnOutcome.CHAPTER_PREVIOUS
            }
            nextSpread >= result.spreads.size -> {
                callbacks.onBoundaryChapterTurn(+1)
                PaginatedTurnOutcome.CHAPTER_NEXT
            }
            else -> {
                currentSpreadIndex = nextSpread
                val spread = result.spreads[currentSpreadIndex]
                currentAnchorBlock = spread.anchorBlockIndex
                renderCurrentSpread(fromUserGesture = fromUserGesture, announceForA11y = announceForA11y)
                PaginatedTurnOutcome.TURNED_PAGE
            }
        }
    }

    fun renderCurrentSpread(fromUserGesture: Boolean, announceForA11y: Boolean) {
        val result = pagination ?: return
        val spread = result.spreadAt(currentSpreadIndex)
        val palette = UiTheme.readerPalette(prefs)
        val sidePad = d(prefs.sideMarginDp)

        leftColumn.removeAllViews()
        rightColumn.removeAllViews()
        renderedBlockViews.clear()
        wholePageRedrawCount++

        val twoCol = result.columnsPerSpread == 2
        if (twoCol) {
            leftPane.setPadding(sidePad, d(6), d(8), d(16))
            rightPane.setPadding(d(8), d(6), sidePad, d(16))
            gutterDivider.visibility = View.VISIBLE
            rightPane.visibility = View.VISIBLE
        } else {
            leftPane.setPadding(sidePad, d(6), sidePad, d(16))
            gutterDivider.visibility = View.GONE
            rightPane.visibility = View.GONE
        }

        if (spread != null) {
            if (twoCol) {
                populateColumn(leftColumn, spread.visualLeftPage, palette)
                populateColumn(rightColumn, spread.visualRightPage, palette)
            } else {
                populateColumn(leftColumn, spread.primaryPage, palette)
            }
            leftPane.scrollTo(0, 0)
            rightPane.scrollTo(0, 0)
            updateStaticStatusLabel(result, currentSpreadIndex, null)
            callbacks.onSpreadChanged(spread, currentAnchorBlock, fromUserGesture)

            if (!announceForA11y) {
                a11yFocusGen++
            } else {
                focusFirstVisibleBlockForAccessibility()
                if (!callbacks.isAudioPlaying()) {
                    val (_, a11y) = PaginatedReflowEngine.formatPaginatedFooter(
                        result = result,
                        spreadIndex = currentSpreadIndex,
                        printIndicator = null,
                        timeLeftText = null,
                        en = callbacks.isEnglish(),
                    )
                    rootView.announceForAccessibility(a11y)
                }
            }
        }
    }

    private fun populateColumn(column: LinearLayout, page: LayoutPage?, palette: UiPalette) {
        if (page == null) return
        for (blockIdx in page.blockIndices) {
            val block = blocks.getOrNull(blockIdx) ?: continue
            val view = callbacks.bindBlockView(blockIdx, block, palette)
            renderedBlockViews[blockIdx] = view
            column.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    fun updateStaticStatusLabel(
        result: PaginationResult,
        spreadIndex: Int,
        printIndicator: EpubNavigationHelper.PageIndicator?,
    ) {
        val (display, a11y) = PaginatedReflowEngine.formatPaginatedFooter(
            result = result,
            spreadIndex = spreadIndex,
            printIndicator = printIndicator,
            timeLeftText = null,
            en = callbacks.isEnglish(),
        )
        if (pageStatusTv.text.toString() != display) {
            pageStatusTv.text = display
        }
        if (pageStatusTv.contentDescription?.toString() != a11y) {
            pageStatusTv.contentDescription = a11y
        }
    }

    /**
     * Updates active narration highlight in place on the currently displayed spread without
     * rebuilding views or triggering unnecessary whole-screen redraws.
     */
    fun refreshActiveBlockHighlight(prevBlock: Int, activeBlock: Int, isWordTick: Boolean) {
        if (isWordTick && EInkProfilePolicy.shouldSuppressStationaryWordRedraw(
                eInkModeEnabled = prefs.eInkModeEnabled,
                sameActiveBlock = prevBlock == activeBlock,
            )
        ) {
            stationaryRedrawSkippedCount++
            return
        }
        val previous = if (prevBlock != activeBlock) renderedBlockViews[prevBlock] else null
        val active = renderedBlockViews[activeBlock]
        if (previous == null && active == null) return
        val palette = UiTheme.readerPalette(prefs)
        if (previous != null) callbacks.updateBlockHighlightInPlace(previous, prevBlock, palette)
        if (active != null) callbacks.updateBlockHighlightInPlace(active, activeBlock, palette)
    }

    fun hasActiveTextSelection(): Boolean {
        for (v in renderedBlockViews.values) {
            if (v is TextView && v.hasSelection()) return true
        }
        return false
    }

    fun refreshVisibleBlocksInPlace() {
        if (renderedBlockViews.isEmpty()) return
        val palette = UiTheme.readerPalette(prefs)
        for ((blockIdx, view) in renderedBlockViews) {
            callbacks.updateBlockHighlightInPlace(view, blockIdx, palette)
        }
    }

    fun focusFirstVisibleBlockForAccessibility() {
        val spread = pagination?.spreadAt(currentSpreadIndex)
        val logicalIndices = if (spread != null) {
            spread.primaryPage.blockIndices + spread.secondaryPage?.blockIndices.orEmpty()
        } else {
            renderedBlockViews.keys.sorted()
        }
        val targetBlockIdx = logicalIndices.firstOrNull { idx ->
            val v = renderedBlockViews[idx]
            v != null && v.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO
        } ?: logicalIndices.firstOrNull { renderedBlockViews.containsKey(it) } ?: return
        focusBlockForAccessibility(targetBlockIdx)
    }

    fun focusBlockForAccessibility(blockIndex: Int) {
        val gen = ++a11yFocusGen
        rootView.post {
            if (a11yFocusGen != gen) return@post
            val view = renderedBlockViews[blockIndex] ?: return@post
            if (!view.isAttachedToWindow) return@post
            view.requestFocus()
            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
            view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }

    fun diagnosticSnapshot(): PaginatedDiagnosticSnapshot {
        val result = pagination
        val spread = result?.spreadAt(currentSpreadIndex)
        val (vw, vh) = resolveViewportSizePx()
        return PaginatedDiagnosticSnapshot(
            layoutMode = prefs.readerLayoutModeEnum.key,
            columnsPerSpread = result?.columnsPerSpread ?: 1,
            totalPages = result?.totalPages ?: 0,
            totalSpreads = result?.totalSpreads ?: 0,
            currentSpreadIndex = currentSpreadIndex,
            primaryPageNumber = (spread?.primaryPage?.pageIndex ?: 0) + 1,
            secondaryPageNumber = spread?.secondaryPage?.let { it.pageIndex + 1 },
            anchorBlockIndex = currentAnchorBlock,
            visibleBlockIndices = spread?.allBlockIndices ?: emptyList(),
            isRtl = callbacks.isRtl(),
            layoutInvalidationCount = layoutInvalidationCount,
            layoutKey = result?.layoutKey.orEmpty(),
            viewportWidthPx = vw,
            viewportHeightPx = vh,
            eInkModeEnabled = prefs.eInkModeEnabled,
            staticControlsVisible = staticControlsBar.visibility == View.VISIBLE,
            stationaryRedrawSkippedCount = stationaryRedrawSkippedCount,
            wholePageRedrawCount = wholePageRedrawCount,
        )
    }
}
