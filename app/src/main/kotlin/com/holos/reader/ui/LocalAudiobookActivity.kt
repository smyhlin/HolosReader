package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.audiobook.AudiobookBookmarkLocator
import com.holos.reader.audiobook.AudiobookManifest
import com.holos.reader.audiobook.AudiobookManifestJson
import com.holos.reader.audiobook.AudiobookOriginKind
import com.holos.reader.audiobook.AudiobookTimeline
import com.holos.reader.audiobook.LocalAudiobookImporter
import com.holos.reader.audiobook.LocalAudiobookPlaybackController
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.util.BitmapDecode
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Dedicated local authored audiobook player Activity (#214).
 *
 * Pure Android Framework (zero AndroidX). Never initializes or consults any TTS engine.
 */
class LocalAudiobookActivity : Activity(), LocalAudiobookPlaybackController.Listener {

    private lateinit var db: BookDatabase
    private lateinit var prefs: ReaderPreferences
    private lateinit var palette: UiPalette
    private var bookRecord: BookRecord? = null

    internal var manifest: AudiobookManifest? = null
        private set
    internal var controller: LocalAudiobookPlaybackController? = null
        private set

    private lateinit var titleTv: TextView
    private lateinit var authorTv: TextView
    private lateinit var badgeTv: TextView
    private lateinit var warningTv: TextView
    private lateinit var coverIv: ImageView
    private lateinit var chapterTitleTv: TextView
    private lateinit var elapsedTv: TextView
    private lateinit var totalTv: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var playPauseBtn: TextView
    private lateinit var tools: LocalAudiobookTools
    private var displayedChapter = -1
    private var lastSpeed = 1.0f

    private var userScrubbing = false
    private var chapterAdapter: ArrayAdapter<String>? = null
    private val chapterLabels = mutableListOf<String>()
    private var displayedManifestRevision: Long = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = BookDatabase(this)
        prefs = ReaderPreferences(this)
        palette = UiTheme.palette(prefs.theme)

        val bookId = intent?.getStringExtra(EXTRA_BOOK_ID) ?: intent?.getStringExtra(ReaderActivity.EXTRA_BOOK_ID)
        if (bookId.isNullOrBlank()) {
            finish()
            return
        }
        val rec = db.getBook(bookId)
        if (rec == null) {
            Toast.makeText(this, tr("Аудіокнигу не знайдено", "Audiobook not found"), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val bookFile = db.getBookFile(rec)
        val loadedManifest = LocalAudiobookImporter.readManifest(bookFile)
        if (loadedManifest == null) {
            Toast.makeText(this, tr("Пошкоджений маніфест аудіокниги", "Invalid audiobook manifest"), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        bookRecord = rec
        manifest = loadedManifest
        prefs.lastBookId = rec.id

        buildUi(rec, loadedManifest)

        val (ctrl, reattached) = LocalAudiobookPlaybackController.acquireOrCreate(rec.id) {
            LocalAudiobookPlaybackController(
                context = this,
                bookId = rec.id,
                bookFile = bookFile,
                initialManifest = loadedManifest,
                db = db,
            )
        }
        ctrl.listener = this
        controller = ctrl
        if (!reattached) {
            ctrl.restoreSavedState()
            ctrl.bindToMediaService()
        }
        renderSnapshot(ctrl.snapshot())

        if (ctrl.manifest.tracks.any { !it.missing && it.durationMs <= 0L }) {
            val fileForProbe = bookFile
            val manifestForProbe = ctrl.manifest
            Thread({
                val probed = LocalAudiobookImporter.probeMissingTrackDurations(fileForProbe, manifestForProbe)
                if (probed != manifestForProbe) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && controller === ctrl) {
                            ctrl.applyProbedManifest(probed)
                        }
                    }
                }
            }, "holos-audiobook-duration-probe").apply {
                isDaemon = true
                start()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Keep foreground playback alive when backgrounded; persist exact position if paused/stopped.
        val ctrl = controller ?: return
        if (!ctrl.isPlaying || ctrl.isPaused) {
            ctrl.pauseIfPlaying(immediate = false)
        }
    }

    override fun onDestroy() {
        val ctrl = controller
        ctrl?.detachListener(this)
        if (isFinishing) {
            ctrl?.release(stopService = true)
        }
        super.onDestroy()
    }

    override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {
        if (!isFinishing && !isDestroyed) {
            renderSnapshot(snapshot)
        }
    }

    override fun onWarning(message: String) {
        if (!isFinishing && !isDestroyed) {
            warningTv.visibility = View.VISIBLE
            warningTv.text = message
        }
    }

    override fun onError(message: String) {
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    internal fun addBookmarkAtCurrentPosition(): BookDatabase.AudiobookBookmarkInsertResult {
        val rec = bookRecord ?: return BookDatabase.AudiobookBookmarkInsertResult.FAILED
        val ctrl = controller ?: return BookDatabase.AudiobookBookmarkInsertResult.FAILED
        val snap = ctrl.snapshot()
        val locator = AudiobookBookmarkLocator(
            trackIndex = snap.trackIndex,
            chapterIndex = snap.chapterIndex,
            positionMs = snap.globalPositionMs,
            chapterTitle = snap.chapterTitle,
            trackLocalMs = snap.trackLocalMs,
        )
        val excerpt = "${snap.chapterTitle} @ ${AudiobookTimeline.formatDurationMs(snap.globalPositionMs)}"
        return db.addAudiobookBookmark(
            bookId = rec.id,
            locator = locator,
            excerpt = excerpt,
            locatorJson = AudiobookManifestJson.serializeBookmarkLocator(locator),
        )
    }

    private fun buildUi(rec: BookRecord, m: AudiobookManifest) {
        val dp = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.canvasBg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Top bar
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = makeChipButton(palette, tr("← Назад", "← Back")) { finish() }.apply { setPadding(dp(14), dp(8), dp(14), dp(8)) }
        topRow.addView(backBtn)

        badgeTv = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            val isExportedTts = m.originAudioKind == AudiobookOriginKind.EXPORTED_GENERATED_TTS
            text = if (isExportedTts) {
                tr("ЕКСПОРТ TTS (M4B)", "EXPORTED TTS (M4B)")
            } else {
                tr("АВТОРСЬКА АУДІОКНИГА", "LOCAL AUDIOBOOK")
            }
            setTextColor(palette.accentBlue)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(palette.cardBg)
                setStroke(dp(1), palette.accentBlue)
            }
        }
        val badgeLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(10) }
        topRow.addView(badgeTv, badgeLp)
        root.addView(topRow)

        // Header card with cover + title + author
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        coverIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(palette.cardBg)
        }
        val coverBmp = db.getCoverFile(rec)?.let { BitmapDecode.decodeFileBounded(it.absolutePath, 256) }
        if (coverBmp != null) {
            coverIv.setImageBitmap(coverBmp)
            headerRow.addView(coverIv, LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(12) })
        }

        val metaCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleTv = TextView(this).apply {
            text = m.title
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(palette.primaryText)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        authorTv = TextView(this).apply {
            text = m.author
            textSize = 13f
            setTextColor(palette.mutedText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        metaCol.addView(titleTv)
        metaCol.addView(authorTv)
        headerRow.addView(metaCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(headerRow)

        // Metadata warnings banner (missing chapters / manifest gaps)
        warningTv = TextView(this).apply {
            textSize = 12f
            setTextColor(palette.accentBlue)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(palette.cardBg)
            }
            if (m.metadataWarnings.isNotEmpty()) {
                visibility = View.VISIBLE
                text = formatWarnings(m.metadataWarnings)
            } else {
                visibility = View.GONE
            }
        }
        root.addView(warningTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        chapterTitleTv = TextView(this).apply {
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(palette.primaryText)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(chapterTitleTv)

        seekBar = SeekBar(this).apply {
            max = 1000
            contentDescription = tr("Позиція в аудіокнизі", "Audiobook position")
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) updatePosition(sb, progress, commit = !userScrubbing)
                }

                override fun onStartTrackingTouch(sb: SeekBar) { userScrubbing = true }

                override fun onStopTrackingTouch(sb: SeekBar) {
                    userScrubbing = false
                    updatePosition(sb, sb.progress, commit = true)
                }

                private fun updatePosition(sb: SeekBar, progress: Int, commit: Boolean) {
                    val ctrl = controller ?: return
                    val total = ctrl.snapshot().totalDurationMs
                    if (total <= 0L) return
                    val target = total * progress / sb.max
                    elapsedTv.text = AudiobookTimeline.formatDurationMs(target)
                    if (commit) ctrl.seekToGlobalMs(target)
                }
            })
        }
        root.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val timeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        elapsedTv = TextView(this).apply { textSize = 12f; setTextColor(palette.mutedText) }
        totalTv = TextView(this).apply { textSize = 12f; setTextColor(palette.mutedText); gravity = Gravity.END }
        timeRow.addView(elapsedTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(totalTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(timeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun transport(label: String, description: String, action: () -> Unit) {
            val button = makeChipButton(palette, label, onClick = action).apply {
                contentDescription = description
            }
            transportRow.addView(button, chipParams(dp(2)))
        }
        transport("⏮", tr("Попередній розділ", "Previous chapter")) { controller?.prevChapter() }
        transport("-15s", tr("Назад на 15 секунд", "Back 15 seconds")) { controller?.skipRelativeMs(-15_000L) }
        transport("+30s", tr("Уперед на 30 секунд", "Forward 30 seconds")) { controller?.skipRelativeMs(30_000L) }
        transport("⏭", tr("Наступний розділ", "Next chapter")) { controller?.nextChapter() }
        playPauseBtn = makeChipButton(palette, tr("▶ Грати", "▶ Play"), primary = true) { controller?.togglePause() }
        root.addView(playPauseBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4)
        })
        root.addView(transportRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        tools = LocalAudiobookTools(
            this, palette,
            onSpeed = ::showSpeedDialog,
            onSleep = ::showSleepDialog,
            onBookmark = {
                val msg = when (addBookmarkAtCurrentPosition()) {
                    BookDatabase.AudiobookBookmarkInsertResult.SAVED ->
                        tr("Закладку збережено", "Bookmark saved")
                    BookDatabase.AudiobookBookmarkInsertResult.ALREADY_EXISTS ->
                        tr("Закладка в цій позиції вже існує", "Bookmark already exists at this position")
                    BookDatabase.AudiobookBookmarkInsertResult.FAILED ->
                        tr("Не вдалося зберегти закладку", "Could not save bookmark")
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            },
            onBookmarks = ::showBookmarksDialog,
        )
        root.addView(tools, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        val chaptersHeader = TextView(this).apply {
            text = tr("Розділи (${m.chapters.size})", "Chapters (${m.chapters.size})")
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(palette.mutedText)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(chaptersHeader)

        val liveManifest = controller?.manifest ?: m
        chapterLabels.clear()
        chapterLabels.addAll(formatChapterLabels(liveManifest))
        displayedManifestRevision = controller?.snapshot()?.manifestRevision ?: 0L
        chapterAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, chapterLabels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                val isCurrent = position == (controller?.getCurrentChapterIndex() ?: 0)
                tv.setTextColor(if (isCurrent) palette.accentBlue else palette.primaryText)
                tv.setTypeface(if (isCurrent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
                tv.textSize = 14f
                return tv
            }
        }
        // One scrolling surface: large text or warnings must never squeeze chapters to zero height.
        val chapterList = ListView(this).apply {
            setBackgroundColor(palette.canvasBg)
            itemsCanFocus = true
            // A disabled header is skipped when a keyboard drives the initial selection.
            addHeaderView(root)
            adapter = chapterAdapter
            setOnItemClickListener { _, _, position, _ ->
                if (position >= headerViewsCount) {
                    controller?.seekToChapter(position - headerViewsCount, autoPlay = true)
                }
            }
        }
        setContentView(chapterList)
    }

    private fun formatChapterLabels(m: AudiobookManifest): List<String> = m.chapters.map { ch ->
        val ts = AudiobookTimeline.formatDurationMs(ch.globalStartMs)
        val missingTag = if (ch.missingTrack) " [missing]" else ""
        "${formatChapterLabel(ch.index, ch.title)}  ($ts)$missingTag"
    }

    private fun refreshChapterLabelsIfNeeded(revision: Long) {
        if (displayedManifestRevision == revision) return
        val liveManifest = controller?.manifest ?: return
        displayedManifestRevision = revision
        chapterLabels.clear()
        chapterLabels.addAll(formatChapterLabels(liveManifest))
        chapterAdapter?.notifyDataSetChanged()
    }

    private fun renderSnapshot(snap: LocalAudiobookPlaybackController.Snapshot) {
        lastSpeed = snap.playbackSpeed
        refreshChapterLabelsIfNeeded(snap.manifestRevision)
        if (displayedChapter != snap.chapterIndex) {
            displayedChapter = snap.chapterIndex
            chapterTitleTv.text = formatChapterLabel(snap.chapterIndex, snap.chapterTitle)
            chapterAdapter?.notifyDataSetChanged()
        }
        totalTv.text = AudiobookTimeline.formatDurationMs(snap.totalDurationMs)
        if (!userScrubbing) {
            elapsedTv.text = AudiobookTimeline.formatDurationMs(snap.globalPositionMs)
            if (snap.totalDurationMs > 0L) {
                seekBar.progress = (snap.globalPositionMs.toDouble() * seekBar.max / snap.totalDurationMs).roundToInt()
            }
        }
        playPauseBtn.text = if (snap.isPlaying && !snap.isPaused) tr("⏸ Пауза", "⏸ Pause") else tr("▶ Грати", "▶ Play")
        tools.render(snap)
    }

    private fun formatChapterLabel(index: Int, rawTitle: String): String {
        val trimmed = rawTitle.trim()
        val num = index + 1
        return if (trimmed.startsWith("$num.") || trimmed.startsWith("$num ")) trimmed else "$num. $trimmed"
    }

    private fun showSpeedDialog() {
        val curSpeed = lastSpeed
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Швидкість відтворення", "Playback Speed"),
            localAudiobookSpeeds.map { sp ->
                IconMenuItem(
                    iconRes = R.drawable.ic_speed,
                    title = localAudiobookSpeedLabel(sp),
                    checked = kotlin.math.abs(curSpeed - sp) < 0.01f,
                ) { controller?.setSpeed(sp) }
            },
            cancelLabel = tr("Скасувати", "Cancel"),
            singleChoice = true,
        )
    }

    private fun showSleepDialog() {
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Таймер сну", "Sleep Timer"),
            listOf(
                IconMenuItem(R.drawable.ic_timer, tr("Вимкнути", "Off")) { controller?.clearSleepTimer() },
                IconMenuItem(R.drawable.ic_timer, tr("15 хв", "15 min")) { controller?.setSleepTimerMinutes(15) },
                IconMenuItem(R.drawable.ic_timer, tr("30 хв", "30 min")) { controller?.setSleepTimerMinutes(30) },
                IconMenuItem(R.drawable.ic_timer, tr("45 хв", "45 min")) { controller?.setSleepTimerMinutes(45) },
                IconMenuItem(R.drawable.ic_timer, tr("60 хв", "60 min")) { controller?.setSleepTimerMinutes(60) },
                IconMenuItem(R.drawable.ic_timer, tr("Кінець розділу", "End of chapter")) { controller?.setSleepEndOfChapter() },
            ),
            cancelLabel = tr("Скасувати", "Cancel"),
        )
    }

    private fun showBookmarksDialog() {
        val rec = bookRecord ?: return
        val bookmarks = db.listBookmarks(rec.id)
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, tr("Закладок ще немає", "No bookmarks yet"), Toast.LENGTH_SHORT).show()
            return
        }
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Закладки", "Bookmarks"),
            bookmarks.map { bm ->
                IconMenuItem(R.drawable.ic_bookmark, bm.excerpt) {
                    val parsed = AudiobookManifestJson.parseBookmarkLocator(bm.locatorJson)
                    if (parsed != null) {
                        controller?.seekToBookmark(parsed, autoPlay = false)
                    } else {
                        controller?.seekToGlobalMs(bm.blockIndex.toLong() * 1000L, autoPlay = false)
                    }
                }
            },
            cancelLabel = tr("Закрити", "Close"),
        )
    }

    private fun formatWarnings(warnings: List<String>): String =
        warnings.joinToString(" · ") { w ->
            when {
                w == "missing_chapter_metadata" -> tr("Мітки розділів відсутні — використано цілий файл", "No chapter markers — using full track")
                w.startsWith("missing_manifest_track:") -> tr("Пропущено відсутній трек: ${w.substringAfter(':')}", "Missing track in manifest: ${w.substringAfter(':')}")
                w.startsWith("multi_file_sequence_gap:") -> tr("Пропуск нумерації треків: ${w.substringAfter(':')}", "Track sequence gap: ${w.substringAfter(':')}")
                else -> w
            }
        }

    private fun tr(uk: String, en: String): String = AppStrings.t(this, uk, en)

    companion object {
        const val EXTRA_BOOK_ID = "book_id"
    }
}

internal val localAudiobookSpeeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

internal fun localAudiobookSpeedLabel(speed: Float): String =
    String.format(Locale.US, "%.2f", speed).removeSuffix("0") + "x"

private fun Context.makeChipButton(
    palette: UiPalette,
    label: String,
    primary: Boolean = false,
    onClick: () -> Unit,
): TextView {
    val d = resources.displayMetrics.density
    return TextView(this).apply {
        text = label
        textSize = 13f
        setTypeface(if (primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
        gravity = Gravity.CENTER
        minimumHeight = (48 * d).roundToInt()
        setPadding((4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt())
        setTextColor(if (primary) palette.canvasBg else palette.primaryText)
        background = GradientDrawable().apply {
            cornerRadius = 16f * d
            setColor(if (primary) palette.accentBlue else palette.cardBg)
        }
        isFocusable = true
        setOnClickListener { onClick() }
    }
}

private fun chipParams(margin: Int) =
    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        leftMargin = margin
        rightMargin = margin
    }

internal class LocalAudiobookTools(
    context: Context,
    palette: UiPalette,
    onSpeed: () -> Unit,
    onSleep: () -> Unit,
    onBookmark: () -> Unit,
    onBookmarks: () -> Unit,
) : LinearLayout(context) {
    private val gap = (2 * resources.displayMetrics.density).roundToInt()
    private val sleepLabel = AppStrings.t(context, "Сон", "Sleep")
    private val chapterLabel = AppStrings.t(context, "Розділ", "Chapter")
    private val speed = context.makeChipButton(palette, localAudiobookSpeedLabel(1f), onClick = onSpeed)
    private val sleep = context.makeChipButton(palette, sleepLabel, onClick = onSleep)
    private val add = context.makeChipButton(palette, AppStrings.t(context, "+ Закладка", "+ Bookmark"), onClick = onBookmark)
    private val list = context.makeChipButton(palette, AppStrings.t(context, "Закладки", "Bookmarks"), onClick = onBookmarks)
    private val bookmarks = LinearLayout(context).apply { isBaselineAligned = false }
    private val pairedWidth = 2 * (maxOf(add.requiredWidth(), list.requiredWidth()) + 2 * gap)
    private var displayedSpeed = 1f

    private fun TextView.requiredWidth() =
        ceil(paint.measureText(text.toString())).toInt() + paddingLeft + paddingRight

    init {
        orientation = VERTICAL
        val playback = LinearLayout(context).apply { isBaselineAligned = false }
        playback.addView(speed, chipParams(gap))
        playback.addView(sleep, chipParams(gap))
        addView(playback)
        bookmarks.addView(add, chipParams(gap))
        bookmarks.addView(list, chipParams(gap))
        addView(bookmarks, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = gap * 2
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Use the actual scaled label widths, not display width or a font-scale breakpoint.
        val stack = pairedWidth > MeasureSpec.getSize(widthMeasureSpec)
        val direction = if (stack) VERTICAL else HORIZONTAL
        if (bookmarks.orientation != direction) {
            bookmarks.orientation = direction
            for (i in 0 until bookmarks.childCount) {
                val params = bookmarks.getChildAt(i).layoutParams as LayoutParams
                params.width = if (stack) LayoutParams.MATCH_PARENT else 0
                params.weight = if (stack) 0f else 1f
                params.topMargin = if (stack && i > 0) 2 * gap else 0
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun render(snapshot: LocalAudiobookPlaybackController.Snapshot) {
        if (snapshot.playbackSpeed != displayedSpeed) {
            displayedSpeed = snapshot.playbackSpeed
            speed.text = localAudiobookSpeedLabel(displayedSpeed)
        }
        val status = when {
            snapshot.sleepEndOfChapter -> chapterLabel
            snapshot.sleepRemainingMs > 0L -> AudiobookTimeline.formatDurationMs(snapshot.sleepRemainingMs)
            else -> null
        }
        val label = if (status == null) sleepLabel else "$sleepLabel\n$status"
        if (sleep.text != label) sleep.text = label
    }
}
