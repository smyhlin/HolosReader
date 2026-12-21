package com.holos.reader.ui

import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderSyncController
import com.holos.reader.remote.ReadingSyncCheckpoint
import com.holos.reader.remote.needsExplicitSingleVoice
import com.holos.reader.remote.needsFlashSrChoice

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.animation.ValueAnimator
import android.content.pm.ActivityInfo
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import kotlin.math.roundToInt
import android.os.Build
import android.text.Layout
import android.text.style.LeadingMarginSpan
import android.view.KeyEvent
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.ProgressBar
import android.graphics.Typeface
import android.view.animation.DecelerateInterpolator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.content.SharedPreferences
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import com.reader.chapterpull.core.ChapterPullConfig
import com.reader.chapterpull.core.ChapterPullPalette
import com.reader.chapterpull.core.ChapterPullStrings
import com.reader.chapterpull.core.ChapterPullStyle
import com.reader.chapterpull.core.ChapterTarget
import com.reader.chapterpull.core.PullDirection
import com.reader.chapterpull.view.ChapterPullLayout
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.AnnotationExporter
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationSelection
import com.holos.reader.epub.AnnotationStyle
import com.holos.reader.epub.ResolvedChapterAnnotation
import com.holos.reader.epub.ChapterAnnotationResolver
import com.holos.reader.epub.ChapterAnnotationState
import com.holos.reader.epub.LocatorNavigationPlan
import com.holos.reader.epub.LocatorNavigationPlanner
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.SpineItem
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.EpubSession
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.holos.reader.epub.EpubNavigationHelper
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.LandmarkEntry
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.PrintPageEntry
import com.holos.reader.epub.ReaderAccessibilitySemantics
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpanStyle
import com.holos.reader.epub.TocEntry
import android.provider.OpenableColumns
import com.holos.reader.tts.CustomVoiceLoader
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.util.BitmapDecode
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.tts.internalPreviewAudio
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Flagship virtualized EPUB 3 Reader matching the user's minimalist Light/Dark screenshots:
 * - Virtualized ListView (ViewHolder recycling) — smooth 60fps even on 6,000+ chapter web novels
 * - Full EPUB 3 rich spans (bold, italic, underline, strike, code, sup/sub), tables, lists,
 *   footnotes, blockquotes, and async LRU-cached inline illustrations (tap to zoom!)
 * - Floating pill mini-player above bottom bar + expandable Lyrics-style Audio Bottom Sheet
 * - Instant SQLite-backed searchable TOC across 6,000+ chapters + bookmarks
 */
class ReaderActivity : Activity(), TtsPlaybackController.Listener {

    private lateinit var db: BookDatabase
    private lateinit var prefs: ReaderPreferences
    private lateinit var controller: TtsPlaybackController
    @Volatile
    private var activeTtsOwnershipGen: Long = 0L
    @Volatile
    private var activeOverlayOwnershipGen: Long = 0L
    private lateinit var audioSheet: AudioSheetController
    private lateinit var tocSheet: TocSheetController
    private val autoScrollHandler = Handler(Looper.getMainLooper())
    private val readerUiHandler = Handler(Looper.getMainLooper())
    private var quickTypographyWrite = false
    private val chapterAutoPlayGate = com.holos.reader.tts.ChapterAutoPlayGate()
    private var delayedChapterPlayback: Runnable? = null
    private var chapterTone: android.media.ToneGenerator? = null
    private var remainingChapterChars = LongArray(0)
    private val blocksRelayoutRunnable = Runnable {
        if (::blocksAdapter.isInitialized) blocksAdapter.notifyDataSetChanged()
    }

    /** Font and line-spacing live drags rebind at most ~30 times a second instead of once per pixel. */
    private fun scheduleBlocksRelayout() {
        if (!readerUiHandler.hasCallbacks(blocksRelayoutRunnable)) {
            readerUiHandler.postDelayed(blocksRelayoutRunnable, 32L)
        }
    }

    private inline fun writeQuickTypography(write: () -> Unit) {
        quickTypographyWrite = true
        try {
            write()
        } finally {
            quickTypographyWrite = false
        }
    }

    private lateinit var paginatedController: PaginatedReaderController
    private var lastHardwareKeyAcceptedMs: Long = 0L
    private var scrollStationaryRedrawSkippedCount: Int = 0

    private fun isPaginatedModeActive(): Boolean =
        ::prefs.isInitialized && prefs.readerLayoutModeEnum.isPaginated

    // A fixed-layout chapter can temporarily hide reflow even with pagination selected.
    private val visiblePagination: PaginatedReaderController?
        get() = if (::paginatedController.isInitialized && paginatedController.rootView.visibility == View.VISIBLE) {
            paginatedController
        } else null

    private fun isScrollingSurfaceVisible(): Boolean =
        ::chapterPullLayout.isInitialized &&
            chapterPullLayout.visibility == View.VISIBLE &&
            !isPaginatedModeActive() &&
            !(::fixedLayoutController.isInitialized && fixedLayoutController.isFixedLayoutActive)

    private fun stopAutoScrollSilently() {
        autoScrolling = false
        autoScrollHandler.removeCallbacksAndMessages(null)
    }

    private fun syncLayoutModeVisibility() {
        if (!::paginatedController.isInitialized || !::chapterPullLayout.isInitialized) return
        if (::fixedLayoutController.isInitialized && fixedLayoutController.isFixedLayoutActive) {
            stopAutoScrollSilently()
            chapterPullLayout.visibility = View.GONE
            paginatedController.rootView.visibility = View.GONE
            return
        }
        val paginated = isPaginatedModeActive()
        val wasPaginated = paginatedController.rootView.visibility == View.VISIBLE
        val anchor = currentAnchorBlock()
        if (paginated) {
            stopAutoScrollSilently()
            chapterPullLayout.visibility = View.GONE
            paginatedController.rootView.visibility = View.VISIBLE
            paginatedController.syncStaticControlsVisibility()
            if (!wasPaginated || paginatedController.currentResult() == null) {
                paginatedController.recomputePagination(currentBlocks, anchor, force = true)
            } else {
                paginatedController.recomputePagination(currentBlocks, anchor, force = false)
            }
        } else {
            paginatedController.rootView.visibility = View.GONE
            chapterPullLayout.visibility = View.VISIBLE
            if (wasPaginated && currentBlocks.isNotEmpty()) {
                val target = anchor.coerceIn(0, currentBlocks.lastIndex)
                viewportBlockIndex = target
                suppressViewportScroll = true
                blocksListView.setSelectionFromTop(target, -blocksListView.paddingTop)
                blocksListView.post { suppressViewportScroll = false }
                updatePageFooter(target, blocksListView.childCount.coerceAtLeast(1))
            }
        }
    }

    private fun commitBlocksRelayout() {
        readerUiHandler.removeCallbacks(blocksRelayoutRunnable)
        if (::blocksAdapter.isInitialized) blocksAdapter.notifyDataSetChanged()
        if (::paginatedController.isInitialized && isPaginatedModeActive()) {
            paginatedController.invalidateLayout(currentAnchorBlock())
        }
        if (::prefs.isInitialized && prefs.hapticFeedback && ::blocksListView.isInitialized) {
            blocksListView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
    }
    private var autoScrolling = false
    private val sessionTracker = com.holos.reader.tts.ReadingSessionTracker()
    @Volatile
    private var contentCommitted = false
    private var pulseBlockIndex: Int = -1
    private var pulseUntilMs: Long = 0L
    private var viewportBlockIndex: Int = 0
    private val readingSyncCheckpoint = ReadingSyncCheckpoint()
    private var suppressViewportScroll = false
    private val pendingBlockAnchor = PendingBlockAnchorState()
    private var pendingAnchorCheckPosted = false

    private fun schedulePendingBlockAnchorCheck(expectedGen: Long) {
        if (pendingAnchorCheckPosted || !::blocksListView.isInitialized) return
        pendingAnchorCheckPosted = true
        blocksListView.post {
            pendingAnchorCheckPosted = false
            if (isFinishing || isDestroyed) {
                pendingBlockAnchor.cancelForUserGesture()
                suppressViewportScroll = false
                return@post
            }
            val activeGen = chapterLoadGen.get()
            if (expectedGen != activeGen) {
                pendingBlockAnchor.cancelForNewChapter(activeGen)
                if (pendingBlockAnchor.current == null) suppressViewportScroll = false
                return@post
            }
            when (val res = pendingBlockAnchor.evaluate(
                activeChapterGen = activeGen,
                firstVisiblePosition = blocksListView.firstVisiblePosition,
                lastVisiblePosition = blocksListView.lastVisiblePosition,
                childCount = blocksListView.childCount,
                adapterCount = blocksAdapter.count,
                viewportHeight = blocksListView.height,
                canScrollDown = blocksListView.canScrollList(1),
            )) {
                is PendingBlockAnchorState.Resolution.Reapply -> {
                    suppressViewportScroll = true
                    blocksListView.setSelectionFromTop(res.blockIndex, res.topOffsetPx)
                    schedulePendingBlockAnchorCheck(activeGen)
                }
                PendingBlockAnchorState.Resolution.Realized,
                PendingBlockAnchorState.Resolution.Exhausted,
                PendingBlockAnchorState.Resolution.None -> {
                    if (pendingBlockAnchor.current == null) {
                        suppressViewportScroll = false
                    }
                }
            }
        }
    }
    private lateinit var lightThemeBar: LinearLayout
    private lateinit var brightnessSlider: PillSliderView
    private lateinit var themeCardsRow: LinearLayout
    private lateinit var lightColorLabelTv: TextView
    private lateinit var quickFontBar: LinearLayout
    private lateinit var quickFontSlider: PillSliderView
    private lateinit var quickMarginSlider: PillSliderView
    private lateinit var quickLineSlider: PillSliderView
    private lateinit var moreSettingsRow: LinearLayout
    private lateinit var moreSettingsIcon: ImageView
    private lateinit var moreSettingsTv: TextView
    private lateinit var bottomSunBtn: ImageView
    private lateinit var bottomFontBtn: TextView
    private val livePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "reading_time_tracking_enabled" || key == "reading_inactivity_timeout_sec" || key == null) {
            syncReadingTimePolicy()
        }
        runOnUiThread {
            if (::frameRoot.isInitialized && !isFinishing && !isDestroyed) {
                applyTheme()
                if (key == "font_sp" || key == null) {
                    bookPageMapGeneration++
                    pageMapHandler.removeCallbacks(rebuildPageMap)
                    pageMapHandler.postDelayed(rebuildPageMap, 150L)
                }
            }
        }
    }

    private val bgExecutor = Executors.newFixedThreadPool(2)

    private var book: BookRecord? = null
    private var epubSession: EpubSession? = null
    private var activeSearchHit: Triple<Int, Int, IntRange>? = null
    private val chapterAnnotationsState = ChapterAnnotationState()

    private data class InlineSelectionSession(
        val book: BookRecord,
        val spineIndex: Int,
        val blockPosition: Int,
        val block: ReaderBlock,
        val target: AnnotationsDialog.CapturedNoteTarget,
        var startOffset: Int,
        var endOffset: Int,
        var activeStyle: AnnotationStyle,
        var activeColor: AnnotationColor,
        var existingAnnotation: BookAnnotation?,
        var viewRef: HighlightTextView?,
    )

    private lateinit var readerFrameRoot: FrameLayout
    private lateinit var selectionToolbar: ReaderSelectionToolbar
    private var inlineSelection: InlineSelectionSession? = null
    private var lastHighlightStyle: AnnotationStyle = AnnotationStyle.HIGHLIGHT
    private var lastHighlightColor: AnnotationColor = AnnotationColor.YELLOW
    private val annotationRefreshGen = java.util.concurrent.atomic.AtomicLong(0L)
    private var lastTapX: Float = -1f
    private var lastTapY: Float = -1f
    private var hasValidTouchTap: Boolean = false
    private fun setActiveReaderTheme(t: ReaderTheme) {
        if (prefs.readerThemeFollowsLibrary) {
            prefs.theme = t
        } else {
            prefs.readerCustomPaletteEnabled = false
            prefs.readerThemeOverride = t
        }
    }
    private fun handleReaderTap() {
        sessionTracker.recordUserActivity()
        val useTouch = hasValidTouchTap
        val tx = lastTapX
        val ty = lastTapY
        hasValidTouchTap = false
        lastTapX = -1f
        lastTapY = -1f
        if (!useTouch || !prefs.tapZoneScrollEnabled) {
            toggleChromeVisibility()
            return
        }
        val vw = (blocksListView.width - blocksListView.paddingLeft - blocksListView.paddingRight).coerceAtLeast(1)
        val vh = (blocksListView.height - blocksListView.paddingTop - blocksListView.paddingBottom).coerceAtLeast(1)
        val lx = (tx - blocksListView.paddingLeft).coerceIn(0f, vw.toFloat())
        val ly = (ty - blocksListView.paddingTop).coerceIn(0f, vh.toFloat())
        val action = TapZoneScrollPolicy.classify(true, lx, ly, vw, vh)
        when (action) {
            TapZoneAction.PAGE_UP, TapZoneAction.PAGE_DOWN -> {
                val delta = TapZoneScrollPolicy.scrollDeltaPx(vh, action)
                val dur = if (prefs.shouldReduceMotion(this)) 0 else 180
                blocksListView.smoothScrollBy(delta, dur)
            }
            TapZoneAction.TOGGLE_CHROME -> toggleChromeVisibility()
            TapZoneAction.NONE -> {}
        }
    }
    private fun navigateWithLocator(locatorJson: String?, fallbackSpine: Int, fallbackBlock: Int, fallbackQuote: String?) {
        val b = book ?: return
        val spine = db.getAllSpineHrefs(b.id).mapIndexed { idx, href -> SpineItem(idx, "s$idx", href, "application/xhtml+xml") }
        val res = LocatorNavigationPlanner.plan(
            locatorJson = locatorJson,
            fallbackSpine = fallbackSpine,
            fallbackBlock = fallbackBlock,
            fallbackQuote = fallbackQuote,
            bookId = b.id,
            contentSha256 = b.contentSha256,
            spine = spine,
        ) { idx ->
            if (idx == chapterIndex && currentBlocks.isNotEmpty()) currentBlocks
            else epubSession?.borrowZip { zip ->
                EpubStreamingParser.parseChapterWithAnchors(zip, spine[idx]).takeUnless { it.missingResource }?.blocks
            } ?: emptyList()
        }
        when (res) {
            is LocatorNavigationPlan.Navigate -> {
                res.highlightRange?.let { activeSearchHit = Triple(res.spineIndex, res.blockIndex, it) }
                navigateWithHistory(res.spineIndex, targetBlock = res.blockIndex, targetExcerpt = res.quoteHint, offerReturnChip = true)
            }
            is LocatorNavigationPlan.Unplaced -> {
                val msg = if (res.ambiguous) {
                    tr(
                        "Знайдено кілька однакових збігів у цьому виданні; поточну позицію збережено.",
                        "Multiple matching passages in this edition; current position kept.",
                    )
                } else {
                    tr(
                        "Точну позицію не знайдено у цьому виданні; поточну позицію збережено.",
                        "Passage not found in this edition; current position kept.",
                    )
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
    private fun refreshChapterAnnotations() {
        val b = book
        if (b == null) {
            chapterAnnotationsState.clear()
            return
        }
        val targetBookId = b.id
        val targetSha = b.contentSha256
        val targetSpine = chapterIndex
        val blocksSnapshot = currentBlocks
        val expectedChapterGen = chapterLoadGen.get()
        val refreshGen = annotationRefreshGen.incrementAndGet()
        bgExecutor.execute {
            val spine = db.getAllSpineHrefs(targetBookId).mapIndexed { i, h ->
                SpineItem(i, "s$i", h, "application/xhtml+xml")
            }
            val allAnns = db.listAnnotations(targetBookId)
            val resolved = ChapterAnnotationResolver.resolveForChapter(
                bookId = targetBookId,
                contentSha256 = targetSha,
                spine = spine,
                targetSpineIndex = targetSpine,
                blocks = blocksSnapshot,
                allBookAnnotations = allAnns,
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val committed = chapterAnnotationsState.tryCommit(
                    bookId = targetBookId,
                    spineIndex = targetSpine,
                    chapterGen = expectedChapterGen,
                    expectedChapterGen = chapterLoadGen.get(),
                    refreshGen = refreshGen,
                    expectedRefreshGen = annotationRefreshGen.get(),
                    resolved = resolved,
                )
                if (committed) {
                    if (::blocksAdapter.isInitialized) blocksAdapter.notifyDataSetChanged()
                    if (::paginatedController.isInitialized) paginatedController.refreshVisibleBlocksInPlace()
                }
            }
        }
    }
    private var coverBitmap: Bitmap? = null
    private var chapterIndex: Int = 0
    private val localDictionaryEngine: com.holos.reader.dictionary.LocalDictionaryEngine by lazy {
        com.holos.reader.dictionary.LocalDictionaryEngine.loadDefault(this)
    }
    private var currentChapterSpine: List<SpineItem> = emptyList()
    private var currentChapterIsLinear = true
    private var nextLinearChapterIndex: Int? = null
    private var previousLinearChapterIndex: Int? = null
    private var chapterLoadPending = false
    internal val chapterCommitCount = java.util.concurrent.atomic.AtomicInteger(0)
    internal val playbackStartCount = java.util.concurrent.atomic.AtomicInteger(0)
    private lateinit var chapterPullLayout: ChapterPullLayout
    private var isUiVisible: Boolean = false
    private lateinit var followAudioChip: TextView
    private var followAudio = true
    private lateinit var returnNavChip: TextView
    private var showReturnNavChip = false
    private var epubMeta: com.holos.reader.epub.ParsedEpubMeta? = null
    private var epubPageList: List<PrintPageEntry> = emptyList()
    private var epubLandmarks: List<LandmarkEntry> = emptyList()
    private var epubSpine: List<SpineItem> = emptyList()
    private var topMenuBtn: View? = null
    private var currentChapterAnchors: Map<String, Int> = emptyMap()
    private lateinit var bottomDock: LinearLayout
    private lateinit var warmTintView: View
    private lateinit var readerBgImageView: ImageView
    private lateinit var readerBgDimView: View
    private var chapterTitle: String = ""
    private var currentBlocks: List<ReaderBlock> = emptyList()
    private var currentAnchorToBlock: Map<String, Int> = emptyMap()
    private var currentAnchorRanges: Map<String, com.holos.reader.epub.AnchorTextRange> = emptyMap()
    private lateinit var mediaOverlayController: com.holos.reader.tts.MediaOverlayPlaybackController
    private lateinit var sleepAndLoopCoordinator: com.holos.reader.tts.ReaderSleepAndLoopCoordinator
    @Volatile private var mediaOverlayPackageInfo: com.holos.reader.epub.MediaOverlayPackageInfo? = null
    private var currentChapterOverlay: com.holos.reader.epub.MediaOverlayDocument? = null
    private var lastOverlayFallback: com.holos.reader.tts.MediaOverlayFallbackEvent? = null
    private var footnoteReturnBlockIndex: Int? = null
    @Volatile internal var activeInlineNoteDialog: AlertDialog? = null
    @Volatile internal var activeMeteredPcmConsentDialog: AlertDialog? = null
    @Volatile internal var galleryImageLoaderForTest: ((entryPath: String, maxWidthPx: Int, defaultLoader: () -> Bitmap?) -> Bitmap?)? = null
    internal val galleryDecodeCommitCountForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private var chapterTimeline = com.holos.reader.tts.ChapterTimeline(emptyList())
    private var activeBlockIndex: Int = -1
    // R791: Pending anchor captured when a background sleep timer expires before viewport sync.
    private var pendingBackgroundSleepAnchor: Triple<String, Int, Int>? = null
    // R787: Book/chapter-scoped paused restart target preserved across paused speed/voice edits.
    private var pendingPausedRestartAnchor: Triple<String, Int, Int>? = null
    private var activeWordStart: Int = -1
    private var activeWordEnd: Int = -1
    private var activeWordAlpha: Float = 1f
    private var wordAnimator: ValueAnimator? = null
    private var chromeVisible: Boolean = true
    private val chapterLoadGen = AtomicLong(0L)
    private var chapterStartPages: IntArray = intArrayOf(0, 1)
    private var totalBookPages: Int = 1
    private var bookPageMapGeneration = 0L
    private val pageMapHandler = Handler(Looper.getMainLooper())
    private val rebuildPageMap = Runnable {
        val loadedBook = book
        val session = epubSession
        if (loadedBook != null && session != null && !isFinishing && !isDestroyed) {
            computeBookPageMap(loadedBook, session)
        }
    }
    private var currentChapterPage: Int = 1
    private var currentChapterTotalPages: Int = 1
    private var pendingScrollFraction: Float? = null

    // Views
    private lateinit var frameRoot: FrameLayout
    private lateinit var readerCanvas: LinearLayout
    private lateinit var topOverlayBar: LinearLayout
    private lateinit var topBookmarkBtn: ImageView
    private lateinit var subtleHeaderTv: TextView
    private lateinit var typographyNoticeTv: TextView
    private var currentChapterWritingMode = com.holos.reader.epub.WritingModeHint.HORIZONTAL_TB
    private var currentCssDiagnostics = com.holos.reader.epub.CssStyleDiagnostics()
    private var currentTypographyNotice: com.holos.reader.epub.ReaderTypographyNotice.Notice? = null
    private var typographyNoticeDismissedForBook: Boolean = false
    private lateinit var blocksListView: ListView
    private lateinit var blocksAdapter: BlocksAdapter
    private lateinit var readingRulerOverlay: ReadingRulerOverlayView
    private lateinit var readingRulerHandle: ReadingRulerHandleView
    private lateinit var chapterPullAreaView: FrameLayout
    internal lateinit var fixedLayoutController: FixedLayoutReaderController
    private lateinit var scrubberPreviewList: ListView
    private lateinit var scrubberPreviewStatus: TextView
    private lateinit var scrubberPreviewAdapter: BlocksAdapter
    private val scrubberPreview = BookScrubberPreview()
    private var scrubberChapter: Pair<Int, List<ReaderBlock>>? = null
    private val scrubberChapterTitles = HashMap<Int, String>()
    private var scrubberPreviewLoading = false
    private var scrubberOriginTop = 0
    private val drawScrubberPreview = Runnable { renderScrubberPreview() }
    private lateinit var footerRow: LinearLayout
    private lateinit var fullscreenStatusTv: TextView
    private lateinit var footerCounterTv: TextView
    private var statusReceiverRegistered: Boolean = false
    private var lastBatteryPercent: Int? = null
    private var lastBatteryCharging: Boolean = false
    private val fullscreenStatusReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                updateBatteryFromIntent(intent)
            }
            updateFullscreenStatusOverlay()
        }
    }
    private lateinit var chapterProgressBar: ProgressBar

    // Floating Pill Mini-Player
    private lateinit var miniPlayerPill: LinearLayout
    private lateinit var miniCoverImg: ImageView
    private lateinit var miniTitleTv: TextView
    private lateinit var miniChapterTv: TextView
    private lateinit var miniPlayBtn: ImageView

    // Bottom Minimalist Icon Bar + Compact Book-Wide Scrubber Popup
    private lateinit var bottomIconBar: LinearLayout
    private lateinit var bottomScrubberBtn: ImageView
    private lateinit var bookScrubberBar: LinearLayout
    private lateinit var scrubberCounterTv: TextView
    private lateinit var bookScrubberView: BookScrubberView
    private lateinit var scrubUndoBtn: ImageView
    private lateinit var scrubRedoBtn: ImageView
    private val navigationHistory = ReaderNavigationHistory()

    private val dp get() = resources.displayMetrics.density
    private fun d(v: Int): Int = (v * dp).toInt()
    private fun tr(uk: String, en: String): String = AppStrings.t(this, uk, en)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback {
                if (!handleBackOverlay()) {
                    finish()
                }
            }
            backInvokedCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb,
            )
        }
        db = BookDatabase(this)
        prefs = ReaderPreferences(this)
        applicationContext.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(livePrefsListener)
        mediaOverlayController = com.holos.reader.tts.MediaOverlayPlaybackController(this).also { mo ->
            mo.setListener(mediaOverlayListener)
        }
        controller = TtsPlaybackController(this).also {
            it.listener = this
        }

        val bookId = intent.getStringExtra(EXTRA_BOOK_ID)
        val loaded = bookId?.let { db.getBookForReader(it) }
        if (loaded == null) {
            Toast.makeText(this, tr("Книгу не знайдено", "Book not found"), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        book = loaded
        epubSession = try {
            EpubSession(db.getBookFile(loaded))
        } catch (e: Exception) {
            Toast.makeText(this, tr("Помилка відкриття EPUB: ${e.message}", "Failed to open EPUB: ${e.message}"), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        contentCommitted = false
        val restoreSameBookState = shouldRestoreSavedReaderState(
            hasSavedState = savedInstanceState != null,
            savedBookId = savedInstanceState?.getString(STATE_BOOK_ID),
            loadedBookId = loaded.id,
        )
        val restoredCh = if (restoreSameBookState) {
            savedInstanceState!!.getInt(STATE_CHAPTER_IDX, loaded.lastChapterIndex)
        } else {
            loaded.lastChapterIndex
        }
        val restoredBlock = if (restoreSameBookState) {
            savedInstanceState!!.getInt(STATE_BLOCK_IDX, loaded.lastBlockIndex)
        } else {
            loaded.lastBlockIndex
        }
        chapterIndex = restoredCh.coerceIn(0, (loaded.chapterCount - 1).coerceAtLeast(0))
        if (restoreSameBookState) {
            val backChapters = savedInstanceState!!.getIntArray(STATE_NAV_BACK_CHAPTERS)
            val backBlocks = savedInstanceState.getIntArray(STATE_NAV_BACK_BLOCKS)
            if (backChapters != null && backBlocks != null && backChapters.size == backBlocks.size && backChapters.isNotEmpty()) {
                val entries = backChapters.indices.map { i -> backChapters[i] to backBlocks[i] }
                navigationHistory.restoreBack(entries)
                showReturnNavChip = savedInstanceState.getBoolean(STATE_SHOW_RETURN_CHIP, false)
            }
        }

        pendingNarrationExportKey = savedInstanceState?.getString(STATE_PENDING_NARRATION_EXPORT_KEY)
        pendingLocalVoiceImportTarget = savedInstanceState?.getString(STATE_PENDING_LOCAL_VOICE_IMPORT_TARGET)
        buildUi()
        savedInstanceState?.getString(STATE_PENDING_PRIVATE_VOICE_PICKER)?.let {
            if (::audioSheet.isInitialized) audioSheet.restorePendingPrivateVoicePickerState(it)
        }
        applyTheme()
        val chapterCount = loaded.chapterCount.coerceAtLeast(1)
        chapterStartPages = IntArray(chapterCount + 1) { it }
        totalBookPages = chapterCount
        computeBookPageMap(loaded, epubSession!!)
        loadChapter(chapterIndex, scrollToBlock = restoredBlock, autoPlay = false)
        bgExecutor.execute {
            val navMeta = runCatching {
                epubSession?.borrowZip { z -> EpubStreamingParser.parsePackage(z, loaded.title) }
            }.getOrNull()
            if (navMeta != null) runOnUiThread {
                if (isFinishing || isDestroyed || book?.id != loaded.id) return@runOnUiThread
                epubMeta = navMeta
                epubPageList = navMeta.pageList
                epubLandmarks = navMeta.landmarks
                epubSpine = navMeta.spine
                if (::tocSheet.isInitialized) {
                    tocSheet.updatePublicationNavigation(epubPageList, epubLandmarks, epubSpine)
                }
                if (::fixedLayoutController.isInitialized) {
                    fixedLayoutController.onMetadataLoaded(navMeta)
                }
                if (contentCommitted) {
                    updatePageFooter(viewportBlockIndex, blocksListView.childCount.coerceAtLeast(1))
                }
            }
            val bitmap = db.getCoverFile(loaded)?.let { BitmapDecode.decodeFileBounded(it.absolutePath, 720) }
            if (bitmap != null) runOnUiThread {
                if (isFinishing || isDestroyed || book?.id != loaded.id) return@runOnUiThread
                coverBitmap = bitmap
                miniCoverImg.setImageBitmap(bitmap)
            }
        }
    }

    private var syncNetworkCallback: Any? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val incomingBookId = intent.getStringExtra(EXTRA_BOOK_ID)
        when (resolveReaderNewIntentAction(book?.id, incomingBookId)) {
            NewIntentBookAction.KEEP_CURRENT -> {
                setIntent(intent)
                handleRemoteSaveNotificationIntent(intent)
            }
            NewIntentBookAction.SWITCH_BOOK -> {
                val targetId = incomingBookId?.trim().orEmpty()
                if (db.getBookForReader(targetId) == null) {
                    Toast.makeText(this, tr("Книгу не знайдено", "Book not found"), Toast.LENGTH_SHORT).show()
                    return
                }
                pendingBackgroundSleepAnchor = null
        pendingPausedRestartAnchor = null
        finishScrubberPreview()
                saveProgress(event = com.holos.reader.tts.ProgressEvent.CHECKPOINT)
                setIntent(intent)
                recreate()
            }
        }
    }


    private var handledRemoteSaveNotificationOpId: String? = null

    private fun handleRemoteSaveNotificationIntent(targetIntent: Intent?) {
        val opId = targetIntent?.getStringExtra(com.holos.reader.remote.RemoteSaveService.EXTRA_OPERATION_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        if (handledRemoteSaveNotificationOpId == opId) return
        val status = com.holos.reader.remote.RemoteSaveService.status ?: return
        if (status.operationId != opId || status.running || status.resultPresented) {
            handledRemoteSaveNotificationOpId = opId
            return
        }
        val currentBookId = book?.id ?: return
        if (status.bookId != currentBookId) return
        if (status.chapterIndex == chapterIndex) {
            handledRemoteSaveNotificationOpId = opId
            if (::audioSheet.isInitialized) audioSheet.onActivityResumed()
            return
        }
        if (status.terminal == com.holos.reader.remote.RemoteSaveTerminal.FAILED ||
            status.terminal == com.holos.reader.remote.RemoteSaveTerminal.TIMED_OUT
        ) {
            handledRemoteSaveNotificationOpId = opId
            com.holos.reader.remote.RemoteSaveService.markResultPresented(opId)
            val failedChapter = status.chapterIndex
            val title = tr(
                "Не вдалося зберегти аудіо: ${status.title}",
                "Could not save audio: ${status.title}",
            )
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
                    .setTitle(title)
                    .setMessage(status.message)
                    .setPositiveButton(tr("Відкрити розділ", "Open chapter")) { _, _ ->
                        loadChapter(failedChapter, scrollToBlock = 0, autoPlay = false)
                    }
                    .setNegativeButton(tr("Закрити", "Dismiss"), null),
                prefs.effectiveReaderTheme,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        isUiVisible = true
        syncNetworkCallback = ReaderSyncController.registerNetworkRetryCallback(this)
        registerFullscreenStatusReceiver()
        if (contentCommitted && ::blocksListView.isInitialized && ::blocksAdapter.isInitialized) {
            blocksAdapter.notifyDataSetChanged()
            updateBookmarkIcon()
            val pendingSleep = pendingBackgroundSleepAnchor
            if (pendingSleep != null && pendingSleep.first == book?.id && pendingSleep.second == chapterIndex && pendingSleep.third in currentBlocks.indices) {
                pendingBackgroundSleepAnchor = null
                activeBlockIndex = pendingSleep.third
                viewportBlockIndex = pendingSleep.third
                if (followAudio) {
                    visiblePagination?.goToBlock(pendingSleep.third)
                        ?: blocksListView.setSelectionFromTop(pendingSleep.third, blocksListView.height / 3)
                }
            } else if (controller.isPlaying && followAudio && activeBlockIndex in currentBlocks.indices) {
                visiblePagination?.goToBlock(activeBlockIndex)
                    ?: blocksListView.setSelectionFromTop(activeBlockIndex, blocksListView.height / 3)
            }
            if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                val overlayActive = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying
                audioSheet.updateState(
                    activeBlockIndex,
                    overlayActive || controller.isPlaying,
                    if (overlayActive) mediaOverlayController.isPaused else controller.isPaused,
                )
            }
        }
    }

    private fun syncReadingTimePolicy() {
        sessionTracker.setInactivityTimeoutMs(prefs.readingInactivityTimeoutSec * 1000L)
        val drained = sessionTracker.setTrackingEnabledDelta(prefs.readingTimeTrackingEnabled)
        val b = book
        if (!drained.isEmpty && b != null) {
            db.recordReadingTime(
                bookId = b.id,
                addSeconds = drained.totalSeconds,
                addReadingSeconds = drained.readingSeconds,
                addListeningSeconds = drained.listeningSeconds,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        ReaderSyncController.retryPendingIfOnline(this)
        isUiVisible = true
        syncReadingTimePolicy()
        sessionTracker.setForeground(true)
        sessionTracker.recordUserActivity()
        if (::frameRoot.isInitialized) {
            applyTheme()
        }
        if (::audioSheet.isInitialized) {
            audioSheet.onActivityResumed()
        }
        // R726: Catch up any remote annotation changes applied while stopped or in background.
        if (book != null && currentBlocks.isNotEmpty()) {
            refreshChapterAnnotations()
            if (isPaginatedModeActive() && ::paginatedController.isInitialized) {
                paginatedController.refreshVisibleBlocksInPlace()
            } else if (::blocksAdapter.isInitialized) {
                blocksAdapter.notifyDataSetChanged()
            }
        }
        // R742: Reconcile Follow audio highlight/position when returning from background.
        if (activeBlockIndex >= 0 && activeBlockIndex < currentBlocks.size) {
            if (isPaginatedModeActive() && ::paginatedController.isInitialized) {
                paginatedController.refreshActiveBlockHighlight(activeBlockIndex, activeBlockIndex, isWordTick = false)
            } else if (::blocksAdapter.isInitialized) {
                blocksAdapter.notifyDataSetChanged()
            }
        }
        handleRemoteSaveNotificationIntent(intent)
    }

    override fun onPause() {
        finishScrubberPreview()
        sessionTracker.setForeground(false)
        saveProgress(event = com.holos.reader.tts.ProgressEvent.CHECKPOINT)
        super.onPause()
    }

    override fun onStop() {
        isUiVisible = false
        unregisterFullscreenStatusReceiver()
        ReaderSyncController.unregisterNetworkRetryCallback(syncNetworkCallback)
        syncNetworkCallback = null
        wordAnimator?.cancel()
        wordAnimator = null
        saveProgress(event = com.holos.reader.tts.ProgressEvent.CHECKPOINT)
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::paginatedController.isInitialized && isPaginatedModeActive()) {
            val anchor = currentAnchorBlock()
            paginatedController.rootView.post {
                if (!isFinishing && !isDestroyed && isPaginatedModeActive()) {
                    paginatedController.invalidateLayout(anchor)
                }
            }
        }
        if (::fixedLayoutController.isInitialized) {
            fixedLayoutController.onConfigurationChanged(newConfig)
        }
    }

    private fun isAudioActivelyPlaying(): Boolean =
        com.holos.reader.tts.ReaderNarrationOwnerPolicy.isActivelyPlaying(
            isTtsPlaying = ::controller.isInitialized && controller.isPlaying,
            isTtsPaused = ::controller.isInitialized && controller.isPaused,
            isMediaOverlayPlaying = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying,
            isMediaOverlayPaused = ::mediaOverlayController.isInitialized && mediaOverlayController.isPaused,
        )

    private fun hasActiveNarrationSession(): Boolean =
        com.holos.reader.tts.ReaderNarrationOwnerPolicy.isSessionActive(
            isTtsPlaying = ::controller.isInitialized && controller.isPlaying,
            isTtsPaused = ::controller.isInitialized && controller.isPaused,
            isMediaOverlayPlaying = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying,
            isMediaOverlayPaused = ::mediaOverlayController.isInitialized && mediaOverlayController.isPaused,
        )

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::blocksListView.isInitialized && !isOverlaySheetVisible()) {
            val isAudioActivelyPlaying = isAudioActivelyPlaying()
            val decision = EInkProfilePolicy.resolveHardwareKeyAction(
                keyCode = keyCode,
                repeatCount = event?.repeatCount ?: 0,
                nowMs = event?.eventTime ?: SystemClock.uptimeMillis(),
                lastAcceptedMs = lastHardwareKeyAcceptedMs,
                eInkModeEnabled = prefs.eInkModeEnabled,
                volumeKeyScroll = prefs.volumeKeyScroll,
                volumeKeysInverted = prefs.eInkVolumeKeysInverted,
                isAudioActivelyPlaying = isAudioActivelyPlaying,
                isPaginated = isPaginatedModeActive(),
                isRtl = isReaderContentRtl(),
                hasModifier = event != null && (event.isAltPressed || event.isCtrlPressed),
                isShiftPressed = event?.isShiftPressed == true,
            )
            lastHardwareKeyAcceptedMs = decision.nextAcceptedMs
            if (decision.consumed) {
                sessionTracker.recordUserActivity()
                when (decision.action) {
                    HardwarePageKeyAction.NEXT_PAGE -> performPageStep(+1)
                    HardwarePageKeyAction.PREVIOUS_PAGE -> performPageStep(-1)
                    HardwarePageKeyAction.NEXT_CHAPTER -> navigateAdjacentChapter(+1)
                    HardwarePageKeyAction.PREVIOUS_CHAPTER -> navigateAdjacentChapter(-1)
                    HardwarePageKeyAction.NONE -> Unit
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun performPageStep(delta: Int, fromScrubber: Boolean = false) {
        if (!contentCommitted || chapterLoadPending) return
        if (::fixedLayoutController.isInitialized && fixedLayoutController.isFixedLayoutActive) {
            fixedLayoutController.stepSpread(delta)
            return
        }
        visiblePagination?.let {
            it.turnPage(delta, fromUserGesture = true, announceForA11y = false)
            return
        }
        if (fromScrubber && !blocksListView.canScrollVertically(delta)) {
            navigateAdjacentChapter(delta, fromPageTurn = true)
            return
        }
        val step = (blocksListView.height * 0.85f).toInt().coerceAtLeast(1) * delta
        val dur = when {
            prefs.shouldReduceMotion(this) -> 0
            fromScrubber -> 180
            else -> 200
        }
        blocksListView.smoothScrollBy(step, dur)
    }

    private fun navigateAdjacentChapter(delta: Int, fromPageTurn: Boolean = false) {
        val target = edgeChapter(delta)
        if (target != null) {
            navigateWithHistory(target, targetFraction = if (fromPageTurn && delta < 0) 1f else null)
        } else {
            notifyChapterBoundary(if (delta < 0) ChapterSwipeDirection.PREVIOUS else ChapterSwipeDirection.NEXT)
        }
    }

    private var backInvokedCallback: Any? = null

    private fun handleBackOverlay(): Boolean {
        return when {
            ::tocSheet.isInitialized && tocSheet.isVisible() -> { tocSheet.hide(); true }
            ::audioSheet.isInitialized && audioSheet.isVisible() -> { audioSheet.hide(); true }
            ::bookScrubberBar.isInitialized && bookScrubberBar.visibility == View.VISIBLE -> { closeAllBottomPanels(); true }
            ::lightThemeBar.isInitialized && lightThemeBar.visibility == View.VISIBLE -> { closeAllBottomPanels(); true }
            ::quickFontBar.isInitialized && quickFontBar.visibility == View.VISIBLE -> { closeAllBottomPanels(); true }
            else -> false
        }
    }

    @Deprecated("Zero-AndroidX compatibility for API 29-32")
    override fun onBackPressed() {
        if (inlineSelection != null) {
            dismissInlineSelection()
            return
        }
        if (!handleBackOverlay()) {
            super.onBackPressed()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        book?.id?.let { outState.putString(STATE_BOOK_ID, it) }
        outState.putInt(STATE_CHAPTER_IDX, chapterIndex)
        outState.putInt(STATE_BLOCK_IDX, currentAnchorBlock())
        val backSnap = navigationHistory.snapshotBack()
        if (backSnap.isNotEmpty()) {
            outState.putIntArray(STATE_NAV_BACK_CHAPTERS, backSnap.map { it.first }.toIntArray())
            outState.putIntArray(STATE_NAV_BACK_BLOCKS, backSnap.map { it.second }.toIntArray())
        }
        outState.putBoolean(STATE_SHOW_RETURN_CHIP, showReturnNavChip)
        if (::audioSheet.isInitialized) {
            audioSheet.savePendingPrivateVoicePickerState()?.let {
                outState.putString(STATE_PENDING_PRIVATE_VOICE_PICKER, it)
            }
        }
        pendingNarrationExportKey?.let {
            outState.putString(STATE_PENDING_NARRATION_EXPORT_KEY, it)
        }
        pendingLocalVoiceImportTarget?.let {
            outState.putString(STATE_PENDING_LOCAL_VOICE_IMPORT_TARGET, it)
        }
    }

    internal fun jumpToChapterForTesting(index: Int) {
        loadChapter(index, scrollToBlock = 0, autoPlay = false)
    }


    override fun onDestroy() {
        if (::audioSheet.isInitialized) audioSheet.cancelPrivateVoiceTransfer()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (backInvokedCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            backInvokedCallback = null
        }
        autoScrolling = false
        wordAnimator?.cancel()
        applicationContext.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(livePrefsListener)
        readerUiHandler.removeCallbacksAndMessages(null)
        releaseChapterTone()
        autoScrollHandler.removeCallbacksAndMessages(null)
        pageMapHandler.removeCallbacks(rebuildPageMap)
        saveProgress(event = com.holos.reader.tts.ProgressEvent.CHECKPOINT)
        var ownedAudioService = false
        if (::mediaOverlayController.isInitialized) {
            mediaOverlayController.close()
            val moGen = activeOverlayOwnershipGen.takeIf { it > 0L }
            if (ReaderAudioService.releaseOwnershipIfOwner(mediaOverlayController, moGen)) {
                ownedAudioService = true
            }
            activeOverlayOwnershipGen = 0L
        }
        if (::controller.isInitialized) {
            controller.close()
            val ttsGen = activeTtsOwnershipGen.takeIf { it > 0L }
            if (ReaderAudioService.releaseOwnershipIfOwner(controller, ttsGen)) {
                ownedAudioService = true
            }
            activeTtsOwnershipGen = 0L
        }
        activeNarrationExportCancel?.set(true)
        if (::audioSheet.isInitialized) audioSheet.destroy()
        if (::tocSheet.isInitialized) tocSheet.destroy()
        if (ownedAudioService) {
            ReaderAudioService.stop(this)
        }
        epubSession?.close()
        bgExecutor.shutdownNow()
        if (::sleepAndLoopCoordinator.isInitialized) sleepAndLoopCoordinator.clearAll()
        super.onDestroy()
    }

    private fun buildUi() {
        frameRoot = FrameLayout(this).apply { fitsSystemWindows = true }

        readerCanvas = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Minimalist Top Toolbar (Bookmark | Stress | Menu | Close)
        topOverlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(12), d(6), d(12), d(6))
            topBookmarkBtn = UiTheme.iconView(this@ReaderActivity, R.drawable.ic_bookmark, padDp = 8, tagName = "bm_icon") { toggleCurrentBookmark() }
            addView(topBookmarkBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(toolbarIcon("А́") { startActivity(Intent(this@ReaderActivity, StressEditorActivity::class.java)) }.apply { contentDescription = tr("Редактор наголосів", "Stress editor") }, LinearLayout.LayoutParams(0, d(48), 1f))
            topMenuBtn = UiTheme.iconView(this@ReaderActivity, R.drawable.ic_menu, padDp = 8, description = tr("Меню читання", "Reader menu")) { showReaderMenu() }
            addView(topMenuBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(UiTheme.iconView(this@ReaderActivity, R.drawable.ic_close, padDp = 8, description = tr("Закрити книгу", "Close book")) { finish() }, LinearLayout.LayoutParams(0, d(48), 1f))
        }

        subtleHeaderTv = TextView(this).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(d(18), d(6), d(18), d(4))
        }

        blocksAdapter = BlocksAdapter()
        blocksListView = ListView(this).apply {
            tag = "reader_blocks_list"
            divider = null
            dividerHeight = 0
            cacheColorHint = Color.TRANSPARENT
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = true
            itemsCanFocus = true
            adapter = blocksAdapter
            setPadding(d(18), d(4), d(18), d(130))
            clipToPadding = false
            setOnItemClickListener { _, view, position, _ ->
                if (position in currentBlocks.indices) {
                    val blk = currentBlocks[position]
                    val imgPath = blk.imageEntryPath
                    if (blk.type == BlockType.IMAGE && !blk.isDecorativeImage && imgPath != null) {
                        showImageZoomDialog(
                            entryPath = imgPath,
                            altText = blk.text,
                            returnBlockPosition = position,
                            returnAnchorView = view,
                        )
                    } else if (blk.links.size == 1) {
                        handleInlineLinkTap(blk.links.first(), position)
                    } else if (blk.links.size > 1) {
                        showBlockLinksChooser(blk, position)
                    }
                } else if (position == currentBlocks.size) {
                    nextLinearChapterIndex?.let { next ->
                        loadChapter(next, autoPlay = isAudioActivelyPlaying())
                    }
                }
            }
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    pendingBlockAnchor.cancelForUserGesture()
                    suppressViewportScroll = false
                }
                false
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL && inlineSelection != null) {
                        dismissInlineSelection()
                    }
                    if (::chapterPullLayout.isInitialized && chapterPullLayout.visibility != View.VISIBLE) return
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL ||
                        scrollState == AbsListView.OnScrollListener.SCROLL_STATE_FLING
                    ) {
                        pendingBlockAnchor.cancelForUserGesture()
                        suppressViewportScroll = false
                    }
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) {
                        sessionTracker.recordUserActivity()
                    }
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL && hasActiveNarrationSession()) {
                        followAudio = false
                        updateFollowAudioChip()
                    }
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE && contentCommitted &&
                        !suppressViewportScroll && scrubberPreview.active == null && !hasActiveNarrationSession()
                    ) {
                        updateBookmarkIcon()
                        saveProgress(viewportBlockIndex, com.holos.reader.tts.ProgressEvent.CONSUMED_READING)
                    }
                }
                override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
                    if (::chapterPullLayout.isInitialized && chapterPullLayout.visibility != View.VISIBLE) return
                    val fitsInViewport = firstVisibleItem == 0 && visibleItemCount >= totalItemCount && totalItemCount > 0
                    if (contentCommitted && !suppressViewportScroll && !fitsInViewport && scrubberPreview.active == null && totalItemCount > 0 && currentBlocks.isNotEmpty()) {
                        viewportBlockIndex = firstVisibleItem.coerceIn(0, currentBlocks.lastIndex)
                    }
                    val anchorForFooter = if (suppressViewportScroll || fitsInViewport) viewportBlockIndex else firstVisibleItem
                    updatePageFooter(anchorForFooter, visibleItemCount)
                    if (::readingRulerOverlay.isInitialized && prefs.readingRulerEnabled) {
                        updateReadingRulerLayout()
                    }
                }
            })
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (pendingBlockAnchor.current != null) {
                    schedulePendingBlockAnchorCheck(chapterLoadGen.get())
                }
                if (::readingRulerOverlay.isInitialized && prefs.readingRulerEnabled) {
                    updateReadingRulerLayout()
                }
            }
        }

        fullscreenStatusTv = TextView(this).apply {
            tag = "reader_fullscreen_status_overlay"
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(d(18), d(8), d(10), d(10))
            visibility = View.GONE
        }
        footerCounterTv = TextView(this).apply {
            tag = "reader_footer_counter"
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(d(16), d(8), d(18), d(10))
            setOnClickListener {
                prefs.footerTapHidden = !prefs.footerTapHidden
                applyFooterPresentationMode()
            }
        }
        footerRow = LinearLayout(this).apply {
            tag = "reader_footer_row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(fullscreenStatusTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(footerCounterTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        typographyNoticeTv = TextView(this).apply {
            tag = "reader_typography_notice"
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(d(12), d(6), d(12), d(6))
            visibility = View.GONE
            isFocusable = true
            setOnClickListener {
                typographyNoticeDismissedForBook = true
                visibility = View.GONE
            }
        }
        readerCanvas.addView(topOverlayBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        readerCanvas.addView(subtleHeaderTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        readerCanvas.addView(typographyNoticeTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(d(12), d(2), d(12), d(4))
        })
        chapterProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        val buttonRoleDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }
        followAudioChip = TextView(this).apply {
            tag = "reader_follow_audio_chip"
            text = AppStrings.t(this@ReaderActivity, "До поточного озвучення", "Back to narration")
            contentDescription = AppStrings.t(
                this@ReaderActivity,
                "Слідувати за озвученням, перейти до поточного абзацу",
                "Follow audio, jump to active narration",
            )
            textSize = 13f
            gravity = Gravity.CENTER
            minHeight = d(48)
            setPadding(d(16), 0, d(16), 0)
            isFocusable = true
            accessibilityDelegate = buttonRoleDelegate
            visibility = View.GONE
            setOnClickListener {
                setFollowAudioEnabled(true, announce = false)
            }
        }
        returnNavChip = TextView(this).apply {
            tag = "reader_return_nav_chip"
            text = AppStrings.t(this@ReaderActivity, "↩ Назад", "↩ Back")
            contentDescription = AppStrings.t(
                this@ReaderActivity,
                "Повернутися до попередньої позиції",
                "Return to previous position",
            )
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = d(48)
            setPadding(d(16), 0, d(16), 0)
            isFocusable = true
            accessibilityDelegate = buttonRoleDelegate
            visibility = View.GONE
            setOnClickListener { moveThroughHistory(undo = true) }
        }
        chapterPullLayout = ChapterPullLayout(this).apply {
            tag = "reader_chapter_pull_layout"
            pullEnabled = { contentCommitted && !chapterLoadPending }
            horizontalSwipeEnabled = {
                prefs.chapterSwipeEnabled &&
                    contentCommitted &&
                    !chapterLoadPending &&
                    scrubberPreview.active == null &&
                    !isOverlaySheetVisible()
            }
            isHorizontalSwipeRtl = { isReaderContentRtl() }
            hasActiveTextSelection = { hasActiveReaderTextSelection() }
            reduceMotionProvider = { prefs.shouldReduceMotion(this@ReaderActivity) }
            bottomInsetProvider = {
                val progressHeight = if (chapterProgressBar.visibility == View.VISIBLE) chapterProgressBar.height else 0
                val dockedFooterHeight = if (footerRow.parent === readerCanvas && footerRow.visibility == View.VISIBLE) footerRow.height else 0
                (bottomDock.height - dockedFooterHeight - progressHeight).coerceAtLeast(0).toFloat()
            }
            onPreviousChapter = {
                edgeChapter(-1)?.let { prevIdx ->
                    navigateWithHistory(prevIdx, entrance = { animateChapterEntrance(PullDirection.TOP) })
                }
            }
            onNextChapter = {
                edgeChapter(1)?.let { nextIdx ->
                    navigateWithHistory(nextIdx, entrance = { animateChapterEntrance(PullDirection.BOTTOM) })
                }
            }
            onHorizontalPreviousChapter = {
                edgeChapter(-1)?.let { prevIdx ->
                    sessionTracker.recordUserActivity()
                    navigateWithHistory(prevIdx, entrance = { animateHorizontalChapterEntrance(ChapterSwipeDirection.PREVIOUS) })
                }
            }
            onHorizontalNextChapter = {
                edgeChapter(1)?.let { nextIdx ->
                    sessionTracker.recordUserActivity()
                    navigateWithHistory(nextIdx, entrance = { animateHorizontalChapterEntrance(ChapterSwipeDirection.NEXT) })
                }
            }
            onHorizontalBoundaryReached = { dir ->
                notifyChapterBoundary(dir)
            }
            addView(blocksListView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        scrubberPreviewAdapter = BlocksAdapter(preview = true)
        scrubberPreviewList = ListView(this).apply {
            divider = null
            dividerHeight = 0
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            visibility = View.GONE
            adapter = scrubberPreviewAdapter
        }
        scrubberPreviewStatus = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(d(24), d(24), d(24), d(24))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        readerBgImageView = ImageView(this).apply {
            tag = "reader_bg_image_view"
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        readerBgDimView = View(this).apply {
            tag = "reader_bg_dim_view"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        chapterPullLayout.setBackgroundColor(Color.TRANSPARENT)
        readingRulerOverlay = ReadingRulerOverlayView(this).apply {
            visibility = View.GONE
        }
        readingRulerHandle = ReadingRulerHandleView(this).apply {
            visibility = View.GONE
            onDragToParentY = { parentY, commit ->
                moveReadingRulerToParentY(parentY, announce = commit)
            }
            onStepLines = { delta ->
                stepReadingRulerByLines(delta)
            }
        }
        fixedLayoutController = FixedLayoutReaderController(
            context = this,
            reflowHostView = chapterPullLayout,
            bgExecutor = bgExecutor,
            runOnUi = { r -> runOnUiThread { if (!isFinishing && !isDestroyed) r.run() } },
            onNavigateToChapter = { target -> loadChapter(target, scrollToBlock = 0, autoPlay = false) },
            onToggleChrome = { toggleChromeVisibility() },
            onVisibilityChanged = { active ->
                if (active) {
                    stopAutoScrollSilently()
                    if (::paginatedController.isInitialized) {
                        paginatedController.rootView.visibility = View.GONE
                    }
                    chapterPullLayout.visibility = View.GONE
                } else {
                    syncLayoutModeVisibility()
                }
            },
        ).apply { bindSession(epubSession) }
        paginatedController = PaginatedReaderController(
            context = this,
            prefs = prefs,
            callbacks = object : PaginatedReaderController.Callbacks {
                override fun isRtl(): Boolean = isReaderContentRtl()
                override fun isEnglish(): Boolean = AppStrings.isEnglish(this@ReaderActivity)
                override fun isAudioPlaying(): Boolean = ::controller.isInitialized && controller.isPlaying
                override fun currentActiveBlockIndex(): Int = activeBlockIndex
                override fun bindBlockView(blockIndex: Int, block: ReaderBlock, palette: UiPalette): View =
                    blocksAdapter.getView(blockIndex, null, null)

                override fun updateBlockHighlightInPlace(view: View, blockIndex: Int, palette: UiPalette) {
                    val tv = view as? HighlightTextView ?: return
                    val blk = currentBlocks.getOrNull(blockIndex) ?: return
                    if (blk.type == BlockType.IMAGE || blk.type == BlockType.HR) return
                    applyBlockHighlightToView(tv, blockIndex, palette)
                    if (prefs.ttsHighlightStyle == "TEXT_COLOR") {
                        tv.text = buildBlockSpannable(blk, blockIndex, palette)
                    }
                }

                override fun onSpreadChanged(spread: LayoutSpread, anchorBlockIndex: Int, fromUserGesture: Boolean) {
                    viewportBlockIndex = anchorBlockIndex.coerceIn(0, (currentBlocks.size - 1).coerceAtLeast(0))
                    val narrationActive = hasActiveNarrationSession()
                    if (fromUserGesture && narrationActive) {
                        followAudio = false
                        updateFollowAudioChip()
                    }
                    updatePageFooter(viewportBlockIndex, spread.endBlockIndex - spread.startBlockIndex + 1)
                    updateBookmarkIcon()
                    if (fromUserGesture && contentCommitted && scrubberPreview.active == null && !narrationActive) {
                        saveProgress(viewportBlockIndex, com.holos.reader.tts.ProgressEvent.CONSUMED_READING)
                    }
                }

                override fun onBoundaryChapterTurn(delta: Int) {
                    navigateAdjacentChapter(delta, fromPageTurn = true)
                }

                override fun onToggleChrome() {
                    toggleChromeVisibility()
                }

                override fun onUserInteraction() {
                    sessionTracker.recordUserActivity()
                }
            },
        )
        val chapterPullArea = FrameLayout(this).apply {
            addView(readerBgImageView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(readerBgDimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(chapterPullLayout, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(paginatedController.rootView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(fixedLayoutController.rootView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(readingRulerOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(readingRulerHandle, FrameLayout.LayoutParams(d(48), d(48), Gravity.TOP or Gravity.END))
            addView(followAudioChip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = d(8)
            })
            addView(returnNavChip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = d(12)
                rightMargin = d(12)
            })
            addView(scrubberPreviewList, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(scrubberPreviewStatus, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        chapterPullAreaView = chapterPullArea
        readerCanvas.addView(chapterPullArea, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        readerCanvas.addView(footerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        readerCanvas.addView(chapterProgressBar, LinearLayout.LayoutParams(MATCH_PARENT, d(3)))

        // Floating Pill Mini-Player + Bottom Icon Bar docked at bottom
        bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        miniPlayerPill = buildMiniPlayerPill()
        bottomIconBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(12), d(6), d(12), d(8))
            addView(UiTheme.iconView(this@ReaderActivity, R.drawable.ic_menu, padDp = 8, description = tr("Зміст і закладки", "Contents and bookmarks")) { closeAllBottomPanels(); openTocSheet(0) }, LinearLayout.LayoutParams(0, d(48), 1f))
            bottomSunBtn = UiTheme.iconView(this@ReaderActivity, R.drawable.ic_palette, padDp = 8, tagName = "sun_icon", description = tr("Яскравість і тема", "Brightness and theme")) { toggleLightThemeBar() }
            addView(bottomSunBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            bottomScrubberBtn = UiTheme.iconView(this@ReaderActivity, R.drawable.ic_scrubber, padDp = 8, tagName = "scrubber_icon", description = tr("Позиція в книзі", "Book position")) { toggleBookScrubberBar() }
            addView(bottomScrubberBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            bottomFontBtn = toolbarIcon("A") { toggleQuickFontBar() }.apply { tag = "font_icon"; contentDescription = tr("Шрифт і відступи", "Font and spacing") }
            addView(bottomFontBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(UiTheme.iconView(this@ReaderActivity, R.drawable.ic_headphones, padDp = 8, description = tr("Керування озвученням", "Narration controls")) { closeAllBottomPanels(); openAudioSheet() }, LinearLayout.LayoutParams(0, d(48), 1f))
        }

        lightThemeBar = buildLightThemeBar().apply { visibility = View.GONE }
        bookScrubberBar = buildBookScrubberBar().apply { visibility = View.GONE }
        quickFontBar = buildQuickFontBar().apply { visibility = View.GONE }
        bottomDock.addView(miniPlayerPill, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            leftMargin = d(14); rightMargin = d(14); bottomMargin = d(8)
        })
        bottomDock.addView(lightThemeBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        bottomDock.addView(bookScrubberBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        bottomDock.addView(quickFontBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        bottomDock.addView(bottomIconBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        frameRoot.addView(readerCanvas, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        warmTintView = View(this).apply {
            setBackgroundColor(0x28FFB35A)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        frameRoot.addView(warmTintView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frameRoot.addView(bottomDock, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        // Expandable Lyrics-Style Audio Bottom Sheet
        sleepAndLoopCoordinator = com.holos.reader.tts.ReaderSleepAndLoopCoordinator(
            onTimedSleepExpired = {
                if (!isFinishing && !isDestroyed) {
                    val bId = book?.id
                    if (!isUiVisible && bId != null && ::controller.isInitialized && controller.isPlaying) {
                        pendingBackgroundSleepAnchor = Triple(bId, chapterIndex, activeBlockIndex.coerceAtLeast(0))
                    }
                    stopNarration(preserveBackgroundSleepAnchor = true)
                }
            },
            onSleepStateChanged = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && ::audioSheet.isInitialized) {
                        audioSheet.refreshSleepSelection()
                    }
                }
            },
            onClearTtsSleepAndLoop = {
                if (::controller.isInitialized) {
                    controller.setSleepTimerMinutes(0)
                    controller.setAbLoop(-1, -1)
                }
                if (::audioSheet.isInitialized) audioSheet.clearAbLoopUi()
            },
        )
        audioSheet = AudioSheetController(this, prefs, object : AudioSheetController.Callbacks {
            override fun isUiVisible(): Boolean = isUiVisible
            override fun onPlayPause() = togglePlayPause()
            override fun onJumpBlock(delta: Int) = jumpBlock(delta)
            override fun onSeekBlock(blockIndex: Int) = seekPlaybackAt(blockIndex)
            override fun onJumpChapter(delta: Int) = jumpChapter(chapterIndex + delta, autoPlay = isAudioActivelyPlaying())
            override fun onPlayPreviousDownload(wavFile: java.io.File) {
                startPlaybackInternal(
                    blockIdx = currentAnchorBlock(),
                    explicitOfflineWavFile = wavFile,
                    offlineOnly = true,
                )
            }
            override fun onVoiceSelected(voice: String) {
                if (controller.isPlaying && !controller.isPaused) {
                    startPlaybackAt(currentAnchorBlock())
                } else if (controller.isPlaying && controller.isPaused) {
                    val bId = book?.id
                    if (bId != null) {
                        pendingPausedRestartAnchor = Triple(bId, chapterIndex, currentAnchorBlock())
                    }
                    controller.stop()
                }
            }
            override fun onImportCustomVoice(model: com.holos.reader.tts.TtsModelId, adaptive: Boolean, role: com.holos.reader.tts.VoiceRole) {
                pendingLocalVoiceImportTarget = "${model.id}|$adaptive|${role.name}"
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }, REQ_IMPORT_VOICE)
            }
            override fun onPickPrivateVoiceSample() {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/wav", "audio/x-wav", "audio/wave", "application/octet-stream"))
                }, REQ_PRIVATE_VOICE_SAMPLE)
            }
            override fun isPinnedOfflinePlayback(): Boolean =
                ::controller.isInitialized && controller.isPinnedOfflinePlayback

            override fun onSpeedCycle() = showSpeedDialog()
            override fun onSpeedChanged(speed: Float) {
                applyReaderSpeedSelection(speed)
            }
            override fun onSleepTimerClick() = showSleepDialog()
            override fun sleepTimerPreset(): Int = sleepAndLoopCoordinator.sleepTimerPreset
            override fun onSleepTimerMinutesSelected(minutes: Int) {
                controller.setSleepTimerMinutes(0)
                sleepAndLoopCoordinator.setSleepTimerMinutes(minutes)
                controller.setExternalSleepFadeDeadlineMs(sleepAndLoopCoordinator.sleepDeadlineElapsedMs)
            }
            override fun onSleepAtChapterEndSelected() {
                controller.setSleepTimerMinutes(0)
                sleepAndLoopCoordinator.setSleepAtChapterEnd(true)
                controller.setExternalSleepFadeDeadlineMs(0L)
            }
            override fun onFontDelta(deltaSp: Float) {
                prefs.fontSizeSp = prefs.fontSizeSp + deltaSp
                blocksAdapter.notifyDataSetChanged()
            }
            override fun onDismiss() {
                updateReaderCanvasAccessibilityForOverlays()
                restoreReaderFocusAfterModal()
            }
            override fun getCurrentBlocks(): List<ReaderBlock> = currentBlocks
            override fun getBookId(): String = book?.id ?: ""
            override fun getChapterIndex(): Int = chapterIndex
            override fun getBookLanguage(): String? = book?.language
            override fun onAbLoopChanged(startBlock: Int, endBlock: Int) {
                if (!com.holos.reader.tts.ReaderSleepAndLoopCoordinator.isAbLoopSupported(
                        prefs.audioPlaybackMode,
                        currentChapterOverlay != null,
                    )
                ) {
                    controller.setAbLoop(-1, -1)
                    return
                }
                controller.setAbLoop(startBlock, endBlock)
            }
            override fun onExportNarration() = openNarrationExportDialog()
            override fun hasMediaOverlay(): Boolean = currentChapterOverlay != null
            override fun onAudioModeToggled(mode: com.holos.reader.tts.AudioPlaybackMode) {
                setAudioPlaybackMode(mode)
            }
        })
        frameRoot.addView(audioSheet.overlayRoot, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        tocSheet = TocSheetController(
            activity = this,
            db = db,
            prefs = prefs,
            onSelectChapter = { entry ->
                val total = book?.chapterCount ?: 0
                if (!EpubNavigationHelper.isValidNavigationTarget(entry.spineIndex, total)) {
                    Toast.makeText(this, AppStrings.t(this, "Розділ недоступний у файлі книги", "Chapter unavailable in EPUB"), Toast.LENGTH_SHORT).show()
                } else {
                    navigateWithHistory(
                        targetChapter = entry.spineIndex,
                        targetBlock = 0,
                        targetFragment = entry.effectiveFragment(),
                        offerReturnChip = true,
                    )
                }
            },
            onSelectBookmark = { bm ->
                navigateWithLocator(bm.locatorJson, bm.chapterIndex, bm.blockIndex, bm.excerpt)
            },
            onDeleteBookmark = { bm ->
                val b = book ?: return@TocSheetController
                ReaderSyncController.deleteBookmark(applicationContext, db, b, bm.id)
                updateBookmarkIcon()
                Toast.makeText(this, tr("Закладку видалено", "Bookmark removed"), Toast.LENGTH_SHORT).show()
            },
            onOpenBookSearch = {
                val b = book ?: return@TocSheetController
                BookSearchDialog.show(
                    activity = this,
                    db = db,
                    prefs = prefs,
                    book = b,
                    sessionProvider = { epubSession },
                    onSelectHit = { hit ->
                        activeSearchHit = Triple(hit.spineIndex, hit.blockIndex, hit.startOffset until hit.endOffset)
                        navigateWithHistory(hit.spineIndex, targetBlock = hit.blockIndex, targetExcerpt = hit.locator.quote, offerReturnChip = true)
                    },
                )
            },
            onOpenAnnotations = {
                val b = book ?: return@TocSheetController
                AnnotationsDialog.showList(
                    activity = this, db = db, prefs = prefs, book = b,
                    onJump = { ann -> navigateWithLocator(ann.locatorJson, ann.spineIndex, ann.blockIndex, ann.quote) },
                    onChanged = { refreshChapterAnnotations(); blocksAdapter.notifyDataSetChanged() },
                    onExportMarkdown = {
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE); type = "text/markdown"
                            putExtra(Intent.EXTRA_TITLE, "${b.title.take(40).ifBlank { "annotations" }}.md")
                        }, REQ_EXPORT_ANNOTATIONS_MD)
                    },
                    onExportJson = {
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
                            putExtra(Intent.EXTRA_TITLE, "${b.title.take(40).ifBlank { "annotations" }}.json")
                        }, REQ_EXPORT_ANNOTATIONS_JSON)
                    },
                )
            },
            onOpenVocabulary = { openVocabularyReviewDialog() },
            onOpenGlossary = { openGlossaryDialog() },
            onSelectPrintPage = { entry -> navigateToPrintPage(entry) },
            onSelectLandmark = { entry -> navigateToLandmark(entry) },
            onJumpStartOfMainContent = { jumpToStartOfMainContent() },
            onDismiss = {
                updateReaderCanvasAccessibilityForOverlays()
                restoreReaderFocusAfterModal()
            },
        )
        readerFrameRoot = frameRoot
        selectionToolbar = ReaderSelectionToolbar(this)
        frameRoot.addView(selectionToolbar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        frameRoot.addView(tocSheet.root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(frameRoot)
    }

    private fun buildMiniPlayerPill(): LinearLayout {
        miniCoverImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x22888888)
            UiTheme.clipRounded(this, d(8).toFloat())
            contentDescription = tr("Переглянути обкладинку на повний екран", "View book cover full screen")
            isFocusable = true
            setOnClickListener { openBookCoverFullscreen() }
            if (coverBitmap != null) setImageBitmap(coverBitmap)
        }
        miniTitleTv = TextView(this).apply {
            text = book?.title.orEmpty()
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniChapterTv = TextView(this).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(10), 0, d(6), 0)
            addView(miniTitleTv)
            addView(miniChapterTv)
        }

        val prevBtn = UiTheme.iconView(this, R.drawable.ic_skip_prev, padDp = 6, tagName = "tb_icon", description = tr("Попередній абзац", "Previous paragraph")) { jumpBlock(-1) }
        miniPlayBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_play)
            contentDescription = tr("Відтворити", "Play")
            isFocusable = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(d(10), d(10), d(10), d(10))
            setOnClickListener { togglePlayPause() }
        }
        val nextBtn = UiTheme.iconView(this, R.drawable.ic_skip_next, padDp = 6, tagName = "tb_icon", description = tr("Наступний абзац", "Next paragraph")) { jumpBlock(+1) }
        val closeBtn = UiTheme.iconView(this, R.drawable.ic_close, padDp = 6, tagName = "tb_icon", description = tr("Зупинити озвучення", "Stop narration")) {
            stopNarration()
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(10), d(8), d(10), d(8))
            elevation = d(6).toFloat()
            addView(miniCoverImg, LinearLayout.LayoutParams(d(38), d(38)))
            addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(prevBtn, LinearLayout.LayoutParams(d(48), d(48)))
            addView(miniPlayBtn, LinearLayout.LayoutParams(d(48), d(48)))
            addView(nextBtn, LinearLayout.LayoutParams(d(48), d(48)))
            addView(closeBtn, LinearLayout.LayoutParams(d(48), d(48)))
            setOnClickListener { openAudioSheet() }
        }
    }

    private fun toolbarIcon(symbol: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = symbol
        isFocusable = true
        minimumWidth = d(48)
        minimumHeight = d(48)
        textSize = 18f
        gravity = Gravity.CENTER
        tag = "tb_icon"
        setPadding(d(4), d(4), d(4), d(4))
        setOnClickListener { onClick() }
    }

    private fun applyTheme() {
        if (quickTypographyWrite) return
        val p = UiTheme.readerPalette(prefs)
        UiTheme.applySystemBars(this, p)
        frameRoot.setBackgroundColor(p.canvasBg)
        readerCanvas.setBackgroundColor(p.canvasBg)
        applyReaderBackgroundSurface(p)
        topOverlayBar.setBackgroundColor(p.canvasBg)
        bottomIconBar.setBackgroundColor(p.canvasBg)
        subtleHeaderTv.setTextColor(p.secondaryText)
        if (::typographyNoticeTv.isInitialized) {
            typographyNoticeTv.setTextColor(p.secondaryText)
            typographyNoticeTv.background = UiTheme.rounded(p.cardBg, d(10).toFloat(), p.accentBlue, d(1))
            refreshTypographyNoticeUi()
        }
        fullscreenStatusTv.setTextColor(p.secondaryText)
        footerCounterTv.setTextColor(p.secondaryText)
        followAudioChip.setTextColor(p.primaryText)
        followAudioChip.background = UiTheme.rounded(p.cardBg, d(22).toFloat(), p.accentBlue, d(1))
        returnNavChip.setTextColor(p.primaryText)
        returnNavChip.background = UiTheme.rounded(p.cardBg, d(22).toFloat(), p.accentBlue, d(1))

        miniPlayerPill.background = UiTheme.rounded(p.cardBg, d(24).toFloat())
        miniTitleTv.setTextColor(p.primaryText)
        miniChapterTv.setTextColor(p.secondaryText)
        miniPlayBtn.background = UiTheme.circle(p.playBtnBg)
        miniPlayBtn.setColorFilter(p.playBtnFg)

        fun tintIcons(vg: ViewGroup) {
            for (i in 0 until vg.childCount) {
                val c = vg.getChildAt(i)
                if (c.tag == "tb_icon") {
                    if (c is TextView) c.setTextColor(p.primaryText)
                    if (c is ImageView) c.setColorFilter(p.primaryText)
                }
                if (c is ViewGroup) tintIcons(c)
            }
        }
        tintIcons(topOverlayBar)
        tintIcons(bottomIconBar)
        tintIcons(miniPlayerPill)

        // Apply Layout & Device preferences live
        val sidePad = d(prefs.sideMarginDp)
        blocksListView.setPadding(sidePad, d(4), sidePad, d(130))
        blocksListView.isVerticalScrollBarEnabled = !prefs.hideScrollbar
        if (::chapterPullLayout.isInitialized) {
            chapterPullLayout.style = if (prefs.chapterPullStyle == "PROGRESS_RING_POP") {
                ChapterPullStyle.PROGRESS_RING_POP
            } else {
                ChapterPullStyle.ELASTIC_CAPSULE_BADGE
            }
            chapterPullLayout.strings = if (AppStrings.isEnglish(this)) ChapterPullStrings() else ChapterPullStrings.Ukrainian
            chapterPullLayout.config = chapterPullLayout.config.copy(enableHaptics = prefs.hapticFeedback)
            chapterPullLayout.palette = ChapterPullPalette(
                accentArgb = p.accentBlue.toLong() and 0xFFFFFFFFL,
                badgeAccentArgb = p.accentBlue.toLong() and 0xFFFFFFFFL,
                onAccentArgb = onAccentColor(p.accentBlue).toLong() and 0xFFFFFFFFL,
                ringTrackArgb = if (p.isDark) 0x44FFFFFFL else 0x26000000L,
                ringProgressArgb = p.secondaryText.toLong() and 0xFFFFFFFFL,
                surfaceContainerArgb = (0xE6000000L or (p.cardBg.toLong() and 0x00FFFFFFL)),
                outlineArgb = if (p.isDark) 0x26FFFFFFL else 0x1F000000L,
                textPrimaryArgb = p.primaryText.toLong() and 0xFFFFFFFFL,
                textSecondaryArgb = p.secondaryText.toLong() and 0xFFFFFFFFL,
            )
        }
        if (::warmTintView.isInitialized) {
            warmTintView.visibility = if (prefs.warmNightTint && !prefs.eInkModeEnabled) View.VISIBLE else View.GONE
        }
        subtleHeaderTv.visibility = if (prefs.showHeader) View.VISIBLE else View.GONE
        updateFullscreenStatusOverlay(p)
        chapterProgressBar.visibility = if (prefs.showProgressBar) View.VISIBLE else View.GONE
        syncReadingRulerState(p)
        chapterProgressBar.progressTintList = android.content.res.ColorStateList.valueOf(p.accentBlue)
        chapterProgressBar.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(p.divider)
        val totalCh = (book?.chapterCount ?: 1).coerceAtLeast(1)
        chapterProgressBar.progress = (((chapterIndex + 1) * 100) / totalCh).coerceIn(0, 100)

        if (prefs.keepScreenAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val lpAttr = window.attributes
        val targetBri = if (prefs.readerBrightness < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else prefs.readerBrightness
        if (lpAttr.screenBrightness != targetBri) {
            lpAttr.screenBrightness = targetBri
            window.attributes = lpAttr
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.decorView.post {
                val ctrl = window.insetsController ?: return@post
                if (prefs.fullscreenMode) {
                    ctrl.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(android.view.WindowInsets.Type.statusBars())
                } else {
                    ctrl.show(android.view.WindowInsets.Type.statusBars())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            if (prefs.fullscreenMode) {
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
        }
        requestedOrientation = when (prefs.screenOrientation) {
            "PORTRAIT" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "LANDSCAPE" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        updateBookmarkIcon()
        refreshQuickPanelsUi()
        audioSheet.applyPalette()
        blocksAdapter.notifyDataSetChanged()
        if (::paginatedController.isInitialized) {
            paginatedController.applyTheme(p)
            syncLayoutModeVisibility()
        }
    }

    private fun applyReaderBackgroundSurface(p: UiPalette) {
        if (!::readerBgImageView.isInitialized || !::readerBgDimView.isInitialized) return
        if (prefs.eInkModeEnabled) {
            readerBgImageView.setImageDrawable(null)
            readerBgImageView.background = null
            readerBgImageView.visibility = View.GONE
            readerBgDimView.visibility = View.GONE
            return
        }
        val loaded = ReaderBackgroundStore.loadActiveBackground(this, prefs)
        if (loaded == null) {
            readerBgImageView.setImageDrawable(null)
            readerBgImageView.background = null
            readerBgImageView.visibility = View.GONE
            readerBgDimView.visibility = View.GONE
            return
        }
        if (loaded.tiledDrawable != null) {
            readerBgImageView.setImageDrawable(null)
            readerBgImageView.background = loaded.tiledDrawable
        } else if (loaded.bitmap != null) {
            readerBgImageView.background = null
            readerBgImageView.scaleType = ImageView.ScaleType.CENTER_CROP
            readerBgImageView.setImageBitmap(loaded.bitmap)
        } else {
            readerBgImageView.setImageDrawable(null)
            readerBgImageView.background = null
            readerBgImageView.visibility = View.GONE
            readerBgDimView.visibility = View.GONE
            return
        }
        readerBgImageView.visibility = View.VISIBLE
        readerBgDimView.setBackgroundColor(
            ReaderCustomPalettePolicy.dimmingScrimArgb(p.canvasBg, prefs.readerBackgroundDimming)
        )
        readerBgDimView.visibility = View.VISIBLE
    }

    private fun computeBookPageMap(b: BookRecord, session: EpubSession) {
        val generation = ++bookPageMapGeneration
        val fontSize = prefs.fontSizeSp
        bgExecutor.execute {
            val hrefs = db.getAllSpineHrefs(b.id)
            if (hrefs.isEmpty() || hrefs.size != b.chapterCount) return@execute
            // A chapter-byte estimate using font size, independent of viewport layout.
            val bytesPerPage = (3200.0 * (19.0 / fontSize.toDouble())).toLong().coerceIn(1400L, 6000L)
            val starts = IntArray(hrefs.size + 1)
            var acc = 0
            val computed = session.borrowZip { z ->
                for (i in hrefs.indices) {
                    starts[i] = acc
                    val sz = z.getEntry(hrefs[i])?.size?.coerceAtLeast(400L) ?: 3200L
                    val pages = ((sz + bytesPerPage - 1L) / bytesPerPage).toInt().coerceAtLeast(1)
                    acc += pages
                }
                true
            }
            if (computed != true) return@execute
            starts[hrefs.size] = acc.coerceAtLeast(1)
            runOnUiThread {
                if (isFinishing || isDestroyed || epubSession !== session || generation != bookPageMapGeneration) {
                    return@runOnUiThread
                }
                chapterStartPages = starts
                totalBookPages = starts.last().coerceAtLeast(1)
                updatePageFooter(viewportBlockIndex, blocksListView.childCount.coerceAtLeast(4))
                refreshBookScrubberUi()
            }
        }
    }

    private fun currentGlobalPageIndex(): Int {
        val starts = chapterStartPages
        if (chapterIndex < 0 || chapterIndex + 1 >= starts.size) return 1
        val chStart = starts[chapterIndex]
        val chPages = (starts[chapterIndex + 1] - chStart).coerceAtLeast(1)
        val frac = if (currentChapterTotalPages <= 1) 0f else (currentChapterPage - 1).toFloat() / (currentChapterTotalPages - 1).toFloat()
        return (chStart + (frac * (chPages - 1)).roundToInt() + 1).coerceIn(1, totalBookPages.coerceAtLeast(1))
    }

    private fun currentAnchorBlock(): Int {
        val bId = book?.id
        val pendingSleep = pendingBackgroundSleepAnchor
        if (pendingSleep != null && pendingSleep.first == bId && pendingSleep.second == chapterIndex) {
            return pendingSleep.third.coerceAtLeast(0)
        }
        val pendingRestart = pendingPausedRestartAnchor
        if (pendingRestart != null && pendingRestart.first == bId && pendingRestart.second == chapterIndex) {
            return pendingRestart.third.coerceAtLeast(0)
        }
        val overlayActive = ::mediaOverlayController.isInitialized &&
            (mediaOverlayController.isPlaying || mediaOverlayController.isPaused)
        return if (controller.isPlaying || overlayActive) {
            activeBlockIndex.coerceAtLeast(0)
        } else {
            viewportBlockIndex.coerceAtLeast(0)
        }
    }

    private fun chapterTitleLabel(title: String?, index: Int, totalChapters: Int): String =
        title ?: tr("Розділ ${index + 1} / $totalChapters", "Chapter ${index + 1} / $totalChapters")

    private fun loadChapter(
        index: Int,
        scrollToBlock: Int = 0,
        autoPlay: Boolean = false,
        targetFraction: Float? = null,
        targetFragment: String? = null,
        targetExcerpt: String? = null,
        playbackNotBeforeMs: Long = 0,
        isOverlayChapterEntry: Boolean = false,
        onCommitted: (() -> Unit)? = null,
    ) {
        dismissInlineSelection()
        val b = book ?: return
        val session = epubSession ?: return
        if (b.chapterCount <= 0) return

        val targetChapter = index.coerceIn(0, b.chapterCount - 1)
        val spineItem = db.getSpineItem(b.id, targetChapter) ?: return
        finishScrubberPreview()
        cancelDelayedChapterPlayback()
        val autoPlayEpoch = if (autoPlay) chapterAutoPlayGate.beginAutoPlay() else 0L
        activeMeteredPcmConsentDialog?.dismiss()
        activeMeteredPcmConsentDialog = null
        // R778: Retire outgoing TTS/overlay MediaSession ownership before chapter navigation replaces the timeline.
        val outgoingTtsGen = ReaderAudioService.currentOwnershipGenerationIfOwner(controller)
        val outgoingOverlayGen = if (::mediaOverlayController.isInitialized) {
            ReaderAudioService.currentOwnershipGenerationIfOwner(mediaOverlayController)
        } else 0L
        if (outgoingTtsGen > 0L) {
            ReaderAudioService.releaseOwnershipIfOwner(controller, expectedOwnershipGeneration = outgoingTtsGen)
        }
        if (outgoingOverlayGen > 0L && ::mediaOverlayController.isInitialized) {
            ReaderAudioService.releaseOwnershipIfOwner(mediaOverlayController, expectedOwnershipGeneration = outgoingOverlayGen)
        }
        controller.stop()
        if (::mediaOverlayController.isInitialized) mediaOverlayController.stop()
        chapterLoadPending = true
        refreshBookScrubberUi()
        val loadGen = chapterLoadGen.incrementAndGet()
        pendingBlockAnchor.cancelForNewChapter(loadGen)
        bgExecutor.execute {
            // A malformed or missing legacy package label should not prevent reading its chapter.
            runCatching { db.reconcileTocTitles(b) }
            var loadedOverlay: com.holos.reader.epub.MediaOverlayDocument? = null
            val (parsedChapter, nextLinear, previousLinear) = try {
                val parsed = session.borrowZip { z ->
                    val pkgOverlays = mediaOverlayPackageInfo
                        ?: com.holos.reader.epub.EpubMediaOverlayParser.parsePackageOverlays(z).also {
                            mediaOverlayPackageInfo = it
                        }
                    loadedOverlay = com.holos.reader.epub.EpubMediaOverlayParser.loadOverlayForSpine(
                        zip = z,
                        packageInfo = pkgOverlays,
                        spineIndex = targetChapter,
                        spineHref = spineItem.href,
                    )
                    val rawParsed = EpubStreamingParser.parseChapterWithAnchors(z, spineItem)
                    if (targetChapter == 0 && !rawParsed.missingResource) {
                        val hasValidImage = rawParsed.blocks.any { blk ->
                            blk.type == BlockType.IMAGE &&
                                !blk.imageEntryPath.isNullOrBlank() &&
                                EpubStreamingParser.extractEntryBytes(z, blk.imageEntryPath) != null
                        }
                        val hasSpeakable = rawParsed.blocks.any { it.isSpeakable }
                        if (!hasValidImage && !hasSpeakable) {
                            val pkg = epubMeta ?: runCatching {
                                EpubStreamingParser.parsePackage(z, b.title)
                            }.getOrNull()?.also { epubMeta = it }
                            val coverEntry = pkg?.coverEntryPath?.takeIf {
                                EpubStreamingParser.extractEntryBytes(z, it) != null
                            }
                            if (coverEntry != null) {
                                val fallbackBlocks = EpubStreamingParser.applyEmptyFirstChapterCoverFallback(
                                    blocks = emptyList(),
                                    chapterIndex = targetChapter,
                                    coverEntryPath = coverEntry,
                                    bookTitle = b.title,
                                )
                                rawParsed.copy(blocks = fallbackBlocks)
                            } else rawParsed
                        } else rawParsed
                    } else rawParsed
                }
                val next = parsed?.let { db.findNextLinearChapter(b.id, targetChapter, +1) }
                val previous = parsed?.let { db.findNextLinearChapter(b.id, targetChapter, -1) }
                Triple(parsed, next, previous)
            } catch (error: Exception) {
                android.util.Log.w("ReaderActivity", "Failed to load chapter $targetChapter", error)
                Triple(null, null, null)
            }
            val targetTitle = db.getChapterTitle(b.id, targetChapter)
            val nextTitle = nextLinear?.let { db.getChapterTitle(b.id, it) }
            val prevTitle = previousLinear?.let { db.getChapterTitle(b.id, it) }
            val blocks = parsedChapter?.takeUnless { it.missingResource }?.blocks
            val spine = if (blocks != null) {
                db.getAllSpineHrefs(b.id).mapIndexed { i, h -> SpineItem(i, "s$i", h, "application/xhtml+xml") }
            } else emptyList()
            val resolvedAnnotations = if (blocks != null) {
                val allAnns = db.listAnnotations(b.id)
                ChapterAnnotationResolver.resolveForChapter(
                    bookId = b.id,
                    contentSha256 = b.contentSha256,
                    spine = spine,
                    targetSpineIndex = targetChapter,
                    blocks = blocks,
                    allBookAnnotations = allAnns,
                )
            } else emptyMap()
            val anchorMap = parsedChapter?.anchorToBlock ?: emptyMap()
            val suffixChars = LongArray((blocks?.size ?: 0) + 1)
            if (blocks != null) {
                for (i in blocks.indices.reversed()) {
                    val block = blocks[i]
                    suffixChars[i] = suffixChars[i + 1] + if (block.isSpeakable) block.text.length else 0
                }
            }
            runOnUiThread {
                if (chapterLoadGen.get() != loadGen || isFinishing || isDestroyed) return@runOnUiThread
                chapterLoadPending = false
                if (blocks == null) {
                    refreshBookScrubberUi()
                    Toast.makeText(
                        this,
                        AppStrings.t(this, "Не вдалося прочитати розділ", "Failed to read chapter"),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@runOnUiThread
                }
                // Commit chapter state atomically only on valid load (H03)
                if (targetChapter != chapterIndex) {
                    controller.clearAbLoop()
                    if (::audioSheet.isInitialized) audioSheet.clearAbLoopUi()
                }
                followAudio = true
                updateFollowAudioChip()
                chapterIndex = targetChapter
                val commitRefreshGen = annotationRefreshGen.incrementAndGet()
                chapterAnnotationsState.tryCommit(
                    bookId = b.id,
                    spineIndex = targetChapter,
                    chapterGen = loadGen,
                    expectedChapterGen = chapterLoadGen.get(),
                    refreshGen = commitRefreshGen,
                    expectedRefreshGen = commitRefreshGen,
                    resolved = resolvedAnnotations,
                )
                chapterTitle = chapterTitleLabel(targetTitle, targetChapter, b.chapterCount)
                currentBlocks = blocks
                currentChapterSpine = spine
                currentChapterWritingMode = parsedChapter.writingMode
                currentCssDiagnostics = parsedChapter.cssDiagnostics
                currentAnchorToBlock = anchorMap
                refreshTypographyNoticeUi()
                currentAnchorRanges = parsedChapter.anchorRanges
                currentChapterOverlay = loadedOverlay
                currentChapterAnchors = anchorMap
                footnoteReturnBlockIndex = null
                remainingChapterChars = suffixChars
                chapterTimeline = com.holos.reader.tts.ChapterTimeline(blocks)
                currentChapterIsLinear = spineItem.linear
                nextLinearChapterIndex = nextLinear
                previousLinearChapterIndex = previousLinear
                if (::chapterPullLayout.isInitialized) {
                    chapterPullLayout.previousChapter = previousLinear?.let { idx ->
                        ChapterTarget(badgeLabel = "${idx + 1}", title = chapterTitleLabel(prevTitle, idx, b.chapterCount))
                    }
                    chapterPullLayout.nextChapter = nextLinear?.let { idx ->
                        ChapterTarget(badgeLabel = "${idx + 1}", title = chapterTitleLabel(nextTitle, idx, b.chapterCount))
                    }
                }
                if (::audioSheet.isInitialized) audioSheet.onChapterCommitted(chapterTimeline, b.title, chapterTitle)
                val openingFresh = !contentCommitted
                if (!contentCommitted) {
                    contentCommitted = true
                }

                subtleHeaderTv.text = chapterTitle
                miniChapterTv.text = chapterTitle
                chapterProgressBar.progress = (((chapterIndex + 1) * 100) / b.chapterCount.coerceAtLeast(1)).coerceIn(0, 100)

                val fragmentBlock = EpubNavigationHelper.resolveFragmentBlock(
                    ParsedChapter(blocks, anchorMap),
                    targetFragment,
                )
                val resolvedBlock = when {
                    fragmentBlock != null -> fragmentBlock
                    targetFraction != null && blocks.isNotEmpty() ->
                        (targetFraction.coerceIn(0f, 1f) * (blocks.size - 1)).roundToInt()
                    !targetExcerpt.isNullOrBlank() ->
                        com.holos.reader.epub.BookmarkRemapper.remapBlockIndex(blocks, scrollToBlock, targetExcerpt)
                    else -> scrollToBlock
                }.coerceIn(0, (blocks.size - 1).coerceAtLeast(0))

                if (openingFresh && !autoPlay && prefs.continuePulse && b.lastReadAtMs > 0L &&
                    System.currentTimeMillis() - b.lastReadAtMs >= 6L * 60L * 60L * 1000L
                ) {
                    pulseBlockIndex = resolvedBlock
                    pulseUntilMs = SystemClock.elapsedRealtime() + 3_000L
                    readerUiHandler.postDelayed({
                        pulseBlockIndex = -1
                        pulseUntilMs = 0L
                        if (::blocksListView.isInitialized) {
                            for (i in 0 until blocksListView.childCount) {
                                val child = blocksListView.getChildAt(i) ?: continue
                                if (child.tag == "holos_pulse") {
                                    child.tag = null
                                    child.background = null
                                }
                            }
                        }
                    }, 3_000L)
                }

                viewportBlockIndex = resolvedBlock
                activeBlockIndex = resolvedBlock
                wordAnimator?.cancel()
                wordAnimator = null
                activeWordStart = -1
                activeWordEnd = -1
                if (openingFresh) readingSyncCheckpoint.restore(chapterIndex, resolvedBlock)
                chapterCommitCount.incrementAndGet()
                suppressViewportScroll = true
                val targetTopOffset = -blocksListView.paddingTop
                if (resolvedBlock in blocks.indices) {
                    pendingBlockAnchor.arm(loadGen, resolvedBlock, targetTopOffset)
                } else {
                    pendingBlockAnchor.cancelForNewChapter(loadGen)
                }
                blocksAdapter.notifyDataSetChanged()
                if (resolvedBlock in blocks.indices) {
                    blocksListView.setSelectionFromTop(resolvedBlock, targetTopOffset)
                    schedulePendingBlockAnchorCheck(loadGen)
                } else {
                    blocksListView.post { suppressViewportScroll = false }
                }
                if (::paginatedController.isInitialized && isPaginatedModeActive()) {
                    paginatedController.setChapterBlocks(blocks, resolvedBlock)
                }
                if (::fixedLayoutController.isInitialized) {
                    fixedLayoutController.onChapterCommitted(chapterIndex, epubMeta)
                }
                updatePageFooter(resolvedBlock, blocksListView.childCount.coerceAtLeast(1))
                saveProgress(resolvedBlock, com.holos.reader.tts.ProgressEvent.NAVIGATION)
                updateBookmarkIcon()
                onCommitted?.invoke()
                updateReturnNavChip()
                refreshBookScrubberUi()
                if (audioSheet.isVisible()) {
                    val overlayActive = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying
                    audioSheet.updateState(
                        activeBlockIndex,
                        overlayActive || controller.isPlaying,
                        if (overlayActive) mediaOverlayController.isPaused else controller.isPaused,
                    )
                }
                if (autoPlay &&
                    chapterAutoPlayGate.isStillValid(autoPlayEpoch) &&
                    blocks.isNotEmpty() &&
                    internalPreviewAudio.automaticPlaybackAllowed
                ) {
                    val speakStart = (resolvedBlock until blocks.size).firstOrNull { blocks[it].isSpeakable } ?: resolvedBlock
                    val delay = (playbackNotBeforeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    if (delay > 0L) {
                        val resume = Runnable {
                            delayedChapterPlayback = null
                            if (chapterLoadGen.get() == loadGen &&
                                chapterAutoPlayGate.isStillValid(autoPlayEpoch) &&
                                !isFinishing && !isDestroyed &&
                                !controller.isPlaying &&
                                (!::mediaOverlayController.isInitialized || !mediaOverlayController.isPlaying) &&
                                internalPreviewAudio.automaticPlaybackAllowed
                            ) {
                                startPlaybackAt(speakStart, isChapterEntry = isOverlayChapterEntry)
                            }
                        }
                        delayedChapterPlayback = resume
                        readerUiHandler.postDelayed(resume, delay)
                    } else {
                        startPlaybackAt(speakStart, isChapterEntry = isOverlayChapterEntry)
                    }
                }
            }
        }
    }

    private fun openAudioSheet() {
        miniPlayerPill.visibility = View.VISIBLE
        val overlayPlaying = mediaOverlayController.isPlaying
        if (overlayPlaying) {
            val (posMs, durMs) = mediaOverlayController.currentChapterTimingMs()
            audioSheet.updateOverlayTimingMs(posMs, durMs)
        } else {
            audioSheet.clearOverlayTimingMs()
        }
        audioSheet.show(
            bookTitle = book?.title.orEmpty(),
            chapterTitle = chapterTitle,
            coverBmp = coverBitmap,
            activeIdx = activeBlockIndex.coerceAtLeast(0),
            isPlaying = overlayPlaying || controller.isPlaying,
            isPaused = if (overlayPlaying) mediaOverlayController.isPaused else controller.isPaused,
        )
        updateReaderCanvasAccessibilityForOverlays()
    }

    private fun startPlaybackAt(
        blockIdx: Int,
        allowMeteredPcmFallbackOnce: Boolean = false,
        isPlainIdleResume: Boolean = false,
        isChapterEntry: Boolean = false,
    ) {
        activeMeteredPcmConsentDialog?.dismiss()
        activeMeteredPcmConsentDialog = null
        startPlaybackInternal(
            blockIdx,
            allowMeteredPcmFallbackOnce = allowMeteredPcmFallbackOnce,
            isPlainIdleResume = isPlainIdleResume,
            isChapterEntry = isChapterEntry,
        )
    }

    private fun seekPlaybackAt(blockIdx: Int) {
        if (currentBlocks.isEmpty() || chapterLoadPending) return
        val idx = blockIdx.coerceIn(0, currentBlocks.lastIndex)
        val overlayActive = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying
        when (com.holos.reader.tts.ReaderSeekIntentRouter.route(
            isMediaOverlayActive = overlayActive,
            isTtsPlaying = controller.isPlaying,
            isTtsPaused = controller.isPaused,
        )) {
            com.holos.reader.tts.SeekRouteOutcome.SMIL_SEEK -> {
                val overlay = currentChapterOverlay
                if (overlay != null) {
                    val chapterSnapshot = ParsedChapter(currentBlocks, currentAnchorToBlock, currentAnchorRanges)
                    val resolvedSeek = com.holos.reader.tts.MediaOverlayStartTargetResolver.resolveStartTarget(
                        doc = overlay,
                        chapter = chapterSnapshot,
                        chapterIndex = chapterIndex,
                        blockIndex = idx,
                        skipNotes = prefs.mediaOverlaySkipNotes,
                        isPlainIdleResume = false,
                        savedResume = null,
                    )
                    if (resolvedSeek !is com.holos.reader.tts.MediaOverlayStartTargetResolver.Resolution.Play) {
                        Toast.makeText(
                            this,
                            tr("Для цього абзацу немає авторського аудіо.", "No authored audio is available for this paragraph."),
                            Toast.LENGTH_SHORT,
                        ).show()
                        return
                    }
                    if (mediaOverlayController.seekToClip(resolvedSeek.clipIndex, allowSkippable = resolvedSeek.allowSkippableStart)) {
                        activeBlockIndex = idx
                        saveProgress(idx, com.holos.reader.tts.ProgressEvent.NAVIGATION)
                        val (posMs, durMs) = mediaOverlayController.currentChapterTimingMs()
                        ReaderAudioService.refresh(
                            context = this,
                            positionMs = posMs,
                            durationMs = durMs,
                            speed = mediaOverlayController.playbackSpeed,
                            owner = mediaOverlayController,
                            ownershipGen = activeOverlayOwnershipGen,
                        )
                        if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                            audioSheet.updateState(idx, mediaOverlayController.isPlaying, mediaOverlayController.isPaused)
                        }
                        return
                    }
                }
            }
            com.holos.reader.tts.SeekRouteOutcome.TTS_PAUSED_SEEK -> {
                cancelDelayedChapterPlayback()
                val pinnedWav = controller.explicitLocalWavForChapter(book?.id, chapterIndex)
                val offlineFile = pinnedWav ?: book?.let { TtsPlaybackController.offlineChapterFile(this, it.id, chapterIndex, prefs, currentBlocks) }
                val gen = controller.seekWhilePaused(
                    blocks = currentBlocks,
                    startBlockIndex = idx,
                    offlineWavFile = offlineFile,
                    remoteCacheBook = book?.let { it.id to chapterIndex },
                    bookLanguage = book?.language,
                    offlineOnly = pinnedWav != null,
                )
                if (gen > 0L) {
                    val prevActive = activeBlockIndex
                    activeBlockIndex = idx
                    refreshVisibleActiveNarrationBlock(prevActive, idx, isWordTick = false)
                    blocksAdapter.notifyDataSetChanged()
                    saveProgress(idx, com.holos.reader.tts.ProgressEvent.NAVIGATION)
                    val (posMs, durMs) = estimateChapterAudioTiming(idx)
                    val snippet = currentBlocks.getOrNull(idx)?.text?.trim()?.take(90)
                        ?.ifBlank { book?.title ?: "HolosReader" } ?: (book?.title ?: "HolosReader")
                    ReaderAudioService.refresh(
                        context = this,
                        title = snippet,
                        subtitle = chapterTitle,
                        positionMs = posMs,
                        durationMs = durMs,
                        speed = com.holos.reader.tts.MediaSessionClockPolicy.TTS_WALL_CLOCK_RATE,
                        owner = controller,
                        ownershipGen = activeTtsOwnershipGen,
                    )
                    if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                        audioSheet.updateState(idx, isPlaying = true, isPaused = true)
                    }
                    return
                }
            }
            com.holos.reader.tts.SeekRouteOutcome.TTS_ACTIVE_SEEK -> Unit
        }
        val pinnedWav = controller.explicitLocalWavForChapter(book?.id, chapterIndex)
        startPlaybackInternal(idx, explicitOfflineWavFile = pinnedWav, offlineOnly = pinnedWav != null)
    }

    private fun startPlaybackInternal(
        blockIdx: Int,
        allowMeteredPcmFallbackOnce: Boolean = false,
        explicitOfflineWavFile: java.io.File? = null,
        offlineOnly: Boolean = false,
        isPlainIdleResume: Boolean = false,
        isChapterEntry: Boolean = false,
    ) {
        if (currentBlocks.isEmpty() || chapterLoadPending) return
        cancelDelayedChapterPlayback()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIF)
        }
        val overlay = currentChapterOverlay
        if (!offlineOnly && prefs.audioPlaybackMode == com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY && overlay != null) {
            val chapterSnapshot = ParsedChapter(currentBlocks, currentAnchorToBlock, currentAnchorRanges)
            val clampedBlockIdx = blockIdx.coerceIn(0, currentBlocks.lastIndex)
            val savedResume = if (isPlainIdleResume) {
                book?.id?.let { com.holos.reader.tts.MediaOverlayResumeStore(this).load(it) }
            } else null
            when (val resolved = com.holos.reader.tts.MediaOverlayStartTargetResolver.resolveStartTarget(
                doc = overlay,
                chapter = chapterSnapshot,
                chapterIndex = chapterIndex,
                blockIndex = clampedBlockIdx,
                skipNotes = prefs.mediaOverlaySkipNotes,
                isPlainIdleResume = isPlainIdleResume,
                savedResume = savedResume,
                isChapterEntry = isChapterEntry,
            )) {
                is com.holos.reader.tts.MediaOverlayStartTargetResolver.Resolution.Play -> {
                    controller.stop()
                    startMediaOverlayPlayback(
                        clipIndex = resolved.clipIndex,
                        audioPositionMs = resolved.audioPositionMs,
                        skipNotes = prefs.mediaOverlaySkipNotes,
                        requireFocusGrant = true,
                        allowSkippableStart = resolved.allowSkippableStart,
                    )
                }
                is com.holos.reader.tts.MediaOverlayStartTargetResolver.Resolution.Unavailable -> {
                    val msg = when (resolved.reason) {
                        com.holos.reader.tts.MediaOverlayStartTargetResolver.UnavailableReason.UNMAPPED_BLOCK ->
                            tr("Для цього абзацу немає авторського аудіо.", "No authored audio is available for this paragraph.")
                        com.holos.reader.tts.MediaOverlayStartTargetResolver.UnavailableReason.NO_PLAYABLE_CLIPS ->
                            tr("У цьому розділі немає доступних фрагментів авторського аудіо.", "No playable authored audio clips are available in this chapter.")
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        if (::mediaOverlayController.isInitialized) mediaOverlayController.stop()
        val idx = blockIdx.coerceIn(0, currentBlocks.lastIndex)
        activeBlockIndex = idx
        miniPlayerPill.visibility = View.VISIBLE
        saveProgress(idx, com.holos.reader.tts.ProgressEvent.NAVIGATION)
        val offlineFile = explicitOfflineWavFile ?: book?.let {
            TtsPlaybackController.resolveValidOfflineChapterFile(this, it.id, chapterIndex, prefs, currentBlocks)
                ?: TtsPlaybackController.offlineChapterFile(this, it.id, chapterIndex, prefs, currentBlocks)
        }
        val expectedLocalDigest = if (explicitOfflineWavFile == null) {
            com.holos.reader.tts.AudioCacheRecipe.chapterContentDigest(currentBlocks).takeIf { it.isNotEmpty() }
        } else null
        val gen = controller.startFrom(
            currentBlocks, idx, offlineWavFile = offlineFile, requireFocusGrant = true,
            remoteCacheBook = book?.let { it.id to chapterIndex },
            bookLanguage = book?.language,
            allowMeteredPcmFallbackOnce = allowMeteredPcmFallbackOnce,
            offlineOnly = offlineOnly,
            expectedContentDigest = expectedLocalDigest,
        )
        if (gen > 0L) {
            val ownerGen = claimAudioServiceOwnership(controller)
            playbackStartCount.incrementAndGet()
            val (posMs, durMs) = estimateChapterAudioTiming(idx)
            val snippet = currentBlocks.getOrNull(idx)?.text?.trim()?.take(90)
                ?.ifBlank { book?.title ?: "HolosReader" } ?: (book?.title ?: "HolosReader")
            ReaderAudioService.start(
                context = this,
                title = snippet,
                subtitle = chapterTitle,
                bookId = book?.id,
                album = book?.title,
                positionMs = posMs,
                durationMs = durMs,
                speed = com.holos.reader.tts.MediaSessionClockPolicy.TTS_WALL_CLOCK_RATE,
                sessionGen = gen,
                ownershipGen = ownerGen,
            )
        }
    }

    private fun stopNarration(
        stopService: Boolean = true,
        expectedOwnershipGen: Long? = null,
        preserveBackgroundSleepAnchor: Boolean = false,
    ) {
        if (!preserveBackgroundSleepAnchor) pendingBackgroundSleepAnchor = null
        pendingPausedRestartAnchor = null
        val moCtrl = if (::mediaOverlayController.isInitialized) mediaOverlayController else null
        com.holos.reader.tts.ReaderNarrationStopCoordinator.stopActiveNarration(
            ttsController = if (::controller.isInitialized) controller else null,
            mediaOverlayController = moCtrl,
            onBeforeStop = {
                cancelDelayedChapterPlayback()
                sessionTracker.setAudioBuffering(false)
                sessionTracker.setAudioPlaying(false)
            },
            onStopServiceForOwner = { owner ->
                if (stopService) {
                    ReaderAudioService.stopIfOwner(
                        this,
                        owner,
                        expectedOwnershipGeneration = expectedOwnershipGen,
                    )
                }
            },
            onAfterStopUi = {
                followAudio = true
                updateFollowAudioChip()
                miniPlayerPill.visibility = View.GONE
                miniPlayBtn.setImageResource(R.drawable.ic_play)
                miniPlayBtn.contentDescription = tr("Відтворити", "Play")
                if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                    audioSheet.updateState(activeBlockIndex.coerceAtLeast(0), isPlaying = false, isPaused = false)
                }
                saveProgress(activeBlockIndex.coerceAtLeast(0), com.holos.reader.tts.ProgressEvent.CHECKPOINT)
            },
        )
    }

    private fun togglePlayPause() {
        if (::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying) {
            if (mediaOverlayController.isPaused) {
                internalPreviewAudio.bookPlaybackRequested()
                ReaderAudioService.requestResume(this)
            } else {
                ReaderAudioService.clearPendingAutoResume()
                mediaOverlayController.pauseIfPlaying()
            }
            return
        }
        if (controller.isPlaying) {
            if (controller.isPaused) {
                ReaderAudioService.requestResume(this)
            } else {
                ReaderAudioService.clearPendingAutoResume()
                controller.pauseIfPlaying()
            }
        } else {
            val bId = book?.id
            val pendingRestart = pendingPausedRestartAnchor?.takeIf { it.first == bId && it.second == chapterIndex }
            val pendingSleep = pendingBackgroundSleepAnchor?.takeIf { it.first == bId && it.second == chapterIndex }
            pendingPausedRestartAnchor = null
            pendingBackgroundSleepAnchor = null
            val target = pendingRestart?.third
                ?: pendingSleep?.third
                ?: com.holos.reader.tts.ReadingProgressPolicy.resolveIdlePlayBlock(
                    blocks = currentBlocks,
                    viewportBlockIndex = viewportBlockIndex,
                    activeBlockIndex = activeBlockIndex,
                    isResumingPaused = false,
                )
            startPlaybackAt(target, isPlainIdleResume = pendingRestart == null)
        }
    }

    data class MediaOverlayUiSnapshot(
        val audioMode: com.holos.reader.tts.AudioPlaybackMode,
        val hasChapterOverlay: Boolean,
        val chapterIndex: Int,
        val clipIndex: Int,
        val clipFragment: String?,
        val audioPositionMs: Long,
        val activeBlockIndex: Int,
        val activeWordStart: Int,
        val activeWordEnd: Int,
        val renderedHighlightStart: Int,
        val renderedHighlightEnd: Int,
        val renderedHighlightedText: String?,
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val speed: Float,
        val skipNotes: Boolean,
        val canReturnFromNote: Boolean,
        val fallbackCount: Int,
        val lastFallbackReason: String?,
    )

    private val mediaOverlayListener = object : com.holos.reader.tts.MediaOverlayPlaybackController.Listener {
        override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {
            sessionTracker.setAudioPlaying(isPlaying && !isPaused && mediaOverlayController.isActuallyPlaying)
            val callbackGen = mediaOverlayController.currentSessionGeneration
            runOnUiThread {
                if (isFinishing || isDestroyed || mediaOverlayController.currentSessionGeneration != callbackGen) return@runOnUiThread
                if (!isPlaying) followAudio = true
                updateFollowAudioChip()
                miniPlayBtn.setImageResource(if (isPlaying && !isPaused) R.drawable.ic_pause else R.drawable.ic_play)
                miniPlayBtn.contentDescription = if (isPlaying && !isPaused) tr("Пауза", "Pause") else tr("Відтворити", "Play")
                if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                    audioSheet.updateState(activeBlockIndex.coerceAtLeast(0), isPlaying, isPaused)
                }
                val (posMs, durMs) = mediaOverlayController.currentChapterTimingMs()
                val snippet = currentBlocks.getOrNull(activeBlockIndex)?.text?.trim()?.take(90)
                    ?.ifBlank { book?.title ?: "HolosReader" } ?: (book?.title ?: "HolosReader")
                if (isPlaying) {
                    ReaderAudioService.refresh(
                        context = this@ReaderActivity,
                        title = snippet,
                        subtitle = "$chapterTitle · Media Overlay",
                        album = book?.title,
                        positionMs = posMs,
                        durationMs = durMs,
                        speed = mediaOverlayController.playbackSpeed,
                        owner = mediaOverlayController,
                        ownershipGen = activeOverlayOwnershipGen,
                    )
                } else if (!controller.isPlaying) {
                    ReaderAudioService.stopIfOwner(this@ReaderActivity, mediaOverlayController)
                }
            }
        }

        override fun onActiveClipChanged(
            clip: com.holos.reader.epub.MediaOverlayClip,
            target: com.holos.reader.epub.ResolvedClipTarget?,
            chapterPositionMs: Long,
            totalDurationMs: Long,
        ) {
            val callbackGen = mediaOverlayController.currentSessionGeneration
            runOnUiThread {
                if (isFinishing || isDestroyed || mediaOverlayController.currentSessionGeneration != callbackGen) return@runOnUiThread
                wordAnimator?.cancel()
                wordAnimator = null
                val prevActive = activeBlockIndex
                if (target != null && target.blockIndex in currentBlocks.indices) {
                    activeBlockIndex = target.blockIndex
                    activeWordStart = target.startOffset
                    activeWordEnd = target.endOffset
                    activeWordAlpha = 1.0f
                    saveProgress(target.blockIndex, com.holos.reader.tts.ProgressEvent.CHECKPOINT)
                    if (isUiVisible) {
                        refreshVisibleActiveNarrationBlock(prevActive, target.blockIndex, isWordTick = false)
                        if (::audioSheet.isInitialized) {
                            val (clipPosMs, clipDurMs) = mediaOverlayController.currentChapterTimingMs()
                            audioSheet.updateOverlayTimingMs(clipPosMs, clipDurMs)
                            if (audioSheet.isVisible()) {
                                audioSheet.updateState(target.blockIndex, mediaOverlayController.isPlaying, mediaOverlayController.isPaused)
                                audioSheet.updateActiveWord(target.startOffset, target.endOffset)
                            }
                        }
                    }
                }
                val snippet = currentBlocks.getOrNull(activeBlockIndex)?.text?.trim()?.take(90)
                    ?.ifBlank { book?.title ?: "HolosReader" } ?: (book?.title ?: "HolosReader")
                if (mediaOverlayController.isPlaying) {
                    ReaderAudioService.refresh(
                        context = this@ReaderActivity,
                        title = snippet,
                        subtitle = "$chapterTitle · Media Overlay",
                        album = book?.title,
                        positionMs = chapterPositionMs,
                        durationMs = totalDurationMs,
                        speed = mediaOverlayController.playbackSpeed,
                        owner = mediaOverlayController,
                        ownershipGen = activeOverlayOwnershipGen,
                    )
                }
            }
        }

        override fun onMissingAudioFallback(event: com.holos.reader.tts.MediaOverlayFallbackEvent) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                lastOverlayFallback = event
                if (!event.recoveredBySkipping) {
                    Toast.makeText(
                        this@ReaderActivity,
                        tr(
                            "Аудіо Media Overlay недоступне; доступний синтез мовлення (TTS).",
                            "Media Overlay audio unavailable; synthesized TTS remains available.",
                        ),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        override fun onChapterFinished() {
            sessionTracker.setAudioPlaying(false)
            val callbackGen = mediaOverlayController.currentSessionGeneration
            runOnUiThread {
                if (isFinishing || isDestroyed || mediaOverlayController.currentSessionGeneration != callbackGen) return@runOnUiThread
                saveProgress(activeBlockIndex.coerceAtLeast(0), com.holos.reader.tts.ProgressEvent.AUDIO_CHAPTER_COMPLETE)
                val stoppedForSleep = sleepAndLoopCoordinator.consumeChapterEndStop()
                val nextLinear = nextLinearChapterIndex.takeIf { !stoppedForSleep && prefs.autoAdvanceChapter }
                if (nextLinear != null) {
                    loadChapter(nextLinear, scrollToBlock = 0, autoPlay = true, isOverlayChapterEntry = true)
                } else {
                    ReaderAudioService.stopIfOwner(this@ReaderActivity, mediaOverlayController)
                    miniPlayBtn.setImageResource(R.drawable.ic_play)
                    if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                        audioSheet.updateState(activeBlockIndex.coerceAtLeast(0), isPlaying = false, isPaused = false)
                    }
                }
            }
        }

        override fun onError(message: String) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this@ReaderActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun setAudioPlaybackMode(mode: com.holos.reader.tts.AudioPlaybackMode) {
        prefs.audioPlaybackMode = mode
        if (::sleepAndLoopCoordinator.isInitialized) {
            sleepAndLoopCoordinator.onAudioModeChanged()
        }
        val displaceTts = (mode == com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY ||
            controller.explicitLocalWavForChapter(book?.id, chapterIndex) != null) &&
            (::controller.isInitialized && (controller.isPlaying || controller.isPaused || ReaderAudioService.currentOwnershipGenerationIfOwner(controller) > 0L))
        val displaceOverlay = mode != com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY &&
            ::mediaOverlayController.isInitialized &&
            (mediaOverlayController.isPlaying || mediaOverlayController.isPaused || ReaderAudioService.currentOwnershipGenerationIfOwner(mediaOverlayController) > 0L)
        if (displaceTts || displaceOverlay) {
            stopNarration(stopService = true)
        } else {
            if (mode == com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY ||
                controller.explicitLocalWavForChapter(book?.id, chapterIndex) != null
            ) {
                controller.stop()
            }
            if (mode != com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY && ::mediaOverlayController.isInitialized) {
                mediaOverlayController.stop()
            }
        }
    }

    fun currentAudioPlaybackMode(): com.holos.reader.tts.AudioPlaybackMode = prefs.audioPlaybackMode

    fun hasCurrentChapterMediaOverlay(): Boolean = currentChapterOverlay != null

    private fun claimAudioServiceOwnership(owner: com.holos.reader.tts.MediaPlaybackController): Long {
        val isOverlay = ::mediaOverlayController.isInitialized && owner === mediaOverlayController
        val genHolder = java.util.concurrent.atomic.AtomicLong(0L)
        val expectedGenProvider = { genHolder.get() }
        val gen = ReaderAudioService.claimOwnership(
            controller = owner,
            notificationTargetActivity = ReaderActivity::class.java,
            onSkipNext = {
                val expectedGen = expectedGenProvider()
                runOnUiThread {
                    if (isFinishing || isDestroyed || !ReaderAudioService.isCurrentOwner(owner, expectedGen.takeIf { it > 0L })) {
                        return@runOnUiThread
                    }
                    if (isOverlay) {
                        if (::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying) {
                            mediaOverlayController.jumpClip(+1)
                        }
                    } else {
                        jumpBlock(+1)
                    }
                }
            },
            onSkipPrev = {
                val expectedGen = expectedGenProvider()
                runOnUiThread {
                    if (isFinishing || isDestroyed || !ReaderAudioService.isCurrentOwner(owner, expectedGen.takeIf { it > 0L })) {
                        return@runOnUiThread
                    }
                    if (isOverlay) {
                        if (::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying) {
                            mediaOverlayController.jumpClip(-1)
                        }
                    } else {
                        jumpBlock(-1)
                    }
                }
            },
            onSeekFraction = { frac ->
                val expectedGen = expectedGenProvider()
                runOnUiThread {
                    if (isFinishing || isDestroyed || !ReaderAudioService.isCurrentOwner(owner, expectedGen.takeIf { it > 0L })) {
                        return@runOnUiThread
                    }
                    if (isOverlay) {
                        if (::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying) {
                            mediaOverlayController.seekToFraction(frac)
                        }
                    } else if (!chapterLoadPending && controller.isPlaying && currentBlocks.isNotEmpty()) {
                        val target = chapterTimeline.blockIndexForFraction(frac)
                        seekPlaybackAt(target)
                    }
                }
            },
            onStop = {
                val expectedGen = expectedGenProvider()
                runOnUiThread {
                    if (isFinishing || isDestroyed || !ReaderAudioService.isCurrentOwner(owner, expectedGen.takeIf { it > 0L })) {
                        return@runOnUiThread
                    }
                    stopNarration(
                        stopService = false,
                        expectedOwnershipGen = expectedGen.takeIf { it > 0L },
                    )
                }
            },
        )
        genHolder.set(gen)
        if (isOverlay) {
            activeOverlayOwnershipGen = gen
        } else {
            activeTtsOwnershipGen = gen
        }
        return gen
    }

    fun startMediaOverlayPlayback(
        clipIndex: Int? = null,
        audioPositionMs: Long? = null,
        skipNotes: Boolean = prefs.mediaOverlaySkipNotes,
        requireFocusGrant: Boolean = false,
        allowSkippableStart: Boolean = false,
    ): Long {
        val b = book ?: return 0L
        val overlay = currentChapterOverlay ?: return 0L
        if (overlay.clips.isEmpty()) return 0L
        internalPreviewAudio.bookPlaybackRequested()
        controller.stop()
        prefs.audioPlaybackMode = com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY
        prefs.mediaOverlaySkipNotes = skipNotes
        miniPlayerPill.visibility = View.VISIBLE
        val resumeState = if (clipIndex == null && audioPositionMs == null) {
            com.holos.reader.tts.MediaOverlayResumeStore(this).load(b.id)
                ?.takeIf { it.chapterIndex == chapterIndex }
        } else null
        val resolvedClip = clipIndex ?: resumeState?.clipIndex ?: 0
        val resolvedPosMs = audioPositionMs ?: resumeState?.audioPositionMs
        val chapterSnapshot = ParsedChapter(currentBlocks, currentAnchorToBlock, currentAnchorRanges)
        var ownerGen = if (!requireFocusGrant) {
            claimAudioServiceOwnership(mediaOverlayController)
        } else 0L
        val gen = mediaOverlayController.startOverlay(
            bookId = b.id,
            epubFile = db.getBookFile(b),
            doc = overlay,
            chapter = chapterSnapshot,
            startClipIndex = resolvedClip,
            initialAudioPositionMs = resolvedPosMs,
            speed = prefs.speechSpeed,
            skipNotes = skipNotes,
            requireFocusGrant = requireFocusGrant,
            allowSkippableStart = allowSkippableStart,
        )
        if (gen > 0L) {
            if (ownerGen == 0L) {
                ownerGen = claimAudioServiceOwnership(mediaOverlayController)
            }
            val (posMs, durMs) = mediaOverlayController.currentChapterTimingMs()
            val snippet = currentBlocks.getOrNull(activeBlockIndex.coerceAtLeast(0))?.text?.trim()?.take(90)
                ?.ifBlank { b.title } ?: b.title
            ReaderAudioService.start(
                context = this,
                title = snippet,
                subtitle = "$chapterTitle · Media Overlay",
                bookId = b.id,
                album = b.title,
                positionMs = posMs,
                durationMs = durMs,
                speed = prefs.speechSpeed,
                sessionGen = if (requireFocusGrant) gen else 0L,
                ownershipGen = ownerGen,
            )
        }
        return gen
    }

    fun seekMediaOverlayToPositionMs(chapterPositionMs: Long): Boolean =
        ::mediaOverlayController.isInitialized && mediaOverlayController.seekToChapterPositionMs(chapterPositionMs)

    fun seekMediaOverlayToClip(clipIndex: Int, audioPositionMs: Long? = null): Boolean =
        ::mediaOverlayController.isInitialized && mediaOverlayController.seekToClip(clipIndex, audioPositionMs)

    fun jumpToMediaOverlayNote(fragmentId: String): Boolean {
        val overlay = currentChapterOverlay ?: return false
        val noteClip = com.holos.reader.epub.EpubMediaOverlayParser.findClipForFragment(overlay, fragmentId) ?: return false
        return ::mediaOverlayController.isInitialized && mediaOverlayController.jumpToNoteClip(noteClip.index)
    }

    fun returnFromMediaOverlayNote(): Boolean =
        ::mediaOverlayController.isInitialized && mediaOverlayController.returnFromNoteClip()

    fun escapeMediaOverlayStructure(): Boolean =
        ::mediaOverlayController.isInitialized && mediaOverlayController.escapeCurrentStructure()

    fun setMediaOverlaySpeed(speed: Float) {
        prefs.speechSpeed = speed
        if (::mediaOverlayController.isInitialized) {
            mediaOverlayController.setPlaybackSpeed(speed)
        }
    }

    fun pauseMediaOverlay() {
        if (::mediaOverlayController.isInitialized) mediaOverlayController.pauseIfPlaying()
    }

    fun resumeMediaOverlay(): Boolean =
        ::mediaOverlayController.isInitialized && mediaOverlayController.resumeIfPaused()

    fun mediaOverlayDiagnosticsSnapshot(): MediaOverlayUiSnapshot {
        val first = if (::blocksListView.isInitialized) blocksListView.firstVisiblePosition else 0
        val child = if (::blocksListView.isInitialized && activeBlockIndex >= 0) {
            blocksListView.getChildAt(activeBlockIndex - first) as? HighlightTextView
        } else null
        val renderedRange = child?.currentWordHighlightRange()
        val renderedText = if (renderedRange != null) {
            val txt = child.text?.toString().orEmpty()
            if (renderedRange.first in txt.indices && renderedRange.last in txt.indices) {
                txt.substring(renderedRange.first, renderedRange.last + 1)
            } else null
        } else null
        val mo = if (::mediaOverlayController.isInitialized) mediaOverlayController else null
        val fallbacks = mo?.recordedFallbacks.orEmpty()
        return MediaOverlayUiSnapshot(
            audioMode = prefs.audioPlaybackMode,
            hasChapterOverlay = currentChapterOverlay != null,
            chapterIndex = chapterIndex,
            clipIndex = mo?.currentClipIndex ?: -1,
            clipFragment = mo?.currentClip?.textFragment,
            audioPositionMs = mo?.currentAudioPositionMs() ?: 0L,
            activeBlockIndex = activeBlockIndex,
            activeWordStart = activeWordStart,
            activeWordEnd = activeWordEnd,
            renderedHighlightStart = renderedRange?.first ?: -1,
            renderedHighlightEnd = renderedRange?.let { it.last + 1 } ?: -1,
            renderedHighlightedText = renderedText,
            isPlaying = mo?.isPlaying == true,
            isPaused = mo?.isPaused == true,
            speed = mo?.playbackSpeed ?: prefs.speechSpeed,
            skipNotes = mo?.isSkipNotesEnabled ?: prefs.mediaOverlaySkipNotes,
            canReturnFromNote = mo?.canReturnFromNote == true,
            fallbackCount = fallbacks.size,
            lastFallbackReason = lastOverlayFallback?.reason ?: fallbacks.lastOrNull()?.reason,
        )
    }

    private fun jumpBlock(delta: Int) {
        if (currentBlocks.isEmpty()) return
        val overlayActive = ::mediaOverlayController.isInitialized &&
            (mediaOverlayController.isPlaying || mediaOverlayController.isPaused)
        val overlay = currentChapterOverlay
        if (overlayActive && overlay != null) {
            val chapterSnapshot = ParsedChapter(currentBlocks, currentAnchorToBlock, currentAnchorRanges)
            val targetClip = com.holos.reader.tts.MediaOverlayStartTargetResolver.resolveRelativeParagraphTarget(
                doc = overlay,
                chapter = chapterSnapshot,
                currentBlockIndex = activeBlockIndex.coerceAtLeast(0),
                delta = delta,
                skipNotes = prefs.mediaOverlaySkipNotes,
            ) ?: return
            if (mediaOverlayController.seekToClip(targetClip, allowSkippable = false)) {
                val targetBlock = com.holos.reader.epub.EpubMediaOverlayParser.resolveClipInChapter(
                    overlay.clips[targetClip],
                    chapterSnapshot,
                    overlay.spineIndex,
                    overlay.spineHref,
                )?.blockIndex
                if (targetBlock != null) {
                    activeBlockIndex = targetBlock
                    saveProgress(targetBlock, com.holos.reader.tts.ProgressEvent.NAVIGATION)
                    val (posMs, durMs) = mediaOverlayController.currentChapterTimingMs()
                    ReaderAudioService.refresh(
                        context = this,
                        positionMs = posMs,
                        durationMs = durMs,
                        speed = mediaOverlayController.playbackSpeed,
                        owner = mediaOverlayController,
                        ownershipGen = ReaderAudioService.currentOwnershipGenerationIfOwner(mediaOverlayController),
                    )
                    if (::audioSheet.isInitialized && audioSheet.isVisible()) {
                        audioSheet.updateState(targetBlock, mediaOverlayController.isPlaying, mediaOverlayController.isPaused)
                    }
                }
            }
            return
        }
        val target = com.holos.reader.tts.NarrationPlan.adjacentSpokenBlock(
            blocks = currentBlocks,
            currentBlockIndex = activeBlockIndex.coerceAtLeast(0),
            delta = delta,
        )
        seekPlaybackAt(target)
    }

    private fun edgeChapter(direction: Int): Int? {
        if (!contentCommitted || chapterLoadPending) return null
        return if (direction < 0) previousLinearChapterIndex else nextLinearChapterIndex
    }

    private fun isOverlaySheetVisible(): Boolean =
        (::tocSheet.isInitialized && tocSheet.isVisible()) ||
            (::audioSheet.isInitialized && audioSheet.isVisible())

    private fun hasActiveTextSelectionInTree(view: View): Boolean {
        if (view is TextView && view.hasSelection()) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasActiveTextSelectionInTree(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun hasActiveReaderTextSelection(): Boolean {
        val listHasSel = ::blocksListView.isInitialized && hasActiveTextSelectionInTree(blocksListView)
        val paginatedHasSel = ::paginatedController.isInitialized &&
            paginatedController.rootView.visibility == View.VISIBLE &&
            paginatedController.hasActiveTextSelection()
        return listHasSel || paginatedHasSel
    }

    internal data class GestureDiagnosticSnapshot(
        val chapterIndex: Int,
        val viewportBlockIndex: Int,
        val activeBlockIndex: Int,
        val savedChapterIndex: Int,
        val savedBlockIndex: Int,
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val narrationGeneration: Long,
        val queuedNextBlock: Int,
        val consumedFrames: Long,
        val producedFrames: Long,
        val chapterCommitCount: Int,
        val playbackStartCount: Int,
    )

    internal fun captureGestureDiagnosticSnapshot(): GestureDiagnosticSnapshot {
        val saved = book?.id?.let { db.getBookForReader(it) }
        return GestureDiagnosticSnapshot(
            chapterIndex = chapterIndex,
            viewportBlockIndex = viewportBlockIndex,
            activeBlockIndex = activeBlockIndex,
            savedChapterIndex = saved?.lastChapterIndex ?: -1,
            savedBlockIndex = saved?.lastBlockIndex ?: -1,
            isPlaying = ::controller.isInitialized && controller.isPlaying,
            isPaused = ::controller.isInitialized && controller.isPaused,
            narrationGeneration = if (::controller.isInitialized) controller.currentSessionGeneration else 0L,
            queuedNextBlock = if (::controller.isInitialized) controller.queuedNextBlockIndex else -1,
            consumedFrames = if (::controller.isInitialized) controller.consumedFrames else 0L,
            producedFrames = if (::controller.isInitialized) controller.producedFrames else 0L,
            chapterCommitCount = chapterCommitCount.get(),
            playbackStartCount = playbackStartCount.get(),
        )
    }

    internal fun startPlaybackForTest(blockIdx: Int) = startPlaybackAt(blockIdx)
    internal fun pausePlaybackForTest() {
        if (::controller.isInitialized) controller.pauseIfPlaying(immediate = true)
    }
    internal fun stopPlaybackForTest() {
        if (::controller.isInitialized) controller.stop()
    }
    internal fun currentBlocksForTest(): List<ReaderBlock> = currentBlocks
    internal fun isRtlForTest(): Boolean = isReaderContentRtl()
    internal fun currentWritingModeForTest(): com.holos.reader.epub.WritingModeHint = currentChapterWritingMode
    internal fun currentCssDiagnosticsForTest(): com.holos.reader.epub.CssStyleDiagnostics = currentCssDiagnostics
    internal fun currentTypographyNoticeForTest(): com.holos.reader.epub.ReaderTypographyNotice.Notice? = currentTypographyNotice

    private fun refreshTypographyNoticeUi() {
        val en = AppStrings.isEnglish(this)
        val notice = com.holos.reader.epub.ReaderTypographyNotice.build(
            writingMode = currentChapterWritingMode,
            diagnostics = currentCssDiagnostics,
            embeddedFontFallbackUsed = epubSession?.embeddedFontFallbackUsed == true && !prefs.overrideBookFont,
            respectPublisherStyles = prefs.respectPublisherStyles,
            en = en,
        )
        currentTypographyNotice = notice
        if (!::typographyNoticeTv.isInitialized) return
        // Keep routine publisher CSS simplifications (e.g. display: flex/grid) in diagnostics
        // without cluttering the reading header; only show an inline banner for vertical fallback.
        val bannerText = if (notice != null && notice.hasVerticalFallback && !typographyNoticeDismissedForBook) {
            val modeLabel = if (currentChapterWritingMode == com.holos.reader.epub.WritingModeHint.VERTICAL_LR) {
                "vertical-lr"
            } else {
                "vertical-rl"
            }
            if (en) {
                "Vertical writing ($modeLabel) shown in horizontal reflow"
            } else {
                "Вертикальне письмо ($modeLabel) показано в горизонтальному режимі"
            }
        } else {
            null
        }
        if (bannerText == null) {
            typographyNoticeTv.visibility = View.GONE
            typographyNoticeTv.text = ""
        } else {
            typographyNoticeTv.text = bannerText
            val dismissHint = if (en) "Tap to dismiss" else "Торкніться, щоб сховати"
            typographyNoticeTv.contentDescription = "$bannerText. $dismissHint"
            typographyNoticeTv.visibility = View.VISIBLE
        }
    }
    internal fun capturePaginationDiagnosticSnapshot(): PaginatedDiagnosticSnapshot =
        paginatedController.diagnosticSnapshot()
    internal fun setLayoutModeForTest(mode: ReaderLayoutMode) {
        prefs.readerLayoutModeEnum = mode
        applyTheme()
    }
    internal fun setPaginatedViewportForTest(widthPx: Int?, heightPx: Int?) {
        paginatedController.setViewportOverrideForTest(widthPx, heightPx)
    }
    internal fun turnPageForTest(delta: Int): PaginatedTurnOutcome =
        paginatedController.turnPage(delta, fromUserGesture = true, announceForA11y = false)
    internal fun simulateWordTickForTest(blockIdx: Int, start: Int, end: Int) {
        activeBlockIndex = blockIdx
        onActiveWordChanged(blockIdx, start, end)
    }
    internal fun scrollStationaryRedrawSkippedForTest(): Int = scrollStationaryRedrawSkippedCount
    internal fun toggleBookmarkForTest() = toggleCurrentBookmark()
    private fun applyCommittedFontSize(sizeSp: Float) {
        writeQuickTypography { prefs.fontSizeSp = sizeSp }
        if (::quickFontSlider.isInitialized) {
            quickFontSlider.setCurrentValue(prefs.fontSizeSp)
        }
        commitBlocksRelayout()
    }

    internal fun setFontSizeForTest(sizeSp: Float) = applyCommittedFontSize(sizeSp)

    private fun isReaderContentRtl(): Boolean {
        if (epubMeta?.rendition?.pageProgressionDirection?.isRtl() == true) {
            return true
        }
        if (::chapterPullLayout.isInitialized && chapterPullLayout.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            return true
        }
        val opfDir = epubSession?.resolvePageProgressionDirection()
        if (opfDir == com.holos.reader.epub.TextDirectionHint.RTL) {
            return true
        }
        if (currentChapterWritingMode == com.holos.reader.epub.WritingModeHint.VERTICAL_RL) {
            return true
        }
        val sample = currentBlocks.take(12)
        val rtlCount = sample.count { it.dir == com.holos.reader.epub.TextDirectionHint.RTL }
        val ltrCount = sample.count { it.dir == com.holos.reader.epub.TextDirectionHint.LTR }
        return rtlCount > 0 && rtlCount >= ltrCount
    }

    private fun notifyChapterBoundary(direction: ChapterSwipeDirection) {
        if (direction == ChapterSwipeDirection.NONE) return
        val msg = when (direction) {
            ChapterSwipeDirection.PREVIOUS -> tr("Початок книги", "Beginning of book")
            ChapterSwipeDirection.NEXT -> tr("Кінець книги", "End of book")
            ChapterSwipeDirection.NONE -> return
        }
        if (prefs.hapticFeedback && ::blocksListView.isInitialized) {
            blocksListView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
        if (::chapterPullLayout.isInitialized) {
            chapterPullLayout.announceForAccessibility(msg)
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun jumpChapter(targetIndex: Int, autoPlay: Boolean) {
        val b = book ?: return
        val delta = targetIndex - chapterIndex
        val resolved = if (delta == 1 || delta == -1) {
            db.findNextLinearChapter(b.id, chapterIndex, delta)
        } else {
            targetIndex.takeIf { it in 0 until b.chapterCount }
        }
        if (resolved == null) {
            Toast.makeText(this, tr("Це крайній розділ книги", "Reached the boundary chapter"), Toast.LENGTH_SHORT).show()
            return
        }
        val isOverlayEntry = autoPlay && prefs.audioPlaybackMode == com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY
        loadChapter(resolved, scrollToBlock = 0, autoPlay = autoPlay, isOverlayChapterEntry = isOverlayEntry)
    }

    private fun saveProgress(
        blockIdx: Int = currentAnchorBlock(),
        event: com.holos.reader.tts.ProgressEvent,
    ) {
        val b = book ?: return
        if (!contentCommitted) return
        val delta = sessionTracker.flushDelta()
        val isFinalLinear = currentChapterIsLinear && nextLinearChapterIndex == null
        val reachedEnd = com.holos.reader.tts.ReadingProgressPolicy.shouldMarkFinished(
            event = event,
            chapterIndex = chapterIndex,
            chapterCount = b.chapterCount,
            blockIndex = blockIdx,
            lastBlockIndex = currentBlocks.lastIndex,
            isFinalLinearChapter = isFinalLinear,
        )
        val chapter = chapterIndex
        when (readingSyncCheckpoint.classifySave(chapter, blockIdx)) {
            com.holos.reader.remote.PositionSaveAction.RECORD_TIME_ONLY -> {
                // R600: Idle/unchanged checkpoint must not overwrite a newer foreground-synced
                // position in SQLite or pendingPositions; only flush reading time / status.
                db.enqueueReadingTime(
                    bookId = b.id,
                    addSeconds = delta.totalSeconds,
                    reachedEnd = reachedEnd,
                    markOpened = event == com.holos.reader.tts.ProgressEvent.NAVIGATION,
                    addReadingSeconds = delta.readingSeconds,
                    addListeningSeconds = delta.listeningSeconds,
                )
            }
            com.holos.reader.remote.PositionSaveAction.SAVE_AND_SYNC -> {
                db.enqueueProgress(
                    bookId = b.id,
                    chapterIndex = chapter,
                    blockIndex = blockIdx,
                    addSeconds = delta.totalSeconds,
                    reachedEnd = reachedEnd,
                    event = event,
                    addReadingSeconds = delta.readingSeconds,
                    addListeningSeconds = delta.listeningSeconds,
                )
                ReaderSyncController.onPositionUpdated(applicationContext, b, chapter, blockIdx) {
                    currentBlocks.getOrNull(blockIdx)?.let { block ->
                        PublicationLocatorResolver.capturePosition(b.id, b.contentSha256, currentChapterSpine, chapter, block)
                    }
                }
            }
        }
    }

    // --- TtsPlaybackController.Listener ---

    override fun onAudioBufferingChanged(generation: Long, isBuffering: Boolean) {
        if (controller.currentSessionGeneration == generation) {
            sessionTracker.setAudioBuffering(isBuffering)
        }
    }

    override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {
        val callbackGeneration = controller.currentSessionGeneration
        runOnUiThread {
            if (isFinishing || isDestroyed || controller.currentSessionGeneration != callbackGeneration) return@runOnUiThread
            // An audio-thread block update can arrive after a keyboard pause within the same session.
            if (isPlaying != controller.isPlaying || isPaused != controller.isPaused) return@runOnUiThread
            val isPreparing = statusText.contains("Підготовка") || statusText.contains("Preparing")
            if (!isPlaying || isPaused) sessionTracker.setAudioBuffering(false)
            sessionTracker.setAudioPlaying(isPlaying && !isPaused && !isPreparing)
            if (!isPlaying) followAudio = true
            updateFollowAudioChip()
            miniPlayBtn.setImageResource(if (isPlaying && !isPaused) R.drawable.ic_pause else R.drawable.ic_play)
            miniPlayBtn.contentDescription = if (isPlaying && !isPaused) tr("Пауза", "Pause") else tr("Відтворити", "Play")
            if (audioSheet.isVisible()) {
                audioSheet.updateState(activeBlockIndex, isPlaying, isPaused)
            }
            val (posMs, durMs) = estimateChapterAudioTiming(activeBlockIndex.coerceAtLeast(0))
            val snippet = currentBlocks.getOrNull(activeBlockIndex)?.text?.trim()?.take(90)
                ?.ifBlank { book?.title ?: "HolosReader" } ?: (book?.title ?: "HolosReader")
            if (isPlaying && !isPreparing) {
                ReaderAudioService.refresh(
                    context = this,
                    title = snippet,
                    subtitle = chapterTitle,
                    album = book?.title,
                    positionMs = posMs,
                    durationMs = durMs,
                    speed = com.holos.reader.tts.MediaSessionClockPolicy.TTS_WALL_CLOCK_RATE,
                    owner = controller,
                    ownershipGen = activeTtsOwnershipGen,
                )
            } else if (!isPlaying) {
                ReaderAudioService.stopIfOwner(this, controller)
            }
        }
    }

    override fun onActiveBlockChanged(blockIndex: Int) {
        if (blockIndex != activeBlockIndex) {
            wordAnimator?.cancel()
            wordAnimator = null
            activeWordStart = -1
            activeWordEnd = -1
        }
        val callbackGeneration = controller.currentSessionGeneration
        runOnUiThread {
            if (isFinishing || isDestroyed || controller.currentSessionGeneration != callbackGeneration) return@runOnUiThread
            wordAnimator?.cancel()
            val prevActive = activeBlockIndex
            activeBlockIndex = blockIndex
            activeWordStart = -1
            activeWordEnd = -1
            activeWordAlpha = 1f
            // Always persist checkpoint even when screen is locked; skip invisible ListView/bookmark work.
            saveProgress(blockIndex, com.holos.reader.tts.ProgressEvent.CHECKPOINT)
            if (!isUiVisible) return@runOnUiThread
            refreshVisibleActiveNarrationBlock(prevActive, blockIndex, isWordTick = false)
        }
    }

    private fun refreshVisibleActiveNarrationBlock(prevActive: Int, blockIndex: Int, isWordTick: Boolean = false) {
        if (!isUiVisible) return
        val pages = visiblePagination
        if (pages != null) {
            pages.refreshActiveBlockHighlight(prevActive, blockIndex, isWordTick = isWordTick)
            if (scrubberPreview.active == null && followAudio) {
                pages.goToBlock(blockIndex, focusAccessibility = false)
            }
        } else if (::chapterPullLayout.isInitialized && chapterPullLayout.visibility == View.VISIBLE) {
            val first = blocksListView.firstVisiblePosition
            val last = blocksListView.lastVisiblePosition
            val p = UiTheme.palette(prefs.effectiveReaderTheme)
            fun refreshVisibleBlock(idx: Int) {
                if (idx !in currentBlocks.indices) return
                val child = blocksListView.getChildAt(idx - first) as? HighlightTextView ?: return
                val blk = currentBlocks[idx]
                if (blk.type == BlockType.IMAGE || blk.type == BlockType.HR) return
                applyBlockHighlightToView(child, idx, p)
                if (prefs.ttsHighlightStyle == "TEXT_COLOR") {
                    child.text = buildBlockSpannable(blk, idx, p)
                }
            }
            if (blocksListView.childCount > 0) {
                if (prevActive != blockIndex) refreshVisibleBlock(prevActive)
                refreshVisibleBlock(blockIndex)
            } else {
                blocksAdapter.notifyDataSetChanged()
            }
            if (scrubberPreview.active == null && followAudio && (blockIndex < first + 1 || blockIndex > last - 1)) {
                val dur = if (prefs.shouldReduceMotion(this)) 0 else 250
                blocksListView.smoothScrollToPositionFromTop(blockIndex, blocksListView.height / 3, dur)
            }
        }
        updateBookmarkIcon()
    }

    private fun setFollowAudioEnabled(enabled: Boolean, announce: Boolean) {
        followAudio = enabled
        updateFollowAudioChip()
        val narrationActive = hasActiveNarrationSession()
        if (enabled && narrationActive && activeBlockIndex in currentBlocks.indices) {
            if (isPaginatedModeActive() && ::paginatedController.isInitialized) {
                paginatedController.goToBlock(activeBlockIndex, focusAccessibility = false)
            } else {
                val dur = if (prefs.shouldReduceMotion(this)) 0 else 200
                blocksListView.smoothScrollToPositionFromTop(activeBlockIndex, blocksListView.height / 3, dur)
            }
        }
        if (announce) {
            val label = ReaderAccessibilitySemantics.audioFollowActionLabel(enabled, AppStrings.isEnglish(this))
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            if (::readerCanvas.isInitialized && !narrationActive) {
                readerCanvas.announceForAccessibility(label)
            }
        }
    }

    private fun updateFollowAudioChip() {
        followAudioChip.visibility = if (!followAudio && hasActiveNarrationSession()) View.VISIBLE else View.GONE
    }

    private fun updateReaderCanvasAccessibilityForOverlays() {
        if (!::readerCanvas.isInitialized) return
        readerCanvas.importantForAccessibility = if (isOverlaySheetVisible()) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
    }

    private fun restoreBlockAccessibilityFocus(targetBlockPosition: Int) {
        if (!::blocksListView.isInitialized || isFinishing || isDestroyed) return
        blocksListView.post {
            if (isFinishing || isDestroyed) return@post
            val childIdx = ReaderAccessibilitySemantics.resolveVisibleChildIndex(
                targetAdapterPosition = targetBlockPosition,
                firstVisiblePosition = blocksListView.firstVisiblePosition,
                childCount = blocksListView.childCount,
            )
            val target = (if (childIdx >= 0) blocksListView.getChildAt(childIdx) else null) ?: blocksListView
            target.requestFocus()
            target.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
            target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }

    private fun restoreReaderFocusAfterModal(preferredView: View? = null) {
        if (isFinishing || isDestroyed) return
        val target = preferredView?.takeIf { it.isAttachedToWindow && it.visibility == View.VISIBLE }
            ?: if (::blocksListView.isInitialized) {
                val childIdx = ReaderAccessibilitySemantics.resolveVisibleChildIndex(
                    targetAdapterPosition = viewportBlockIndex,
                    firstVisiblePosition = blocksListView.firstVisiblePosition,
                    childCount = blocksListView.childCount,
                )
                (if (childIdx >= 0) blocksListView.getChildAt(childIdx) else null) ?: blocksListView
            } else {
                null
            }
        target?.post {
            if (isFinishing || isDestroyed) return@post
            target.requestFocus()
            target.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
            target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }

    private fun estimateChapterAudioTiming(blockIdx: Int): Pair<Long, Long> =
        chapterTimeline.estimateTimingMs(blockIdx, prefs.speechSpeed)

    override fun onActiveWordChanged(blockIndex: Int, wordStart: Int, wordEnd: Int) {
        if (!isUiVisible) return
        val callbackGeneration = controller.currentSessionGeneration
        runOnUiThread {
            if (!isUiVisible || isFinishing || isDestroyed || blockIndex != activeBlockIndex ||
                controller.currentSessionGeneration != callbackGeneration
            ) return@runOnUiThread
            activeWordStart = wordStart
            activeWordEnd = wordEnd
            if (audioSheet.isVisible()) audioSheet.updateActiveWord(wordStart, wordEnd)

            wordAnimator?.cancel()
            wordAnimator = null
            // Text-color spans don't use alpha; replace them once, not on every frame.
            if (prefs.shouldReduceMotion(this) || prefs.ttsHighlightStyle == "TEXT_COLOR" ||
                prefs.ttsHighlightGranularity != "WORD"
            ) {
                activeWordAlpha = 1.0f
                refreshVisibleWordHighlight()
            } else {
                val anim = ValueAnimator.ofFloat(0.20f, 1.0f).apply {
                    duration = 130L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { va ->
                        activeWordAlpha = va.animatedValue as Float
                        refreshVisibleWordHighlight()
                    }
                }
                wordAnimator = anim
                anim.start()
            }
        }
    }

    private fun refreshVisibleWordHighlight() {
        val idx = activeBlockIndex
        if (idx !in currentBlocks.indices) return
        visiblePagination?.let {
            it.refreshActiveBlockHighlight(idx, idx, isWordTick = true)
            return
        }
        if (chapterPullLayout.visibility != View.VISIBLE) return
        if (EInkProfilePolicy.shouldSuppressStationaryWordRedraw(prefs.eInkModeEnabled, sameActiveBlock = true)) {
            scrollStationaryRedrawSkippedCount++
            return
        }
        val first = blocksListView.firstVisiblePosition
        val child = blocksListView.getChildAt(idx - first) as? HighlightTextView ?: return
        val block = currentBlocks[idx]
        if (block.type == BlockType.IMAGE || block.type == BlockType.HR) return
        val p = UiTheme.readerPalette(prefs)
        applyBlockHighlightToView(child, idx, p)
        if (prefs.ttsHighlightStyle == "TEXT_COLOR") {
            child.text = buildBlockSpannable(block, idx, p)
        }
        if (scrubberPreview.active == null && followAudio && activeWordStart >= 0 && child.layout != null) {
            val safeOff = activeWordStart.coerceIn(0, (child.text?.length ?: 1) - 1)
            val line = child.layout.getLineForOffset(safeOff)
            val wordAbsY = child.top + child.paddingTop + child.layout.getLineBottom(line)
            val safeBottom = (blocksListView.height - d(140)).coerceAtLeast(blocksListView.height / 2)
            val scrollDur = if (prefs.shouldReduceMotion(this)) 0 else 180
            if (wordAbsY > safeBottom) {
                blocksListView.smoothScrollBy(wordAbsY - blocksListView.height / 2, scrollDur)
            } else if (wordAbsY < d(40)) {
                blocksListView.smoothScrollBy(wordAbsY - blocksListView.height / 3, scrollDur)
            }
        }
    }

    private fun charOffsetAt(
        tv: TextView,
        localX: Float,
        localY: Float,
    ): Int? {
        val layout = tv.layout ?: return null
        if (localX < 0f || localY < 0f) return null
        val textX = localX - tv.totalPaddingLeft + tv.scrollX
        val textY = (localY - tv.totalPaddingTop + tv.scrollY).toInt()
        if (textY < 0 || textY >= layout.height) return null
        val line = layout.getLineForVertical(textY)
        if (textX < layout.getLineLeft(line) - d(10) || textX > layout.getLineRight(line) + d(10)) return null
        return layout.getOffsetForHorizontal(line, textX.coerceAtLeast(0f))
    }

    private fun clampedCharOffsetAt(
        tv: TextView,
        localX: Float,
        localY: Float,
    ): Int? {
        val layout = tv.layout ?: return null
        val textLen = tv.text?.length ?: return null
        if (textLen <= 0) return null
        val textX = (localX - tv.totalPaddingLeft + tv.scrollX).coerceAtLeast(0f)
        val textY = (localY - tv.totalPaddingTop + tv.scrollY).toInt().coerceIn(0, (layout.height - 1).coerceAtLeast(0))
        val line = layout.getLineForVertical(textY)
        return layout.getOffsetForHorizontal(line, textX).coerceIn(0, textLen)
    }

    private fun dismissInlineSelection() {
        val prev = inlineSelection
        inlineSelection = null
        prev?.viewRef?.clearActiveSelection()
        if (::selectionToolbar.isInitialized) {
            selectionToolbar.visibility = View.GONE
        }
    }

    private fun repositionInlineSelectionToolbar() {
        val sess = inlineSelection ?: return
        val tv = sess.viewRef ?: return
        if (!::selectionToolbar.isInitialized || !::readerFrameRoot.isInitialized) return
        val localRect = tv.selectionBoundsInView() ?: return
        val tvLoc = IntArray(2)
        val rootLoc = IntArray(2)
        tv.getLocationOnScreen(tvLoc)
        readerFrameRoot.getLocationOnScreen(rootLoc)
        val dx = (tvLoc[0] - rootLoc[0]).toFloat()
        val dy = (tvLoc[1] - rootLoc[1]).toFloat()
        val rectInRoot = android.graphics.RectF(
            localRect.left + dx,
            localRect.top + dy,
            localRect.right + dx,
            localRect.bottom + dy,
        )
        selectionToolbar.anchorNear(rectInRoot, readerFrameRoot.width, readerFrameRoot.height)
    }

    private fun startInlineSelection(
        tv: HighlightTextView,
        position: Int,
        block: ReaderBlock,
        startOffset: Int,
        endOffset: Int,
        existingAnnotation: BookAnnotation? = null,
    ) {
        val b = book ?: return
        val norm = AnnotationSelection.normalizeUserRange(block.text, startOffset, endOffset) ?: return
        dismissInlineSelection()
        val capturedSpine = db.getAllSpineHrefs(b.id).mapIndexed { i, h ->
            SpineItem(i, "s$i", h, "application/xhtml+xml")
        }
        val target = AnnotationsDialog.captureNoteTarget(
            book = b,
            spine = capturedSpine,
            spineIndex = chapterIndex,
            blocks = currentBlocks.toList(),
            block = block,
            startOffset = norm.start,
            endOffset = norm.end,
        )
        val style = existingAnnotation?.style() ?: lastHighlightStyle
        val color = existingAnnotation?.color() ?: lastHighlightColor
        val sess = InlineSelectionSession(
            book = b,
            spineIndex = chapterIndex,
            blockPosition = position,
            block = block,
            target = target,
            startOffset = norm.start,
            endOffset = norm.end,
            activeStyle = style,
            activeColor = color,
            existingAnnotation = existingAnnotation,
            viewRef = tv,
        )
        inlineSelection = sess
        tv.setActiveSelection(sess.startOffset, sess.endOffset)

        val p = UiTheme.readerPalette(prefs)
        selectionToolbar.bind(
            palette = p,
            style = sess.activeStyle,
            color = sess.activeColor,
            existingAnnotation = sess.existingAnnotation != null,
            noteText = sess.existingAnnotation?.noteText.orEmpty(),
            callbacks = object : ReaderSelectionToolbar.Callbacks {
                override fun onCopy() {
                    val s = inlineSelection ?: return
                    val selected = s.block.text.substring(
                        s.startOffset.coerceIn(0, s.block.text.length),
                        s.endOffset.coerceIn(s.startOffset.coerceIn(0, s.block.text.length), s.block.text.length),
                    )
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("HolosReader", selected))
                    Toast.makeText(this@ReaderActivity, tr("Скопійовано", "Copied"), Toast.LENGTH_SHORT).show()
                    dismissInlineSelection()
                }

                override fun onNote() {
                    val s = inlineSelection ?: return
                    val existing = s.existingAnnotation
                    if (existing != null) {
                        dismissInlineSelection()
                        AnnotationsDialog.editAnnotationWithSync(this@ReaderActivity, db, prefs, s.book, existing) {
                            refreshChapterAnnotations()
                            blocksAdapter.notifyDataSetChanged()
                        }
                    } else {
                        val ranged = s.target.withRange(s.startOffset, s.endOffset)
                        val colorSpec = AnnotationStyle.encode(s.activeColor.hex, s.activeStyle)
                        dismissInlineSelection()
                        AnnotationsDialog.showEditor(
                            activity = this@ReaderActivity,
                            prefs = prefs,
                            quote = ranged.quote,
                            initialColorHex = colorSpec,
                            initialNote = "",
                            isEditing = false,
                            onSave = { finalColorSpec, noteText ->
                                val created = ranged.buildAnnotation(finalColorSpec, noteText)
                                val insertedId = db.addAnnotation(created)
                                if (insertedId > 0L) {
                                    ReaderSyncController.onAnnotationSaved(
                                        applicationContext, s.book, created.copy(id = insertedId),
                                    )
                                }
                                refreshChapterAnnotations()
                                blocksAdapter.notifyDataSetChanged()
                            },
                        )
                    }
                }

                override fun onDelete() {
                    val s = inlineSelection ?: return
                    val existing = s.existingAnnotation ?: return
                    dismissInlineSelection()
                    AnnotationsDialog.deleteAnnotationWithSync(this@ReaderActivity, db, prefs, s.book, existing) {
                        refreshChapterAnnotations()
                        blocksAdapter.notifyDataSetChanged()
                    }
                }

                override fun onSearch() {
                    val s = inlineSelection ?: return
                    val selected = s.block.text.substring(
                        s.startOffset.coerceIn(0, s.block.text.length),
                        s.endOffset.coerceIn(s.startOffset.coerceIn(0, s.block.text.length), s.block.text.length),
                    ).trim()
                    dismissInlineSelection()
                    BookSearchDialog.show(
                        activity = this@ReaderActivity,
                        db = db,
                        prefs = prefs,
                        book = s.book,
                        sessionProvider = { epubSession },
                        onSelectHit = { hit ->
                            activeSearchHit = Triple(hit.spineIndex, hit.blockIndex, hit.startOffset until hit.endOffset)
                            navigateWithHistory(hit.spineIndex, targetBlock = hit.blockIndex, targetExcerpt = hit.locator.quote, offerReturnChip = true)
                        },
                        initialQuery = selected,
                    )
                }

                override fun onDictionary() {
                    val s = inlineSelection ?: return
                    val selected = s.block.text.substring(
                        s.startOffset.coerceIn(0, s.block.text.length),
                        s.endOffset.coerceIn(s.startOffset.coerceIn(0, s.block.text.length), s.block.text.length),
                    ).trim()
                    val loc = s.target.withRange(s.startOffset, s.endOffset).locator
                    dismissInlineSelection()
                    openDictionaryForBlock(
                        block = s.block,
                        initialWord = selected,
                        preCapturedLocator = loc,
                    )
                }

                override fun onGlossary() {
                    val s = inlineSelection ?: return
                    val st = s.startOffset
                    val en = s.endOffset
                    val blk = s.block
                    dismissInlineSelection()
                    openGlossaryForSelection(blk, st, en)
                }

                override fun onPlayFromHere() {
                    val s = inlineSelection ?: return
                    val pos = s.blockPosition
                    dismissInlineSelection()
                    startPlaybackAt(pos)
                }

                override fun onMore() {
                    val s = inlineSelection ?: return
                    val sent = AnnotationSelection.sentenceRangeAt(s.block.text, s.startOffset)
                    val para = AnnotationSelection.paragraphRange(s.block.text)
                    val items = ArrayList<IconMenuItem>()
                    if (sent.start != s.startOffset || sent.end != s.endOffset) {
                        items.add(
                            IconMenuItem(
                                iconRes = R.drawable.ic_highlight_note,
                                title = tr("Виділити все речення", "Select full sentence"),
                                subtitle = tr("Розширити виділення до меж речення", "Expand selection to the full sentence"),
                            ) {
                                s.startOffset = sent.start
                                s.endOffset = sent.end
                                s.existingAnnotation = null
                                s.viewRef?.setActiveSelection(sent.start, sent.end)
                                selectionToolbar.updateState(s.activeStyle, s.activeColor, false, "")
                                repositionInlineSelectionToolbar()
                            },
                        )
                    }
                    if (para.start != s.startOffset || para.end != s.endOffset) {
                        items.add(
                            IconMenuItem(
                                iconRes = R.drawable.ic_layout,
                                title = tr("Виділити весь абзац", "Select whole paragraph"),
                                subtitle = tr("Розширити виділення на весь абзац", "Expand selection to the entire paragraph"),
                            ) {
                                s.startOffset = para.start
                                s.endOffset = para.end
                                s.existingAnnotation = null
                                s.viewRef?.setActiveSelection(para.start, para.end)
                                selectionToolbar.updateState(s.activeStyle, s.activeColor, false, "")
                                repositionInlineSelectionToolbar()
                            },
                        )
                    }
                    items.add(
                        IconMenuItem(
                            iconRes = R.drawable.ic_book,
                            title = tr("Глосарій абзацу (без спойлерів)", "Paragraph glossary (spoiler-free)"),
                            subtitle = tr("Персонажі й терміни в цьому абзаці", "Characters and terms in this paragraph"),
                        ) {
                            val blk = s.block
                            dismissInlineSelection()
                            openParagraphGlossary(blk)
                        },
                    )
                    UiTheme.showIconMenuDialog(
                        activity = this@ReaderActivity,
                        p = UiTheme.readerPalette(prefs),
                        title = tr("Ще дії з абзацом", "More paragraph actions"),
                        items = items,
                        cancelLabel = tr("Скасувати", "Cancel"),
                    )
                }

                override fun onSelectStyle(style: AnnotationStyle) {
                    val s = inlineSelection ?: return
                    s.activeStyle = style
                    lastHighlightStyle = style
                    applyInlineHighlightStyleOrColor(s)
                }

                override fun onSelectColor(color: AnnotationColor) {
                    val s = inlineSelection ?: return
                    s.activeColor = color
                    lastHighlightColor = color
                    applyInlineHighlightStyleOrColor(s)
                }
            },
        )
        tv.post { repositionInlineSelectionToolbar() }
    }

    private fun applyInlineHighlightStyleOrColor(s: InlineSelectionSession) {
        val colorSpec = AnnotationStyle.encode(s.activeColor.hex, s.activeStyle)
        val existing = s.existingAnnotation
        if (existing != null) {
            val updated = AnnotationsDialog.recolorAnnotationWithSync(
                this@ReaderActivity, db, prefs, s.book, existing, colorSpec,
            ) {
                refreshChapterAnnotations()
                blocksAdapter.notifyDataSetChanged()
            }
            if (updated != null) {
                s.existingAnnotation = updated
                selectionToolbar.updateState(s.activeStyle, s.activeColor, true, updated.noteText)
            }
        } else {
            val spans = chapterAnnotationsState.spansForBlock(s.book.id, s.spineIndex, s.block.index)
            val dup = AnnotationSelection.findDuplicateRangeAnnotation(spans, s.startOffset, s.endOffset)
            if (dup != null) {
                val updated = AnnotationsDialog.recolorAnnotationWithSync(
                    this@ReaderActivity, db, prefs, s.book, dup, colorSpec,
                ) {
                    refreshChapterAnnotations()
                    blocksAdapter.notifyDataSetChanged()
                }
                if (updated != null) {
                    s.existingAnnotation = updated
                    selectionToolbar.updateState(s.activeStyle, s.activeColor, true, updated.noteText)
                }
            } else {
                val ranged = s.target.withRange(s.startOffset, s.endOffset)
                val created = ranged.buildAnnotation(colorSpec, "")
                val insertedId = db.addAnnotation(created)
                if (insertedId > 0L) {
                    val persisted = created.copy(id = insertedId)
                    ReaderSyncController.onAnnotationSaved(applicationContext, s.book, persisted)
                    s.existingAnnotation = persisted
                    refreshChapterAnnotations()
                    blocksAdapter.notifyDataSetChanged()
                    selectionToolbar.updateState(s.activeStyle, s.activeColor, true, "")
                }
            }
        }
        s.viewRef?.let { tv ->
            applyBlockHighlightToView(tv, s.blockPosition, UiTheme.readerPalette(prefs))
            tv.setActiveSelection(s.startOffset, s.endOffset)
        }
    }

    private fun findTappedLink(
        tv: TextView,
        block: ReaderBlock,
        localX: Float,
        localY: Float,
    ): com.holos.reader.epub.InlineLink? {
        if (block.links.isEmpty()) return null
        val offset = charOffsetAt(tv, localX, localY) ?: return null
        return EpubNavigationHelper.findTappedLinkForOffset(block.links, offset)
    }

    private fun findTappedAnnotation(
        tv: TextView,
        block: ReaderBlock,
        localX: Float,
        localY: Float,
    ): ResolvedChapterAnnotation? {
        val b = book ?: return null
        val spans = chapterAnnotationsState.spansForBlock(b.id, chapterIndex, block.index)
        if (spans.isEmpty()) return null
        val offset = charOffsetAt(tv, localX, localY) ?: return null
        return AnnotationSelection.findMatchingSpan(spans, offset, tolerance = 1)
    }

    private fun openHighlightCreatorForBlock(
        block: ReaderBlock,
        tapOffset: Int?,
        preCapturedTarget: AnnotationsDialog.CapturedNoteTarget? = null,
    ) {
        val b = book ?: return
        val target = preCapturedTarget ?: run {
            val capturedSpine = db.getAllSpineHrefs(b.id).mapIndexed { i, h ->
                SpineItem(i, "s$i", h, "application/xhtml+xml")
            }
            AnnotationsDialog.captureNoteTarget(
                book = b,
                spine = capturedSpine,
                spineIndex = chapterIndex,
                blocks = currentBlocks.toList(),
                block = block,
            )
        }
        val existingSpans = chapterAnnotationsState.spansForBlock(target.book.id, target.spineIndex, target.blockIndex)
        AnnotationsDialog.showSelectionEditor(
            activity = this@ReaderActivity,
            prefs = prefs,
            target = target,
            tapOffset = tapOffset,
            onSave = { range, hex, note ->
                val freshSpans = runCatching {
                    val freshAnns = db.listAnnotations(target.book.id)
                    com.holos.reader.epub.ChapterAnnotationResolver.resolveForChapter(
                        bookId = target.book.id,
                        contentSha256 = target.book.contentSha256,
                        spine = target.spine,
                        targetSpineIndex = target.spineIndex,
                        blocks = target.blocks,
                        allBookAnnotations = freshAnns,
                    )[target.blockIndex].orEmpty()
                }.getOrElse { existingSpans }
                val duplicate = AnnotationSelection.findDuplicateRangeAnnotation(freshSpans, range.start, range.end)
                    ?: AnnotationSelection.findDuplicateRangeAnnotation(existingSpans, range.start, range.end)
                if (duplicate != null) {
                    val baseline = ReaderSyncController.captureAnnotationEditBaseline(applicationContext, db, target.book, duplicate)
                    ReaderSyncController.saveAnnotationEdit(applicationContext, db, target.book, baseline, hex, note.ifBlank { duplicate.noteText })
                } else {
                    val rangedTarget = target.withRange(range.start, range.end)
                    val created = rangedTarget.buildAnnotation(hex, note)
                    val insertedId = db.addAnnotation(created)
                    if (insertedId > 0L) {
                        ReaderSyncController.onAnnotationSaved(
                            applicationContext, target.book, created.copy(id = insertedId),
                        )
                    }
                }
                refreshChapterAnnotations()
                blocksAdapter.notifyDataSetChanged()
            },
        )
    }

    private fun pickAnnotationInBlock(
        spans: List<ResolvedChapterAnnotation>,
        title: String,
        onPicked: (ResolvedChapterAnnotation) -> Unit,
    ) {
        if (spans.size == 1) {
            onPicked(spans[0])
            return
        }
        val p = UiTheme.readerPalette(prefs)
        val labels = spans.map { sp ->
            val q = sp.annotation.quote.let { if (it.length > 48) it.take(45).trimEnd() + "…" else it }
            if (sp.annotation.noteText.isNotBlank()) "«$q» — ${sp.annotation.noteText.take(36)}" else "«$q»"
        }.toTypedArray()
        val dialog = UiTheme.dialogBuilder(this@ReaderActivity, p)
            .setTitle(title)
            .setItems(labels) { _, which -> spans.getOrNull(which)?.let(onPicked) }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .create()
        UiTheme.showThemedDialog(dialog, p)
    }

    private fun resolveInternalFragmentBlock(href: String): Int? {
        val frag = EpubStreamingParser.splitRawHref(href).second?.trim().orEmpty()
        if (frag.isEmpty()) return null
        return EpubNavigationHelper.resolveFragmentBlock(
            ParsedChapter(currentBlocks, currentAnchorToBlock),
            frag,
        )
    }

    private fun showBlockLinksChooser(block: ReaderBlock, sourceBlockPosition: Int) {
        if (block.links.isEmpty()) return
        if (block.links.size == 1) {
            handleInlineLinkTap(block.links[0], sourceBlockPosition)
            return
        }
        val en = prefs.appLanguage == "en"
        val labels = EpubNavigationHelper.buildLinkAccessibilityLabels(block, en).toTypedArray()
        val p = UiTheme.readerPalette(prefs)
        var picked = false
        val dialog = UiTheme.dialogBuilder(this@ReaderActivity, p)
            .setTitle(tr("Посилання в абзаці", "Links in paragraph"))
            .setItems(labels) { _, which ->
                picked = true
                block.links.getOrNull(which)?.let { handleInlineLinkTap(it, sourceBlockPosition) }
            }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()
        dialog.setOnDismissListener {
            if (!picked) restoreBlockAccessibilityFocus(sourceBlockPosition)
        }
        UiTheme.showThemedDialog(dialog, p)
    }

    private fun jumpToBlockWithPulse(targetIdx: Int) {
        if (targetIdx !in currentBlocks.indices) return
        pulseBlockIndex = targetIdx
        pulseUntilMs = SystemClock.elapsedRealtime() + 2_200L
        blocksAdapter.notifyDataSetChanged()
        blocksListView.post {
            blocksListView.setSelectionFromTop(targetIdx, d(24))
        }
        if (isPaginatedModeActive() && ::paginatedController.isInitialized) {
            paginatedController.goToBlock(targetIdx, focusAccessibility = true)
        }
        readerUiHandler.postDelayed({
            if (pulseBlockIndex == targetIdx) {
                pulseBlockIndex = -1
                blocksAdapter.notifyDataSetChanged()
            }
        }, 2_250L)
    }

    private fun activeSpineForLinkResolution(): List<SpineItem> {
        if (epubSpine.isNotEmpty()) return epubSpine
        val b = book ?: return emptyList()
        return db.getAllSpineHrefs(b.id).mapIndexed { i, h ->
            SpineItem(i, "s$i", h, "application/xhtml+xml")
        }
    }

    private fun handleInlineLinkTap(link: com.holos.reader.epub.InlineLink, sourceBlockPosition: Int) {
        val spine = activeSpineForLinkResolution()
        val currentHref = spine.getOrNull(chapterIndex)?.href
        val resolved = EpubNavigationHelper.resolveInternalLinkTarget(
            rawHref = link.href,
            currentSpineIndex = chapterIndex,
            currentChapterHref = currentHref,
            spine = spine,
        )

        if (link.isNoteRef) {
            if (resolved == null) {
                Toast.makeText(this, tr("Примітку не знайдено", "Footnote not found"), Toast.LENGTH_SHORT).show()
                return
            }
            if (resolved.isSameChapter) {
                val targetIdx = EpubNavigationHelper.resolveFragmentBlock(
                    ParsedChapter(currentBlocks, currentAnchorToBlock),
                    resolved.fragment,
                )
                if (targetIdx == null) {
                    Toast.makeText(this, tr("Примітку не знайдено", "Footnote not found"), Toast.LENGTH_SHORT).show()
                    return
                }
                val noteText = EpubNavigationHelper.extractFootnotePreviewText(
                    ParsedChapter(currentBlocks, currentAnchorToBlock),
                    targetIdx,
                )
                val originChapterSame = chapterIndex
                val originLoadGenSame = chapterLoadGen.get()
                var jumpedToNote = false
                UiTheme.dialogBuilder(this, prefs.effectiveReaderTheme)
                    .setTitle(tr("Примітка", "Footnote"))
                    .setMessage(noteText)
                    .setPositiveButton(tr("Перейти до примітки", "Jump to note")) { _, _ ->
                        if (isFinishing || isDestroyed || chapterLoadGen.get() != originLoadGenSame || chapterIndex != originChapterSame) {
                            return@setPositiveButton
                        }
                        jumpedToNote = true
                        footnoteReturnBlockIndex = sourceBlockPosition
                        navigateWithHistory(
                            targetChapter = originChapterSame,
                            targetBlock = targetIdx,
                            targetFragment = resolved.fragment,
                            origin = originChapterSame to sourceBlockPosition,
                            offerReturnChip = true,
                        )
                        jumpToBlockWithPulse(targetIdx)
                    }
                    .setNegativeButton(tr("Закрити", "Close"), null)
                    .showThemed()
                    .also { dlg ->
                        activeInlineNoteDialog = dlg
                        dlg.setOnDismissListener {
                            if (activeInlineNoteDialog === dlg) activeInlineNoteDialog = null
                            if (!jumpedToNote) restoreBlockAccessibilityFocus(sourceBlockPosition)
                        }
                    }
                return
            }

            // Cross-file note reference (e.g. FB2 ch_notes.xhtml#note1 or EPUB 3 endnotes.xhtml#fn1)
            val targetSpineItem = spine.getOrNull(resolved.spineIndex)
            val session = epubSession
            if (targetSpineItem == null || session == null) {
                Toast.makeText(this, tr("Примітку не знайдено", "Footnote not found"), Toast.LENGTH_SHORT).show()
                return
            }
            val originChapter = chapterIndex
            val originLoadGen = chapterLoadGen.get()
            bgExecutor.execute {
                val parsed = runCatching {
                    session.borrowZip { zip -> EpubStreamingParser.parseChapterWithAnchors(zip, targetSpineItem) }
                }.getOrNull()
                val targetIdx = parsed?.let { EpubNavigationHelper.resolveFragmentBlock(it, resolved.fragment) }
                val noteText = if (parsed != null && targetIdx != null) {
                    EpubNavigationHelper.extractFootnotePreviewText(parsed, targetIdx)
                } else {
                    ""
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed || chapterLoadGen.get() != originLoadGen) return@runOnUiThread
                    if (targetIdx == null || noteText.isBlank()) {
                        Toast.makeText(this, tr("Примітку не знайдено", "Footnote not found"), Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    var jumpedToNote = false
                    UiTheme.dialogBuilder(this, prefs.effectiveReaderTheme)
                        .setTitle(tr("Примітка", "Footnote"))
                        .setMessage(noteText)
                        .setPositiveButton(tr("Перейти до примітки", "Jump to note")) { _, _ ->
                            if (isFinishing || isDestroyed || chapterLoadGen.get() != originLoadGen || chapterIndex != originChapter) {
                                return@setPositiveButton
                            }
                            jumpedToNote = true
                            navigateWithHistory(
                                targetChapter = resolved.spineIndex,
                                targetBlock = targetIdx,
                                targetFragment = resolved.fragment,
                                origin = originChapter to sourceBlockPosition,
                                offerReturnChip = true,
                            )
                        }
                        .setNegativeButton(tr("Закрити", "Close"), null)
                        .showThemed()
                        .also { dlg ->
                            activeInlineNoteDialog = dlg
                            dlg.setOnDismissListener {
                                if (activeInlineNoteDialog === dlg) activeInlineNoteDialog = null
                                if (!jumpedToNote) restoreBlockAccessibilityFocus(sourceBlockPosition)
                            }
                        }
                }
            }
            return
        }

        if (link.isBacklink) {
            val currentChapter = ParsedChapter(currentBlocks, currentAnchorToBlock)
            val sameChapterTarget = if (resolved?.isSameChapter == true) {
                EpubNavigationHelper.resolveSameChapterTargetBlock(currentChapter, resolved)
            } else null
            val blockBacklinkCount = currentBlocks.getOrNull(sourceBlockPosition)?.links?.count { it.isBacklink } ?: 1
            val undoTarget = if (navigationHistory.canUndo) navigationHistory.peekUndo() else null
            if (EpubNavigationHelper.shouldUseHistoryUndoForBacklink(resolved, undoTarget, sameChapterTarget, blockBacklinkCount)) {
                moveThroughHistory(undo = true)
                return
            }
            if (resolved != null) {
                if (resolved.isSameChapter) {
                    val jumpTarget = sameChapterTarget ?: footnoteReturnBlockIndex
                    if (jumpTarget != null) {
                        footnoteReturnBlockIndex = null
                        navigateWithHistory(
                            targetChapter = chapterIndex,
                            targetBlock = jumpTarget,
                            targetFragment = resolved.fragment,
                            origin = chapterIndex to sourceBlockPosition,
                            offerReturnChip = true,
                        )
                        jumpToBlockWithPulse(jumpTarget)
                        return
                    }
                } else {
                    showReturnNavChip = false
                    navigateWithHistory(
                        targetChapter = resolved.spineIndex,
                        targetBlock = 0,
                        targetFragment = resolved.fragment,
                        origin = chapterIndex to sourceBlockPosition,
                        offerReturnChip = true,
                    )
                    return
                }
            }
            val fallback = footnoteReturnBlockIndex
            if (fallback != null) {
                footnoteReturnBlockIndex = null
                jumpToBlockWithPulse(fallback)
                return
            }
            Toast.makeText(this, tr("Посилання не знайдено", "Link target not found"), Toast.LENGTH_SHORT).show()
            return
        }

        if (resolved == null) {
            Toast.makeText(this, tr("Посилання не знайдено", "Link target not found"), Toast.LENGTH_SHORT).show()
            return
        }
        if (resolved.isSameChapter) {
            val targetIdx = EpubNavigationHelper.resolveSameChapterTargetBlock(
                ParsedChapter(currentBlocks, currentAnchorToBlock),
                resolved,
            )
            if (targetIdx != null) {
                navigateWithHistory(
                    targetChapter = chapterIndex,
                    targetBlock = targetIdx,
                    targetFragment = resolved.fragment,
                    origin = chapterIndex to sourceBlockPosition,
                    offerReturnChip = true,
                )
                jumpToBlockWithPulse(targetIdx)
            } else {
                Toast.makeText(this, tr("Посилання не знайдено", "Link target not found"), Toast.LENGTH_SHORT).show()
            }
        } else {
            navigateWithHistory(
                targetChapter = resolved.spineIndex,
                targetBlock = 0,
                targetFragment = resolved.fragment,
                origin = chapterIndex to sourceBlockPosition,
                offerReturnChip = true,
            )
        }
    }

    private fun buildBlockSpannable(
        block: ReaderBlock,
        position: Int,
        p: UiPalette,
        highlight: Boolean = true,
    ): SpannableStringBuilder {
        val ssb = SpannableStringBuilder(block.text)
        for (sp in block.spans) {
            val s = sp.start.coerceIn(0, ssb.length)
            val e = sp.end.coerceIn(s, ssb.length)
            if (e <= s) continue
            val spanObj: Any = when (sp.style) {
                SpanStyle.BOLD -> StyleSpan(Typeface.BOLD)
                SpanStyle.ITALIC -> StyleSpan(Typeface.ITALIC)
                SpanStyle.UNDERLINE -> UnderlineSpan()
                SpanStyle.STRIKE -> StrikethroughSpan()
                SpanStyle.CODE -> TypefaceSpan("monospace")
                SpanStyle.SUP -> SuperscriptSpan()
                SpanStyle.SUB -> SubscriptSpan()
            }
            ssb.setSpan(spanObj, s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (sp.style == SpanStyle.SUP || sp.style == SpanStyle.SUB) {
                ssb.setSpan(RelativeSizeSpan(0.75f), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        for (lk in block.links) {
            val s = lk.start.coerceIn(0, ssb.length)
            val e = lk.end.coerceIn(s, ssb.length)
            if (e <= s) continue
            ssb.setSpan(UnderlineSpan(), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            ssb.setSpan(ForegroundColorSpan(p.accentBlue), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val blockLangTag = block.lang?.trim()?.takeIf { it.isNotEmpty() }
        if (blockLangTag != null && ssb.isNotEmpty()) {
            ssb.setSpan(
                android.text.style.LocaleSpan(java.util.Locale.forLanguageTag(blockLangTag)),
                0,
                ssb.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        for (ls in block.langSpans) {
            val langTag = ls.lang?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val s = ls.start.coerceIn(0, ssb.length)
            val e = ls.end.coerceIn(s, ssb.length)
            if (e <= s) continue
            ssb.setSpan(
                android.text.style.LocaleSpan(java.util.Locale.forLanguageTag(langTag)),
                s,
                e,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        for (rb in block.rubySpans) {
            val s = rb.start.coerceIn(0, ssb.length)
            val e = rb.end.coerceIn(s, ssb.length)
            if (e <= s) continue
            ssb.setSpan(RubyAnnotationSpan(rb.rubyText), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (prefs.bionicReading && block.type != BlockType.TABLE_ROW && block.rubySpans.isEmpty()) {
            BionicTextHelper.applyBionic(ssb)
        }
        if (block.type == BlockType.PARAGRAPH && ssb.isNotEmpty()) {
            val authorIndentEm = if (prefs.respectPublisherStyles) block.typography.textIndentEm else null
            val firstLineIndentPx = when {
                authorIndentEm != null -> (authorIndentEm * prefs.fontSizeSp * resources.displayMetrics.scaledDensity).toInt().coerceIn(0, d(64))
                prefs.textIndentDp > 0 && !block.typography.preservesSpaces -> d(prefs.textIndentDp)
                else -> 0
            }
            if (firstLineIndentPx > 0) {
                ssb.setSpan(LeadingMarginSpan.Standard(firstLineIndentPx, 0), 0, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (prefs.highlightDialogues && block.type == BlockType.PARAGRAPH) {
            val spokenSpans = UkrainianDialogueSpanDetector.detectSpokenSpans(block.text)
            if (spokenSpans.isNotEmpty()) {
                val textColor = resolveDialogueTextColor(prefs.dialogueTextColor, p)
                val targetWeight = when (prefs.dialogueFontWeight) {
                    "MEDIUM" -> 600
                    "BOLD" -> 700
                    else -> 0
                }
                for (sp in spokenSpans) {
                    val s = sp.start.coerceIn(0, ssb.length)
                    val e = sp.end.coerceIn(s, ssb.length)
                    if (e <= s) continue
                    if (textColor != 0) {
                        ssb.setSpan(ForegroundColorSpan(textColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if (targetWeight > 0) {
                        ssb.setSpan(DialogueWeightSpan(targetWeight), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
        }
        val gran = prefs.ttsHighlightGranularity
        if (highlight && gran == "WORD" && prefs.ttsHighlightStyle == "TEXT_COLOR" &&
            position == activeBlockIndex && activeBlockIndex >= 0 &&
            activeWordStart in 0 until ssb.length && activeWordEnd in (activeWordStart + 1)..ssb.length
        ) {
            ssb.setSpan(ForegroundColorSpan(prefs.ttsHighlightColor), activeWordStart, activeWordEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    override fun onSleepTimerChanged() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::audioSheet.isInitialized) audioSheet.refreshSleepSelection()
        }
    }

    override fun onChapterFinished(stopForSleepTimer: Boolean) {
        sessionTracker.setAudioBuffering(false)
        sessionTracker.setAudioPlaying(false)
        val finishedAtMs = SystemClock.elapsedRealtime()
        val generation = controller.currentSessionGeneration
        runOnUiThread {
            if (isFinishing || isDestroyed || controller.currentSessionGeneration != generation) return@runOnUiThread
            saveProgress(activeBlockIndex.coerceAtLeast(0), com.holos.reader.tts.ProgressEvent.AUDIO_CHAPTER_COMPLETE)
            val stoppedForSleep = stopForSleepTimer || sleepAndLoopCoordinator.consumeChapterEndStop()
            val nextLinear = nextLinearChapterIndex.takeIf {
                !stoppedForSleep && prefs.autoAdvanceChapter && internalPreviewAudio.automaticPlaybackAllowed
            }
            if (nextLinear != null) {
                if (prefs.chapterToneEnabled) playChapterTone()
                loadChapter(
                    nextLinear,
                    scrollToBlock = 0,
                    autoPlay = true,
                    playbackNotBeforeMs = if (prefs.chapterPauseEnabled) finishedAtMs + 800L else 0L,
                )
            } else {
                ReaderAudioService.stopIfOwner(this, controller, expectedGeneration = generation)
                miniPlayBtn.setImageResource(R.drawable.ic_play)
                miniPlayBtn.contentDescription = tr("Відтворити", "Play")
                if (audioSheet.isVisible()) audioSheet.updateState(activeBlockIndex, isPlaying = false, isPaused = false)
            }
        }
    }

    override fun onEffectiveTransportChanged(transport: com.holos.reader.remote.EffectiveLiveTransport?) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            audioSheet.updateEffectiveTransport(transport)
        }
    }

    override fun onMeteredPcmFallbackConsentRequired(blockIndex: Int, voiceName: String, sampleRate: Int) {
        sessionTracker.setAudioBuffering(false)
        sessionTracker.setAudioPlaying(false)
        val generation = controller.currentSessionGeneration
        runOnUiThread {
            if (isFinishing || isDestroyed || controller.currentSessionGeneration != generation) return@runOnUiThread
            ReaderAudioService.stopIfOwner(this, controller, expectedGeneration = generation)
            miniPlayBtn.setImageResource(R.drawable.ic_play)
            miniPlayBtn.contentDescription = tr("Відтворити", "Play")
            audioSheet.updateEffectiveTransport(null)
            if (audioSheet.isVisible()) {
                audioSheet.updateState(activeBlockIndex, isPlaying = false, isPaused = false)
            }
            val dialogChapter = chapterIndex
            val dialogGeneration = controller.currentSessionGeneration
            activeMeteredPcmConsentDialog?.dismiss()
            val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else "$sampleRate Hz"
            val dialog = UiTheme.dialogBuilder(this, prefs.effectiveReaderTheme)
                .setTitle(tr("Економія трафіку: резервний PCM", "Data saver: PCM fallback"))
                .setMessage(
                    tr(
                        "Не вдалося використати Ogg Opus для «$voiceName» (сервер не підтримує Opus або декодер Android недоступний). Продовження у лімітованій мережі використає нестиснений PCM16 ($khz) із більшим обсягом трафіку. Дозволити PCM16 для цього відтворення?",
                        "Ogg Opus could not be used for \"$voiceName\" (the server may not support Opus or the Android Opus decoder is unavailable). Continuing on this metered network will stream uncompressed PCM16 ($khz), using significantly more data. Allow PCM16 for this playback?",
                    ),
                )
                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                .setPositiveButton(tr("Використати PCM разово", "Use PCM once")) { _, _ ->
                    if (shouldApplyMeteredPcmConsent(
                            dialogChapter = dialogChapter,
                            currentChapter = chapterIndex,
                            dialogGeneration = dialogGeneration,
                            currentGeneration = controller.currentSessionGeneration,
                        )
                    ) {
                        startPlaybackAt(blockIndex, allowMeteredPcmFallbackOnce = true)
                    }
                }
                .show()
            dialog.setOnDismissListener {
                if (activeMeteredPcmConsentDialog === dialog) activeMeteredPcmConsentDialog = null
            }
            activeMeteredPcmConsentDialog = dialog
        }
    }

    override fun onError(message: String) = showNarrationPlaybackError(message, openSettings = false)
    
    override fun onPreparedBlockNarrationConflict(message: String) = showNarrationPlaybackError(message, openSettings = true)

    private fun showNarrationPlaybackError(message: String, openSettings: Boolean) {
        val generation = controller.currentSessionGeneration
        runOnUiThread {
            if (isFinishing || isDestroyed || controller.currentSessionGeneration != generation) return@runOnUiThread
            sessionTracker.setAudioBuffering(false)
            sessionTracker.setAudioPlaying(false)
            ReaderAudioService.stopIfOwner(this, controller, expectedGeneration = generation)
            miniPlayBtn.setImageResource(R.drawable.ic_play)
            miniPlayBtn.contentDescription = tr("Відтворити", "Play")
            if (!controller.isPlaying && audioSheet.isVisible()) {
                audioSheet.updateState(activeBlockIndex, isPlaying = false, isPaused = false)
            }
            if (openSettings) showNarrationSettingsRecovery(this, prefs.effectiveReaderTheme, message)
            else Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onLongResumeRewind(generation: Long) {
        runOnUiThread {
            if (isFinishing || isDestroyed || currentBlocks.isEmpty() ||
                controller.currentSessionGeneration != generation) return@runOnUiThread
            Toast.makeText(
                this,
                AppStrings.t(
                    this,
                    "Повторюю абзац, щоб згадати контекст",
                    "Replaying this paragraph",
                ),
                Toast.LENGTH_SHORT,
            ).show()
            val pinnedWav = controller.explicitLocalWavForChapter(book?.id, chapterIndex)
            if (pinnedWav != null) {
                controller.stop()
                startPlaybackInternal(
                    activeBlockIndex.coerceAtLeast(0),
                    explicitOfflineWavFile = pinnedWav,
                    offlineOnly = true,
                )
            } else {
                seekPlaybackAt(activeBlockIndex.coerceAtLeast(0))
            }
        }
    }

    // --- Dialogs (Typography, Speed, Sleep, Image Zoom) ---

    private fun AlertDialog.Builder.showThemed(): AlertDialog = UiTheme.showThemedDialog(this, UiTheme.readerPalette(prefs))

    private fun showTocDialog() {
        val b = book ?: return
        var entries: List<TocEntry> = db.queryToc(b.id, generatedPrefix = tr("Розділ ", "Chapter "))
        val searchBox = EditText(this).apply {
            hint = tr("Пошук серед ${entries.size} розділів (напр., 4250)…", "Search ${entries.size} chapters (e.g. 4250)…")
            setPadding(d(14), d(10), d(14), d(10))
        }
        val listView = ListView(this)
        val tocAdapter = object : BaseAdapter() {
            override fun getCount(): Int = entries.size
            override fun getItem(position: Int): TocEntry = entries[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val tv = (convertView as? TextView) ?: TextView(this@ReaderActivity).apply {
                    textSize = 14f
                    setPadding(d(14), d(12), d(14), d(12))
                }
                val e = entries[position]
                val indent = "  ".repeat(e.depth.coerceAtMost(3))
                val mark = if (e.spineIndex == chapterIndex) "▶ " else ""
                tv.text = "$indent$mark${e.title}"
                tv.setTypeface(null, if (e.spineIndex == chapterIndex) Typeface.BOLD else Typeface.NORMAL)
                return tv
            }
        }
        listView.adapter = tocAdapter
        val curPos = entries.indexOfFirst { it.spineIndex == chapterIndex }
        if (curPos >= 0) listView.setSelection(curPos)

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                entries = db.queryToc(b.id, s?.toString().orEmpty(), tr("Розділ ", "Chapter "))
                tocAdapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, d(420)))
        }

        val dialog = UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
            .setTitle(tr("Зміст (${b.chapterCount} розд.)", "Contents (${b.chapterCount} ch.)"))
            .setView(container)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            val chosen = entries[position]
            if (chosen.spineIndex < 0) {
                Toast.makeText(this, AppStrings.t(this, "Посилання змісту не знайдено у книзі", "TOC target not found in book"), Toast.LENGTH_SHORT).show()
            } else {
                val frag = chosen.href.substringAfter('#', "").takeIf { it.isNotBlank() }
                loadChapter(chosen.spineIndex, scrollToBlock = 0, autoPlay = controller.isPlaying, targetFragment = frag)
            }
        }
        UiTheme.showThemedDialog(dialog, UiTheme.readerPalette(prefs))
    }

    private fun toggleCurrentBookmark() {
        val b = book ?: return
        val idx = currentAnchorBlock().coerceIn(0, (currentBlocks.size - 1).coerceAtLeast(0))
        val existingId = db.findBookmarkId(b.id, chapterIndex, idx)
        if (existingId != null) {
            ReaderSyncController.deleteBookmark(applicationContext, db, b, existingId)
            updateBookmarkIcon()
            Toast.makeText(this, tr("Закладку видалено", "Bookmark removed"), Toast.LENGTH_SHORT).show()
        } else {
            val blk = currentBlocks.getOrNull(idx)
            val excerpt = blk?.text?.take(80) ?: chapterTitle
            val spine = db.getAllSpineHrefs(b.id).mapIndexed { i, h -> SpineItem(i, "s$i", h, "application/xhtml+xml") }
            val capturedLoc = if (blk != null) PublicationLocatorResolver.capture(
                b.id, b.contentSha256, spine, chapterIndex, currentBlocks, blk.index, 0, excerpt.length,
            ) else null
            db.addBookmark(b.id, chapterIndex, idx, excerpt, capturedLoc?.toJson())
            val newBmId = db.findBookmarkId(b.id, chapterIndex, idx)
            if (newBmId != null) {
                ReaderSyncController.onBookmarkAdded(applicationContext, b, newBmId, chapterIndex, idx, excerpt, capturedLoc)
            }
            updateBookmarkIcon()
            Toast.makeText(this, tr("Закладку додано ($chapterTitle)", "Bookmark added ($chapterTitle)"), Toast.LENGTH_SHORT).show()
        }
        if (prefs.hapticFeedback && ::topBookmarkBtn.isInitialized) {
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.view.HapticFeedbackConstants.CONFIRM
            } else {
                android.view.HapticFeedbackConstants.CONTEXT_CLICK
            }
            topBookmarkBtn.performHapticFeedback(constant)
        }
    }

    private fun updateBookmarkIcon() {
        if (!::topBookmarkBtn.isInitialized) return
        val b = book ?: return
        val idx = currentAnchorBlock().coerceIn(0, (currentBlocks.size - 1).coerceAtLeast(0))
        val isBookmarked = db.findBookmarkId(b.id, chapterIndex, idx) != null
        topBookmarkBtn.contentDescription = if (isBookmarked) tr("Видалити закладку", "Remove bookmark") else tr("Додати закладку", "Add bookmark")
        val p = UiTheme.readerPalette(prefs)
        if (isBookmarked) {
            topBookmarkBtn.setImageResource(R.drawable.ic_bookmark_filled)
            topBookmarkBtn.setColorFilter(0xFFE53935.toInt())
        } else {
            topBookmarkBtn.setImageResource(R.drawable.ic_bookmark)
            topBookmarkBtn.setColorFilter(p.primaryText)
        }
    }

    private fun showBookmarksDialog() {
        val b = book ?: return
        val list = db.listBookmarks(b.id)
        if (list.isEmpty()) {
            Toast.makeText(this, tr("Закладок ще немає. Натисніть значок закладки зверху.", "No bookmarks yet. Tap the bookmark icon at the top."), Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { bm ->
            val locPrefix = if (bm.chapterIndex < 0 || bm.blockIndex < 0) {
                tr("Не розміщено", "Unplaced")
            } else {
                "${tr("Розд.", "Ch.")} ${bm.chapterIndex + 1}"
            }
            "$locPrefix: ${bm.excerpt}"
        }.toTypedArray()
        UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
            .setTitle(tr("Закладки", "Bookmarks"))
            .setItems(labels) { _, which ->
                val bm = list[which]
                navigateWithLocator(bm.locatorJson, bm.chapterIndex, bm.blockIndex, bm.excerpt)
            }
            .showThemed()
    }

    private fun cycleTheme() {
        val all = ReaderTheme.entries
        setActiveReaderTheme(all[(all.indexOf(prefs.effectiveReaderTheme) + 1) % all.size])
        applyTheme()
    }

    private fun showTypographyDialog() {
        val opts = arrayOf(
            tr("Тема: Світла", "Theme: Light"),
            tr("Тема: Сепія", "Theme: Sepia"),
            tr("Тема: Темна", "Theme: Dark"),
            tr("Шрифт більший (A+)", "Larger Font (A+)"),
            tr("Шрифт менший (A-)", "Smaller Font (A-)"),
            tr(
                "Шрифт: ${if (prefs.useSerif) "Засічки → Без засічок" else "Без засічок → Засічки"}",
                "Font: ${if (prefs.useSerif) "Serif → Sans-Serif" else "Sans-Serif → Serif"}",
            ),
            "${if (prefs.bionicReading) "✓ " else ""}${tr("Біонічне читання (жирний початок слів)", "Bionic Reading (bold word prefixes)")}",
        )
        UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
            .setTitle(tr("Вигляд тексту", "Text Appearance"))
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> setActiveReaderTheme(ReaderTheme.LIGHT)
                    1 -> setActiveReaderTheme(ReaderTheme.SEPIA)
                    2 -> setActiveReaderTheme(ReaderTheme.DARK)
                    3 -> prefs.fontSizeSp = prefs.fontSizeSp + 2f
                    4 -> prefs.fontSizeSp = prefs.fontSizeSp - 2f
                    5 -> prefs.useSerif = !prefs.useSerif
                    6 -> prefs.bionicReading = !prefs.bionicReading
                }
                applyTheme()
            }
            .showThemed()
    }

    private fun applyReaderSpeedSelection(speed: Float) {
        val pinnedFixedRate = ::controller.isInitialized && controller.isPinnedOfflinePlayback
        if (!pinnedFixedRate) {
            prefs.speechSpeed = speed
        }
        when (
            com.holos.reader.tts.resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying,
                isTtsPlaying = ::controller.isInitialized && controller.isPlaying,
                isTtsPaused = ::controller.isInitialized && controller.isPaused,
                isPinnedOfflinePlayback = pinnedFixedRate,
            )
        ) {
            com.holos.reader.tts.TtsSpeedChangeAction.APPLY_MEDIA_OVERLAY_SPEED -> {
                mediaOverlayController.setPlaybackSpeed(speed)
            }
            com.holos.reader.tts.TtsSpeedChangeAction.KEEP_FIXED_RATE_PLAYBACK -> {
                val (posMs, durMs) = estimateChapterAudioTiming(activeBlockIndex.coerceAtLeast(0))
                val snippet = currentBlocks.getOrNull(activeBlockIndex)?.text?.trim()?.take(90)
                    ?.ifBlank { book?.title ?: "HolosReader" } ?: (book?.title ?: "HolosReader")
                ReaderAudioService.refresh(
                    context = this,
                    title = snippet,
                    subtitle = chapterTitle,
                    album = book?.title,
                    positionMs = posMs,
                    durationMs = durMs,
                    speed = controller.effectiveMediaSessionSpeed(prefs.speechSpeed),
                    owner = controller,
                    ownershipGen = activeTtsOwnershipGen,
                )
            }
            com.holos.reader.tts.TtsSpeedChangeAction.RESTART_LIVE_AT_ACTIVE_BLOCK -> {
                seekPlaybackAt(activeBlockIndex.coerceAtLeast(0))
            }
            com.holos.reader.tts.TtsSpeedChangeAction.STOP_PAUSED_LIVE_TTS -> {
                val bId = book?.id
                if (bId != null) {
                    pendingPausedRestartAnchor = Triple(bId, chapterIndex, currentAnchorBlock())
                }
                controller.stop()
            }
            com.holos.reader.tts.TtsSpeedChangeAction.IDLE_NO_PLAYBACK -> Unit
        }
        if (::audioSheet.isInitialized && audioSheet.isVisible()) {
            audioSheet.updateState(
                activeIdx = activeBlockIndex.coerceAtLeast(0),
                isPlaying = (::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying) ||
                    (::controller.isInitialized && controller.isPlaying),
                isPaused = if (::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying) {
                    mediaOverlayController.isPaused
                } else {
                    ::controller.isInitialized && controller.isPaused
                },
            )
        }
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.8f, 0.9f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2.0f)
        val labels = speeds.map { String.format(Locale.US, "%.2f×", it) }.toTypedArray()
        UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
            .setTitle(tr("Швидкість озвучення", "Speech Speed"))
            .setItems(labels) { _, which ->
                applyReaderSpeedSelection(speeds[which])
            }
            .showThemed()
    }

    private fun showSleepDialog() {
        val labels = arrayOf(
            tr("Вимкнути", "Off"),
            tr("15 хвилин", "15 minutes"),
            tr("30 хвилин", "30 minutes"),
            tr("45 хвилин", "45 minutes"),
            tr("60 хвилин", "60 minutes"),
            tr("Кінець розділу", "End of chapter"),
        )
        UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
            .setTitle(tr("Таймер сну", "Sleep Timer"))
            .setItems(labels) { _, which ->
                controller.setSleepTimerMinutes(0)
                when (which) {
                    0 -> sleepAndLoopCoordinator.setSleepTimerMinutes(0)
                    1 -> sleepAndLoopCoordinator.setSleepTimerMinutes(15)
                    2 -> sleepAndLoopCoordinator.setSleepTimerMinutes(30)
                    3 -> sleepAndLoopCoordinator.setSleepTimerMinutes(45)
                    4 -> sleepAndLoopCoordinator.setSleepTimerMinutes(60)
                    5 -> sleepAndLoopCoordinator.setSleepAtChapterEnd(true)
                }
                controller.setExternalSleepFadeDeadlineMs(sleepAndLoopCoordinator.sleepDeadlineElapsedMs)
                Toast.makeText(this, tr("Таймер: ${labels[which]}", "Sleep timer: ${labels[which]}"), Toast.LENGTH_SHORT).show()
            }
            .showThemed()
    }

    private fun showImageZoomDialog(
        entryPath: String,
        altText: String = "",
        returnBlockPosition: Int = -1,
        returnAnchorView: View? = null,
    ) {
        val session = epubSession ?: return
        val maxW = resources.displayMetrics.widthPixels
        val zoomDecodeMaxW = (maxW * 2).coerceIn(maxW, 2048)
        val chapterGeneration = chapterLoadGen.get()
        val returnFirstVisible = blocksListView.firstVisiblePosition
        val returnTopOffset = blocksListView.getChildAt(0)?.top ?: 0
        val anchorRef = java.lang.ref.WeakReference(returnAnchorView)
        val gallery = ReaderAccessibilitySemantics.extractGalleryItems(currentBlocks)
        var currentIndex = gallery.indexOfFirst {
            (returnBlockPosition >= 0 && it.blockPosition == returnBlockPosition) || it.entryPath == entryPath
        }
        val items = if (currentIndex >= 0) {
            gallery
        } else {
            currentIndex = 0
            listOf(ReaderAccessibilitySemantics.GalleryItem(returnBlockPosition, entryPath, altText.trim(), ""))
        }

        fun decodeGalleryImage(path: String): Bitmap? {
            val loader = galleryImageLoaderForTest
            return if (loader != null) {
                loader(path, zoomDecodeMaxW) { session.loadImage(path, zoomDecodeMaxW) }
            } else {
                session.loadImage(path, zoomDecodeMaxW)
            }
        }

        bgExecutor.execute {
            val initialItem = items[currentIndex]
            val initialBmp = decodeGalleryImage(initialItem.entryPath)
            runOnUiThread {
                if (isFinishing || isDestroyed || epubSession !== session || chapterGeneration != chapterLoadGen.get()) {
                    return@runOnUiThread
                }
                val pal = UiTheme.readerPalette(prefs)
                val en = AppStrings.isEnglish(this@ReaderActivity)
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(12), d(12), d(12), d(4))
                }
                val viewportH = (resources.displayMetrics.heightPixels * 0.44f).toInt().coerceIn(d(220), d(440))
                val imageFrame = FrameLayout(this).apply {
                    setBackgroundColor(0xFF000000.toInt())
                }
                val iv = ZoomableImageView(this).apply {
                    setBackgroundColor(0xFF000000.toInt())
                    isFocusable = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                val unavailableTv = TextView(this).apply {
                    text = tr("Зображення недоступне", "Illustration unavailable")
                    textSize = 14f
                    setTextColor(pal.secondaryText)
                    gravity = Gravity.CENTER
                    setPadding(d(16), d(16), d(16), d(16))
                    visibility = View.GONE
                }
                val loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyle).apply {
                    isIndeterminate = true
                    visibility = View.GONE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                imageFrame.addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                imageFrame.addView(unavailableTv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                imageFrame.addView(loadingBar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                container.addView(imageFrame, LinearLayout.LayoutParams(MATCH_PARENT, viewportH))

                fun makeToolBtn(label: String, desc: String): TextView = TextView(this).apply {
                    text = label
                    contentDescription = desc
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(pal.accentBlue)
                    gravity = Gravity.CENTER
                    minWidth = d(48)
                    minHeight = d(48)
                    setPadding(d(12), d(8), d(12), d(8))
                    background = UiTheme.rounded(pal.cardBg, d(10).toFloat(), pal.divider, 1)
                    isFocusable = true
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = android.widget.Button::class.java.name
                        }
                    }
                }

                // Zoom controls row (accessible + interactive companion to pinch/double-tap/pan)
                val zoomRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(0, d(8), 0, 0)
                }
                val zoomOutBtn = makeToolBtn("−", tr("Зменшити", "Zoom out"))
                val zoomResetBtn = makeToolBtn("100%", tr("Скинути масштаб", "Reset zoom"))
                val zoomInBtn = makeToolBtn("+", tr("Збільшити", "Zoom in"))
                zoomRow.addView(zoomOutBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(8) })
                zoomRow.addView(zoomResetBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(8) })
                zoomRow.addView(zoomInBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                container.addView(zoomRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                fun updateZoomUi(scale: Float) {
                    val pct = (scale * 100f).toInt()
                    zoomResetBtn.text = "$pct%"
                    zoomOutBtn.isEnabled = scale > ZoomableImageView.MIN_SCALE + 0.01f
                    zoomOutBtn.alpha = if (zoomOutBtn.isEnabled) 1f else 0.4f
                    zoomInBtn.isEnabled = scale < ZoomableImageView.MAX_SCALE - 0.01f
                    zoomInBtn.alpha = if (zoomInBtn.isEnabled) 1f else 0.4f
                }
                iv.onZoomChanged = { scale -> updateZoomUi(scale) }
                zoomOutBtn.setOnClickListener { iv.zoomOut() }
                zoomResetBtn.setOnClickListener { iv.resetZoom() }
                zoomInBtn.setOnClickListener { iv.zoomIn() }

                val captionTv = TextView(this).apply {
                    textSize = 14f
                    setTextColor(pal.secondaryText)
                    setPadding(d(4), d(8), d(4), d(4))
                }
                container.addView(captionTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                val mapAreasRow = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, d(4), 0, 0)
                    visibility = View.GONE
                }
                container.addView(mapAreasRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                var prevBtn: TextView? = null
                var nextBtn: TextView? = null
                var counterTv: TextView? = null
                if (items.size > 1) {
                    val navRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, d(8), 0, 0)
                    }
                    prevBtn = makeToolBtn(tr("← Попередня", "← Previous"), tr("Попередня ілюстрація", "Previous illustration"))
                    counterTv = TextView(this).apply {
                        textSize = 13f
                        setTextColor(pal.primaryText)
                        gravity = Gravity.CENTER
                    }
                    nextBtn = makeToolBtn(tr("Наступна →", "Next →"), tr("Наступна ілюстрація", "Next illustration"))
                    navRow.addView(prevBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    navRow.addView(counterTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    navRow.addView(nextBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    container.addView(navRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }

                var dialogRef: AlertDialog? = null
                var dialogDismissed = false
                var loadToken = 0
                fun applyLoadingState(item: ReaderAccessibilitySemantics.GalleryItem, index: Int) {
                    iv.setImageDrawable(null)
                    unavailableTv.visibility = View.GONE
                    loadingBar.visibility = View.VISIBLE
                    zoomRow.visibility = View.GONE
                    iv.contentDescription = ReaderAccessibilitySemantics.imageViewerContentDescription(
                        altText = item.altText,
                        en = en,
                        captionText = item.captionText,
                        galleryIndex = index,
                        galleryTotal = items.size,
                    )
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        iv.stateDescription = tr("Завантаження…", "Loading…")
                    }
                }
                fun applyBitmapState(item: ReaderAccessibilitySemantics.GalleryItem, index: Int, bmp: Bitmap?) {
                    loadingBar.visibility = View.GONE
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        iv.stateDescription = null
                    }
                    if (bmp != null) {
                        iv.setImageBitmap(bmp)
                        unavailableTv.visibility = View.GONE
                        zoomRow.visibility = View.VISIBLE
                        updateZoomUi(iv.currentScale)
                        iv.contentDescription = ReaderAccessibilitySemantics.imageViewerContentDescription(
                            altText = item.altText,
                            en = en,
                            captionText = item.captionText,
                            galleryIndex = index,
                            galleryTotal = items.size,
                        )
                    } else {
                        iv.setImageDrawable(null)
                        unavailableTv.visibility = View.VISIBLE
                        zoomRow.visibility = View.GONE
                        iv.contentDescription = ReaderAccessibilitySemantics.unavailableImageDescription(
                            altText = item.altText,
                            captionText = item.captionText,
                            en = en,
                        )
                    }
                    galleryDecodeCommitCountForTest.incrementAndGet()
                }

                fun renderItem(index: Int, loadBitmap: Boolean, preloadedBmp: Bitmap? = null) {
                    val item = items[index]
                    val captionText = item.captionText.ifEmpty { item.altText }
                    captionTv.text = captionText
                    captionTv.visibility = if (captionText.isNotEmpty()) View.VISIBLE else View.GONE
                    counterTv?.text = "${index + 1} / ${items.size}"
                    counterTv?.contentDescription = ReaderAccessibilitySemantics.galleryPositionLabel(index, items.size, en)
                    prevBtn?.apply {
                        isEnabled = index > 0
                        alpha = if (index > 0) 1f else 0.4f
                    }
                    nextBtn?.apply {
                        isEnabled = index < items.lastIndex
                        alpha = if (index < items.lastIndex) 1f else 0.4f
                    }

                    mapAreasRow.removeAllViews()
                    if (item.imageMapAreas.isNotEmpty()) {
                        mapAreasRow.visibility = View.VISIBLE
                        for (area in item.imageMapAreas.take(8)) {
                            val areaBtn = makeToolBtn(area.label, area.label).apply {
                                textSize = 13f
                                setOnClickListener {
                                    dialogRef?.dismiss()
                                    handleInlineLinkTap(
                                        com.holos.reader.epub.InlineLink(0, area.label.length, area.href),
                                        item.blockPosition.coerceAtLeast(0),
                                    )
                                }
                            }
                            mapAreasRow.addView(
                                areaBtn,
                                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(4) },
                            )
                        }
                    } else {
                        mapAreasRow.visibility = View.GONE
                    }

                    if (!loadBitmap) {
                        ++loadToken
                        applyBitmapState(item, index, preloadedBmp)
                    } else {
                        val token = ++loadToken
                        applyLoadingState(item, index)
                        iv.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                        bgExecutor.execute {
                            val nextBmp = decodeGalleryImage(item.entryPath)
                            runOnUiThread {
                                if (!dialogDismissed &&
                                    dialogRef?.isShowing != false &&
                                    token == loadToken &&
                                    !isFinishing &&
                                    !isDestroyed &&
                                    epubSession === session &&
                                    chapterGeneration == chapterLoadGen.get()
                                ) {
                                    applyBitmapState(item, index, nextBmp)
                                    iv.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
                                    iv.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
                                }
                            }
                        }
                    }
                }

                renderItem(currentIndex, loadBitmap = false, preloadedBmp = initialBmp)
                prevBtn?.setOnClickListener {
                    if (currentIndex > 0) {
                        currentIndex--
                        renderItem(currentIndex, loadBitmap = true)
                    }
                }
                nextBtn?.setOnClickListener {
                    if (currentIndex < items.lastIndex) {
                        currentIndex++
                        renderItem(currentIndex, loadBitmap = true)
                    }
                }

                val dialog = UiTheme.dialogBuilder(this, UiTheme.readerPalette(prefs))
                    .setView(container)
                    .setPositiveButton(tr("Закрити", "Close"), null)
                    .showThemed()
                dialogRef = dialog
                dialog.setOnDismissListener {
                    dialogDismissed = true
                    loadToken++
                    if (isFinishing || isDestroyed || chapterGeneration != chapterLoadGen.get()) return@setOnDismissListener
                    val currentTopOffset = blocksListView.getChildAt(0)?.top ?: 0
                    if (returnFirstVisible >= 0 &&
                        (blocksListView.firstVisiblePosition != returnFirstVisible || currentTopOffset != returnTopOffset)
                    ) {
                        blocksListView.setSelectionFromTop(returnFirstVisible, returnTopOffset)
                    }
                    blocksListView.post {
                        if (isFinishing || isDestroyed || chapterGeneration != chapterLoadGen.get()) return@post
                        val childIdx = ReaderAccessibilitySemantics.resolveVisibleChildIndex(
                            targetAdapterPosition = returnBlockPosition,
                            firstVisiblePosition = blocksListView.firstVisiblePosition,
                            childCount = blocksListView.childCount,
                        )
                        val target = (if (childIdx >= 0) blocksListView.getChildAt(childIdx) else null)
                            ?: anchorRef.get()?.takeIf { it.isAttachedToWindow }
                            ?: blocksListView
                        target.requestFocus()
                        target.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
                        target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
                    }
                }
            }
        }
    }

    // --- Virtualized ViewHolder Adapter for butter-smooth 60fps reading ---

    private inner class BlocksAdapter(private val preview: Boolean = false) : BaseAdapter() {
        var previewBlocks: List<ReaderBlock> = emptyList()
        private val blocks get() = if (preview) previewBlocks else currentBlocks

        override fun getCount(): Int = blocks.size + if (preview) 0 else 1
        override fun getItem(position: Int): Any = blocks.getOrNull(position) ?: "NEXT_CHAPTER"
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = BLOCK_VIEW_TYPE_COUNT
        override fun getItemViewType(position: Int): Int = resolveBlockViewType(blocks.getOrNull(position))

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = UiTheme.readerPalette(prefs)
            val type = getItemViewType(position)

            if (type == 2) {
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@ReaderActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, d(8), 0, d(8))
                }
                row.removeAllViews()
                val prev = previousLinearChapterIndex
                val next = nextLinearChapterIndex
                fun makeChapterNavButton(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this@ReaderActivity).apply {
                    text = label
                    contentDescription = desc
                    gravity = Gravity.CENTER
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    minHeight = d(48)
                    setPadding(d(14), d(12), d(14), d(12))
                    background = UiTheme.rounded(p.cardBg, d(14).toFloat())
                    setTextColor(p.primaryText)
                    isFocusable = true
                    isAccessibilityHeading = false
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = android.widget.Button::class.java.name
                        }
                    }
                    setOnClickListener { onClick() }
                }
                if (prev != null) {
                    val prevBtn = makeChapterNavButton(
                        tr("← Попередній розділ", "← Previous chapter"),
                        tr("Попередній розділ", "Previous chapter"),
                    ) {
                        loadChapter(prev, autoPlay = isAudioActivelyPlaying())
                    }
                    row.addView(
                        prevBtn,
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                            if (next != null) rightMargin = d(8)
                        },
                    )
                }
                if (next != null) {
                    val nextBtn = makeChapterNavButton(
                        tr("Наступний розділ →", "Next chapter →"),
                        tr("Наступний розділ", "Next chapter"),
                    ) {
                        loadChapter(next, autoPlay = isAudioActivelyPlaying())
                    }
                    row.addView(nextBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                } else {
                    val endTv = TextView(this@ReaderActivity).apply {
                        text = tr("Кінець книги", "End of book")
                        gravity = Gravity.CENTER
                        textSize = 14f
                        setTypeface(typeface, Typeface.BOLD)
                        minHeight = d(48)
                        setPadding(d(14), d(12), d(14), d(12))
                        background = UiTheme.rounded(p.cardBg, d(14).toFloat())
                        setTextColor(p.secondaryText)
                        isAccessibilityHeading = false
                    }
                    row.addView(
                        endTv,
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                            if (prev != null) leftMargin = d(8)
                        },
                    )
                }
                return row
            }

            val block = blocks[position]
            val en = AppStrings.isEnglish(this@ReaderActivity)

            if (type == 3) {
                val hsv = (convertView as? HorizontalScrollView) ?: HorizontalScrollView(this@ReaderActivity).apply {
                    isFillViewport = true
                    isHorizontalScrollBarEnabled = true
                    isScrollbarFadingEnabled = false
                }
                val textA11y = ReaderAccessibilitySemantics.textBlockSemantics(block, en = en)
                val tableA11y = textA11y.tableRowInfo
                hsv.isAccessibilityHeading = false
                hsv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    hsv.stateDescription = textA11y.stateDescription
                }
                hsv.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        if (tableA11y != null) {
                            info.collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo.obtain(
                                tableA11y.rowIndex,
                                tableA11y.maxRowSpan.coerceAtLeast(1),
                                0,
                                tableA11y.columnCount.coerceAtLeast(1),
                                tableA11y.isHeader,
                            )
                        }
                    }
                }
                val isActiveTtsRow = !preview && position == activeBlockIndex && prefs.ttsHighlightGranularity != "OFF"
                val rowBgColor = when {
                    isActiveTtsRow -> Color.argb(
                        if (p.isDark) 72 else 54,
                        Color.red(prefs.ttsHighlightColor),
                        Color.green(prefs.ttsHighlightColor),
                        Color.blue(prefs.ttsHighlightColor),
                    )
                    block.isTableHeader -> Color.argb(
                        if (p.isDark) 235 else 255,
                        (Color.red(p.cardBg) * 0.92f).toInt(),
                        (Color.green(p.cardBg) * 0.92f).toInt(),
                        (Color.blue(p.cardBg) * 0.96f).toInt(),
                    )
                    else -> p.cardBg
                }
                hsv.background = UiTheme.rounded(rowBgColor, d(6).toFloat(), p.divider, d(1).coerceAtLeast(1))

                val rowLayout = (hsv.getChildAt(0) as? LinearLayout) ?: LinearLayout(this@ReaderActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    hsv.addView(this, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                rowLayout.removeAllViews()
                rowLayout.layoutDirection = when (block.dir) {
                    com.holos.reader.epub.TextDirectionHint.RTL -> View.LAYOUT_DIRECTION_RTL
                    com.holos.reader.epub.TextDirectionHint.LTR -> View.LAYOUT_DIRECTION_LTR
                    else -> View.LAYOUT_DIRECTION_LOCALE
                }

                val fontSize = prefs.fontSizeSp
                val fontScale = resources.configuration.fontScale.coerceAtLeast(1f)
                val colWidthsDp = ReaderAccessibilitySemantics.computeTableColumnWidthsDp(
                    blocks = blocks,
                    tableRowPosition = position,
                    fontSizeSp = fontSize,
                    fontScale = fontScale,
                )
                val slots = ReaderAccessibilitySemantics.buildTableGridSlots(block)
                val tf = ReaderSettingsActivity.resolveTypeface(
                    this@ReaderActivity,
                    prefs,
                    epubSession?.resolveBookTypeface(cacheDir, prefs.fontWeight >= 600),
                )
                val totalRows = tableA11y?.rowCount ?: block.tableRowCount.coerceAtLeast(1)
                val totalCols = tableA11y?.columnCount ?: colWidthsDp.size.coerceAtLeast(1)

                for ((slotIdx, slot) in slots.withIndex()) {
                    if (slotIdx > 0) {
                        val divider = View(this@ReaderActivity).apply {
                            setBackgroundColor(p.divider)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        rowLayout.addView(divider, LinearLayout.LayoutParams(d(1).coerceAtLeast(1), MATCH_PARENT))
                    }
                    when (slot) {
                        is ReaderAccessibilitySemantics.TableGridSlot.RowSpanSpacer -> {
                            var widthDp = 0
                            for (c in slot.colIndex until (slot.colIndex + slot.colSpan)) {
                                widthDp += colWidthsDp.getOrElse(c) { 96 }
                            }
                            val spacer = View(this@ReaderActivity).apply {
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            }
                            rowLayout.addView(spacer, LinearLayout.LayoutParams(d(widthDp), MATCH_PARENT))
                        }
                        is ReaderAccessibilitySemantics.TableGridSlot.Cell -> {
                            val cell = slot.cell
                            var widthDp = 0
                            for (c in cell.colIndex until (cell.colIndex + cell.colSpan.coerceAtLeast(1))) {
                                widthDp += colWidthsDp.getOrElse(c) { 96 }
                            }
                            val cellBox = LinearLayout(this@ReaderActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(d(8), d(6), d(8), d(6))
                                if (cell.isHeader && !block.isTableHeader) {
                                    setBackgroundColor(Color.argb(if (p.isDark) 28 else 16, Color.red(p.primaryText), Color.green(p.primaryText), Color.blue(p.primaryText)))
                                }
                                contentDescription = ReaderAccessibilitySemantics.tableCellContentDescription(
                                    cell = cell,
                                    rowCount = totalRows,
                                    columnCount = totalCols,
                                    en = en,
                                )
                                accessibilityDelegate = object : View.AccessibilityDelegate() {
                                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                                        super.onInitializeAccessibilityNodeInfo(host, info)
                                        info.collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo.obtain(
                                            cell.rowIndex.coerceAtLeast(0),
                                            cell.rowSpan.coerceAtLeast(1),
                                            cell.colIndex.coerceAtLeast(0),
                                            cell.colSpan.coerceAtLeast(1),
                                            cell.isHeader,
                                        )
                                    }
                                }
                            }
                            if (cell.text.isNotBlank()) {
                                val cellTv = TextView(this@ReaderActivity).apply {
                                    text = cell.text
                                    textSize = (fontSize - 1.5f).coerceAtLeast(12f)
                                    setTextColor(p.primaryText)
                                    setTypeface(tf, if (cell.isHeader || block.isTableHeader) Typeface.BOLD else Typeface.NORMAL)
                                    setLineSpacing(0f, prefs.lineSpacingMult)
                                    textDirection = when (block.dir) {
                                        com.holos.reader.epub.TextDirectionHint.RTL -> View.TEXT_DIRECTION_RTL
                                        com.holos.reader.epub.TextDirectionHint.LTR -> View.TEXT_DIRECTION_LTR
                                        else -> View.TEXT_DIRECTION_FIRST_STRONG
                                    }
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                }
                                cellBox.addView(cellTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                            }
                            val cellImgPath = cell.imageEntryPath
                            if (cellImgPath != null) {
                                val thumbIv = ImageView(this@ReaderActivity).apply {
                                    adjustViewBounds = true
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                    minimumHeight = d(48)
                                    maxHeight = d(140)
                                    setPadding(0, if (cell.text.isNotBlank()) d(4) else 0, 0, 0)
                                    tag = cellImgPath
                                    if (cell.isDecorativeImage) {
                                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                        isClickable = false
                                    } else {
                                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                        val alt = cell.imageAlt?.trim().orEmpty()
                                        val openAction = tr("Відкрити ілюстрацію", "Open illustration")
                                        contentDescription = if (alt.isNotEmpty()) "$alt. $openAction" else openAction
                                        isClickable = !preview
                                        isFocusable = !preview
                                        if (!preview) {
                                            setOnClickListener { view ->
                                                showImageZoomDialog(
                                                    entryPath = cellImgPath,
                                                    altText = alt,
                                                    returnBlockPosition = position,
                                                    returnAnchorView = view,
                                                )
                                            }
                                        }
                                    }
                                }
                                cellBox.addView(thumbIv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                                val maxThumbW = d(widthDp).coerceAtLeast(d(96))
                                bgExecutor.execute {
                                    val bmp = try {
                                        epubSession?.loadImage(cellImgPath, maxThumbW)
                                    } catch (_: Throwable) {
                                        null
                                    }
                                    if (thumbIv.tag == cellImgPath && !isFinishing && !isDestroyed) {
                                        runOnUiThread {
                                            if (thumbIv.tag == cellImgPath && !isFinishing && !isDestroyed) {
                                                if (bmp != null) {
                                                    thumbIv.setImageBitmap(bmp)
                                                } else {
                                                    thumbIv.setBackgroundColor(p.cardBg)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (!preview) {
                                cellBox.setOnClickListener { handleReaderTap() }
                            }
                            rowLayout.addView(cellBox, LinearLayout.LayoutParams(d(widthDp), WRAP_CONTENT))
                        }
                    }
                }
                return hsv
            }

            if (type == 1) {
                val iv = (convertView as? ImageView) ?: ImageView(this@ReaderActivity).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(0, d(8), 0, d(8))
                }
                val imgPath = block.imageEntryPath
                val imgA11y = ReaderAccessibilitySemantics.imageSemantics(
                    block = block,
                    nextBlock = blocks.getOrNull(position + 1),
                    en = en,
                    preview = preview,
                )
                iv.tag = imgPath
                iv.setImageDrawable(null)
                iv.isAccessibilityHeading = false
                if (imgA11y.isDecorative) {
                    iv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    iv.contentDescription = null
                    iv.isClickable = false
                    iv.isFocusable = false
                    iv.setOnClickListener(null)
                } else {
                    iv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    iv.contentDescription = imgA11y.contentDescription
                    iv.isClickable = imgA11y.clickable
                    iv.isFocusable = imgA11y.clickable
                    if (imgA11y.clickable && imgPath != null) {
                        iv.setOnClickListener { view ->
                            showImageZoomDialog(
                                entryPath = imgPath,
                                altText = block.text,
                                returnBlockPosition = position,
                                returnAnchorView = view,
                            )
                        }
                    } else {
                        iv.setOnClickListener(null)
                    }
                }
                if (imgPath != null) {
                    val maxW = resources.displayMetrics.widthPixels - d(36)
                    bgExecutor.execute {
                        val bmp = try {
                            epubSession?.loadImage(imgPath, maxW)
                        } catch (_: Throwable) {
                            null
                        }
                        if (iv.tag == imgPath && !isFinishing && !isDestroyed) {
                            runOnUiThread {
                                if (iv.tag == imgPath && !isFinishing && !isDestroyed) {
                                    if (bmp != null) {
                                        iv.minimumHeight = 0
                                        iv.setBackgroundColor(Color.TRANSPARENT)
                                        iv.setImageBitmap(bmp)
                                    } else {
                                        iv.minimumHeight = if (imgA11y.isDecorative) 0 else d(72)
                                        iv.setImageDrawable(null)
                                        iv.setBackgroundColor(UiTheme.readerPalette(prefs).cardBg)
                                    }
                                    iv.colorFilter = if (prefs.invertImagesInDark && UiTheme.readerPalette(prefs).isDark) {
                                        ColorMatrixColorFilter(floatArrayOf(
                                            -1f, 0f, 0f, 0f, 255f,
                                            0f, -1f, 0f, 0f, 255f,
                                            0f, 0f, -1f, 0f, 255f,
                                            0f, 0f, 0f, 1f, 0f,
                                        ))
                                    } else null
                                }
                            }
                        }
                    }
                }
                return iv
            }

            val tv = (convertView as? HighlightTextView) ?: HighlightTextView(this@ReaderActivity)
            val textA11y = ReaderAccessibilitySemantics.textBlockSemantics(block, en = en)
            tv.isAccessibilityHeading = textA11y.isHeading
            tv.contentDescription = textA11y.contentDescription
            tv.importantForAccessibility = if (textA11y.isDecorative) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                tv.stateDescription = textA11y.stateDescription
            }
            val tableA11y = textA11y.tableRowInfo
            if ((!preview && block.links.isNotEmpty()) || tableA11y != null) {
                val blockLinks = if (!preview) block.links else emptyList()
                val linkLabels = if (blockLinks.isNotEmpty()) {
                    EpubNavigationHelper.buildLinkAccessibilityLabels(block, en)
                } else emptyList()
                val primaryActionLabel = when {
                    blockLinks.isEmpty() -> null
                    blockLinks.size == 1 -> {
                        val only = blockLinks[0]
                        when {
                            only.isNoteRef -> tr("Відкрити примітку", "Open note")
                            only.isBacklink -> tr("Повернутися до тексту", "Return to text")
                            else -> tr("Перейти за посиланням", "Follow link")
                        }
                    }
                    else -> tr("Вибрати посилання (${blockLinks.size})", "Choose link (${blockLinks.size})")
                }
                val customActionBaseId = 0x7F0A0500
                tv.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        if (tableA11y != null) {
                            info.collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo.obtain(
                                tableA11y.rowIndex,
                                tableA11y.maxRowSpan.coerceAtLeast(1),
                                0,
                                tableA11y.columnCount.coerceAtLeast(1),
                                tableA11y.isHeader,
                            )
                        }
                        if (primaryActionLabel != null) {
                            info.addAction(
                                AccessibilityNodeInfo.AccessibilityAction(
                                    AccessibilityNodeInfo.ACTION_CLICK,
                                    primaryActionLabel,
                                ),
                            )
                        }
                        if (blockLinks.size > 1) {
                            val maxActions = minOf(blockLinks.size, 12)
                            for (idx in 0 until maxActions) {
                                info.addAction(
                                    AccessibilityNodeInfo.AccessibilityAction(
                                        customActionBaseId + idx,
                                        linkLabels[idx],
                                    ),
                                )
                            }
                        }
                    }

                    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                        if (blockLinks.isNotEmpty() && action == AccessibilityNodeInfo.ACTION_CLICK) {
                            if (blockLinks.size == 1) {
                                handleInlineLinkTap(blockLinks[0], position)
                            } else {
                                showBlockLinksChooser(block, position)
                            }
                            return true
                        }
                        if (blockLinks.size > 1 && action >= customActionBaseId && action < customActionBaseId + minOf(blockLinks.size, 12)) {
                            val idx = action - customActionBaseId
                            handleInlineLinkTap(blockLinks[idx], position)
                            return true
                        }
                        return super.performAccessibilityAction(host, action, args)
                    }
                }
            } else {
                tv.accessibilityDelegate = null
            }
            val typo = if (prefs.respectPublisherStyles) block.typography else com.holos.reader.epub.BlockTypographyStyle()
            val effectiveLineSpacing = typo.lineHeightMult?.let { maxOf(prefs.lineSpacingMult, it) } ?: prefs.lineSpacingMult
            tv.setLineSpacing(0f, effectiveLineSpacing)
            tv.letterSpacing = prefs.letterSpacingEm
            tv.hyphenationFrequency = if (typo.hyphensNone || block.typography.preservesSpaces) {
                Layout.HYPHENATION_FREQUENCY_NONE
            } else {
                Layout.HYPHENATION_FREQUENCY_NORMAL
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val wantJustify = (prefs.fullJustification || typo.textAlign == com.holos.reader.epub.TextAlignmentHint.JUSTIFY) &&
                    block.type == BlockType.PARAGRAPH &&
                    !typo.preservesSpaces
                tv.justificationMode = if (wantJustify) {
                    Layout.JUSTIFICATION_MODE_INTER_WORD
                } else {
                    Layout.JUSTIFICATION_MODE_NONE
                }
            }
            val tf = ReaderSettingsActivity.resolveTypeface(this@ReaderActivity, prefs, epubSession?.resolveBookTypeface(cacheDir, prefs.fontWeight >= 600))
            val fontSize = prefs.fontSizeSp

            if (block.type == BlockType.HR) {
                tv.setDialogueHighlights(emptyList())
                tv.setAnnotationHighlights(emptyList())
                tv.setParagraphHighlight(false)
                tv.clearWordHighlight()
                tv.setOnLongClickListener(null)
                tv.isLongClickable = false
                tv.text = "•  •  •"
                tv.gravity = Gravity.CENTER
                tv.textSize = 14f
                tv.setTextColor(p.mutedText)
                tv.setPadding(0, d(12), 0, d(12))
                tv.background = null
                if (!preview) {
                    paintContinuePulse(tv, position, keepBackground = false)
                    tv.setOnTouchListener { _, ev -> when (ev.actionMasked) { android.view.MotionEvent.ACTION_DOWN -> { val loc = IntArray(2); blocksListView.getLocationOnScreen(loc); lastTapX = ev.rawX - loc[0]; lastTapY = ev.rawY - loc[1]; hasValidTouchTap = true }; android.view.MotionEvent.ACTION_CANCEL -> { hasValidTouchTap = false } }; false }
                    tv.setOnClickListener { handleReaderTap() }
                } else {
                    tv.setOnTouchListener(null)
                    tv.setOnClickListener(null)
                    tv.isClickable = false
                }
                return tv
            }

            // Render rich inline spans + Bionic Reading + silky rounded-pill word & soft card highlight
            tv.text = buildBlockSpannable(block, position, p, highlight = !preview)
            if (!preview) {
                applyBlockHighlightToView(tv, position, p)
            } else {
                tv.setDialogueHighlights(emptyList())
                tv.setAnnotationHighlights(emptyList())
                tv.setParagraphHighlight(false)
                tv.clearWordHighlight()
            }
            tv.setTextColor(if (block.type == BlockType.CAPTION || block.type == BlockType.FOOTNOTE) p.secondaryText else p.primaryText)
            tv.textLocale = block.lang?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { java.util.Locale.forLanguageTag(it) }
                ?: java.util.Locale.getDefault()
            tv.textDirection = when (block.dir) {
                com.holos.reader.epub.TextDirectionHint.RTL -> View.TEXT_DIRECTION_RTL
                com.holos.reader.epub.TextDirectionHint.LTR -> View.TEXT_DIRECTION_LTR
                else -> View.TEXT_DIRECTION_FIRST_STRONG
            }
            tv.layoutDirection = when (block.dir) {
                com.holos.reader.epub.TextDirectionHint.RTL -> View.LAYOUT_DIRECTION_RTL
                com.holos.reader.epub.TextDirectionHint.LTR -> View.LAYOUT_DIRECTION_LTR
                else -> View.LAYOUT_DIRECTION_LOCALE
            }
            tv.gravity = when (typo.textAlign) {
                com.holos.reader.epub.TextAlignmentHint.CENTER -> Gravity.CENTER_HORIZONTAL
                com.holos.reader.epub.TextAlignmentHint.END -> Gravity.END
                com.holos.reader.epub.TextAlignmentHint.START,
                com.holos.reader.epub.TextAlignmentHint.JUSTIFY,
                -> Gravity.START
                null -> if (block.type == BlockType.HEADING_1 || block.type == BlockType.CAPTION) Gravity.CENTER_HORIZONTAL else Gravity.START
            }
            tv.background = if (block.type == BlockType.TABLE_ROW) UiTheme.rounded(p.cardBg, d(8).toFloat()) else null
            if (!preview) paintContinuePulse(tv, position, keepBackground = block.type == BlockType.TABLE_ROW)

            val emPx = (fontSize * resources.displayMetrics.scaledDensity).coerceAtLeast(8f)
            val cssStartPad = ((typo.marginStartEm ?: 0f) * emPx).toInt().coerceIn(0, d(96))
            val cssEndPad = ((typo.marginEndEm ?: 0f) * emPx).toInt().coerceIn(0, d(96))

            when (block.type) {
                BlockType.HEADING_1 -> {
                    tv.textSize = fontSize + 5f
                    tv.setTypeface(tf, Typeface.BOLD)
                    tv.setPaddingRelative(d(4) + cssStartPad, d(14), d(4) + cssEndPad, d(10))
                }
                BlockType.HEADING_2 -> {
                    tv.textSize = fontSize + 3f
                    tv.setTypeface(tf, Typeface.BOLD)
                    tv.setPaddingRelative(d(4) + cssStartPad, d(12), d(4) + cssEndPad, d(8))
                }
                BlockType.HEADING_3 -> {
                    tv.textSize = fontSize + 1.5f
                    tv.setTypeface(tf, Typeface.BOLD)
                    tv.setPaddingRelative(d(4) + cssStartPad, d(10), d(4) + cssEndPad, d(6))
                }
                BlockType.BLOCKQUOTE -> {
                    val bqSize = typo.fontSizeEm?.let { (fontSize * it).coerceIn(11f, 44f) } ?: (fontSize - 1f)
                    tv.textSize = bqSize
                    tv.setTypeface(tf, Typeface.ITALIC)
                    tv.setPaddingRelative(d(20) + cssStartPad, d(6), d(8) + cssEndPad, d(6))
                }
                BlockType.TABLE_ROW -> {
                    tv.textSize = fontSize - 2f
                    tv.typeface = if (block.isTableHeader) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
                    tv.setPaddingRelative(d(10), d(6), d(10), d(6))
                }
                BlockType.LIST_ITEM -> {
                    tv.textSize = fontSize
                    tv.typeface = tf
                    val indent = d(8 + block.listDepth.coerceIn(0, 4) * 16) + cssStartPad
                    tv.setPaddingRelative(indent, d(prefs.paragraphMarginDp), d(8) + cssEndPad, d(prefs.paragraphMarginDp))
                }
                BlockType.CAPTION, BlockType.FOOTNOTE -> {
                    tv.textSize = fontSize - 3f
                    tv.setTypeface(tf, Typeface.ITALIC)
                    tv.setPaddingRelative(d(8) + cssStartPad, d(4), d(8) + cssEndPad, d(8))
                }
                else -> {
                    val bodySize = typo.fontSizeEm?.let { (fontSize * it).coerceIn(11f, 44f) } ?: fontSize
                    tv.textSize = bodySize
                    val baseTf = if (typo.isMonospace) Typeface.MONOSPACE else tf
                    val styleBits = when {
                        typo.isBold && typo.isItalic -> Typeface.BOLD_ITALIC
                        typo.isBold -> Typeface.BOLD
                        typo.isItalic -> Typeface.ITALIC
                        else -> Typeface.NORMAL
                    }
                    tv.setTypeface(baseTf, styleBits)
                    val hPad = if (!preview && position == activeBlockIndex && prefs.ttsHighlightGranularity != "OFF") d(12) else d(6)
                    tv.setPaddingRelative(hPad + cssStartPad, d(prefs.paragraphMarginDp), d(8) + cssEndPad, d(prefs.paragraphMarginDp))
                }
            }

            if (!preview) {
                var localTapX = -1f
                var localTapY = -1f
                var draggingHandle = 0 // -1 = start handle, +1 = end handle, 0 = none
                var dragAnchorStart = -1
                var dragAnchorEnd = -1
                var longPressDragActive = false

                fun updateDraggedRange(sess: InlineSelectionSession, rawX: Float, rawY: Float) {
                    val off = clampedCharOffsetAt(tv, rawX, rawY) ?: return
                    val word = AnnotationSelection.wordRangeAt(block.text, off)
                    val targetPos = if (draggingHandle < 0) (word?.start ?: off) else (word?.end ?: off)
                    val newStart: Int
                    val newEnd: Int
                    if (draggingHandle < 0) {
                        if (targetPos < dragAnchorEnd) {
                            newStart = targetPos
                            newEnd = dragAnchorEnd
                        } else {
                            newStart = dragAnchorStart
                            newEnd = (word?.end ?: off).coerceAtLeast(newStart + 1).coerceAtMost(block.text.length)
                        }
                    } else {
                        if (targetPos > dragAnchorStart) {
                            newStart = dragAnchorStart
                            newEnd = targetPos
                        } else {
                            newStart = (word?.start ?: off).coerceAtLeast(0)
                            newEnd = dragAnchorEnd
                        }
                    }
                    val norm = AnnotationSelection.normalizeUserRange(block.text, newStart, newEnd) ?: return
                    if (norm.start != sess.startOffset || norm.end != sess.endOffset) {
                        sess.startOffset = norm.start
                        sess.endOffset = norm.end
                        // If user resized away from an existing annotation's exact span, treat as new selection range
                        val ex = sess.existingAnnotation
                        if (ex != null && (ex.startOffset != norm.start || ex.endOffset != norm.end)) {
                            sess.existingAnnotation = null
                            selectionToolbar.updateState(sess.activeStyle, sess.activeColor, false, "")
                        }
                        tv.setActiveSelection(norm.start, norm.end)
                    }
                }

                tv.setOnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            val loc = IntArray(2)
                            blocksListView.getLocationOnScreen(loc)
                            lastTapX = ev.rawX - loc[0]
                            lastTapY = ev.rawY - loc[1]
                            localTapX = ev.x
                            localTapY = ev.y
                            hasValidTouchTap = true
                            longPressDragActive = false
                            val sess = inlineSelection
                            if (sess != null && sess.block.index == block.index) {
                                val hit = tv.hitTestSelectionHandle(ev.x, ev.y)
                                if (hit != 0) {
                                    draggingHandle = hit
                                    dragAnchorStart = sess.startOffset
                                    dragAnchorEnd = sess.endOffset
                                    tv.parent?.requestDisallowInterceptTouchEvent(true)
                                    selectionToolbar.visibility = View.INVISIBLE
                                    return@setOnTouchListener true
                                }
                            }
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val sess = inlineSelection
                            if (sess != null && sess.block.index == block.index && (draggingHandle != 0 || longPressDragActive)) {
                                if (longPressDragActive && draggingHandle == 0) {
                                    draggingHandle = 1
                                    dragAnchorStart = sess.startOffset
                                    dragAnchorEnd = sess.endOffset
                                    selectionToolbar.visibility = View.INVISIBLE
                                }
                                updateDraggedRange(sess, ev.x, ev.y)
                                return@setOnTouchListener true
                            }
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                            if (draggingHandle != 0 || longPressDragActive) {
                                val wasDragging = draggingHandle != 0
                                draggingHandle = 0
                                longPressDragActive = false
                                tv.parent?.requestDisallowInterceptTouchEvent(false)
                                repositionInlineSelectionToolbar()
                                if (wasDragging) return@setOnTouchListener true
                            }
                            if (ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                                hasValidTouchTap = false
                                localTapX = -1f
                                localTapY = -1f
                            }
                        }
                    }
                    false
                }
                tv.setOnClickListener {
                    if (inlineSelection != null) {
                        val b = book
                        val tappedAnn = if (b != null) findTappedAnnotation(tv, block, localTapX, localTapY) else null
                        if (b != null && tappedAnn != null && tappedAnn.annotation.id != inlineSelection?.existingAnnotation?.id) {
                            startInlineSelection(tv, position, block, tappedAnn.startOffset, tappedAnn.endOffset, tappedAnn.annotation)
                        } else {
                            dismissInlineSelection()
                        }
                        return@setOnClickListener
                    }
                    val tappedLink = findTappedLink(tv, block, localTapX, localTapY)
                    if (tappedLink != null) {
                        handleInlineLinkTap(tappedLink, position)
                    } else {
                        val b = book
                        val tappedAnn = if (b != null) findTappedAnnotation(tv, block, localTapX, localTapY) else null
                        if (b != null && tappedAnn != null) {
                            startInlineSelection(tv, position, block, tappedAnn.startOffset, tappedAnn.endOffset, tappedAnn.annotation)
                        } else {
                            handleReaderTap()
                        }
                    }
                }
                tv.setOnLongClickListener {
                    val b = book
                    if (b == null || block.text.isBlank()) {
                        startPlaybackAt(position)
                    } else {
                        val tapOffset = charOffsetAt(tv, localTapX, localTapY)
                            ?: clampedCharOffsetAt(tv, localTapX, localTapY)
                            ?: 0
                        val existingSpans = chapterAnnotationsState.spansForBlock(b.id, chapterIndex, block.index)
                        val hitSpan = AnnotationSelection.findMatchingSpan(existingSpans, tapOffset, tolerance = 1)
                        if (hitSpan != null) {
                            startInlineSelection(tv, position, block, hitSpan.startOffset, hitSpan.endOffset, hitSpan.annotation)
                        } else {
                            val word = AnnotationSelection.wordRangeAt(block.text, tapOffset)
                                ?: AnnotationSelection.paragraphRange(block.text)
                            startInlineSelection(tv, position, block, word.start, word.end, existingAnnotation = null)
                            longPressDragActive = true
                            tv.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (prefs.hapticFeedback) {
                            tv.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        }
                    }
                    true
                }
            }
            return tv
        }
    }

    private fun openTocSheet(tab: Int) {
        val b = book ?: return
        tocSheet.updatePublicationNavigation(epubPageList, epubLandmarks, epubSpine)
        tocSheet.show(b, coverBitmap, chapterIndex, initialTab = tab)
        updateReaderCanvasAccessibilityForOverlays()
    }

    private fun openSettingsSheet(tabIndex: Int = 0) {
        startActivity(
            Intent(this, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, tabIndex)
                .putExtra(ReaderSettingsActivity.EXTRA_AS_SHEET, true)
        )
    }

    private fun closeAllBottomPanels(except: View? = null) {
        if (::lightThemeBar.isInitialized && lightThemeBar !== except) lightThemeBar.visibility = View.GONE
        if (::bookScrubberBar.isInitialized && bookScrubberBar !== except) {
            finishScrubberPreview()
            bookScrubberBar.visibility = View.GONE
        }
        if (::quickFontBar.isInitialized && quickFontBar !== except) quickFontBar.visibility = View.GONE
        val anyOpen = (::lightThemeBar.isInitialized && lightThemeBar.visibility == View.VISIBLE) ||
            (::bookScrubberBar.isInitialized && bookScrubberBar.visibility == View.VISIBLE) ||
            (::quickFontBar.isInitialized && quickFontBar.visibility == View.VISIBLE)
        if (anyOpen) {
            miniPlayerPill.visibility = View.GONE
        } else if (com.holos.reader.tts.ReaderNarrationOwnerPolicy.shouldShowMiniPlayer(
                chromeVisible = chromeVisible,
                anyQuickPanelOpen = false,
                isTtsPlaying = ::controller.isInitialized && controller.isPlaying,
                isTtsPaused = ::controller.isInitialized && controller.isPaused,
                isMediaOverlayPlaying = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying,
                isMediaOverlayPaused = ::mediaOverlayController.isInitialized && mediaOverlayController.isPaused,
            )
        ) {
            miniPlayerPill.visibility = View.VISIBLE
        }
        refreshQuickPanelsUi()
    }


    private fun toggleLightThemeBar() {
        if (!::lightThemeBar.isInitialized) return
        val show = lightThemeBar.visibility != View.VISIBLE
        lightThemeBar.visibility = if (show) View.VISIBLE else View.GONE
        closeAllBottomPanels(except = if (show) lightThemeBar else null)
    }

    private fun toggleQuickFontBar() {
        if (!::quickFontBar.isInitialized) return
        val show = quickFontBar.visibility != View.VISIBLE
        quickFontBar.visibility = if (show) View.VISIBLE else View.GONE
        closeAllBottomPanels(except = if (show) quickFontBar else null)
    }

    private fun buildLightThemeBar(): LinearLayout {
        val initBri = if (prefs.readerBrightness < 0f) 50f else (prefs.readerBrightness * 100f).coerceIn(1f, 100f)
        brightnessSlider = PillSliderView(this).apply {
            contentDescription = tr("Яскравість", "Brightness")
            accessibilityValueFormatter = { "${it.roundToInt()}%" }
            minValue = 1f
            maxValue = 100f
            step = 1f
            leftIconRes = R.drawable.ic_palette
            rightIconRes = R.drawable.ic_palette
            setCurrentValue(initBri)
            onValueLive = { v ->
                val b = (v / 100f).coerceIn(0.01f, 1.0f)
                val lp = window.attributes
                lp.screenBrightness = b
                window.attributes = lp
            }
            onValueCommitted = { v ->
                prefs.readerBrightness = (v / 100f).coerceIn(0.01f, 1.0f)
            }
            onValueCancelled = {
                // Preserve system-controlled brightness when an uncommitted drag is cancelled.
                window.attributes = window.attributes.apply { screenBrightness = prefs.readerBrightness }
            }
        }

        lightColorLabelTv = TextView(this).apply {
            text = AppStrings.t(this@ReaderActivity, "Колір", "Color")
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(d(4), d(14), d(4), d(10))
        }

        themeCardsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            for ((idx, t) in ReaderTheme.entries.withIndex()) {
                val tp = UiTheme.palette(t)
                val card = TextView(context).apply {
                    text = AppStrings.themeLabel(this@ReaderActivity, t)
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(tp.primaryText)
                    tag = t
                    minWidth = d(86)
                    setPadding(d(16), d(13), d(16), d(13))
                    setOnClickListener {
                        setActiveReaderTheme(t)
                        applyTheme()
                    }
                }
                addView(card, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = d(10)
                })
            }
        }
        val themeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(themeCardsRow)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            elevation = d(8).toFloat()
            setPadding(d(16), d(16), d(16), d(12))
            addView(brightnessSlider, LinearLayout.LayoutParams(MATCH_PARENT, d(48)))
            addView(lightColorLabelTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(themeScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun buildQuickFontBar(): LinearLayout {
        quickFontSlider = PillSliderView(this).apply {
            contentDescription = tr("Розмір шрифту", "Font size")
            minValue = 14f
            maxValue = 28f
            step = 1f
            leftText = "A"
            rightText = "A"
            leftTextSizeSp = 12f
            rightTextSizeSp = 18f
            setCurrentValue(prefs.fontSizeSp)
            onValueLive = { v ->
                writeQuickTypography { prefs.fontSizeSp = v }
                scheduleBlocksRelayout()
            }
            onValueCommitted = { v -> applyCommittedFontSize(v) }
        }

        quickMarginSlider = PillSliderView(this).apply {
            contentDescription = tr("Бічні відступи", "Side margins")
            accessibilityValueFormatter = { it.roundToInt().toString() }
            minValue = 8f
            maxValue = 40f
            step = 2f
            leftText = AppStrings.t(this@ReaderActivity, "Вузькі", "Small")
            rightText = AppStrings.t(this@ReaderActivity, "Широкі", "Large")
            leftTextSizeSp = 12f
            rightTextSizeSp = 12f
            thumbIconRes = R.drawable.ic_layout
            thumbValueFormatter = null
            setCurrentValue(prefs.sideMarginDp.toFloat())
            onValueLive = { v ->
                val side = d(v.roundToInt())
                blocksListView.setPadding(side, d(4), side, d(130))
            }
            onValueCommitted = { v ->
                prefs.sideMarginDp = v.roundToInt()
                val side = d(prefs.sideMarginDp)
                blocksListView.setPadding(side, d(4), side, d(130))
            }
        }

        quickLineSlider = PillSliderView(this).apply {
            contentDescription = tr("Міжрядковий інтервал", "Line spacing")
            accessibilityValueFormatter = { String.format(java.util.Locale.getDefault(), "%.1f", it) }
            minValue = 1.1f
            maxValue = 2.0f
            step = 0.1f
            leftText = AppStrings.t(this@ReaderActivity, "Менший", "Small")
            rightText = AppStrings.t(this@ReaderActivity, "Більший", "Large")
            leftTextSizeSp = 12f
            rightTextSizeSp = 12f
            thumbIconRes = R.drawable.ic_menu
            thumbValueFormatter = null
            setCurrentValue(prefs.lineSpacingMult)
            onValueLive = { v ->
                writeQuickTypography { prefs.lineSpacingMult = v }
                scheduleBlocksRelayout()
            }
            onValueCommitted = { v ->
                writeQuickTypography { prefs.lineSpacingMult = v }
                commitBlocksRelayout()
            }
        }

        val dualRow = LinearLayout(this).apply {
            val stacked = resources.configuration.fontScale >= 1.3f
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            addView(quickMarginSlider, if (stacked) LinearLayout.LayoutParams(MATCH_PARENT, d(48)).apply { bottomMargin = d(8) }
                else LinearLayout.LayoutParams(0, d(48), 1f).apply { rightMargin = d(10) })
            addView(quickLineSlider, if (stacked) LinearLayout.LayoutParams(MATCH_PARENT, d(48))
                else LinearLayout.LayoutParams(0, d(48), 1f))
        }

        moreSettingsIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        moreSettingsTv = TextView(this).apply {
            text = AppStrings.t(this@ReaderActivity, "Більше налаштувань", "More Settings")
            textSize = 13.5f
            setPadding(d(6), 0, 0, 0)
        }
        moreSettingsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(d(8), d(12), d(4), d(2))
            addView(moreSettingsIcon, LinearLayout.LayoutParams(d(16), d(16)))
            addView(moreSettingsTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            setOnClickListener {
                closeAllBottomPanels()
                openSettingsSheet(0)
            }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            elevation = d(8).toFloat()
            setPadding(d(16), d(16), d(16), d(8))
            addView(quickFontSlider, LinearLayout.LayoutParams(MATCH_PARENT, d(48)).apply { bottomMargin = d(14) })
            addView(dualRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(moreSettingsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun refreshQuickPanelsUi() {
        val p = UiTheme.readerPalette(prefs)
        if (::bottomSunBtn.isInitialized && ::lightThemeBar.isInitialized) {
            bottomSunBtn.setColorFilter(if (lightThemeBar.visibility == View.VISIBLE) p.accentBlue else p.primaryText)
        }
        if (::bottomFontBtn.isInitialized && ::quickFontBar.isInitialized) {
            bottomFontBtn.setTextColor(if (quickFontBar.visibility == View.VISIBLE) p.accentBlue else p.primaryText)
        }
        if (::lightThemeBar.isInitialized) {
            lightThemeBar.background = UiTheme.topRounded(p.sheetBg, d(20).toFloat())
            lightColorLabelTv.setTextColor(p.primaryText)
            lightColorLabelTv.text = AppStrings.t(this, "Колір", "Color")
            brightnessSlider.applyPalette(p)
            if (prefs.readerBrightness >= 0f) {
                brightnessSlider.setCurrentValue((prefs.readerBrightness * 100f).coerceIn(1f, 100f))
            }
            for (i in 0 until themeCardsRow.childCount) {
                val tv = themeCardsRow.getChildAt(i) as? TextView ?: continue
                val t = tv.tag as? ReaderTheme ?: continue
                val tp = UiTheme.palette(t)
                val isSelected = !prefs.effectiveReaderCustomPaletteActive && t == prefs.effectiveReaderTheme
                tv.text = AppStrings.themeLabel(this, t)
                tv.background = UiTheme.rounded(
                    tp.canvasBg,
                    d(12).toFloat(),
                    strokeColor = if (isSelected) p.accentBlue else p.divider,
                    strokeWidthPx = if (isSelected) d(2) else 1,
                )
            }
        }
        if (::quickFontBar.isInitialized) {
            quickFontBar.background = UiTheme.topRounded(p.sheetBg, d(20).toFloat())
            quickFontSlider.applyPalette(p)
            quickFontSlider.setCurrentValue(prefs.fontSizeSp)
            quickMarginSlider.applyPalette(p)
            quickMarginSlider.setCurrentValue(prefs.sideMarginDp.toFloat())
            quickLineSlider.applyPalette(p)
            quickLineSlider.setCurrentValue(prefs.lineSpacingMult)
            moreSettingsIcon.setColorFilter(p.secondaryText)
            moreSettingsTv.setTextColor(p.secondaryText)
            moreSettingsTv.text = AppStrings.t(this, "Більше налаштувань", "More Settings")
        }
        refreshBookScrubberUi()
    }

    private fun openBookCoverFullscreen() {
        val b = book ?: return
        val cachedCover = epubMeta?.coverEntryPath
        if (!cachedCover.isNullOrBlank()) {
            showImageZoomDialog(entryPath = cachedCover, altText = b.title, returnAnchorView = miniCoverImg)
            return
        }
        val session = epubSession ?: return
        bgExecutor.execute {
            val coverEntry = runCatching {
                session.borrowZip { z ->
                    val pkg = epubMeta ?: EpubStreamingParser.parsePackage(z, b.title).also { epubMeta = it }
                    pkg.coverEntryPath?.takeIf { EpubStreamingParser.extractEntryBytes(z, it) != null }
                }
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || book?.id != b.id) return@runOnUiThread
                if (!coverEntry.isNullOrBlank()) {
                    showImageZoomDialog(entryPath = coverEntry, altText = b.title, returnAnchorView = miniCoverImg)
                } else {
                    openAudioSheet()
                }
            }
        }
    }

    private fun showBookInfoDialog() {
        val b = book ?: return
        val sizeBytes = db.getBookFile(b).length()
        val cached = epubMeta
        if (cached != null) {
            BookInfoDialog.show(
                activity = this,
                theme = prefs.effectiveReaderTheme,
                book = b,
                fileSizeBytes = sizeBytes,
                accessibilityMetadata = cached.accessibility,
                onDismiss = { restoreReaderFocusAfterModal(topMenuBtn) },
            )
            return
        }
        bgExecutor.execute {
            val parsed = runCatching {
                epubSession?.borrowZip { z -> EpubStreamingParser.parsePackage(z, b.title) }
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || book?.id != b.id) return@runOnUiThread
                if (parsed != null) epubMeta = parsed
                BookInfoDialog.show(
                    activity = this,
                    theme = prefs.effectiveReaderTheme,
                    book = b,
                    fileSizeBytes = sizeBytes,
                    accessibilityMetadata = parsed?.accessibility,
                    onDismiss = { restoreReaderFocusAfterModal(topMenuBtn) },
                )
            }
        }
    }

    private fun showReaderMenu() {
        val readerPal = UiTheme.readerPalette(prefs)
        val darkOn = readerPal.isDark
        UiTheme.showIconMenuDialog(
            this,
            readerPal,
            tr("Меню читання", "Reading Menu"),
            listOf(
                IconMenuItem(R.drawable.ic_settings, tr("Налаштування читання", "Reading Settings"), tr("Шрифт, макет, тема, поведінка, TTS", "Font, layout, theme, behavior, TTS")) {
                    openSettingsSheet(0)
                },
                IconMenuItem(R.drawable.ic_info, tr("Інформація про книгу", "Book Info"), tr("Метадані та доступність видання", "Metadata and publisher accessibility")) {
                    showBookInfoDialog()
                },
                IconMenuItem(R.drawable.ic_headphones, tr("Слідувати за озвученням", "Follow audio"), tr("Автопрокрутка тексту за озвученням", "Auto-scroll text with narration"), checked = followAudio) {
                    setFollowAudioEnabled(!followAudio, announce = true)
                },
                IconMenuItem(R.drawable.ic_headphones, tr("Адаптивна озвучка", "Adaptive Narration"), tr("Оповідач · [СИСТЕМА] · Діалоги (—)", "Narrator · [SYSTEM] · Dialogue (—)"), checked = prefs.adaptiveVoicesEnabled) {
                    miniPlayerPill.visibility = View.VISIBLE
                    val overlayActive = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying
                    audioSheet.showVoiceSettings(
                        bookTitle = book?.title.orEmpty(),
                        chapterTitle = chapterTitle,
                        coverBmp = coverBitmap,
                        activeIdx = activeBlockIndex.coerceAtLeast(0),
                        isPlaying = overlayActive || controller.isPlaying,
                        isPaused = if (overlayActive) mediaOverlayController.isPaused else controller.isPaused,
                    )
                    updateReaderCanvasAccessibilityForOverlays()
                },
                IconMenuItem(R.drawable.ic_font, tr("Біонічне читання", "Bionic Reading"), tr("Жирний початок кожного слова", "Bold start of each word"), checked = prefs.bionicReading) {
                    prefs.bionicReading = !prefs.bionicReading
                    applyTheme()
                },
                IconMenuItem(R.drawable.ic_touch, tr("Лінійка читання", "Reading Ruler"), tr("Рухома смуга фокусування на рядках", "Movable line-focus band for manual reading"), checked = prefs.readingRulerEnabled) {
                    prefs.readingRulerEnabled = !prefs.readingRulerEnabled
                    applyTheme()
                },
                IconMenuItem(
                    R.drawable.ic_touch,
                    tr("Автопрокрутка", "Auto-Scroll"),
                    if (isScrollingSurfaceVisible()) tr("Плавний скрол тексту", "Smooth continuous scrolling")
                    else tr("Доступно лише в режимі прокрутки", "Available only in scrolling mode"),
                    checked = isScrollingSurfaceVisible() && autoScrolling,
                    enabled = isScrollingSurfaceVisible(),
                    disabledExplanation = tr("Автопрокрутка доступна лише в режимі прокрутки", "Auto-scroll is only available in scrolling mode"),
                    onDisabledClick = {
                        stopAutoScrollSilently()
                        Toast.makeText(this, tr("Автопрокрутка доступна лише в режимі прокрутки", "Auto-scroll is only available in scrolling mode"), Toast.LENGTH_SHORT).show()
                    },
                ) {
                    toggleAutoScroll()
                },
                IconMenuItem(R.drawable.ic_palette, tr("Темна тема", "Dark Theme"), tr("Активна: ${prefs.effectiveReaderTheme.label}", "Active: ${prefs.effectiveReaderTheme.labelEn}"), checked = darkOn) {
                    setActiveReaderTheme(if (darkOn) ReaderTheme.LIGHT else ReaderTheme.DARK)
                    applyTheme()
                },
                IconMenuItem(R.drawable.ic_label, tr("Словник наголосів", "Stress Dictionary"), tr("Редагувати stress_user.txt", "Edit stress_user.txt")) {
                    startActivity(Intent(this, StressEditorActivity::class.java))
                },
                IconMenuItem(R.drawable.ic_stats, tr("Статистика читання", "Reading Statistics"), tr("Графіки часу, активність та серії", "Time charts, activity, and streaks")) {
                    saveProgress(event = com.holos.reader.tts.ProgressEvent.CHECKPOINT)
                    startActivity(Intent(this, StatisticsActivity::class.java))
                },
                IconMenuItem(R.drawable.ic_info, tr("Про програму", "About"), tr("GitHub, HolosTTS, словники та джерела", "GitHub, HolosTTS, dictionaries, and sources")) {
                    UiTheme.showAboutDialog(this, prefs.effectiveReaderTheme)
                },
            ),
        )
    }

    private fun toggleAutoScroll() {
        if (!isScrollingSurfaceVisible()) {
            stopAutoScrollSilently()
            Toast.makeText(this, tr("Автопрокрутка доступна лише в режимі прокрутки", "Auto-scroll is only available in scrolling mode"), Toast.LENGTH_SHORT).show()
            return
        }
        autoScrolling = !autoScrolling
        autoScrollHandler.removeCallbacksAndMessages(null)
        if (autoScrolling) {
            Toast.makeText(this, tr("Автопрокрутка увімкнена", "Auto-scroll enabled"), Toast.LENGTH_SHORT).show()
            val runner = object : Runnable {
                override fun run() {
                    if (!autoScrolling || !isScrollingSurfaceVisible()) {
                        stopAutoScrollSilently()
                        return
                    }
                    if (scrubberPreview.active == null) blocksListView.smoothScrollBy(d(prefs.autoScrollSpeed), 30)
                    autoScrollHandler.postDelayed(this, 32)
                }
            }
            autoScrollHandler.post(runner)
        } else {
            Toast.makeText(this, tr("Автопрокрутка вимкнена", "Auto-scroll disabled"), Toast.LENGTH_SHORT).show()
        }
    }

    private var pendingNarrationExport: com.holos.reader.tts.NarrationExporter.ExportRequest? = null
    private var pendingNarrationExportKey: String? = null
    private var pendingLocalVoiceImportTarget: String? = null
    private var activeNarrationExportCancel: java.util.concurrent.atomic.AtomicBoolean? = null

    private fun pendingNarrationExportStore(): com.holos.reader.tts.NarrationExportCoordinator.PendingExportStore =
        com.holos.reader.tts.NarrationExportCoordinator.PendingExportStore(
            java.io.File(filesDir, "pending_narration_exports"),
        )

    private fun exportNarrationBlocked(settings: ReaderServerSettings, endpoint: ReaderServerSettings.Endpoint?): Boolean {
        val hasPrivateCache = settings.needsExplicitSingleVoice(endpoint) && settings.privateCacheSelection(endpoint) != null
        if (endpoint != null && !hasPrivateCache) {
            val profileBlockedMsg = when {
                settings.needsFlashSrChoice(endpoint) -> tr(
                    "Серверний FlashSR недоступний або змінився. Перевірте налаштування сервера перед експортом.",
                    "Server FlashSR is unavailable or changed. Review Server settings before exporting.",
                )
                settings.needsEmotionChoice(endpoint) -> tr(
                    "Серверна модуляція темпу недоступна або змінилася. Перевірте налаштування сервера перед експортом.",
                    "Server Emotion Pacing is unavailable or changed. Review Server settings before exporting.",
                )
                settings.needsContextualStressChoice(endpoint) -> tr(
                    "Серверні контекстні наголоси недоступні. Перевірте налаштування сервера перед експортом.",
                    "Server Contextual Stress is unavailable. Review Server settings before exporting.",
                )
                settings.needsExplicitSingleVoice(endpoint) -> tr(
                    "Адаптивні голоси сервера недоступні. Оберіть голос у налаштуваннях сервера перед експортом.",
                    "Adaptive server voices are unavailable. Choose a voice in Server settings before exporting.",
                )
                else -> null
            }
            if (profileBlockedMsg != null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, profileBlockedMsg, Toast.LENGTH_LONG).show()
                    }
                }
                return true
            }
        }
        if (!settings.needsNarrationControlsChoice(endpoint)) return false
        if (!settings.hasPreparedBlockNarrationConflict(endpoint) && hasPrivateCache) {
            return false
        }
        val message = if (settings.hasPreparedBlockNarrationConflict(endpoint)) tr(
            "Параметри дикції несумісні з поблочними «Динамічними емоціями». Вимкніть один із цих режимів перед експортом.",
            "Narration controls cannot be used with prepared-block Dynamic Emotions. Turn off either option before exporting.",
        ) else tr(
            "Вибраний профіль не підтримує збережені параметри дикції. Перевірте налаштування перед експортом.",
            "The selected profile does not support the saved narration controls. Review Audio Settings before exporting.",
        )
        runOnUiThread {
            if (!isFinishing && !isDestroyed) showNarrationSettingsRecovery(this, prefs.effectiveReaderTheme, message)
        }
        return true
    }

    private fun openNarrationExportDialog() {
        val b = book ?: return
        val currentChIdx = chapterIndex
        val currentChBlocks = currentBlocks.toList()
        bgExecutor.execute {
            val remoteSettings = ReaderServerSettings(this)
            val remoteEndpoint = remoteSettings.forNarration()
            if (exportNarrationBlocked(remoteSettings, remoteEndpoint)) return@execute
            val tocBySpine = db.queryToc(b.id)
                .groupBy { it.spineIndex }
                .mapValues { (_, entries) -> entries.first().title }
            val totalChapters = b.chapterCount.coerceAtLeast(1)
            val snapshot = TtsPlaybackController.resolveOfflineSnapshot(this, prefs)
            val baseProfile = com.holos.reader.tts.NarrationExporter.resolveOnDeviceProfile(this, prefs)
            val sourceDisplayLabel = if (remoteEndpoint != null) {
                tr("Сервер (${remoteEndpoint.origin.address})", "Server (${remoteEndpoint.origin.address})")
            } else {
                tr("На пристрої (${baseProfile.engineMode})", "On-device (${baseProfile.engineMode})")
            }
            val remotePronRev = if (remoteEndpoint != null) {
                runCatching { com.holos.reader.tts.HolosEngineHolder.getRemotePronunciations(this).revision }.getOrNull()
            } else null
            val requestedControl = remoteEndpoint?.let(remoteSettings::requestedNarrationControl)
            val remotePrivateCache = if (remoteEndpoint != null && !remoteSettings.hasPreparedBlockNarrationConflict(remoteEndpoint)) {
                remoteSettings.privateCacheSelection(remoteEndpoint)
            } else null
            val remoteAdaptivePlan = remotePrivateCache?.plan ?: remoteEndpoint?.let(remoteSettings::remoteVoicePlan)
            val remoteFlashSr = remotePrivateCache?.flash ?: remoteEndpoint?.let(remoteSettings::flashSrFor)
            val remoteEmotion = remotePrivateCache?.emotion ?: remoteEndpoint?.let(remoteSettings::emotionFor)
            val remoteStress = remotePrivateCache?.stress ?: remoteEndpoint?.let(remoteSettings::contextualStressFor)
            val remoteOverviewVoiceName = remoteSettings.overview()?.voice?.name
            val remotePrimaryVoice = if (remoteEmotion != null) remoteOverviewVoiceName else null
            val remoteSingleVoice = if (remoteEndpoint != null && remotePrivateCache == null &&
                remoteAdaptivePlan == null && remoteFlashSr == null
            ) {
                remoteSettings.verifiedSingleVoiceProfile(remoteEndpoint)
            } else null
            val remoteLegacyFp = if (remoteEndpoint != null && remotePrivateCache == null) {
                remoteSettings.legacyAdaptiveFingerprint(remoteEndpoint)
            } else null
            val remoteLegacyFlashSrKey = if (remoteEndpoint != null && remotePrivateCache == null) {
                remoteSettings.legacyFlashSrCacheKey(remoteEndpoint)
            } else null
            val profile = if (remoteEndpoint != null) {
                com.holos.reader.tts.NarrationExportCoordinator.resolveRemoteProfile(
                    speechSpeed = prefs.speechSpeed,
                    adaptivePlan = remoteAdaptivePlan,
                    singleVoice = remoteSingleVoice,
                    overviewVoiceName = remoteOverviewVoiceName,
                    flashSr = remoteFlashSr,
                    emotion = remoteEmotion,
                    contextualStress = remoteStress,
                )
            } else {
                baseProfile
            }
            val offlineDir = TtsPlaybackController.offlineDir(this)

            fun chapterTitle(idx: Int): String =
                tocBySpine[idx]?.takeIf { it.isNotBlank() } ?: tr("Розділ ${idx + 1}", "Chapter ${idx + 1}")

            fun resolveChapterWav(idx: Int, chBlocks: List<ReaderBlock>): java.io.File {
                return if (remoteEndpoint != null) {
                    com.holos.reader.tts.resolveRemoteOfflineChapterFile(
                        offlineDir = offlineDir,
                        bookId = b.id,
                        chapterIndex = idx,
                        origin = remoteEndpoint.origin,
                        speed = prefs.speechSpeed,
                        blocks = chBlocks,
                        adaptivePlan = remoteAdaptivePlan,
                        flashSr = remoteFlashSr,
                        emotion = remoteEmotion,
                        contextualStress = remoteStress,
                        primaryVoice = remotePrimaryVoice,
                        pronunciationRevision = remotePronRev,
                        legacyAdaptiveFingerprint = remoteLegacyFp,
                        narrationControl = if (remotePrivateCache != null) remotePrivateCache.narrationControl else requestedControl,
                        singleVoiceProfile = remoteSingleVoice,
                        legacyFlashSrCacheKey = remoteLegacyFlashSrKey,
                    ) ?: java.io.File(offlineDir, "${b.id}_ch${idx}_remote_missing.wav")
                } else {
                    val chDigest = com.holos.reader.tts.AudioCacheRecipe.chapterContentDigest(chBlocks)
                    val chRecipe = if (chDigest.isNotEmpty()) {
                        snapshot.recipe.copy(chapterContentDigest = chDigest)
                    } else {
                        snapshot.recipe
                    }
                    TtsPlaybackController.offlineChapterFile(this, b.id, idx, chRecipe)
                }
            }

            // Phase 1 (R563): Assess only the current chapter immediately so the dialog opens without scanning the full spine.
            val currentAssessment = com.holos.reader.tts.NarrationExportCoordinator.assessChapter(
                chapterIndex = currentChIdx,
                title = chapterTitle(currentChIdx),
                parsed = ParsedChapter(currentChBlocks, emptyMap(), missingResource = false),
                parseFailed = false,
                isRemote = remoteEndpoint != null,
                resolveWav = { blocks -> resolveChapterWav(currentChIdx, blocks) },
            )
            val currentReady = currentAssessment.readiness ==
                com.holos.reader.tts.NarrationExportCoordinator.ChapterExportReadiness.READY
            val currentStatusLine = when (currentAssessment.readiness) {
                com.holos.reader.tts.NarrationExportCoordinator.ChapterExportReadiness.READY -> tr("готовий", "ready")
                com.holos.reader.tts.NarrationExportCoordinator.ChapterExportReadiness.SILENT -> tr("тихий (без озвучуваного тексту)", "silent (no spoken text)")
                else -> tr("ще не збережений", "not saved yet")
            }

            fun formatExportMessage(bookStatusSection: String): String = buildString {
                append(tr("Формат: M4B (AAC-LC) із мітками розділів, профілем і голосами (згенероване TTS).", "Format: M4B (AAC-LC) with chapter markers, profile, and effective voices (generated TTS)."))
                append("\n")
                append(tr("Джерело: ", "Source: "))
                append(sourceDisplayLabel)
                append("\n\n")
                append(tr("Поточний розділ (${currentChIdx + 1}): ", "Current chapter (${currentChIdx + 1}): "))
                append(currentStatusLine)
                append("\n")
                append(bookStatusSection)
            }

            var fullBookPlan: com.holos.reader.tts.NarrationExportCoordinator.FullBookExportPlan? = null
            var activeDialog: android.app.AlertDialog? = null

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val builder = UiTheme.dialogBuilder(this, prefs.effectiveReaderTheme)
                    .setTitle(tr("Експорт озвучення (M4B)", "Export Narration (M4B)"))
                    .setMessage(formatExportMessage(getString(R.string.narration_export_checking_book)))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)

                builder.setPositiveButton(tr("Експорт розділу", "Export Chapter")) { _, _ ->
                    when (currentAssessment.readiness) {
                        com.holos.reader.tts.NarrationExportCoordinator.ChapterExportReadiness.READY -> {
                            val spec = currentAssessment.spec ?: return@setPositiveButton
                            val req = com.holos.reader.tts.NarrationExporter.ExportRequest(
                                bookId = b.id,
                                bookTitle = b.title,
                                bookAuthor = b.author,
                                scope = com.holos.reader.tts.NarrationExporter.ExportScope.CHAPTER,
                                chapters = listOf(spec),
                                profile = profile,
                            )
                            launchNarrationExportPicker(req)
                        }
                        com.holos.reader.tts.NarrationExportCoordinator.ChapterExportReadiness.SILENT -> {
                            Toast.makeText(this, getString(R.string.narration_export_chapter_silent), Toast.LENGTH_LONG).show()
                        }
                        else -> {
                            Toast.makeText(this, tr("Спочатку збережіть офлайн-аудіо цього розділу", "Save offline audio for this chapter first"), Toast.LENGTH_LONG).show()
                        }
                    }
                }

                builder.setNeutralButton(tr("Експорт книги", "Export Full Book"), null)
                val dialog = builder.showThemed()
                activeDialog = dialog
                dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                    val plan = fullBookPlan
                    if (plan == null) {
                        Toast.makeText(this, getString(R.string.narration_export_checking_book), Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (plan.unreadableIndices.isNotEmpty()) {
                        val list = plan.unreadableIndices.take(5).joinToString(", ") { "#${it + 1}" }
                        Toast.makeText(this, getString(R.string.narration_export_unreadable_chapters, list), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    if (plan.isAllSilent) {
                        Toast.makeText(this, getString(R.string.narration_export_all_silent), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    if (plan.exceedsChapterLimit) {
                        Toast.makeText(
                            this,
                            getString(R.string.narration_export_too_many_chapters, com.holos.reader.tts.Mp4M4bMetadata.MAX_CHPL_CHAPTERS, plan.readySpecs.size),
                            Toast.LENGTH_LONG,
                        ).show()
                        return@setOnClickListener
                    }
                    if (plan.missingAudioIndices.isNotEmpty()) {
                        Toast.makeText(
                            this,
                            tr("Не всі розділи готові (${plan.readySpecs.size}/${plan.speakableCount}). Спочатку збережіть відсутні розділи.", "Not all chapters are ready (${plan.readySpecs.size}/${plan.speakableCount}). Save missing chapters first."),
                            Toast.LENGTH_LONG,
                        ).show()
                        return@setOnClickListener
                    }
                    dialog.dismiss()
                    val req = com.holos.reader.tts.NarrationExporter.ExportRequest(
                        bookId = b.id,
                        bookTitle = b.title,
                        bookAuthor = b.author,
                        scope = com.holos.reader.tts.NarrationExporter.ExportScope.BOOK,
                        chapters = plan.readySpecs,
                        profile = profile,
                    )
                    launchNarrationExportPicker(req)
                }

                // Phase 2 (R558 + R563): Single-pass spine query and single ZIP handle for full-book readiness.
                bgExecutor.execute {
                    val session = epubSession
                    val computedPlan = if (session != null) {
                        session.borrowZip { z ->
                            com.holos.reader.tts.NarrationExportCoordinator.planFullBook(
                                totalChapters = totalChapters,
                                currentChapterIndex = currentChIdx,
                                currentChapterBlocks = currentChBlocks,
                                spineHrefsProvider = { db.getAllSpineHrefs(b.id) },
                                chapterParser = { idx, href ->
                                    val spineByIdx = db.getAllSpineItems(b.id).associateBy { it.index }
                                    val item = spineByIdx[idx] ?: SpineItem(idx, "s$idx", href, "application/xhtml+xml")
                                    EpubStreamingParser.parseChapterWithAnchors(z, item)
                                },
                                titleForChapter = ::chapterTitle,
                                isRemote = remoteEndpoint != null,
                                resolveWav = ::resolveChapterWav,
                            )
                        }
                    } else {
                        val file = db.getBookFile(b)
                        if (file.exists()) {
                            java.util.zip.ZipFile(file).use { z ->
                                val spineByIdx = db.getAllSpineItems(b.id).associateBy { it.index }
                                com.holos.reader.tts.NarrationExportCoordinator.planFullBook(
                                    totalChapters = totalChapters,
                                    currentChapterIndex = currentChIdx,
                                    currentChapterBlocks = currentChBlocks,
                                    spineHrefsProvider = { db.getAllSpineHrefs(b.id) },
                                    chapterParser = { idx, href ->
                                        val item = spineByIdx[idx] ?: SpineItem(idx, "s$idx", href, "application/xhtml+xml")
                                        EpubStreamingParser.parseChapterWithAnchors(z, item)
                                    },
                                    titleForChapter = ::chapterTitle,
                                    isRemote = remoteEndpoint != null,
                                    resolveWav = ::resolveChapterWav,
                                )
                            }
                        } else {
                            com.holos.reader.tts.NarrationExportCoordinator.planFullBook(
                                totalChapters = totalChapters,
                                currentChapterIndex = currentChIdx,
                                currentChapterBlocks = currentChBlocks,
                                spineHrefsProvider = { db.getAllSpineHrefs(b.id) },
                                chapterParser = { _, _ -> null },
                                titleForChapter = ::chapterTitle,
                                isRemote = remoteEndpoint != null,
                                resolveWav = ::resolveChapterWav,
                            )
                        }
                    }

                    val plan = computedPlan ?: return@execute
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        fullBookPlan = plan
                        val summary = buildString {
                            if (plan.isAllSilent) {
                                append(getString(R.string.narration_export_all_silent))
                            } else {
                                append(tr("Готові розділи книги: ${plan.readySpecs.size} з ${plan.speakableCount}", "Ready book chapters: ${plan.readySpecs.size} of ${plan.speakableCount}"))
                                if (plan.silentIndices.isNotEmpty()) {
                                    append("\n")
                                    append(getString(R.string.narration_export_silent_omitted, plan.silentIndices.size))
                                }
                                if (plan.unreadableIndices.isNotEmpty()) {
                                    append("\n")
                                    append(getString(R.string.narration_export_unreadable_chapters, plan.unreadableIndices.take(5).joinToString(", ") { "#${it + 1}" }))
                                } else if (plan.missingAudioIndices.isNotEmpty() && plan.missingAudioIndices.size <= 5) {
                                    append("\n")
                                    append(tr("Відсутні: ", "Missing: "))
                                    append(plan.missingAudioIndices.joinToString(", ") { "#${it + 1}" })
                                }
                                if (plan.exceedsChapterLimit) {
                                    append("\n")
                                    append(getString(R.string.narration_export_too_many_chapters, com.holos.reader.tts.Mp4M4bMetadata.MAX_CHPL_CHAPTERS, plan.readySpecs.size))
                                }
                            }
                        }
                        if (activeDialog?.isShowing == true) {
                            activeDialog?.setMessage(formatExportMessage(summary))
                        }
                    }
                }
            }
        }
    }

    private fun launchNarrationExportPicker(request: com.holos.reader.tts.NarrationExporter.ExportRequest) {
        pendingNarrationExport = request
        pendingNarrationExportKey = runCatching { pendingNarrationExportStore().save(request) }.getOrNull()
        val first = request.chapters.firstOrNull()
        val fileName = com.holos.reader.tts.NarrationExporter.suggestedFileName(
            bookTitle = request.bookTitle,
            scope = request.scope,
            chapterIndex = first?.chapterIndex ?: 0,
            chapterTitle = first?.title.orEmpty(),
        )
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = com.holos.reader.tts.NarrationExporter.MIME_TYPE_M4B
            putExtra(Intent.EXTRA_TITLE, fileName)
        }, REQ_EXPORT_NARRATION_M4B)
    }

    private fun executeNarrationExport(
        request: com.holos.reader.tts.NarrationExporter.ExportRequest,
        targetUri: android.net.Uri,
    ) {
        val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        activeNarrationExportCancel = cancelFlag
        val progressTv = TextView(this).apply {
            text = tr("Підготовка експорту…", "Preparing export…")
            textSize = 14f
            setPadding(d(20), d(16), d(20), d(8))
        }
        val dialog = UiTheme.dialogBuilder(this, prefs.effectiveReaderTheme)
            .setTitle(tr("Експорт M4B", "Exporting M4B"))
            .setView(progressTv)
            .setCancelable(false)
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ ->
                cancelFlag.set(true)
            }
            .showThemed()

        java.util.concurrent.Executors.newSingleThreadExecutor().execute {
            val result = com.holos.reader.tts.NarrationExporter.export(
                request = request,
                destination = com.holos.reader.tts.NarrationExporter.SafExportDestination(this, targetUri),
                stagingDir = java.io.File(cacheDir, "narration_export").apply { mkdirs() },
                cancelled = cancelFlag,
                onProgress = { progress ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            progressTv.text = when (progress.phase) {
                                com.holos.reader.tts.NarrationExporter.Progress.Phase.ENCODING ->
                                    tr("Кодування розділу ${progress.completedChapters}/${progress.totalChapters}: ${progress.currentChapterTitle}", "Encoding chapter ${progress.completedChapters}/${progress.totalChapters}: ${progress.currentChapterTitle}")
                                com.holos.reader.tts.NarrationExporter.Progress.Phase.PACKAGING ->
                                    tr("Запис метаданих і розділів M4B…", "Writing M4B chapters & metadata…")
                                com.holos.reader.tts.NarrationExporter.Progress.Phase.WRITING ->
                                    tr("Збереження у вибраний файл…", "Saving to chosen destination…")
                            }
                        }
                    }
                },
            )
            runOnUiThread {
                activeNarrationExportCancel = null
                runCatching { dialog.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                val msg = when (result) {
                    is com.holos.reader.tts.NarrationExporter.ExportResult.Success -> {
                        val secs = result.totalDurationMs / 1000L
                        val kb = (result.outputBytes / 1024L).coerceAtLeast(1L)
                        tr(
                            "Експортовано ${result.chapters.size} розд. (${secs}с, ${kb} КБ)",
                            "Exported ${result.chapters.size} ch (${secs}s, ${kb} KB)",
                        )
                    }
                    is com.holos.reader.tts.NarrationExporter.ExportResult.Cancelled -> {
                        val baseMsg = tr("Експорт скасовано", "Export cancelled")
                        if (result.incompleteOutputCleanedUp) baseMsg else "$baseMsg. " + tr(
                            "Перевірте або видаліть неповний файл у вибраному місці.",
                            "Check or remove the partial file at the chosen destination.",
                        )
                    }
                    is com.holos.reader.tts.NarrationExporter.ExportResult.Failed -> {
                        val baseMsg = tr("Помилка експорту: ${result.message}", "Export failed: ${result.message}")
                        if (result.incompleteOutputCleanedUp) baseMsg else "$baseMsg. " + tr(
                            "Перевірте або видаліть неповний файл у вибраному місці.",
                            "Check or remove the partial file at the chosen destination.",
                        )
                    }
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Zero-AndroidX compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_EXPORT_NARRATION_M4B) {
            val inMemReq = pendingNarrationExport
            pendingNarrationExport = null
            val key = pendingNarrationExportKey
            pendingNarrationExportKey = null
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                val store = pendingNarrationExportStore()
                val req = inMemReq ?: store.consume(key)
                if (inMemReq != null) store.discard(key)
                if (req == null) {
                    bgExecutor.execute {
                        com.holos.reader.tts.NarrationExporter.SafExportDestination(this, uri).cleanupIncomplete()
                    }
                    Toast.makeText(this, getString(R.string.narration_export_request_expired), Toast.LENGTH_LONG).show()
                    return
                }
                val settings = ReaderServerSettings(this)
                if (exportNarrationBlocked(settings, settings.forNarration())) {
                    bgExecutor.execute {
                        com.holos.reader.tts.NarrationExporter.SafExportDestination(this, uri).cleanupIncomplete()
                    }
                } else {
                    executeNarrationExport(req, uri)
                }
            } else {
                pendingNarrationExportStore().discard(key)
                Toast.makeText(this, tr("Експорт скасовано", "Export cancelled"), Toast.LENGTH_SHORT).show()
            }
            return
        }
        if ((requestCode == REQ_EXPORT_ANNOTATIONS_MD || requestCode == REQ_EXPORT_ANNOTATIONS_JSON) && resultCode == RESULT_OK) {
            val uri = data?.data; val b = book
            if (uri != null && b != null) {
                val isMd = requestCode == REQ_EXPORT_ANNOTATIONS_MD
                java.util.concurrent.Executors.newSingleThreadExecutor().execute {
                    val ok = try {
                        val anns = db.listAnnotations(b.id)
                        val titles = db.queryToc(b.id).associate { it.spineIndex to it.title }
                        val outText = if (isMd) AnnotationExporter.toMarkdown(b.title, b.author, anns, titles)
                            else AnnotationExporter.toVersionedJson(b.title, b.author, b.contentSha256, anns)
                        val stream = contentResolver.openOutputStream(uri) ?: throw java.io.IOException("null_output_stream")
                        stream.use { it.write(outText.toByteArray(Charsets.UTF_8)) }
                        true
                    } catch (_: Exception) {
                        false
                    }
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (ok) AppStrings.t(this, "Нотатки експортовано", "Annotations exported")
                            else AppStrings.t(this, "Помилка експорту", "Export failed"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            return
        }
        if ((requestCode == REQ_EXPORT_VOCAB_MD || requestCode == REQ_EXPORT_VOCAB_CSV) && resultCode == RESULT_OK) {
            val uri = data?.data; val b = book
            if (uri != null && b != null) {
                val isMd = requestCode == REQ_EXPORT_VOCAB_MD
                java.util.concurrent.Executors.newSingleThreadExecutor().execute {
                    val ok = try {
                        val items = db.listVocabularyForBook(b.id)
                        val outText = if (isMd) com.holos.reader.dictionary.VocabularyExporter.toMarkdown(b.title, items)
                            else com.holos.reader.dictionary.VocabularyExporter.toCsv(items)
                        val stream = contentResolver.openOutputStream(uri) ?: throw java.io.IOException("null_output_stream")
                        stream.use { it.write(outText.toByteArray(Charsets.UTF_8)) }
                        true
                    } catch (_: Exception) {
                        false
                    }
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (ok) AppStrings.t(this, "Словник експортовано", "Vocabulary exported")
                            else AppStrings.t(this, "Помилка експорту", "Export failed"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            return
        }
        if (requestCode == REQ_PRIVATE_VOICE_SAMPLE) {
            audioSheet.onPrivateVoiceSample(data?.data.takeIf { resultCode == RESULT_OK })
            return
        }
        if (requestCode == REQ_IMPORT_VOICE) {
            val encodedTarget = pendingLocalVoiceImportTarget
            pendingLocalVoiceImportTarget = null
            if (resultCode != RESULT_OK || data?.data == null) return
            val uri = data.data!!
            bgExecutor.execute {
                try {
                    val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                    val name = displayName?.substringBeforeLast('.')?.ifBlank { null } ?: "ClonedVoice"
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException(tr("Не вдалося прочитати файл голосу", "Could not read voice file"))
                    val savedFile = CustomVoiceLoader.importCustomVoice(
                        HolosEngineHolder.getCustomVoicesDir(this),
                        name,
                        bytes,
                        sourceName = displayName ?: uri.lastPathSegment,
                    )
                    val voiceId = CustomVoiceLoader.canonicalVoiceId(savedFile)
                    val parts = encodedTarget?.split("|")
                    if (parts != null && parts.size == 3) {
                        val targetModel = com.holos.reader.tts.TtsModelId.fromId(parts[0])
                        val wasAdaptive = parts[1].toBooleanStrictOrNull() == true
                        val targetRole = runCatching { com.holos.reader.tts.VoiceRole.valueOf(parts[2]) }.getOrNull()
                        if (wasAdaptive && targetRole != null) {
                            prefs.assignRoleVoice(targetRole, targetModel, voiceId)
                        } else if (!wasAdaptive) {
                            prefs.assignNarratorVoice(targetModel, voiceId)
                        }
                    }
                    runOnUiThread {
                        Toast.makeText(this, tr("Голос «$name» імпортовано!", "Voice \"$name\" imported!"), Toast.LENGTH_LONG).show()
                        audioSheet.applyPalette()
                    }
                } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this, tr("Помилка голосу: ${e.message}", "Voice import error: ${e.message}"), Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun resolveDialogueTextColor(savedColor: Int, p: UiPalette): Int =
        ReaderCustomPalettePolicy.resolveReadableDialogueTextColor(savedColor, p.canvasBg, p.isDark)

    private class DialogueWeightSpan(private val weight: Int) : android.text.style.MetricAffectingSpan() {
        override fun updateDrawState(tp: android.text.TextPaint) {
            applyWeight(tp)
        }

        override fun updateMeasureState(tp: android.text.TextPaint) {
            applyWeight(tp)
        }

        private fun applyWeight(tp: android.text.TextPaint) {
            val base = tp.typeface ?: Typeface.DEFAULT
            tp.typeface = Typeface.create(base, weight, base.isItalic)
        }
    }

    private fun collectVisibleWrappedLines(): List<WrappedLineBand> {
        if (!::blocksListView.isInitialized || !::chapterPullAreaView.isInitialized) return emptyList()
        val lines = ArrayList<WrappedLineBand>(32)
        val listTopInArea = blocksListView.top.toFloat()
        for (i in 0 until blocksListView.childCount) {
            val child = blocksListView.getChildAt(i) as? TextView ?: continue
            val lyt = child.layout ?: continue
            val baseTop = listTopInArea + child.top + child.totalPaddingTop
            for (line in 0 until lyt.lineCount) {
                val top = baseTop + lyt.getLineTop(line)
                val bottom = baseTop + lyt.getLineBottom(line)
                if (bottom > top) {
                    lines.add(WrappedLineBand(top, bottom))
                }
            }
        }
        return lines
    }

    private fun fallbackRulerLineHeightPx(): Float {
        val scaledSp = prefs.fontSizeSp * resources.configuration.fontScale.coerceAtLeast(0.5f)
        val px = scaledSp * resources.displayMetrics.density
        return (px * prefs.lineSpacingMult * 1.18f).coerceAtLeast(18f)
    }

    private fun rulerSafeInsetsPx(): Pair<Float, Float> {
        val topInset = d(4).toFloat()
        val bottomInset = if (::bottomDock.isInitialized && bottomDock.visibility == View.VISIBLE) {
            val progressH = if (::chapterProgressBar.isInitialized && chapterProgressBar.visibility == View.VISIBLE) chapterProgressBar.height else 0
            val footerH = if (::footerRow.isInitialized && footerRow.parent === readerCanvas && footerRow.visibility == View.VISIBLE) footerRow.height else 0
            (bottomDock.height - footerH - progressH).coerceAtLeast(0).toFloat()
        } else {
            d(4).toFloat()
        }
        return topInset to bottomInset
    }

    private fun syncReadingRulerState(p: UiPalette) {
        if (!::readingRulerOverlay.isInitialized || !::readingRulerHandle.isInitialized) return
        val enabled = prefs.readingRulerEnabled && scrubberPreview.active == null
        readingRulerOverlay.visibility = if (enabled) View.VISIBLE else View.GONE
        readingRulerHandle.visibility = if (enabled) View.VISIBLE else View.GONE
        readingRulerOverlay.bandColorRgb = prefs.readingRulerColor
        readingRulerOverlay.opacityPct = prefs.readingRulerOpacityPct
        readingRulerHandle.accentColor = prefs.readingRulerColor
        readingRulerHandle.surfaceColor = (0xE8 shl 24) or (p.cardBg and 0x00FFFFFF)
        readingRulerHandle.gripColor = p.primaryText
        readingRulerHandle.hapticsEnabled = prefs.hapticFeedback
        if (enabled) {
            updateReadingRulerLayout()
            blocksListView.post {
                if (!isFinishing && !isDestroyed && prefs.readingRulerEnabled) {
                    updateReadingRulerLayout()
                }
            }
        }
    }

    private fun updateReadingRulerLayout() {
        if (!::readingRulerOverlay.isInitialized || !::readingRulerHandle.isInitialized || !::chapterPullAreaView.isInitialized) return
        if (!prefs.readingRulerEnabled || scrubberPreview.active != null) {
            readingRulerOverlay.visibility = View.GONE
            readingRulerHandle.visibility = View.GONE
            return
        }
        val viewportH = chapterPullAreaView.height.toFloat()
        if (viewportH <= 0f) return
        val (topInset, bottomInset) = rulerSafeInsetsPx()
        val placement = ReadingRulerGeometry.computePlacement(
            viewportHeightPx = viewportH,
            anchorFraction = prefs.readingRulerPositionFraction,
            lineCount = prefs.readingRulerLineCount,
            visibleLines = collectVisibleWrappedLines(),
            fallbackLineHeightPx = fallbackRulerLineHeightPx(),
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
        )
        readingRulerOverlay.updatePlacement(placement)
        val handleH = readingRulerHandle.height.takeIf { it > 0 } ?: d(48)
        val maxY = (viewportH - bottomInset - handleH).coerceAtLeast(topInset)
        readingRulerHandle.translationY = (placement.handleCenterYPx - handleH * 0.5f).coerceIn(topInset, maxY)
        val pct = (prefs.readingRulerPositionFraction * 100f).toInt().coerceIn(0, 100)
        val lines = prefs.readingRulerLineCount
        readingRulerHandle.updateA11yLabels(
            description = tr("Ручка лінійки читання", "Reading ruler handle"),
            stateText = tr("$lines ряд., $pct%", "$lines lines, $pct%"),
            moveUpLabel = tr("Перемістити лінійку вгору", "Move reading ruler up"),
            moveDownLabel = tr("Перемістити лінійку вниз", "Move reading ruler down"),
        )
    }

    private fun moveReadingRulerToParentY(parentY: Float, announce: Boolean) {
        if (!::chapterPullAreaView.isInitialized) return
        val viewportH = chapterPullAreaView.height.toFloat()
        if (viewportH <= 0f) return
        val (topInset, bottomInset) = rulerSafeInsetsPx()
        val usableH = (viewportH - topInset - bottomInset).coerceAtLeast(1f)
        val newFrac = ((parentY - topInset) / usableH).coerceIn(0f, 1f)
        prefs.readingRulerPositionFraction = newFrac
        updateReadingRulerLayout()
        if (announce) {
            val pct = (newFrac * 100f).toInt().coerceIn(0, 100)
            readingRulerHandle.announceForAccessibility(
                tr("Лінійка читання: $pct%", "Reading ruler: $pct%"),
            )
        }
    }

    private fun stepReadingRulerByLines(deltaLines: Int) {
        if (!::chapterPullAreaView.isInitialized) return
        val viewportH = chapterPullAreaView.height.toFloat()
        if (viewportH <= 0f) return
        val (topInset, bottomInset) = rulerSafeInsetsPx()
        val newFrac = ReadingRulerGeometry.stepFractionByLines(
            currentFraction = prefs.readingRulerPositionFraction,
            deltaLines = deltaLines,
            viewportHeightPx = viewportH,
            visibleLines = collectVisibleWrappedLines(),
            fallbackLineHeightPx = fallbackRulerLineHeightPx(),
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
        )
        prefs.readingRulerPositionFraction = newFrac
        updateReadingRulerLayout()
        val pct = (newFrac * 100f).toInt().coerceIn(0, 100)
        readingRulerHandle.announceForAccessibility(
            tr("Лінійка читання: $pct%", "Reading ruler: $pct%"),
        )
    }

    private fun applyBlockHighlightToView(tv: HighlightTextView, position: Int, p: UiPalette) {
        val b = book; val blk = currentBlocks.getOrNull(position)
        val dialogueSpans = ArrayList<HighlightTextView.AnnotationSpanHighlight>()
        if (prefs.highlightDialogues && prefs.dialogueBackgroundEnabled && blk != null && blk.type == BlockType.PARAGRAPH) {
            val detected = UkrainianDialogueSpanDetector.detectSpokenSpans(blk.text)
            if (detected.isNotEmpty()) {
                val rawBg = if (prefs.dialogueBackgroundColor != 0) prefs.dialogueBackgroundColor else p.accentBlue
                val baseRgb = ReaderCustomPalettePolicy.resolveDialogueHighlightBaseRgb(rawBg, p.isDark)
                val alpha = if (p.isDark) 0x24 else 0x1D
                val fill = (alpha shl 24) or baseRgb
                for (sp in detected) {
                    dialogueSpans.add(HighlightTextView.AnnotationSpanHighlight(sp.start, sp.end, fill))
                }
            }
        }
        tv.setDialogueHighlights(dialogueSpans)
        val spans = ArrayList<HighlightTextView.AnnotationSpanHighlight>()
        if (b != null && blk != null) {
            for (resolved in chapterAnnotationsState.spansForBlock(b.id, chapterIndex, blk.index)) {
                spans.add(
                    HighlightTextView.AnnotationSpanHighlight(
                        resolved.startOffset,
                        resolved.endOffset,
                        resolved.annotation.color().fillArgb,
                        hasNote = resolved.annotation.noteText.isNotBlank(),
                        style = resolved.annotation.style(),
                    ),
                )
            }
            val sh = activeSearchHit
            if (sh != null && sh.first == chapterIndex && sh.second == blk.index) {
                spans.add(HighlightTextView.AnnotationSpanHighlight(sh.third.first, sh.third.last + 1, 0x77F59E0B))
            }
        }
        tv.setAnnotationHighlights(spans)
        val sel = inlineSelection
        if (blk != null && sel != null && sel.spineIndex == chapterIndex && sel.block.index == blk.index) {
            sel.viewRef = tv
            tv.setActiveSelection(sel.startOffset, sel.endOffset)
        } else {
            tv.clearActiveSelection()
        }
        val gran = prefs.ttsHighlightGranularity
        val isActive = gran != "OFF" && position == activeBlockIndex && activeBlockIndex >= 0
        if (!isActive) {
            tv.setParagraphHighlight(false)
            tv.clearWordHighlight()
            return
        }
        val softCard = when {
            prefs.eInkModeEnabled -> 0x16000000
            p.isDark -> 0x16FFFFFF
            else -> 0x0E161618
        }
        val softBar = if (prefs.eInkModeEnabled) {
            0xFF000000.toInt()
        } else {
            (0xCC shl 24) or (prefs.ttsHighlightColor and 0x00FFFFFF)
        }
        tv.setParagraphHighlight(true, softCard, softBar)
        val len = tv.text?.length ?: 0
        if (gran == "WORD" && prefs.ttsHighlightStyle != "TEXT_COLOR" &&
            activeWordStart in 0 until len && activeWordEnd in (activeWordStart + 1)..len
        ) {
            tv.setWordHighlight(activeWordStart, activeWordEnd, prefs.ttsHighlightStyle, prefs.ttsHighlightColor, activeWordAlpha)
        } else {
            tv.clearWordHighlight()
        }
    }

    private fun toggleChromeVisibility() {
        sessionTracker.recordUserActivity()
        chromeVisible = !chromeVisible
        val vis = if (chromeVisible) View.VISIBLE else View.GONE
        topOverlayBar.visibility = vis
        bottomIconBar.visibility = vis
        if (!chromeVisible) {
            miniPlayerPill.visibility = View.GONE
            closeAllBottomPanels()
        } else if (hasActiveNarrationSession()) {
            miniPlayerPill.visibility = View.VISIBLE
        }
        if (::fixedLayoutController.isInitialized) {
            fixedLayoutController.setChromeVisible(chromeVisible)
        }
        updateFullscreenStatusOverlay()
        refreshQuickPanelsUi()
    }

    private fun updateBatteryFromIntent(intent: Intent?) {
        if (intent == null) return
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        lastBatteryPercent = FullscreenStatusOverlayPolicy.computeBatteryPercent(level, scale)
        lastBatteryCharging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
    }

    private fun registerFullscreenStatusReceiver() {
        if (statusReceiverRegistered) return
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        val sticky = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(fullscreenStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(fullscreenStatusReceiver, filter)
            }
        } catch (_: Throwable) {
            null
        }
        statusReceiverRegistered = true
        updateBatteryFromIntent(sticky)
        updateFullscreenStatusOverlay()
    }

    private fun unregisterFullscreenStatusReceiver() {
        if (!statusReceiverRegistered) return
        statusReceiverRegistered = false
        try {
            unregisterReceiver(fullscreenStatusReceiver)
        } catch (_: Throwable) {
            // Receiver already unregistered.
        }
    }

    private fun isScrollFooterBlobMode(): Boolean =
        !prefs.readerLayoutModeEnum.isPaginated &&
            !(::fixedLayoutController.isInitialized && fixedLayoutController.isFixedLayoutActive)

    private fun applyFooterPresentationMode(p: UiPalette = UiTheme.readerPalette(prefs)) {
        if (!::footerRow.isInitialized || !::chapterPullAreaView.isInitialized || !::readerCanvas.isInitialized) return
        val scrollBlob = isScrollFooterBlobMode()
        val overlayVisible = ::fullscreenStatusTv.isInitialized && fullscreenStatusTv.visibility == View.VISIBLE
        val counterVisible = prefs.showFooter && !prefs.footerTapHidden

        if (scrollBlob) {
            if (footerRow.parent !== chapterPullAreaView) {
                (footerRow.parent as? ViewGroup)?.removeView(footerRow)
                val lp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = d(10)
                    bottomMargin = d(8)
                }
                val insertIdx = if (::scrubberPreviewList.isInitialized) {
                    chapterPullAreaView.indexOfChild(scrubberPreviewList).takeIf { it >= 0 }
                        ?: chapterPullAreaView.childCount
                } else {
                    chapterPullAreaView.childCount
                }
                chapterPullAreaView.addView(footerRow, insertIdx, lp)
            }
            fullscreenStatusTv.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            fullscreenStatusTv.setPadding(d(6), d(3), d(6), d(3))
            footerCounterTv.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            footerCounterTv.setPadding(d(6), d(3), d(6), d(3))
            footerRow.setPadding(d(4), d(2), d(4), d(2))
            if (counterVisible || overlayVisible) {
                val blobBg = ReaderCustomPalettePolicy.withAlpha(p.canvasBg, if (p.isDark) 0xCC else 0xD8)
                footerRow.background = UiTheme.rounded(blobBg, d(10).toFloat())
            } else {
                footerRow.background = null
            }
        } else {
            if (footerRow.parent !== readerCanvas) {
                (footerRow.parent as? ViewGroup)?.removeView(footerRow)
                val progressIdx = if (::chapterProgressBar.isInitialized) {
                    readerCanvas.indexOfChild(chapterProgressBar).takeIf { it >= 0 }
                        ?: readerCanvas.childCount
                } else {
                    readerCanvas.childCount
                }
                readerCanvas.addView(footerRow, progressIdx, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            fullscreenStatusTv.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            fullscreenStatusTv.setPadding(d(18), d(8), d(10), d(10))
            footerCounterTv.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            footerCounterTv.setPadding(d(16), d(8), d(18), d(10))
            footerRow.setPadding(0, 0, 0, 0)
            footerRow.background = null
        }

        footerCounterTv.visibility = if (prefs.showFooter) View.VISIBLE else View.GONE
        footerCounterTv.alpha = if (prefs.footerTapHidden) 0f else 1f
        footerRow.visibility = if (prefs.showFooter || overlayVisible) View.VISIBLE else View.GONE
    }

    private fun updateFullscreenStatusOverlay(p: UiPalette = UiTheme.readerPalette(prefs)) {
        if (!::fullscreenStatusTv.isInitialized || !::footerRow.isInitialized) return
        val showOverlay = FullscreenStatusOverlayPolicy.shouldShow(
            fullscreenMode = prefs.fullscreenMode,
            overlayEnabled = prefs.fullscreenStatusOverlayEnabled,
            chromeVisible = chromeVisible,
        )
        if (showOverlay) {
            val timeText = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date())
            val label = FullscreenStatusOverlayPolicy.formatCompactStatus(
                timeText = timeText,
                batteryPercent = lastBatteryPercent,
                isCharging = lastBatteryCharging,
            )
            fullscreenStatusTv.text = label
            fullscreenStatusTv.contentDescription = FullscreenStatusOverlayPolicy.formatAccessibilityDescription(
                timeText = timeText,
                batteryPercent = lastBatteryPercent,
                isCharging = lastBatteryCharging,
                english = AppStrings.isEnglish(this),
            )
            fullscreenStatusTv.visibility = View.VISIBLE
        } else {
            fullscreenStatusTv.visibility = View.GONE
        }
        applyFooterPresentationMode(p)
    }

    private fun cancelDelayedChapterPlayback() {
        chapterAutoPlayGate.invalidate()
        delayedChapterPlayback?.let { readerUiHandler.removeCallbacks(it) }
        delayedChapterPlayback = null
    }

    private fun playChapterTone() {
        releaseChapterTone()
        try {
            val tone = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 12)
            chapterTone = tone
            tone.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 80)
            readerUiHandler.postDelayed({ if (chapterTone === tone) releaseChapterTone() }, 200L)
        } catch (_: RuntimeException) {
            releaseChapterTone()
        }
    }

    private fun releaseChapterTone() {
        val tone = chapterTone ?: return
        chapterTone = null
        tone.release()
    }

    private fun paintContinuePulse(tv: TextView, position: Int, keepBackground: Boolean) {
        val show = position == pulseBlockIndex &&
            SystemClock.elapsedRealtime() < pulseUntilMs &&
            !keepBackground
        if (show) {
            tv.setBackgroundColor(0x33E8C872)
            tv.tag = "holos_pulse"
        } else if (tv.tag == "holos_pulse") {
            tv.tag = null
            if (!keepBackground) tv.background = null
        }
    }

    private fun updatePageFooter(firstVisibleItem: Int, visibleItemCount: Int) {
        if (!::footerCounterTv.isInitialized) return
        val paginatedResult = visiblePagination?.currentResult()
        if (paginatedResult != null && paginatedResult.totalSpreads > 0) {
            currentChapterTotalPages = paginatedResult.totalSpreads
            currentChapterPage = paginatedController.currentSpreadIndex() + 1
        } else {
            val totalBlocks = currentBlocks.size.coerceAtLeast(1)
            val pageSize = visibleItemCount.coerceAtLeast(4)
            currentChapterTotalPages = ((totalBlocks + pageSize - 1) / pageSize).coerceAtLeast(1)
            currentChapterPage = ((firstVisibleItem / pageSize) + 1).coerceIn(1, currentChapterTotalPages)
        }
        val globalPage = currentGlobalPageIndex()
        val en = AppStrings.isEnglish(this)
        var timeBit: String? = null
        if (prefs.showChapterTimeLeft && currentBlocks.isNotEmpty()) {
            val from = firstVisibleItem.coerceIn(0, currentBlocks.lastIndex)
            val chars = remainingChapterChars.getOrElse(from) { 0L }
            if (chars > 0L) {
                val minutes = (chars / 5.0) / (160.0 * prefs.speechSpeed.toDouble().coerceIn(0.5, 2.5))
                timeBit = if (minutes < 1.0) {
                    AppStrings.t(this, "<1 хв", "<1 min")
                } else {
                    val n = minutes.roundToInt().coerceAtLeast(1)
                    AppStrings.t(this, "~$n хв", "~$n min")
                }
            }
        }
        val indicator = EpubNavigationHelper.resolvePageIndicator(
            pageList = epubPageList,
            spineIndex = chapterIndex,
            blockIndex = firstVisibleItem.coerceAtLeast(0),
            chapter = ParsedChapter(currentBlocks, currentChapterAnchors),
            approxPage = globalPage,
            approxTotalPages = totalBookPages,
        )
        val (footer, footerA11y) = if (paginatedResult != null && paginatedResult.totalPages > 0) {
            paginatedController.updateStaticStatusLabel(paginatedResult, paginatedController.currentSpreadIndex(), indicator)
            PaginatedReflowEngine.formatPaginatedFooter(
                result = paginatedResult,
                spreadIndex = paginatedController.currentSpreadIndex(),
                printIndicator = indicator,
                timeLeftText = timeBit,
                en = en,
            )
        } else {
            EpubNavigationHelper.formatFooterLabel(
                indicator = indicator,
                approxPage = globalPage,
                approxTotalPages = totalBookPages,
                timeLeftText = timeBit,
                en = en,
            )
        }
        if (footerCounterTv.text.toString() != footer) footerCounterTv.text = footer
        if (footerCounterTv.contentDescription?.toString() != footerA11y) {
            footerCounterTv.contentDescription = footerA11y
        }
        if (::bookScrubberBar.isInitialized && bookScrubberBar.visibility == View.VISIBLE && scrubberPreview.active == null) {
            scrubberCounterTv.text = "$globalPage / $totalBookPages"
            scrubberCounterTv.contentDescription = EpubNavigationHelper.PageIndicator.Approximate(
                globalPage,
                totalBookPages.coerceAtLeast(1),
            ).formatAccessibilityDescription(en)
            bookScrubberView.setPosition(globalPage - 1, totalBookPages)
        }
    }

    private fun toggleBookScrubberBar(forceState: Boolean? = null) {
        if (!::bookScrubberBar.isInitialized) return
        val show = forceState ?: (bookScrubberBar.visibility != View.VISIBLE)
        bookScrubberBar.visibility = if (show) View.VISIBLE else View.GONE
        closeAllBottomPanels(except = if (show) bookScrubberBar else null)
    }

    private fun updateReturnNavChip() {
        if (!::returnNavChip.isInitialized) return
        val visible = showReturnNavChip && navigationHistory.canUndo && contentCommitted
        returnNavChip.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun syncActiveAudioAfterSameChapterJump(blockIdx: Int) {
        when (com.holos.reader.tts.ReaderNarrationOwnerPolicy.resolveSameChapterJump(
            isTtsPlaying = ::controller.isInitialized && controller.isPlaying,
            isTtsPaused = ::controller.isInitialized && controller.isPaused,
            isMediaOverlayPlaying = ::mediaOverlayController.isInitialized && mediaOverlayController.isPlaying,
            isMediaOverlayPaused = ::mediaOverlayController.isInitialized && mediaOverlayController.isPaused,
        )) {
            com.holos.reader.tts.SameChapterJumpOutcome.SEEK_ACTIVE_SOURCE -> seekPlaybackAt(blockIdx)
            com.holos.reader.tts.SameChapterJumpOutcome.SILENT_UPDATE -> {
                val prevActive = activeBlockIndex
                activeBlockIndex = blockIdx
                refreshVisibleActiveNarrationBlock(prevActive, blockIdx, isWordTick = false)
                if (chapterPullLayout.visibility == View.VISIBLE) {
                    blocksAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun moveThroughHistory(undo: Boolean) {
        if (!contentCommitted || chapterLoadPending) return
        val origin = chapterIndex to viewportBlockIndex
        val move = if (undo) navigationHistory.undo(origin) else navigationHistory.redo(origin)
        if (move != null) {
            if (move.destination.first == chapterIndex && currentBlocks.isNotEmpty()) {
                val blk = move.destination.second.coerceIn(0, currentBlocks.lastIndex)
                navigationHistory.commit(move)
                if (undo && !navigationHistory.canUndo) showReturnNavChip = false
                positionHistoryTarget(blk)
                saveProgress(blk, com.holos.reader.tts.ProgressEvent.NAVIGATION)
                syncActiveAudioAfterSameChapterJump(blk)
                updatePageFooter(blk, blocksListView.childCount.coerceAtLeast(1))
                updateReturnNavChip()
                refreshBookScrubberUi()
            } else {
                loadChapter(
                    move.destination.first,
                    scrollToBlock = move.destination.second,
                    autoPlay = isAudioActivelyPlaying(),
                    onCommitted = {
                        navigationHistory.commit(move)
                        if (undo && !navigationHistory.canUndo) showReturnNavChip = false
                        updateReturnNavChip()
                    },
                )
            }
        }
    }

    private fun navigateToPrintPage(entry: PrintPageEntry) {
        val total = book?.chapterCount ?: 0
        if (!EpubNavigationHelper.isValidNavigationTarget(entry.spineIndex, total)) {
            Toast.makeText(
                this,
                AppStrings.t(this, "Друкована сторінка недоступна у файлі книги", "Printed page unavailable in EPUB"),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        navigateWithHistory(
            targetChapter = entry.spineIndex,
            targetBlock = 0,
            targetFragment = entry.fragment,
            offerReturnChip = true,
        )
    }

    private fun navigateToLandmark(entry: LandmarkEntry) {
        val total = book?.chapterCount ?: 0
        if (!EpubNavigationHelper.isValidNavigationTarget(entry.spineIndex, total)) {
            Toast.makeText(
                this,
                AppStrings.t(this, "Орієнтир недоступний у файлі книги", "Landmark unavailable in EPUB"),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        navigateWithHistory(
            targetChapter = entry.spineIndex,
            targetBlock = 0,
            targetFragment = entry.fragment,
            offerReturnChip = true,
        )
    }

    private fun jumpToStartOfMainContent() {
        val total = book?.chapterCount ?: 0
        val target = EpubNavigationHelper.resolveStartOfMainContent(epubLandmarks, epubSpine)
        if (target == null || !EpubNavigationHelper.isValidNavigationTarget(target.first, total)) {
            Toast.makeText(
                this,
                AppStrings.t(this, "Початок основного тексту недоступний", "Start of main content unavailable"),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        navigateWithHistory(
            targetChapter = target.first,
            targetBlock = 0,
            targetFragment = target.second,
            offerReturnChip = true,
        )
    }

    private fun positionHistoryTarget(block: Int) {
        viewportBlockIndex = block
        val pages = visiblePagination
        if (pages != null) {
            pages.goToBlock(block, focusAccessibility = true)
        } else {
            suppressViewportScroll = true
            blocksListView.setSelectionFromTop(block, -blocksListView.paddingTop)
            blocksListView.post { suppressViewportScroll = false }
        }
    }

    private fun navigateWithHistory(
        targetChapter: Int,
        targetBlock: Int = 0,
        targetFraction: Float? = null,
        targetFragment: String? = null,
        targetExcerpt: String? = null,
        origin: Pair<Int, Int>? = null,
        offerReturnChip: Boolean = false,
        entrance: (ChapterPullLayout.() -> Unit)? = null,
    ) {
        val total = book?.chapterCount ?: return
        val clamped = targetChapter.coerceIn(0, (total - 1).coerceAtLeast(0))
        val previous = origin ?: (chapterIndex to viewportBlockIndex)
        if (clamped == chapterIndex && contentCommitted && !chapterLoadPending && currentBlocks.isNotEmpty() && targetFraction == null) {
            val fragmentBlock = EpubNavigationHelper.resolveFragmentBlock(
                ParsedChapter(currentBlocks, currentChapterAnchors),
                targetFragment,
            )
            val resolvedBlock = when {
                fragmentBlock != null -> fragmentBlock
                !targetExcerpt.isNullOrBlank() ->
                    com.holos.reader.epub.BookmarkRemapper.remapBlockIndex(currentBlocks, targetBlock, targetExcerpt)
                else -> targetBlock
            }.coerceIn(0, currentBlocks.lastIndex)
            if (previous != (chapterIndex to resolvedBlock)) {
                navigationHistory.record(previous)
                if (offerReturnChip) showReturnNavChip = true
            }
            positionHistoryTarget(resolvedBlock)
            saveProgress(resolvedBlock, com.holos.reader.tts.ProgressEvent.NAVIGATION)
            syncActiveAudioAfterSameChapterJump(resolvedBlock)
            updatePageFooter(resolvedBlock, blocksListView.childCount.coerceAtLeast(1))
            updateReturnNavChip()
            refreshBookScrubberUi()
            return
        }
        loadChapter(
            clamped,
            scrollToBlock = targetBlock,
            autoPlay = isAudioActivelyPlaying(),
            targetFraction = targetFraction,
            targetFragment = targetFragment,
            targetExcerpt = targetExcerpt,
            onCommitted = {
                // Only the successful, still-current load invokes this callback.
                if (chapterPullLayout.visibility == View.VISIBLE) entrance?.invoke(chapterPullLayout)
                if (previous != (chapterIndex to viewportBlockIndex)) {
                    navigationHistory.record(previous)
                    if (offerReturnChip) showReturnNavChip = true
                }
                updateReturnNavChip()
            },
        )
    }

    private fun jumpToGlobalPage(targetZeroBasedPage: Int, origin: Pair<Int, Int>? = null) {
        if (!contentCommitted || chapterLoadPending) return
        val target = bookScrubberTarget(targetZeroBasedPage, totalBookPages, chapterStartPages) ?: return
        val targetCh = target.chapter
        if (targetCh == chapterIndex && currentBlocks.isNotEmpty()) {
            val previous = origin ?: (chapterIndex to viewportBlockIndex.coerceIn(0, currentBlocks.lastIndex))
            val blk = target.blockIndex(currentBlocks.size)
            if (previous == (chapterIndex to blk)) {
                refreshBookScrubberUi()
                return
            }
            if (visiblePagination != null) {
                navigateWithHistory(targetCh, targetBlock = blk, origin = previous)
                return
            }
            navigationHistory.record(previous)
            viewportBlockIndex = blk
            blocksListView.setSelection(blk)
            saveProgress(blk, com.holos.reader.tts.ProgressEvent.NAVIGATION)
            syncActiveAudioAfterSameChapterJump(blk)
            refreshBookScrubberUi()
        } else {
            navigateWithHistory(targetCh, 0, targetFraction = target.fraction, origin = origin)
        }
    }

    private fun resolveScrubberChapterTitle(targetChapter: Int): String {
        if (targetChapter == chapterIndex) return chapterTitle
        scrubberChapterTitles[targetChapter]?.let { return it }
        val b = book ?: return chapterTitle
        val clamped = targetChapter.coerceIn(0, (b.chapterCount - 1).coerceAtLeast(0))
        val rawTitle = db.getChapterTitle(b.id, clamped)
        val label = chapterTitleLabel(rawTitle, clamped, b.chapterCount)
        scrubberChapterTitles[clamped] = label
        return label
    }

    private fun requestScrubberPreview(page: Int) {
        val drag = scrubberPreview.active ?: return
        val target = bookScrubberTarget(page, totalBookPages, chapterStartPages)
        drag.target = target
        if (target != null && ::subtleHeaderTv.isInitialized) {
            subtleHeaderTv.text = resolveScrubberChapterTitle(target.chapter)
        }
        scheduleScrubberPreview()
    }

    private fun scheduleScrubberPreview() {
        if (scrubberPreview.active?.target != null && !readerUiHandler.hasCallbacks(drawScrubberPreview)) {
            readerUiHandler.postDelayed(drawScrubberPreview, 64)
        }
    }

    private fun renderScrubberPreview() {
        val drag = scrubberPreview.active ?: return
        val target = drag.target ?: return
        val blocks = if (target.chapter == chapterIndex) currentBlocks
            else scrubberChapter?.takeIf { it.first == target.chapter }?.second
        if (blocks != null) {
            showScrubberPreview(blocks, target)
            return
        }
        showScrubberPreviewStatus(tr("Завантаження сторінки…", "Loading page…"))
        if (scrubberPreviewLoading) return
        val session = epubSession ?: return
        val bookId = book?.id ?: return
        scrubberPreviewLoading = true
        bgExecutor.execute {
            val parsed = try {
                db.getSpineItem(bookId, target.chapter)?.let { item ->
                    session.borrowZip { zip -> EpubStreamingParser.parseChapterWithAnchors(zip, item).blocks }
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                scrubberPreviewLoading = false
                if (isFinishing || isDestroyed || epubSession !== session) return@runOnUiThread
                val latest = scrubberPreview.latestTarget(drag, target.chapter)
                if (latest != null && parsed != null) {
                    scrubberChapter = target.chapter to parsed
                    showScrubberPreview(parsed, latest)
                } else if (latest == null) {
                    scheduleScrubberPreview()
                } else {
                    showScrubberPreviewStatus(tr(
                        "Не вдалося переглянути сторінку. Поверніться назад або виберіть іншу.",
                        "Could not preview this page. Go back or choose another page.",
                    ))
                }
            }
        }
    }

    private fun showScrubberPreviewStatus(message: String) {
        val palette = UiTheme.readerPalette(prefs)
        scrubberPreviewList.visibility = View.GONE
        scrubberPreviewStatus.apply {
            text = message
            setTextColor(palette.secondaryText)
            setBackgroundColor(palette.canvasBg)
            visibility = View.VISIBLE
        }
    }

    private fun showScrubberPreview(blocks: List<ReaderBlock>, target: BookScrubberTarget) {
        scrubberPreviewStatus.visibility = View.GONE
        if (scrubberPreviewAdapter.previewBlocks !== blocks) {
            scrubberPreviewAdapter.previewBlocks = blocks
            scrubberPreviewAdapter.notifyDataSetChanged()
        }
        scrubberPreviewList.apply {
            setBackgroundColor(UiTheme.readerPalette(prefs).canvasBg)
            setPadding(blocksListView.paddingLeft, blocksListView.paddingTop, blocksListView.paddingRight, blocksListView.paddingBottom)
            visibility = View.VISIBLE
            setSelection(target.blockIndex(blocks.size))
        }
    }

    private fun finishScrubberPreview(restoreViewport: Boolean = true): Pair<Int, Int>? {
        val origin = scrubberPreview.finish() ?: return null
        readerUiHandler.removeCallbacks(drawScrubberPreview)
        scrubberChapter = null
        scrubberChapterTitles.clear()
        scrubberPreviewList.visibility = View.GONE
        scrubberPreviewStatus.visibility = View.GONE
        scrubberPreviewAdapter.previewBlocks = emptyList()
        scrubberPreviewAdapter.notifyDataSetChanged()
        if (::bookScrubberView.isInitialized) bookScrubberView.abortDrag()
        if (restoreViewport && ::subtleHeaderTv.isInitialized) {
            subtleHeaderTv.text = chapterTitle
        }
        if (restoreViewport && origin.first == chapterIndex && origin.second in currentBlocks.indices) {
            suppressViewportScroll = true
            blocksListView.setSelectionFromTop(origin.second, scrubberOriginTop)
            blocksListView.post { suppressViewportScroll = false }
        }
        return origin
    }

    private fun buildBookScrubberBar(): LinearLayout {
        scrubberCounterTv = TextView(this).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(d(18), d(7), d(18), d(7))
        }
        val counterWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(scrubberCounterTv)
        }

        bookScrubberView = BookScrubberView(this).apply {
            contentDescription = tr("Приблизна позиція в книзі", "Approximate book position")
            onDragStarted = {
                val allowed = contentCommitted && !chapterLoadPending
                if (allowed) {
                    scrubberOriginTop = (blocksListView.getChildAt(0)?.top ?: blocksListView.paddingTop) - blocksListView.paddingTop
                    scrubberPreview.start(chapterIndex, viewportBlockIndex)
                }
                allowed
            }
            onChapterLive = { pageIdx, total ->
                scrubberCounterTv.text = "${pageIdx + 1} / $total"
                requestScrubberPreview(pageIdx)
            }
            onChapterCommitted = { pageIdx ->
                jumpToGlobalPage(pageIdx, finishScrubberPreview(restoreViewport = false))
            }
            onDragCancelled = {
                finishScrubberPreview()
                refreshBookScrubberUi()
            }
        }

        val firstBtn = UiTheme.iconView(this, R.drawable.ic_fast_rewind, padDp = 8, tagName = "scrub_nav") {
            jumpToGlobalPage((currentGlobalPageIndex() - 1 - 10).coerceAtLeast(0))
        }
        val prevBtn = UiTheme.iconView(this, R.drawable.ic_chevron_left, padDp = 8, tagName = "scrub_nav") {
            performPageStep(-1, fromScrubber = true)
        }
        scrubUndoBtn = UiTheme.iconView(this, R.drawable.ic_undo, padDp = 8, tagName = "scrub_undo") {
            moveThroughHistory(undo = true)
        }
        scrubRedoBtn = UiTheme.iconView(this, R.drawable.ic_redo, padDp = 8, tagName = "scrub_redo") {
            moveThroughHistory(undo = false)
        }
        val nextBtn = UiTheme.iconView(this, R.drawable.ic_chevron_right, padDp = 8, tagName = "scrub_nav") {
            performPageStep(+1, fromScrubber = true)
        }
        val lastBtn = UiTheme.iconView(this, R.drawable.ic_fast_forward, padDp = 8, tagName = "scrub_nav") {
            jumpToGlobalPage((currentGlobalPageIndex() - 1 + 10).coerceAtMost((totalBookPages - 1).coerceAtLeast(0)))
        }

        firstBtn.contentDescription = tr("Назад на 10 сторінок", "Back 10 pages")
        prevBtn.contentDescription = tr("Попередня сторінка", "Previous page")
        scrubUndoBtn.contentDescription = tr("Скасувати перехід", "Undo navigation")
        scrubRedoBtn.contentDescription = tr("Повторити перехід", "Redo navigation")
        nextBtn.contentDescription = tr("Наступна сторінка", "Next page")
        lastBtn.contentDescription = tr("Вперед на 10 сторінок", "Forward 10 pages")

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(firstBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(prevBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(scrubUndoBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(scrubRedoBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(nextBtn, LinearLayout.LayoutParams(0, d(48), 1f))
            addView(lastBtn, LinearLayout.LayoutParams(0, d(48), 1f))
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            elevation = d(8).toFloat()
            setPadding(d(16), d(14), d(16), d(8))
            addView(counterWrap, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(12) })
            addView(bookScrubberView, LinearLayout.LayoutParams(MATCH_PARENT, d(48)).apply { bottomMargin = d(12) })
            addView(navRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun refreshBookScrubberUi() {
        val p = UiTheme.readerPalette(prefs)
        if (::bottomScrubberBtn.isInitialized && ::bookScrubberBar.isInitialized) {
            val open = bookScrubberBar.visibility == View.VISIBLE
            bottomScrubberBtn.setColorFilter(if (open) p.accentBlue else p.primaryText)
        }
        if (!::bookScrubberBar.isInitialized) return
        val total = totalBookPages.coerceAtLeast(1)
        val curPage = currentGlobalPageIndex()
        bookScrubberBar.background = UiTheme.topRounded(p.sheetBg, d(20).toFloat())
        scrubberCounterTv.background = UiTheme.rounded(p.cardBg, d(18).toFloat())
        scrubberCounterTv.setTextColor(p.primaryText)
        bookScrubberView.applyPalette(p)
        val navigationReady = contentCommitted && !chapterLoadPending
        bookScrubberView.isEnabled = navigationReady && total > 1
        if (scrubberPreview.active == null) {
            scrubberCounterTv.text = "$curPage / $total"
            bookScrubberView.setPosition(curPage - 1, total)
        }

        fun tintNav(vg: ViewGroup) {
            for (i in 0 until vg.childCount) {
                val c = vg.getChildAt(i)
                if (c is ImageView) {
                    when (c.tag) {
                        "scrub_nav" -> c.isEnabled = navigationReady
                        "scrub_undo" -> c.isEnabled = navigationReady && navigationHistory.canUndo
                        "scrub_redo" -> c.isEnabled = navigationReady && navigationHistory.canRedo
                    }
                    c.setColorFilter(if (c.isEnabled) p.primaryText else p.mutedText)
                } else if (c is ViewGroup) {
                    tintNav(c)
                }
            }
        }
        tintNav(bookScrubberBar)
    }

    /**
     * Compact horizontal book-wide scrubber with rounded pill track & circular percentage thumb (e.g. 47%).
     */
    private class BookScrubberView(context: Context) : View(context) {
        private var currentIndex = 0
        private var totalCount = 1
        var onDragStarted: (() -> Boolean)? = null
        var onChapterLive: ((Int, Int) -> Unit)? = null
        var onChapterCommitted: ((Int) -> Unit)? = null
        var onDragCancelled: (() -> Unit)? = null

        private val dp = context.resources.displayMetrics.density
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11.5f * dp
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val trackRect = RectF()
        private val fillRect = RectF()

        fun applyPalette(p: UiPalette) {
            trackPaint.color = p.cardBg
            fillPaint.color = (0x33 shl 24) or (p.accentBlue and 0x00FFFFFF)
            thumbPaint.color = p.activeCardBg
            thumbTextPaint.color = p.primaryText
            invalidate()
        }

        fun setPosition(index: Int, total: Int) {
            totalCount = total.coerceAtLeast(1)
            currentIndex = index.coerceIn(0, totalCount - 1)
            invalidate()
        }

        private fun fraction(): Float =
            if (totalCount <= 1) 1f else currentIndex.toFloat() / (totalCount - 1).toFloat()

        private fun indexForX(x: Float): Int {
            val r = 21f * dp
            val usable = (width - r * 2f).coerceAtLeast(1f)
            val frac = ((x - r) / usable).coerceIn(0f, 1f)
            return (frac * (totalCount - 1)).roundToInt().coerceIn(0, totalCount - 1)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cy = h / 2f
            val trackH = 26f * dp
            val r = 21f * dp

            trackRect.set(0f, cy - trackH / 2f, w, cy + trackH / 2f)
            canvas.drawRoundRect(trackRect, trackH / 2f, trackH / 2f, trackPaint)

            val cx = r + fraction() * (w - r * 2f).coerceAtLeast(0f)
            fillRect.set(0f, cy - trackH / 2f, (cx + r * 0.5f).coerceAtMost(w), cy + trackH / 2f)
            canvas.drawRoundRect(fillRect, trackH / 2f, trackH / 2f, fillPaint)

            canvas.drawCircle(cx, cy, r, thumbPaint)
            val pct = (fraction() * 100f).roundToInt().coerceIn(0, 100)
            val textY = cy - (thumbTextPaint.descent() + thumbTextPaint.ascent()) / 2f
            canvas.drawText("$pct%", cx, textY, thumbTextPaint)
        }

        private var indexAtDown: Int = 0
        private var dragging = false

        fun abortDrag() {
            if (!dragging) return
            dragging = false
            parent?.requestDisallowInterceptTouchEvent(false)
            currentIndex = indexAtDown
            invalidate()
        }

        init {
            isFocusable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        override fun performClick(): Boolean = super.performClick()

        private fun stepTo(target: Int): Boolean {
            if (!isEnabled || dragging) return false
            val clamped = target.coerceIn(0, (totalCount - 1).coerceAtLeast(0))
            if (clamped == currentIndex || onDragStarted?.invoke() == false) return false
            currentIndex = clamped
            invalidate()
            onChapterLive?.invoke(currentIndex, totalCount)
            onChapterCommitted?.invoke(currentIndex)
            sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SELECTED)
            return true
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
            if (!isEnabled) return super.onKeyDown(keyCode, event)
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MINUS -> stepTo(currentIndex - 1)
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PLUS -> stepTo(currentIndex + 1)
                KeyEvent.KEYCODE_MOVE_HOME -> stepTo(0)
                KeyEvent.KEYCODE_MOVE_END -> stepTo(totalCount - 1)
                else -> super.onKeyDown(keyCode, event)
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = android.widget.SeekBar::class.java.name
            info.rangeInfo = android.view.accessibility.AccessibilityNodeInfo.RangeInfo.obtain(
                android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
                1f,
                totalCount.toFloat(),
                (currentIndex + 1).toFloat(),
            )
            val position = AppStrings.t(context, "Сторінка ${currentIndex + 1} із $totalCount", "Page ${currentIndex + 1} of $totalCount")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) info.stateDescription = position
            else info.text = position
            info.isScrollable = isEnabled && totalCount > 1
            if (isEnabled) {
                if (currentIndex < totalCount - 1) info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                if (currentIndex > 0) info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
            }
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (!isEnabled) return super.performAccessibilityAction(action, arguments)
            return when (action) {
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> stepTo(currentIndex + 1)
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> stepTo(currentIndex - 1)
                android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                    val key = android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
                    val target = arguments?.takeIf { it.containsKey(key) }?.getFloat(key)
                    if (target == null || !target.isFinite()) false
                    else stepTo(target.coerceIn(1f, totalCount.toFloat()).roundToInt() - 1)
                }
                else -> super.performAccessibilityAction(action, arguments)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (onDragStarted?.invoke() == false) return false
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    indexAtDown = currentIndex
                    val idx = indexForX(event.x)
                    if (idx != currentIndex) {
                        currentIndex = idx
                        invalidate()
                        onChapterLive?.invoke(currentIndex, totalCount)
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val idx = indexForX(event.x)
                    if (idx != currentIndex) {
                        currentIndex = idx
                        invalidate()
                        onChapterLive?.invoke(currentIndex, totalCount)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) return false
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    currentIndex = indexForX(event.x)
                    invalidate()
                    performClick()
                    if (currentIndex == indexAtDown) onDragCancelled?.invoke()
                    else {
                        onChapterCommitted?.invoke(currentIndex)
                        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SELECTED)
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return false
                    abortDrag()
                    onDragCancelled?.invoke()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    internal fun isChapterCommittedForTest(expectedChapter: Int): Boolean =
        contentCommitted && !chapterLoadPending && chapterIndex == expectedChapter &&
            ::blocksListView.isInitialized && blocksListView.childCount > 0

    internal fun getBlocksListViewForTest(): ListView = blocksListView

    private fun openDictionaryForBlock(
        block: ReaderBlock,
        initialWord: String,
        preCapturedLocator: PublicationLocator? = null,
    ): AlertDialog? {
        val b = book ?: return null
        val spine = db.getAllSpineHrefs(b.id).mapIndexed { i, h -> SpineItem(i, "s$i", h, "application/xhtml+xml") }
        val evidence = DictionaryLookupGuard.captureLookupEvidence(
            book = b,
            spine = spine,
            spineIndex = chapterIndex,
            blocks = currentBlocks.toList(),
            block = block,
            preCapturedLocator = preCapturedLocator,
        )
        return DictionaryLookupDialog.show(
            activity = this,
            db = db,
            prefs = prefs,
            book = evidence.book,
            engine = localDictionaryEngine,
            initialWord = initialWord,
            paragraphText = block.text,
            spineIndex = evidence.location.spineIndex,
            blockIndex = evidence.location.blockIndex,
            locatorJson = evidence.locatorJson,
            onOpenVocabulary = { openVocabularyReviewDialog() },
            onAddToGlossary = { selectedWord, defHint ->
                GlossaryDialog.showCreateEntryDialog(
                    activity = this,
                    db = db,
                    prefs = prefs,
                    book = evidence.book,
                    initialName = selectedWord,
                    initialFact = defHint,
                    currentLocation = evidence.location,
                    locatorJson = evidence.locatorJson,
                    onSaved = {},
                )
            },
            onDismissed = { restoreReaderFocusAfterModal() },
        )
    }

    private fun openVocabularyReviewDialog(): AlertDialog? {
        val b = book ?: return null
        return VocabularyReviewDialog.show(
            activity = this,
            db = db,
            prefs = prefs,
            book = b,
            onJump = { entry ->
                navigateWithLocator(entry.locatorJson, entry.spineIndex, entry.blockIndex, entry.contextSnippet)
            },
            onExportMarkdown = {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "text/markdown"
                    putExtra(Intent.EXTRA_TITLE, "${b.title.take(40).ifBlank { "vocabulary" }}_vocab.md")
                }, REQ_EXPORT_VOCAB_MD)
            },
            onExportCsv = {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "text/csv"
                    putExtra(Intent.EXTRA_TITLE, "${b.title.take(40).ifBlank { "vocabulary" }}_vocab.csv")
                }, REQ_EXPORT_VOCAB_CSV)
            },
            onDismissed = { restoreReaderFocusAfterModal() },
        )
    }

    private fun loadXRayChapterBlocksTyped(targetSpineIndex: Int): XRayChapterLoadResult {
        val b = book ?: return XRayChapterLoadResult.Unavailable
        if (targetSpineIndex == chapterIndex && currentBlocks.isNotEmpty()) {
            return XRayChapterLoadResult.Loaded(
                currentBlocks.map { blk ->
                    com.holos.reader.glossary.XRayBlockText(
                        spineIndex = targetSpineIndex,
                        blockIndex = blk.index,
                        text = blk.text,
                    )
                },
            )
        }
        val session = epubSession ?: return XRayChapterLoadResult.Unavailable
        val spineItem = db.getSpineItem(b.id, targetSpineIndex) ?: return XRayChapterLoadResult.Unavailable
        return runCatching {
            session.borrowZip { z ->
                val parsed = EpubStreamingParser.parseChapterWithAnchors(z, spineItem)
                if (parsed.missingResource) XRayChapterLoadResult.Unavailable
                else XRayChapterLoadResult.Loaded(
                    parsed.blocks.map { blk ->
                        com.holos.reader.glossary.XRayBlockText(
                            spineIndex = targetSpineIndex,
                            blockIndex = blk.index,
                            text = blk.text,
                        )
                    },
                )
            } ?: XRayChapterLoadResult.Unavailable
        }.getOrDefault(XRayChapterLoadResult.Unavailable)
    }

    private fun loadXRayChapterBlocks(targetSpineIndex: Int): List<com.holos.reader.glossary.XRayBlockText> =
        when (val res = loadXRayChapterBlocksTyped(targetSpineIndex)) {
            is XRayChapterLoadResult.Loaded -> res.blocks
            is XRayChapterLoadResult.Unavailable -> emptyList()
        }

    private val glossarySelectionActionId = 0x7010

    private fun showGlossarySelection(block: ReaderBlock) {
        val openingSpine = chapterIndex
        val palette = UiTheme.readerPalette(prefs)
        val source = TextView(this).apply {
            text = block.text
            textSize = 18f
            setTextColor(palette.primaryText)
            setPadding(d(20), d(12), d(20), d(12))
            setTextIsSelectable(true)
        }
        val dialog = UiTheme.dialogBuilder(this, palette)
            .setTitle(tr("Виділіть слово або фразу", "Select a word or phrase"))
            .setView(ScrollView(this).apply { addView(source) })
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .create()
        source.customSelectionActionModeCallback = object : android.view.ActionMode.Callback {
            override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
                menu.add(0, glossarySelectionActionId, 0, tr("Глосарій", "Glossary"))
                    .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
                return true
            }

            override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean = false

            override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
                if (item.itemId != glossarySelectionActionId) return false
                val low = minOf(source.selectionStart, source.selectionEnd)
                val high = maxOf(source.selectionStart, source.selectionEnd)
                mode.finish()
                if (low >= 0 && high > low && chapterIndex == openingSpine && currentBlocks.any { it === block }) {
                    dialog.dismiss()
                    openGlossaryForSelection(block, low, high)
                }
                return true
            }

            override fun onDestroyActionMode(mode: android.view.ActionMode) = Unit
        }
        UiTheme.showThemedDialog(dialog, palette)
    }

    private fun openGlossaryForSelection(block: ReaderBlock, startOffset: Int, endOffset: Int): AlertDialog? {
        val b = book ?: return null
        if (currentBlocks.none { it === block }) return null
        val safeStart = PublicationLocatorResolver.clampToSafeUtf16Boundary(block.text, startOffset)
        val safeEnd = PublicationLocatorResolver.clampToSafeUtf16Boundary(block.text, endOffset)
        if (safeEnd <= safeStart) return null
        val selectedText = block.text.substring(safeStart, safeEnd).trim()
        if (selectedText.isEmpty()) return null
        val cutoff = com.holos.reader.glossary.XRayCutoff.exactSelection(chapterIndex, block.index, safeEnd)
        val spine = db.getAllSpineHrefs(b.id).mapIndexed { i, h -> SpineItem(i, "s$i", h, "application/xhtml+xml") }
        val captured = PublicationLocatorResolver.capture(
            b.id, b.contentSha256, spine, chapterIndex, currentBlocks, block.index, safeStart, safeEnd,
        )
        val safeLocatorJson = com.holos.reader.glossary.SafeXRayEngine.sanitizeLocatorJsonAtCutoff(
            captured.toJson(), cutoff, chapterIndex, block.index,
        )
        return openGlossaryDialog(
            initialQuery = selectedText,
            explicitCutoff = cutoff,
            selectionExcerpt = selectedText,
            selectionLocatorJson = safeLocatorJson,
        )
    }

    internal fun openGlossaryForSelectionForTest(blockIndex: Int, startOffset: Int, endOffset: Int): AlertDialog? {
        val blk = currentBlocks.firstOrNull { it.index == blockIndex } ?: return null
        return openGlossaryForSelection(blk, startOffset, endOffset)
    }

    internal fun tryJumpXRayCitationForTest(loc: com.holos.reader.glossary.BookLocation, locJson: String?): Boolean =
        jumpToXRayCitationStrictly(loc, locJson)

    private fun jumpToXRayCitationStrictly(loc: com.holos.reader.glossary.BookLocation, locJson: String?): Boolean {
        val b = book ?: return false
        val spineHrefs = db.getAllSpineHrefs(b.id)
        val targetBlocks = if (loc.spineIndex in spineHrefs.indices) loadXRayChapterBlocks(loc.spineIndex) else emptyList()
        val targetPosition = targetBlocks.indexOfFirst { it.blockIndex == loc.blockIndex }
        val target = targetBlocks.getOrNull(targetPosition)
        val isValid = target != null && com.holos.reader.glossary.isExactXRayCitation(
            location = loc,
            locatorJson = locJson,
            bookId = b.id,
            contentSha256 = b.contentSha256,
            spineHrefs = spineHrefs,
            blockText = target.text,
        )
        if (!isValid) {
            Toast.makeText(
                this,
                tr("Цитата недоступна в цій редакції книги.", "This citation is unavailable in the current edition."),
                Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        val parsed = PublicationLocator.fromJson(locJson)
        if (parsed != null && parsed.endOffset > parsed.startOffset) {
            activeSearchHit = Triple(loc.spineIndex, targetPosition, parsed.startOffset until parsed.endOffset)
        }
        navigateWithHistory(loc.spineIndex, targetBlock = targetPosition, offerReturnChip = true)
        return true
    }

    private fun openParagraphGlossary(block: ReaderBlock) {
        val b = book ?: return
        val editionKey = com.holos.reader.glossary.GlossaryStore.editionKeyFor(b.id, b.contentSha256)
        val isUk = !AppStrings.isEnglish(this)
        val openingSpine = chapterIndex
        bgExecutor.execute {
            val candidates = com.holos.reader.glossary.XRayTextScanner.extractParagraphCandidatesPerOffset(
                block = com.holos.reader.glossary.XRayBlockText(openingSpine, block.index, block.text),
                entries = db.listGlossaryEntries(b.id, editionKey),
                factsByEntryId = db.listGlossaryFacts(b.id, editionKey),
                aliasEvidenceByEntryId = db.listGlossaryAliasEvidence(b.id, editionKey),
                metadataEvidenceByEntryId = db.listGlossaryMetadataEvidence(b.id, editionKey),
                mentions = emptyList(),
                isUkrainian = isUk,
            )
            runOnUiThread {
                if (!isFinishing && !isDestroyed && book?.id == b.id &&
                    chapterIndex == openingSpine && currentBlocks.any { it === block }
                ) showParagraphGlossaryCandidates(block, candidates)
            }
        }
    }

    private fun showParagraphGlossaryCandidates(
        block: ReaderBlock,
        candidates: List<com.holos.reader.glossary.ParagraphTermCandidate>,
    ) {
        if (candidates.isEmpty()) {
            openGlossaryDialog(
                initialQuery = "",
                explicitCutoff = com.holos.reader.glossary.XRayCutoff.blockStart(chapterIndex, block.index),
            )
            return
        }
        val menuItems = candidates.map { cand ->
            IconMenuItem(
                iconRes = R.drawable.ic_book,
                title = cand.surfaceText,
                subtitle = cand.subtitle.ifBlank { tr("Пошук згадок до цього місця", "Find occurrences up to here") },
            ) {
                openGlossaryForSelection(block, cand.startOffset, cand.endOffset)
            }
        } + IconMenuItem(
            iconRes = R.drawable.ic_search,
            title = tr("Відкрити весь глосарій розділу", "Browse chapter glossary"),
            subtitle = tr("До попереднього абзацу без спойлерів", "Spoiler-free through previous paragraph"),
        ) {
            openGlossaryDialog(
                initialQuery = "",
                explicitCutoff = com.holos.reader.glossary.XRayCutoff.blockStart(chapterIndex, block.index),
            )
        }
        UiTheme.showIconMenuDialog(
            activity = this,
            p = UiTheme.readerPalette(prefs),
            title = tr("Імена й терміни в абзаці", "Names & terms in this paragraph"),
            items = menuItems,
            cancelLabel = tr("Скасувати", "Cancel"),
        )
    }

    private fun openGlossaryDialog(
        initialQuery: String = "",
        explicitCutoff: com.holos.reader.glossary.XRayCutoff? = null,
        selectionExcerpt: String = "",
        selectionLocatorJson: String? = null,
    ): AlertDialog? {
        val b = book ?: return null
        val cutoff = explicitCutoff ?: run {
            if (!contentCommitted || chapterLoadPending || currentBlocks.isEmpty()) {
                com.holos.reader.glossary.XRayCutoff.UNRESOLVED
            } else if (isPaginatedModeActive() && ::paginatedController.isInitialized) {
                val pagedAnchor = paginatedController.currentAnchorBlockIndex()
                currentBlocks.getOrNull(pagedAnchor)?.let {
                    com.holos.reader.glossary.XRayCutoff.blockStart(chapterIndex, it.index)
                } ?: com.holos.reader.glossary.XRayCutoff.UNRESOLVED
            } else {
                val adapterPos = if (::blocksListView.isInitialized) blocksListView.firstVisiblePosition.coerceAtLeast(0) else 0
                val realBlockIdx = currentBlocks.getOrNull(adapterPos)?.index ?: currentBlocks.first().index
                com.holos.reader.glossary.XRayCutoff.blockStart(chapterIndex, realBlockIdx)
            }
        }
        val currentLoc = cutoff.toBookLocation()
        val spineHrefs = db.getAllSpineHrefs(b.id)
        return GlossaryDialog.showList(
            activity = this,
            db = db,
            prefs = prefs,
            book = b,
            currentLocation = currentLoc,
            initialQuery = initialQuery,
            onJumpToLocation = { loc, locJson ->
                jumpToXRayCitationStrictly(loc, locJson)
            },
            onDismissed = { restoreReaderFocusAfterModal() },
            cutoff = cutoff,
            loadChapterBlocks = { si -> loadXRayChapterBlocks(si) },
            loadChapterBlocksTyped = { si -> loadXRayChapterBlocksTyped(si) },
            spineHrefs = spineHrefs,
            selectionExcerpt = selectionExcerpt,
            selectionLocatorJson = selectionLocatorJson,
        )
    }

    internal fun openDictionaryForTest(word: String, blockPosition: Int = 0): AlertDialog? {
        val blk = currentBlocks.getOrNull(blockPosition) ?: return null
        return openDictionaryForBlock(blk, initialWord = word)
    }

    internal fun openVocabularyForTest(): AlertDialog? = openVocabularyReviewDialog()

    internal fun openGlossaryForTest(query: String = ""): AlertDialog? = openGlossaryDialog(query)

    internal fun getCurrentReadingPositionForTest(): Pair<Int, Int> =
        chapterIndex to if (::blocksListView.isInitialized) blocksListView.firstVisiblePosition else 0

    internal fun jumpToSearchHitForTest(hit: com.holos.reader.epub.BookSearchHit) {
        activeSearchHit = Triple(hit.spineIndex, hit.blockIndex, hit.startOffset until hit.endOffset)
        loadChapter(hit.spineIndex, scrollToBlock = hit.blockIndex, autoPlay = false, targetExcerpt = hit.locator.quote)
    }

    companion object {
        private const val REQ_EXPORT_ANNOTATIONS_MD = 9215
        private const val REQ_EXPORT_ANNOTATIONS_JSON = 9216
        private const val REQ_EXPORT_NARRATION_M4B = 9217
        private const val REQ_EXPORT_VOCAB_MD = 9218
        private const val REQ_EXPORT_VOCAB_CSV = 9219
        const val EXTRA_BOOK_ID = "book_id"
        private const val STATE_BOOK_ID = "state_book_id"
        private const val STATE_CHAPTER_IDX = "state_chapter_idx"
        private const val STATE_BLOCK_IDX = "state_block_idx"
        private const val STATE_NAV_BACK_CHAPTERS = "state_nav_back_chapters"
        private const val STATE_NAV_BACK_BLOCKS = "state_nav_back_blocks"
        private const val STATE_SHOW_RETURN_CHIP = "state_show_return_chip"
        private const val STATE_PENDING_PRIVATE_VOICE_PICKER = "state_pending_private_voice_picker"
        private const val STATE_PENDING_NARRATION_EXPORT_KEY = "state_pending_narration_export_key"
        private const val STATE_PENDING_LOCAL_VOICE_IMPORT_TARGET = "state_pending_local_voice_import_target"
        private const val REQ_POST_NOTIF = 9102
        private const val REQ_IMPORT_VOICE = 2001
        private const val REQ_PRIVATE_VOICE_SAMPLE = 2002

        internal const val BLOCK_VIEW_TYPE_TEXT = 0
        internal const val BLOCK_VIEW_TYPE_IMAGE = 1
        internal const val BLOCK_VIEW_TYPE_NEXT_CHAPTER = 2
        internal const val BLOCK_VIEW_TYPE_TABLE_ROW = 3
        internal const val BLOCK_VIEW_TYPE_HR = 4
        internal const val BLOCK_VIEW_TYPE_COUNT = 5

        internal fun resolveBlockViewType(block: ReaderBlock?): Int = when {
            block == null -> BLOCK_VIEW_TYPE_NEXT_CHAPTER
            block.type == BlockType.IMAGE -> BLOCK_VIEW_TYPE_IMAGE
            block.type == BlockType.TABLE_ROW && block.tableCells.isNotEmpty() -> BLOCK_VIEW_TYPE_TABLE_ROW
            block.type == BlockType.HR -> BLOCK_VIEW_TYPE_HR
            else -> BLOCK_VIEW_TYPE_TEXT
        }
    }
}

internal fun shouldApplyMeteredPcmConsent(
    dialogChapter: Int,
    currentChapter: Int,
    dialogGeneration: Long,
    currentGeneration: Long,
): Boolean = dialogChapter == currentChapter && dialogGeneration == currentGeneration

internal enum class NewIntentBookAction {
    KEEP_CURRENT,
    SWITCH_BOOK,
}

internal fun resolveReaderNewIntentAction(
    currentBookId: String?,
    incomingBookId: String?,
): NewIntentBookAction {
    val normalizedIncoming = incomingBookId?.trim()?.takeIf { it.isNotEmpty() }
        ?: return NewIntentBookAction.KEEP_CURRENT
    val normalizedCurrent = currentBookId?.trim()?.takeIf { it.isNotEmpty() }
    return if (normalizedIncoming == normalizedCurrent) {
        NewIntentBookAction.KEEP_CURRENT
    } else {
        NewIntentBookAction.SWITCH_BOOK
    }
}

internal fun shouldRestoreSavedReaderState(
    hasSavedState: Boolean,
    savedBookId: String?,
    loadedBookId: String,
): Boolean {
    if (!hasSavedState) return false
    return savedBookId == null || savedBookId == loadedBookId
}
