package com.holos.reader.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.roundToInt
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderChapterCache
import com.holos.reader.remote.PriorOfflineChapter
import com.holos.reader.remote.ReaderContextualStressProfile
import com.holos.reader.remote.contextualPronunciationRevision
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.EffectiveLiveTransport
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.RemoteSaveService
import com.holos.reader.remote.RemoteSaveStatus
import com.holos.reader.remote.RemoteSaveTerminal
import com.holos.reader.remote.isPrivateServerVoice
import com.holos.reader.remote.ReaderAdaptivePlan
import com.holos.reader.remote.ReaderFlashSrProfile
import com.holos.reader.remote.ReaderEmotionCache
import com.holos.reader.remote.ReaderEmotionProfile
import com.holos.reader.remote.emotionSpeedMilli
import com.holos.reader.remote.needsExplicitSingleVoice
import com.holos.reader.remote.needsFlashSrChoice
import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.AdaptiveEngineSet
import com.holos.reader.tts.AdaptiveVoicePlan
import com.holos.reader.tts.HolosModelManager
import com.holos.reader.tts.TtsModelId
import com.holos.reader.tts.CustomVoiceLoader
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.HolosSafeSynthesizer
import com.holos.reader.tts.HolosVoiceCatalog
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.SleepDeadlineTracker
import com.holos.reader.tts.PreviewAudioRequests
import com.holos.reader.tts.internalPreviewAudio
import com.holos.reader.tts.TtsModelCatalog
import com.holos.reader.tts.HolosTtsEngine
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.AudioCacheRecipe
import com.holos.tts.FlashSrOnnx
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.tts.VoiceRole
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Expandable Spotify-lyrics-style Audio Bottom Sheet + integrated "Select Voice" & Adaptive
 * Multi-Voice sheet (Narrator / [СИСТЕМА] / Dialogue `—`):
 * - 100% vector monochrome icons (zero system emojis)
 * - Live interactive voice preview state (Play -> Stop + active border highlight)
 * - Role-based adaptive narration configuration directly in the voice picker
 */
internal fun selectDefaultRemoteAdaptiveVoices(narrator: String?, group: List<String>): List<String>? {
    val publicVoices = group.filterNot(::isPrivateServerVoice)
    val selected = narrator?.takeIf { it in group }
        ?: "holos-uk".takeIf { it in publicVoices }
        ?: publicVoices.firstOrNull()
        ?: return null
    val publicCandidates = publicVoices.filter { it != selected }
    val system = "holos-uk-speaker78".takeIf { it in publicCandidates }
        ?: publicCandidates.firstOrNull()
        ?: return null
    val dialogue = "holos-uk-speaker3".takeIf { it in publicCandidates && it != system }
        ?: publicCandidates.firstOrNull { it != system }
        ?: system
    return listOf(selected, system, dialogue)
}

class AudioSheetController(
    private val activity: Activity,
    private val prefs: ReaderPreferences,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun isUiVisible(): Boolean = true
        fun onPlayPause()
        fun onJumpBlock(delta: Int)
        fun onSeekBlock(blockIndex: Int)
        fun onJumpChapter(delta: Int)
        fun onVoiceSelected(voice: String)
        fun onImportCustomVoice(model: TtsModelId, adaptive: Boolean, role: VoiceRole)
        fun onPickPrivateVoiceSample()
        fun onSpeedCycle()
        fun onSpeedChanged(speed: Float)
        fun onSleepTimerClick()
        fun sleepTimerPreset(): Int = 0
        fun onSleepTimerMinutesSelected(minutes: Int) {}
        fun onSleepAtChapterEndSelected() {}
        fun onFontDelta(deltaSp: Float)
        fun onDismiss()
        fun getCurrentBlocks(): List<ReaderBlock>
        fun getBookId(): String
        fun getChapterIndex(): Int
        fun getBookLanguage(): String? = null
        fun onAbLoopChanged(startBlock: Int, endBlock: Int) {}
        fun onExportNarration() {}
        fun hasMediaOverlay(): Boolean = false
        fun onAudioModeToggled(mode: com.holos.reader.tts.AudioPlaybackMode) {}
        fun onPlayPreviousDownload(wavFile: File) {}
        fun isPinnedOfflinePlayback(): Boolean = false
    }

    private val previewWorker = Executors.newSingleThreadExecutor()
    private var voicePreview: PreviewAudioRequests.Request? = null
    private val offlineRenderCancel = AtomicBoolean(false)
    private val offlineRendering = AtomicBoolean(false)
    private val localSaveOpSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeLocalSave: LocalSaveOperation? = null
    private var lastRemoteSaveRevision: Long = -1L
    private val remoteSaveObserver: (RemoteSaveStatus?) -> Unit = { status ->
        if (!activity.isDestroyed && !activity.isFinishing) {
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing && !offlineRendering.get()) {
                    applyRemoteSaveStatus(status)
                }
            }
        }
    }
    private val remoteSaveTerminalPresenter: (RemoteSaveStatus) -> Boolean = { status ->
        presentRemoteSaveTerminal(status)
    }

    @Volatile
    private var previewingVoice: String? = null

    val overlayRoot: FrameLayout
    private val sheetContainer: LinearLayout
    private val playerPage: LinearLayout
    private val playerPageScroll: ScrollView
    private val voicePage: LinearLayout
    private val speedPage: ScrollView
    private val sleepPage: LinearLayout
    private lateinit var sleepBackBtn: ImageView
    private lateinit var sleepHeaderTv: TextView
    private lateinit var sleepListContainer: LinearLayout
    private lateinit var sleepListScroll: ScrollView
    private var isExpanded: Boolean = false
    private lateinit var lyricActiveScroll: ScrollView
    private lateinit var voiceListScroll: ScrollView
    private lateinit var speedBackBtn: ImageView
    private lateinit var speedHeaderTv: TextView
    private lateinit var speedBigValTv: TextView
    private lateinit var speedFixedRateNoteTv: TextView
    private lateinit var speedRuler: SpeedRulerView
    private val speedPresetBtns = ArrayList<Pair<Float, TextView>>()

    // Header
    private lateinit var coverImg: ImageView
    private lateinit var titleTv: TextView
    private lateinit var chapterTv: TextView
    private lateinit var fontMinusBtn: TextView
    private lateinit var fontPlusBtn: TextView

    // Centered lyrics stream (prev2, prev1, activeCard, next1, next2)
    private lateinit var lyricPrev2: TextView
    private lateinit var lyricPrev1: TextView
    private lateinit var lyricActiveCard: HighlightTextView
    private lateinit var lyricNext1: TextView
    private lateinit var lyricNext2: TextView

    // Scrubber & transport
    private lateinit var elapsedTv: TextView
    private lateinit var remainingTv: TextView
    private lateinit var scrubber: SeekBar
    private var draggingScrubber = false
    // R744: Chapter commit generation to discard stale in-flight scrubber drags on chapter change.
    private var scrubberChapterGen = 0L
    private var scrubberDragInvalidated = false
    // R783: Ordered spoken block targets for TTS scrubber mapping.
    private var scrubberSpokenTargets: List<Int> = emptyList()
    // R738: Authored Audio (MediaOverlay) timing snapshot forwarded from ReaderActivity.
    private var activeOverlayTimingMs: Pair<Long, Long>? = null

    fun updateOverlayTimingMs(positionMs: Long, durationMs: Long) {
        activeOverlayTimingMs = positionMs.coerceAtLeast(0L) to durationMs.coerceAtLeast(0L)
        if (::elapsedTv.isInitialized && ::remainingTv.isInitialized) {
            val posSec = (positionMs.coerceAtLeast(0L) / 1000L).toInt()
            val remSec = ((durationMs - positionMs).coerceAtLeast(0L) / 1000L).toInt()
            elapsedTv.text = formatTime(posSec)
            remainingTv.text = "-${formatTime(remSec)}"
        }
    }

    fun clearOverlayTimingMs() {
        activeOverlayTimingMs = null
    }
    private lateinit var playCircleBtn: ImageView
    private lateinit var abBtn: TextView
    private lateinit var autoAdvBtn: TextView

    // 3 pill cards + offline card
    private lateinit var speedValTv: TextView
    private lateinit var voiceValTv: TextView
    private lateinit var voiceSubTv: TextView
    private var mediaOverlayCard: LinearLayout? = null
    private var mediaOverlaySubTv: TextView? = null
    private var mediaOverlayBadgeTv: TextView? = null
    private lateinit var sleepIconIv: ImageView
    private lateinit var offlineSubTv: TextView
    private lateinit var offlineBadgeTv: TextView
    private lateinit var previousDownloadCard: LinearLayout
    private lateinit var previousDownloadTitleTv: TextView
    private lateinit var previousDownloadSubTv: TextView
    private lateinit var previousDownloadBadgeTv: TextView

    // Voice picker & Adaptive Narration page
    private lateinit var voiceBackBtn: ImageView
    private lateinit var voiceHeaderTv: TextView
    private lateinit var adaptiveCard: LinearLayout
    private lateinit var adaptiveTogglePill: TextView
    private lateinit var adaptiveRolesRow: LinearLayout
    private val rolePills = LinkedHashMap<VoiceRole, Triple<LinearLayout, TextView, TextView>>()
    private lateinit var voiceModelRow: LinearLayout
    private var pickerModel: TtsModelId? = null
    private lateinit var voiceFilterRow: LinearLayout
    private val voiceFilterTabs = ArrayList<Pair<String, TextView>>()
    private lateinit var voiceListContainer: LinearLayout
    private val previewRowViews = LinkedHashMap<String, Pair<LinearLayout, ImageView>>()

    private var activeBlockText: String = ""
    private var lyricBlockIndex = -1
    private var renderedLyricText = ""
    private var renderedLyricBionic = false
    private var lyricColorSpan: ForegroundColorSpan? = null
    private var lyricWordStart = -1
    private var lyricWordEnd = -1
    private var lastLyricScrollLine = -1
    private var voiceFilter: String = "ALL" // ALL, FEMALE, MALE
    private var editingRole: VoiceRole = VoiceRole.NARRATOR
    private var abLoopStart: Int = -1
    private var abLoopEnd: Int = -1
    private var cachedTimeline = com.holos.reader.tts.ChapterTimeline(emptyList())
    private val offlineLookup = OfflineAvailabilityLookupState()
    private val cachedOfflineReady: Boolean get() = offlineLookup.ready
    private val cachedPriorOffline: PriorOfflineChapter? get() = offlineLookup.prior
    private data class PlaybackUiState(val block: Int, val playing: Boolean, val paused: Boolean)
    private var lastPlaybackUiState: PlaybackUiState? = null
    private var committedBookTitle: String = ""
    private var committedChapterTitle: String = ""
    @Volatile internal var activeEffectiveTransport: EffectiveLiveTransport? = null
    @Volatile internal var previewEffectiveTransport: EffectiveLiveTransport? = null
    @Volatile internal var activePreviewPcmConsentDialog: android.app.AlertDialog? = null

    internal fun updateEffectiveTransport(transport: EffectiveLiveTransport?) {
        activeEffectiveTransport = transport
        if (::voiceSubTv.isInitialized) {
            lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
        }
    }

    fun onChapterCommitted(
        timeline: com.holos.reader.tts.ChapterTimeline,
        bookTitle: String = "",
        chapterTitle: String = "",
    ) {
        cachedTimeline = timeline
        lyricBlockIndex = -1
        activeOverlayTimingMs = null
        scrubberChapterGen++
        if (draggingScrubber) {
            draggingScrubber = false
            scrubberDragInvalidated = true
        }
        val spokenIds = com.holos.reader.tts.NarrationPlan.spokenBlockIds(timeline.blocks)
        scrubberSpokenTargets = spokenIds
        if (::scrubber.isInitialized) {
            val useSpoken = spokenIds.isNotEmpty()
            val maxIdx = if (useSpoken) (spokenIds.size - 1).coerceAtLeast(1) else timeline.blocks.lastIndex.coerceAtLeast(1)
            scrubber.isEnabled = if (useSpoken) spokenIds.size > 1 else timeline.blocks.size > 1
            scrubber.max = maxIdx
            scrubber.progress = 0
        }
        offlineLookup.invalidate()
        if (bookTitle.isNotBlank()) {
            committedBookTitle = bookTitle
            if (::titleTv.isInitialized) titleTv.text = bookTitle
        }
        if (chapterTitle.isNotBlank()) {
            committedChapterTitle = chapterTitle
            if (::chapterTv.isInitialized) chapterTv.text = chapterTitle
        }
        if (::previousDownloadCard.isInitialized) applyPriorOfflineUi(null)
        refreshMediaOverlayCard()
    }

    fun clearAbLoopUi() {
        abLoopStart = -1
        abLoopEnd = -1
        if (::abBtn.isInitialized) {
            abBtn.text = "A–B"
            abBtn.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
            abBtn.contentDescription = tr("Повтор A–B", "A–B repeat")
        }
    }

    private val dp = activity.resources.displayMetrics.density
    private fun d(v: Int): Int = (v * dp).toInt()
    private fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)

    init {
        overlayRoot = FrameLayout(activity).apply {
            visibility = View.GONE
            setOnClickListener { hide() }
        }

        sheetContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(d(18), d(10), d(18), d(20))
        }

        playerPage = buildPlayerPage()
        playerPageScroll = ScrollView(activity).apply {
            addView(playerPage, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        voicePage = buildVoicePage().apply { visibility = View.GONE }
        speedPage = ScrollView(activity).apply {
            addView(buildSpeedPage(), FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            visibility = View.GONE
        }
        sleepPage = buildSleepPage().apply { visibility = View.GONE }

        val handle = View(activity).apply { tag = "handle" }
        val handleZone = LinearLayout(activity).apply {
            tag = "audio_sheet_handle"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = d(48)
            isFocusable = true
            setOnClickListener {
                resetSheetTranslation()
                setExpanded(!isExpanded)
            }
            addView(handle, LinearLayout.LayoutParams(d(42), d(4)))
        }
        attachSheetDragGesture(handleZone)
        sheetContainer.addView(handleZone, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheetContainer.addView(playerPageScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheetContainer.addView(voicePage, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheetContainer.addView(speedPage, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheetContainer.addView(sleepPage, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        overlayRoot.addView(
            sheetContainer,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
        )
        applyPalette()
        RemoteSaveService.observe(remoteSaveObserver, remoteSaveTerminalPresenter)
    }

    fun isVisible(): Boolean = overlayRoot.visibility == View.VISIBLE

    fun show(bookTitle: String, chapterTitle: String, coverBmp: Bitmap?, activeIdx: Int, isPlaying: Boolean, isPaused: Boolean) {
        committedBookTitle = bookTitle
        committedChapterTitle = chapterTitle
        titleTv.text = bookTitle
        chapterTv.text = chapterTitle
        if (coverBmp != null) coverImg.setImageBitmap(coverBmp)
        playerPageScroll.visibility = View.VISIBLE
        voicePage.visibility = View.GONE
        speedPage.visibility = View.GONE
        sleepPage.visibility = View.GONE
        resetSheetTranslation()
        setExpanded(false)
        playerPageScroll.scrollTo(0, 0)
        applyLyricFontSize()
        refreshMediaOverlayCard()
        updateState(activeIdx, isPlaying, isPaused)
        overlayRoot.visibility = View.VISIBLE
    }

    fun showVoiceSettings(bookTitle: String, chapterTitle: String, coverBmp: Bitmap?, activeIdx: Int, isPlaying: Boolean, isPaused: Boolean) {
        committedBookTitle = bookTitle
        committedChapterTitle = chapterTitle
        resetSheetTranslation()
        setExpanded(false)
        titleTv.text = bookTitle
        chapterTv.text = chapterTitle
        if (coverBmp != null) coverImg.setImageBitmap(coverBmp)
        updateState(activeIdx, isPlaying, isPaused)
        overlayRoot.visibility = View.VISIBLE
        openVoicePage()
    }

    fun hide() {
        resetSheetTranslation()
        if (!isVisible()) return
        stopPreview()
        overlayRoot.visibility = View.GONE
        callbacks.onDismiss()
    }

    private fun resetSheetTranslation() {
        sheetContainer.animate().cancel()
        sheetContainer.translationY = 0f
    }

    private fun attachSheetDragGesture(dragHandle: View) {
        var startY = 0f
        var startX = 0f
        var isTap = false
        val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
        dragHandle.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resetSheetTranslation()
                    view.parent.requestDisallowInterceptTouchEvent(true)
                    startY = ev.rawY
                    startX = ev.rawX
                    isTap = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - startY
                    if (abs(dy) > slop || abs(ev.rawX - startX) > slop) isTap = false
                    sheetContainer.translationY = when {
                        dy > 0f -> dy
                        isExpanded -> 0f
                        else -> (dy * 0.25f).coerceAtLeast(-d(36).toFloat())
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    resetSheetTranslation()
                }
                MotionEvent.ACTION_UP -> {
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    val dy = ev.rawY - startY
                    if (isTap && abs(dy) <= slop && abs(ev.rawX - startX) <= slop) {
                        return@setOnTouchListener view.performClick()
                    }
                    val reduceMotion = prefs.shouldReduceMotion(activity)
                    if (dy > d(85) && !isExpanded) {
                        if (reduceMotion) hide()
                        else sheetContainer.animate()
                            .translationY(sheetContainer.height.toFloat())
                            .setDuration(180L)
                            .withEndAction { hide() }
                            .start()
                    } else {
                        if (dy < -d(55) && !isExpanded) setExpanded(true)
                        else if (dy > d(85) && isExpanded) setExpanded(false)
                        if (reduceMotion) resetSheetTranslation()
                        else sheetContainer.animate().translationY(0f).setDuration(160L).start()
                    }
                }
                else -> return@setOnTouchListener false
            }
            true
        }
    }

    private fun setExpanded(expanded: Boolean) {
        isExpanded = expanded
        sheetContainer.findViewWithTag<View>("audio_sheet_handle").contentDescription =
            if (expanded) tr("Згорнути аудіопанель", "Collapse audio sheet")
            else tr("Розгорнути аудіопанель", "Expand audio sheet")
        val lp = sheetContainer.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
        lp.height = if (expanded) MATCH_PARENT else WRAP_CONTENT
        sheetContainer.layoutParams = lp

        if (::lyricActiveScroll.isInitialized) {
            val slp = lyricActiveScroll.layoutParams as LinearLayout.LayoutParams
            slp.height = if (expanded) d(310) else d(145)
            lyricActiveScroll.layoutParams = slp
        }
        voiceListScroll.requestLayout()
        sleepListScroll.requestLayout()
    }

    // Keep the page header pinned. Everything else, including potentially tall
    // adaptive controls, shares one viewport bounded by the actual space left.
    private fun pickerViewport(content: LinearLayout, collapsedHeightDp: Int) = object : ScrollView(activity) {
        init {
            addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = d(collapsedHeightDp)
            val constrain = !isExpanded && (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED ||
                MeasureSpec.getSize(heightMeasureSpec) > cap)
            super.onMeasure(widthMeasureSpec, if (constrain) MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST) else heightMeasureSpec)
        }
    }

    private fun applyLyricFontSize() {
        val base = prefs.fontSizeSp
        fontMinusBtn.isEnabled = base > 14f
        fontPlusBtn.isEnabled = base < 28f
        fontMinusBtn.alpha = if (fontMinusBtn.isEnabled) 1f else 0.4f
        fontPlusBtn.alpha = if (fontPlusBtn.isEnabled) 1f else 0.4f
        lyricActiveCard.textSize = base
        lyricPrev1.textSize = (base - 2f).coerceAtLeast(12f)
        lyricNext1.textSize = (base - 2f).coerceAtLeast(12f)
        lyricPrev2.textSize = (base - 3.5f).coerceAtLeast(11f)
        lyricNext2.textSize = (base - 3.5f).coerceAtLeast(11f)
    }

    fun destroy() {
        resetSheetTranslation()
        RemoteSaveService.removeObserver(remoteSaveObserver)
        stopPreview()
        offlineRenderCancel.set(true)
        previewWorker.shutdownNow()
    }

    fun updateState(activeIdx: Int, isPlaying: Boolean, isPaused: Boolean) {
        lastPlaybackUiState = PlaybackUiState(activeIdx, isPlaying, isPaused)
        val blocks = callbacks.getCurrentBlocks()
        val idx = activeIdx.coerceIn(0, (blocks.size - 1).coerceAtLeast(0))

        lyricPrev2.text = blocks.getOrNull(idx - 2)?.text.orEmpty()
        lyricPrev1.text = blocks.getOrNull(idx - 1)?.text.orEmpty()
        val rawActive = blocks.getOrNull(idx)?.text?.ifBlank { "…" } ?: tr("Оберіть абзац для читання", "Select a paragraph to read")
        val blockChanged = idx != lyricBlockIndex || rawActive != activeBlockText
        lyricBlockIndex = idx
        activeBlockText = rawActive
        if (blockChanged) {
            lastLyricScrollLine = -1
            renderActiveLyricCard(-1, -1)
        }
        if (blockChanged && ::lyricActiveScroll.isInitialized) {
            lyricActiveScroll.scrollTo(0, 0)
        }
        lyricNext1.text = blocks.getOrNull(idx + 1)?.text.orEmpty()
        lyricNext2.text = blocks.getOrNull(idx + 2)?.text.orEmpty()

        val canPause = isPlaying && !isPaused
        playCircleBtn.setImageResource(if (canPause) R.drawable.ic_pause else R.drawable.ic_play)
        playCircleBtn.contentDescription = if (canPause) tr("Пауза", "Pause") else tr("Відтворити", "Play")
        playCircleBtn.tooltipText = playCircleBtn.contentDescription
        val effectiveDisplaySpeed = com.holos.reader.tts.resolveEffectivePlaybackSpeed(
            isPinnedFixedRate = callbacks.isPinnedOfflinePlayback(),
            preferredSpeed = prefs.speechSpeed,
        )
        speedValTv.text = String.format(Locale.US, "%.2f×", effectiveDisplaySpeed).replace(".00×", ".0×")
        if (::speedRuler.isInitialized) {
            syncSpeedControlsForPlaybackMode()
        }
        val server = ReaderServerSettings(activity)
        val remote = server.forNarration()
        val adaptivePlan = remote?.let(server::remoteVoicePlan)
        val flashSr = remote?.let(server::flashSrFor)
        val emotion = remote?.let(server::emotionFor)
        val emotionBlocked = remote != null && server.emotionWasRequested(remote) && emotion == null
        val contextualStress = remote?.let(server::contextualStressFor)
        val contextualStressBlocked = server.needsContextualStressChoice(remote)
        val adaptiveBlocked = server.needsExplicitSingleVoice(remote)
        val flashBlocked = server.needsFlashSrChoice(remote)
        val privateVoiceBlocked = adaptiveBlocked && server.privateCacheSelection(remote) != null
        voiceValTv.text = when {
            privateVoiceBlocked -> tr("Вибрати голос", "Choose voice")
            remote != null -> (adaptivePlan?.voiceIds?.first() ?: server.overview()?.voice?.name)
                ?.let { HolosVoiceCatalog.displayName(localVoiceName(it)).take(16) } ?: tr("Диктор", "Narrator")
            else -> HolosVoiceCatalog.displayName(displayedNarratorVoice()).take(16)
        }
        val en = AppStrings.isEnglish(activity)
        val liveTransport = previewEffectiveTransport ?: activeEffectiveTransport
        voiceSubTv.text = when {
            privateVoiceBlocked -> tr("Власний голос недоступний", "Private voice unavailable")
            contextualStressBlocked -> tr("Контекстні наголоси недоступні", "Contextual Stress unavailable")
            emotionBlocked -> tr("Модуляція темпу недоступна", "Emotion Pacing unavailable")
            adaptiveBlocked -> tr("Адаптивне недоступне", "Adaptive unavailable")
            remote != null && liveTransport != null -> liveTransport.shortLabel(en)
            emotion != null -> tr("Модуляція темпу · сервер", "Emotion Pacing · server")
            flashSr != null -> "FlashSR · 48 kHz · ${server.liveTransportPolicy().label(en)}"
            adaptivePlan?.isSingle == false ->
                "${tr("Адаптивні голоси сервера", "Adaptive server voices")} · ${server.liveTransportPolicy().label(en)}"
            remote != null ->
                "${tr("Голос сервера", "Server voice")} · ${server.liveTransportPolicy().label(en)}"
            prefs.adaptiveVoicesEnabled -> tr("Адаптивна (3)", "Adaptive (3)")
            else -> tr("Диктор", "Narrator")
        }

        val tl = if (cachedTimeline.blocks === blocks) cachedTimeline else com.holos.reader.tts.ChapterTimeline(blocks).also { cachedTimeline = it }
        val overlayTiming = activeOverlayTimingMs
        if (overlayTiming != null) {
            val (posMs, durMs) = overlayTiming
            elapsedTv.text = formatTime((posMs / 1000L).toInt())
            remainingTv.text = "-${formatTime(((durMs - posMs).coerceAtLeast(0L) / 1000L).toInt())}"
        } else {
            val (elapsedSec, remainSec) = tl.estimateElapsedRemainingSec(idx, effectiveDisplaySpeed)
            elapsedTv.text = formatTime(elapsedSec)
            remainingTv.text = "-${formatTime(remainSec)}"
        }

        val spokenIds = com.holos.reader.tts.NarrationPlan.spokenBlockIds(blocks)
        scrubberSpokenTargets = spokenIds
        if (!draggingScrubber) {
            val useSpoken = overlayTiming == null && spokenIds.isNotEmpty()
            if (useSpoken) {
                scrubber.isEnabled = spokenIds.size > 1
                scrubber.max = (spokenIds.size - 1).coerceAtLeast(1)
                val mappedPos = spokenIds.indexOfFirst { it >= idx }.let {
                    if (it >= 0) it else spokenIds.lastIndex.coerceAtLeast(0)
                }
                scrubber.progress = mappedPos
            } else {
                scrubber.isEnabled = blocks.size > 1
                scrubber.max = blocks.lastIndex.coerceAtLeast(1)
                scrubber.progress = idx
            }
        }

        if (offlineRendering.get()) {
            activeLocalSave?.let(::applyLocalSaveRunningUi)
        } else {
            val remoteStatus = RemoteSaveService.status
            if (remoteStatus != null && shouldDisplayRemoteSave(remoteStatus)) {
                applyRemoteSaveStatus(remoteStatus)
                return
            }
            val requestedControl = remote?.let(server::requestedNarrationControl)
            val narrationControl = remote?.let(server::narrationControlFor)
            val preparedConflict = emotion?.paragraphPacing == false && requestedControl != null
            val narrationControlsBlocked = preparedConflict || requestedControl != narrationControl
            val privateCachePlan = if (privateVoiceBlocked) remote?.let(server::privateCacheSelection)?.plan else null
            if ((adaptiveBlocked && privateCachePlan == null) || flashBlocked || emotionBlocked || contextualStressBlocked || narrationControlsBlocked) {
                offlineLookup.invalidate()
                applyPriorOfflineUi(null)
                offlineSubTv.text = when {
                    contextualStressBlocked -> tr("Серверні контекстні наголоси недоступні.", "Server Contextual Stress is unavailable.")
                    emotionBlocked -> tr("Серверна модуляція темпу недоступна.", "Server Emotion Pacing is unavailable.")
                    flashBlocked -> tr("Серверний FlashSR недоступний.", "Server FlashSR is unavailable.")
                    preparedConflict -> tr("Параметри дикції несумісні з поблочними емоціями.", "Narration controls conflict with prepared-block Dynamic Emotions.")
                    narrationControlsBlocked -> tr("Параметри дикції сервера недоступні.", "Server narration controls are unavailable.")
                    else -> tr("Адаптивні голоси сервера недоступні.", "Adaptive server voices are unavailable.")
                }
                offlineBadgeTv.text = tr("Варіанти ›", "Options ›")
                offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
                return
            }
            val effectiveOfflineAdaptivePlan = adaptivePlan ?: privateCachePlan
            val chapterDigest = if (remote == null) AudioCacheRecipe.chapterContentDigest(blocks) else ""
            val wavCandidates = if (remote == null) {
                TtsPlaybackController.offlineChapterCandidates(activity, callbacks.getBookId(), callbacks.getChapterIndex(), prefs, blocks)
            } else emptyList()
            val wavFile = wavCandidates.firstOrNull()
            val bookId = callbacks.getBookId()
            val chapter = callbacks.getChapterIndex()
            val renderSpeed = prefs.speechSpeed
            val pronunciation = remote?.let { HolosEngineHolder.peekRemotePronunciationRevision() }
            val primary = server.overview()?.voice?.name
            val singleVoiceProfile = if (remote != null && adaptivePlan == null && flashSr == null) {
                server.verifiedSingleVoiceProfile(remote)
            } else null
            val legacyAdaptiveFp = if (remote != null && flashSr == null) server.legacyAdaptiveFingerprint(remote) else null
            val legacyFlashSrKey = if (remote != null && flashSr?.combinedPlan != null) server.legacyFlashSrCacheKey(remote) else null
            val storageGen = com.holos.reader.tts.OfflineStorageManager.mutationGeneration()
            val wavStamp = wavCandidates.joinToString(",") { "${it.name}:${it.lastModified()}" }
            val cacheKey = "$bookId:$chapter:$chapterDigest:$storageGen:$wavStamp:${remote?.origin?.address}:$primary:${singleVoiceProfile?.voiceId}:${singleVoiceProfile?.recipe}:${singleVoiceProfile?.sampleRate}:${effectiveOfflineAdaptivePlan?.cacheFingerprint}:$legacyAdaptiveFp:${privateCachePlan != null}:${flashSr?.cacheKey}:$legacyFlashSrKey:${emotion?.recipe}:${emotion?.voices}:${contextualStress?.encode()}:${narrationControl?.cacheKey()}:$pronunciation:$renderSpeed:${System.identityHashCode(blocks)}"
            val lookupGen = offlineLookup.beginLookup(cacheKey)
            if (lookupGen != null) {
                applyPriorOfflineUi(null)
                previewWorker.execute {
                    val spokenIds = com.holos.reader.tts.NarrationPlan.spokenBlockIds(blocks)
                    var priorOffline: PriorOfflineChapter? = null
                    val hasRemote = remote != null && runCatching {
                        val revision = HolosEngineHolder.getRemotePronunciations(activity).revision
                        val directory = TtsPlaybackController.offlineDir(activity)
                        if (emotion != null && !emotion.paragraphPacing) {
                            ReaderEmotionCache(directory, bookId, chapter, remote.origin, emotionSpeedMilli(renderSpeed), blocks,
                                emotion, adaptivePlan, requireNotNull(primary),
                                contextualPronunciationRevision(revision, contextualStress)).find() != null
                        } else {
                            val resolution = ReaderChapterCache(directory, bookId, chapter, remote.origin, renderSpeed, blocks,
                                effectiveOfflineAdaptivePlan.takeIf { flashSr == null }, flashSr,
                                contextualPronunciationRevision(revision, contextualStress),
                                emotionPacing = emotion?.takeIf { it.paragraphPacing },
                                legacyAdaptiveFingerprint = legacyAdaptiveFp,
                                narrationControl = narrationControl,
                                singleVoiceProfile = singleVoiceProfile,
                                legacyFlashSrCacheKey = legacyFlashSrKey)
                                .resolveOfflineChapters(includePrior = singleVoiceProfile != null)
                            priorOffline = if (singleVoiceProfile != null) resolution.prior else null
                            resolution.current != null
                        }
                    }.getOrDefault(false)
                    val ok = hasRemote || (spokenIds.isNotEmpty() && wavCandidates.any { candidate ->
                        OfflineAudioCache.validate(candidate, spokenIds, chapterDigest.takeIf { it.isNotEmpty() }) != null
                    })
                    if (offlineLookup.completeLookup(lookupGen, cacheKey, ok, priorOffline)) {
                        activity.runOnUiThread {
                            if (!offlineRendering.get() && !hasDisplayedRemoteSave() && offlineLookup.isCurrent(lookupGen, cacheKey)) {
                                offlineSubTv.text = if (ok) tr("Розділ збережено локально (0% CPU)", "Chapter cached locally (0% CPU)") else tr("Зберегти аудіо розділу локально", "Save chapter audio locally")
                                offlineBadgeTv.text = if (ok) tr("Готово", "Ready") else tr("Офлайн ›", "Offline ›")
                                offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
                                applyPriorOfflineUi(priorOffline)
                            }
                        }
                    }
                }
            }
            offlineSubTv.text = if (cachedOfflineReady) tr("Розділ збережено локально (0% CPU)", "Chapter cached locally (0% CPU)") else tr("Зберегти аудіо розділу локально", "Save chapter audio locally")
            offlineBadgeTv.text = if (cachedOfflineReady) tr("Готово", "Ready") else tr("Офлайн ›", "Offline ›")
            offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
            applyPriorOfflineUi(cachedPriorOffline)
        }
    }

    fun updateActiveWord(wordStart: Int, wordEnd: Int) {
        if (!isVisible() || playerPageScroll.visibility != View.VISIBLE) return
        renderActiveLyricCard(wordStart, wordEnd)
    }

    private fun renderActiveLyricCard(wordStart: Int, wordEnd: Int) {
        val raw = activeBlockText.ifBlank { "…" }
        val bionic = prefs.bionicReading
        if (raw != renderedLyricText || bionic != renderedLyricBionic) {
            val base = SpannableStringBuilder(raw)
            if (bionic) BionicTextHelper.applyBionic(base)
            lyricActiveCard.setText(base, TextView.BufferType.SPANNABLE)
            renderedLyricText = raw
            renderedLyricBionic = bionic
            lyricColorSpan = null
            lastLyricScrollLine = -1
        }
        val text = lyricActiveCard.text as? Spannable ?: return
        lyricWordStart = wordStart
        lyricWordEnd = wordEnd
        val hasWord = prefs.ttsHighlightGranularity == "WORD" && wordStart in 0 until text.length &&
            wordEnd in (wordStart + 1)..text.length
        val style = prefs.ttsHighlightStyle
        val color = prefs.ttsHighlightColor
        val previousColor = lyricColorSpan
        if (hasWord && style == "TEXT_COLOR") {
            val span = if (previousColor?.foregroundColor == color) previousColor else ForegroundColorSpan(color)
            if (previousColor != null && previousColor !== span) text.removeSpan(previousColor)
            text.setSpan(span, wordStart, wordEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            lyricColorSpan = span
        } else if (previousColor != null) {
            text.removeSpan(previousColor)
            lyricColorSpan = null
        }

        if (hasWord && style != "TEXT_COLOR") {
            lyricActiveCard.setWordHighlight(wordStart, wordEnd, style, color, 1f)
        } else {
            lyricActiveCard.clearWordHighlight()
        }
        if (hasWord) {
            if (lyricActiveCard.isLayoutRequested) {
                lyricActiveCard.post {
                    if (raw == renderedLyricText && wordStart == lyricWordStart) scrollLyricsToWord(wordStart)
                }
            } else {
                scrollLyricsToWord(wordStart)
            }
        }
    }

    private fun scrollLyricsToWord(wordStart: Int) {
        val layout = lyricActiveCard.layout ?: return
        if (wordStart !in 0 until layout.text.length) return
        val line = layout.getLineForOffset(wordStart)
        if (line == lastLyricScrollLine) return
        lastLyricScrollLine = line
        val centerY = lyricActiveCard.totalPaddingTop + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val targetY = (centerY - lyricActiveScroll.height / 2).coerceIn(
            0, (lyricActiveCard.height - lyricActiveScroll.height).coerceAtLeast(0),
        )
        if (lyricActiveScroll.scrollY != targetY) {
            if (prefs.shouldReduceMotion(activity)) lyricActiveScroll.scrollTo(0, targetY)
            else lyricActiveScroll.smoothScrollTo(0, targetY)
        }
    }

    fun applyPalette() {
        val p = UiTheme.readerPalette(prefs)
        overlayRoot.setBackgroundColor(UiTheme.modalScrimColor(UiTheme.readerPalette(prefs)))
        sheetContainer.background = UiTheme.topRounded(p.sheetBg, d(28).toFloat())
        sheetContainer.findViewWithTag<View>("handle")?.background = UiTheme.rounded(p.handleColor, d(4).toFloat())

        titleTv.setTextColor(p.primaryText)
        chapterTv.setTextColor(p.secondaryText)
        fontMinusBtn.setTextColor(p.secondaryText)
        fontPlusBtn.setTextColor(p.secondaryText)

        lyricPrev2.setTextColor(p.mutedText)
        lyricPrev1.setTextColor(p.secondaryText)
        lyricActiveCard.setTextColor(p.primaryText)
        lyricActiveCard.background = null
        lastLyricScrollLine = -1
        renderActiveLyricCard(lyricWordStart, lyricWordEnd)
        lyricActiveScroll.background = UiTheme.rounded(p.activeCardBg, d(16).toFloat())
        applyLyricFontSize()
        lyricNext1.setTextColor(p.secondaryText)
        lyricNext2.setTextColor(p.mutedText)

        elapsedTv.setTextColor(p.secondaryText)
        remainingTv.setTextColor(p.secondaryText)

        scrubber.progressTintList = ColorStateList.valueOf(p.accentBlue)
        scrubber.thumbTintList = ColorStateList.valueOf(p.primaryText)
        scrubber.progressBackgroundTintList = ColorStateList.valueOf(p.divider)

        playCircleBtn.background = UiTheme.circle(p.playBtnBg)
        playCircleBtn.setColorFilter(p.playBtnFg)
        sleepIconIv.setColorFilter(p.primaryText)

        applyCardTheme(playerPage, p)
        applyCardTheme(voicePage, p)
        autoAdvBtn.setTextColor(if (prefs.autoAdvanceChapter) p.accentBlue else p.secondaryText)
        abBtn.setTextColor(if (abLoopStart >= 0) p.accentBlue else p.secondaryText)

        voiceBackBtn.setColorFilter(p.primaryText)
        voiceHeaderTv.setTextColor(p.primaryText)
        speedBackBtn.setColorFilter(p.primaryText)
        speedHeaderTv.setTextColor(p.primaryText)
        if (::sleepBackBtn.isInitialized) {
            sleepBackBtn.setColorFilter(p.primaryText)
            sleepHeaderTv.setTextColor(p.primaryText)
            if (sleepPage.visibility == View.VISIBLE) renderSleepOptions()
        }
        speedBigValTv.setTextColor(p.primaryText)
        if (::speedFixedRateNoteTv.isInitialized) {
            speedFixedRateNoteTv.setTextColor(p.secondaryText)
        }
        speedRuler.applyPalette(p)
        styleSpeedPresets(p)
        styleAdaptiveCard(p)
        styleVoiceFilterTabs(p)
        if (voicePage.visibility == View.VISIBLE) {
            renderVoiceList()
        }
    }

    private fun styleAdaptiveCard(p: UiPalette) {
        val server = ReaderServerSettings(activity)
        val remote = server.forNarration()
        val remotePlan = remote?.let(server::remoteVoicePlan)
        val enabled = if (remote == null) prefs.adaptiveVoicesEnabled else remotePlan?.isSingle == false
        adaptiveCard.background = UiTheme.rounded(
            p.cardBg,
            d(14).toFloat(),
            strokeColor = if (enabled) p.accentBlue else p.divider,
            strokeWidthPx = if (enabled) d(1) else 1,
        )
        adaptiveTogglePill.text = if (enabled) tr("Увімк.", "On") else tr("Вимк.", "Off")
        adaptiveTogglePill.background = if (enabled) {
            UiTheme.rounded(p.accentBlue, d(12).toFloat())
        } else {
            UiTheme.rounded(p.sheetBg, d(12).toFloat(), p.divider, 1)
        }
        adaptiveTogglePill.isSelected = enabled
        adaptiveTogglePill.setTextColor(if (enabled) onAccentColor(p.accentBlue) else p.secondaryText)
        adaptiveRolesRow.visibility = if (enabled) View.VISIBLE else View.GONE

        val remoteMultiModel = remotePlan != null && remotePlan.voiceIds.map(::serverVoiceModel).distinct().size > 1
        val downloaded = if (remote == null) AdaptiveVoicePlan.playableLocalModels(activity, prefs) else emptyList()
        val defaultModel = if (remote == null) pickerDefaultModel(downloaded) else TtsModelId.HOLOS_FP32
        val available = if (remote == null) {
            HolosEngineHolder.peekVoicesOrEmpty(defaultModel)
                .ifEmpty { HolosVoiceCatalog.defaultVoicesFor(defaultModel) }
        } else emptyList()
        for ((role, triple) in rolePills) {
            val (pill, titleV, voiceV) = triple
            val active = role == editingRole
            pill.isSelected = active
            pill.background = UiTheme.rounded(
                if (active) p.activeCardBg else p.sheetBg,
                d(10).toFloat(),
                strokeColor = if (active) p.accentBlue else p.divider,
                strokeWidthPx = if (active) d(2) else 1,
            )
            titleV.setTextColor(p.primaryText)
            voiceV.text = if (remote != null) {
                val remoteId = remotePlan?.voiceIds?.get(role.ordinal)
                if (remoteId == null) tr("Авто", "Auto")
                else {
                    val label = if (isPrivateServerVoice(remoteId)) privateVoiceName(remoteId)
                        else HolosVoiceCatalog.info(localVoiceName(remoteId)).ukrainianName
                    if (remoteMultiModel) "$label\n${modelShortName(serverVoiceModel(remoteId))}" else label
                }
            } else {
                val assigned = prefs.roleModel(role)?.takeIf { it in downloaded }
                val resolved = if (assigned != null) prefs.roleVoice(role)
                else AdaptiveVoiceRouter.resolveVoice(role, prefs, available)
                val shortName = resolved?.let { HolosVoiceCatalog.info(it).ukrainianName } ?: tr("Авто", "Auto")
                if (assigned == null) shortName else "$shortName\n${modelShortName(assigned)}"
            }
            voiceV.setTextColor(p.secondaryText)
        }
    }

    private fun styleVoiceFilterTabs(p: UiPalette) {
        voiceFilterRow.background = UiTheme.rounded(p.cardBg, d(14).toFloat())
        for ((key, tv) in voiceFilterTabs) {
            val active = key == voiceFilter
            tv.isSelected = active
            tv.background = if (active) UiTheme.rounded(p.playBtnBg, d(10).toFloat()) else null
            tv.setTextColor(if (active) p.playBtnFg else p.secondaryText)
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun applyCardTheme(root: ViewGroup, p: UiPalette) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            when (child.tag) {
                "pill_card", "previous_narration_download" -> child.background = UiTheme.rounded(p.cardBg, d(16).toFloat())
                "icon_btn" -> {
                    (child as? TextView)?.setTextColor(p.primaryText)
                    (child as? ImageView)?.setColorFilter(p.primaryText)
                }
                "muted_icon" -> {
                    (child as? TextView)?.setTextColor(p.secondaryText)
                    (child as? ImageView)?.setColorFilter(p.secondaryText)
                }
                "card_title" -> (child as? TextView)?.setTextColor(p.primaryText)
                "card_sub" -> (child as? TextView)?.setTextColor(p.secondaryText)
            }
            if (child is ViewGroup) applyCardTheme(child, p)
        }
    }

    private fun buildPlayerPage(): LinearLayout {
        val page = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        // 1. Header row: Cover + Title/Chapter + A- A+
        coverImg = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x22888888)
            UiTheme.clipRounded(this, d(8).toFloat())
        }
        titleTv = TextView(activity).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        chapterTv = TextView(activity).apply {
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(12), 0, d(8), 0)
            addView(titleTv)
            addView(chapterTv)
        }
        fontMinusBtn = TextView(activity).apply {
            text = "A−"
            contentDescription = tr("Зменшити шрифт", "Decrease font size")
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(8), d(6), d(8), d(6))
            setOnClickListener { callbacks.onFontDelta(-2f); applyLyricFontSize() }
        }
        fontPlusBtn = TextView(activity).apply {
            text = "A+"
            contentDescription = tr("Збільшити шрифт", "Increase font size")
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(8), d(6), d(4), d(6))
            setOnClickListener { callbacks.onFontDelta(+2f); applyLyricFontSize() }
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(coverImg, LinearLayout.LayoutParams(d(42), d(42)))
            addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(fontMinusBtn)
            addView(fontPlusBtn)
        }
        page.addView(headerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(12)
        })

        // 2. Centered Spotify-Lyrics synchronized paragraph stream
        fun lyricView(size: Float, bold: Boolean, alphaVal: Float, maxL: Int): TextView = TextView(activity).apply {
            textSize = size
            gravity = Gravity.CENTER
            alpha = alphaVal
            maxLines = maxL
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.25f)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

        lyricPrev2 = lyricView(13f, false, 0.30f, 2)
        lyricPrev1 = lyricView(14f, false, 0.65f, 3).apply {
            setOnClickListener { callbacks.onJumpBlock(-1) }
        }
        lyricActiveCard = HighlightTextView(activity).apply {
            textSize = prefs.fontSizeSp
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.32f)
            setPadding(d(16), d(18), d(16), d(18))
        }
        lyricActiveScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(d(22))
            isFillViewport = true
            addView(lyricActiveCard, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        lyricActiveScroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (lyricWordStart >= 0 && prefs.ttsHighlightGranularity == "WORD") {
                lastLyricScrollLine = -1
                scrollLyricsToWord(lyricWordStart)
            }
        }
        lyricNext1 = lyricView(14f, false, 0.65f, 2).apply {
            setOnClickListener { callbacks.onJumpBlock(+1) }
        }
        lyricNext2 = lyricView(13f, false, 0.30f, 1)

        val lyricsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(lyricPrev2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(4) })
            addView(lyricPrev1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })
            addView(lyricActiveScroll, LinearLayout.LayoutParams(MATCH_PARENT, d(145)).apply { bottomMargin = d(8) })
            addView(lyricNext1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(4) })
            addView(lyricNext2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        page.addView(lyricsBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(14)
        })

        // 3. Timeline Scrubber
        elapsedTv = TextView(activity).apply { textSize = 11f; text = "0:00" }
        remainingTv = TextView(activity).apply { textSize = 11f; text = "-0:00" }
        scrubber = object : SeekBar(activity) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                // AbsSeekBar also calls onStopTrackingTouch on cancellation.
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    val wasDragging = draggingScrubber || scrubberDragInvalidated
                    draggingScrubber = false
                    scrubberDragInvalidated = false
                    if (wasDragging) {
                        val targets = scrubberSpokenTargets
                        progress = if (activeOverlayTimingMs == null && targets.isNotEmpty()) {
                            targets.indexOfFirst { it >= lyricBlockIndex }.let { if (it >= 0) it else targets.lastIndex.coerceAtLeast(0) }
                        } else lyricBlockIndex.coerceAtLeast(0)
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            contentDescription = tr("Позиція в розділі", "Chapter position")
            fun resolveScrubBlock(pos: Int): Int {
                val targets = scrubberSpokenTargets
                return if (activeOverlayTimingMs == null && targets.isNotEmpty()) {
                    targets.getOrElse(pos.coerceIn(0, targets.lastIndex)) { pos }
                } else pos
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (scrubberDragInvalidated) return
                    if (!draggingScrubber) callbacks.onSeekBlock(resolveScrubBlock(p))
                }

                override fun onStartTrackingTouch(sb: SeekBar) {
                    scrubberDragInvalidated = false
                    draggingScrubber = true
                }

                override fun onStopTrackingTouch(sb: SeekBar) {
                    if (scrubberDragInvalidated) {
                        scrubberDragInvalidated = false
                        draggingScrubber = false
                        return
                    }
                    if (!draggingScrubber) return
                    draggingScrubber = false
                    callbacks.onSeekBlock(resolveScrubBlock(sb.progress))
                }
            })
        }
        val scrubRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(elapsedTv)
            addView(scrubber, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                leftMargin = d(8); rightMargin = d(8)
            })
            addView(remainingTv)
        }
        page.addView(scrubRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(14)
        })

        // 4. Transport Row: 100% vector icons (zero emojis)
        fun textTransportBtn(label: String, sizeSp: Float, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            textSize = sizeSp
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            tag = "muted_icon"
            setPadding(d(4), d(6), d(4), d(6))
            setOnClickListener { onClick() }
        }

        autoAdvBtn = textTransportBtn(tr("АВТО", "AUTO"), 11f) {
            prefs.autoAdvanceChapter = !prefs.autoAdvanceChapter
            val p = UiTheme.readerPalette(prefs)
            autoAdvBtn.setTextColor(if (prefs.autoAdvanceChapter) p.accentBlue else p.secondaryText)
            Toast.makeText(
                activity,
                if (prefs.autoAdvanceChapter) tr("Автоперехід розділів: увімк.", "Auto-advance chapters: on") else tr("Автоперехід розділів: вимк.", "Auto-advance chapters: off"),
                Toast.LENGTH_SHORT
            ).show()
        }
        val buttonSemantics = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }
        fun transportIcon(icon: Int, label: String, action: () -> Unit) =
            UiTheme.iconView(activity, icon, tagName = "icon_btn", description = label, onClick = action)
                .apply { accessibilityDelegate = buttonSemantics }

        val prevCh = transportIcon(R.drawable.ic_fast_rewind, tr("Попередній розділ", "Previous chapter")) { callbacks.onJumpChapter(-1) }
        val prevPara = transportIcon(R.drawable.ic_skip_prev, tr("Попередній абзац", "Previous paragraph")) { callbacks.onJumpBlock(-1) }
        playCircleBtn = transportIcon(R.drawable.ic_play, tr("Відтворити", "Play"), callbacks::onPlayPause).apply {
            tag = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(d(16), d(16), d(16), d(16))
        }
        val nextPara = transportIcon(R.drawable.ic_skip_next, tr("Наступний абзац", "Next paragraph")) { callbacks.onJumpBlock(+1) }
        val nextCh = transportIcon(R.drawable.ic_fast_forward, tr("Наступний розділ", "Next chapter")) { callbacks.onJumpChapter(+1) }
        abBtn = textTransportBtn("A–B", 11f) {
            val en = AppStrings.isEnglish(activity)
            val p = UiTheme.readerPalette(prefs)
            if (!com.holos.reader.tts.ReaderSleepAndLoopCoordinator.isAbLoopSupported(
                    prefs.audioPlaybackMode,
                    callbacks.hasMediaOverlay(),
                )
            ) {
                abLoopStart = -1
                abLoopEnd = -1
                abBtn.text = "A–B"
                abBtn.setTextColor(p.secondaryText)
                val msg = if (en) "A–B repeat is not available in Authored Audio mode."
                else "Повтор A–B недоступний у режимі авторського аудіо."
                abBtn.contentDescription = msg
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                return@textTransportBtn
            }
            when {
                abLoopStart < 0 -> {
                    abLoopStart = scrubber.progress
                    abLoopEnd = -1
                    abBtn.text = "A→?"
                    abBtn.setTextColor(p.accentBlue)
                    abBtn.contentDescription = if (en) "A–B repeat: point A set at block ${abLoopStart + 1}" else "Повтор A–B: точка A на абзаці ${abLoopStart + 1}"
                    Toast.makeText(
                        activity,
                        if (en) "A–B Loop: Point A set (block ${abLoopStart + 1}). Tap again for B."
                        else "Повтор A–B: точка A (абзац ${abLoopStart + 1}). Натисніть ще раз для B.",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                abLoopEnd < 0 -> {
                    val cur = scrubber.progress
                    val a = minOf(abLoopStart, cur)
                    val b = maxOf(abLoopStart, cur)
                    abLoopStart = a
                    abLoopEnd = b
                    abBtn.text = "A↔B"
                    abBtn.setTextColor(p.accentBlue)
                    abBtn.contentDescription = if (en) "A–B repeat active: blocks ${a + 1} to ${b + 1}" else "Повтор A–B активний: абзаци ${a + 1}–${b + 1}"
                    callbacks.onAbLoopChanged(a, b)
                    Toast.makeText(
                        activity,
                        if (en) "A–B Loop active: blocks ${a + 1}–${b + 1}"
                        else "Цикл A–B активний: абзаци ${a + 1}–${b + 1}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                else -> {
                    abLoopStart = -1
                    abLoopEnd = -1
                    abBtn.text = "A–B"
                    abBtn.setTextColor(p.secondaryText)
                    abBtn.contentDescription = tr("Повтор A–B", "A–B repeat")
                    callbacks.onAbLoopChanged(-1, -1)
                    Toast.makeText(
                        activity,
                        if (en) "A–B Loop cleared" else "Цикл A–B вимкнено",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        val transport = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(autoAdvBtn, LinearLayout.LayoutParams(0, d(42), 1f))
            addView(prevCh, LinearLayout.LayoutParams(0, d(42), 1f))
            addView(prevPara, LinearLayout.LayoutParams(0, d(42), 1f))
            addView(playCircleBtn, LinearLayout.LayoutParams(d(62), d(62)).apply {
                leftMargin = d(8); rightMargin = d(8)
            })
            addView(nextPara, LinearLayout.LayoutParams(0, d(42), 1f))
            addView(nextCh, LinearLayout.LayoutParams(0, d(42), 1f))
            addView(abBtn, LinearLayout.LayoutParams(0, d(42), 1f))
        }
        page.addView(transport, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(16)
        })

        // 5. Three Rounded Pill Cards: Speed | Voice | Sleep Timer
        fun pillCard(topText: String, subText: String, onClick: () -> Unit): Triple<LinearLayout, TextView, TextView> {
            val topTv = TextView(activity).apply {
                text = topText
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                tag = "card_title"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(activity).apply {
                text = subText
                textSize = 11f
                gravity = Gravity.CENTER
                tag = "card_sub"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                tag = "pill_card"
                setPadding(d(8), d(12), d(8), d(12))
                addView(topTv)
                addView(subTv)
                setOnClickListener { onClick() }
            }
            return Triple(card, topTv, subTv)
        }

        val (speedCard, spTv, _) = pillCard("1.0×", tr("Швидкість", "Speed")) { openSpeedPage() }
        speedValTv = spTv
        val (voiceCard, vcTv, vcSub) = pillCard(tr("Голос", "Voice"), tr("Диктор", "Narrator")) { openVoicePage() }
        voiceValTv = vcTv
        voiceSubTv = vcSub

        sleepIconIv = ImageView(activity).apply {
            setImageResource(R.drawable.ic_timer)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val sleepSubTv = TextView(activity).apply {
            text = tr("Таймер сну", "Sleep Timer")
            textSize = 11f
            gravity = Gravity.CENTER
            tag = "card_sub"
        }
        val sleepCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            tag = "pill_card"
            setPadding(d(8), d(10), d(8), d(10))
            addView(sleepIconIv, LinearLayout.LayoutParams(d(20), d(20)).apply { bottomMargin = d(2) })
            addView(sleepSubTv)
            setOnClickListener { openSleepPage() }
        }

        val pillsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(speedCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(voiceCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                leftMargin = d(8); rightMargin = d(8)
            })
            addView(sleepCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        page.addView(pillsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(10)
        })

        // 6. Offline Chapter Audio Card
        val offlineTitle = TextView(activity).apply {
            text = tr("Офлайн-аудіо розділу", "Offline Chapter Audio")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            tag = "card_title"
        }
        offlineSubTv = TextView(activity).apply {
            text = tr("Зберегти аудіо розділу локально", "Save chapter audio locally")
            textSize = 12f
            tag = "card_sub"
        }
        offlineBadgeTv = TextView(activity).apply {
            text = tr("Офлайн ›", "Offline ›")
            textSize = 13f
            tag = "card_sub"
        }
        val offlineCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(offlineTitle)
            addView(offlineSubTv)
        }
        val offlineCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "pill_card"
            setPadding(d(14), d(12), d(14), d(12))
            addView(UiTheme.iconView(activity, R.drawable.ic_download, padDp = 4, tagName = "icon_btn"), LinearLayout.LayoutParams(d(32), d(32)).apply {
                rightMargin = d(10)
            })
            addView(offlineCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(offlineBadgeTv)
            setOnClickListener { preRenderChapterOffline() }
        }
        page.addView(offlineCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(8)
        })
        previousDownloadTitleTv = TextView(activity).apply {
            text = tr("Відтворити попереднє завантаження", "Play previous download")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            tag = "card_title"
        }
        previousDownloadSubTv = TextView(activity).apply {
            textSize = 12f
            tag = "card_sub"
        }
        previousDownloadBadgeTv = TextView(activity).apply {
            text = tr("Слухати ›", "Play ›")
            textSize = 13f
            tag = "card_sub"
        }
        val previousDownloadCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(previousDownloadTitleTv)
            addView(previousDownloadSubTv)
        }
        previousDownloadCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "previous_narration_download"
            visibility = View.GONE
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setPadding(d(14), d(12), d(14), d(12))
            addView(UiTheme.iconView(activity, R.drawable.ic_play, padDp = 4, tagName = "icon_btn"), LinearLayout.LayoutParams(d(32), d(32)).apply {
                rightMargin = d(10)
            })
            addView(previousDownloadCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(previousDownloadBadgeTv)
            setOnClickListener {
                val prior = cachedPriorOffline ?: return@setOnClickListener
                callbacks.onPlayPreviousDownload(prior.wavFile)
            }
        }
        page.addView(previousDownloadCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(8)
        })

        // 7. Export Verified Narration Card (#224)
        val exportTitle = TextView(activity).apply {
            text = tr("Експорт озвучення (M4B)", "Export Narration (M4B)")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            tag = "card_title"
        }
        val exportSub = TextView(activity).apply {
            text = tr("Портативна аудіокнига для іншого плеєра", "Portable audiobook for another player")
            textSize = 12f
            tag = "card_sub"
        }
        val exportBadge = TextView(activity).apply {
            text = tr("Експорт ›", "Export ›")
            textSize = 13f
            tag = "card_sub"
        }
        val exportCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(exportTitle)
            addView(exportSub)
        }
        val exportCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "pill_card"
            setPadding(d(14), d(12), d(14), d(12))
            addView(UiTheme.iconView(activity, R.drawable.ic_headphones, padDp = 4, tagName = "icon_btn"), LinearLayout.LayoutParams(d(32), d(32)).apply {
                rightMargin = d(10)
            })
            addView(exportCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(exportBadge)
            setOnClickListener { callbacks.onExportNarration() }
        }
        val moTitle = TextView(activity).apply {
            text = tr("Авторське аудіо (Media Overlay)", "Authored Audio (Media Overlay)")
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            tag = "card_title"
        }
        mediaOverlaySubTv = TextView(activity).apply {
            textSize = 11.5f
            tag = "card_sub"
        }
        mediaOverlayBadgeTv = TextView(activity).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(10), d(5), d(10), d(5))
            tag = "badge_pill"
        }
        val moCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(moTitle)
            addView(mediaOverlaySubTv)
        }
        mediaOverlayCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "pill_card"
            visibility = View.GONE
            setPadding(d(14), d(12), d(14), d(12))
            addView(UiTheme.iconView(activity, R.drawable.ic_headphones, padDp = 4, tagName = "icon_btn"), LinearLayout.LayoutParams(d(32), d(32)).apply {
                rightMargin = d(10)
            })
            addView(moCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(mediaOverlayBadgeTv)
            setOnClickListener {
                val next = if (prefs.audioPlaybackMode == com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY) {
                    com.holos.reader.tts.AudioPlaybackMode.SYNTHESIZED_TTS
                } else {
                    com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY
                }
                callbacks.onAudioModeToggled(next)
                refreshMediaOverlayCard()
            }
        }
        page.addView(mediaOverlayCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
        page.addView(exportCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        return page
    }

    private fun applyPriorOfflineUi(prior: PriorOfflineChapter?) {
        if (!::previousDownloadCard.isInitialized) return
        if (prior == null) {
            previousDownloadCard.visibility = View.GONE
            previousDownloadCard.contentDescription = null
            return
        }
        val titleText = if (prior.isLegacyUnknown) {
            tr("Відтворити застаріле завантаження", "Play legacy download")
        } else {
            tr("Відтворити попереднє завантаження", "Play previous download")
        }
        val profileSummary = prior.recordedProfile?.let { profile ->
            val voiceName = HolosVoiceCatalog.displayName(localVoiceName(profile.voiceId))
            val rateKhz = if (profile.sampleRate % 1000 == 0) {
                "${profile.sampleRate / 1000}"
            } else {
                String.format(Locale.US, "%.1f", profile.sampleRate / 1000f)
            }
            tr("Локальний WAV · $voiceName · $rateKhz кГц", "Local WAV · $voiceName · $rateKhz kHz")
        } ?: tr("Локальний WAV без профілю голосу", "Local WAV without recorded voice profile")
        previousDownloadTitleTv.text = titleText
        previousDownloadSubTv.text = profileSummary
        previousDownloadBadgeTv.text = tr("Слухати ›", "Play ›")
        previousDownloadCard.contentDescription = "$titleText. $profileSummary"
        previousDownloadCard.visibility = View.VISIBLE
    }

    private fun refreshMediaOverlayCard() {
        val card = mediaOverlayCard ?: return
        val hasMo = callbacks.hasMediaOverlay()
        card.visibility = if (hasMo) View.VISIBLE else View.GONE
        if (!hasMo) return
        val isMo = prefs.audioPlaybackMode == com.holos.reader.tts.AudioPlaybackMode.MEDIA_OVERLAY
        mediaOverlaySubTv?.text = if (isMo) {
            tr("Увімкнено SMIL-аудіо видавця · натисніть для TTS", "Publisher SMIL audio active · tap for synthesized TTS")
        } else {
            tr("Увімкнено синтез голосу (TTS) · натисніть для SMIL", "Synthesized TTS active · tap for Media Overlay")
        }
        mediaOverlayBadgeTv?.text = if (isMo) "SMIL" else "TTS"
        card.contentDescription = if (isMo) {
            tr("Режим авторського аудіо Media Overlay. Натисніть, щоб перемкнути на синтез голосу.", "Authored Media Overlay mode active. Double tap to switch to synthesized TTS.")
        } else {
            tr("Режим синтезу голосу TTS. Натисніть, щоб перемкнути на авторське аудіо Media Overlay.", "Synthesized TTS mode active. Double tap to switch to authored Media Overlay.")
        }
    }

    private fun buildVoicePage(): LinearLayout {
        val page = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        voiceBackBtn = UiTheme.iconView(activity, R.drawable.ic_chevron_left, padDp = 6, tagName = "icon_btn") {
            stopPreview()
            voicePage.visibility = View.GONE
            playerPageScroll.visibility = View.VISIBLE
            refreshVoiceCardSummary()
            refreshMediaOverlayCard()
        }
        voiceHeaderTv = TextView(activity).apply {
            text = tr("Голоси та озвучка", "Voices & Narration")
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            tag = "card_title"
            gravity = Gravity.CENTER
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(voiceBackBtn, LinearLayout.LayoutParams(d(36), d(36)))
            addView(voiceHeaderTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(View(activity), LinearLayout.LayoutParams(d(36), d(1)))
        }
        page.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })

        // Adaptive Multi-Voice Card (Оповідач / [СИСТЕМА] / — Діалоги)
        val adaptiveTitle = TextView(activity).apply {
            text = tr("Адаптивна озвучка", "Adaptive Narration")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            tag = "card_title"
        }
        val adaptiveDesc = TextView(activity).apply {
            text = tr("Окремі голоси: оповідач, [СИСТЕМА] та діалоги (—)", "Separate voices: narrator, [SYSTEM], and dialogue (—)")
            textSize = 11f
            tag = "card_sub"
        }
        val adaptiveTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(adaptiveTitle)
            addView(adaptiveDesc)
        }
        adaptiveTogglePill = TextView(activity).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(d(12), d(6), d(12), d(6))
        }
        val adaptiveHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(adaptiveTextCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = d(8) })
            addView(adaptiveTogglePill)
            setOnClickListener {
                val server = ReaderServerSettings(activity)
                val remote = server.forNarration()
                if (remote != null) {
                    val plan = server.remoteVoicePlan(remote)
                    val narrator = plan?.voiceIds?.first()
                    val ids = if (plan?.isSingle == false) List(3) { plan.voiceIds.first() } else {
                        val groups = server.compatibleRoleGroups(remote)
                        val preferredGroup = groups.firstOrNull { narrator in it }
                        val group = preferredGroup ?: groups.firstOrNull()
                        if (group == null) {
                            voiceChoiceError(tr("Для ролей потрібні два сумісні голоси.", "Adaptive roles need two compatible voices."))
                            return@setOnClickListener
                        }
                        val selected = if (preferredGroup != null) {
                            defaultRemoteAdaptiveVoices(narrator, preferredGroup)
                        } else {
                            groups.firstNotNullOfOrNull { defaultRemoteAdaptiveVoices(narrator, it) }
                        }
                        if (selected == null) {
                            voiceChoiceError(tr(
                                "Автопідбір ролей потребував би власного голосу. Оберіть голоси для ролей вручну.",
                                "Automatic roles would require a private voice. Choose voices for each role manually.",
                            ))
                            return@setOnClickListener
                        }
                        selected
                    }
                    saveServerVoices(server, remote, ids)
                    return@setOnClickListener
                }
                prefs.adaptiveVoicesEnabled = !prefs.adaptiveVoicesEnabled
                if (!prefs.adaptiveVoicesEnabled) editingRole = VoiceRole.NARRATOR
                stopPreview()
                pickerModel = if (prefs.adaptiveVoicesEnabled) prefs.roleModel(editingRole) else null
                styleAdaptiveCard(UiTheme.readerPalette(prefs))
                renderVoiceList()
                voiceSubTv.text = if (prefs.adaptiveVoicesEnabled) tr("Адаптивна (3)", "Adaptive (3)") else tr("Диктор", "Narrator")
                callbacks.onVoiceSelected(prefs.selectedVoice.orEmpty())
            }
        }

        adaptiveRolesRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, d(10), 0, 0)
        }
        for ((idx, role) in VoiceRole.entries.withIndex()) {
            val rTitle = TextView(activity).apply {
                text = role.shortLabel(AppStrings.isEnglish(activity))
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val rVoice = TextView(activity).apply {
                text = tr("Авто", "Auto")
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val pill = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(d(6), d(7), d(6), d(7))
                addView(rTitle)
                addView(rVoice)
                setOnClickListener {
                    editingRole = role
                    stopPreview()
                    val remoteActive = ReaderServerSettings(activity).forNarration() != null
                    pickerModel = if (remoteActive) null else prefs.roleModel(role)
                    styleAdaptiveCard(UiTheme.readerPalette(prefs))
                    renderVoiceList()
                }
            }
            rolePills[role] = Triple(pill, rTitle, rVoice)
            adaptiveRolesRow.addView(pill, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = d(6)
            })
        }

        adaptiveCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(12), d(10), d(12), d(10))
            addView(adaptiveHeaderRow)
            addView(adaptiveRolesRow)
        }
        val controls = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        controls.addView(adaptiveCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })

        voiceModelRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(voiceModelRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })

        // Segmented filter: All | Female | Male
        voiceFilterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(d(4), d(4), d(4), d(4))
        }
        fun filterTab(label: String, key: String): TextView = TextView(activity).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(d(16), d(7), d(16), d(7))
            setOnClickListener {
                voiceFilter = key
                styleVoiceFilterTabs(UiTheme.readerPalette(prefs))
                renderVoiceList()
            }
        }.also { voiceFilterTabs.add(key to it) }
        voiceFilterRow.addView(filterTab(tr("Усі", "All"), "ALL"))
        voiceFilterRow.addView(filterTab(tr("Жіночі", "Female"), "FEMALE"))
        voiceFilterRow.addView(filterTab(tr("Чоловічі", "Male"), "MALE"))
        controls.addView(voiceFilterRow, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = d(10) })

        voiceListContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        controls.addView(voiceListContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        voiceListScroll = pickerViewport(controls, collapsedHeightDp = 480)
        page.addView(voiceListScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return page
    }

    private fun buildSpeedPage(): LinearLayout {
        val page = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        speedBackBtn = UiTheme.iconView(activity, R.drawable.ic_chevron_left, padDp = 6, tagName = "icon_btn") {
            speedPage.visibility = View.GONE
            playerPageScroll.visibility = View.VISIBLE
            val displayed = com.holos.reader.tts.resolveEffectivePlaybackSpeed(
                isPinnedFixedRate = callbacks.isPinnedOfflinePlayback(),
                preferredSpeed = prefs.speechSpeed,
            )
            speedValTv.text = String.format(Locale.US, "%.2f×", displayed).replace(".00×", ".0×")
        }
        speedHeaderTv = TextView(activity).apply {
            text = tr("Швидкість", "Speed")
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(speedBackBtn, LinearLayout.LayoutParams(d(36), d(36)))
            addView(speedHeaderTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(View(activity), LinearLayout.LayoutParams(d(36), d(1)))
        }
        page.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(16) })

        speedBigValTv = TextView(activity).apply {
            text = String.format(Locale.US, "%.2f×", prefs.speechSpeed)
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        page.addView(speedBigValTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })

        speedFixedRateNoteTv = TextView(activity).apply {
            text = tr(
                "Попереднє завантаження відтворюється з фіксованою швидкістю (1.0×). Зупиніть відтворення, щоб змінити швидкість.",
                "Previous download plays at its recorded fixed rate (1.0×). Stop playback to change speed.",
            )
            textSize = 12f
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(d(12), 0, d(12), d(8))
        }
        page.addView(speedFixedRateNoteTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        speedRuler = SpeedRulerView(activity).apply {
            setSpeed(prefs.speechSpeed)
            onSpeedLive = { spd ->
                if (!callbacks.isPinnedOfflinePlayback()) {
                    speedBigValTv.text = String.format(Locale.US, "%.2f×", spd)
                    speedValTv.text = String.format(Locale.US, "%.2f×", spd).replace(".00×", ".0×")
                    styleSpeedPresets(UiTheme.readerPalette(prefs), spd)
                }
            }
            onSpeedCommitted = { spd ->
                if (callbacks.isPinnedOfflinePlayback()) {
                    syncSpeedControlsForPlaybackMode()
                } else {
                    val unchanged = kotlin.math.abs(prefs.speechSpeed - spd) < 0.0005f
                    if (!unchanged) prefs.speechSpeed = spd
                    speedBigValTv.text = String.format(Locale.US, "%.2f×", spd)
                    speedValTv.text = String.format(Locale.US, "%.2f×", spd).replace(".00×", ".0×")
                    styleSpeedPresets(UiTheme.readerPalette(prefs))
                    if (!unchanged) callbacks.onSpeedChanged(spd)
                }
            }
        }
        page.addView(speedRuler, LinearLayout.LayoutParams(MATCH_PARENT, d(96)).apply { bottomMargin = d(18) })

        val presetsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val presets = floatArrayOf(0.8f, 1.0f, 1.2f, 1.5f, 2.0f)
        presets.forEachIndexed { idx, spd ->
            val btn = TextView(activity).apply {
                text = String.format(Locale.US, "%.1f×", spd)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(d(8), d(10), d(8), d(10))
                setOnClickListener {
                    if (callbacks.isPinnedOfflinePlayback()) {
                        syncSpeedControlsForPlaybackMode()
                        return@setOnClickListener
                    }
                    val unchanged = kotlin.math.abs(prefs.speechSpeed - spd) < 0.0005f
                    if (!unchanged) prefs.speechSpeed = spd
                    speedRuler.setSpeed(spd)
                    speedBigValTv.text = String.format(Locale.US, "%.2f×", spd)
                    speedValTv.text = String.format(Locale.US, "%.1f×", spd)
                    styleSpeedPresets(UiTheme.readerPalette(prefs))
                    if (!unchanged) callbacks.onSpeedChanged(spd)
                }
            }
            speedPresetBtns.add(spd to btn)
            presetsRow.addView(btn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = d(8)
            })
        }
        page.addView(presetsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(18) })
        return page
    }

    private fun styleSpeedPresets(p: UiPalette, cur: Float = prefs.speechSpeed) {
        for ((spd, tv) in speedPresetBtns) {
            val active = abs(cur - spd) < 0.03f
            tv.background = if (active) {
                UiTheme.rounded(p.accentBlue, d(12).toFloat())
            } else {
                UiTheme.rounded(p.cardBg, d(12).toFloat(), p.divider, 1)
            }
            tv.isSelected = active
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            tv.setTextColor(if (active) onAccentColor(p.accentBlue) else p.primaryText)
        }
    }

    private fun syncSpeedControlsForPlaybackMode() {
        val fixedRate = callbacks.isPinnedOfflinePlayback()
        val displayed = com.holos.reader.tts.resolveEffectivePlaybackSpeed(fixedRate, prefs.speechSpeed)
        speedRuler.isEnabled = !fixedRate
        speedRuler.alpha = if (fixedRate) 0.45f else 1f
        speedRuler.setSpeed(displayed)
        speedBigValTv.text = String.format(Locale.US, "%.2f×", displayed)
        speedValTv.text = String.format(Locale.US, "%.2f×", displayed).replace(".00×", ".0×")
        if (::speedFixedRateNoteTv.isInitialized) {
            speedFixedRateNoteTv.visibility = if (fixedRate) View.VISIBLE else View.GONE
        }
        styleSpeedPresets(UiTheme.readerPalette(prefs), displayed)
        speedPresetBtns.forEach { (_, btn) ->
            btn.isEnabled = !fixedRate
            btn.alpha = if (fixedRate) 0.45f else 1f
        }
    }

    private fun openSpeedPage() {
        playerPageScroll.visibility = View.GONE
        voicePage.visibility = View.GONE
        sleepPage.visibility = View.GONE
        speedPage.visibility = View.VISIBLE
        syncSpeedControlsForPlaybackMode()
        applyPalette()
    }

    private fun openVoicePage() {
        playerPageScroll.visibility = View.GONE
        speedPage.visibility = View.GONE
        sleepPage.visibility = View.GONE
        voicePage.visibility = View.VISIBLE
        val server = ReaderServerSettings(activity)
        val remote = server.forNarration()
        val adaptive = if (remote == null) prefs.adaptiveVoicesEnabled else server.remoteVoicePlan(remote)?.isSingle == false
        if (!adaptive) editingRole = VoiceRole.NARRATOR
        pickerModel = if (remote == null && adaptive) prefs.roleModel(editingRole) else null
        applyPalette()
        if (remote != null) {
            previewWorker.execute {
                val fresh = runCatching {
                    ReaderApiV1(remote.origin, remote.token, activity.applicationContext, remote.confirmedPlainLan).discover()
                }.getOrNull() ?: return@execute
                activity.runOnUiThread {
                    if (server.isAllowed(remote) && server.saveTested(remote, fresh, remote)) {
                        refreshServerControls()
                        if (voicePage.visibility == View.VISIBLE) {
                            styleAdaptiveCard(UiTheme.readerPalette(prefs))
                            renderVoiceList()
                        }
                    }
                }
            }
        }
    }

    internal fun refreshServerControls() {
        offlineLookup.invalidate()
        if (::previousDownloadCard.isInitialized) applyPriorOfflineUi(null)
        if (isVisible()) lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
    }

    private fun buildSleepPage(): LinearLayout {
        val page = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        sleepBackBtn = UiTheme.iconView(activity, R.drawable.ic_chevron_left, padDp = 6, tagName = "icon_btn") {
            sleepPage.visibility = View.GONE
            playerPageScroll.visibility = View.VISIBLE
        }
        sleepHeaderTv = TextView(activity).apply {
            text = AppStrings.t(activity, "Таймер сну", "Set Timeout")
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sleepBackBtn, LinearLayout.LayoutParams(d(36), d(36)))
            addView(sleepHeaderTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(View(activity), LinearLayout.LayoutParams(d(36), d(1)))
        }
        page.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(12) })

        sleepListContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        sleepListScroll = pickerViewport(sleepListContainer, collapsedHeightDp = 360)
        page.addView(sleepListScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return page
    }

    private fun openSleepPage() {
        playerPageScroll.visibility = View.GONE
        voicePage.visibility = View.GONE
        speedPage.visibility = View.GONE
        sleepPage.visibility = View.VISIBLE
        sleepHeaderTv.text = AppStrings.t(activity, "Таймер сну", "Set Timeout")
        applyPalette()
    }

    internal fun refreshSleepSelection() {
        if (!isVisible() || sleepPage.visibility != View.VISIBLE) return
        val preset = callbacks.sleepTimerPreset()
        val p = UiTheme.readerPalette(prefs)
        for (index in 0 until sleepListContainer.childCount) {
            val row = sleepListContainer.getChildAt(index) as LinearLayout
            val selected = row.tag == preset
            row.isSelected = selected
            row.getChildAt(0).visibility = if (selected) View.VISIBLE else View.INVISIBLE
            val label = row.getChildAt(1) as TextView
            label.setTextColor(if (selected) p.primaryText else p.secondaryText)
            label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun renderSleepOptions() {
        sleepListContainer.removeAllViews()
        val p = UiTheme.readerPalette(prefs)
        val en = AppStrings.isEnglish(activity)
        val items = listOf(
            0 to if (en) "No Timeout" else "Вимкнено",
            SleepDeadlineTracker.END_OF_CHAPTER to if (en) "End of Chapter" else "Кінець розділу",
            1 to if (en) "1 minute" else "1 хвилина",
            3 to if (en) "3 minutes" else "3 хвилини",
            5 to if (en) "5 minutes" else "5 хвилин",
            10 to if (en) "10 minutes" else "10 хвилин",
            20 to if (en) "20 minutes" else "20 хвилин",
            30 to if (en) "30 minutes" else "30 хвилин",
            45 to if (en) "45 minutes" else "45 хвилин",
            60 to if (en) "1 hour" else "1 година",
            120 to if (en) "2 hours" else "2 години",
            180 to if (en) "3 hours" else "3 години",
            240 to if (en) "4 hours" else "4 години",
            360 to if (en) "6 hours" else "6 годин",
        )
        for ((mins, label) in items) {
            val row = LinearLayout(activity).apply {
                tag = mins
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(8), d(13), d(12), d(13))
                val checkIv = ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setColorFilter(p.primaryText)
                }
                val tv = TextView(activity).apply {
                    text = label
                    textSize = 15.5f
                }
                addView(checkIv, LinearLayout.LayoutParams(d(20), d(20)).apply { rightMargin = d(14) })
                addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                setOnClickListener {
                    if (mins == SleepDeadlineTracker.END_OF_CHAPTER) {
                        callbacks.onSleepAtChapterEndSelected()
                    } else {
                        callbacks.onSleepTimerMinutesSelected(mins)
                    }
                    sleepPage.visibility = View.GONE
                    playerPageScroll.visibility = View.VISIBLE
                    Toast.makeText(activity, label, Toast.LENGTH_SHORT).show()
                }
            }
            sleepListContainer.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        refreshSleepSelection()
    }

    internal fun defaultRemoteAdaptiveVoices(narrator: String?, group: List<String>): List<String>? =
        selectDefaultRemoteAdaptiveVoices(narrator, group)

    private fun displayedNarratorVoice(): String? {
        val model = prefs.roleModel(VoiceRole.NARRATOR)
        return if (prefs.adaptiveVoicesEnabled && model != null && HolosModelManager.isModelReady(activity, model)) {
            prefs.roleVoice(VoiceRole.NARRATOR) ?: prefs.selectedVoice
        } else prefs.selectedVoice
    }

    private fun pickerDefaultModel(downloaded: List<TtsModelId>): TtsModelId =
        prefs.selectedTtsModelId.takeIf { it in downloaded } ?: downloaded.firstOrNull() ?: prefs.selectedTtsModelId

    private fun modelShortName(model: TtsModelId): String = when (model) {
        TtsModelId.HOLOS_INT8 -> "Holos INT8"
        TtsModelId.HOLOS_FP32 -> "Holos FP32"
        TtsModelId.SUPERTONIC_3 -> "Supertonic 3"
    }

    private fun localVoiceName(id: String): String =
        if (isPrivateServerVoice(id)) privateVoiceName(id)
        else com.holos.reader.remote.remoteVoiceLocalKey(id)

    private fun refreshVoiceCardSummary() {
        val server = ReaderServerSettings(activity)
        val remote = server.forNarration()
        val adaptivePlan = remote?.let(server::remoteVoicePlan)
        val flashSr = remote?.let(server::flashSrFor)
        val emotion = remote?.let(server::emotionFor)
        val emotionBlocked = remote != null && server.emotionWasRequested(remote) && emotion == null
        val contextualStressBlocked = server.needsContextualStressChoice(remote)
        val adaptiveBlocked = server.needsExplicitSingleVoice(remote)
        val privateVoiceBlocked = adaptiveBlocked && server.privateCacheSelection(remote) != null
        voiceValTv.text = when {
            privateVoiceBlocked -> tr("Вибрати голос", "Choose voice")
            remote != null -> (adaptivePlan?.voiceIds?.first() ?: server.overview()?.voice?.name)
                ?.let { HolosVoiceCatalog.displayName(localVoiceName(it)).take(16) } ?: tr("Диктор", "Narrator")
            else -> HolosVoiceCatalog.displayName(displayedNarratorVoice()).take(16)
        }
        val en = AppStrings.isEnglish(activity)
        val liveTransport = previewEffectiveTransport ?: activeEffectiveTransport
        voiceSubTv.text = when {
            privateVoiceBlocked -> tr("Власний голос недоступний", "Private voice unavailable")
            contextualStressBlocked -> tr("Контекстні наголоси недоступні", "Contextual Stress unavailable")
            emotionBlocked -> tr("Модуляція темпу недоступна", "Emotion Pacing unavailable")
            adaptiveBlocked -> tr("Адаптивне недоступне", "Adaptive unavailable")
            remote != null && liveTransport != null -> liveTransport.shortLabel(en)
            emotion != null -> tr("Модуляція темпу · сервер", "Emotion Pacing · server")
            flashSr != null -> "FlashSR · 48 kHz · ${server.liveTransportPolicy().label(en)}"
            adaptivePlan?.isSingle == false ->
                "${tr("Адаптивні голоси сервера", "Adaptive server voices")} · ${server.liveTransportPolicy().label(en)}"
            remote != null ->
                "${tr("Голос сервера", "Server voice")} · ${server.liveTransportPolicy().label(en)}"
            prefs.adaptiveVoicesEnabled -> tr("Адаптивна (3)", "Adaptive (3)")
            else -> tr("Диктор", "Narrator")
        }
    }

    private fun serverVoiceModel(id: String?): TtsModelId =
        if (id?.startsWith("supertonic-3-") == true) TtsModelId.SUPERTONIC_3 else TtsModelId.HOLOS_FP32

    private fun voiceChoiceError(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun saveServerVoices(server: ReaderServerSettings, endpoint: ReaderServerSettings.Endpoint, ids: List<String>) {
        val plan = server.remotePlanFor(ids)
        if (plan != null && !server.canChooseVoiceWithFlashSr(endpoint, plan)) {
            voiceChoiceError(tr("Вимкніть FlashSR у налаштуваннях озвучки, щоб вибрати цей голос.",
                "Turn off FlashSR in narration settings to select this voice."))
            return
        }
        if (plan != null && server.remoteVoicePlan(endpoint) == plan) {
            if (plan.isSingle) {
                stopPreview()
                voicePage.visibility = View.GONE
                playerPageScroll.visibility = View.VISIBLE
            }
            return
        }
        if (plan == null || !server.chooseRemoteVoicePlan(endpoint, plan)) {
            voiceChoiceError(tr("Виберіть сумісні голоси або перевірте сервер у налаштуваннях.",
                "Choose compatible voices or check the server in Settings."))
            return
        }
        stopPreview()
        if (plan.isSingle) editingRole = VoiceRole.NARRATOR
        refreshServerControls()
        styleAdaptiveCard(UiTheme.readerPalette(prefs))
        renderVoiceList()
        callbacks.onVoiceSelected(ids.first())
    }

    private val privateVoiceUi by lazy {
        ReaderPrivateVoiceUi(activity, prefs, callbacks::onPickPrivateVoiceSample) { enrolledVoiceId ->
            refreshServerControls()
            if (enrolledVoiceId != null && voiceFilter != "ALL") {
                voiceFilter = "ALL"
                styleVoiceFilterTabs(UiTheme.readerPalette(prefs))
            }
            if (voicePage.visibility == View.VISIBLE) {
                styleAdaptiveCard(UiTheme.readerPalette(prefs))
                renderVoiceList()
                if (enrolledVoiceId != null) {
                    val row = previewRowViews[enrolledVoiceId]?.first
                    row?.post {
                        row.requestFocus()
                        row.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
                        row.announceForAccessibility(privateVoiceName(enrolledVoiceId))
                    }
                }
            }
        }
    }

    fun onPrivateVoiceSample(uri: android.net.Uri?) = privateVoiceUi.picked(uri)
    fun savePendingPrivateVoicePickerState(): String? = privateVoiceUi.savePendingPickerState()

    fun restorePendingPrivateVoicePickerState(raw: String?) = privateVoiceUi.restorePendingPickerState(raw)


    fun cancelPrivateVoiceTransfer() = privateVoiceUi.close()

    private fun privateVoiceName(id: String): String = tr("Власний голос ${id.takeLast(8)}", "My voice ${id.takeLast(8)}")

    private fun renderVoiceList() {
        voiceListContainer.removeAllViews()
        previewRowViews.clear()
        val p = UiTheme.readerPalette(prefs)

        val server = ReaderServerSettings(activity)
        val remote = server.forNarration()
        val overview = remote?.let { server.overview() }
        val remoteCatalog = overview?.voiceCatalog
        val remotePlan = remote?.let(server::remoteVoicePlan)
        val remoteVoices = remoteCatalog?.voices?.map { it.id }.orEmpty()
            .ifEmpty { listOfNotNull(overview?.voice?.name) }
        val downloaded = if (remote == null) AdaptiveVoicePlan.playableLocalModels(activity, prefs)
            else remoteVoices.map(::serverVoiceModel).distinct()
        val defaultModel = if (remote == null) pickerDefaultModel(downloaded)
            else serverVoiceModel(remotePlan?.voiceIds?.get(editingRole.ordinal) ?: overview?.voice?.name)
        val model = pickerModel?.takeIf { it in downloaded } ?: defaultModel
        voiceModelRow.removeAllViews()
        voiceModelRow.visibility = if (downloaded.size > 1) View.VISIBLE else View.GONE
        if (downloaded.size > 1) {
            for ((index, option) in downloaded.withIndex()) {
                val selectedModel = model == option
                val tab = TextView(activity).apply {
                    text = modelShortName(option)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(d(4), d(9), d(4), d(9))
                    setTextColor(if (selectedModel) onAccentColor(p.accentBlue) else p.primaryText)
                    setTypeface(null, if (selectedModel) Typeface.BOLD else Typeface.NORMAL)
                    background = UiTheme.rounded(if (selectedModel) p.accentBlue else p.cardBg, d(12).toFloat())
                    isSelected = selectedModel
                    setOnClickListener {
                        if (option != model) {
                            stopPreview()
                            pickerModel = option
                            renderVoiceList()
                            voiceListScroll.scrollTo(0, 0)
                        }
                    }
                }
                voiceModelRow.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (index != 0) leftMargin = d(6)
                })
            }
        }

        val importBtn = TextView(activity).apply {
            text = tr("+ Імпортувати клонований голос (.pt / .npy / .bin)", "+ Import Cloned Voice (.pt / .npy / .bin)")
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(p.accentBlue)
            background = UiTheme.rounded(p.cardBg, d(12).toFloat(), p.accentBlue, 2)
            setPadding(d(12), d(10), d(12), d(10))
            setOnClickListener { callbacks.onImportCustomVoice(pickerModel ?: pickerDefaultModel(AdaptiveVoicePlan.playableLocalModels(activity, prefs)), prefs.adaptiveVoicesEnabled, editingRole) }
        }
        val supportsCustom = remote == null && TtsModelCatalog.byId(model).supportsCustomVoices
        if (supportsCustom) {
            voiceListContainer.addView(importBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
        }
        if (remote != null && overview?.voiceEnrollment != null && model == TtsModelId.HOLOS_FP32) {
            val capability = overview.voiceEnrollment
            importBtn.text = tr("Додати власний голос із WAV", "Add my voice from WAV")
            importBtn.setOnClickListener { privateVoiceUi.pick(remote, capability) }
            voiceListContainer.addView(importBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
        }
        val customVoices = if (supportsCustom) CustomVoiceLoader.listCustomVoices(HolosEngineHolder.getCustomVoicesDir(activity)) else emptyList()
        val presetVoices = if (remote != null) remoteVoices.filter { serverVoiceModel(it) == model } else if (downloaded.isEmpty()) emptyList()
        else HolosEngineHolder.peekVoicesOrEmpty(model).ifEmpty { HolosVoiceCatalog.defaultVoicesFor(model) }
        val voices = customVoices + presetVoices
        if (voices.isEmpty()) {
            voiceListContainer.addView(TextView(activity).apply {
                text = if (remote != null) tr("Сервер ще не надав список голосів. Перевірте підключення.",
                    "The server has not supplied a voice list. Check the connection.")
                else tr("Модель HolosTTS ще не завантажена. Завантажте її на головному екрані.",
                    "HolosTTS model is not downloaded yet. Download it from the home screen.")
                setTextColor(p.secondaryText)
                setPadding(d(8), d(16), d(8), d(16))
            })
            return
        }

        val filtered = if (remote == null) HolosVoiceCatalog.sortAndFilter(voices, voiceFilter) else {
            val privateVoices = voices.filter(::isPrivateServerVoice)
            val byName = voices.filterNot(::isPrivateServerVoice).associateBy(::localVoiceName)
            privateVoices.takeIf { voiceFilter == "ALL" }.orEmpty() +
                HolosVoiceCatalog.sortAndFilter(byName.keys.toList(), voiceFilter).mapNotNull(byName::get)
        }
        if (previewingVoice != null && previewingVoice !in filtered) {
            stopPreview()
        }
        val adaptiveEnabled = if (remote == null) prefs.adaptiveVoicesEnabled else remotePlan?.isSingle == false
        val activeRole = if (adaptiveEnabled) editingRole else VoiceRole.NARRATOR
        val assigned = if (prefs.adaptiveVoicesEnabled) prefs.roleModel(activeRole)?.takeIf { it in downloaded } else null
        val currentForRole = when {
            remote != null -> remotePlan?.voiceIds?.get(activeRole.ordinal)
                ?: overview?.voice?.name?.takeUnless { server.adaptiveVoiceWasRequested(remote) }
            assigned == model -> prefs.roleVoice(activeRole)
            assigned == null && model == defaultModel -> AdaptiveVoiceRouter.resolveVoice(activeRole, prefs, presetVoices)
            else -> null
        }

        for (voice in filtered) {
            val isPreviewing = voice == previewingVoice
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (isPreviewing) {
                    UiTheme.rounded(p.cardBg, d(14).toFloat(), p.accentBlue, d(2))
                } else {
                    UiTheme.rounded(p.cardBg, d(14).toFloat())
                }
                setPadding(d(12), d(10), d(14), d(10))
                setOnClickListener {
                    if (remote == null) onVoiceRowClicked(model, voice, activeRole)
                    else if (remoteCatalog == null) {
                        if (server.chooseSingleVoice(remote)) refreshServerControls()
                    } else {
                        val ids = if (!adaptiveEnabled || remotePlan == null) List(3) { voice }
                            else remotePlan.voiceIds.toMutableList().apply { this[activeRole.ordinal] = voice }
                        if (adaptiveEnabled && ids.distinct().size < 2) {
                            voiceChoiceError(tr("Для адаптивної озвучки виберіть щонайменше два голоси.",
                                "Assign at least two different voices for adaptive narration."))
                            return@setOnClickListener
                        }
                        saveServerVoices(server, remote, ids)
                    }
                }
            }

            val previewBtn = ImageView(activity).apply {
                setImageResource(if (isPreviewing) R.drawable.ic_stop else R.drawable.ic_play)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(d(9), d(9), d(9), d(9))
                background = UiTheme.circle(if (isPreviewing) p.accentBlue else p.inlineHighlightBg)
                setColorFilter(if (isPreviewing) onAccentColor(p.accentBlue) else p.primaryText)
                isFocusable = true
                val voiceLabel = if (isPrivateServerVoice(voice)) privateVoiceName(voice)
                    else HolosVoiceCatalog.info(if (remote == null) voice else localVoiceName(voice)).displayName
                contentDescription = if (isPreviewing) tr("Зупинити прослуховування: $voiceLabel", "Stop preview: $voiceLabel")
                    else tr("Прослухати голос: $voiceLabel", "Preview voice: $voiceLabel")
                setOnClickListener { toggleVoicePreview(model, voice, remote) }
            }
            previewRowViews[voice] = row to previewBtn

            val infoCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(d(12), 0, d(8), 0)
                val vInfo = HolosVoiceCatalog.info(if (remote == null) voice else localVoiceName(voice))
                addView(TextView(activity).apply {
                    text = if (isPrivateServerVoice(voice)) privateVoiceName(voice) else vInfo.displayName
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(p.primaryText)
                })
                addView(TextView(activity).apply {
                    val en = AppStrings.isEnglish(activity)
                    val rateLabel = when {
                        remote != null -> {
                            fun fmtKhz(hz: Int): String = if (hz % 1000 == 0) "${hz / 1000}" else String.format(java.util.Locale.US, "%.1f", hz / 1000f)
                            val nativeRate = remoteCatalog?.voices?.firstOrNull { it.id == voice }?.liveRate
                                ?: if (model == TtsModelId.SUPERTONIC_3) 44100 else (overview?.voice?.sampleRate ?: 24000)
                            val flashSrEnabledForVoice = server.flashSrFor(remote) != null &&
                                (voice in server.remoteVoicePlan(remote)?.voiceIds.orEmpty() || model == TtsModelId.HOLOS_FP32)
                            val dataSaverOpus = server.liveTransportPolicy() == com.holos.reader.remote.LiveTransportPolicy.DATA_SAVER
                            val outputRate = when {
                                flashSrEnabledForVoice -> server.flashSrFor(remote)?.combinedPlan?.liveRate ?: 48000
                                dataSaverOpus -> 48000
                                else -> nativeRate
                            }
                            when {
                                flashSrEnabledForVoice && outputRate != nativeRate ->
                                    tr("${fmtKhz(nativeRate)} → ${fmtKhz(outputRate)} кГц (FlashSR)", "${fmtKhz(nativeRate)} → ${fmtKhz(outputRate)} kHz (FlashSR)")
                                outputRate != nativeRate ->
                                    tr("${fmtKhz(nativeRate)} кГц · вихід ${fmtKhz(outputRate)} кГц", "${fmtKhz(nativeRate)} kHz · ${fmtKhz(outputRate)} kHz output")
                                else ->
                                    tr("${fmtKhz(nativeRate)} кГц", "${fmtKhz(nativeRate)} kHz")
                            }
                        }
                        model == TtsModelId.SUPERTONIC_3 -> tr("44,1 кГц офлайн", "44.1 kHz offline")
                        prefs.flashSrEnabled && com.holos.reader.tts.OnnxAddonManager.isAddonReady(activity, com.holos.reader.tts.OnnxAddonId.FLASH_SR) -> tr("48 кГц (FlashSR)", "48 kHz (FlashSR)")
                        else -> tr("24 кГц офлайн", "24 kHz offline")
                    }
                    text = if (isPrivateServerVoice(voice)) {
                        tr("Власний голос на сервері · $rateLabel", "Private server voice · $rateLabel")
                    } else if (voice.startsWith(CustomVoiceLoader.CUSTOM_PREFIX)) {
                        tr("Клонований голос (.pt/.npy · $rateLabel)", "Cloned voice (.pt/.npy · $rateLabel)")
                    } else {
                        "${vInfo.gender.label(en)} · ${vInfo.timbre(en)} · $rateLabel"
                    }
                    textSize = 12f
                    setTextColor(p.secondaryText)
                })
            }

            val checkIv = ImageView(activity).apply {
                setImageResource(R.drawable.ic_check)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setColorFilter(p.accentBlue)
                visibility = if (voice == currentForRole) View.VISIBLE else View.INVISIBLE
            }

            row.isSelected = voice == currentForRole
            row.addView(previewBtn, LinearLayout.LayoutParams(d(36), d(36)))
            row.addView(infoCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(checkIv, LinearLayout.LayoutParams(d(22), d(22)))
            if (remote != null && overview?.voiceEnrollment != null && isPrivateServerVoice(voice)) {
                row.addView(ImageView(activity).apply {
                    setImageResource(android.R.drawable.ic_menu_delete)
                    setColorFilter(p.secondaryText)
                    setPadding(d(12), d(12), d(12), d(12))
                    contentDescription = tr("Видалити ${privateVoiceName(voice)}", "Delete ${privateVoiceName(voice)}")
                    setOnClickListener {
                        privateVoiceUi.delete(remote, voice, privateVoiceName(voice), voice in remotePlan?.voiceIds.orEmpty())
                    }
                }, LinearLayout.LayoutParams(d(48), d(48)))
            }

            voiceListContainer.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = d(8)
            })
        }
    }

    private fun onVoiceRowClicked(model: TtsModelId, voice: String, role: VoiceRole) {
        val unchanged = if (prefs.adaptiveVoicesEnabled) {
            prefs.roleModel(role) == model && prefs.roleVoice(role) == voice
        } else {
            prefs.selectedTtsModelId == model && prefs.selectedVoice == voice
        }
        if (unchanged) {
            if (!prefs.adaptiveVoicesEnabled) {
                stopPreview()
                voicePage.visibility = View.GONE
                playerPageScroll.visibility = View.VISIBLE
            }
            return
        }
        if (prefs.adaptiveVoicesEnabled) prefs.assignRoleVoice(role, model, voice)
        else prefs.assignNarratorVoice(model, voice)
        callbacks.onVoiceSelected(voice)
        voiceValTv.text = HolosVoiceCatalog.displayName(displayedNarratorVoice()).take(16)

        if (prefs.adaptiveVoicesEnabled) {
            styleAdaptiveCard(UiTheme.readerPalette(prefs))
            renderVoiceList()
            Toast.makeText(
                activity,
                "${role.label(AppStrings.isEnglish(activity))}: ${HolosVoiceCatalog.displayName(voice)}",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            stopPreview()
            voicePage.visibility = View.GONE
            playerPageScroll.visibility = View.VISIBLE
        }
    }

    private fun updatePreviewVisuals() {
        val p = UiTheme.readerPalette(prefs)
        val active = previewingVoice
        for ((voice, pair) in previewRowViews) {
            val (row, btn) = pair
            val playing = voice == active
            row.background = if (playing) {
                UiTheme.rounded(p.cardBg, d(14).toFloat(), p.accentBlue, d(2))
            } else {
                UiTheme.rounded(p.cardBg, d(14).toFloat())
            }
            btn.setImageResource(if (playing) R.drawable.ic_stop else R.drawable.ic_play)
            btn.background = UiTheme.circle(if (playing) p.accentBlue else p.inlineHighlightBg)
            btn.setColorFilter(if (playing) onAccentColor(p.accentBlue) else p.primaryText)
            val voiceLabel = if (isPrivateServerVoice(voice)) privateVoiceName(voice)
                else HolosVoiceCatalog.info(localVoiceName(voice)).displayName
            btn.contentDescription = if (playing) tr("Зупинити прослуховування: $voiceLabel", "Stop preview: $voiceLabel")
                else tr("Прослухати голос: $voiceLabel", "Preview voice: $voiceLabel")
        }
    }

    private fun stopPreview() {
        voicePreview?.let(internalPreviewAudio::cancel)
    }

    private fun clearVoicePreview(request: PreviewAudioRequests.Request) {
        if (voicePreview !== request) return
        voicePreview = null
        previewingVoice = null
        previewEffectiveTransport = null
        updatePreviewVisuals()
        if (::voiceSubTv.isInitialized) {
            lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
        }
    }

    private fun playVoicePreview(request: PreviewAudioRequests.Request, outputRate: Int,
                                 produce: ((FloatArray) -> Unit) -> Unit) {
        val minBuf = AudioTrack.getMinBufferSize(
            outputRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        ).coerceAtLeast(outputRate * 4 / 4)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(outputRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf, outputRate * 4))
            .build()
        var totalFramesWritten = 0L
        try {
            // Start before writing so a full Supertonic chunk can drain.
            if (!request.startAudio(track::play) { runCatching { track.pause(); track.flush() } }) return
            fun writeChunkSafe(samples: FloatArray) {
                var off = 0
                while (off < samples.size && !request.cancelled.get()) {
                    val slice = minOf(4096, samples.size - off)
                    val written = track.write(samples, off, slice, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        if (request.cancelled.get()) return
                        internalPreviewAudio.cancel(request)
                        throw java.io.IOException(
                            tr("Помилка аудіовиходу ($written)", "Audio output error ($written)")
                        )
                    }
                    if (written == 0) {
                        Thread.sleep(10)
                    } else {
                        off += written
                        totalFramesWritten += written.toLong()
                    }
                }
            }

            produce(::writeChunkSafe)

            // Drain buffered audio to the final frame so speech NEVER cuts off mid-sentence
            if (!request.cancelled.get() && totalFramesWritten > 0L) {
                val tailPad = FloatArray((outputRate * 80) / 1000)
                writeChunkSafe(tailPad)
                val startDrainMs = android.os.SystemClock.elapsedRealtime()
                val maxWaitMs = ((totalFramesWritten * 1000L) / outputRate).coerceAtLeast(1000L) + 2500L
                while (!request.cancelled.get()) {
                    val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    if (played >= totalFramesWritten) break
                    if (android.os.SystemClock.elapsedRealtime() - startDrainMs > maxWaitMs) break
                    Thread.sleep(25)
                }
            }
            try {
                if (request.cancelled.get()) {
                    track.pause()
                    track.flush()
                } else {
                    track.stop()
                }
            } catch (_: Exception) {}
        } finally {
            request.releaseAudio { runCatching { track.release() } }
        }
    }

    internal fun toggleVoicePreview(
        model: TtsModelId,
        voice: String,
        endpoint: ReaderServerSettings.Endpoint? = null,
        allowMeteredPcmFallbackOnce: Boolean = false,
    ) {
        if (!allowMeteredPcmFallbackOnce && previewingVoice == voice) {
            stopPreview()
            return
        }
        val previewTransport = java.util.concurrent.atomic.AtomicReference<ReaderRequestCancellation?>()
        val request = internalPreviewAudio.begin { stopped ->
            previewTransport.getAndSet(null)?.disconnect()
            activity.runOnUiThread { clearVoicePreview(stopped) }
        }
        voicePreview = request
        if (request.cancelled.get()) {
            clearVoicePreview(request)
            return
        }
        previewingVoice = voice
        updatePreviewVisuals()

        val sampleText = if (prefs.adaptiveVoicesEnabled) {
            editingRole.previewTextUk
        } else {
            VoiceRole.NARRATOR.previewTextUk
        }

        var selectedRateForConsent = 24000
        previewWorker.execute {
            try {
                if (request.cancelled.get()) return@execute
                if (endpoint != null) {
                    val server = ReaderServerSettings(activity)
                    val api = ReaderApiV1(endpoint.origin, endpoint.token, activity.applicationContext, endpoint.confirmedPlainLan)
                    val cancel = ReaderRequestCancellation { request.cancelled.get() }
                    previewTransport.set(cancel)
                    val caps = api.discover(cancel)
                    val previewPolicy = server.liveTransportPolicy()
                    val (plan, flash) = resolveRemotePreviewPlan(
                        caps = caps,
                        voice = voice,
                        flashRequested = server.flashSrWasRequested(endpoint),
                        liveTransportPolicy = previewPolicy,
                        activePlan = server.remoteVoicePlan(endpoint),
                    )
                    val selectedRate = if (flash != null) 48000 else plan?.liveRate ?: caps.live.sampleRate
                    selectedRateForConsent = selectedRate
                    val stressifier = HolosEngineHolder.getRemoteStressifier(activity, HolosEngineHolder.getRemotePronunciations(activity))
                    playVoicePreview(request, selectedRate) { emit ->
                        api.streamBlock(
                            caps,
                            (editingRole.takeIf { server.remoteVoicePlan(endpoint)?.isSingle == false }
                                ?: VoiceRole.NARRATOR).previewTextUk,
                            prefs.speechSpeed,
                            cancel,
                            stressifier::stressify,
                            { !request.cancelled.get() },
                            { server.isAllowed(endpoint) && !request.cancelled.get() },
                            adaptivePlan = plan.takeIf { flash == null },
                            flashSr = flash,
                            liveTransportPolicy = server.liveTransportPolicy(),
                            allowMeteredPcmFallback = allowMeteredPcmFallbackOnce,
                            onEffectiveTransport = { transport ->
                                activity.runOnUiThread {
                                    if (voicePreview === request && !request.cancelled.get()) {
                                        previewEffectiveTransport = transport
                                        if (::voiceSubTv.isInitialized) {
                                            lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
                                        }
                                    }
                                }
                            },
                            onPcm = emit,
                        )
                    }
                    return@execute
                }
                val lease = HolosEngineHolder.acquireEngineLease(activity, model) ?: run {
                    activity.runOnUiThread {
                        if (voicePreview === request && !request.cancelled.get()) {
                            Toast.makeText(activity, tr("Спочатку завантажте модель HolosTTS", "Download a HolosTTS model first"), Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@execute
                }
                lease.use { activeLease ->
                val engine = activeLease.engine
                val stressifier = HolosEngineHolder.getStressifier(activity)
                val flashSrLease = if (engine is HolosTtsEngine.Holos) HolosEngineHolder.acquireFlashSrLease(activity) else null
                try {
                val flashSr = flashSrLease?.engine
                val outputRate = if (flashSr != null) FlashSrOnnx.OUTPUT_RATE else engine.sampleRate
                playVoicePreview(request, outputRate) { writeChunk ->
                    HolosSafeSynthesizer.synthesizeParagraphStreaming(
                        engine = engine,
                        stressifier = stressifier,
                        rawParagraph = sampleText,
                        voice = voice,
                        speed = prefs.speechSpeed,
                        cancelled = request.cancelled,
                        customVoicesDir = HolosEngineHolder.getCustomVoicesDir(activity),
                        supertonicEnglishPronunciation = prefs.supertonicEnglishPronunciation,
                        supertonicSteps = prefs.supertonicSteps,
                        flashSr = flashSr,
                    ) { chunk ->
                        writeChunk(chunk)
                    }

                }
                } finally {
                    flashSrLease?.close()
                }
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    if (voicePreview === request && !request.cancelled.get()) {
                        if (t is ReaderApiException && t.problem == ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED && endpoint != null) {
                            activePreviewPcmConsentDialog?.dismiss()
                            val khz = if (selectedRateForConsent % 1000 == 0) "${selectedRateForConsent / 1000} kHz" else "$selectedRateForConsent Hz"
                            val dialog = UiTheme.dialogBuilder(activity, prefs.effectiveReaderTheme)
                                .setTitle(tr("Економія трафіку: резервний PCM", "Data saver: PCM fallback"))
                                .setMessage(
                                    tr(
                                        "Сервер або голос «$voice» не підтримує Ogg Opus. Прослуховування прев’ю у лімітованій мережі використає нестиснений PCM16 ($khz). Дозволити PCM16 для цього прев’ю?",
                                        "The server or voice \"$voice\" does not support Ogg Opus. Previewing on this metered network will stream uncompressed PCM16 ($khz). Allow PCM16 for this preview?",
                                    ),
                                )
                                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                                .setPositiveButton(tr("Використати PCM разово", "Use PCM once")) { _, _ ->
                                    toggleVoicePreview(model, voice, endpoint, allowMeteredPcmFallbackOnce = true)
                                }
                                .show()
                            dialog.setOnDismissListener {
                                if (activePreviewPcmConsentDialog === dialog) activePreviewPcmConsentDialog = null
                            }
                            activePreviewPcmConsentDialog = dialog
                        } else {
                            val msg = formatVoicePreviewError(t, ::tr)
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                internalPreviewAudio.finish(request)
                activity.runOnUiThread { clearVoicePreview(request) }
            }
        }
    }

    private fun getChapterWavFile(blocks: List<com.holos.reader.epub.ReaderBlock> = callbacks.getCurrentBlocks()): File =
        TtsPlaybackController.offlineChapterFile(activity, callbacks.getBookId(), callbacks.getChapterIndex(), prefs, blocks)

    private fun preRenderChapterOffline() {
        val activeRemote = RemoteSaveService.status?.takeIf { it.running }
        if (activeRemote != null) {
            if (RemoteSaveService.cancelActive(activeRemote.operationId)) {
                offlineSubTv.text = tr("Зупинка генерації…", "Stopping generation…")
                Toast.makeText(activity, tr("Генерацію офлайн-аудіо зупинено", "Offline audio generation stopped"), Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (offlineRendering.get()) {
            offlineRenderCancel.set(true)
            val currentOp = activeLocalSave?.copy(stopping = true)
            activeLocalSave = currentOp
            if (currentOp != null) {
                applyLocalSaveRunningUi(currentOp)
            } else {
                offlineSubTv.text = tr("Зупинка генерації…", "Stopping generation…")
            }
            Toast.makeText(activity, tr("Генерацію офлайн-аудіо зупинено", "Offline audio generation stopped"), Toast.LENGTH_SHORT).show()
            return
        }
        val server = ReaderServerSettings(activity)
        val remote = server.forNarration()
        if (remote != null) {
            if (server.hasPreparedBlockNarrationConflict(remote)) {
                showNarrationSettingsRecovery(activity, prefs.effectiveReaderTheme, tr(
                    "Параметри дикції несумісні з поблочними «Динамічними емоціями». Вимкніть один із цих режимів перед збереженням.",
                    "Narration controls cannot be used with prepared-block Dynamic Emotions. Turn off either option before saving.",
                ))
                return
            }
            if (server.needsExplicitSingleVoice(remote)) {
                openVoicePage()
                return
            }
            if (server.needsFlashSrChoice(remote) || server.needsContextualStressChoice(remote) ||
                server.needsEmotionChoice(remote) || server.needsNarrationControlsChoice(remote)) {
                voiceChoiceError(tr("Перевірте модулі озвучення в налаштуваннях.", "Review narration add-ons in Settings."))
                return
            }
            val bookId = callbacks.getBookId()
            val chapter = callbacks.getChapterIndex()
            val blocks = callbacks.getCurrentBlocks().toList()
            val speed = prefs.speechSpeed
            val adaptivePlan = server.remoteVoicePlan(remote)
            val flashSr = server.flashSrFor(remote)
            val emotion = server.emotionFor(remote)
            val contextualStress = server.contextualStressFor(remote)
            val narrationControl = server.narrationControlFor(remote)
            val singleVoiceProfile = if (adaptivePlan == null && flashSr == null) {
                server.verifiedSingleVoiceProfile(remote)
            } else null
            val primary = server.overview()?.voice?.name
            if (server.isAllowed(remote)) {
                val saveTitle = com.holos.reader.tts.ReaderNarrationOwnerPolicy.formatSaveChapterTitle(
                    bookTitle = committedBookTitle.ifBlank { titleTv.text?.toString().orEmpty() },
                    chapterTitle = committedChapterTitle.ifBlank { chapterTv.text?.toString().orEmpty() },
                    fallback = tr("Збереження аудіо розділу", "Saving chapter audio"),
                )
                RemoteSaveService.start(
                    context = activity,
                    request = RemoteSaveService.Request(
                        bookId = bookId,
                        chapterIndex = chapter,
                        title = saveTitle,
                        blocks = blocks,
                        speed = speed,
                        endpoint = remote,
                        adaptivePlan = adaptivePlan,
                        flashSr = flashSr,
                        emotion = emotion,
                        primary = primary,
                        contextualStress = contextualStress,
                        narrationControl = narrationControl,
                        singleVoiceProfile = singleVoiceProfile,
                    ),
                    permissionHost = activity,
                )
            }
            return
        }
        val allBlocks = callbacks.getCurrentBlocks()
        val spokenSet = com.holos.reader.tts.NarrationPlan.spokenBlockIds(allBlocks).toHashSet()
        val blocks = allBlocks.filter { it.index in spokenSet }
        if (blocks.isEmpty()) return
        val renderBookId = callbacks.getBookId()
        val renderChapterIdx = callbacks.getChapterIndex()
        val renderSpeed = prefs.speechSpeed
        val renderBookLanguage = callbacks.getBookLanguage()
        val renderContentDigest = AudioCacheRecipe.chapterContentDigest(allBlocks)
        val renderBookDigest = runCatching {
            com.holos.reader.epub.BookDatabase(activity).use { it.getBook(renderBookId)?.contentSha256 }
        }.getOrNull()
        val opId = localSaveOpSeq.incrementAndGet()
        val initialOp = LocalSaveOperation(
            operationId = opId,
            bookId = renderBookId,
            chapterIndex = renderChapterIdx,
            chapterLabel = chapterTv.text?.toString()?.trim().orEmpty(),
            speed = renderSpeed,
            totalBlocks = blocks.size,
        )
        offlineRenderCancel.set(false)
        activeLocalSave = initialOp
        offlineRendering.set(true)
        applyLocalSaveRunningUi(initialOp)

        previewWorker.execute {
            var completedPublished = false
            var completedCancelled = false
            var completedError: String? = null
            try {
            val lease = HolosEngineHolder.acquireEngineLease(activity)
            if (lease == null) {
                completedError = AppStrings.t(activity, "Спочатку завантажте модель TTS", "Download a TTS model first")
                return@execute
            }
            lease.use { activeLease ->
            val engine = activeLease.engine
            val voicePlan = AdaptiveVoicePlan.capture(activity, prefs)
            AdaptiveEngineSet.acquire(activity, engine, voicePlan).use { roleEngines ->
            val flashSrLease = if (roleEngines.hasHolos) HolosEngineHolder.acquireFlashSrLease(activity) else null
            val emotionLease = HolosEngineHolder.acquireEmotionLease(activity)
            val flashSr = flashSrLease?.engine
            val emotionClassifier = emotionLease?.engine
            fun classifyForSave(text: String) = try {
                emotionClassifier?.classify(text)
            } catch (error: Exception) {
                throw IllegalStateException(tr(
                    "Не вдалося застосувати емоційний темп. Повторіть або вимкніть його перед збереженням.",
                    "Emotion Pacing failed. Retry or turn it off before saving.",
                ), error)
            }
            val outputRate = roleEngines.outputRate(flashSr != null)
            val stressifier = HolosEngineHolder.getStressifier(activity)
            val snapshot = TtsPlaybackController.resolveOfflineSnapshot(
                context = activity,
                prefs = prefs,
                effectiveModelOverride = engine.modelId,
                voicePlan = voicePlan,
                runtimeRevisionOverride = roleEngines.runtimeRevision,
                flashSrActiveOverride = flashSr != null,
                emotionActiveOverride = emotionClassifier != null,
                contextualStressActiveOverride = prefs.contextualStressEnabled && com.holos.reader.tts.OnnxAddonManager.isAddonReady(activity, com.holos.reader.tts.OnnxAddonId.CONTEXTUAL_STRESS),
            )
            val chapterRecipe = if (renderContentDigest.isNotEmpty()) {
                snapshot.recipe.copy(chapterContentDigest = renderContentDigest)
            } else {
                snapshot.recipe
            }
            val outFile = TtsPlaybackController.offlineChapterFile(activity, renderBookId, renderChapterIdx, chapterRecipe)
            val defaultVoice = roleEngines.route(VoiceRole.NARRATOR).voice
            val cacheLease = com.holos.reader.tts.OfflineStorageManager.acquireWrite(outFile)
            if (cacheLease == null) {
                emotionLease?.close()
                flashSrLease?.close()
                activity.runOnUiThread {
                    offlineSubTv.text = AppStrings.t(activity, "Офлайн-аудіо вже використовується", "Offline audio is already in use")
                    offlineBadgeTv.text = AppStrings.t(activity, "Офлайн ›", "Offline ›")
                    offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
                }
                return@execute
            }
            val tmp = File(outFile.path + ".part")
            var totalPcmBytes = 0L
            try {
                val blockIndices = ArrayList<TtsPlaybackController.OfflineBlockIndex>(blocks.size)
                RandomAccessFile(tmp, "rw").use { raf ->
                    raf.setLength(0)
                    raf.write(ByteArray(44))
                    val writeFloats: (FloatArray) -> Unit = { floats ->
                        val buf = ByteArray(floats.size * 2)
                        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                        for (f in floats) bb.putShort((f.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                        raf.write(buf)
                        totalPcmBytes += buf.size
                    }
                    val paraPause = FloatArray((outputRate * 260) / 1000)
                    for ((i, b) in blocks.withIndex()) {
                        if (offlineRenderCancel.get()) break
                        val startSample = totalPcmBytes / 2L
                        if (snapshot.adaptiveVoicesEnabled) {
                            val segments = AdaptiveVoiceRouter.segmentParagraphWithSpans(b.text, b.langSpans)
                                .filter { it.text.any(Char::isLetterOrDigit) }
                            val rolePause = FloatArray((outputRate * com.holos.reader.tts.LiveProducerLoop.ROLE_SWITCH_PAUSE_MS) / 1000)
                            for ((segIdx, seg) in segments.withIndex()) {
                                if (offlineRenderCancel.get()) break
                                val route = roleEngines.route(seg.role)
                                HolosSafeSynthesizer.synthesizeParagraphStreaming(
                                    engine = route.engine,
                                    stressifier = stressifier,
                                    rawParagraph = seg.text,
                                    voice = route.voice,
                                    speed = snapshot.speechSpeed,
                                    cancelled = offlineRenderCancel,
                                    customVoicesDir = HolosEngineHolder.getCustomVoicesDir(activity),
                                    supertonicEnglishPronunciation = snapshot.supertonicEnglishPronunciation,
                                    supertonicSteps = snapshot.supertonicSteps,
                                    flashSr = flashSr,
                                    readyEmotion = classifyForSave(seg.text),
                                    blockLang = b.lang,
                                    inlineLangSpans = seg.langSpans,
                                    bookLang = renderBookLanguage,
                                ) { chunk ->
                                    writeFloats(roleEngines.toOutput(chunk, route, flashSr != null, outputRate))
                                }
                                if (segIdx < segments.lastIndex && !offlineRenderCancel.get()) {
                                    writeFloats(rolePause)
                                }
                            }
                        } else {
                            HolosSafeSynthesizer.synthesizeParagraphStreaming(
                                engine = engine,
                                stressifier = stressifier,
                                rawParagraph = b.text,
                                voice = defaultVoice,
                                speed = snapshot.speechSpeed,
                                cancelled = offlineRenderCancel,
                                customVoicesDir = HolosEngineHolder.getCustomVoicesDir(activity),
                                supertonicEnglishPronunciation = snapshot.supertonicEnglishPronunciation,
                                supertonicSteps = snapshot.supertonicSteps,
                                flashSr = flashSr,
                                readyEmotion = classifyForSave(b.text),
                                blockLang = b.lang,
                                inlineLangSpans = b.langSpans,
                                bookLang = renderBookLanguage,
                                onChunk = writeFloats,
                            )
                        }
                        val speechSamples = (totalPcmBytes / 2L) - startSample
                        if (speechSamples > 0L) {
                            blockIndices.add(TtsPlaybackController.OfflineBlockIndex(b.index, startSample, speechSamples))
                            writeFloats(paraPause)
                        }
                        if (i % 4 == 0 || i == blocks.lastIndex) {
                            val updatedOp = activeLocalSave
                                ?.takeIf { it.operationId == opId }
                                ?.copy(completedBlocks = i + 1)
                            if (updatedOp != null) {
                                activeLocalSave = updatedOp
                                activity.runOnUiThread {
                                    if (offlineRendering.get() && activeLocalSave?.operationId == opId) {
                                        applyLocalSaveRunningUi(updatedOp)
                                    }
                                }
                            }
                        }
                    }
                    raf.seek(0)
                    raf.write(buildWavHeader(totalPcmBytes.toInt(), outputRate))
                    raf.fd.sync()
                }
                if (!offlineRenderCancel.get() && totalPcmBytes > 0L) {
                    completedPublished = OfflineAudioCache.publishAtomically(
                        tmpWav = tmp,
                        entries = blockIndices.map { OfflineAudioCache.BlockEntry(it.blockIndex, it.startSample, it.speechSamples) },
                        sampleRate = outputRate,
                        dataBytes = totalPcmBytes,
                        targetWav = outFile,
                        contentDigest = renderContentDigest.takeIf { it.isNotEmpty() },
                        baseRecipeHex = snapshot.recipe.cacheKeyHex(),
                        publishEligibility = {
                            if (offlineRenderCancel.get()) {
                                false
                            } else if (renderBookDigest.isNullOrBlank()) {
                                true
                            } else {
                                runCatching {
                                    com.holos.reader.epub.BookDatabase(activity).use {
                                        it.getBook(renderBookId)?.contentSha256
                                    }
                                }.getOrNull() == renderBookDigest
                            }
                        },
                    )
                    if (!completedPublished && offlineRenderCancel.get()) {
                        completedCancelled = true
                    }
                } else {
                    tmp.delete()
                    completedCancelled = true
                }
            } catch (e: Exception) {
                tmp.delete()
                completedError = tr("Помилка: ${e.message}", "Error: ${e.message}")
            } finally {
                cacheLease.close()
                emotionLease?.close()
                flashSrLease?.close()
            }
            }
            }
            } catch (e: Exception) {
                completedError = AppStrings.t(activity, "Помилка: ${e.message}", "Error: ${e.message}")
            } finally {
                if (activeLocalSave?.operationId == opId) {
                    activeLocalSave = null
                }
                offlineRendering.set(false)
                val finalOp = initialOp
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    offlineLookup.invalidate()
                    val visibleRemote = ReaderServerSettings(activity).forNarration() != null
                    val matchesVisible = shouldApplyLocalSaveCompletionToVisible(
                        op = finalOp,
                        latestOperationId = localSaveOpSeq.get(),
                        visibleBookId = callbacks.getBookId(),
                        visibleChapterIndex = callbacks.getChapterIndex(),
                        visibleSpeed = prefs.speechSpeed,
                        visibleRemote = visibleRemote,
                    )
                    if (matchesVisible && completedPublished) {
                        offlineLookup.markLocalSaveReady()
                        offlineSubTv.text = tr("Розділ збережено локально (0% CPU)", "Chapter cached locally (0% CPU)")
                        offlineBadgeTv.text = tr("Готово", "Ready")
                        offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).accentBlue)
                    } else if (matchesVisible && (completedCancelled || completedError != null)) {
                        offlineSubTv.text = completedError ?: tr("Генерацію зупинено", "Generation stopped")
                        offlineBadgeTv.text = tr("Офлайн ›", "Offline ›")
                        offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
                        // Revalidate in case a prior valid cache still exists for this chapter.
                        lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
                    } else {
                        // R595: Navigated to a different chapter/book/speed/source while A was saving:
                        // never mark the visible chapter Ready; refresh validated cache for the visible chapter.
                        lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
                    }
                }
            }
        }
    }

    private fun applyLocalSaveRunningUi(op: LocalSaveOperation) {
        if (!::offlineSubTv.isInitialized || !::offlineBadgeTv.isInitialized) return
        val (sub, badge) = formatLocalSaveRunningOverlay(
            op = op,
            visibleBookId = callbacks.getBookId(),
            visibleChapterIndex = callbacks.getChapterIndex(),
            english = tr("uk", "en") == "en",
        )
        offlineSubTv.text = sub
        offlineBadgeTv.text = badge
        offlineBadgeTv.setTextColor(0xFFE53935.toInt())
    }

    private fun hasDisplayedRemoteSave(): Boolean =
        RemoteSaveService.status?.let(::shouldDisplayRemoteSave) == true

    private fun shouldDisplayRemoteSave(status: RemoteSaveStatus): Boolean =
        shouldOverlayRemoteSaveStatus(
            status = status,
            visibleBookId = callbacks.getBookId(),
            visibleChapterIndex = callbacks.getChapterIndex(),
            lastHandledCompletedRevision = lastRemoteSaveRevision,
            completedRevision = RemoteSaveService.completedRevision,
        )

    private fun applyRemoteSaveStatus(status: RemoteSaveStatus?) {
        if (status == null || !::offlineSubTv.isInitialized || !::offlineBadgeTv.isInitialized) return
        val bookId = callbacks.getBookId()
        val chapter = callbacks.getChapterIndex()
        val sameChapter = status.matchesChapter(bookId, chapter)
        if (status.running) {
            offlineSubTv.text = if (sameChapter) {
                status.message
            } else {
                tr("Збереження іншого розділу: ${status.message}", "Saving another chapter: ${status.message}")
            }
            offlineBadgeTv.text = if (status.cancelling) tr("Зупинка…", "Stopping…") else tr("Зупинити", "Stop")
            offlineBadgeTv.setTextColor(0xFFE53935.toInt())
            return
        }
        val rev = RemoteSaveService.completedRevision
        if (status.terminal == RemoteSaveTerminal.SUCCEEDED && lastRemoteSaveRevision != rev) {
            lastRemoteSaveRevision = rev
        }
        // R592: Once a terminal save result is presented (or applies to another chapter), invalidate
        // cachedOfflineKey and resolve actual current cache availability (Ready / prior download / local)
        // instead of letting a stale failure/cancel status hide valid saved audio.
        if (!sameChapter || status.resultPresented || status.terminal == RemoteSaveTerminal.SUCCEEDED) {
            offlineLookup.invalidate()
            if (::previousDownloadCard.isInitialized) applyPriorOfflineUi(null)
            lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
            return
        }
        offlineLookup.invalidate()
        offlineBadgeTv.text = tr("Повторити ›", "Retry ›")
        offlineBadgeTv.setTextColor(UiTheme.readerPalette(prefs).secondaryText)
        offlineSubTv.text = status.message
    }

    fun onActivityResumed() {
        val status = RemoteSaveService.status
        if (status == null) {
            if (isVisible()) {
                lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
            }
            return
        }
        if (status.running) { applyRemoteSaveStatus(status); return }
        if (!status.resultPresented && status.matchesChapter(callbacks.getBookId(), callbacks.getChapterIndex())) {
            if (presentRemoteSaveTerminal(status)) {
                RemoteSaveService.markResultPresented(status.operationId)
                offlineLookup.invalidate()
                lastPlaybackUiState?.let { updateState(it.block, it.playing, it.paused) }
            } else {
                applyRemoteSaveStatus(status)
            }
        }
    }

    private fun presentRemoteSaveTerminal(status: RemoteSaveStatus): Boolean {
        if (activity.isDestroyed || activity.isFinishing || !callbacks.isUiVisible()) return false
        if (!status.matchesChapter(callbacks.getBookId(), callbacks.getChapterIndex())) return false
        if (status.resultPresented) return true
        if (status.terminal == RemoteSaveTerminal.FAILED || status.terminal == RemoteSaveTerminal.TIMED_OUT) {
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (isVisible() && playerPageScroll.visibility == View.VISIBLE) {
                    UiTheme.showThemedDialog(
                        UiTheme.dialogBuilder(activity, UiTheme.readerPalette(prefs))
                            .setTitle(tr("Не вдалося зберегти аудіо", "Could not save audio"))
                            .setMessage(status.message)
                            .setPositiveButton("OK", null),
                        prefs.effectiveReaderTheme,
                    )
                } else {
                    Toast.makeText(activity, status.message, Toast.LENGTH_LONG).show()
                }
            }
        } else if (status.terminal == RemoteSaveTerminal.SUCCEEDED && (!isVisible() || playerPageScroll.visibility != View.VISIBLE)) {
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                Toast.makeText(activity, status.message, Toast.LENGTH_SHORT).show()
            }
        }
        return true
    }

    private fun buildWavHeader(pcmDataLen: Int, sampleRate: Int): ByteArray {
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + pcmDataLen)
        bb.put("WAVEfmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(pcmDataLen)
        return bb.array()
    }

    private fun formatTime(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    /**
     * Modern horizontal tick-ruler speed slider (0.5x .. 2.5x, step 0.05x) modeled on modern audio readers.
     */
    private class SpeedRulerView(context: Context) : View(context) {
        private val minSpeed = 0.5f
        private val maxSpeed = 2.5f
        private val step = 0.05f
        private val majorLabels = arrayOf("0.5", "1.0", "1.5", "2.0", "2.5")
        private var currentSpeed = 1.1f
        private var activeLabel = "1.1×"

        var onSpeedLive: ((Float) -> Unit)? = null
        var onSpeedCommitted: ((Float) -> Unit)? = null

        private val dp = context.resources.displayMetrics.density
        private val minorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.3f * dp; strokeCap = Paint.Cap.ROUND }
        private val majorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2.0f * dp; strokeCap = Paint.Cap.ROUND }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 3.2f * dp; strokeCap = Paint.Cap.ROUND }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * dp; textAlign = Paint.Align.CENTER }
        private val activeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 13f * dp
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        fun applyPalette(p: UiPalette) {
            minorPaint.color = p.mutedText
            majorPaint.color = p.secondaryText
            thumbPaint.color = p.primaryText
            labelPaint.color = p.secondaryText
            activeLabelPaint.color = p.accentBlue
            invalidate()
        }

        fun setSpeed(speed: Float) {
            currentSpeed = snap(speed)
            activeLabel = String.format(Locale.US, "%.2f×", currentSpeed).replace("0×", "×")
            invalidate()
        }

        private fun snap(raw: Float): Float {
            val clamped = raw.coerceIn(minSpeed, maxSpeed)
            return ((clamped / step).roundToInt() * step).coerceIn(minSpeed, maxSpeed)
        }

        private fun xForSpeed(spd: Float): Float {
            val pad = 18f * dp
            val usable = (width - pad * 2f).coerceAtLeast(1f)
            return pad + ((spd - minSpeed) / (maxSpeed - minSpeed)) * usable
        }

        private fun speedForX(x: Float): Float {
            val pad = 18f * dp
            val usable = (width - pad * 2f).coerceAtLeast(1f)
            val frac = ((x - pad) / usable).coerceIn(0f, 1f)
            return snap(minSpeed + frac * (maxSpeed - minSpeed))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val totalSteps = ((maxSpeed - minSpeed) / step).roundToInt()
            val tickLabelY = 88f * dp
            val rulerTop = 36f * dp
            val minorH = 14f * dp
            val midH = 20f * dp
            val majorH = 28f * dp

            for (i in 0..totalSteps) {
                val spd = minSpeed + i * step
                val x = xForSpeed(spd)
                val isMajor = (i % 10 == 0) // 0.5, 1.0, 1.5, 2.0, 2.5
                val isMid = (i % 5 == 0) && !isMajor
                when {
                    isMajor -> {
                        canvas.drawLine(x, rulerTop, x, rulerTop + majorH, majorPaint)
                        canvas.drawText(majorLabels[i / 10], x, tickLabelY, labelPaint)
                    }
                    isMid -> canvas.drawLine(x, rulerTop + 2f * dp, x, rulerTop + midH, majorPaint)
                    else -> canvas.drawLine(x, rulerTop + 4f * dp, x, rulerTop + 4f * dp + minorH, minorPaint)
                }
            }

            // Active thumb indicator + floating speed label
            val cx = xForSpeed(currentSpeed)
            canvas.drawLine(cx, rulerTop - 4f * dp, cx, rulerTop + majorH + 8f * dp, thumbPaint)
            val inset = (activeLabelPaint.measureText(activeLabel) / 2 + dp).coerceAtMost(width / 2f)
            canvas.drawText(activeLabel, cx.coerceIn(inset, width - inset), 22f * dp, activeLabelPaint)
        }

        private var speedAtDown: Float = 1.0f

        init {
            isFocusable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        override fun performClick(): Boolean = super.performClick()

        private fun stepSpeed(target: Float) {
            val s = snap(target.coerceIn(minSpeed, maxSpeed))
            if (abs(s - currentSpeed) >= 0.001f) {
                setSpeed(s)
                onSpeedCommitted?.invoke(currentSpeed)
            }
        }

        override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
            if (!isEnabled) return super.onKeyDown(keyCode, event)
            return when (keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_MINUS -> { stepSpeed(currentSpeed - step); true }
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent.KEYCODE_PLUS -> { stepSpeed(currentSpeed + step); true }
                else -> super.onKeyDown(keyCode, event)
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = android.widget.SeekBar::class.java.name
            info.rangeInfo = android.view.accessibility.AccessibilityNodeInfo.RangeInfo.obtain(
                android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
                minSpeed,
                maxSpeed,
                currentSpeed,
            )
            info.isScrollable = true
            if (currentSpeed < maxSpeed) info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (currentSpeed > minSpeed) info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        }

        override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
            if (!isEnabled) return false
            return when (action) {
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { stepSpeed(currentSpeed + step); true }
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { stepSpeed(currentSpeed - step); true }
            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                val target = arguments?.getFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, currentSpeed) ?: currentSpeed
                stepSpeed(target)
                true
            }
            else -> super.performAccessibilityAction(action, arguments)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    speedAtDown = currentSpeed
                    val s = speedForX(event.x)
                    if (abs(s - currentSpeed) >= 0.001f) {
                        setSpeed(s)
                        onSpeedLive?.invoke(currentSpeed)
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val s = speedForX(event.x)
                    if (abs(s - currentSpeed) >= 0.001f) {
                        setSpeed(s)
                        onSpeedLive?.invoke(currentSpeed)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    setSpeed(speedForX(event.x))
                    performClick()
                    onSpeedCommitted?.invoke(currentSpeed)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (abs(currentSpeed - speedAtDown) >= 0.001f) {
                        setSpeed(speedAtDown)
                        onSpeedLive?.invoke(currentSpeed)
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}

/**
 * R592: Determines whether [RemoteSaveStatus] should overlay the Offline Chapter Audio row.
 * Active runs always overlay; terminal FAILED/CANCELLED/TIMED_OUT results overlay only while
 * unpresented so returning to valid cached settings or local narration resolves real Ready state.
 */
/**
 * R595: Tracks the active local Save Audio job with operation ID and captured target chapter/speed
 * so navigating to another chapter never attributes A's progress or Ready badge to B.
 */
internal data class LocalSaveOperation(
    val operationId: Long,
    val bookId: String,
    val chapterIndex: Int,
    val chapterLabel: String = "",
    val speed: Float,
    val totalBlocks: Int,
    val completedBlocks: Int = 0,
    val stopping: Boolean = false,
) {
    fun matchesVisible(visibleBookId: String, visibleChapterIndex: Int): Boolean =
        bookId == visibleBookId && chapterIndex == visibleChapterIndex
}

internal fun formatLocalSaveRunningOverlay(
    op: LocalSaveOperation,
    visibleBookId: String,
    visibleChapterIndex: Int,
    english: Boolean,
): Pair<String, String> {
    val pct = if (op.totalBlocks > 0) (op.completedBlocks * 100) / op.totalBlocks else 0
    if (op.matchesVisible(visibleBookId, visibleChapterIndex)) {
        val sub = when {
            op.stopping -> if (english) "Stopping generation…" else "Зупинка генерації…"
            op.completedBlocks <= 0 ->
                if (english) "Generating chapter offline audio (0/${op.totalBlocks})…"
                else "Генерація офлайн-аудіо розділу (0/${op.totalBlocks})…"
            else ->
                if (english) "Saving chapter: $pct% (${op.completedBlocks}/${op.totalBlocks})"
                else "Збереження розділу: $pct% (${op.completedBlocks}/${op.totalBlocks})"
        }
        val badge = if (op.stopping) {
            if (english) "Stopping…" else "Зупинка…"
        } else {
            if (english) "Stop" else "Зупинити"
        }
        return sub to badge
    }
    val shortTarget = if (english) "Ch. ${op.chapterIndex + 1}" else "Розд. ${op.chapterIndex + 1}"
    val label = op.chapterLabel.takeIf { it.isNotBlank() && it.length <= 24 } ?: shortTarget
    val sub = if (op.stopping) {
        if (english) "Stopping $label…" else "Зупинка $label…"
    } else if (op.completedBlocks <= 0) {
        if (english) "Saving another chapter ($label): 0/${op.totalBlocks}…"
        else "Збереження іншого розділу ($label): 0/${op.totalBlocks}…"
    } else {
        if (english) "Saving another chapter ($label): $pct% (${op.completedBlocks}/${op.totalBlocks})"
        else "Збереження іншого розділу ($label): $pct% (${op.completedBlocks}/${op.totalBlocks})"
    }
    val badge = if (op.stopping) {
        if (english) "Stopping…" else "Зупинка…"
    } else {
        if (english) "Stop $shortTarget" else "Зупинити $shortTarget"
    }
    return sub to badge
}

internal fun shouldApplyLocalSaveCompletionToVisible(
    op: LocalSaveOperation,
    latestOperationId: Long,
    visibleBookId: String,
    visibleChapterIndex: Int,
    visibleSpeed: Float,
    visibleRemote: Boolean,
): Boolean = op.operationId == latestOperationId &&
    op.matchesVisible(visibleBookId, visibleChapterIndex) &&
    !visibleRemote &&
    kotlin.math.abs(op.speed - visibleSpeed) < 0.001f

internal fun shouldOverlayRemoteSaveStatus(
    status: RemoteSaveStatus,
    visibleBookId: String,
    visibleChapterIndex: Int,
    lastHandledCompletedRevision: Long,
    completedRevision: Long,
): Boolean {
    if (status.running) return true
    if (!status.matchesChapter(visibleBookId, visibleChapterIndex)) return false
    return when (status.terminal) {
        RemoteSaveTerminal.SUCCEEDED -> lastHandledCompletedRevision != completedRevision
        RemoteSaveTerminal.FAILED,
        RemoteSaveTerminal.CANCELLED,
        RemoteSaveTerminal.TIMED_OUT,
        -> !status.resultPresented
        null -> false
    }
}

internal fun resolveRemotePreviewPlan(
    caps: com.holos.reader.remote.ReaderCapabilities,
    voice: String,
    flashRequested: Boolean,
    liveTransportPolicy: com.holos.reader.remote.LiveTransportPolicy,
    activePlan: com.holos.reader.remote.ReaderAdaptivePlan? = null,
): Pair<com.holos.reader.remote.ReaderAdaptivePlan?, ReaderFlashSrProfile?> {
    if (flashRequested) {
        val flash = (caps.adaptiveFlashSr?.choices()?.plan(List(3) { voice })
            ?: caps.mixedFlashVoices?.choices()?.plan(List(3) { voice }))?.let(ReaderFlashSrProfile::fromCombined)
            ?: caps.flashSr?.takeIf { it.voice == voice }
            ?: throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
        return null to flash
    }
    val ordinaryPlan = caps.adaptive?.choices()?.plan(List(3) { voice })
    val mixedPlan = caps.mixedVoices?.choices()?.plan(List(3) { voice })
    val ordinaryVoice = caps.adaptive?.live?.get(voice)
    val mixedVoice = caps.mixedVoices?.live?.get(voice)
    val ordinarySupportsOpus = ordinaryVoice?.supportsOggOpus == true &&
        (ordinaryVoice.sampleRate == 24000 || ordinaryVoice.sampleRate == 48000)
    val mixedSupportsOpus = mixedVoice?.supportsOggOpus == true &&
        (mixedVoice.sampleRate == 24000 || mixedVoice.sampleRate == 48000)
    val useMixed = mixedPlan != null && (
        ordinaryPlan == null ||
            activePlan?.liveRate == 48000 ||
            (liveTransportPolicy == com.holos.reader.remote.LiveTransportPolicy.DATA_SAVER &&
                !ordinarySupportsOpus && mixedSupportsOpus)
        )
    val plan = if (useMixed) mixedPlan else ordinaryPlan
    if (plan == null && caps.live.voice != voice) {
        throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
    }
    return plan to null
}

internal fun formatVoicePreviewError(
    error: Throwable,
    tr: (uk: String, en: String) -> String,
): String {
    if (error is ReaderApiException) {
        return when (error.problem) {
            ReaderApiProblem.AUTHENTICATION -> tr(
                "Сервер відхилив токен. Перевірте токен у налаштуваннях сервера.",
                "The server rejected the token. Check your token in Server settings.",
            )
            ReaderApiProblem.RECIPE_CHANGED -> tr(
                "Голос або рецепт сервера змінився. Оновіть список голосів у налаштуваннях сервера.",
                "The server voice or recipe changed. Refresh the voice list in Server settings.",
            )
            ReaderApiProblem.ADAPTIVE_UNAVAILABLE -> tr(
                "Вибраний адаптивний голос недоступний на сервері. Оновіть список голосів у налаштуваннях сервера.",
                "The selected adaptive voice is unavailable on the server. Refresh the voice list in Server settings.",
            )
            ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE -> tr(
                "Вибраний власний голос більше недоступний на сервері. Оновіть список голосів у налаштуваннях сервера.",
                "The selected private voice is no longer available on the server. Refresh the voice list in Server settings.",
            )
            ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE -> tr(
                "Модуль FlashSR недоступний на сервері. Перевірте сервер або вимкніть FlashSR у налаштуваннях.",
                "FlashSR is unavailable on the server. Retest the server or disable FlashSR in Settings.",
            )
            ReaderApiProblem.NO_SPEECH -> tr(
                "Вибраний голос сервера не створив мовлення для прев’ю. Перевірте або змініть голос.",
                "The selected server voice produced no speech for the preview. Check or change the voice.",
            )
            ReaderApiProblem.DIRECT_LAN_REQUIRED -> tr(
                "Сервер без HTTPS потребує тієї самої локальної мережі Wi-Fi або Ethernet.",
                "A server without HTTPS requires the same local Wi-Fi or Ethernet network.",
            )
            ReaderApiProblem.LAN_POLICY_DENIED -> tr(
                "Android не дозволив пряме з’єднання. Якщо можливо, використайте довірену HTTPS-адресу.",
                "Android did not allow the direct connection. Use the server’s trusted HTTPS address if reachable.",
            )
            ReaderApiProblem.TLS, ReaderApiProblem.REDIRECT -> tr(
                "Не вдалося перевірити HTTPS-адресу сервера. Відкрийте налаштування сервера.",
                "Could not verify the server’s HTTPS address. Open Server settings.",
            )
            ReaderApiProblem.BUSY -> tr(
                "Сервер зайнятий. Спробуйте повторити прев’ю пізніше.",
                "The server is busy. Try the preview again shortly.",
            )
            ReaderApiProblem.OPUS_STREAM_INTERRUPTED, ReaderApiProblem.NETWORK -> tr(
                "З’єднання із сервером перервано під час прев’ю. Перевірте мережу й спробуйте ще раз.",
                "The server connection was interrupted during the preview. Check your network and try again.",
            )
            ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED -> tr(
                "Економія трафіку блокує PCM у лімітованій мережі. Підключіться до Wi-Fi або дозвольте PCM.",
                "Data Saver blocks PCM on a metered network. Switch to Wi-Fi or allow PCM.",
            )
            else -> tr(
                "Не вдалося відтворити прев’ю з сервера. Перевірте з’єднання й налаштування сервера.",
                "Could not play the server voice preview. Check your connection and server settings.",
            )
        }
    }
    return tr(
        "Не вдалося відтворити прев’ю голосу. Спробуйте ще раз.",
        "Could not play the voice preview. Please try again.",
    )
}

internal class OfflineAvailabilityLookupState {
    private var generation: Long = 0L
    private var activeKey: String = ""
    @Volatile var ready: Boolean = false
        private set
    @Volatile var prior: PriorOfflineChapter? = null
        private set

    @Synchronized
    fun beginLookup(cacheKey: String): Long? {
        if (cacheKey == activeKey) return null
        generation += 1L
        activeKey = cacheKey
        ready = false
        prior = null
        return generation
    }

    @Synchronized
    fun completeLookup(lookupGen: Long, cacheKey: String, isReady: Boolean, priorOffline: PriorOfflineChapter?): Boolean {
        if (lookupGen != generation || cacheKey != activeKey) return false
        ready = isReady
        prior = priorOffline
        return true
    }

    @Synchronized
    fun isCurrent(lookupGen: Long, cacheKey: String): Boolean =
        lookupGen == generation && cacheKey == activeKey

    @Synchronized
    fun invalidate() {
        generation += 1L
        activeKey = ""
        ready = false
        prior = null
    }

    @Synchronized
    fun markLocalSaveReady() {
        generation += 1L
        activeKey = ""
        ready = true
        prior = null
    }
}
