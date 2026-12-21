package com.holos.reader.ui

import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.LiveTransportPolicy
import com.holos.reader.remote.needsExplicitSingleVoice
import com.holos.reader.remote.needsFlashSrChoice

import android.app.Activity
import android.net.Uri
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.HolosModelManager
import com.holos.reader.tts.AccelAvailabilityState
import com.holos.reader.tts.AccelBackendBenchmark
import com.holos.reader.tts.AccelBackendStatus
import com.holos.reader.tts.AccelerationCapability
import com.holos.reader.tts.LiteRtBundle
import com.holos.reader.tts.LiteRtRuntime
import com.holos.reader.tts.QnnRuntime
import com.holos.reader.tts.ModelDownloadService
import com.holos.reader.tts.AddonDownloadState
import com.holos.reader.tts.DownloadRequestResult
import com.holos.reader.tts.TtsModelCatalog
import com.holos.reader.tts.OnnxAddonCatalog
import com.holos.reader.tts.OnnxAddonId
import com.holos.reader.tts.OnnxAddonManager
import com.holos.reader.tts.TtsModelId
import com.holos.tts.VoiceEncoderOnnx
import com.holos.reader.tts.HolosVoiceCatalog
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal fun showNarrationSettingsRecovery(activity: Activity, theme: ReaderTheme, message: String) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, theme)
        .setTitle(tr("Налаштування озвучення", "Audio Settings"))
        .setMessage(message)
        .setNegativeButton(tr("Скасувати", "Cancel"), null)
        .setPositiveButton(tr("Налаштування", "Settings")) { _, _ ->
            activity.startActivity(Intent(activity, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 4)
                .putExtra(ReaderSettingsActivity.EXTRA_AS_SHEET, true))
        }, theme)
}

/**
 * Unified 5-tab Reader & TTS Settings screen (v5.1):
 * - Crash-proof initialization & drag-down-to-close top handle (`—`)
 * - Bilingual UI (Ukrainian & English) with live zero-restart switching
 * - EPUB Font Override toggle (default OFF — respects embedded EPUB font)
 * - ONNX Hardware Acceleration selector (AUTO / NNAPI GPU/NPU / XNNPACK / CPU) + live resetEngine()
 * - 9-palette visual `Aa` Theme Grid + live typography preview
 */
class ReaderSettingsActivity : Activity() {

    private data class TabSpec(val id: Int, val titleUk: String, val titleEn: String, val iconRes: Int)

    private val tabs = listOf(
        TabSpec(0, "Шрифт", "Font", R.drawable.ic_font),
        TabSpec(1, "Макет", "Layout", R.drawable.ic_layout),
        TabSpec(2, "Тема", "Theme", R.drawable.ic_palette),
        TabSpec(3, "Поведінка", "Behavior", R.drawable.ic_touch),
        TabSpec(4, "Озвучка", "Audio", R.drawable.ic_headphones),
    )

    private lateinit var prefs: ReaderPreferences
    private var activeTabIndex: Int = 0
    private var asBottomSheet: Boolean = false
    private var sheetExpanded: Boolean = false
    private val tabScrollPositions = IntArray(tabs.size)
    private var renderedTabIndex = -1

    private lateinit var rootFrame: FrameLayout
    private lateinit var rootScroll: ScrollView
    private lateinit var rootCol: LinearLayout
    private lateinit var contentHost: LinearLayout

    private lateinit var downloadStrip: TextView
    private lateinit var downloadQueue: DownloadQueueView
    private val addonDownloadRows = mutableMapOf<OnnxAddonId, () -> Unit>()
    private val queueObserver: (List<ModelDownloadService.QueuedDownload>) -> Unit = {
        downloadQueue.render(if (ReaderServerSettings(this).forNarration() == null) it else emptyList())
        addonDownloadRows.values.forEach { render -> render() }
    }
    private var downloadPopup: android.app.AlertDialog? = null
    private var downloadPopupText: TextView? = null
    private var downloadPopupRequestKey: String? = null
    private var renderedDownloadRevision = -1L
    private var canShowDownloadSuccess = false
    private val downloadObserver: (ModelDownloadService.Status?) -> Unit = { status ->
        renderDownloadStatus(status)
        addonDownloadRows.values.forEach { render -> render() }
    }

    private fun refreshSpeechDownloadUi() {
        if (activeTabIndex != 4 || renderedDownloadRevision == ModelDownloadService.installedRevision) return
        rebuildFullUi()
    }

    private val dp get() = resources.displayMetrics.density
    private fun d(v: Int): Int = (v * dp).toInt()
    private val activeTheme: ReaderTheme
        get() = if (asBottomSheet) prefs.effectiveReaderTheme else prefs.theme
    private val p get() = if (asBottomSheet) UiTheme.readerPalette(prefs) else UiTheme.palette(prefs.theme)
    private fun tr(uk: String, en: String): String = AppStrings.t(this, uk, en)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            prefs = ReaderPreferences(this)
            asBottomSheet = intent?.getBooleanExtra(EXTRA_AS_SHEET, false) == true
            activeTabIndex = (savedInstanceState?.getInt(STATE_TAB_INDEX)
                ?: intent?.getIntExtra(EXTRA_TAB_INDEX, 0)
                ?: 0).coerceIn(0, tabs.lastIndex)
            sheetExpanded = savedInstanceState?.getBoolean(STATE_SHEET_EXPANDED) ?: false
            savedInstanceState?.getIntArray(STATE_TAB_SCROLL_POSITIONS)?.let { restored ->
                restored.copyInto(tabScrollPositions, endIndex = minOf(restored.size, tabScrollPositions.size))
            }
            rebuildFullUi()
        } catch (t: Throwable) {
            val tv = TextView(this).apply {
                text = tr("Помилка налаштувань: ${t.javaClass.simpleName}: ${t.message}", "Settings error: ${t.javaClass.simpleName}: ${t.message}")
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF161618.toInt())
                setPadding(32, 64, 32, 32)
            }
            setContentView(tv)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::downloadStrip.isInitialized) return
        ModelDownloadService.observe(
            downloadObserver,
            refreshInstalled = {
                downloadPopup?.dismiss()
                refreshSpeechDownloadUi()
            },
            showSuccess = { result ->
                if (canShowDownloadSuccess && !isFinishing && ReaderServerSettings(this).forNarration() == null) {
                    Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                    true
                } else false
            },
        )
        ModelDownloadService.observeQueue(queueObserver)
        refreshSpeechDownloadUi()
    }

    override fun onResume() {
        super.onResume()
        canShowDownloadSuccess = true
    }

    override fun onPause() {
        canShowDownloadSuccess = false
        super.onPause()
    }

    override fun onStop() {
        ModelDownloadService.removeObserver(downloadObserver)
        ModelDownloadService.removeQueueObserver(queueObserver)
        downloadPopup?.dismiss()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextTab = intent.getIntExtra(EXTRA_TAB_INDEX, activeTabIndex).coerceIn(0, tabs.lastIndex)
        if (activeTabIndex != nextTab) {
            activeTabIndex = nextTab
            rebuildFullUi()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB_INDEX, activeTabIndex)
        if (renderedTabIndex >= 0 && rootScroll.isLaidOut) tabScrollPositions[renderedTabIndex] = rootScroll.scrollY
        outState.putIntArray(STATE_TAB_SCROLL_POSITIONS, tabScrollPositions.copyOf())
        outState.putBoolean(STATE_SHEET_EXPANDED, sheetExpanded)
    }

    private fun rebuildFullUi(restoreTabFocus: Boolean = false) {
        addonDownloadRows.clear()
        if (renderedTabIndex >= 0 && rootScroll.isLaidOut) tabScrollPositions[renderedTabIndex] = rootScroll.scrollY
        val pal = p
        if (!asBottomSheet) {
            UiTheme.applySystemBars(this, pal)
        }
        val activeTab = tabs[activeTabIndex]

        val bgFill = if (asBottomSheet) pal.sheetBg else pal.canvasBg
        rootFrame = FrameLayout(this).apply {
            fitsSystemWindows = !asBottomSheet
            if (asBottomSheet) {
                setBackgroundColor(UiTheme.modalScrimColor(pal))
                setOnClickListener { finish() }
            } else {
                setBackgroundColor(pal.canvasBg)
            }
        }

        rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setBackgroundColor(if (asBottomSheet) Color.TRANSPARENT else bgFill)
            setPadding(d(16), d(10), d(16), d(28))
        }

        // Draggable top handle + header zone (pull down to dismiss)
        val headerZone = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        headerZone.addView(
            View(this).apply { background = UiTheme.rounded(pal.handleColor, d(4).toFloat()) },
            LinearLayout.LayoutParams(d(42), d(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = d(12)
            }
        )

        val backBtn = UiTheme.iconView(this, R.drawable.ic_chevron_left, padDp = 12) { finish() }.apply {
            setColorFilter(pal.primaryText)
            contentDescription = tr("Закрити", "Close")
        }
        val titleTv = TextView(this).apply {
            text = tr(activeTab.titleUk, activeTab.titleEn)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(pal.primaryText)
            gravity = Gravity.CENTER
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(backBtn, LinearLayout.LayoutParams(d(48), d(48)))
            addView(titleTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(View(this@ReaderSettingsActivity), LinearLayout.LayoutParams(d(48), d(1)))
        }
        headerZone.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(12) })

        rootCol.addView(headerZone, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Weighted children shrink before HorizontalScrollView can measure the full label row.
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (tab in tabs) {
            val selected = tab.id == activeTabIndex
            val title = tr(tab.titleUk, tab.titleEn)
            val tabBtn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(d(4), d(7), d(4), d(7))
                minimumWidth = d(48)
                isSelected = selected
                isFocusable = true
                contentDescription = title
                background = if (selected) UiTheme.rounded(pal.cardBg, d(12).toFloat(), pal.accentBlue, d(1)) else null
                addView(ImageView(context).apply {
                    setImageResource(tab.iconRes)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setColorFilter(if (selected) pal.accentBlue else pal.secondaryText)
                }, LinearLayout.LayoutParams(d(20), d(20)).apply { bottomMargin = d(3) })
                addView(TextView(context).apply {
                    text = title
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    textSize = 10f
                    setSingleLine()
                    gravity = Gravity.CENTER
                    setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (selected) pal.primaryText else pal.secondaryText)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                setOnClickListener {
                    if (activeTabIndex != tab.id) {
                        activeTabIndex = tab.id
                        rebuildFullUi(restoreTabFocus = it.isFocused)
                    }
                }
            }
            tabBar.addView(tabBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = d(2); rightMargin = d(2)
            })
        }
        val selectedTab = tabBar.getChildAt(activeTabIndex)
        val tabStrip = object : HorizontalScrollView(this) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                if (changed) scrollTo((selectedTab.left + selectedTab.right - width) / 2, 0)
            }
        }.apply {
            tag = "settings_tabs"
            isFillViewport = true
            addView(tabBar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        rootCol.addView(tabStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(16) })

        downloadStrip = TextView(this).apply {
            textSize = 13f
            setTextColor(pal.primaryText)
            setPadding(d(12), d(9), d(12), d(9))
            background = UiTheme.rounded(pal.cardBg, d(12).toFloat())
            setOnClickListener { showDownloadDetails() }
        }
        rootCol.addView(downloadStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
        renderDownloadStatus(ModelDownloadService.status)
        downloadQueue = DownloadQueueView(this) { activeTheme }
        rootCol.addView(downloadQueue, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })

        contentHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rootCol.addView(contentHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        when (activeTabIndex) {
            0 -> renderFontTab(contentHost)
            1 -> renderLayoutTab(contentHost)
            2 -> renderThemeTab(contentHost)
            3 -> renderBehaviorTab(contentHost)
            4 -> {
                renderTtsTab(contentHost)
                refreshRemoteNarrationCapabilities(contentHost)
                renderedDownloadRevision = ModelDownloadService.installedRevision
            }
        }

        rootScroll = ScrollView(this).apply {
            setBackgroundColor(if (asBottomSheet) Color.TRANSPARENT else pal.canvasBg)
            isClickable = true
            addView(rootCol, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        if (asBottomSheet) {
            val sheetWrapper = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                background = if (sheetExpanded) {
                    UiTheme.rounded(pal.sheetBg, 0f)
                } else {
                    UiTheme.topRounded(pal.sheetBg, d(24).toFloat())
                }
                elevation = d(12).toFloat()
                addView(rootScroll, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            val sheetHeight = if (sheetExpanded) {
                MATCH_PARENT
            } else {
                (resources.displayMetrics.heightPixels * 0.68f).toInt()
            }
            rootFrame.addView(
                sheetWrapper,
                FrameLayout.LayoutParams(MATCH_PARENT, sheetHeight, Gravity.BOTTOM)
            )
        } else {
            rootFrame.addView(rootScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        fun resizeSheet(expand: Boolean) {
            sheetExpanded = expand
            rebuildFullUi()
        }
        bindSheetHandle(
            headerZone, if (asBottomSheet) rootFrame.getChildAt(0) else rootFrame, prefs, dismissDp = 90,
            onExpand = if (asBottomSheet && !sheetExpanded) ({ resizeSheet(true) }) else null,
            onCollapse = if (asBottomSheet && sheetExpanded) ({ resizeSheet(false) }) else null,
        )
        setContentView(rootFrame)
        if (restoreTabFocus) selectedTab.requestFocus()
        renderedTabIndex = activeTabIndex
        val restoredScroll = tabScrollPositions[renderedTabIndex]
        val renderedScroll = rootScroll
        if (restoredScroll > 0) {
            renderedScroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    view: View,
                    left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                ) {
                    view.removeOnLayoutChangeListener(this)
                    if (rootScroll === renderedScroll) renderedScroll.scrollTo(0, restoredScroll)
                }
            })
        }
    }

    // ==================== TAB 0: FONT ====================
    private fun renderFontTab(host: LinearLayout) {
        val previewTv = TextView(this).apply {
            setTextColor(p.primaryText)
            setPadding(d(16), d(14), d(16), d(14))
            background = UiTheme.rounded(p.cardBg, d(16).toFloat(), p.divider, 1)
        }
        fun refreshPreview() {
            val sample = ReaderFontCatalog.previewSample(AppStrings.isEnglish(this))
            val ssb = SpannableStringBuilder(sample)
            if (prefs.bionicReading) BionicTextHelper.applyBionic(ssb)
            previewTv.text = ssb
            previewTv.textSize = prefs.fontSizeSp
            previewTv.typeface = resolveTypeface(this, prefs)
            previewTv.setLineSpacing(0f, prefs.lineSpacingMult)
            previewTv.letterSpacing = prefs.letterSpacingEm
        }

        host.addView(sectionLabel(tr("Стилі книги", "Book Styles")))
        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Перевизначати шрифт книги", "Override Book Font"),
                subtitle = tr(
                    "Вимкнено: використовувати вбудований шрифт EPUB, якщо є",
                    "Off: respect embedded EPUB font & CSS hint when available",
                ),
                initial = prefs.overrideBookFont,
                onChanged = { prefs.overrideBookFont = it; refreshPreview() },
            ),
            toggleRow(
                label = tr("Стилі видавця (EPUB CSS)", "Respect Publisher Styles"),
                subtitle = tr(
                    "Вимкнено: ваші поля, відступи, інтервал і вирівнювання перевизначають CSS книги",
                    "Off: user margins, indents, line height, and alignment override book CSS",
                ),
                initial = prefs.respectPublisherStyles,
                onChanged = { prefs.respectPublisherStyles = it; refreshPreview() },
            ),
        )))

        host.addView(sectionLabel(tr("Розмір і насиченість", "Size & Weight")))
        host.addView(groupedCard(listOf(
            stepperRow(
                label = tr("Розмір шрифту", "Font Size"),
                valueText = { "${prefs.fontSizeSp.toInt()} sp" },
                onMinus = { prefs.fontSizeSp = prefs.fontSizeSp - 1f; refreshPreview() },
                onPlus = { prefs.fontSizeSp = prefs.fontSizeSp + 1f; refreshPreview() },
            ),
            stepperRow(
                label = tr("Насиченість (Weight)", "Font Weight"),
                valueText = { prefs.fontWeight.toString() },
                onMinus = { prefs.fontWeight = prefs.fontWeight - 100; refreshPreview() },
                onPlus = { prefs.fontWeight = prefs.fontWeight + 100; refreshPreview() },
            ),
        )))

        host.addView(sectionLabel(tr("Книжкові шрифти та читання", "Reading Fonts")))
        val isEnglish = AppStrings.isEnglish(this)
        val packagedFonts = try { assets.list("fonts")?.toSet() ?: emptySet() } catch (_: Exception) { emptySet() }
        val fontOptions = ReaderFontCatalog.availableOptions(packagedFonts).map { it.key to it.label(isEnglish) }
        val familyLabels = fontOptions.toMap()
        fun currentFontKey(): String = ReaderFontCatalog.effectiveFontKey(prefs.fontFamily, familyLabels.keys)
        host.addView(groupedCard(listOf(
            pickerRow(
                label = tr("Основний шрифт", "Preferred Font"),
                currentLabel = { familyLabels.getValue(currentFontKey()) },
                options = fontOptions,
                selectedKey = ::currentFontKey,
                itemIcon = { R.drawable.ic_font },
                itemSample = ReaderFontCatalog.pickerSample(isEnglish),
                itemTypeface = { key -> resolveFontAsset(this, key) },
                currentTypeface = { resolveFontAsset(this, currentFontKey()) },
                onPicked = { prefs.fontFamily = it; refreshPreview() },
            ),
            toggleRow(
                label = "Bionic Reading",
                subtitle = tr(
                    "Жирний початок кожного слова для швидкого читання",
                    "Bold word prefixes to guide eye fixation",
                ),
                initial = prefs.bionicReading,
                onChanged = { prefs.bionicReading = it; refreshPreview() },
            ),
        )))

        host.addView(sectionLabel(tr("Попередній перегляд", "Preview")))
        host.addView(previewTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })
        refreshPreview()
    }

    // ==================== TAB 1: LAYOUT ====================
    private fun renderLayoutTab(host: LinearLayout) {
        host.addView(sectionLabel(tr("Абзац", "Paragraph")))
        host.addView(groupedCard(listOf(
            stepperRow(
                label = tr("Відступ між абзацами", "Paragraph Margin"),
                valueText = { "${prefs.paragraphMarginDp} dp" },
                onMinus = { prefs.paragraphMarginDp -= 2 },
                onPlus = { prefs.paragraphMarginDp += 2 },
            ),
            stepperRow(
                label = tr("Міжрядковий інтервал", "Line Spacing"),
                valueText = { String.format(Locale.US, "%.2f", prefs.lineSpacingMult) },
                onMinus = { prefs.lineSpacingMult = kotlin.math.round((prefs.lineSpacingMult - 0.1f) * 100f) / 100f },
                onPlus = { prefs.lineSpacingMult = kotlin.math.round((prefs.lineSpacingMult + 0.1f) * 100f) / 100f },
            ),
            stepperRow(
                label = tr("Міжлітерний інтервал", "Letter Spacing"),
                valueText = { String.format(Locale.US, "%.2f", prefs.letterSpacingEm) },
                onMinus = { prefs.letterSpacingEm = ((prefs.letterSpacingEm * 100).toInt() - 2) / 100f },
                onPlus = { prefs.letterSpacingEm = ((prefs.letterSpacingEm * 100).toInt() + 2) / 100f },
            ),
            stepperRow(
                label = tr("Червоний рядок", "First-Line Indent"),
                valueText = { "${prefs.textIndentDp} dp" },
                onMinus = { prefs.textIndentDp -= 8 },
                onPlus = { prefs.textIndentDp += 8 },
            ),
            toggleRow(
                label = tr("Вирівнювання по ширині", "Full Justification"),
                subtitle = tr("Рівний правий край тексту", "Align both left and right edges"),
                initial = prefs.fullJustification,
                onChanged = { prefs.fullJustification = it },
            ),
        )))

        host.addView(sectionLabel(tr("Поля та колонтитули", "Margins & Header/Footer")))
        host.addView(groupedCard(listOf(
            stepperRow(
                label = tr("Бокові поля", "Side Margins"),
                valueText = { "${prefs.sideMarginDp} dp" },
                onMinus = { prefs.sideMarginDp -= 4 },
                onPlus = { prefs.sideMarginDp += 4 },
            ),
            toggleRow(
                label = tr("Показувати назву розділу зверху", "Show Chapter Header"),
                initial = prefs.showHeader,
                onChanged = { prefs.showHeader = it },
            ),
            toggleRow(
                label = tr("Показувати номер сторінки знизу", "Show Page & Chapter Footer"),
                initial = prefs.showFooter,
                onChanged = { prefs.showFooter = it },
            ),
            toggleRow(
                label = tr("Тонка смуга прогресу розділу", "Chapter Progress Bar"),
                initial = prefs.showProgressBar,
                onChanged = { prefs.showProgressBar = it },
            ),
        )))

        host.addView(sectionLabel(tr("Екран", "Screen")))
        val orientLabels = mapOf(
            "AUTO" to tr("Авто", "Auto"),
            "PORTRAIT" to tr("Книжкова", "Portrait"),
            "LANDSCAPE" to tr("Альбомна", "Landscape"),
        )
        host.addView(groupedCard(listOf(
            pickerRow(
                label = tr("Орієнтація екрана", "Screen Orientation"),
                currentLabel = { orientLabels[prefs.screenOrientation] ?: tr("Авто", "Auto") },
                options = listOf(
                    "AUTO" to tr("Автоматично", "Automatic"),
                    "PORTRAIT" to tr("Книжкова (Portrait)", "Portrait"),
                    "LANDSCAPE" to tr("Альбомна (Landscape)", "Landscape"),
                ),
                selectedKey = { prefs.screenOrientation.takeIf { it in orientLabels } ?: "AUTO" },
                itemIcon = { key ->
                    when (key) {
                        "PORTRAIT" -> R.drawable.ic_orientation_portrait
                        "LANDSCAPE" -> R.drawable.ic_orientation_landscape
                        else -> R.drawable.ic_orientation_auto
                    }
                },
                onPicked = { prefs.screenOrientation = it },
            )
        )))
    }

    // ==================== TAB 2: THEME ====================
    private fun renderThemeTab(host: LinearLayout) {
        val themes = ReaderTheme.values().toList()
        val editingIndependentReader = asBottomSheet && !prefs.readerThemeFollowsLibrary
        val headerTitle = if (editingIndependentReader) {
            tr("Тема читача (окрема від бібліотеки)", "Reader Theme (independent of Library)")
        } else {
            tr("Кольорова тема (${themes.size} палітр)", "Color Theme (${themes.size} palettes)")
        }
        host.addView(sectionLabel(headerTitle))

        if (asBottomSheet) {
            val scopeRows = mutableListOf<View>(
                toggleRow(
                    label = tr("Тема читача як у бібліотеці", "Reader follows library theme"),
                    subtitle = tr("Вимкніть, щоб налаштувати окрему палітру або фон читача", "Turn off to keep an independent palette or background for the reader"),
                    initial = prefs.readerThemeFollowsLibrary,
                    onChanged = { follow ->
                        if (follow) {
                            prefs.readerThemeFollowsLibrary = true
                        } else if (prefs.readerThemeOverride == null) {
                            prefs.readerThemeOverride = prefs.theme
                        } else {
                            prefs.readerThemeFollowsLibrary = false
                        }
                        rebuildFullUi()
                    },
                )
            )
            if (editingIndependentReader) {
                scopeRows.add(
                    actionRow(
                        label = tr("Скинути тему читача", "Reset Reader theme"),
                        subtitle = tr("Повернути тему, власну палітру та фон читача до бібліотеки", "Reset Reader theme, custom palette, and background to match Library"),
                        trailing = tr("Скинути", "Reset"),
                        onClick = {
                            ReaderBackgroundStore.clearAllReaderBackgrounds(this, prefs)
                            prefs.resetReaderThemeToLibrary()
                            rebuildFullUi()
                        },
                    )
                )
            }
            host.addView(groupedCard(scopeRows))
        }

        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var idx = 0
        while (idx < themes.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 3) {
                val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (c > 0) leftMargin = d(10)
                }
                if (idx < themes.size) {
                    val t = themes[idx]
                    val tp = UiTheme.palette(t)
                    val selected = !(asBottomSheet && prefs.effectiveReaderCustomPaletteActive) && t == activeTheme
                    val tile = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        minimumHeight = d(48)
                        setPadding(d(8), d(14), d(8), d(14))
                        isSelected = selected
                        contentDescription = AppStrings.themeLabel(this@ReaderSettingsActivity, t)
                        background = UiTheme.rounded(
                            tp.canvasBg,
                            d(14).toFloat(),
                            strokeColor = if (selected) p.accentBlue else p.divider,
                            strokeWidthPx = if (selected) d(2) else 1,
                        )
                        addView(TextView(context).apply {
                            text = "Aa"
                            textSize = 18f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(tp.primaryText)
                            gravity = Gravity.CENTER
                        })
                        addView(TextView(context).apply {
                            text = AppStrings.themeLabel(this@ReaderSettingsActivity, t)
                            textSize = 12f
                            setTextColor(tp.secondaryText)
                            gravity = Gravity.CENTER
                            setPadding(0, d(3), 0, 0)
                        })
                        setOnClickListener {
                            if (asBottomSheet && !prefs.readerThemeFollowsLibrary) {
                                prefs.readerCustomPaletteEnabled = false
                                prefs.readerThemeOverride = t
                            } else {
                                prefs.theme = t
                            }
                            rebuildFullUi()
                        }
                    }
                    row.addView(tile, lp)
                } else {
                    row.addView(View(this), lp)
                }
                idx++
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
        }
        host.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = d(8); bottomMargin = d(12)
        })

        if (asBottomSheet) {
            renderCustomReaderPaletteSection(host)
            renderReaderBackgroundSection(host)
        }
        host.addView(sectionLabel(tr("Лінійка читання", "Reading Ruler")))
        val rulerRows = ArrayList<View>()
        rulerRows.add(
            toggleRow(
                label = tr("Лінійка читання", "Reading Ruler"),
                subtitle = tr("Рухома смуга для фокусування на рядках під час читання", "Movable line band for focused manual reading"),
                initial = prefs.readingRulerEnabled,
                onChanged = {
                    prefs.readingRulerEnabled = it
                    rebuildFullUi()
                },
            ).apply { tag = "settings_reading_ruler_toggle" },
        )
        if (prefs.readingRulerEnabled) {
            rulerRows.add(
                stepperRow(
                    label = tr("Кількість рядків", "Line Count"),
                    valueText = { "${prefs.readingRulerLineCount}" },
                    onMinus = { prefs.readingRulerLineCount -= 1 },
                    onPlus = { prefs.readingRulerLineCount += 1 },
                ).apply { tag = "settings_reading_ruler_lines" },
            )
            rulerRows.add(
                colorSwatchRow(
                    label = tr("Колір лінійки", "Ruler Color"),
                    swatches = highlightColors() + swatch(0xFF94A3B8.toInt(), "Сірий", "Gray"),
                    selectedColor = prefs.readingRulerColor,
                    onPicked = { prefs.readingRulerColor = it },
                ).apply { tag = "settings_reading_ruler_color" },
            )
            rulerRows.add(
                stepperRow(
                    label = tr("Прозорість", "Opacity"),
                    valueText = { "${prefs.readingRulerOpacityPct}%" },
                    onMinus = { prefs.readingRulerOpacityPct -= 5 },
                    onPlus = { prefs.readingRulerOpacityPct += 5 },
                ).apply { tag = "settings_reading_ruler_opacity" },
            )
        }
        host.addView(groupedCard(rulerRows))

        host.addView(sectionLabel(tr("Ілюстрації та діалоги", "Illustrations & Dialogue")))
        val dialogueRows = ArrayList<View>()
        dialogueRows.add(
            toggleRow(
                label = tr("Інвертувати зображення у темній темі", "Invert Images in Dark Mode"),
                subtitle = tr("Корисно для чорно-білих схем і діаграм", "Helpful for black-and-white diagrams"),
                initial = prefs.invertImagesInDark,
                onChanged = { prefs.invertImagesInDark = it },
            ),
        )
        dialogueRows.add(
            toggleRow(
                label = tr("Підсвічувати діалоги (— / «»)", "Highlight Dialogues (— / «»)"),
                subtitle = tr("Виділяти лише репліки прямої мови без слів автора", "Style only spoken dialogue spans, leaving attributions plain"),
                initial = prefs.highlightDialogues,
                onChanged = {
                    prefs.highlightDialogues = it
                    rebuildFullUi()
                },
            ).apply { tag = "settings_dialogue_highlight_toggle" },
        )
        if (prefs.highlightDialogues) {
            dialogueRows.add(
                toggleRow(
                    label = tr("Фон реплік", "Dialogue Background"),
                    subtitle = tr("М’яке тло під прямими репліками", "Subtle background tint behind spoken spans"),
                    initial = prefs.dialogueBackgroundEnabled,
                    onChanged = {
                        prefs.dialogueBackgroundEnabled = it
                        rebuildFullUi()
                    },
                ).apply { tag = "settings_dialogue_bg_toggle" },
            )
            if (prefs.dialogueBackgroundEnabled) {
                dialogueRows.add(
                    colorSwatchRow(
                        label = tr("Колір фону реплік", "Background Color"),
                        swatches = listOf(themeSwatch(p.accentBlue)) + highlightColors(),
                        selectedColor = prefs.dialogueBackgroundColor,
                        onPicked = { prefs.dialogueBackgroundColor = it },
                    ).apply { tag = "settings_dialogue_bg_color" },
                )
            }
            dialogueRows.add(
                colorSwatchRow(
                    label = tr("Колір тексту реплік", "Text Color"),
                    swatches = listOf(
                        themeSwatch(p.primaryText),
                        swatch(0xFF60A5FA.toInt(), "Блакитний", "Light blue"),
                        swatch(0xFF2DD4BF.toInt(), "Бірюзовий", "Turquoise"),
                        swatch(0xFFF59E0B.toInt(), "Бурштиновий", "Amber"),
                        swatch(0xFFF472B6.toInt(), "Рожевий", "Pink"),
                        swatch(0xFF4ADE80.toInt(), "Зелений", "Green"),
                    ),
                    selectedColor = prefs.dialogueTextColor,
                    onPicked = { prefs.dialogueTextColor = it },
                ).apply { tag = "settings_dialogue_text_color" },
            )
            val weightLabels = mapOf(
                "NORMAL" to tr("Звичайний", "Normal"),
                "MEDIUM" to tr("Напівжирний", "Medium"),
                "BOLD" to tr("Жирний", "Bold"),
            )
            dialogueRows.add(
                pickerRow(
                    label = tr("Насиченість тексту реплік", "Dialogue Font Weight"),
                    currentLabel = { weightLabels[prefs.dialogueFontWeight] ?: tr("Звичайний", "Normal") },
                    options = listOf(
                        "NORMAL" to tr("Звичайний", "Normal"),
                        "MEDIUM" to tr("Напівжирний", "Medium"),
                        "BOLD" to tr("Жирний", "Bold"),
                    ),
                    selectedKey = { prefs.dialogueFontWeight },
                    onPicked = { prefs.dialogueFontWeight = it },
                ).apply { tag = "settings_dialogue_weight" },
            )
        }
        host.addView(groupedCard(dialogueRows))
    }

    private enum class CustomColorRole { BACKGROUND, TEXT, ACCENT }

    private fun contrastBadgeText(assessment: ContrastAssessment): String {
        val ratio = String.format(Locale.US, "%.1f:1", assessment.textRatio)
        val accentRatio = String.format(Locale.US, "%.1f:1", assessment.accentRatio)
        val levelLabel = when (assessment.textLevel) {
            WcagContrastLevel.AAA -> tr("WCAG AAA · відмінно", "WCAG AAA · excellent")
            WcagContrastLevel.AA -> tr("WCAG AA · добре", "WCAG AA · good")
            WcagContrastLevel.LARGE_TEXT -> tr("⚠ Низький контраст (лише великий шрифт)", "⚠ Low contrast (large text only)")
            WcagContrastLevel.LOW -> tr("⚠ Низький контраст — важко читати", "⚠ Low contrast — hard to read")
        }
        val accentLabel = tr("Акцент $accentRatio", "Accent $accentRatio")
        return "$ratio · $levelLabel · $accentLabel"
    }

    private fun renderCustomReaderPaletteSection(host: LinearLayout) {
        host.addView(sectionLabel(tr("Власна палітра читача", "Custom Reader Palette")))

        val previewBg = if (prefs.effectiveReaderCustomPaletteActive) prefs.readerCustomBgColor else p.canvasBg
        val previewText = if (prefs.effectiveReaderCustomPaletteActive) prefs.readerCustomTextColor else p.primaryText
        val previewAccent = if (prefs.effectiveReaderCustomPaletteActive) prefs.readerCustomAccentColor else p.accentBlue
        val assessment = ReaderCustomPalettePolicy.assessContrast(previewBg, previewText, previewAccent)

        // Live preview card with active texture/image + dimming veil
        val previewFrame = FrameLayout(this).apply {
            tag = "custom_palette_live_preview"
            background = UiTheme.rounded(previewBg, d(14).toFloat(), strokeColor = p.divider, strokeWidthPx = 1)
            clipToOutline = true
        }
        val activeBg = ReaderBackgroundStore.loadActiveBackground(this, prefs)
        if (activeBg != null) {
            val previewBgIv = ImageView(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (activeBg.tiledDrawable != null) {
                    background = activeBg.tiledDrawable
                } else if (activeBg.bitmap != null) {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(activeBg.bitmap)
                }
            }
            val previewDimView = View(this).apply {
                setBackgroundColor(
                    ReaderCustomPalettePolicy.dimmingScrimArgb(previewBg, prefs.readerBackgroundDimming)
                )
            }
            previewFrame.addView(previewBgIv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            previewFrame.addView(previewDimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val previewContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(14), d(16), d(14))
            addView(TextView(context).apply {
                text = tr("Розділ 1 · Попередній перегляд", "Chapter 1 · Live Preview")
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(previewAccent)
            })
            addView(TextView(context).apply {
                text = tr(
                    "Тихі сторінки книги читаються легко, коли контраст тексту достатній.",
                    "Quiet pages stay effortless to read when text contrast is strong.",
                )
                textSize = 15f
                setTextColor(previewText)
                setPadding(0, d(6), 0, d(10))
            })
            val badgeBg = if (assessment.isLowTextContrast) 0xFF8C1D18.toInt() else 0xFF1B5E20.toInt()
            addView(TextView(context).apply {
                tag = "custom_palette_contrast_badge"
                text = contrastBadgeText(assessment)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                setPadding(d(10), d(6), d(10), d(6))
                background = UiTheme.rounded(badgeBg, d(10).toFloat())
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        previewFrame.addView(previewContent, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        host.addView(previewFrame, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = d(10)
        })

        fun colorEditorRow(role: CustomColorRole, label: String, color: Int, viewTag: String): LinearLayout {
            val hex = ReaderCustomPalettePolicy.formatHexColor(color)
            return LinearLayout(this).apply {
                tag = viewTag
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = d(52)
                isClickable = true
                isFocusable = true
                setPadding(d(16), d(10), d(14), d(10))
                addView(View(context).apply {
                    background = UiTheme.rounded(color, d(8).toFloat(), strokeColor = p.divider, strokeWidthPx = 1)
                }, LinearLayout.LayoutParams(d(28), d(28)).apply { rightMargin = d(12) })
                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply {
                        text = label
                        textSize = 15f
                        setTextColor(p.primaryText)
                    })
                    addView(TextView(context).apply {
                        text = hex
                        textSize = 12f
                        setTextColor(p.secondaryText)
                    })
                }
                addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(TextView(context).apply {
                    text = tr("Змінити", "Edit")
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(p.accentBlue)
                })
                setOnClickListener { showReaderColorPickerDialog(role) }
            }
        }

        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Увімкнути власну палітру читача", "Use custom Reader palette"),
                subtitle = tr("Лише для читача; палітра бібліотеки не змінюється", "Reader only; Library palette stays unchanged"),
                initial = prefs.effectiveReaderCustomPaletteActive,
                onChanged = { enabled ->
                    if (enabled) {
                        prefs.readerThemeFollowsLibrary = false
                        prefs.readerCustomPaletteEnabled = true
                    } else {
                        prefs.readerCustomPaletteEnabled = false
                    }
                    rebuildFullUi()
                },
            ).apply { tag = "toggle_custom_reader_palette" },
            colorEditorRow(CustomColorRole.BACKGROUND, tr("Колір фону", "Background color"), prefs.readerCustomBgColor, "custom_color_bg"),
            colorEditorRow(CustomColorRole.TEXT, tr("Колір тексту", "Text color"), prefs.readerCustomTextColor, "custom_color_text"),
            colorEditorRow(CustomColorRole.ACCENT, tr("Колір акценту", "Accent color"), prefs.readerCustomAccentColor, "custom_color_accent"),
        )))
    }

    private fun showReaderColorPickerDialog(role: CustomColorRole) {
        val roleTitle = when (role) {
            CustomColorRole.BACKGROUND -> tr("Колір фону читача", "Reader Background Color")
            CustomColorRole.TEXT -> tr("Колір тексту читача", "Reader Text Color")
            CustomColorRole.ACCENT -> tr("Колір акценту читача", "Reader Accent Color")
        }
        var currentColor = when (role) {
            CustomColorRole.BACKGROUND -> prefs.readerCustomBgColor
            CustomColorRole.TEXT -> prefs.readerCustomTextColor
            CustomColorRole.ACCENT -> prefs.readerCustomAccentColor
        }
        val swatches = when (role) {
            CustomColorRole.BACKGROUND -> intArrayOf(
                0xFFFFFFFF.toInt(), 0xFFF6EFE0.toInt(), 0xFFEDE4D3.toInt(), 0xFFE8F0E6.toInt(), 0xFF2B2B2E.toInt(),
                0xFF161618.toInt(), 0xFF000000.toInt(), 0xFF1D241C.toInt(), 0xFF131B26.toInt(), 0xFF2E3440.toInt(),
            )
            CustomColorRole.TEXT -> intArrayOf(
                0xFF141416.toInt(), 0xFF2B2219.toInt(), 0xFF1F2D24.toInt(), 0xFF333333.toInt(), 0xFF555555.toInt(),
                0xFFFFFFFF.toInt(), 0xFFF2F2F7.toInt(), 0xFFE2ECE0.toInt(), 0xFFE8F0FA.toInt(), 0xFFD8DEE9.toInt(),
            )
            CustomColorRole.ACCENT -> intArrayOf(
                0xFF2962FF.toInt(), 0xFFB06824.toInt(), 0xFF2E7D32.toInt(), 0xFFC2185B.toInt(), 0xFF6A1B9A.toInt(),
                0xFF5E9BFF.toInt(), 0xFF7CC874.toInt(), 0xFFE86A82.toInt(), 0xFF88C0D0.toInt(), 0xFFFFB74D.toInt(),
            )
        }

        val pal = p
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(14), d(16), d(10))
        }

        val previewCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(12), d(14), d(12))
        }
        val previewAccentTv = TextView(this).apply {
            text = tr("Розділ 1 · Зразок", "Chapter 1 · Sample")
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        val previewBodyTv = TextView(this).apply {
            text = tr("Швидкий попередній перегляд контрасту тексту.", "Live text contrast preview.")
            textSize = 14f
            setPadding(0, d(4), 0, d(8))
        }
        val contrastTv = TextView(this).apply {
            tag = "color_picker_contrast_readout"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(d(10), d(5), d(10), d(5))
        }
        previewCard.addView(previewAccentTv)
        previewCard.addView(previewBodyTv)
        previewCard.addView(contrastTv)
        col.addView(previewCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(12) })

        val hexInput = android.widget.EditText(this).apply {
            tag = "color_picker_hex_input"
            hint = "#RRGGBB"
            setText(ReaderCustomPalettePolicy.formatHexColor(currentColor))
            setTextColor(pal.primaryText)
            setHintTextColor(pal.mutedText)
            isSingleLine = true
            background = UiTheme.rounded(pal.cardBg, d(10).toFloat(), strokeColor = pal.divider, strokeWidthPx = 1)
            setPadding(d(12), d(10), d(12), d(10))
        }
        val hexErrorTv = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFD32F2F.toInt())
            visibility = View.GONE
            setPadding(d(4), d(4), d(4), 0)
        }
        col.addView(hexInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(hexErrorTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })

        var updatingUi = false
        val seekBars = ArrayList<android.widget.SeekBar>(3)
        val channelLabels = ArrayList<TextView>(3)

        fun refreshDialogPreview(syncHex: Boolean, syncSliders: Boolean) {
            updatingUi = true
            val bg = if (role == CustomColorRole.BACKGROUND) currentColor else prefs.readerCustomBgColor
            val tx = if (role == CustomColorRole.TEXT) currentColor else prefs.readerCustomTextColor
            val ac = if (role == CustomColorRole.ACCENT) currentColor else prefs.readerCustomAccentColor
            val assess = ReaderCustomPalettePolicy.assessContrast(bg, tx, ac)
            previewCard.background = UiTheme.rounded(bg, d(12).toFloat(), strokeColor = pal.divider, strokeWidthPx = 1)
            previewAccentTv.setTextColor(ac)
            previewBodyTv.setTextColor(tx)
            contrastTv.text = contrastBadgeText(assess)
            contrastTv.background = UiTheme.rounded(
                if (assess.isLowTextContrast) 0xFF8C1D18.toInt() else 0xFF1B5E20.toInt(),
                d(8).toFloat(),
            )
            if (syncHex) {
                val formatted = ReaderCustomPalettePolicy.formatHexColor(currentColor)
                if (hexInput.text?.toString() != formatted) {
                    hexInput.setText(formatted)
                    hexInput.setSelection(formatted.length)
                }
                hexErrorTv.visibility = View.GONE
            }
            if (syncSliders && seekBars.size == 3) {
                val r = Color.red(currentColor)
                val g = Color.green(currentColor)
                val b = Color.blue(currentColor)
                seekBars[0].progress = r
                seekBars[1].progress = g
                seekBars[2].progress = b
                channelLabels[0].text = "R $r"
                channelLabels[1].text = "G $g"
                channelLabels[2].text = "B $b"
            }
            updatingUi = false
        }

        // Swatch grid (2 rows of 5)
        for (rowStart in 0 until swatches.size step 5) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            for (i in rowStart until minOf(rowStart + 5, swatches.size)) {
                val swatchColor = swatches[i]
                val swatchBtn = View(this).apply {
                    isClickable = true
                    isFocusable = true
                    contentDescription = ReaderCustomPalettePolicy.formatHexColor(swatchColor)
                    background = UiTheme.rounded(swatchColor, d(10).toFloat(), strokeColor = pal.divider, strokeWidthPx = 1)
                    setOnClickListener {
                        currentColor = swatchColor
                        refreshDialogPreview(syncHex = true, syncSliders = true)
                    }
                }
                row.addView(swatchBtn, LinearLayout.LayoutParams(0, d(40), 1f).apply {
                    if (i > rowStart) leftMargin = d(8)
                })
            }
            col.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })
        }

        // RGB sliders
        val names = listOf("R", "G", "B")
        val initialVals = listOf(Color.red(currentColor), Color.green(currentColor), Color.blue(currentColor))
        for (idx in 0 until 3) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val labelTv = TextView(this).apply {
                text = "${names[idx]} ${initialVals[idx]}"
                textSize = 13f
                setTextColor(pal.secondaryText)
                minWidth = d(54)
            }
            val sb = android.widget.SeekBar(this).apply {
                max = 255
                progress = initialVals[idx]
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                        if (updatingUi) return
                        val r = seekBars[0].progress
                        val g = seekBars[1].progress
                        val b = seekBars[2].progress
                        currentColor = Color.rgb(r, g, b)
                        channelLabels[0].text = "R $r"
                        channelLabels[1].text = "G $g"
                        channelLabels[2].text = "B $b"
                        refreshDialogPreview(syncHex = true, syncSliders = false)
                    }
                    override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
                })
            }
            channelLabels.add(labelTv)
            seekBars.add(sb)
            row.addView(labelTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            row.addView(sb, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            col.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })
        }

        hexInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updatingUi) return
                val parsed = ReaderCustomPalettePolicy.parseHexColor(s?.toString())
                if (parsed != null) {
                    currentColor = parsed
                    hexErrorTv.visibility = View.GONE
                    refreshDialogPreview(syncHex = false, syncSliders = true)
                } else {
                    hexErrorTv.text = tr("Введіть колір у форматі #RRGGBB", "Enter a valid #RRGGBB hex color")
                    hexErrorTv.visibility = View.VISIBLE
                }
            }
        })

        refreshDialogPreview(syncHex = true, syncSliders = true)

        val scroll = ScrollView(this).apply { addView(col) }
        val builder = UiTheme.dialogBuilder(this, pal)
            .setTitle(roleTitle)
            .setView(scroll)
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                val finalColor = ReaderCustomPalettePolicy.parseHexColor(hexInput.text?.toString()) ?: currentColor
                prefs.readerThemeFollowsLibrary = false
                prefs.readerCustomPaletteEnabled = true
                when (role) {
                    CustomColorRole.BACKGROUND -> prefs.readerCustomBgColor = finalColor
                    CustomColorRole.TEXT -> prefs.readerCustomTextColor = finalColor
                    CustomColorRole.ACCENT -> prefs.readerCustomAccentColor = finalColor
                }
                rebuildFullUi()
            }
        UiTheme.showThemedDialog(builder, pal)
    }

    private fun renderReaderBackgroundSection(host: LinearLayout) {
        host.addView(sectionLabel(tr("Фон сторінки читача", "Reader Surface Background")))

        val activeMode = prefs.effectiveReaderBackgroundMode
        val storedMode = ReaderBackgroundMode.fromKey(prefs.readerBackgroundMode)
        val hasLocalPath = !prefs.readerBackgroundImagePath.isNullOrBlank()
        val hasValidLocal = ReaderBackgroundStore.hasValidStoredLocalImage(prefs)

        val modeChoices = listOf(
            ReaderBackgroundMode.NONE to tr("Без фону", "None"),
            ReaderBackgroundMode.TEXTURE_PAPER to tr("Папір", "Paper"),
            ReaderBackgroundMode.TEXTURE_LINEN to tr("Льон", "Linen"),
            ReaderBackgroundMode.TEXTURE_PARCHMENT to tr("Пергамент", "Parchment"),
        )
        val chipGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(12), d(14), d(12))
        }
        for (rowStart in 0 until modeChoices.size step 2) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in rowStart until minOf(rowStart + 2, modeChoices.size)) {
                val (mode, label) = modeChoices[i]
                val selected = activeMode == mode
                val chip = TextView(this).apply {
                    tag = "bg_mode_${mode.key}"
                    text = label
                    textSize = 14f
                    gravity = Gravity.CENTER
                    minimumHeight = d(48)
                    setPadding(d(10), d(10), d(10), d(10))
                    isSelected = selected
                    setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (selected) p.accentBlue else p.primaryText)
                    background = UiTheme.rounded(
                        if (selected) p.activeCardBg else p.sheetBg,
                        d(12).toFloat(),
                        strokeColor = if (selected) p.accentBlue else p.divider,
                        strokeWidthPx = if (selected) d(2) else 1,
                    )
                    setOnClickListener {
                        if (mode != ReaderBackgroundMode.NONE) {
                            prefs.readerThemeFollowsLibrary = false
                        }
                        prefs.readerBackgroundMode = mode.key
                        rebuildFullUi()
                    }
                }
                row.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (i > rowStart) leftMargin = d(8)
                })
            }
            chipGrid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (rowStart > 0) topMargin = d(8)
            })
        }

        val imageSubtitle = when {
            activeMode == ReaderBackgroundMode.LOCAL_IMAGE && hasValidLocal ->
                tr("Активне · лише на фоні тексту (ілюстрації без змін)", "Active · reading surface only (illustrations unchanged)")
            storedMode == ReaderBackgroundMode.LOCAL_IMAGE && !hasValidLocal ->
                tr("Файл недоступний — використовується суцільний фон", "Image unavailable — using solid palette color")
            else ->
                tr("Обрати зображення з пристрою (ілюстрації залишаються без змін)", "Choose a local image (book illustrations stay intact)")
        }

        val bgRows = mutableListOf<View>(
            chipGrid,
            actionRow(
                label = tr("Локальне фонове зображення", "Local background image"),
                subtitle = imageSubtitle,
                trailing = tr("Обрати", "Choose"),
                onClick = { launchAddonFilePicker(REQ_IMPORT_READER_BG, "image/*") },
            ).apply { tag = "action_import_bg_image" },
        )

        if (hasLocalPath || storedMode == ReaderBackgroundMode.LOCAL_IMAGE) {
            bgRows.add(
                actionRow(
                    label = tr("Видалити фонове зображення", "Remove background image"),
                    subtitle = tr("Видаляє збережену копію та повертає суцільний фон", "Deletes saved copy and returns to solid background"),
                    trailing = tr("Видалити", "Remove"),
                    onClick = {
                        ReaderBackgroundStore.removeLocalImage(this, prefs)
                        rebuildFullUi()
                    },
                ).apply { tag = "action_remove_bg_image" }
            )
        }

        if (activeMode != ReaderBackgroundMode.NONE) {
            bgRows.add(
                stepperRow(
                    label = tr("Приглушення фону", "Background dimming"),
                    valueText = { "${prefs.readerBackgroundDimming}%" },
                    onMinus = {
                        prefs.readerBackgroundDimming -= ReaderCustomPalettePolicy.DIMMING_STEP_PERCENT
                        rebuildFullUi()
                    },
                    onPlus = {
                        prefs.readerBackgroundDimming += ReaderCustomPalettePolicy.DIMMING_STEP_PERCENT
                        rebuildFullUi()
                    },
                ).apply { tag = "reader_bg_dimming_row" }
            )
        }

        host.addView(groupedCard(bgRows).apply { tag = "reader_background_card" })
    }

    private fun importReaderBackgroundFromUri(uri: Uri) {
        val context = applicationContext
        Thread({
            val result = ReaderBackgroundStore.importFromUri(context, uri, prefs)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                when (result) {
                    is ReaderBackgroundStore.ImportResult.Success -> {
                        Toast.makeText(
                            this,
                            tr("Фонове зображення застосовано (${result.width}×${result.height})", "Background image applied (${result.width}×${result.height})"),
                            Toast.LENGTH_SHORT,
                        ).show()
                        rebuildFullUi()
                    }
                    is ReaderBackgroundStore.ImportResult.TooLarge -> {
                        Toast.makeText(
                            this,
                            tr("Зображення занадто велике (ліміт 20 МБ / 64 МП).", "Image is too large (20 MB / 64 MP limit)."),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    is ReaderBackgroundStore.ImportResult.InvalidImage -> {
                        Toast.makeText(
                            this,
                            tr("Не вдалося прочитати зображення — використано суцільний фон.", "Could not decode image — keeping solid background."),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }, "HolosReaderBgImport").start()
    }

    // ==================== TAB 3: BEHAVIOR ====================
    private fun renderBehaviorTab(host: LinearLayout) {
        host.addView(sectionLabel(tr("Мова інтерфейсу", "Interface Language")))
        host.addView(groupedCard(listOf(
            pickerRow(
                label = tr("Мова додатка", "App Language"),
                currentLabel = { AppStrings.languageDisplayName(this, prefs.appLanguage) },
                options = listOf(
                    AppStrings.LANG_SYSTEM to tr("Системна (авто)", "System (auto)"),
                    AppStrings.LANG_UK to "Українська",
                    AppStrings.LANG_EN to "English",
                ),
                selectedKey = {
                    when (val saved = prefs.appLanguage) {
                        AppStrings.LANG_UK, AppStrings.LANG_EN -> saved
                        else -> AppStrings.LANG_SYSTEM
                    }
                },
                itemIcon = { key ->
                    when (key) {
                        AppStrings.LANG_UK -> R.drawable.ic_flag_uk
                        AppStrings.LANG_EN -> R.drawable.ic_flag_gb
                        else -> R.drawable.ic_language_system
                    }
                },
                tintItemIcon = { it == AppStrings.LANG_SYSTEM },
                onPicked = {
                    prefs.appLanguage = it
                    rebuildFullUi()
                },
            )
        )))

        host.addView(sectionLabel(tr("Навігація та прокрутка", "Navigation & Scrolling")))
        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Приховати смугу прокрутки", "Hide Scrollbar"),
                initial = prefs.hideScrollbar,
                onChanged = { prefs.hideScrollbar = it },
            ),
            toggleRow(
                label = tr("Гортати кнопками гучності", "Volume Key Scrolling"),
                subtitle = tr("Гучність +/− плавно прокручує сторінку в читалці", "Volume +/− smoothly scrolls pages"),
                initial = prefs.volumeKeyScroll,
                onChanged = { prefs.volumeKeyScroll = it },
            ),
            toggleRow(
                label = tr("Автоперехід на наступний розділ", "Auto-Advance Chapter"),
                subtitle = tr(
                    "Після завершення озвучення розділу автоматично починати наступний",
                    "Automatically continue TTS into the next chapter",
                ),
                initial = prefs.autoAdvanceChapter,
                onChanged = { prefs.autoAdvanceChapter = it },
            ),
            stepperRow(
                label = tr("Швидкість автопрокрутки", "Auto-Scroll Speed"),
                valueText = { "${prefs.autoScrollSpeed}×" },
                onMinus = { prefs.autoScrollSpeed -= 1 },
                onPlus = { prefs.autoScrollSpeed += 1 },
            ),
        )))

        host.addView(sectionLabel(tr("Прослуховування", "Listening")))
        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Затихання перед сном", "Sleep-timer fade"),
                subtitle = tr(
                    "Останні 15 секунд таймера гучність озвучення спадає до тиші",
                    "The last 15 seconds of the sleep timer fade the narration out",
                ),
                initial = prefs.sleepFadeEnabled,
                onChanged = { prefs.sleepFadeEnabled = it },
            ),
            toggleRow(
                label = tr("М’який старт і пауза", "Soft play and pause"),
                subtitle = tr(
                    "Коротке наростання гучності, щоб не клацало",
                    "A short volume ramp so play and pause do not click",
                ),
                initial = prefs.audioEdgeFadeEnabled,
                onChanged = { prefs.audioEdgeFadeEnabled = it },
            ),
            toggleRow(
                label = tr("Повтор абзацу після довгої паузи", "Replay paragraph after a long pause"),
                subtitle = tr(
                    "Якщо пауза довша за 2 хвилини, абзац починається спочатку",
                    "A pause longer than 2 minutes replays the current paragraph",
                ),
                initial = prefs.smartResumeEnabled,
                onChanged = { prefs.smartResumeEnabled = it },
            ),
            toggleRow(
                label = tr("Пауза між розділами", "Pause between chapters"),
                subtitle = tr(
                    "Близько 0,8 с тиші перед автопереходом",
                    "About 0.8s of quiet before the next chapter starts",
                ),
                initial = prefs.chapterPauseEnabled,
                onChanged = { prefs.chapterPauseEnabled = it },
            ),
            toggleRow(
                label = tr("Тихий сигнал нового розділу", "Quiet chapter chime"),
                subtitle = tr(
                    "Короткий тихий тон. Вимкнено за замовчуванням",
                    "A short quiet tone. Off by default",
                ),
                initial = prefs.chapterToneEnabled,
                onChanged = { prefs.chapterToneEnabled = it },
            ),
        )))

        host.addView(sectionLabel(tr("Читання та жести", "Reading & Gestures")))
        host.addView(groupedCard(listOf(
            pickerRow(
                label = tr("Режим верстки", "Reading layout"),
                subtitle = tr(
                    "Прокрутка або сторінкова верстка з адаптивним розворотом на широких екранах",
                    "Scroll or paginated reflow with adaptive two-page spreads on wide screens",
                ),
                currentLabel = {
                    when (prefs.readerLayoutModeEnum) {
                        ReaderLayoutMode.SCROLL -> tr("Прокрутка", "Scroll")
                        ReaderLayoutMode.PAGINATED -> tr("Сторінки (1 стор.)", "Paginated (1 page)")
                        ReaderLayoutMode.PAGINATED_ADAPTIVE -> tr("Розворот (1–2 стор.)", "Adaptive spread (1–2 pages)")
                    }
                },
                options = listOf(
                    ReaderLayoutMode.SCROLL.key to tr("Прокрутка", "Scroll"),
                    ReaderLayoutMode.PAGINATED.key to tr("Сторінки (1 стор.)", "Paginated (1 page)"),
                    ReaderLayoutMode.PAGINATED_ADAPTIVE.key to tr("Розворот (1–2 стор.)", "Adaptive spread (1–2 pages)"),
                ),
                selectedKey = { prefs.readerLayoutMode },
                onPicked = { prefs.readerLayoutMode = it },
            ).apply { tag = "settings_picker_layout_mode" },
            toggleRow(
                label = tr("Прокрутка зонами натискання", "Tap-zone page scroll"),
                subtitle = tr("Верхня/нижня зони гортають екран; центр керує панелями", "Top/bottom zones page-scroll; center toggles chrome"),
                initial = prefs.tapZoneScrollEnabled,
                onChanged = { prefs.tapZoneScrollEnabled = it },
            ).apply { tag = "settings_toggle_tap_zone_scroll" },
            toggleRow(
                label = tr("Гортання розділів свайпом", "Swipe between chapters"),
                subtitle = tr(
                    "Горизонтальний свайп переходить між розділами; краї екрана залишено для системного жесту «Назад»",
                    "Horizontal swipe moves between chapters; screen edges stay reserved for system Back",
                ),
                initial = prefs.chapterSwipeEnabled,
                onChanged = { prefs.chapterSwipeEnabled = it },
            ).apply { tag = "settings_toggle_chapter_swipe" },
            pickerRow(
                label = tr("Анімація переходу розділів", "Chapter Pull Animation"),
                subtitle = tr(
                    "Стиль індикатора при потягуванні вгору або вниз",
                    "Overscroll indicator style when pulling to next or previous chapter",
                ),
                currentLabel = {
                    if (prefs.chapterPullStyle == "PROGRESS_RING_POP") {
                        tr("Кільце прогресу", "Progress Ring & Pop")
                    } else {
                        tr("Еластична капсула", "Elastic Capsule & Badge")
                    }
                },
                options = listOf(
                    "ELASTIC_CAPSULE_BADGE" to tr("Еластична капсула", "Elastic Capsule & Badge"),
                    "PROGRESS_RING_POP" to tr("Кільце прогресу", "Progress Ring & Pop"),
                ),
                selectedKey = {
                    if (prefs.chapterPullStyle == "PROGRESS_RING_POP") "PROGRESS_RING_POP" else "ELASTIC_CAPSULE_BADGE"
                },
                itemIcon = {
                    if (it == "PROGRESS_RING_POP") R.drawable.ic_chapter_pull_ring else R.drawable.ic_chapter_pull_capsule
                },
                onPicked = { prefs.chapterPullStyle = it },
            ),
            toggleRow(
                label = tr("Скільки ще читати", "Time left in chapter"),
                subtitle = tr(
                    "Оцінка хвилин у нижньому лічильнику",
                    "A minute estimate in the footer",
                ),
                initial = prefs.showChapterTimeLeft,
                onChanged = { prefs.showChapterTimeLeft = it },
            ),
            toggleRow(
                label = tr("Годинник і заряд у повноекранному режимі", "Fullscreen clock & battery"),
                subtitle = tr(
                    "Компактний індикатор часу й батареї внизу, коли системна панель прихована",
                    "Compact time and battery indicator in the footer while system bars are hidden",
                ),
                initial = prefs.fullscreenStatusOverlayEnabled,
                onChanged = { prefs.fullscreenStatusOverlayEnabled = it },
            ).apply { tag = "settings_toggle_fullscreen_status" },
        )))

        host.addView(sectionLabel(tr("E-Ink та анімації", "E-Ink & Motion")))
        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Профіль E-Ink (мінімум анімацій)", "E-Ink low-motion profile"),
                subtitle = tr(
                    "Високий монохромний контраст, без анімацій і зайвих перемалювань, статичні кнопки сторінок",
                    "High-contrast monochrome palette, no animations or redundant redraws, static page controls",
                ),
                initial = prefs.eInkModeEnabled,
                onChanged = { prefs.eInkModeEnabled = it },
            ).apply { tag = "settings_toggle_eink_mode" },
            toggleRow(
                label = tr("Статичні кнопки сторінок", "Static page buttons"),
                subtitle = tr(
                    "Показувати кнопки «Назад / Далі» для E-Ink та TalkBack без свайпів",
                    "Show Previous / Next page buttons for E-Ink and TalkBack without gestures",
                ),
                initial = prefs.eInkStaticControlsEnabled,
                onChanged = { prefs.eInkStaticControlsEnabled = it },
            ).apply { tag = "settings_toggle_eink_static_controls" },
            toggleRow(
                label = tr("Інвертувати клавіші гучності", "Invert volume page keys"),
                subtitle = tr(
                    "Гучність + гортає вперед, Гучність − назад (коли озвучення не грає)",
                    "Volume Up turns forward, Volume Down turns back (when audio is not playing)",
                ),
                initial = prefs.eInkVolumeKeysInverted,
                onChanged = { prefs.eInkVolumeKeysInverted = it },
            ).apply { tag = "settings_toggle_eink_invert_volume" },
            toggleRow(
                label = tr("Зменшити анімації", "Reduce motion"),
                subtitle = tr("Також автоматично враховує системне вимкнення анімацій", "Also follows Android's system animator scale setting"),
                initial = prefs.reduceMotionEnabled,
                onChanged = { prefs.reduceMotionEnabled = it },
            ),
        )))

        host.addView(sectionLabel(tr("Затишок та облік", "Comfort & Tracking")))
        val idleTimeoutRow = stepperRow(
            label = tr("Таймаут неактивності", "Idle timeout"),
            valueText = { "${prefs.readingInactivityTimeoutSec / 60} ${tr("хв", "min")}" },
            onMinus = {
                if (!prefs.readingTimeTrackingEnabled) return@stepperRow
                val cur = prefs.readingInactivityTimeoutSec / 60
                val next = listOf(1, 3, 5, 10).lastOrNull { it < cur } ?: 1
                prefs.readingInactivityTimeoutSec = next * 60
            },
            onPlus = {
                if (!prefs.readingTimeTrackingEnabled) return@stepperRow
                val cur = prefs.readingInactivityTimeoutSec / 60
                val next = listOf(1, 3, 5, 10).firstOrNull { it > cur } ?: 10
                prefs.readingInactivityTimeoutSec = next * 60
            },
        )
        setStepperRowEnabled(idleTimeoutRow, prefs.readingTimeTrackingEnabled)
        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Легка вібрація", "Gentle haptics"),
                subtitle = tr(
                    "Закладка, край розділу і відпускання повзунка",
                    "Bookmark, chapter edge and slider release",
                ),
                initial = prefs.hapticFeedback,
                onChanged = { prefs.hapticFeedback = it },
            ),
            toggleRow(
                label = tr("Облік часу читання", "Track reading time"),
                subtitle = tr("Зупиняти облік після неактивності; накопичена історія зберігається", "Pause accounting while idle; existing history is preserved"),
                initial = prefs.readingTimeTrackingEnabled,
                onChanged = { enabled ->
                    prefs.readingTimeTrackingEnabled = enabled
                    setStepperRowEnabled(idleTimeoutRow, enabled)
                },
            ),
            idleTimeoutRow,
            toggleRow(
                label = tr("Тема читача як у бібліотеці", "Reader follows library theme"),
                subtitle = tr("Вимкніть, щоб обрати окремий пресет теми для читача", "Turn off to keep an independent theme preset for the reader"),
                initial = prefs.readerThemeFollowsLibrary,
                onChanged = { follow ->
                    if (follow) {
                        prefs.readerThemeFollowsLibrary = true
                    } else if (prefs.readerThemeOverride == null) {
                        prefs.readerThemeOverride = prefs.theme
                    } else {
                        prefs.readerThemeFollowsLibrary = false
                    }
                },
            ),
            toggleRow(
                label = tr("Теплий нічний відтінок", "Warm night tint"),
                subtitle = tr(
                    "Легкий бурштиновий шар поверх тексту. Вимкнено за замовчуванням",
                    "A light amber wash over the text. Off by default",
                ),
                initial = prefs.warmNightTint,
                onChanged = { prefs.warmNightTint = it },
            ),
            toggleRow(
                label = tr("Підсвітити, де зупинились", "Pulse where you left off"),
                subtitle = tr(
                    "Якщо книгу не відкривали кілька годин, абзац м’яко підсвічується",
                    "If the book was closed for hours, the paragraph glows briefly",
                ),
                initial = prefs.continuePulse,
                onChanged = { prefs.continuePulse = it },
            ),
        )))

        host.addView(sectionLabel(tr("Пристрій", "Device")))
        host.addView(groupedCard(listOf(
            toggleRow(
                label = tr("Не вимикати екран під час читання", "Keep Screen Awake"),
                initial = prefs.keepScreenAwake,
                onChanged = { prefs.keepScreenAwake = it },
            ),
            toggleRow(
                label = tr("Повноекранний режим", "Fullscreen Mode"),
                subtitle = tr("Приховувати системний статус-бар у читалці", "Hide system status bar while reading"),
                initial = prefs.fullscreenMode,
                onChanged = { prefs.fullscreenMode = it },
            ),
            toggleRow(
                label = tr("Відкривати останню книгу при запуску", "Open Last Book on Launch"),
                initial = prefs.openLastBookOnStart,
                onChanged = { prefs.openLastBookOnStart = it },
            ),
        )))
    }

    // ==================== TAB 4: TTS ====================
    private fun refreshRemoteNarrationCapabilities(host: LinearLayout) {
        val settings = ReaderServerSettings(this)
        val endpoint = settings.forNarration() ?: return
        Thread({
            val capabilities = runCatching {
                ReaderApiV1(endpoint.origin, endpoint.token, applicationContext, endpoint.confirmedPlainLan).discover()
            }.getOrNull() ?: return@Thread
            runOnUiThread {
                if (!isDestroyed && !isFinishing && activeTabIndex == 4 && host.isAttachedToWindow &&
                    settings.isAllowed(endpoint) && settings.saveTested(endpoint, capabilities, endpoint)) {
                    refreshNarrationRows(host)
                }
            }
        }, "ReaderNarrationSettingsDiscovery").start()
    }

    private fun showServerModelInventory(settings: ReaderServerSettings, endpoint: ReaderServerSettings.Endpoint) {
        val request = com.holos.reader.remote.ReaderRequestCancellation()
        val dialog = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Моделі сервера", "Server Models"))
            .setMessage(tr("Отримуємо список моделей…", "Fetching the model list…"))
            .setPositiveButton(tr("Закрити", "Close"), null)
            .create()
        var closed = false
        dialog.setOnDismissListener { closed = true; request.disconnect() }
        UiTheme.showThemedDialog(dialog, prefs.theme)
        Thread({
            val result = runCatching {
                val caps = ReaderApiV1(endpoint.origin, endpoint.token, applicationContext, endpoint.confirmedPlainLan)
                    .discover(request)
                com.holos.reader.remote.formatServerModelInventory(caps, AppStrings.isEnglish(this))
            }
            runOnUiThread {
                if (!closed && !isFinishing && !isDestroyed && settings.isAllowed(endpoint)) {
                    dialog.setMessage(result.getOrElse {
                        tr("Не вдалося отримати список. Перевірте підключення в налаштуваннях сервера.",
                            "Could not fetch the model list. Check the connection in server settings.")
                    })
                }
            }
        }, "ReaderServerModels").start()
    }

    private fun refreshNarrationRows(host: LinearLayout) {
        val scroll = rootScroll
        val offset = scroll.scrollY
        renderDownloadStatus(ModelDownloadService.status)
        queueObserver(ModelDownloadService.queuedDownloads)
        if (ReaderServerSettings(this).forNarration() != null) downloadPopup?.dismiss()
        host.removeAllViews()
        renderTtsTab(host)
        scroll.post { if (scroll === rootScroll) scroll.scrollTo(0, offset) }
    }

    private fun remoteOptionStatus(title: String, detail: String, status: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(d(14), d(12), d(14), d(12))
        isScreenReaderFocusable = true
        addView(TextView(this@ReaderSettingsActivity).apply {
            text = "$title · $status"
            textSize = 14f
            setTextColor(p.primaryText)
        })
        addView(TextView(this@ReaderSettingsActivity).apply {
            text = detail
            textSize = 12f
            setTextColor(p.secondaryText)
        })
    }

    private fun renderTtsTab(host: LinearLayout) {
        val en = AppStrings.isEnglish(this)
        val remoteSettings = ReaderServerSettings(this)
        val remote = remoteSettings.forNarration()
        val activeModelId = prefs.selectedTtsModelId
        val probedReport = if (remote == null) HolosEngineHolder.loadValidProbeReport(this, activeModelId, prefs.cpuThreads) else null
        val liteRtReady = remote == null && LiteRtBundle.isInstalled(this)
        val liteRtActive = liteRtReady && activeModelId != TtsModelId.SUPERTONIC_3 &&
            prefs.onnxAccelerator == HolosEngineHolder.EP_LITERT

        fun confirmDeleteLiteRt() {
            val liteRtMb = String.format(Locale.US, "%.1f", LiteRtBundle.totalSizeBytes / (1024.0 * 1024.0))
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(tr("Видалити модель LiteRT?", "Delete LiteRT model?"))
                    .setMessage(tr(
                        "Локальні файли LiteRT (~$liteRtMb МБ) буде видалено. Їх можна завантажити повторно будь-коли.",
                        "Local LiteRT files (~$liteRtMb MB) will be deleted. You can re-download them anytime.",
                    ))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    .setPositiveButton(tr("Видалити", "Delete")) { _, _ ->
                        LiteRtBundle.deleteInstalled(applicationContext)
                        if (prefs.onnxAccelerator == HolosEngineHolder.EP_LITERT) {
                            prefs.onnxAccelerator = HolosEngineHolder.EP_AUTO
                        }
                        prefs.accelProbeReportJson = null
                        HolosEngineHolder.resetEngine()
                        rebuildFullUi(restoreTabFocus = true)
                    },
                prefs.theme,
            )
        }

        // When remote narration server is active, show server controls at the top.
        if (remote != null) {
            host.addView(sectionLabel(tr("Сервер озвучення", "Narration Server")))
            host.addView(groupedCard(listOf(
                actionRow(
                    label = tr("Сервер озвучення", "Narration server"),
                    subtitle = tr("Перевірити захищене підключення", "Check the secure connection"),
                    trailing = tr("Налаштувати ›", "Configure ›"),
                    onClick = {
                        ReaderServerDialog(this, prefs.theme).show {
                            if (!isDestroyed && !isFinishing && activeTabIndex == 4) refreshNarrationRows(host)
                        }
                    },
                ),
                pickerRow(
                    label = tr("Якість потоку сервера", "Server streaming quality"),
                    subtitle = remoteSettings.liveTransportPolicy().summary(en = AppStrings.isEnglish(this)),
                    currentLabel = { remoteSettings.liveTransportPolicy().label(en = AppStrings.isEnglish(this)) },
                    selectedKey = { remoteSettings.liveTransportPolicy().name },
                    options = listOf(
                        LiveTransportPolicy.AUTOMATIC.name to LiveTransportPolicy.AUTOMATIC.label(en = AppStrings.isEnglish(this)),
                        LiveTransportPolicy.DATA_SAVER.name to LiveTransportPolicy.DATA_SAVER.label(en = AppStrings.isEnglish(this)),
                        LiveTransportPolicy.HIGH_QUALITY.name to LiveTransportPolicy.HIGH_QUALITY.label(en = AppStrings.isEnglish(this)),
                    ),
                    onPicked = { key ->
                        val chosen = LiveTransportPolicy.fromPersisted(key).first
                        remoteSettings.setLiveTransportPolicy(chosen)
                        if (!isDestroyed && !isFinishing && activeTabIndex == 4) refreshNarrationRows(host)
                    },
                ).apply { tag = "settings_picker_streaming_quality" },
            )))
        }

        if (remote == null) {
            val activeSpec = TtsModelCatalog.byId(activeModelId)
            val modelReady = LiteRtBundle.canSelect(this, prefs, activeModelId) || HolosModelManager.isModelReady(this, activeModelId)

            host.addView(sectionLabel(tr("Модель озвучення", "TTS Voice Model")))
            val modelRows = ArrayList<View>()
            modelRows.add(
                actionRow(
                    label = tr("Активна модель TTS", "Active TTS Model"),
                    subtitle = if (liteRtActive) {
                        "HolosTTS GPU (LiteRT) · ★★★★★ 4.9/5"
                    } else {
                        "${activeSpec.displayName(en)} · ${activeSpec.qualityBadge}" +
                            if (modelReady) "" else tr(" (не завантажено)", " (not downloaded)")
                    },
                    trailing = tr("Змінити ›", "Change ›"),
                    onClick = {
                        ModelSelectorDialog.show(
                            activity = this,
                            prefs = prefs,
                            isFirstLaunch = false,
                            onLiteRtSelected = {
                                if (LiteRtBundle.isInstalled(this)) {
                                    if (prefs.selectedTtsModelId == TtsModelId.SUPERTONIC_3) {
                                        prefs.selectedTtsModelId = TtsModelId.HOLOS_FP32
                                    }
                                    prefs.onnxAccelerator = HolosEngineHolder.EP_LITERT
                                    HolosEngineHolder.resetEngine()
                                    Toast.makeText(
                                        this,
                                        tr("Обрано HolosTTS GPU (LiteRT)", "Switched to HolosTTS GPU (LiteRT)"),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    rebuildFullUi(restoreTabFocus = true)
                                } else {
                                    downloadLiteRtBundleDialog(autoActivate = true)
                                }
                            },
                            onLiteRtDelete = { confirmDeleteLiteRt() },
                        ) { chosenId ->
                            if (HolosModelManager.isModelReady(this, chosenId)) {
                                prefs.selectedTtsModelId = chosenId
                                if (prefs.onnxAccelerator == HolosEngineHolder.EP_LITERT) {
                                    prefs.onnxAccelerator = HolosEngineHolder.EP_AUTO
                                }
                                HolosEngineHolder.resetEngine()
                                val chosenSpec = TtsModelCatalog.byId(chosenId)
                                Toast.makeText(
                                    this,
                                    tr("Обрано ${chosenSpec.displayName(false)}", "Switched to ${chosenSpec.displayName(true)}"),
                                    Toast.LENGTH_SHORT,
                                ).show()
                                rebuildFullUi(restoreTabFocus = true)
                            } else {
                                downloadModelFromSettings(chosenId)
                            }
                        }
                    },
                )
            )
            modelRows.add(
                toggleRow(
                    label = tr("Попапи завантаження", "Download pop-ups"),
                    subtitle = tr("Прогрес завжди доступний у налаштуваннях", "Progress is always available in settings"),
                    initial = prefs.showModelDownloadPopup,
                    onChanged = { prefs.showModelDownloadPopup = it },
                )
            )
            if (activeModelId == TtsModelId.SUPERTONIC_3) {
                modelRows.add(
                    toggleRow(
                        label = tr("Вимова англійських слів (Експериментально)", "English Words Pronunciation (Experimental)"),
                        subtitle = tr(
                            "Озвучувати вбудовані англійські слова й терміни нативною англійською у Supertonic 3",
                            "Speak embedded English words & phrases natively via Supertonic 3 <en> mode",
                        ),
                        initial = prefs.supertonicEnglishPronunciation,
                        onChanged = { prefs.supertonicEnglishPronunciation = it },
                    )
                )
                modelRows.add(
                    stepperRow(
                        label = tr("Кроки якості Supertonic 3", "Supertonic 3 Quality Steps"),
                        valueText = { prefs.supertonicSteps.toString() },
                        onMinus = { prefs.supertonicSteps = prefs.supertonicSteps - 1 },
                        onPlus = { prefs.supertonicSteps = prefs.supertonicSteps + 1 },
                    )
                )
            }
            host.addView(groupedCard(modelRows))
        }

        // ── Card 1: Voice & Playback (or Server Narration) ──
        host.addView(sectionLabel(if (remote == null) tr("Голос і відтворення", "Voice & Playback")
            else tr("Серверне озвучення", "Server Narration")))
        val savedVoicePlan = remote?.let(remoteSettings::remoteVoicePlan)
        host.addView(groupedCard(listOf(
            if (remote == null) toggleRow(
                label = tr("Адаптивна озвучка (3 ролі)", "Adaptive Voices (3 Roles)"),
                subtitle = tr("Оповідач · [СИСТЕМА] · Діалоги (—)", "Narrator · [SYSTEM] · Dialogues (—)"),
                initial = prefs.adaptiveVoicesEnabled,
                onChanged = { prefs.adaptiveVoicesEnabled = it },
            ) else if (remoteSettings.overview()?.voiceCatalog != null ||
                remoteSettings.needsExplicitSingleVoice(remote)) remoteOptionStatus(
                tr("Адаптивні голоси сервера", "Adaptive server voices"),
                when {
                    remoteSettings.adaptiveVoiceWasRequested(remote) &&
                        (savedVoicePlan == null || remoteSettings.needsFlashSrChoice(remote) ||
                            !remoteSettings.canChooseVoiceWithEmotion(remote, savedVoicePlan)) -> tr(
                        "Збережені голоси більше не сумісні. Перевірте сервер або оберіть голоси знову.",
                        "Saved voices are no longer compatible. Check the server or choose voices again.",
                    )
                    savedVoicePlan?.isSingle == false -> tr(
                        "Активні. Використовуються голоси сервера для трьох ролей.",
                        "Active. Server voices are used for the three roles.",
                    )
                    savedVoicePlan?.isSingle == true -> {
                        val voice = savedVoicePlan.voiceIds.first()
                        tr("Один голос: $voice", "Single voice: $voice")
                    }
                    remoteSettings.compatibleRoleGroups(remote).isNotEmpty() -> tr(
                        "Ролі ще не збережено. Оберіть голоси для трьох ролей.",
                        "Roles are not saved yet. Choose voices for the three roles.",
                    )
                    remoteSettings.overview()?.voiceCatalog == null -> tr(
                        "Цей сервер пропонує один голос.", "This server offers one voice.",
                    )
                    else -> tr(
                        "Для ролей потрібні два голоси, сумісні з поточними параметрами.",
                        "Roles require two voices compatible with the current options.",
                    )
                },
                tr("У програвачі", "In player"),
            ) else remoteOptionStatus(
                tr("Голос сервера", "Server voice"),
                tr("Озвучення одним голосом; локальні налаштування не змінено.", "Single-voice narration; your on-device settings are unchanged."),
                tr("Один голос", "Single voice"),
            ),
            stepperRow(
                label = tr("Швидкість озвучення", "Speech Speed"),
                valueText = { String.format(Locale.US, "%.2f×", prefs.speechSpeed) },
                onMinus = { prefs.speechSpeed = ((prefs.speechSpeed * 20).toInt() - 1) / 20f },
                onPlus = { prefs.speechSpeed = ((prefs.speechSpeed * 20).toInt() + 1) / 20f },
            ),
            actionRow(
                label = tr("Словник наголосів (stress_user.txt)", "Stress Dictionary (stress_user.txt)"),
                subtitle = run {
                    val activeVoiceName = if (remote != null) {
                        val remoteId = savedVoicePlan?.voiceIds?.first() ?: remoteSettings.overview()?.voice?.name
                        remoteId?.let { HolosVoiceCatalog.displayName(com.holos.reader.remote.remoteVoiceLocalKey(it)) }
                            ?: tr("Голос сервера", "Server voice")
                    } else {
                        HolosVoiceCatalog.displayName(prefs.selectedVoice)
                    }
                    tr("Поточний диктор: $activeVoiceName", "Active voice: $activeVoiceName")
                },
                trailing = "›",
                onClick = { startActivity(Intent(this, StressEditorActivity::class.java)) },
            ),
        )))

        // ── Card 2: Performance & Acceleration (Local mode only) ──
        if (remote == null) {
            host.addView(sectionLabel(tr("Продуктивність і прискорення", "Performance & Acceleration")))
            val canChooseLiteRtStatic = LiteRtRuntime.available && LiteRtBundle.hasSupportedAbi() && liteRtReady && activeModelId != TtsModelId.SUPERTONIC_3
            val qnnProbe = QnnRuntime.probe(this)
            val canChooseQnnStatic = QnnRuntime.canSelect(this, activeModelId)
            val qnnBackendsLabel = qnnProbe.availableBackends.joinToString("/") { it.label }.orEmpty().ifEmpty { "DSP/GPU" }
            val bestOnnxEntry = AccelerationCapability.pickBestAutoOnnxBackend(probedReport)
            val hasUntestedEntries = probedReport?.hasUntestedEntries == true
            val fallbackLabel = bestOnnxEntry?.detailLabel
                ?: probedReport?.recommendedLabel?.takeIf { it.isNotBlank() }
                ?: "CPU"
            fun formatRtfBadge(entry: AccelBackendBenchmark?): String =
                if (entry != null && entry.rtf > 0.0) String.format(Locale.US, " · %.2f×", entry.rtf) else ""
            val autoSubtitle = when {
                bestOnnxEntry != null -> tr(
                    "Найшвидший ONNX: ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                    "Fastest ONNX: ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                )
                hasUntestedEntries -> tr(
                    "Без змін — Supertonic 3 ще не тестується Probe",
                    "Unchanged — Supertonic 3 is not benchmarked yet",
                )
                else -> tr("Запустіть Probe для тестування", "Run Probe to benchmark")
            }
            val autoSummaryLabel = when {
                bestOnnxEntry != null -> tr(
                    "Авто → ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                    "Auto → ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                )
                hasUntestedEntries -> tr("Авто (не тестувалося)", "Auto (not tested)")
                else -> tr("Авто (запустіть Probe)", "Auto (run Probe)")
            }
            val accelLabels = mapOf(
                HolosEngineHolder.EP_LITERT to (probedReport?.entryFor(HolosEngineHolder.EP_LITERT)?.detailLabel?.takeIf { it.isNotBlank() } ?: "LiteRT (CPU + GPU)") + formatRtfBadge(probedReport?.entryFor(HolosEngineHolder.EP_LITERT)),
                HolosEngineHolder.EP_QNN to (probedReport?.entryFor(HolosEngineHolder.EP_QNN)?.detailLabel?.takeIf { it.isNotBlank() } ?: "Qualcomm QNN ($qnnBackendsLabel)") + formatRtfBadge(probedReport?.entryFor(HolosEngineHolder.EP_QNN)),
                HolosEngineHolder.EP_AUTO to autoSummaryLabel,
                HolosEngineHolder.EP_NNAPI to tr("NNAPI (керується пристроєм)", "NNAPI (device managed)") + formatRtfBadge(probedReport?.entryFor(HolosEngineHolder.EP_NNAPI)),
                HolosEngineHolder.EP_XNNPACK to "XNNPACK (SIMD)" + formatRtfBadge(probedReport?.entryFor(HolosEngineHolder.EP_XNNPACK)),
                HolosEngineHolder.EP_CPU to "CPU" + formatRtfBadge(probedReport?.entryFor(HolosEngineHolder.EP_CPU)),
            )

            val enabledItems = mutableListOf<IconMenuItem>()
            val grayedItems = mutableListOf<IconMenuItem>()
            val selectedEp = prefs.onnxAccelerator

            fun pickAccel(epKey: String) {
                prefs.onnxAccelerator = epKey
                HolosEngineHolder.resetEngine()
                Toast.makeText(
                    this,
                    tr("Рушій перезапуститься при наступному відтворенні", "Speech engine will reload on next playback"),
                    Toast.LENGTH_SHORT,
                ).show()
                rebuildFullUi(restoreTabFocus = true)
            }

            val hasOnnxHolosPack = HolosModelManager.downloadedModels(this).any { it != TtsModelId.SUPERTONIC_3 }
            enabledItems += IconMenuItem(
                iconRes = R.drawable.ic_speed,
                title = tr("Авто (Рекомендовано)", "Auto (Recommended)"),
                subtitle = autoSubtitle,
                checked = (selectedEp == HolosEngineHolder.EP_AUTO),
            ) {
                if (liteRtActive && !hasOnnxHolosPack) {
                    Toast.makeText(
                        this,
                        tr("Спочатку завантажте ONNX-модель HolosTTS, щоб вимкнути LiteRT.", "Download a HolosTTS ONNX model first to switch off LiteRT."),
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    pickAccel(HolosEngineHolder.EP_AUTO)
                }
            }

            fun addEngineChoice(
                epKey: String,
                title: String,
                enabledSubtitle: String? = null,
                staticAvailable: Boolean,
                staticSubtitle: String,
                staticExplanation: String,
            ) {
                val probed = probedReport?.entryFor(epKey)
                val isProbedDisabled = AccelerationCapability.isBackendDisabledByProbe(probed)
                if (!staticAvailable) {
                    grayedItems += IconMenuItem(
                        iconRes = R.drawable.ic_speed,
                        title = title,
                        subtitle = staticSubtitle,
                        checked = false,
                        enabled = false,
                        onDisabledClick = {
                            showAccelFallbackPopup(
                                title,
                                staticExplanation,
                                fallbackLabel,
                                activeModelId,
                                offerLiteRtDownload = (epKey == HolosEngineHolder.EP_LITERT && LiteRtRuntime.available && LiteRtBundle.hasSupportedAbi() && !liteRtReady),
                            )
                        },
                    ) {}
                } else if (probed != null && isProbedDisabled) {
                    val isFallback = probed.status == AccelBackendStatus.FALLBACK
                    val sub = if (isFallback) {
                        tr("Фолбек на CPU${formatRtfBadge(probed)}", "CPU fallback${formatRtfBadge(probed)}")
                    } else {
                        tr("Не підтримується на пристрої", "Unsupported on this device")
                    }
                    val reason = tr(probed.reasonUk, probed.reasonEn).ifBlank { staticExplanation }
                    grayedItems += IconMenuItem(
                        iconRes = R.drawable.ic_speed,
                        title = title,
                        subtitle = sub,
                        checked = false,
                        enabled = false,
                        onDisabledClick = {
                            showAccelFallbackPopup(title, reason, fallbackLabel, activeModelId)
                        },
                    ) {}
                } else {
                    val itemSubtitle = if (probed?.status == AccelBackendStatus.UNTESTED) {
                        tr(probed.reasonUk, probed.reasonEn).ifBlank {
                            tr("Не тестувалося Probe — залишається доступним", "Not tested by Probe — remains selectable")
                        }
                    } else {
                        enabledSubtitle
                    }
                    enabledItems += IconMenuItem(
                        iconRes = R.drawable.ic_speed,
                        title = title + formatRtfBadge(probed),
                        subtitle = itemSubtitle,
                        checked = (selectedEp == epKey),
                    ) { pickAccel(epKey) }
                }
            }

            addEngineChoice(
                epKey = HolosEngineHolder.EP_LITERT,
                title = probedReport?.entryFor(HolosEngineHolder.EP_LITERT)?.detailLabel?.takeIf { it.isNotBlank() }
                    ?: "LiteRT (CPU + GPU)",
                enabledSubtitle = tr("Використовує модель HolosTTS GPU (LiteRT)", "Uses HolosTTS GPU (LiteRT) model"),
                staticAvailable = canChooseLiteRtStatic,
                staticSubtitle = when {
                    !LiteRtRuntime.available -> tr("Недоступно в цій збірці", "Not available in this build")
                    !LiteRtBundle.hasSupportedAbi() -> tr("Не підтримується на цьому пристрої", "Not supported on this device")
                    !liteRtReady -> tr("Потрібно завантажити HolosTTS GPU (LiteRT)", "Download HolosTTS GPU (LiteRT) first")
                    else -> tr("Сумісно лише з HolosTTS", "Only compatible with HolosTTS")
                },
                staticExplanation = when {
                    !LiteRtRuntime.available -> tr("Адаптер LiteRT не входить у цю збірку.", "The LiteRT runtime is not packaged in this build.")
                    !LiteRtBundle.hasSupportedAbi() -> tr("Не підтримується на цьому пристрої (потрібен 64-бітний ARM64).", "Not supported on this device (requires 64-bit ARM64).")
                    !liteRtReady -> tr("Завантажте офіційну модель HolosTTS GPU (LiteRT) із Hugging Face (6 файлів, SHA-256).", "Download the official 6-file HolosTTS GPU (LiteRT) model from Hugging Face (SHA-256 verified).")
                    else -> tr("Комплект LiteRT сумісний лише з моделями HolosTTS.", "The LiteRT bundle is only compatible with HolosTTS models.")
                },
            )

            addEngineChoice(
                epKey = HolosEngineHolder.EP_QNN,
                title = probedReport?.entryFor(HolosEngineHolder.EP_QNN)?.detailLabel?.takeIf { it.isNotBlank() }
                    ?: "Qualcomm QNN ($qnnBackendsLabel)",
                staticAvailable = canChooseQnnStatic,
                staticSubtitle = when (qnnProbe.state) {
                    AccelAvailabilityState.UNAVAILABLE_IN_BUILD -> tr("Недоступно в цій збірці", "Not available in this build")
                    AccelAvailabilityState.UNSUPPORTED_DEVICE -> tr("Не підтримується на цьому пристрої", "Not supported on this device")
                    AccelAvailabilityState.UNVERIFIED_SUPPORT -> tr("Підтримку не перевірено", "Support unverified")
                    AccelAvailabilityState.MISSING_PACKAGE -> tr("Відсутні бібліотеки QNN", "Missing QNN runtime libraries")
                    AccelAvailabilityState.READY -> tr("Спочатку завантажте модель TTS", "Download a TTS model first")
                },
                staticExplanation = when (qnnProbe.state) {
                    AccelAvailabilityState.UNAVAILABLE_IN_BUILD -> tr("Адаптер Qualcomm QNN не входить у цю збірку.", "The Qualcomm QNN runtime is not packaged in this build.")
                    AccelAvailabilityState.UNSUPPORTED_DEVICE -> tr("Не підтримується на цьому пристрої (виявлено ${qnnProbe.socSummary}; потрібен ARM64 Qualcomm Snapdragon).", "Not supported on this device (detected ${qnnProbe.socSummary}; requires an ARM64 Qualcomm Snapdragon SoC).")
                    AccelAvailabilityState.UNVERIFIED_SUPPORT -> tr("Підтримку Qualcomm QNN на цьому пристрої (${qnnProbe.socSummary}) ще не перевірено.", "Qualcomm QNN support on this device (${qnnProbe.socSummary}) is not yet verified.")
                    AccelAvailabilityState.MISSING_PACKAGE -> tr("Відсутні сумісні бібліотеки QNN для цієї збірки.", "Compatible QNN runtime libraries are missing from this package.")
                    AccelAvailabilityState.READY -> tr("Завантажте локальну модель ONNX, щоб увімкнути прискорення Qualcomm QNN.", "Download an on-device ONNX model to enable Qualcomm QNN acceleration.")
                },
            )

            addEngineChoice(
                epKey = HolosEngineHolder.EP_NNAPI,
                title = tr("NNAPI (керується пристроєм)", "NNAPI (device managed)"),
                staticAvailable = true,
                staticSubtitle = "",
                staticExplanation = tr("NNAPI не підтримує прискорення цієї моделі на пристрої.", "NNAPI does not accelerate this model on this device."),
            )

            addEngineChoice(
                epKey = HolosEngineHolder.EP_XNNPACK,
                title = "XNNPACK (NEON SIMD)",
                staticAvailable = true,
                staticSubtitle = "",
                staticExplanation = tr("XNNPACK недоступний для цієї моделі.", "XNNPACK is unavailable for this model."),
            )

            val cpuEntry = probedReport?.entryFor(HolosEngineHolder.EP_CPU)
            enabledItems += IconMenuItem(
                iconRes = R.drawable.ic_speed,
                title = tr("CPU (стандартний)", "CPU (Standard)") + formatRtfBadge(cpuEntry),
                subtitle = if (cpuEntry?.status == AccelBackendStatus.UNTESTED) {
                    tr(cpuEntry.reasonUk, cpuEntry.reasonEn).ifBlank {
                        tr("Не тестувалося Probe — залишається доступним", "Not tested by Probe — remains selectable")
                    }
                } else {
                    null
                },
                checked = (selectedEp == HolosEngineHolder.EP_CPU),
            ) { pickAccel(HolosEngineHolder.EP_CPU) }

            host.addView(groupedCard(listOf(
                actionRow(
                    label = tr("Прискорення", "Acceleration"),
                    subtitle = accelLabels[prefs.onnxAccelerator] ?: autoSummaryLabel,
                    trailing = tr("Змінити ›", "Change ›"),
                    onClick = {
                        UiTheme.showIconMenuDialog(
                            this,
                            prefs.theme,
                            tr("Прискорення озвучення", "Speech Acceleration"),
                            enabledItems + grayedItems.map { it.copy(enabled = false) },
                            cancelLabel = tr("Скасувати", "Cancel"),
                            singleChoice = true,
                        )
                    },
                ),
                actionRow(
                    label = tr("Тест рушіїв (Probe)", "Benchmark engines (Probe)"),
                    subtitle = when {
                        probedReport != null && probedReport.recommendedEp.isNotBlank() && bestOnnxEntry != null && probedReport.recommendedEp != bestOnnxEntry.epKey -> {
                            val win = probedReport.entryFor(probedReport.recommendedEp)
                            tr(
                                "Загалом: ${probedReport.recommendedLabel}${formatRtfBadge(win)} · Авто → ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                                "Overall: ${probedReport.recommendedLabel}${formatRtfBadge(win)} · Auto → ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                            )
                        }
                        probedReport != null && bestOnnxEntry != null -> {
                            tr(
                                "Найкращий: ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                                "Best: ${bestOnnxEntry.detailLabel}${formatRtfBadge(bestOnnxEntry)}",
                            )
                        }
                        probedReport != null && probedReport.recommendedEp.isNotBlank() -> {
                            val win = probedReport.entryFor(probedReport.recommendedEp)
                            tr(
                                "Найкращий загалом: ${probedReport.recommendedLabel}${formatRtfBadge(win)}",
                                "Best overall: ${probedReport.recommendedLabel}${formatRtfBadge(win)}",
                            )
                        }
                        hasUntestedEntries -> tr(
                            "Supertonic 3 ще не тестується Probe · без змін",
                            "Supertonic 3 not benchmarked yet · unchanged",
                        )
                        probedReport != null -> tr(
                            "Жоден бекенд не пройшов тест",
                            "No backend passed the benchmark",
                        )
                        else -> tr(
                            "Протестувати всі рушії і вибрати найшвидший",
                            "Test all backends and find the fastest",
                        )
                    },
                    trailing = tr("Тест ›", "Probe ›"),
                    onClick = { runAccelerationProbeDialog(activeModelId) },
                ),
                stepperRow(
                    label = tr("Потоки CPU", "CPU Threads"),
                    valueText = { prefs.cpuThreads.toString() },
                    onMinus = {
                        prefs.cpuThreads -= 1
                        HolosEngineHolder.resetEngine()
                    },
                    onPlus = {
                        prefs.cpuThreads += 1
                        HolosEngineHolder.resetEngine()
                    },
                ),
            )))

            // Compact Narration Server row below local settings when no server is configured
            host.addView(sectionLabel(tr("Віддалений сервер", "Remote Server")))
            host.addView(groupedCard(listOf(
                actionRow(
                    label = tr("Сервер озвучення", "Narration server"),
                    subtitle = tr("Вимкнено · локальний режим", "Off · on-device mode"),
                    trailing = tr("Налаштувати ›", "Configure ›"),
                    onClick = {
                        ReaderServerDialog(this, prefs.theme).show {
                            if (!isDestroyed && !isFinishing && activeTabIndex == 4) refreshNarrationRows(host)
                        }
                    },
                ),
            )))
        }

        host.addView(sectionLabel(tr("Додаткові ONNX-модулі (Опціонально)", "Optional ONNX Add-ons")))
        val addonRows = ArrayList<View>()

        if (remote != null) {
            val flashLabel = OnnxAddonCatalog.FLASH_SR.title(en)
            val flash = remoteSettings.availableFlashSrFor(remote)
            addonRows += when {
                remoteSettings.needsFlashSrChoice(remote) -> toggleRow(
                    label = flashLabel,
                    subtitle = tr("Збережений профіль змінився. Вимкніть FlashSR або повторно виберіть сумісний голос.",
                        "The saved profile changed. Turn off FlashSR or reselect a compatible voice."),
                    initial = true,
                    onChanged = { on ->
                        if (!on) remoteSettings.setFlashSr(remote, null)
                        refreshNarrationRows(host)
                    },
                )
                flash != null && !remoteSettings.needsExplicitSingleVoice(remote) -> toggleRow(
                    label = flashLabel,
                    subtitle = tr("FlashSR для голосів Holos. У змішаних ролях Supertonic також відтворюється у 48 кГц.",
                        "FlashSR enhances Holos voices. Supertonic also plays at 48 kHz in mixed roles."),
                    initial = remoteSettings.flashSrFor(remote) != null,
                    onChanged = { on ->
                        remoteSettings.setFlashSr(remote, flash.takeIf { on })
                        refreshNarrationRows(host)
                    },
                )
                else -> remoteOptionStatus(
                    flashLabel,
                    if (remoteSettings.emotionWasRequested(remote) && remoteSettings.overview()?.emotion?.paragraphPacing != true) tr(
                        "Спершу вимкніть модуляцію темпу на сервері.", "Turn off server Emotion Pacing first.",
                    ) else if (remoteSettings.overview()?.let { it.flashSr != null || it.flashVoiceCatalog != null } == true) tr(
                        "Серверний FlashSR недоступний для вибраних голосів.", "Server FlashSR is unavailable with the selected voices.",
                    ) else tr(
                        "Поточне підключення не підтримує цей модуль для озвучення й збереження аудіо.",
                        "This connection does not support this add-on for both playback and Save Audio.",
                    ),
                    tr("Недоступно", "Unavailable"),
                )
            }
            val emotionLabel = tr("Динамічні емоції", "Dynamic Emotions")
            val emotionRequested = remoteSettings.emotionWasRequested(remote)
            val emotionActive = remoteSettings.emotionFor(remote) != null
            val preparedConflict = remoteSettings.hasPreparedBlockNarrationConflict(remote)
            val emotion = remoteSettings.availableEmotionFor(remote)
                ?.takeUnless { remoteSettings.needsExplicitSingleVoice(remote) }
            addonRows += when {
                emotion?.paragraphPacing == true -> toggleRow(
                    label = emotionLabel,
                    subtitle = tr("Змінює темп і паузи за емоцією абзацу. Модель може помилятися, особливо з гнівом, огидою й здивуванням.",
                        "Adjusts speed and pauses for each paragraph. Anger, disgust, and surprise can be misclassified."),
                    initial = emotionActive,
                    onChanged = { on ->
                        remoteSettings.setEmotion(remote, emotion.takeIf { on })
                        refreshNarrationRows(host)
                    },
                )
                emotionRequested -> actionRow(
                    label = emotionLabel,
                    subtitle = if (preparedConflict) tr(
                        "Несумісно з вибраними параметрами дикції. Вимкніть один із цих режимів.",
                        "Incompatible with the selected narration controls. Turn off either option.",
                    ) else if (emotionActive) tr("FP16: темп і паузи для коротких уривків.",
                        "FP16 speed and pauses for short passages.") else tr(
                        "Збережений режим або голос недоступний. Reader не перемкнеться автоматично.",
                        "The saved profile or voice is unavailable. Reader will not switch automatically."),
                    trailing = if (emotionActive && !preparedConflict) tr("Увімкнено ›", "On ›")
                        else tr("Недоступно · варіанти ›", "Unavailable · options ›"),
                    onClick = { showRemoteEmotionNotice(this, prefs.theme, remoteSettings, remote) { refreshNarrationRows(host) } },
                )
                emotion != null -> actionRow(
                    label = emotionLabel,
                    subtitle = tr("Необов’язкова обробка коротких уривків на сервері; без завантаження на пристрій.",
                        "Optional server processing for short passages; no on-device download."),
                    trailing = tr("Вимкнено ›", "Off ›"),
                    onClick = { showRemoteEmotionOptIn(this, prefs.theme, remoteSettings, remote, emotion) { refreshNarrationRows(host) } },
                )
                else -> remoteOptionStatus(
                    emotionLabel,
                    when {
                        remoteSettings.flashSrWasRequested(remote) && remoteSettings.overview()?.emotion?.paragraphPacing == false -> tr(
                            "Спершу вимкніть FlashSR на сервері.", "Turn off server FlashSR first.",
                        )
                        remoteSettings.overview()?.emotion != null -> tr(
                            "Виберіть або повторно підтвердьте серверні голоси.",
                            "Select or reconfirm your server voices.",
                        )
                        else -> tr(
                            "Цей сервер не надав готової моделі динамічних емоцій.",
                            "This server does not advertise a ready Dynamic Emotions model.",
                        )
                    },
                    tr("Недоступно", "Unavailable"),
                )
            }
            val stressTitle = OnnxAddonCatalog.CONTEXTUAL_STRESS.title(en)
            val stress = remoteSettings.availableContextualStressFor(remote)
            val stressActive = remoteSettings.contextualStressFor(remote) != null
            val stressBlocked = remoteSettings.needsContextualStressChoice(remote)
            addonRows += if (stress != null || stressBlocked) toggleRow(
                label = stressTitle,
                subtitle = tr("Контекстні наголоси для озвучення й збереження аудіо.", "Contextual stress for Play and Save Audio."),
                initial = stressActive,
                onChanged = { enabled ->
                    val selected = remoteSettings.availableContextualStressFor(remote)
                    if (!enabled || selected != null) remoteSettings.setContextualStress(remote, selected.takeIf { enabled })
                    refreshNarrationRows(host)
                },
            ) else remoteOptionStatus(
                stressTitle,
                tr("Сервер не підтримує цей модуль для озвучення й збереження аудіо.",
                    "The server does not support this add-on for both playback and Save Audio."),
                tr("Недоступно", "Unavailable"),
            )

            val controlsTitle = tr("Керування дикцією (v1)", "Narration controls (v1)")
            val availableControls = remoteSettings.availableNarrationControlsFor(remote)
            val controlsBlocked = remoteSettings.needsNarrationControlsChoice(remote)
            if (controlsBlocked) {
                addonRows += toggleRow(
                    label = controlsTitle,
                    subtitle = if (preparedConflict) tr(
                        "Вимкніть параметри дикції, щоб залишити поблочні «Динамічні емоції», або вимкніть емоції в рядку вище, щоб зберегти параметри дикції.",
                        "Turn off narration controls to keep prepared-block Dynamic Emotions, or turn off Dynamic Emotions above to keep your controls.",
                    ) else tr(
                        "Збережені параметри дикції не підтримуються вибраним голосом або профілем. Повторно перевірте сервер, виберіть сумісний голос або вимкніть параметри.",
                        "The selected voice or profile does not support the saved narration controls. Test the server again, choose a compatible voice, or turn the controls off.",
                    ),
                    initial = true,
                    onChanged = { on ->
                        if (!on) remoteSettings.setNarrationControl(remote, null)
                        refreshNarrationRows(host)
                    },
                )
            } else if (availableControls != null && !remoteSettings.needsExplicitSingleVoice(remote)) {
                val baseRecipe = availableControls.recipe
                if (availableControls.supportsRate) {
                    val minMilli = (availableControls.rateMin * 1000.0).toInt()
                    val maxMilli = (availableControls.rateMax * 1000.0).toInt()
                    addonRows += stepperRow(
                        label = tr("Виразний темп (rate)", "Expressive rate"),
                        valueText = {
                            val milli = remoteSettings.narrationControlFor(remote)?.rateMilli
                            if (milli == null) tr("Типово", "Default")
                            else String.format(Locale.US, "%.2f×", milli / 1000.0)
                        },
                        onMinus = {
                            val cur = remoteSettings.narrationControlFor(remote)
                            val curMilli = cur?.rateMilli ?: 1000
                            val nextMilli = (curMilli - 50).coerceIn(minMilli, maxMilli)
                            val updatedRate = nextMilli.takeUnless { it == 1000 }
                            val updated = if (updatedRate == null && cur?.breakMs == null) null
                            else com.holos.reader.remote.ReaderNarrationControl(updatedRate, cur?.breakMs, baseRecipe)
                            remoteSettings.setNarrationControl(remote, updated)
                            refreshNarrationRows(host)
                        },
                        onPlus = {
                            val cur = remoteSettings.narrationControlFor(remote)
                            val curMilli = cur?.rateMilli ?: 1000
                            val nextMilli = (curMilli + 50).coerceIn(minMilli, maxMilli)
                            val updatedRate = nextMilli.takeUnless { it == 1000 }
                            val updated = if (updatedRate == null && cur?.breakMs == null) null
                            else com.holos.reader.remote.ReaderNarrationControl(updatedRate, cur?.breakMs, baseRecipe)
                            remoteSettings.setNarrationControl(remote, updated)
                            refreshNarrationRows(host)
                        },
                    )
                } else {
                    addonRows += remoteOptionStatus(
                        tr("Виразний темп (rate)", "Expressive rate"),
                        tr("Сервер не оголосив підтримку параметра rate для вибраних голосів.",
                            "The server did not advertise rate support for the selected voices."),
                        tr("Недоступно", "Unavailable"),
                    )
                }
                if (availableControls.supportsBreakMs) {
                    val minMs = availableControls.breakMinMs
                    val maxMs = availableControls.breakMaxMs
                    addonRows += stepperRow(
                        label = tr("Пауза після сегмента (breakMs)", "Segment break (breakMs)"),
                        valueText = {
                            val ms = remoteSettings.narrationControlFor(remote)?.breakMs
                            if (ms == null) tr("Типово", "Default") else "${ms} ms"
                        },
                        onMinus = {
                            val cur = remoteSettings.narrationControlFor(remote)
                            val curMs = cur?.breakMs ?: 0
                            val nextMs = (curMs - 100).coerceIn(minMs, maxMs)
                            val updatedMs = nextMs.takeUnless { it == 0 }
                            val updated = if (cur?.rateMilli == null && updatedMs == null) null
                            else com.holos.reader.remote.ReaderNarrationControl(cur?.rateMilli, updatedMs, baseRecipe)
                            remoteSettings.setNarrationControl(remote, updated)
                            refreshNarrationRows(host)
                        },
                        onPlus = {
                            val cur = remoteSettings.narrationControlFor(remote)
                            val curMs = cur?.breakMs ?: 0
                            val nextMs = (curMs + 100).coerceIn(minMs, maxMs)
                            val updatedMs = nextMs.takeUnless { it == 0 }
                            val updated = if (cur?.rateMilli == null && updatedMs == null) null
                            else com.holos.reader.remote.ReaderNarrationControl(cur?.rateMilli, updatedMs, baseRecipe)
                            remoteSettings.setNarrationControl(remote, updated)
                            refreshNarrationRows(host)
                        },
                    )
                } else {
                    addonRows += remoteOptionStatus(
                        tr("Пауза після сегмента (breakMs)", "Segment break (breakMs)"),
                        tr("Сервер не оголосив підтримку параметра breakMs для вибраних голосів.",
                            "The server did not advertise breakMs support for the selected voices."),
                        tr("Недоступно", "Unavailable"),
                    )
                }
            } else if (remoteSettings.emotionFor(remote)?.paragraphPacing == false) {
                addonRows += actionRow(
                    label = controlsTitle,
                    subtitle = tr("Вимкніть поблочні «Динамічні емоції», щоб керувати дикцією.",
                        "Turn off prepared-block Dynamic Emotions to use narration controls."),
                    trailing = tr("Варіанти ›", "Options ›"),
                    onClick = { showRemoteEmotionNotice(this, prefs.theme, remoteSettings, remote) { refreshNarrationRows(host) } },
                )
            } else {
                addonRows += remoteOptionStatus(
                    controlsTitle,
                    tr("Сервер не оголосив підтримку структурованого керування дикцією (narrationControls v1).",
                        "This server does not advertise structured narration controls (v1)."),
                    tr("Недоступно", "Unavailable"),
                )
            }
        } else {

        // 1. FlashSR 48 kHz upsampler (~0.5 MB direct download)
        val flashSrReady = OnnxAddonManager.isAddonReady(this, OnnxAddonId.FLASH_SR)
        if (flashSrReady) {
            addonRows.add(
                toggleRow(
                    label = tr("FlashSR 48 кГц апскейлер", "FlashSR 48 kHz Upsampler"),
                    subtitle = tr(
                        "Піднімає HolosTTS до 48 кГц (~0,5 МБ). Якщо живе озвучення робить паузи на CPU, вимкніть FlashSR або скористайтеся «Зберегти аудіо».",
                        "Lifts local HolosTTS to 48 kHz (~0.5 MB). If live playback pauses on CPU, turn off FlashSR or use Save Audio.",
                    ),
                    initial = prefs.flashSrEnabled,
                    onChanged = {
                        prefs.flashSrEnabled = it
                        HolosEngineHolder.resetAddons()
                    },
                )
            )
        } else {
            addonRows.add(
                actionRow(
                    addon = OnnxAddonId.FLASH_SR,
                    label = OnnxAddonCatalog.FLASH_SR.title(en),
                    subtitle = "${OnnxAddonCatalog.FLASH_SR.summary(en)} (${OnnxAddonCatalog.FLASH_SR.sizeLabel(en)})",
                    trailing = tr("Завантажити ›", "Download ›"),
                    onClick = { downloadAddonFromSettings(OnnxAddonId.FLASH_SR) },
                )
            )
        }

        // 2. Ukrainian Emotion Pacing (~580 MB direct download)
        val emotionReady = OnnxAddonManager.isAddonReady(this, OnnxAddonId.UK_EMOTION)
        if (emotionReady) {
            addonRows.add(
                toggleRow(
                    label = tr("Емоційна динаміка (7 емоцій)", "Ukrainian Emotion Pacing (7 Emotions)"),
                    subtitle = tr(
                        "Коригує темп і паузи за готовим результатом аналізу наступного абзацу. Класифікатор може помилятися.",
                        "Adjusts speed and pauses when an analysis of the upcoming paragraph is ready. The classifier can misread emotions.",
                    ),
                    initial = prefs.emotionPacingEnabled,
                    onChanged = {
                        prefs.emotionPacingEnabled = it
                        HolosEngineHolder.resetAddons()
                    },
                )
            )
        } else {
            addonRows.add(
                actionRow(
                    addon = OnnxAddonId.UK_EMOTION,
                    label = OnnxAddonCatalog.UK_EMOTION.title(en),
                    subtitle = "${OnnxAddonCatalog.UK_EMOTION.summary(en)} (${OnnxAddonCatalog.UK_EMOTION.sizeLabel(en)})",
                    trailing = tr("Завантажити ›", "Download ›"),
                    onClick = { downloadAddonFromSettings(OnnxAddonId.UK_EMOTION) },
                )
            )
        }

        // 3. Contextual Ukrainian Stress (Homographs) — import exported ONNX
        val ctxStressReady = OnnxAddonManager.isAddonReady(this, OnnxAddonId.CONTEXTUAL_STRESS)
        if (ctxStressReady) {
            addonRows.add(
                toggleRow(
                    label = tr("Контекстні наголоси (омографи)", "Contextual Stress (Homographs)"),
                    subtitle = tr(
                        "Розрізняє за́мок/замо́к, му́ка/мука́ за контекстом речення",
                        "Disambiguates Ukrainian homographs (за́мок/замо́к, му́ка/мука́) in context",
                    ),
                    initial = prefs.contextualStressEnabled,
                    onChanged = {
                        prefs.contextualStressEnabled = it
                        HolosEngineHolder.resetAddons()
                    },
                )
            )
        } else {
            addonRows.add(
                actionRow(
                    addon = OnnxAddonId.CONTEXTUAL_STRESS,
                    label = OnnxAddonCatalog.CONTEXTUAL_STRESS.title(en),
                    subtitle = "${OnnxAddonCatalog.CONTEXTUAL_STRESS.summary(en)} (${OnnxAddonCatalog.CONTEXTUAL_STRESS.sizeLabel(en)})",
                    trailing = tr("Завантажити ›", "Download ›"),
                    onClick = { showContextualStressDownloadPicker() },
                )
            )
        }

        // 4. On-Device Voice Cloner (voice_encoder.onnx, ~97 MB direct download)
        val voiceEncReady = OnnxAddonManager.isAddonReady(this, OnnxAddonId.VOICE_ENCODER)
        if (voiceEncReady) {
            addonRows.add(
                actionRow(
                    label = tr("Клонувати голос із WAV-файлу", "Clone Voice from WAV Clip"),
                    subtitle = tr(
                        "Оберіть 5–15 с WAV-запис для створення власного диктора HolosTTS",
                        "Pick a 5–15s 16-bit PCM WAV sample to create a custom HolosTTS voice",
                    ),
                    trailing = tr("Обрати WAV ›", "Pick WAV ›"),
                    onClick = { launchAddonFilePicker(REQ_CLONE_WAV, "audio/*") },
                )
            )
        } else {
            addonRows.add(
                actionRow(
                    addon = OnnxAddonId.VOICE_ENCODER,
                    label = OnnxAddonCatalog.VOICE_ENCODER.title(en),
                    subtitle = "${OnnxAddonCatalog.VOICE_ENCODER.summary(en)} (${OnnxAddonCatalog.VOICE_ENCODER.sizeLabel(en)})",
                    trailing = tr("Завантажити ›", "Download ›"),
                    onClick = { downloadAddonFromSettings(OnnxAddonId.VOICE_ENCODER) },
                )
            )
        }
        } // On-device add-ons are never managed from remote playback settings.
        host.addView(groupedCard(addonRows))

        host.addView(sectionLabel(tr("Підсвічування TTS", "TTS Highlighting")))
        val granLabels = mapOf(
            "WORD" to tr("Слово (1:1)", "Word (1:1)"),
            "PARAGRAPH" to tr("Абзац", "Paragraph"),
            "OFF" to tr("Вимкнено", "Off"),
        )
        val styleLabels = mapOf(
            "HIGHLIGHTER" to tr("Маркер", "Highlighter"),
            "UNDERLINE" to tr("Підкреслення", "Underline"),
            "TEXT_COLOR" to tr("Колір тексту", "Text Color"),
        )
        host.addView(groupedCard(listOf(
            pickerRow(
                label = tr("Деталізація", "Granularity"),
                currentLabel = { granLabels[prefs.ttsHighlightGranularity] ?: tr("Слово (1:1)", "Word (1:1)") },
                options = listOf(
                    "WORD" to tr("Слово (1:1 анімація)", "Word (1:1 animation)"),
                    "PARAGRAPH" to tr("Лише абзац", "Paragraph only"),
                    "OFF" to tr("Вимкнено", "Off"),
                ),
                onPicked = { prefs.ttsHighlightGranularity = it },
            ),
            pickerRow(
                label = tr("Стиль виділення", "Highlight Style"),
                currentLabel = { styleLabels[prefs.ttsHighlightStyle] ?: tr("Маркер", "Highlighter") },
                options = listOf(
                    "HIGHLIGHTER" to tr("Маркер (Highlighter)", "Highlighter"),
                    "UNDERLINE" to tr("Підкреслення (Underline)", "Underline"),
                    "TEXT_COLOR" to tr("Колір тексту", "Text Color"),
                ),
                onPicked = { prefs.ttsHighlightStyle = it },
            ),
            colorSwatchRow(
                label = tr("Колір маркера", "Highlight Color"),
                swatches = highlightColors(),
                selectedColor = prefs.ttsHighlightColor,
                onPicked = { prefs.ttsHighlightColor = it },
            ).apply { tag = "settings_tts_highlight_color" },
        )))

        if (remote == null) {
            host.addView(sectionLabel(tr("Завантаження та цілісність моделей", "Downloads & Model Integrity")))
            host.addView(groupedCard(listOf(
                pickerRow(
                    label = tr("Потоки завантаження (Range)", "Parallel Download Connections"),
                    currentLabel = { "${prefs.downloadConcurrency}×" },
                    options = listOf(
                        "1" to tr("1 потік (послідовно)", "1 connection (sequential)"),
                        "2" to tr("2 потоки", "2 connections"),
                        "4" to tr("4 потоки", "4 connections"),
                        "6" to tr("6 потоків", "6 connections"),
                        "8" to tr("8 потоків ★ Рекомендовано", "8 connections ★ Recommended"),
                        "16" to tr("16 потоків (експериментально)", "16 connections (experimental)"),
                    ),
                    onPicked = { v -> prefs.downloadConcurrency = v.toIntOrNull() ?: com.holos.reader.tts.VerifiedHttpDownloader.DEFAULT_CONCURRENCY },
                ),
                actionRow(
                    label = tr("Перевірити / Відновити моделі", "Verify / Repair Models & Add-ons"),
                    subtitle = tr(
                        "Перевірка SHA-256 і заголовків ONNX та вибіркове відновлення пошкоджених файлів",
                        "Verify SHA-256 & ONNX headers and selectively re-download corrupt or mismatched files",
                    ),
                    trailing = tr("Перевірити ›", "Verify ›"),
                    onClick = { showModelIntegrityDialog() },
                )
            )))
        } else {
            host.addView(sectionLabel(tr("Моделі сервера", "Server Models")))
            host.addView(groupedCard(listOf(actionRow(
                label = tr("Перевірити моделі сервера", "Check Server Models"),
                subtitle = tr("Показати доступні моделі, голоси й частоти для Play і Save Audio.",
                    "Show available models, voices, and sample rates for Play and Save Audio."),
                trailing = tr("Перевірити ›", "Check ›"),
                onClick = { showServerModelInventory(remoteSettings, remote) },
            ))))
        }

        host.addView(sectionLabel(tr("Кеш офлайн-аудіо", "Offline Audio Cache")))
        val persistentDir = File(filesDir, "offline_chapters")
        val legacyCacheDir = File(cacheDir, "offline_chapters")
        val totalBytes = (persistentDir.listFiles()?.sumOf { it.length() } ?: 0L) +
            (legacyCacheDir.listFiles()?.sumOf { it.length() } ?: 0L)
        val cacheMb = totalBytes / (1024.0 * 1024.0)
        host.addView(groupedCard(listOf(
            actionRow(
                label = tr("Сховище офлайн-аудіо по книгах", "Offline Audio Storage by Book"),
                subtitle = tr(
                    String.format(Locale.US, "Зайнято: %.1f МБ · керування по книгах та очищення застарілих", cacheMb),
                    String.format(Locale.US, "Used: %.1f MB · manage per-book & prune stale caches", cacheMb),
                ),
                trailing = tr("Керувати ›", "Manage ›"),
                onClick = { showOfflineStorageDialog(listOf(persistentDir, legacyCacheDir)) },
            )
        )))
    }

    private fun showOfflineStorageDialog(dirs: List<File>) {
        val en = AppStrings.isEnglish(this)
        val currentRecipe = com.holos.reader.tts.TtsPlaybackController.resolveOfflineSnapshot(this, prefs).recipe
        val currentRecipeHex = currentRecipe.cacheKeyHex()
        Thread({
            val summaries = com.holos.reader.tts.OfflineStorageManager.scan(dirs, currentRecipeHex, currentRecipe)
            val db = com.holos.reader.epub.BookDatabase(this)
            val titles = summaries.associate { sum ->
                val t = if (sum.bookId == "__orphan__") tr("Інші/неповні файли", "Orphan/partial files")
                else db.getBook(sum.bookId)?.title ?: sum.bookId
                sum.bookId to t
            }
            val totalStaleMb = summaries.sumOf { it.staleBytes } / (1024.0 * 1024.0)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val labels = summaries.map { sum ->
                    val mb = sum.totalBytes / (1024.0 * 1024.0)
                    val staleMb = sum.staleBytes / (1024.0 * 1024.0)
                    val name = titles[sum.bookId] ?: sum.bookId
                    if (en) {
                        String.format(Locale.US, "%s — %.1f MB (%d valid ch, %.1f MB stale)", name, mb, sum.validChapterCount, staleMb)
                    } else {
                        String.format(Locale.US, "%s — %.1f МБ (%d розд., %.1f МБ застар.)", name, mb, sum.validChapterCount, staleMb)
                    }
                }.toTypedArray()

                val b = UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(tr("Сховище офлайн-аудіо", "Offline Audio Storage"))
                    .setNegativeButton(tr("Закрити", "Close"), null)

                if (labels.isEmpty()) {
                    b.setMessage(tr("Збереженого офлайн-аудіо немає.", "No offline chapter audio stored."))
                } else {
                    b.setItems(labels) { _, which ->
                        val picked = summaries[which]
                        val title = titles[picked.bookId] ?: picked.bookId
                        UiTheme.showThemedDialog(
                            UiTheme.dialogBuilder(this, prefs.theme)
                                .setTitle(title)
                                .setMessage(
                                    tr(
                                        String.format(Locale.US, "Видалити весь офлайн-кеш цієї книги (%.1f МБ)?", picked.totalBytes / (1024.0 * 1024.0)),
                                        String.format(Locale.US, "Delete all offline audio for this book (%.1f MB)?", picked.totalBytes / (1024.0 * 1024.0)),
                                    )
                                )
                                .setPositiveButton(tr("Видалити", "Delete")) { _, _ ->
                                    Thread({
                                        val res = com.holos.reader.tts.OfflineStorageManager.deleteBook(dirs, picked.bookId)
                                        runOnUiThread {
                                            val freedMb = res.freedBytes / (1024.0 * 1024.0)
                                            Toast.makeText(
                                                this,
                                                tr(
                                                    String.format(Locale.US, "Звільнено %.1f МБ (помилок: %d)", freedMb, res.failedFiles),
                                                    String.format(Locale.US, "Freed %.1f MB (failures: %d)", freedMb, res.failedFiles),
                                                ),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            rebuildFullUi()
                                        }
                                    }, "HolosOfflineDelete").start()
                                }
                                .setNegativeButton(tr("Скасувати", "Cancel"), null),
                            prefs.theme,
                        )
                    }
                    b.setNeutralButton(
                        tr(
                            String.format(Locale.US, "Застарілі (%.1f МБ)", totalStaleMb),
                            String.format(Locale.US, "Prune Stale (%.1f MB)", totalStaleMb),
                        )
                    ) { _, _ ->
                        Thread({
                            val res = com.holos.reader.tts.OfflineStorageManager.pruneStale(
                                dirs,
                                currentRecipeHex,
                                currentRecipe = currentRecipe,
                            )
                            runOnUiThread {
                                val freedMb = res.freedBytes / (1024.0 * 1024.0)
                                Toast.makeText(
                                    this,
                                    tr(
                                        String.format(Locale.US, "Очищено застарілих: %.1f МБ", freedMb),
                                        String.format(Locale.US, "Pruned stale caches: %.1f MB", freedMb),
                                    ),
                                    Toast.LENGTH_SHORT,
                                ).show()
                                rebuildFullUi()
                            }
                        }, "HolosOfflinePrune").start()
                    }
                    b.setPositiveButton(tr("Очистити все", "Clear All")) { _, _ ->
                        UiTheme.showThemedDialog(
                            UiTheme.dialogBuilder(this, prefs.theme)
                                .setTitle(tr("Очистити все офлайн-аудіо?", "Clear all offline audio?"))
                                .setPositiveButton(tr("Очистити", "Clear")) { _, _ ->
                                    Thread({
                                        val res = com.holos.reader.tts.OfflineStorageManager.clearAll(dirs)
                                        runOnUiThread {
                                            val freedMb = res.freedBytes / (1024.0 * 1024.0)
                                            Toast.makeText(
                                                this,
                                                tr(
                                                    String.format(Locale.US, "Очищено %.1f МБ (пропущено активних: %d)", freedMb, res.skippedActiveFiles),
                                                    String.format(Locale.US, "Cleared %.1f MB (skipped active: %d)", freedMb, res.skippedActiveFiles),
                                                ),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            rebuildFullUi()
                                        }
                                    }, "HolosOfflineClearAll").start()
                                }
                                .setNegativeButton(tr("Скасувати", "Cancel"), null),
                            prefs.theme,
                        )
                    }
                }
                UiTheme.showThemedDialog(b, prefs.theme)
            }
        }, "HolosOfflineScan").start()
    }

    private fun showModelIntegrityDialog() {
        val en = AppStrings.isEnglish(this)
        val statusTv = TextView(this).apply {
            text = tr("Перевірка файлів моделей та ONNX-модулів…", "Verifying model and ONNX add-on bundles…")
            textSize = 13.5f
            setTextColor(p.primaryText)
            setPadding(d(20), d(14), d(20), d(14))
        }
        val progressDlg = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(tr("Перевірка цілісності", "Integrity Diagnostics"))
                .setView(statusTv)
                .setCancelable(false),
            prefs.theme,
        )
        Thread({
            val lines = ArrayList<String>()
            val repairableModels = ArrayList<TtsModelId>()
            val repairableAddons = ArrayList<OnnxAddonId>()
            for (m in TtsModelId.entries) {
                val dir = HolosModelManager.getBundleDir(this, m)
                if (!dir.exists()) continue
                val rep = HolosModelManager.diagnoseModel(this, m, deepHashCheck = true)
                lines.add("${TtsModelCatalog.byId(m).displayName(en)}: ${rep.status.name} (${rep.verifiedCount}/${rep.files.size})")
                if (rep.repairableCount > 0) repairableModels.add(m)
            }
            for (a in OnnxAddonId.entries) {
                val dir = OnnxAddonManager.getAddonDir(this, a)
                if (!dir.exists()) continue
                val rep = OnnxAddonManager.diagnoseAddon(this, a, deepHashCheck = true)
                lines.add("${OnnxAddonCatalog.byId(a).title(en)}: ${rep.status.name} (${rep.verifiedCount}/${rep.files.size})")
                if (rep.repairableCount > 0) repairableAddons.add(a)
            }
            val summary = if (lines.isEmpty()) {
                tr("Немає встановлених моделей або ONNX-модулів.", "No installed models or ONNX add-ons found.")
            } else {
                lines.joinToString("\n")
            }
            runOnUiThread {
                if (progressDlg.isShowing) progressDlg.dismiss()
                val b = UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(tr("Діагностика моделей", "Model Diagnostics"))
                    .setMessage(summary)
                    .setNegativeButton(tr("Закрити", "Close"), null)
                if (repairableModels.isNotEmpty() || repairableAddons.isNotEmpty()) {
                    b.setPositiveButton(tr("Відновити пошкоджені", "Repair Broken")) { _, _ ->
                        Thread({
                            try {
                                ModelDownloadService.withFileAccess {
                                    for (m in repairableModels) HolosModelManager.repairModel(this, m)
                                    for (a in repairableAddons) OnnxAddonManager.repairAddon(this, a)
                                }
                                HolosEngineHolder.resetEngine()
                                HolosEngineHolder.resetAddons()
                                runOnUiThread {
                                    Toast.makeText(this, tr("Відновлення завершено", "Repair complete"), Toast.LENGTH_SHORT).show()
                                    rebuildFullUi()
                                }
                            } catch (e: Exception) {
                                runOnUiThread {
                                    Toast.makeText(this, tr("Помилка відновлення: ${e.message}", "Repair failed: ${e.message}"), Toast.LENGTH_LONG).show()
                                }
                            }
                        }, "HolosModelRepair").start()
                    }
                }
                UiTheme.showThemedDialog(b, prefs.theme)
            }
        }, "HolosModelVerify").start()
    }

    private fun downloadModelFromSettings(modelId: TtsModelId) {
        if (ModelDownloadService.startModel(this, modelId) == DownloadRequestResult.STARTED) {
            prefs.selectedTtsModelId = modelId
            if (prefs.showModelDownloadPopup) showDownloadDetails()
        }
    }

    private fun renderDownloadStatus(status: ModelDownloadService.Status?) {
        if (status == null || ReaderServerSettings(this).forNarration() != null) {
            downloadStrip.visibility = View.GONE
            return
        }
        downloadStrip.visibility = View.VISIBLE
        val detail = if (status.cancelling) status.message
            else status.percent?.let { "${status.message} · $it%" } ?: status.message
        downloadStrip.text = "${status.title}\n$detail"
        val cancel = downloadPopup?.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)
        if (status.requestKey == downloadPopupRequestKey) {
            downloadPopupText?.text = detail
            cancel?.visibility = if (status.running) View.VISIBLE else View.GONE
            cancel?.text = if (status.cancelling) tr("Скасування…", "Cancelling…") else tr("Скасувати завантаження", "Cancel download")
            cancel?.isEnabled = status.running && !status.cancelling && ModelDownloadService.activeDownload?.key == downloadPopupRequestKey
        } else {
            // A queued transfer may start while this dialog still shows the previous one.
            cancel?.visibility = View.GONE
        }
    }

    private fun showDownloadDetails() {
        val status = ModelDownloadService.status ?: return
        if (downloadPopup?.isShowing == true) return
        val details = TextView(this).apply {
            setTextColor(p.primaryText)
            setPadding(d(20), d(14), d(20), d(10))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val requestKey = status.requestKey
        downloadPopupRequestKey = requestKey
        downloadPopupText = details
        downloadPopup = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(status.title)
                .setView(details)
                .setNeutralButton(tr("Скасувати завантаження", "Cancel download"), null)
                .setNegativeButton(tr("Приховати", "Hide"), null),
            prefs.theme,
        ).apply {
            getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (requestKey != null && ModelDownloadService.cancelActive(requestKey)) {
                    renderDownloadStatus(ModelDownloadService.status)
                }
            }
            setOnDismissListener {
                downloadPopup = null
                downloadPopupText = null
                downloadPopupRequestKey = null
            }
        }
        renderDownloadStatus(status)
    }

    private fun launchAddonFilePicker(requestCode: Int, mimeType: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
        }
        startActivityForResult(intent, requestCode)
    }

    @Deprecated("Framework activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_IMPORT_STRESS_ONNX -> importAddonFromUri(OnnxAddonId.CONTEXTUAL_STRESS, uri)
            REQ_IMPORT_VOICE_ENCODER_ONNX -> importAddonFromUri(OnnxAddonId.VOICE_ENCODER, uri)
            REQ_CLONE_WAV -> cloneVoiceFromWavUri(uri)
            REQ_IMPORT_LITERT -> importLiteRt(uri)
            REQ_IMPORT_READER_BG -> importReaderBackgroundFromUri(uri)
        }
    }

    private fun importLiteRt(uri: Uri) {
        Toast.makeText(this, tr("Перевіряємо файли LiteRT…", "Verifying LiteRT files…"), Toast.LENGTH_SHORT).show()
        val context = applicationContext
        Thread({
            val result = runCatching { LiteRtBundle.importDirectory(context, uri) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val message = if (result.isSuccess) {
                    HolosEngineHolder.resetEngine()
                    tr("Комплект LiteRT встановлено. Відкрийте налаштування озвучення, щоб вибрати його.", "LiteRT bundle installed. Reopen Speech settings to select it.")
                } else tr("Не вдалося перевірити комплект LiteRT.", "Could not verify the LiteRT bundle.")
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }, "HolosLiteRtImport").start()
    }

    private fun showContextualStressDownloadPicker() {
        val recFp16 = OnnxAddonManager.recommendFp16Stress(this)
        val recommended = tr("Рекомендовано", "Recommended")
        fun details(text: String, advise: Boolean): String = if (advise) "$text · $recommended" else text

        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Контекстні наголоси (омографи)", "Contextual Stress (Homographs)"),
            items = listOf(
                IconMenuItem(
                    R.drawable.ic_download,
                    tr("Завантажити FP16", "Download FP16"),
                    details(tr("~221 МБ · GPU / NNAPI", "~221 MB · GPU / NNAPI"), recFp16),
                ) { downloadAddonFromSettings(OnnxAddonId.CONTEXTUAL_STRESS, preferFp16 = true) },
                IconMenuItem(
                    R.drawable.ic_download,
                    tr("Завантажити INT8", "Download INT8"),
                    details(tr("~111 МБ · CPU / XNNPACK", "~111 MB · CPU / XNNPACK"), !recFp16),
                ) { downloadAddonFromSettings(OnnxAddonId.CONTEXTUAL_STRESS, preferFp16 = false) },
                IconMenuItem(
                    R.drawable.ic_file_import,
                    tr("Імпортувати .onnx", "Import .onnx"),
                    tr("Вибрати локальний файл", "Choose a local file"),
                ) { launchAddonFilePicker(REQ_IMPORT_STRESS_ONNX, "*/*") },
            ),
            cancelLabel = tr("Скасувати", "Cancel"),
        )
    }

    private fun canRequestAddonDownload(addonId: OnnxAddonId): Boolean =
        ModelDownloadService.addonDownloadState(this, addonId) == AddonDownloadState.AVAILABLE

    private fun downloadAddonFromSettings(addonId: OnnxAddonId, preferFp16: Boolean = false) {
        if (!canRequestAddonDownload(addonId)) return
        if (ModelDownloadService.startAddon(this, addonId, preferFp16) == DownloadRequestResult.STARTED && prefs.showModelDownloadPopup) {
            showDownloadDetails()
        }
    }

    private fun importAddonFromUri(addonId: OnnxAddonId, uri: android.net.Uri) {
        val en = AppStrings.isEnglish(this)
        val spec = OnnxAddonCatalog.byId(addonId)
        val msgTv = TextView(this).apply {
            text = tr("Імпорт ONNX-модуля…", "Importing ONNX add-on…")
            textSize = 13.5f
            setTextColor(p.primaryText)
            setPadding(d(20), d(14), d(20), d(10))
        }
        val dlgBuilder = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(spec.title(en))
            .setView(msgTv)
            .setCancelable(false)
        val dlg = UiTheme.showThemedDialog(dlgBuilder, prefs.theme)

        Thread {
            try {
                ModelDownloadService.withFileAccess {
                    OnnxAddonManager.importOnnxFile(this, addonId, uri) { msg, pct ->
                        runOnUiThread { msgTv.text = "$msg ($pct%)" }
                    }
                }
                if (addonId == OnnxAddonId.CONTEXTUAL_STRESS) prefs.contextualStressEnabled = true
                HolosEngineHolder.resetAddons()
                runOnUiThread {
                    dlg.dismiss()
                    Toast.makeText(this, tr("${spec.title(false)} імпортовано!", "${spec.title(true)} imported!"), Toast.LENGTH_SHORT).show()
                    rebuildFullUi()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dlg.dismiss()
                    Toast.makeText(this, tr("Помилка імпорту: ", "Import failed: ") + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun cloneVoiceFromWavUri(uri: android.net.Uri) {
        val msgTv = TextView(this).apply {
            text = tr("Вилучення вектора голосу…", "Extracting 256-dim voice embedding…")
            textSize = 13.5f
            setTextColor(p.primaryText)
            setPadding(d(20), d(14), d(20), d(10))
        }
        val dlgBuilder = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Клонування голосу", "Voice Cloning"))
            .setView(msgTv)
            .setCancelable(false)
        val dlg = UiTheme.showThemedDialog(dlgBuilder, prefs.theme)

        Thread {
            try {
                val encFile = File(OnnxAddonManager.getAddonDir(this, OnnxAddonId.VOICE_ENCODER), "voice_encoder.onnx")
                VoiceEncoderOnnx(encFile).use { encoder ->
                    val embedding = contentResolver.openInputStream(uri)?.use { encoder.extractFromWav(it) }
                        ?: throw IllegalStateException("Cannot open WAV file")
                    val name = "Cloned_${java.util.UUID.randomUUID().toString().substring(0, 6)}"
                    val outFile = File(HolosEngineHolder.getCustomVoicesDir(this), "$name.bin")
                    VoiceEncoderOnnx.saveEmbeddingBin(embedding, outFile)
                    if (TtsModelCatalog.byId(prefs.selectedTtsModelId).supportsCustomVoices) {
                        prefs.selectedVoice = "custom:$name"
                    }
                    runOnUiThread {
                        dlg.dismiss()
                        Toast.makeText(this, tr("Голос $name створено та обрано!", "Voice $name cloned and selected!"), Toast.LENGTH_LONG).show()
                        rebuildFullUi()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dlg.dismiss()
                    Toast.makeText(this, tr("Помилка клонування: ", "Voice clone failed: ") + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ==================== REUSABLE CONTROLS ====================

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(p.secondaryText)
        setPadding(d(4), d(10), d(4), d(6))
    }

    private fun groupedCard(rows: List<View>): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiTheme.rounded(p.cardBg, d(16).toFloat(), p.divider, 1)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) }
        }
        rows.forEachIndexed { idx, row ->
            card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (idx < rows.lastIndex) {
                card.addView(
                    View(this).apply { setBackgroundColor(p.divider) },
                    LinearLayout.LayoutParams(MATCH_PARENT, 1).apply {
                        leftMargin = d(16); rightMargin = d(16)
                    }
                )
            }
        }
        return card
    }

    private fun toggleRow(
        label: String,
        subtitle: String? = null,
        initial: Boolean,
        onChanged: (Boolean) -> Unit,
    ): LinearLayout {
        var checked = initial
        val track = FrameLayout(this)
        val thumb = View(this)
        val thumbLp = FrameLayout.LayoutParams(d(20), d(20))

        fun renderSwitch() {
            track.background = if (checked) {
                UiTheme.rounded(p.accentBlue, d(14).toFloat())
            } else {
                UiTheme.rounded(p.sheetBg, d(14).toFloat(), p.mutedText, d(1).coerceAtLeast(1))
            }
            thumb.background = UiTheme.circle(if (checked) Color.WHITE else p.secondaryText)
            thumbLp.gravity = Gravity.CENTER_VERTICAL or if (checked) Gravity.END else Gravity.START
            thumbLp.leftMargin = d(3)
            thumbLp.rightMargin = d(3)
            thumb.layoutParams = thumbLp
        }

        track.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        track.addView(thumb, thumbLp)
        renderSwitch()

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(p.primaryText)
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(p.secondaryText)
                    setPadding(0, d(2), 0, 0)
                })
            }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(13), d(16), d(13))
            minimumHeight = d(48)
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = listOfNotNull(label, subtitle).joinToString(", ")
            textCol.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Switch::class.java.name
                    info.isCheckable = true
                    info.isChecked = checked
                }
            }
            addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = d(12) })
            addView(track, LinearLayout.LayoutParams(d(46), d(26)))
            setOnClickListener {
                checked = !checked
                renderSwitch()
                onChanged(checked)
            }
        }
    }

    private fun setStepperRowEnabled(row: LinearLayout, enabled: Boolean) {
        row.isEnabled = enabled
        row.alpha = if (enabled) 1f else 0.42f
        fun applyChildren(group: ViewGroup) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is android.widget.Button) {
                    child.isEnabled = enabled
                    child.isClickable = enabled
                } else if (child is ViewGroup) {
                    applyChildren(child)
                }
            }
        }
        applyChildren(row)
    }

    private fun stepperRow(
        label: String,
        valueText: () -> String,
        onMinus: () -> Unit,
        onPlus: () -> Unit,
    ): LinearLayout {
        val valTv = TextView(this).apply {
            text = valueText()
            contentDescription = "$label, ${valueText()}"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(p.primaryText)
            gravity = Gravity.CENTER
            minWidth = d(40)
        }
        fun roundBtn(sym: String, description: String, action: () -> Unit): TextView = android.widget.Button(this).apply {
            text = sym
            textSize = 18f
            gravity = Gravity.CENTER
            contentDescription = description
            setPadding(0, 0, 0, 0)
            minWidth = d(48)
            minHeight = d(48)
            setTextColor(p.primaryText)
            background = UiTheme.circle(p.inlineHighlightBg)
            setOnClickListener {
                action()
                valTv.text = valueText()
                valTv.contentDescription = "$label, ${valueText()}"
            }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            addView(valTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(10) })
            addView(roundBtn("−", tr("Зменшити: $label", "Decrease $label"), onMinus), LinearLayout.LayoutParams(d(48), d(48)).apply { rightMargin = d(8) })
            addView(roundBtn("+", tr("Збільшити: $label", "Increase $label"), onPlus), LinearLayout.LayoutParams(d(48), d(48)))
        }
        val stacked = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 360
        return LinearLayout(this).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(11), d(14), d(11))
            addView(TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(p.primaryText)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, if (stacked) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) }
               else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = d(8) })
            addView(controls, LinearLayout.LayoutParams(if (stacked) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT))
        }
    }

    private fun pickerRow(
        label: String,
        subtitle: String? = null,
        currentLabel: () -> String,
        options: List<Pair<String, String>>,
        selectedKey: (() -> String)? = null,
        itemIcon: ((String) -> Int)? = null,
        tintItemIcon: (String) -> Boolean = { true },
        itemSample: String? = null,
        itemTypeface: ((String) -> Typeface)? = null,
        currentTypeface: (() -> Typeface)? = null,
        unavailableItems: List<IconMenuItem> = emptyList(),
        onPicked: (String) -> Unit,
    ): LinearLayout {
        val stacked = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 360
        val row = LinearLayout(this)
        val value = TextView(this).apply {
            text = currentLabel()
            textSize = 13f
            setTextColor(p.primaryText)
            if (!stacked) {
                maxWidth = d(resources.configuration.screenWidthDp / 2).coerceAtLeast(d(72))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            currentTypeface?.invoke()?.let { typeface = it }
        }
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = UiTheme.rounded(p.inlineHighlightBg, d(10).toFloat())
            setPadding(d(12), d(7), d(12), d(7))
            addView(value, if (stacked) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                else LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_chevron_down)
                setColorFilter(p.primaryText)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(d(16), d(16)).apply { marginStart = d(6) })
        }
        fun updateDescription() {
            row.contentDescription = listOfNotNull(label, currentLabel(), subtitle).joinToString(", ")
        }
        fun pick(key: String) {
            onPicked(key)
            value.text = currentLabel()
            currentTypeface?.invoke()?.let { value.typeface = it }
            updateDescription()
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(p.primaryText)
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(p.secondaryText)
                    setPadding(0, d(2), 0, 0)
                })
            }
        }
        return row.apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = d(48)
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            }
            setPadding(d(16), d(12), d(14), d(12))
            addView(textCol, if (stacked) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) }
                else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = d(8) })
            addView(chip, LinearLayout.LayoutParams(if (stacked) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT))
            updateDescription()
            setOnClickListener {
                val selected = selectedKey?.invoke() ?: options.firstOrNull { it.second == currentLabel() }?.first
                if (itemIcon != null || unavailableItems.isNotEmpty()) {
                    UiTheme.showIconMenuDialog(
                        this@ReaderSettingsActivity,
                        activeTheme,
                        label,
                        options.map { (key, title) ->
                            val rowTypeface = itemTypeface?.invoke(key)
                            IconMenuItem(
                                iconRes = itemIcon?.invoke(key) ?: R.drawable.ic_settings,
                                tintIcon = tintItemIcon(key),
                                title = title,
                                subtitle = itemSample,
                                checked = selected?.let { it == key },
                                titleTypeface = rowTypeface,
                                subtitleTypeface = rowTypeface,
                            ) { pick(key) }
                        } + unavailableItems.map { it.copy(enabled = false) },
                        cancelLabel = tr("Скасувати", "Cancel"),
                        singleChoice = true,
                    )
                } else {
                    val labels = options.map { it.second }.toTypedArray()
                    val builder = UiTheme.dialogBuilder(this@ReaderSettingsActivity, activeTheme)
                        .setTitle(label)
                        .setSingleChoiceItems(labels, options.indexOfFirst { it.first == selected }) { dialog, which ->
                            dialog.dismiss()
                            pick(options[which].first)
                        }
                        .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    UiTheme.showThemedDialog(builder, activeTheme)
                }
            }
        }
    }

    private fun actionRow(
        label: String,
        subtitle: String? = null,
        trailing: String,
        addon: OnnxAddonId? = null,
        onClick: () -> Unit,
    ): LinearLayout {
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(p.primaryText)
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(p.secondaryText)
                    setPadding(0, d(2), 0, 0)
                })
            }
        }
        val action = TextView(this).apply {
            text = trailing
            textSize = 14f
            setTextColor(p.accentBlue)
        }
        var hasActiveDownload = false
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(13), d(16), d(13))
            addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = d(8) })
            addView(action)
            minimumHeight = d(48)
            isFocusable = true
            setOnClickListener {
                if (hasActiveDownload) showDownloadDetails()
                else if (addon == null || canRequestAddonDownload(addon)) onClick()
            }
        }
        if (addon != null) {
            row.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            row.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            textCol.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            action.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val horizontalText = textCol.layoutParams
            val horizontalAction = action.layoutParams
            val stackedText = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            val stackedAction = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) }
            addonDownloadRows[addon] = {
                val downloadState = ModelDownloadService.addonDownloadState(this, addon)
                hasActiveDownload = downloadState == AddonDownloadState.DOWNLOADING
                val cancelling = hasActiveDownload && ModelDownloadService.status?.cancelling == true
                val state = when (downloadState) {
                    AddonDownloadState.AVAILABLE -> trailing
                    AddonDownloadState.QUEUED -> tr("У черзі", "Queued")
                    AddonDownloadState.DOWNLOADING -> if (cancelling) tr("Скасування…", "Cancelling…") else tr("Завантажується", "Downloading")
                    AddonDownloadState.INSTALLED -> tr("Встановлено", "Installed")
                }
                val actionable = downloadState == AddonDownloadState.AVAILABLE
                val compact = actionable && resources.configuration.fontScale < 1.3f && resources.configuration.screenWidthDp >= 360
                val orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                if (row.orientation != orientation) {
                    row.orientation = orientation
                    textCol.layoutParams = if (compact) horizontalText else stackedText
                    action.layoutParams = if (compact) horizontalAction else stackedAction
                }
                if (action.text.toString() != state) action.text = state
                row.isEnabled = actionable || hasActiveDownload
                row.isClickable = actionable || hasActiveDownload
                action.setTextColor(if (actionable) p.accentBlue else p.secondaryText)
                val description = listOfNotNull(label, subtitle, state.removeSuffix(" ›"),
                    if (hasActiveDownload) tr("Деталі завантаження", "Download details") else null).joinToString(", ")
                if (row.contentDescription != description) row.contentDescription = description
            }
            addonDownloadRows.getValue(addon).invoke()
        }
        return row
    }

    private fun swatch(color: Int, uk: String, en: String) = ColorChoice(color, tr(uk, en), color)

    private fun themeSwatch(preview: Int) = ColorChoice(0, tr("За темою", "Theme default"), preview)

    private fun highlightColors() = listOf(
        swatch(0xFF4F8BFF.toInt(), "Синій", "Blue"),
        swatch(0xFFFACC15.toInt(), "Жовтий", "Yellow"),
        swatch(0xFF06B6D4.toInt(), "Блакитний", "Cyan"),
        swatch(0xFFF472B6.toInt(), "Рожевий", "Pink"),
        swatch(0xFF4ADE80.toInt(), "Зелений", "Green"),
    )

    private fun colorSwatchRow(
        label: String,
        swatches: List<ColorChoice<Int>>,
        selectedColor: Int,
        onPicked: (Int) -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(d(16), d(12), d(14), d(4))
        addView(TextView(context).apply {
            text = label
            textSize = 15f
            setTextColor(p.primaryText)
        })
        addView(context.colorChoices(p, swatches, selectedColor, onPicked))
    }

    companion object {
        private const val REQ_IMPORT_STRESS_ONNX = 9401
        private const val REQ_IMPORT_VOICE_ENCODER_ONNX = 9402
        private const val REQ_CLONE_WAV = 9403
        private const val REQ_IMPORT_LITERT = 9404
        private const val REQ_IMPORT_READER_BG = 9405
                const val EXTRA_TAB_INDEX = "tab_index"
        const val EXTRA_AS_SHEET = "as_sheet"
        private const val STATE_TAB_SCROLL_POSITIONS = "tab_scroll_positions"
        private const val STATE_SHEET_EXPANDED = "sheet_expanded"
        private const val STATE_TAB_INDEX = "state_tab_index"

        private val fontCache = ConcurrentHashMap<String, Typeface>()

        fun resolveFontAsset(
            context: Context,
            familyKey: String,
            bold: Boolean = false,
        ): Typeface {
            val cacheKey = ReaderFontCatalog.cacheKey(familyKey, bold)
            return fontCache.getOrPut(cacheKey) {
                val appAssets = context.applicationContext.assets
                ReaderFontCatalog.resolveFace(
                    familyKey = familyKey,
                    bold = bold,
                    loadAsset = { assetPath ->
                        try {
                            Typeface.createFromAsset(appAssets, assetPath)
                        } catch (_: Throwable) {
                            null
                        }
                    },
                    synthesizeBold = { regular -> Typeface.create(regular, Typeface.BOLD) },
                    platformFace = { family, isBold ->
                        val base = when (family) {
                            ReaderFontCatalog.PlatformFamily.SERIF -> Typeface.SERIF
                            ReaderFontCatalog.PlatformFamily.MONO -> Typeface.MONOSPACE
                            ReaderFontCatalog.PlatformFamily.SANS -> Typeface.SANS_SERIF
                        }
                        if (isBold) Typeface.create(base, Typeface.BOLD) else base
                    },
                )
            }
        }

        fun resolveTypeface(
            context: Context,
            prefs: ReaderPreferences,
            bookTypeface: Typeface? = null,
        ): Typeface = ReaderFontCatalog.resolveEffectiveFace(
            overrideBookFont = prefs.overrideBookFont,
            bookFace = bookTypeface,
        ) {
            resolveFontAsset(context, prefs.fontFamily, prefs.fontWeight >= 600)
        }
    }

    private fun showAccelFallbackPopup(
        engineTitle: String,
        reason: String,
        fallbackLabel: String,
        activeModelId: TtsModelId,
        offerLiteRtDownload: Boolean = false,
    ) {
        val message = tr(
            "$reason\n\nАктивний фолбек: $fallbackLabel.",
            "$reason\n\nActive fallback: $fallbackLabel.",
        )
        val builder = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("$engineTitle — недоступно", "$engineTitle — unavailable"))
            .setMessage(message)
            .setPositiveButton(tr("ОК", "OK"), null)
        if (offerLiteRtDownload) {
            builder.setNeutralButton(tr("Завантажити LiteRT", "Download LiteRT")) { _, _ ->
                downloadLiteRtBundleDialog()
            }
        } else if (HolosEngineHolder.loadValidProbeReport(this, activeModelId, prefs.cpuThreads) == null) {
            builder.setNeutralButton(tr("Запустити Probe", "Run Probe")) { _, _ ->
                runAccelerationProbeDialog(activeModelId)
            }
        }
        UiTheme.showThemedDialog(builder, prefs.theme)
    }

    private fun downloadLiteRtBundleDialog(autoActivate: Boolean = false) {
        val p = UiTheme.palette(prefs.theme)
        val statusView = TextView(this).apply {
            text = tr("Підключення до Hugging Face…", "Connecting to Hugging Face…")
            textSize = 14f
            setTextColor(p.primaryText)
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (16 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, padV)
        }
        val progressDialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(tr("Завантаження LiteRT", "Downloading LiteRT"))
                .setView(statusView)
                .setCancelable(false),
            prefs.theme,
        )
        val appCtx = applicationContext
        Thread({
            val result = runCatching {
                LiteRtBundle.downloadPinnedBundle(appCtx) { idx, total, name ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            statusView.text = tr(
                                "Завантаження ($idx/$total): $name…",
                                "Downloading ($idx/$total): $name…",
                            )
                        }
                    }
                }
            }
            runOnUiThread {
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.isSuccess) {
                    if (autoActivate) {
                        if (prefs.selectedTtsModelId == TtsModelId.SUPERTONIC_3) {
                            prefs.selectedTtsModelId = TtsModelId.HOLOS_FP32
                        }
                        prefs.onnxAccelerator = HolosEngineHolder.EP_LITERT
                    }
                    prefs.accelProbeReportJson = null
                    HolosEngineHolder.resetEngine()
                    Toast.makeText(
                        this,
                        if (autoActivate) {
                            tr("HolosTTS GPU (LiteRT) готово й активовано.", "HolosTTS GPU (LiteRT) ready and activated.")
                        } else {
                            tr("Модель LiteRT завантажено й перевірено (SHA-256).", "LiteRT model downloaded and verified (SHA-256).")
                        },
                        Toast.LENGTH_LONG,
                    ).show()
                    rebuildFullUi(restoreTabFocus = true)
                } else {
                    val err = result.exceptionOrNull()?.message ?: ""
                    UiTheme.showThemedDialog(
                        UiTheme.dialogBuilder(this, prefs.theme)
                            .setTitle(tr("Помилка завантаження LiteRT", "LiteRT download failed"))
                            .setMessage(tr(
                                "Не вдалося завантажити модель із Hugging Face.\n$err",
                                "Could not download the model from Hugging Face.\n$err",
                            ))
                            .setPositiveButton(tr("ОК", "OK"), null),
                        prefs.theme,
                    )
                }
            }
        }, "HolosLiteRtDownload").start()
    }

    private fun runAccelerationProbeDialog(activeModelId: TtsModelId) {
        val p = UiTheme.palette(prefs.theme)
        val statusView = TextView(this).apply {
            text = tr("Підготовка тестування рушіїв…", "Preparing engine benchmark…")
            textSize = 14f
            setTextColor(p.primaryText)
            val padH = (20 * resources.displayMetrics.density).toInt(); val padV = (16 * resources.displayMetrics.density).toInt(); setPadding(padH, padV, padH, padV)
        }
        val progressDialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(tr("Перевірка рушіїв (Probe)", "Probing speech engines"))
                .setView(statusView)
                .setCancelable(false),
            prefs.theme,
        )

        Thread({
            val report = runCatching {
                HolosEngineHolder.runAccelerationProbe(this, activeModelId) { step, total, label ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            statusView.text = tr(
                                "Тестування ($step/$total): $label…",
                                "Benchmarking ($step/$total): $label…",
                            )
                        }
                    }
                }
            }.getOrNull()
            runOnUiThread {
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (report == null) {
                    Toast.makeText(
                        this,
                        tr("Не вдалося завершити перевірку рушіїв", "Engine probe failed"),
                        Toast.LENGTH_LONG,
                    ).show()
                    return@runOnUiThread
                }
                val summary = AccelerationCapability.formatProbeSummary(report, english = AppStrings.isEnglish(this))
                val resultDialog = UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(tr("Результати Probe", "Probe Results"))
                    .setMessage(summary)
                    .setPositiveButton(tr("ОК", "OK")) { _, _ -> rebuildFullUi(restoreTabFocus = true) }
                if (report.recommendedEp == HolosEngineHolder.EP_LITERT && prefs.onnxAccelerator != HolosEngineHolder.EP_LITERT) {
                    resultDialog.setNeutralButton(tr("Обрати LiteRT GPU", "Use LiteRT GPU")) { _, _ ->
                        if (prefs.selectedTtsModelId == TtsModelId.SUPERTONIC_3) {
                            prefs.selectedTtsModelId = TtsModelId.HOLOS_FP32
                        }
                        prefs.onnxAccelerator = HolosEngineHolder.EP_LITERT
                        HolosEngineHolder.resetEngine()
                        rebuildFullUi(restoreTabFocus = true)
                    }
                } else if (report.recommendedEp.isNotBlank() && report.recommendedEp != HolosEngineHolder.EP_LITERT && prefs.onnxAccelerator != HolosEngineHolder.EP_AUTO) {
                    resultDialog.setNeutralButton(tr("Обрати «Авто»", "Use Auto")) { _, _ ->
                        prefs.onnxAccelerator = HolosEngineHolder.EP_AUTO
                        HolosEngineHolder.resetEngine()
                        rebuildFullUi(restoreTabFocus = true)
                    }
                }
                UiTheme.showThemedDialog(resultDialog, prefs.theme)
            }
        }, "HolosAccelProbe").start()
    }

}
