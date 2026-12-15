package com.holos.reader.tts

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.round

enum class ReaderTheme(val id: Int, val label: String, val labelEn: String) {
    LIGHT(0, "Світла", "Light"),
    GRAY(1, "Сіра", "Gray"),
    SEPIA(2, "Сепія", "Sepia"),
    GREEN(3, "Трава", "Green"),
    DARK(4, "Темна", "Dark"),
    CHERRY(5, "Вишня", "Cherry"),
    SKY(6, "Небо", "Sky"),
    NORD(7, "Nord", "Nord"),
    AMOLED(8, "AMOLED", "AMOLED");

    fun label(en: Boolean): String = if (en) labelEn else label

    companion object {
        fun fromId(id: Int): ReaderTheme = entries.firstOrNull { it.id == id } ?: DARK
    }
}

class ReaderPreferences internal constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE),
    )

    // --- App Language (SYSTEM / UK / EN) ---
    var appLanguage: String
        get() = prefs.getString("app_language", "SYSTEM") ?: "SYSTEM"
        set(v) = prefs.edit().putString("app_language", v).apply()

    // --- TTS & Voices ---
    var selectedTtsModel: String
        get() = prefs.getString("tts_model_id", TtsModelId.HOLOS_INT8.id) ?: TtsModelId.HOLOS_INT8.id
        set(v) = prefs.edit().putString("tts_model_id", v).apply()

    var selectedTtsModelId: TtsModelId
        get() = TtsModelId.fromId(selectedTtsModel)
        set(v) { selectedTtsModel = v.id }

    var supertonicEnglishPronunciation: Boolean
        get() = prefs.getBoolean("supertonic_en_pronunciation", false)
        set(v) = prefs.edit().putBoolean("supertonic_en_pronunciation", v).apply()

    var supertonicSteps: Int
        get() = readIntSafely("supertonic_steps", 5).coerceIn(2, 12)
        set(v) = prefs.edit().putInt("supertonic_steps", v.coerceIn(2, 12)).apply()

    var flashSrEnabled: Boolean
        get() = prefs.getBoolean("addon_flash_sr_enabled", false)
        set(v) = prefs.edit().putBoolean("addon_flash_sr_enabled", v).apply()

    var emotionPacingEnabled: Boolean
        get() = prefs.getBoolean("addon_emotion_pacing_enabled", false)
        set(v) = prefs.edit().putBoolean("addon_emotion_pacing_enabled", v).apply()

    var contextualStressEnabled: Boolean
        get() = prefs.getBoolean("addon_contextual_stress_enabled", false)
        set(v) = prefs.edit().putBoolean("addon_contextual_stress_enabled", v).apply()

    var showModelDownloadPopup: Boolean
        get() = prefs.getBoolean("show_model_download_popup", false)
        set(value) = prefs.edit().putBoolean("show_model_download_popup", value).apply()

    var modelDownloadNotificationPermissionAsked: Boolean
        get() = prefs.getBoolean("model_download_notification_permission_asked", false)
        set(value) = prefs.edit().putBoolean("model_download_notification_permission_asked", value).apply()

    // Reuse the old model-prompt key so upgrades do not repeat onboarding.
    var firstLaunchNarrationChoiceHandled: Boolean
        get() = prefs.getBoolean("first_launch_model_prompt_shown", false)
        set(v) = prefs.edit().putBoolean("first_launch_model_prompt_shown", v).apply()

    var selectedVoice: String?
        get() = prefs.getString("voice", null)
        set(v) = prefs.edit().putString("voice", v).apply()

    var adaptiveVoicesEnabled: Boolean
        get() = prefs.getBoolean("adaptive_voices", false)
        set(v) = prefs.edit().putBoolean("adaptive_voices", v).apply()

    var systemVoice: String?
        get() = prefs.getString("voice_system", null)
        set(v) = prefs.edit().putString("voice_system", v).apply()

    var dialogueVoice: String?
        get() = prefs.getString("voice_dialogue", null)
        set(v) = prefs.edit().putString("voice_dialogue", v).apply()

    fun assignNarratorVoice(model: TtsModelId, voice: String) {
        prefs.edit().putString("tts_model_id", model.id).putString("voice", voice).apply()
    }

    fun roleModel(role: VoiceRole): TtsModelId? {
        val id = prefs.getString("adaptive_model_${role.name}", null)
        return TtsModelId.entries.firstOrNull { it.id == id }
    }

    fun roleVoice(role: VoiceRole): String? =
        prefs.getString("adaptive_voice_${role.name}", null)

    fun assignRoleVoice(role: VoiceRole, model: TtsModelId, voice: String) {
        prefs.edit()
            .putString("adaptive_model_${role.name}", model.id)
            .putString("adaptive_voice_${role.name}", voice)
            .apply()
    }

    var speechSpeed: Float
        get() = readFloatSafely("speed", 1.1f).coerceIn(0.5f, 2.5f)
        set(v) = prefs.edit().putFloat("speed", v.coerceIn(0.5f, 2.5f)).apply()

    // Explicit audio narration mode: SYNTHESIZED_TTS (local/Android/remote) vs MEDIA_OVERLAY (publisher SMIL) (#207)
    var audioPlaybackMode: AudioPlaybackMode
        get() = AudioPlaybackMode.fromCode(prefs.getString("audio_playback_mode", AudioPlaybackMode.SYNTHESIZED_TTS.code))
        set(v) = prefs.edit().putString("audio_playback_mode", v.code).apply()

    var mediaOverlaySkipNotes: Boolean
        get() = prefs.getBoolean("media_overlay_skip_notes", true)
        set(v) = prefs.edit().putBoolean("media_overlay_skip_notes", v).apply()

    var cpuThreads: Int
        get() = readIntSafely("threads", 4).coerceIn(1, 8)
        set(v) = prefs.edit().putInt("threads", v.coerceIn(1, 8)).apply()

    // AUTO, NNAPI, XNNPACK, CPU, LiteRT, QNN
    var onnxAccelerator: String
        get() = prefs.getString("onnx_accelerator", "AUTO") ?: "AUTO"
        set(v) = prefs.edit().putString("onnx_accelerator", v).apply()

    var accelProbeReportJson: String?
        get() = prefs.getString("accel_probe_report_v1", null)
        set(v) {
            if (v == null) prefs.edit().remove("accel_probe_report_v1").apply()
            else prefs.edit().putString("accel_probe_report_v1", v).apply()
        }

    // TTS Highlighting (Granularity: WORD / PARAGRAPH / OFF; Style: HIGHLIGHTER / UNDERLINE / TEXT_COLOR)
    var ttsHighlightGranularity: String
        get() = prefs.getString("tts_hl_gran", "WORD") ?: "WORD"
        set(v) = prefs.edit().putString("tts_hl_gran", v).apply()

    var ttsHighlightStyle: String
        get() = prefs.getString("tts_hl_style", "HIGHLIGHTER") ?: "HIGHLIGHTER"
        set(v) = prefs.edit().putString("tts_hl_style", v).apply()

    var ttsHighlightColor: Int
        get() = readIntSafely("tts_hl_color", 0xFF4F8BFF.toInt())
        set(v) = prefs.edit().putInt("tts_hl_color", v).apply()

    // --- Font ---
    // Default OFF: respect embedded EPUB font / CSS hint unless user enables override
    var overrideBookFont: Boolean
        get() = prefs.getBoolean("override_book_font", false)
        set(v) = prefs.edit().putBoolean("override_book_font", v).apply()

    var fontSizeSp: Float
        get() = readFloatSafely("font_sp", 19f).coerceIn(14f, 28f)
        set(v) = prefs.edit().putFloat("font_sp", v.coerceIn(14f, 28f)).apply()

    var fontWeight: Int
        get() = readIntSafely("font_weight", 400).coerceIn(300, 700)
        set(v) = prefs.edit().putInt("font_weight", v.coerceIn(300, 700)).apply()

    // NOTO_SERIF, NOTO_SERIF_DISPLAY, DEJAVU_SERIF, LIBERATION_SERIF, CARLITO, NOTO_SANS, DEJAVU_SANS, NOTO_MONO
    var fontFamily: String
        get() = prefs.getString("font_family", if (useSerif) "SERIF" else "SANS") ?: "SANS"
        set(v) {
            prefs.edit().putString("font_family", v).putBoolean("serif", v == "SERIF").apply()
        }

    var useSerif: Boolean
        get() = prefs.getBoolean("serif", false)
        set(v) = prefs.edit().putBoolean("serif", v).putString("font_family", if (v) "SERIF" else "SANS").apply()

    var bionicReading: Boolean
        get() = prefs.getBoolean("bionic_reading", false)
        set(v) = prefs.edit().putBoolean("bionic_reading", v).apply()

    // --- Layout ---
    var paragraphMarginDp: Int
        get() = readIntSafely("para_margin_dp", 6).coerceIn(2, 24)
        set(v) = prefs.edit().putInt("para_margin_dp", v.coerceIn(2, 24)).apply()

    var lineSpacingMult: Float
        get() = readFloatSafely("line_spacing", 1.42f).coerceIn(1.1f, 2.0f)
        set(v) = prefs.edit().putFloat("line_spacing", v.coerceIn(1.1f, 2.0f)).apply()

    var letterSpacingEm: Float
        get() = readFloatSafely("letter_spacing", 0f).coerceIn(-0.02f, 0.12f)
        set(v) = prefs.edit().putFloat("letter_spacing", v.coerceIn(-0.02f, 0.12f)).apply()

    var textIndentDp: Int
        get() = readIntSafely("text_indent_dp", 0).coerceIn(0, 32)
        set(v) = prefs.edit().putInt("text_indent_dp", v.coerceIn(0, 32)).apply()

    var fullJustification: Boolean
        get() = prefs.getBoolean("full_justify", false)
        set(v) = prefs.edit().putBoolean("full_justify", v).apply()

    var respectPublisherStyles: Boolean
        get() = prefs.getBoolean("respect_publisher_styles", true)
        set(v) = prefs.edit().putBoolean("respect_publisher_styles", v).apply()

    var sideMarginDp: Int
        get() = readIntSafely("side_margin_dp", 18).coerceIn(8, 40)
        set(v) = prefs.edit().putInt("side_margin_dp", v.coerceIn(8, 40)).apply()

    var showHeader: Boolean
        get() = prefs.getBoolean("show_header", true)
        set(v) = prefs.edit().putBoolean("show_header", v).apply()

    var showFooter: Boolean
        get() = prefs.getBoolean("show_footer", true)
        set(v) = prefs.edit().putBoolean("show_footer", v).apply()

    var footerTapHidden: Boolean
        get() = prefs.getBoolean("footer_tap_hidden", false)
        set(v) = prefs.edit().putBoolean("footer_tap_hidden", v).apply()

    var showProgressBar: Boolean
        get() = prefs.getBoolean("show_progress_bar", false)
        set(v) = prefs.edit().putBoolean("show_progress_bar", v).apply()

    // AUTO, PORTRAIT, LANDSCAPE
    var screenOrientation: String
        get() = prefs.getString("screen_orientation", "AUTO") ?: "AUTO"
        set(v) = prefs.edit().putString("screen_orientation", v).apply()

    // --- Theme ---
    var theme: ReaderTheme
        get() = ReaderTheme.fromId(readIntSafely("theme", ReaderTheme.DARK.id))
        set(v) = prefs.edit().putInt("theme", v.id).apply()

    var readerThemeFollowsLibrary: Boolean
        get() = prefs.getBoolean("reader_theme_follows_library", true)
        set(v) = prefs.edit().putBoolean("reader_theme_follows_library", v).apply()

    var readerThemeOverride: ReaderTheme?
        get() {
            val raw = readIntSafely("reader_theme_override", -1)
            return if (raw < 0) null else ReaderTheme.fromId(raw)
        }
        set(v) {
            if (v == null) {
                prefs.edit().remove("reader_theme_override").putBoolean("reader_theme_follows_library", true).apply()
            } else {
                prefs.edit().putInt("reader_theme_override", v.id).putBoolean("reader_theme_follows_library", false).apply()
            }
        }

    val effectiveReaderTheme: ReaderTheme
        get() = if (readerThemeFollowsLibrary) theme else (readerThemeOverride ?: theme)

    var readerCustomPaletteEnabled: Boolean
        get() = prefs.getBoolean("reader_custom_palette_enabled", false)
        set(v) = prefs.edit().putBoolean("reader_custom_palette_enabled", v).apply()

    var readerCustomBgColor: Int
        get() = com.holos.reader.ui.ReaderCustomPalettePolicy.opaque(
            readIntSafely("reader_custom_bg_color", com.holos.reader.ui.ReaderCustomPalettePolicy.DEFAULT_CUSTOM_BG)
        )
        set(v) = prefs.edit().putInt("reader_custom_bg_color", com.holos.reader.ui.ReaderCustomPalettePolicy.opaque(v)).apply()

    var readerCustomTextColor: Int
        get() = com.holos.reader.ui.ReaderCustomPalettePolicy.opaque(
            readIntSafely("reader_custom_text_color", com.holos.reader.ui.ReaderCustomPalettePolicy.DEFAULT_CUSTOM_TEXT)
        )
        set(v) = prefs.edit().putInt("reader_custom_text_color", com.holos.reader.ui.ReaderCustomPalettePolicy.opaque(v)).apply()

    var readerCustomAccentColor: Int
        get() = com.holos.reader.ui.ReaderCustomPalettePolicy.opaque(
            readIntSafely("reader_custom_accent_color", com.holos.reader.ui.ReaderCustomPalettePolicy.DEFAULT_CUSTOM_ACCENT)
        )
        set(v) = prefs.edit().putInt("reader_custom_accent_color", com.holos.reader.ui.ReaderCustomPalettePolicy.opaque(v)).apply()

    var readerBackgroundMode: String
        get() = com.holos.reader.ui.ReaderBackgroundMode.fromKey(
            prefs.getString("reader_bg_mode", com.holos.reader.ui.ReaderBackgroundMode.NONE.key)
        ).key
        set(v) = prefs.edit().putString(
            "reader_bg_mode",
            com.holos.reader.ui.ReaderBackgroundMode.fromKey(v).key,
        ).apply()

    var readerBackgroundImagePath: String?
        get() = prefs.getString("reader_bg_image_path", null)?.takeIf { it.isNotBlank() }
        set(v) {
            if (v.isNullOrBlank()) prefs.edit().remove("reader_bg_image_path").apply()
            else prefs.edit().putString("reader_bg_image_path", v).apply()
        }

    var readerBackgroundDimming: Int
        get() = com.holos.reader.ui.ReaderCustomPalettePolicy.clampDimming(
            readIntSafely("reader_bg_dimming", com.holos.reader.ui.ReaderCustomPalettePolicy.DEFAULT_DIMMING_PERCENT)
        )
        set(v) = prefs.edit().putInt(
            "reader_bg_dimming",
            com.holos.reader.ui.ReaderCustomPalettePolicy.clampDimming(v),
        ).apply()

    val effectiveReaderCustomPaletteActive: Boolean
        get() = !readerThemeFollowsLibrary && readerCustomPaletteEnabled

    val effectiveReaderBackgroundMode: com.holos.reader.ui.ReaderBackgroundMode
        get() = if (readerThemeFollowsLibrary) {
            com.holos.reader.ui.ReaderBackgroundMode.NONE
        } else {
            com.holos.reader.ui.ReaderBackgroundMode.fromKey(readerBackgroundMode)
        }

    fun resetReaderThemeToLibrary() {
        prefs.edit()
            .remove("reader_theme_override")
            .putBoolean("reader_theme_follows_library", true)
            .putBoolean("reader_custom_palette_enabled", false)
            .putString("reader_bg_mode", com.holos.reader.ui.ReaderBackgroundMode.NONE.key)
            .remove("reader_bg_image_path")
            .putInt("reader_bg_dimming", com.holos.reader.ui.ReaderCustomPalettePolicy.DEFAULT_DIMMING_PERCENT)
            .apply()
    }

    // -1f = system brightness, 0.01f..1.0f = custom reader brightness
    var readerBrightness: Float
        get() = readFloatSafely("reader_brightness", -1f)
        set(v) = prefs.edit().putFloat("reader_brightness", if (v < 0f) -1f else v.coerceIn(0.01f, 1.0f)).apply()

    var invertImagesInDark: Boolean
        get() = prefs.getBoolean("invert_images_dark", false)
        set(v) = prefs.edit().putBoolean("invert_images_dark", v).apply()

    var highlightDialogues: Boolean
        get() = prefs.getBoolean("highlight_dialogues", false)
        set(v) = prefs.edit().putBoolean("highlight_dialogues", v).apply()

    var dialogueBackgroundEnabled: Boolean
        get() = prefs.getBoolean("dialogue_bg_enabled", true)
        set(v) = prefs.edit().putBoolean("dialogue_bg_enabled", v).apply()

    // 0 = theme accent tint; otherwise ARGB color (RGB channel used with translucent alpha)
    var dialogueBackgroundColor: Int
        get() = readIntSafely("dialogue_bg_color", 0)
        set(v) = prefs.edit().putInt("dialogue_bg_color", v).apply()

    // 0 = default theme text color; otherwise ARGB color
    var dialogueTextColor: Int
        get() = readIntSafely("dialogue_text_color", 0)
        set(v) = prefs.edit().putInt("dialogue_text_color", v).apply()

    // NORMAL, MEDIUM, BOLD
    var dialogueFontWeight: String
        get() = when (prefs.getString("dialogue_font_weight", "NORMAL")) {
            "MEDIUM", "BOLD" -> prefs.getString("dialogue_font_weight", "NORMAL") ?: "NORMAL"
            else -> "NORMAL"
        }
        set(v) = prefs.edit().putString("dialogue_font_weight", if (v == "MEDIUM" || v == "BOLD") v else "NORMAL").apply()

    // --- Reading Ruler (Manual Reading Band) ---
    var readingRulerEnabled: Boolean
        get() = prefs.getBoolean("reading_ruler_enabled", false)
        set(v) = prefs.edit().putBoolean("reading_ruler_enabled", v).apply()

    var readingRulerLineCount: Int
        get() = readIntSafely("reading_ruler_line_count", 1).coerceIn(1, 5)
        set(v) = prefs.edit().putInt("reading_ruler_line_count", v.coerceIn(1, 5)).apply()

    var readingRulerColor: Int
        get() = readIntSafely("reading_ruler_color", 0xFF4F8BFF.toInt())
        set(v) = prefs.edit().putInt("reading_ruler_color", v).apply()

    var readingRulerOpacityPct: Int
        get() = readIntSafely("reading_ruler_opacity_pct", 20).coerceIn(10, 50)
        set(v) = prefs.edit().putInt("reading_ruler_opacity_pct", v.coerceIn(10, 50)).apply()

    var readingRulerPositionFraction: Float
        get() = readFloatSafely("reading_ruler_position_fraction", 0.38f).let {
            if (it.isNaN() || it.isInfinite()) 0.38f else it.coerceIn(0f, 1f)
        }
        set(v) = prefs.edit().putFloat(
            "reading_ruler_position_fraction",
            if (v.isNaN() || v.isInfinite()) 0.38f else v.coerceIn(0f, 1f),
        ).apply()

    // --- Behavior ---
    var hideScrollbar: Boolean
        get() = prefs.getBoolean("hide_scrollbar", false)
        set(v) = prefs.edit().putBoolean("hide_scrollbar", v).apply()

    var volumeKeyScroll: Boolean
        get() = prefs.getBoolean("vol_key_scroll", false)
        set(v) = prefs.edit().putBoolean("vol_key_scroll", v).apply()

    var keepScreenAwake: Boolean
        get() = prefs.getBoolean("keep_screen_awake", true)
        set(v) = prefs.edit().putBoolean("keep_screen_awake", v).apply()

    var fullscreenMode: Boolean
        get() = prefs.getBoolean("fullscreen_mode", true)
        set(v) = prefs.edit().putBoolean("fullscreen_mode", v).apply()

    var autoScrollSpeed: Int
        get() = readIntSafely("auto_scroll_speed", 2).coerceIn(1, 5)
        set(v) = prefs.edit().putInt("auto_scroll_speed", v.coerceIn(1, 5)).apply()

    var autoAdvanceChapter: Boolean
        get() = prefs.getBoolean("auto_chapter", true)
        set(v) = prefs.edit().putBoolean("auto_chapter", v).apply()

    var sleepFadeEnabled: Boolean
        get() = prefs.getBoolean("sleep_fade", true)
        set(v) = prefs.edit().putBoolean("sleep_fade", v).apply()

    var audioEdgeFadeEnabled: Boolean
        get() = prefs.getBoolean("audio_edge_fade", true)
        set(v) = prefs.edit().putBoolean("audio_edge_fade", v).apply()

    var smartResumeEnabled: Boolean
        get() = prefs.getBoolean("smart_resume", true)
        set(v) = prefs.edit().putBoolean("smart_resume", v).apply()

    var chapterPauseEnabled: Boolean
        get() = prefs.getBoolean("chapter_pause", true)
        set(v) = prefs.edit().putBoolean("chapter_pause", v).apply()

    var chapterToneEnabled: Boolean
        get() = prefs.getBoolean("chapter_tone", false)
        set(v) = prefs.edit().putBoolean("chapter_tone", v).apply()

    var hapticFeedback: Boolean
        get() = prefs.getBoolean("haptic_feedback", true)
        set(v) = prefs.edit().putBoolean("haptic_feedback", v).apply()

    var readingTimeTrackingEnabled: Boolean
        get() = prefs.getBoolean("reading_time_tracking_enabled", true)
        set(v) = prefs.edit().putBoolean("reading_time_tracking_enabled", v).apply()

    var readingInactivityTimeoutSec: Int
        get() = readIntSafely("reading_inactivity_timeout_sec", 300).coerceIn(30, 1800)
        set(v) = prefs.edit().putInt("reading_inactivity_timeout_sec", v.coerceIn(30, 1800)).apply()

    var reduceMotionEnabled: Boolean
        get() = prefs.getBoolean("reduce_motion_enabled", false)
        set(v) = prefs.edit().putBoolean("reduce_motion_enabled", v).apply()

    var tapZoneScrollEnabled: Boolean
        get() = prefs.getBoolean("tap_zone_scroll_enabled", false)
        set(v) = prefs.edit().putBoolean("tap_zone_scroll_enabled", v).apply()

    var chapterSwipeEnabled: Boolean
        get() = prefs.getBoolean("chapter_swipe_enabled", false)
        set(v) = prefs.edit().putBoolean("chapter_swipe_enabled", v).apply()

    var fullscreenStatusOverlayEnabled: Boolean
        get() = prefs.getBoolean("fullscreen_status_overlay_enabled", false)
        set(v) = prefs.edit().putBoolean("fullscreen_status_overlay_enabled", v).apply()

    // --- Paginated Reflow & Adaptive Spreads (#204) ---
    // SCROLL (default), PAGINATED, PAGINATED_ADAPTIVE
    var readerLayoutMode: String
        get() = com.holos.reader.ui.ReaderLayoutMode.fromKey(
            prefs.getString("reader_layout_mode", com.holos.reader.ui.ReaderLayoutMode.SCROLL.key),
        ).key
        set(v) = prefs.edit().putString(
            "reader_layout_mode",
            com.holos.reader.ui.ReaderLayoutMode.fromKey(v).key,
        ).apply()

    var readerLayoutModeEnum: com.holos.reader.ui.ReaderLayoutMode
        get() = com.holos.reader.ui.ReaderLayoutMode.fromKey(readerLayoutMode)
        set(v) {
            readerLayoutMode = v.key
        }

    // --- Low-Motion E-Ink Reading Profile & Hardware Page Controls (#225) ---
    var eInkModeEnabled: Boolean
        get() = prefs.getBoolean("eink_mode_enabled", false)
        set(v) = prefs.edit().putBoolean("eink_mode_enabled", v).apply()

    var eInkVolumeKeysInverted: Boolean
        get() = prefs.getBoolean("eink_volume_keys_inverted", false)
        set(v) = prefs.edit().putBoolean("eink_volume_keys_inverted", v).apply()

    var eInkStaticControlsEnabled: Boolean
        get() = prefs.getBoolean("eink_static_controls_enabled", true)
        set(v) = prefs.edit().putBoolean("eink_static_controls_enabled", v).apply()

    fun shouldReduceMotion(context: Context): Boolean {
        if (eInkModeEnabled || reduceMotionEnabled) return true
        val scale = try {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        } catch (_: Exception) {
            1f
        }
        return scale <= 0f
    }

    var chapterPullStyle: String
        get() = prefs.getString("chapter_pull_style", "ELASTIC_CAPSULE_BADGE") ?: "ELASTIC_CAPSULE_BADGE"
        set(v) = prefs.edit().putString("chapter_pull_style", v).apply()

    var showChapterTimeLeft: Boolean
        get() = prefs.getBoolean("chapter_time_left", true)
        set(v) = prefs.edit().putBoolean("chapter_time_left", v).apply()

    var warmNightTint: Boolean
        get() = prefs.getBoolean("warm_night_tint", false)
        set(v) = prefs.edit().putBoolean("warm_night_tint", v).apply()

    var continuePulse: Boolean
        get() = prefs.getBoolean("continue_pulse", true)
        set(v) = prefs.edit().putBoolean("continue_pulse", v).apply()

    // --- Library ---
    var isGridView: Boolean
        get() = prefs.getBoolean("lib_grid", true)
        set(v) = prefs.edit().putBoolean("lib_grid", v).apply()

    var gridColumns: Int
        get() = readIntSafely("lib_cols", 3).coerceIn(2, 4)
        set(v) = prefs.edit().putInt("lib_cols", v.coerceIn(2, 4)).apply()

    var sortBy: String
        get() = prefs.getString("lib_sort", "RECENT") ?: "RECENT"
        set(v) = prefs.edit().putString("lib_sort", v).apply()

    var statusFilter: String
        get() = prefs.getString("lib_status", "ALL") ?: "ALL"
        set(v) = prefs.edit().putString("lib_status", v).apply()

    var collectionFilter: String?
        get() = prefs.getString("lib_collection_id", null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().apply {
            if (v.isNullOrBlank()) remove("lib_collection_id") else putString("lib_collection_id", v)
        }.apply()

    var seriesFilter: String?
        get() = prefs.getString("lib_series_filter", null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().apply {
            if (v.isNullOrBlank()) remove("lib_series_filter") else putString("lib_series_filter", v)
        }.apply()

    var activeSavedViewId: String?
        get() = prefs.getString("lib_saved_view_id", null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().apply {
            if (v.isNullOrBlank()) remove("lib_saved_view_id") else putString("lib_saved_view_id", v)
        }.apply()

    // --- Optional Reading Goals & Stats Visibility (#226) ---
    var dailyGoalMinutes: Int
        get() = readIntSafely("reading_goal_daily_min", 0).coerceIn(0, 1440)
        set(v) = prefs.edit().putInt("reading_goal_daily_min", v.coerceIn(0, 1440)).apply()

    var weeklyGoalMinutes: Int
        get() = readIntSafely("reading_goal_weekly_min", 0).coerceIn(0, 10080)
        set(v) = prefs.edit().putInt("reading_goal_weekly_min", v.coerceIn(0, 10080)).apply()

    var hideStreaks: Boolean
        get() = prefs.getBoolean("reading_stats_hide_streaks", false)
        set(v) = prefs.edit().putBoolean("reading_stats_hide_streaks", v).apply()

    var hideGoalNotifications: Boolean
        get() = prefs.getBoolean("reading_stats_hide_goal_notifications", false)
        set(v) = prefs.edit().putBoolean("reading_stats_hide_goal_notifications", v).apply()

    // --- Offline Dictionary & Optional Server Lookup (#194, S#28) ---
    var dictionarySourceLang: String
        get() = prefs.getString("dictionary_source_lang", "auto") ?: "auto"
        set(v) = prefs.edit().putString("dictionary_source_lang", v.ifBlank { "auto" }).apply()

    var dictionaryTargetLang: String
        get() = prefs.getString("dictionary_target_lang", "en") ?: "en"
        set(v) = prefs.edit().putString("dictionary_target_lang", v.ifBlank { "en" }).apply()

    var dictionaryPreferBilingual: Boolean
        get() = prefs.getBoolean("dictionary_prefer_bilingual", true)
        set(v) = prefs.edit().putBoolean("dictionary_prefer_bilingual", v).apply()

    // Strictly opt-in and independent from narration server consent
    var dictionaryServerLookupEnabled: Boolean
        get() = prefs.getBoolean("dictionary_server_lookup_enabled", false)
        set(v) = prefs.edit().putBoolean("dictionary_server_lookup_enabled", v).apply()

    var dictionaryServerOrigin: String
        get() = prefs.getString("dictionary_server_origin", "") ?: ""
        set(v) = prefs.edit().putString("dictionary_server_origin", v.trim()).apply()

    var dictionaryServerToken: String
        get() = prefs.getString("dictionary_server_token", "") ?: ""
        set(v) = prefs.edit().putString("dictionary_server_token", v.trim()).apply()

    var dictionaryServerAllowExternal: Boolean
        get() = prefs.getBoolean("dictionary_server_allow_external", false)
        set(v) = prefs.edit().putBoolean("dictionary_server_allow_external", v).apply()

    var openLastBookOnStart: Boolean
        get() = prefs.getBoolean("open_last", false)
        set(v) = prefs.edit().putBoolean("open_last", v).apply()

    var lastBookId: String?
        get() = prefs.getString("last_book_id", null)
        set(v) = prefs.edit().putString("last_book_id", v).apply()

    var dismissedUpdateTag: String?
        get() = prefs.getString("dismissed_update_tag", null)
        set(v) = prefs.edit().putString("dismissed_update_tag", v).apply()

    var downloadConcurrency: Int
        get() = VerifiedHttpDownloader.normalizeConcurrency(
            readIntSafely("download_concurrency", VerifiedHttpDownloader.DEFAULT_CONCURRENCY),
        )
        set(v) = prefs.edit().putInt("download_concurrency", VerifiedHttpDownloader.normalizeConcurrency(v)).apply()

    fun exportSafePreferences(): Map<String, Any> =
        com.holos.reader.epub.PortableLibraryBackup.filterSafePreferences(prefs.all)

    fun applySafePreferences(values: Map<String, Any>, synchronous: Boolean = false) {
        val safe = com.holos.reader.epub.PortableLibraryBackup.filterSafePreferences(values)
        if (safe.isEmpty()) return
        val editor = prefs.edit()
        for ((k, v) in safe) {
            when {
                v is Boolean -> editor.putBoolean(k, v)
                v is String -> editor.putString(k, v)
                k in FLOAT_PREF_KEYS -> coerceToFloat(v)?.let { editor.putFloat(k, it) }
                k in INT_PREF_KEYS -> coerceToInt(v)?.let { editor.putInt(k, it) }
                v is Int -> editor.putInt(k, v)
                v is Long -> editor.putLong(k, v)
                v is Float -> if (v.isFinite()) editor.putFloat(k, v)
                v is Double -> coerceToFloat(v)?.let { editor.putFloat(k, it) }
            }
        }
        if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    /**
     * Repairs any persisted numeric preferences stored under an incompatible XML type
     * (for example, Float entries written for Int keys by pre-58565088 backup restores).
     * Returns the number of repaired or cleared malformed entries.
     */
    fun repairLegacyNumericPreferences(synchronous: Boolean = false): Int {
        val all = prefs.all
        if (all.isEmpty()) return 0
        var repairedCount = 0
        val editor = prefs.edit()
        for (key in INT_PREF_KEYS) {
            val raw = all[key] ?: continue
            if (raw is Int) continue
            val coerced = coerceToInt(raw)
            if (coerced != null) {
                editor.putInt(key, coerced)
            } else {
                editor.remove(key)
            }
            repairedCount++
        }
        for (key in FLOAT_PREF_KEYS) {
            val raw = all[key] ?: continue
            if (raw is Float && raw.isFinite()) continue
            val coerced = coerceToFloat(raw)
            if (coerced != null) {
                editor.putFloat(key, coerced)
            } else {
                editor.remove(key)
            }
            repairedCount++
        }
        if (repairedCount > 0) {
            if (synchronous) editor.commit() else editor.apply()
        }
        return repairedCount
    }

    private fun readIntSafely(key: String, defaultValue: Int): Int {
        return try {
            prefs.getInt(key, defaultValue)
        } catch (_: ClassCastException) {
            val coerced = coerceToInt(prefs.all[key])
            if (coerced != null) {
                prefs.edit().putInt(key, coerced).apply()
                coerced
            } else {
                prefs.edit().remove(key).apply()
                defaultValue
            }
        }
    }

    private fun readFloatSafely(key: String, defaultValue: Float): Float {
        return try {
            val value = prefs.getFloat(key, defaultValue)
            if (value.isFinite()) {
                value
            } else {
                prefs.edit().remove(key).apply()
                defaultValue
            }
        } catch (_: ClassCastException) {
            val coerced = coerceToFloat(prefs.all[key])
            if (coerced != null) {
                prefs.edit().putFloat(key, coerced).apply()
                coerced
            } else {
                prefs.edit().remove(key).apply()
                defaultValue
            }
        }
    }

    companion object {
        internal val FLOAT_PREF_KEYS: Set<String> = setOf(
            "font_sp",
            "line_spacing",
            "letter_spacing",
            "speed",
            "reader_brightness",
            "reading_ruler_position_fraction",
        )

        internal val INT_PREF_KEYS: Set<String> = setOf(
            "supertonic_steps",
            "threads",
            "theme",
            "reader_theme_override",
            "font_weight",
            "para_margin_dp",
            "text_indent_dp",
            "side_margin_dp",
            "tts_hl_color",
            "auto_scroll_speed",
            "reading_inactivity_timeout_sec",
            "lib_cols",
            "download_concurrency",
            "dialogue_bg_color",
            "dialogue_text_color",
            "reading_ruler_line_count",
            "reading_ruler_color",
            "reading_ruler_opacity_pct",
            "reading_goal_daily_min",
            "reading_goal_weekly_min",
            "reader_custom_bg_color",
            "reader_custom_text_color",
            "reader_custom_accent_color",
            "reader_bg_dimming",
        )

        internal fun coerceToInt(raw: Any?): Int? = when (raw) {
            is Int -> raw
            is Long -> if (raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) raw.toInt() else null
            is Float -> {
                val d = raw.toDouble()
                if (raw.isFinite() && d in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
                    round(d).toInt()
                } else {
                    null
                }
            }
            is Double -> {
                if (raw.isFinite() && raw in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
                    round(raw).toInt()
                } else {
                    null
                }
            }
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
                    round(d).toInt()
                } else {
                    null
                }
            }
            is String -> {
                val trimmed = raw.trim()
                trimmed.toIntOrNull() ?: trimmed.toDoubleOrNull()?.let { d ->
                    if (d.isFinite() && d in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
                        round(d).toInt()
                    } else {
                        null
                    }
                }
            }
            else -> null
        }

        internal fun coerceToFloat(raw: Any?): Float? = when (raw) {
            is Float -> raw.takeIf { it.isFinite() }
            is Int -> raw.toFloat()
            is Long -> raw.toFloat().takeIf { it.isFinite() }
            is Double -> raw.toFloat().takeIf { it.isFinite() }
            is Number -> raw.toFloat().takeIf { it.isFinite() }
            is String -> raw.trim().toFloatOrNull()?.takeIf { it.isFinite() }
            else -> null
        }
    }
}
