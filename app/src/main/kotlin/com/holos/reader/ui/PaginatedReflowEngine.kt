package com.holos.reader.ui

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.EpubNavigationHelper
import com.holos.reader.epub.ReaderBlock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Reading layout mode for reflowable EPUB/text chapters (#204).
 * Default is [SCROLL] to preserve existing scrolling reader behavior on upgrade.
 */
enum class ReaderLayoutMode(val key: String) {
    SCROLL("SCROLL"),
    PAGINATED("PAGINATED"),
    PAGINATED_ADAPTIVE("PAGINATED_ADAPTIVE");

    val isPaginated: Boolean
        get() = this != SCROLL

    companion object {
        fun fromKey(raw: String?): ReaderLayoutMode =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) } ?: SCROLL
    }
}

data class PaginationViewport(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val fontSizeSp: Float,
    val lineSpacingMult: Float,
    val sideMarginDp: Int,
    val paragraphMarginDp: Int,
    val layoutMode: ReaderLayoutMode,
    val isRtl: Boolean = false,
) {
    val widthDp: Float
        get() = if (density > 0f) widthPx / density else widthPx.toFloat()

    val heightDp: Float
        get() = if (density > 0f) heightPx / density else heightPx.toFloat()

    fun cacheKey(blockCount: Int, contentSignature: Int): String =
        "${widthPx}x${heightPx}@${(density * 100).roundToInt()}|f=${(fontSizeSp * 10).roundToInt()}" +
            "|ls=${(lineSpacingMult * 100).roundToInt()}|m=$sideMarginDp|pm=$paragraphMarginDp" +
            "|mode=${layoutMode.key}|rtl=$isRtl|n=$blockCount|sig=$contentSignature"
}

data class LayoutPage(
    val pageIndex: Int,
    val startBlockIndex: Int,
    val endBlockIndex: Int,
    val blockIndices: List<Int>,
    val estimatedHeightPx: Int,
) {
    fun containsBlock(blockIndex: Int): Boolean =
        blockIndex in startBlockIndex..endBlockIndex
}

data class LayoutSpread(
    val spreadIndex: Int,
    val primaryPage: LayoutPage,
    val secondaryPage: LayoutPage?,
    val isRtl: Boolean,
) {
    /** Visual left pane: earlier page in LTR, later page (or null on odd trailing spread) in RTL. */
    val visualLeftPage: LayoutPage?
        get() = if (isRtl) secondaryPage else primaryPage

    /** Visual right pane: later page (or null on odd trailing spread) in LTR, earlier page in RTL. */
    val visualRightPage: LayoutPage?
        get() = if (isRtl) primaryPage else secondaryPage

    val anchorBlockIndex: Int
        get() = primaryPage.startBlockIndex

    val startBlockIndex: Int
        get() = primaryPage.startBlockIndex

    val endBlockIndex: Int
        get() = secondaryPage?.endBlockIndex ?: primaryPage.endBlockIndex

    val allBlockIndices: List<Int>
        get() = if (secondaryPage == null) {
            primaryPage.blockIndices
        } else {
            primaryPage.blockIndices + secondaryPage.blockIndices
        }

    fun containsBlock(blockIndex: Int): Boolean =
        primaryPage.containsBlock(blockIndex) || (secondaryPage?.containsBlock(blockIndex) == true)
}

data class PaginationResult(
    val viewport: PaginationViewport,
    val columnsPerSpread: Int,
    val columnWidthPx: Int,
    val pages: List<LayoutPage>,
    val spreads: List<LayoutSpread>,
    val layoutKey: String,
) {
    val totalPages: Int get() = pages.size
    val totalSpreads: Int get() = spreads.size

    fun pageIndexForBlock(blockIndex: Int): Int {
        if (pages.isEmpty()) return 0
        val clamped = blockIndex.coerceAtLeast(0)
        val exact = pages.indexOfFirst { it.containsBlock(clamped) }
        if (exact >= 0) return exact
        return if (clamped < pages.first().startBlockIndex) 0 else pages.lastIndex
    }

    fun spreadIndexForBlock(blockIndex: Int): Int {
        if (spreads.isEmpty()) return 0
        val clamped = blockIndex.coerceAtLeast(0)
        val exact = spreads.indexOfFirst { it.containsBlock(clamped) }
        if (exact >= 0) return exact
        return if (clamped < spreads.first().startBlockIndex) 0 else spreads.lastIndex
    }

    fun spreadAt(spreadIndex: Int): LayoutSpread? =
        spreads.getOrNull(spreadIndex.coerceIn(0, (spreads.size - 1).coerceAtLeast(0)))
}

/**
 * Pure-Kotlin paginated reflow and adaptive two-page spread engine (#204).
 *
 * Guarantees:
 * - Deterministic page breaks that recompute when typography, viewport size, or orientation changes.
 * - Keep-with-next heading protection so headings are not stranded alone at the bottom of a page.
 * - Atomic image and table rows (never split mid-block; oversized blocks occupy their own page).
 * - Adaptive 1-page (narrow) vs 2-page spread (expanded >= 600dp) layout, handling odd page counts
 *   cleanly with an empty trailing pane.
 * - RTL progression ordering for spreads, tap zones, and navigation.
 * - Layout-page labels kept strictly separate from publisher EPUB print-page labels.
 */
object PaginatedReflowEngine {
    const val SPREAD_MIN_WIDTH_DP = 600f
    const val CENTER_GUTTER_DP = 24
    const val MIN_COLUMN_WIDTH_PX = 120
    const val MIN_PAGE_HEIGHT_PX = 120

    fun columnsForViewport(viewport: PaginationViewport): Int = when (viewport.layoutMode) {
        ReaderLayoutMode.SCROLL -> 1
        ReaderLayoutMode.PAGINATED -> 1
        ReaderLayoutMode.PAGINATED_ADAPTIVE -> if (viewport.widthDp >= SPREAD_MIN_WIDTH_DP) 2 else 1
    }

    fun columnWidthPx(viewport: PaginationViewport, columns: Int): Int {
        val density = viewport.density.coerceAtLeast(0.5f)
        val sidePadPx = (viewport.sideMarginDp * density).roundToInt()
        val gutterPx = if (columns > 1) (CENTER_GUTTER_DP * density).roundToInt() else 0
        val available = viewport.widthPx - (sidePadPx * 2) - gutterPx
        return (available / columns.coerceAtLeast(1)).coerceAtLeast(MIN_COLUMN_WIDTH_PX)
    }

    fun contentSignature(blocks: List<ReaderBlock>): Int {
        var h = blocks.size
        for (i in blocks.indices) {
            val b = blocks[i]
            h = 31 * h + b.type.ordinal
            h = 31 * h + b.text.length
            if (b.imageEntryPath != null) h = 31 * h + b.imageEntryPath.hashCode()
        }
        return h
    }

    fun isHeading(type: BlockType): Boolean =
        type == BlockType.HEADING_1 || type == BlockType.HEADING_2 || type == BlockType.HEADING_3

    /**
     * Pure-JVM deterministic height estimator used in unit tests and as a fallback when Android
     * text layout metrics are unavailable.
     */
    fun estimateBlockHeightPx(
        block: ReaderBlock,
        columnWidthPx: Int,
        viewport: PaginationViewport,
    ): Int {
        val density = viewport.density.coerceAtLeast(0.5f)
        val paraGapPx = (viewport.paragraphMarginDp * density * 2f).roundToInt().coerceAtLeast(4)
        val baseTextPx = viewport.fontSizeSp * density
        val lineHeightPx = (baseTextPx * viewport.lineSpacingMult.coerceIn(1.0f, 2.5f)).roundToInt().coerceAtLeast(12)

        return when (block.type) {
            BlockType.HR -> (16 * density).roundToInt() + paraGapPx
            BlockType.IMAGE -> {
                val maxImgHeight = (viewport.heightPx * 0.55f).roundToInt().coerceAtLeast((140 * density).roundToInt())
                maxImgHeight.coerceAtMost((240 * density).roundToInt()) + paraGapPx
            }
            BlockType.TABLE_ROW -> {
                val charsPerLine = max(12, (columnWidthPx / (baseTextPx * 0.52f)).toInt())
                val lines = max(1, ceil(block.text.length.coerceAtLeast(1) / charsPerLine.toDouble()).toInt())
                (lines * lineHeightPx) + (14 * density).roundToInt() + paraGapPx
            }
            BlockType.HEADING_1, BlockType.HEADING_2, BlockType.HEADING_3 -> {
                val scale = when (block.type) {
                    BlockType.HEADING_1 -> 1.35f
                    BlockType.HEADING_2 -> 1.2f
                    else -> 1.1f
                }
                val hTextPx = baseTextPx * scale
                val hLinePx = (hTextPx * viewport.lineSpacingMult).roundToInt().coerceAtLeast(14)
                val charsPerLine = max(8, (columnWidthPx / (hTextPx * 0.56f)).toInt())
                val lines = max(1, ceil(block.text.length.coerceAtLeast(1) / charsPerLine.toDouble()).toInt())
                (lines * hLinePx) + (18 * density).roundToInt() + paraGapPx
            }
            else -> {
                val charsPerLine = max(10, (columnWidthPx / (baseTextPx * 0.54f)).toInt())
                val explicitNewlines = block.text.count { it == '\n' }
                val wrappedLines = max(1, ceil(block.text.length.coerceAtLeast(1) / charsPerLine.toDouble()).toInt())
                ((wrappedLines + explicitNewlines) * lineHeightPx) + paraGapPx
            }
        }
    }

    fun paginate(
        blocks: List<ReaderBlock>,
        viewport: PaginationViewport,
        measureBlockHeightPx: (ReaderBlock, Int) -> Int = { blk, colW ->
            estimateBlockHeightPx(blk, colW, viewport)
        },
    ): PaginationResult {
        val columns = columnsForViewport(viewport)
        val colWidth = columnWidthPx(viewport, columns)
        val usableHeight = viewport.heightPx.coerceAtLeast(MIN_PAGE_HEIGHT_PX)
        val key = viewport.cacheKey(blocks.size, contentSignature(blocks))

        if (blocks.isEmpty()) {
            return PaginationResult(
                viewport = viewport,
                columnsPerSpread = columns,
                columnWidthPx = colWidth,
                pages = emptyList(),
                spreads = emptyList(),
                layoutKey = key,
            )
        }

        val heights = IntArray(blocks.size) { idx ->
            measureBlockHeightPx(blocks[idx], colWidth).coerceAtLeast(1)
        }

        val pages = ArrayList<LayoutPage>()
        var currentIndices = ArrayList<Int>()
        var currentHeight = 0

        fun flushPage() {
            if (currentIndices.isEmpty()) return
            pages += LayoutPage(
                pageIndex = pages.size,
                startBlockIndex = currentIndices.first(),
                endBlockIndex = currentIndices.last(),
                blockIndices = currentIndices.toList(),
                estimatedHeightPx = currentHeight,
            )
            currentIndices = ArrayList()
            currentHeight = 0
        }

        var i = 0
        while (i < blocks.size) {
            val blk = blocks[i]
            val h = heights[i]

            // Keep-with-next: if this is a heading and there is a following block, do not strand the
            // heading alone at the bottom of a non-empty page when heading + next block won't fit.
            if (isHeading(blk.type) && currentIndices.isNotEmpty() && i + 1 < blocks.size) {
                val combinedWithNext = h + heights[i + 1]
                if (currentHeight + combinedWithNext > usableHeight) {
                    flushPage()
                }
            }

            // Keep table header row with its first body row if non-empty page cannot fit both.
            if (blk.type == BlockType.TABLE_ROW && blk.isTableHeader &&
                currentIndices.isNotEmpty() && i + 1 < blocks.size &&
                blocks[i + 1].type == BlockType.TABLE_ROW
            ) {
                if (currentHeight + h + heights[i + 1] > usableHeight) {
                    flushPage()
                }
            }

            if (currentIndices.isNotEmpty() && currentHeight + h > usableHeight) {
                flushPage()
            }

            currentIndices += i
            currentHeight += h
            i++
        }
        flushPage()

        val spreads = ArrayList<LayoutSpread>()
        if (columns == 2) {
            var pIdx = 0
            while (pIdx < pages.size) {
                val primary = pages[pIdx]
                val secondary = pages.getOrNull(pIdx + 1)
                spreads += LayoutSpread(
                    spreadIndex = spreads.size,
                    primaryPage = primary,
                    secondaryPage = secondary,
                    isRtl = viewport.isRtl,
                )
                pIdx += 2
            }
        } else {
            for (page in pages) {
                spreads += LayoutSpread(
                    spreadIndex = spreads.size,
                    primaryPage = page,
                    secondaryPage = null,
                    isRtl = viewport.isRtl,
                )
            }
        }

        return PaginationResult(
            viewport = viewport,
            columnsPerSpread = columns,
            columnWidthPx = colWidth,
            pages = pages,
            spreads = spreads,
            layoutKey = key,
        )
    }

    /**
     * Resolves horizontal tap zones in paginated mode:
     * - Edge gutters (8%) are ignored to preserve system back gestures.
     * - Left third and right third turn pages, respecting [isRtl] progression.
     * - Center third toggles reader chrome.
     */
    fun classifyPaginatedTap(
        x: Float,
        y: Float,
        width: Int,
        height: Int,
        isRtl: Boolean,
        hasActiveSelection: Boolean = false,
    ): TapZoneAction {
        if (hasActiveSelection || width <= 0 || height <= 0) return TapZoneAction.NONE
        val nx = x / width.toFloat()
        if (nx < 0.08f || nx > 0.92f) return TapZoneAction.NONE
        return when {
            nx <= 0.32f -> if (isRtl) TapZoneAction.PAGE_DOWN else TapZoneAction.PAGE_UP
            nx >= 0.68f -> if (isRtl) TapZoneAction.PAGE_UP else TapZoneAction.PAGE_DOWN
            else -> TapZoneAction.TOGGLE_CHROME
        }
    }

    /**
     * Formats footer text and TalkBack description for paginated mode, keeping generated
     * layout-page numbers strictly separate from publisher EPUB print-page labels.
     */
    fun formatPaginatedFooter(
        result: PaginationResult,
        spreadIndex: Int,
        printIndicator: EpubNavigationHelper.PageIndicator?,
        timeLeftText: String?,
        en: Boolean,
    ): Pair<String, String> {
        val totalPages = result.totalPages.coerceAtLeast(1)
        val spread = result.spreadAt(spreadIndex)
        val p1 = (spread?.primaryPage?.pageIndex ?: 0) + 1
        val p2 = spread?.secondaryPage?.let { it.pageIndex + 1 }

        val layoutDisplay = if (p2 != null) {
            if (en) "Layout $p1–$p2 / $totalPages" else "Верстка $p1–$p2 / $totalPages"
        } else {
            if (en) "Layout $p1 / $totalPages" else "Верстка $p1 / $totalPages"
        }
        val layoutA11y = if (p2 != null) {
            if (en) "Layout pages $p1 to $p2 of $totalPages" else "Сторінки верстки $p1–$p2 з $totalPages"
        } else {
            if (en) "Layout page $p1 of $totalPages" else "Сторінка верстки $p1 з $totalPages"
        }

        val displayBase = if (printIndicator is EpubNavigationHelper.PageIndicator.Printed) {
            "${printIndicator.formatDisplay(en)}  ·  $layoutDisplay"
        } else {
            layoutDisplay
        }
        val a11yBase = if (printIndicator is EpubNavigationHelper.PageIndicator.Printed) {
            "${printIndicator.formatAccessibilityDescription(en)}. $layoutA11y"
        } else {
            layoutA11y
        }

        val suffix = timeLeftText?.takeIf { it.isNotBlank() }?.let { "  ·  $it" }.orEmpty()
        return (displayBase + suffix) to a11yBase
    }
}
