package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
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
    private lateinit var speedBtn: TextView
    private lateinit var sleepBtn: TextView
    private lateinit var bookmarkBtn: TextView
    private lateinit var bookmarksListBtn: TextView
    private lateinit var chapterListView: ListView

    private var userScrubbing = false
    private var chapterAdapter: ArrayAdapter<String>? = null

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

        val ctrl = LocalAudiobookPlaybackController(
            context = this,
            bookId = rec.id,
            bookFile = bookFile,
            initialManifest = loadedManifest,
            db = db,
        )
        ctrl.listener = this
        controller = ctrl
        ctrl.restoreSavedState()
        ctrl.bindToMediaService()
        renderSnapshot(ctrl.snapshot())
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
        ctrl?.listener = null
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

    internal fun addBookmarkAtCurrentPosition(): Boolean {
        val rec = bookRecord ?: return false
        val ctrl = controller ?: return false
        val snap = ctrl.snapshot()
        val locator = AudiobookBookmarkLocator(
            trackIndex = snap.trackIndex,
            chapterIndex = snap.chapterIndex,
            positionMs = snap.globalPositionMs,
            chapterTitle = snap.chapterTitle,
        )
        val excerpt = "${snap.chapterTitle} @ ${AudiobookTimeline.formatDurationMs(snap.globalPositionMs)}"
        val posSec = (snap.globalPositionMs / 1000L).toInt().coerceAtLeast(0)
        db.addBookmark(
            bookId = rec.id,
            chapterIndex = snap.chapterIndex,
            blockIndex = posSec,
            excerpt = excerpt,
            locatorJson = AudiobookManifestJson.serializeBookmarkLocator(locator),
        )
        return true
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
        val backBtn = makeChipButton(tr("← Назад", "← Back")) { finish() }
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
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val total = controller?.snapshot()?.totalDurationMs ?: 0L
                        elapsedTv.text = AudiobookTimeline.formatDurationMs((total * progress) / 1000L)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { userScrubbing = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    userScrubbing = false
                    val ctrl = controller ?: return
                    val total = ctrl.snapshot().totalDurationMs
                    if (total > 0L) ctrl.seekToGlobalMs((total * (sb?.progress ?: 0)) / 1000L)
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
        transportRow.addView(makeChipButton("⏮") { controller?.prevChapter() }, makeRowLp(dp(4)))
        transportRow.addView(makeChipButton("-15s") { controller?.skipRelativeMs(-15_000L) }, makeRowLp(dp(4)))
        playPauseBtn = makeChipButton(tr("▶ Грати", "▶ Play"), primary = true) { controller?.togglePause() }
        transportRow.addView(playPauseBtn, makeRowLp(dp(6)))
        transportRow.addView(makeChipButton("+30s") { controller?.skipRelativeMs(30_000L) }, makeRowLp(dp(4)))
        transportRow.addView(makeChipButton("⏭") { controller?.nextChapter() }, makeRowLp(dp(4)))
        root.addView(transportRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        speedBtn = makeChipButton("1.0x") { showSpeedDialog() }
        sleepBtn = makeChipButton(tr("Сон", "Sleep")) { showSleepDialog() }
        bookmarkBtn = makeChipButton(tr("+ Закладка", "+ Bookmark")) {
            if (addBookmarkAtCurrentPosition()) {
                Toast.makeText(this, tr("Закладку збережено", "Bookmark saved"), Toast.LENGTH_SHORT).show()
            }
        }
        bookmarksListBtn = makeChipButton(tr("Закладки", "Bookmarks")) { showBookmarksDialog() }
        toolsRow.addView(speedBtn, makeRowLp(dp(4)))
        toolsRow.addView(sleepBtn, makeRowLp(dp(4)))
        toolsRow.addView(bookmarkBtn, makeRowLp(dp(4)))
        toolsRow.addView(bookmarksListBtn, makeRowLp(dp(4)))
        root.addView(toolsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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

        val chapterLabels = m.chapters.map { ch ->
            val ts = AudiobookTimeline.formatDurationMs(ch.globalStartMs)
            val missingTag = if (ch.missingTrack) " [missing]" else ""
            "${ch.index + 1}. ${ch.title}  ($ts)$missingTag"
        }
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
        chapterListView = ListView(this).apply {
            adapter = chapterAdapter
            setOnItemClickListener { _, _, position, _ -> controller?.seekToChapter(position, autoPlay = true) }
        }
        root.addView(chapterListView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun renderSnapshot(snap: LocalAudiobookPlaybackController.Snapshot) {
        chapterTitleTv.text = "${snap.chapterIndex + 1}. ${snap.chapterTitle}"
        elapsedTv.text = AudiobookTimeline.formatDurationMs(snap.globalPositionMs)
        totalTv.text = AudiobookTimeline.formatDurationMs(snap.totalDurationMs)
        if (!userScrubbing && snap.totalDurationMs > 0L) {
            seekBar.progress = ((snap.globalPositionMs * 1000L) / snap.totalDurationMs).toInt().coerceIn(0, 1000)
        }
        playPauseBtn.text = if (snap.isPlaying && !snap.isPaused) tr("⏸ Пауза", "⏸ Pause") else tr("▶ Грати", "▶ Play")
        speedBtn.text = String.format(Locale.US, "%.2gx", snap.playbackSpeed)
        sleepBtn.text = when {
            snap.sleepEndOfChapter -> tr("Сон: розділ", "Sleep: Ch")
            snap.sleepRemainingMs > 0L -> tr("Сон: ${AudiobookTimeline.formatDurationMs(snap.sleepRemainingMs)}", "Sleep: ${AudiobookTimeline.formatDurationMs(snap.sleepRemainingMs)}")
            else -> tr("Сон", "Sleep")
        }
        chapterAdapter?.notifyDataSetChanged()
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val labels = speeds.map { String.format(Locale.US, "%.2gx", it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(tr("Швидкість відтворення", "Playback Speed"))
            .setItems(labels) { _, which -> controller?.setSpeed(speeds[which]) }
            .show()
    }

    private fun showSleepDialog() {
        val labels = arrayOf(
            tr("Вимкнути", "Off"),
            tr("15 хв", "15 min"),
            tr("30 хв", "30 min"),
            tr("45 хв", "45 min"),
            tr("60 хв", "60 min"),
            tr("Кінець розділу", "End of chapter"),
        )
        AlertDialog.Builder(this)
            .setTitle(tr("Таймер сну", "Sleep Timer"))
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> controller?.clearSleepTimer()
                    1 -> controller?.setSleepTimerMinutes(15)
                    2 -> controller?.setSleepTimerMinutes(30)
                    3 -> controller?.setSleepTimerMinutes(45)
                    4 -> controller?.setSleepTimerMinutes(60)
                    5 -> controller?.setSleepEndOfChapter()
                }
            }
            .show()
    }

    private fun showBookmarksDialog() {
        val rec = bookRecord ?: return
        val bookmarks = db.listBookmarks(rec.id)
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, tr("Закладок ще немає", "No bookmarks yet"), Toast.LENGTH_SHORT).show()
            return
        }
        val labels = bookmarks.map { it.excerpt }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(tr("Закладки", "Bookmarks"))
            .setItems(labels) { _, which ->
                val bm = bookmarks[which]
                val parsed = AudiobookManifestJson.parseBookmarkLocator(bm.locatorJson)
                val targetMs = parsed?.positionMs ?: (bm.blockIndex.toLong() * 1000L)
                controller?.seekToGlobalMs(targetMs, autoPlay = false)
            }
            .show()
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

    private fun makeChipButton(label: String, primary: Boolean = false, onClick: () -> Unit): TextView {
        val d = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 13f
            setTypeface(if (primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
            gravity = Gravity.CENTER
            setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
            setTextColor(if (primary) palette.canvasBg else palette.primaryText)
            background = GradientDrawable().apply {
                cornerRadius = 16f * d
                setColor(if (primary) palette.accentBlue else palette.cardBg)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeRowLp(marginPx: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = marginPx
            rightMargin = marginPx
        }

    private fun tr(uk: String, en: String): String = AppStrings.t(this, uk, en)

    companion object {
        const val EXTRA_BOOK_ID = "book_id"
    }
}
