package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.R
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.BookmarkRecord
import com.holos.reader.epub.EpubNavigationHelper
import com.holos.reader.epub.LandmarkEntry
import com.holos.reader.epub.PrintPageEntry
import com.holos.reader.epub.SpineItem
import com.holos.reader.epub.TocEntry
import com.holos.reader.remote.ReaderSyncCoordinator
import com.holos.reader.tts.ReaderPreferences
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Full-screen Readest-style TOC, Bookmarks, Print Pages, and Landmarks sheet (#186):
 * - Top bar: Back, live Search (chapters SQLite LIKE / printed page go-to), Jump-to-Current
 * - Book header: rounded cover thumbnail, title, author, chapter count
 * - Virtualized ListView supporting:
 *   - Tab 0 (Contents): optional context-aware "Start of main content" landmark action + chapters + current marker
 *   - Tab 1 (Bookmarks): saved bookmarks with revision-safe locator jump
 *   - Tab 2 (Pages, when publisher page-list exists): publisher print page labels (distinct from reflow estimates)
 *   - Tab 3 (Landmarks, when publisher landmarks exist): EPUB 3 landmarks
 * - Bottom horizontally scrollable tab bar (font_scale=2.0 safe, >=48dp targets)
 */
class TocSheetController(
    private val activity: Activity,
    private val db: BookDatabase,
    private val prefs: ReaderPreferences,
    private val onSelectChapter: (TocEntry) -> Unit,
    private val onSelectBookmark: (BookmarkRecord) -> Unit,
    private val onDeleteBookmark: ((BookmarkRecord) -> Unit)? = null,
    private val onOpenBookSearch: (() -> Unit)? = null,
    private val onOpenAnnotations: (() -> Unit)? = null,
    private val onOpenVocabulary: (() -> Unit)? = null,
    private val onOpenGlossary: (() -> Unit)? = null,
    private val onSelectPrintPage: ((PrintPageEntry) -> Unit)? = null,
    private val onSelectLandmark: ((LandmarkEntry) -> Unit)? = null,
    private val onJumpStartOfMainContent: (() -> Unit)? = null,
    private val onDismiss: (() -> Unit)? = null,
) {
    companion object {
        const val TAB_CONTENTS = 0
        const val TAB_BOOKMARKS = 1
        const val TAB_PAGES = 2
        const val TAB_LANDMARKS = 3

        internal fun isUnplacedBookmark(bookmark: BookmarkRecord): Boolean =
            bookmark.chapterIndex < 0 || bookmark.blockIndex < 0

        internal fun bookmarkDeleteConfirmationMessage(
            english: Boolean,
            syncEnabled: Boolean,
            excerpt: String,
        ): String {
            val preview = com.holos.reader.epub.PublicationLocatorResolver.safePrefix(excerpt.trim(), 80, expandForward = true)
            val scope = if (syncEnabled) {
                if (english) {
                    "Reading Sync is enabled. Removing this unplaced bookmark will also remove it from your other synced devices."
                } else {
                    "Синхронізацію читання увімкнено. Видалення цієї нерозміщеної закладки також прибере її на інших синхронізованих пристроях."
                }
            } else {
                if (english) {
                    "Reading Sync is off. This will remove the unplaced bookmark only on this device."
                } else {
                    "Синхронізацію читання вимкнено. Нерозміщену закладку буде видалено лише на цьому пристрої."
                }
            }
            return if (preview.isNotEmpty()) "$scope\n\n«$preview»" else scope
        }
    }

    val root: FrameLayout
    private val sheet: LinearLayout
    private val backBtn: ImageView
    private val jumpCurBtn: ImageView
    private val searchInput: EditText
    private val clearSearchBtn: ImageView
    private val sectionBannerTv: TextView
    private val emptyState: TextView
    private val coverImg: ImageView
    private val titleTv: TextView
    private val authorTv: TextView
    private val listView: ListView
    private val tocTabBtn: TextView
    private val bmTabBtn: TextView
    private val pagesTabBtn: TextView
    private val landmarksTabBtn: TextView
    private val bookSearchBtn: TextView
    private val notesTabBtn: TextView?
    private val vocabTabBtn: TextView?
    private val glossaryTabBtn: TextView?

    private val searchHandler = Handler(Looper.getMainLooper())
    private val searchWorker = Executors.newSingleThreadExecutor()
    private var searchTask: Future<*>? = null
    private var searchGeneration = 0L
    private val runSearch = Runnable { reloadCurrentFilter() }

    private var book: BookRecord? = null
    private var currentChapter: Int = 0
    private var activeTab: Int = TAB_CONTENTS
    private var tocRows: List<RowItem> = emptyList()
    private var bookmarks: List<BookmarkRecord> = emptyList()
    private var oversizedBookmarkIds: Set<Long> = emptySet()
    private var pageList: List<PrintPageEntry> = emptyList()
    private var filteredPageList: List<PrintPageEntry> = emptyList()
    private var landmarks: List<LandmarkEntry> = emptyList()
    private var spineItems: List<SpineItem> = emptyList()

    private sealed class RowItem {
        data class StartOfMainContent(val landmark: LandmarkEntry) : RowItem()
        data class Chapter(val entry: TocEntry) : RowItem()
        data class CurrentMarker(val chapterIndex: Int) : RowItem()
    }

    private val dp = activity.resources.displayMetrics.density
    private fun d(v: Int): Int = (v * dp).toInt()
    private fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
    private fun isEn(): Boolean = AppStrings.isEnglish(activity)

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = when (activeTab) {
            TAB_CONTENTS -> tocRows.size
            TAB_BOOKMARKS -> bookmarks.size
            TAB_PAGES -> filteredPageList.size
            TAB_LANDMARKS -> landmarks.size
            else -> 0
        }

        override fun getItem(position: Int): Any = when (activeTab) {
            TAB_CONTENTS -> tocRows[position]
            TAB_BOOKMARKS -> bookmarks[position]
            TAB_PAGES -> filteredPageList[position]
            TAB_LANDMARKS -> landmarks[position]
            else -> Unit
        }

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = UiTheme.readerPalette(prefs)
            val en = isEn()
            val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = d(48)
                setPadding(d(16), d(13), d(16), d(13))
                addView(TextView(activity).apply {
                    tag = "left"
                    textSize = 15f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(TextView(activity).apply {
                    tag = "right"
                    textSize = 12f
                    setPadding(d(12), 0, 0, 0)
                })
                addView(ImageView(activity).apply {
                    tag = "delete_btn"
                    setImageResource(R.drawable.ic_delete)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    minimumWidth = d(48)
                    minimumHeight = d(48)
                    setPadding(d(12), d(12), d(12), d(12))
                    visibility = View.GONE
                }, LinearLayout.LayoutParams(d(48), d(48)).apply {
                    marginStart = d(4)
                })
            }
            val left = row.findViewWithTag<TextView>("left")
            val right = row.findViewWithTag<TextView>("right")
            right.maxLines = 1
            right.ellipsize = TextUtils.TruncateAt.END
            right.gravity = Gravity.START
            val deleteBtn = row.findViewWithTag<ImageView>("delete_btn")
            deleteBtn.visibility = View.GONE
            deleteBtn.setOnClickListener(null)
            deleteBtn.isFocusable = false
            deleteBtn.isClickable = false
            deleteBtn.contentDescription = null
            row.setOnClickListener(null)
            row.isClickable = false
            row.isFocusable = false
            val chapterCount = book?.chapterCount ?: 0

            when (activeTab) {
                TAB_CONTENTS -> {
                    when (val item = tocRows[position]) {
                        is RowItem.StartOfMainContent -> {
                            row.tag = "toc_start_main_content"
                            left.text = tr("▸  Початок основного тексту", "▸  Start of main content")
                            left.setTextColor(p.accentBlue)
                            left.setTypeface(null, Typeface.BOLD)
                            right.text = tr("Розд. ${item.landmark.spineIndex + 1}", "Ch. ${item.landmark.spineIndex + 1}")
                            right.setTextColor(p.accentBlue)
                            row.contentDescription = tr(
                                "Початок основного тексту, ${item.landmark.title}, розділ ${item.landmark.spineIndex + 1}",
                                "Start of main content, ${item.landmark.title}, chapter ${item.landmark.spineIndex + 1}",
                            )
                        }
                        is RowItem.CurrentMarker -> {
                            row.tag = "toc_current_marker"
                            left.text = tr("●  Поточна позиція", "●  Current position")
                            left.setTextColor(p.accentBlue)
                            left.setTypeface(null, Typeface.BOLD)
                            right.text = "${item.chapterIndex + 1}"
                            right.setTextColor(p.accentBlue)
                            row.contentDescription = tr(
                                "Поточна позиція, розділ ${item.chapterIndex + 1}",
                                "Current position, chapter ${item.chapterIndex + 1}",
                            )
                        }
                        is RowItem.Chapter -> {
                            row.tag = "toc_chapter_row"
                            val indent = "  ".repeat(item.entry.depth.coerceAtMost(3))
                            left.text = "$indent${item.entry.title}"
                            left.setTextColor(p.primaryText)
                            left.setTypeface(null, if (item.entry.spineIndex == currentChapter) Typeface.BOLD else Typeface.NORMAL)
                            right.text = "${item.entry.spineIndex + 1}"
                            right.setTextColor(p.secondaryText)
                            row.contentDescription = null
                        }
                    }
                }
                TAB_BOOKMARKS -> {
                    row.tag = "toc_bookmark_row"
                    val bm = bookmarks[position]
                    left.text = bm.excerpt
                    val unplaced = isUnplacedBookmark(bm)
                    val oversized = bm.id in oversizedBookmarkIds
                    left.setTextColor(if (unplaced) p.secondaryText else p.primaryText)
                    left.setTypeface(null, Typeface.NORMAL)
                    val statusLabel = when {
                        unplaced && oversized -> tr(
                            "Не розміщено · Локально\n(задовга для синхронізації)",
                            "Unplaced · Local only\n(too large to sync)",
                        )
                        unplaced -> tr("Не розміщено", "Unplaced")
                        oversized -> tr(
                            "Розд. ${bm.chapterIndex + 1} · Локально\n(задовга для синхронізації)",
                            "Ch. ${bm.chapterIndex + 1} · Local only\n(too large to sync)",
                        )
                        else -> tr("Розд. ${bm.chapterIndex + 1}", "Ch. ${bm.chapterIndex + 1}")
                    }
                    right.maxLines = if (oversized) 2 else 1
                    right.gravity = if (oversized) Gravity.END else Gravity.START
                    right.text = statusLabel
                    right.setTextColor(if (unplaced || oversized) p.mutedText else p.secondaryText)
                    val a11yStatus = statusLabel.replace('\n', ' ')
                    if (unplaced && onDeleteBookmark != null) {
                        deleteBtn.visibility = View.VISIBLE
                        deleteBtn.setColorFilter(p.secondaryText)
                        deleteBtn.isFocusable = true
                        deleteBtn.isClickable = true
                        deleteBtn.contentDescription = if (bm.excerpt.isNotBlank()) {
                            tr("Видалити нерозміщену закладку: ${bm.excerpt}", "Remove unplaced bookmark: ${bm.excerpt}")
                        } else {
                            tr("Видалити нерозміщену закладку", "Remove unplaced bookmark")
                        }
                        deleteBtn.setOnClickListener { confirmDeleteUnplacedBookmark(bm) }
                        row.isClickable = true
                        row.isFocusable = true
                        row.setOnClickListener {
                            hide()
                            onSelectBookmark(bm)
                        }
                        row.contentDescription = "${bm.excerpt}, $a11yStatus"
                    } else if (oversized) {
                        row.contentDescription = "${bm.excerpt}, $a11yStatus"
                    } else {
                        row.contentDescription = null
                    }
                }
                TAB_PAGES -> {
                    row.tag = "toc_page_row"
                    val entry = filteredPageList[position]
                    val (dupOrd, dupTotal) = EpubNavigationHelper.duplicatePositionOf(pageList, entry)
                    val indicator = EpubNavigationHelper.PageIndicator.Printed(
                        label = entry.label,
                        entry = entry,
                        duplicateOrdinal = dupOrd,
                        duplicateTotal = dupTotal,
                    )
                    val validTarget = EpubNavigationHelper.isValidNavigationTarget(entry.spineIndex, chapterCount)
                    val isLinear = spineItems.getOrNull(entry.spineIndex)?.linear ?: true
                    left.text = indicator.formatDisplay(en)
                    left.setTextColor(if (validTarget) p.primaryText else p.mutedText)
                    left.setTypeface(null, if (validTarget && entry.spineIndex == currentChapter) Typeface.BOLD else Typeface.NORMAL)
                    right.text = when {
                        !validTarget -> tr("Недоступно", "Unavailable")
                        !isLinear -> tr("Нелінійний · Розд. ${entry.spineIndex + 1}", "Non-linear · Ch. ${entry.spineIndex + 1}")
                        else -> tr("Розд. ${entry.spineIndex + 1}", "Ch. ${entry.spineIndex + 1}")
                    }
                    right.setTextColor(if (validTarget) p.secondaryText else p.mutedText)
                    val a11yPage = indicator.formatAccessibilityDescription(en)
                    val a11yTarget = when {
                        !validTarget -> tr("недоступно", "unavailable")
                        !isLinear -> tr("нелінійний, розділ ${entry.spineIndex + 1}", "non-linear, chapter ${entry.spineIndex + 1}")
                        else -> tr("розділ ${entry.spineIndex + 1}", "chapter ${entry.spineIndex + 1}")
                    }
                    row.contentDescription = "$a11yPage, $a11yTarget"
                }
                TAB_LANDMARKS -> {
                    row.tag = "toc_landmark_row"
                    val entry = landmarks[position]
                    val validTarget = EpubNavigationHelper.isValidNavigationTarget(entry.spineIndex, chapterCount)
                    val roleLabel = EpubNavigationHelper.landmarkRoleLabel(entry.type, en)
                    left.text = entry.title
                    left.setTextColor(if (validTarget) p.primaryText else p.mutedText)
                    left.setTypeface(null, if (validTarget && entry.spineIndex == currentChapter) Typeface.BOLD else Typeface.NORMAL)
                    right.text = when {
                        !validTarget -> tr("Недоступно", "Unavailable")
                        roleLabel != null -> "$roleLabel · ${tr("Розд. ${entry.spineIndex + 1}", "Ch. ${entry.spineIndex + 1}")}"
                        else -> tr("Розд. ${entry.spineIndex + 1}", "Ch. ${entry.spineIndex + 1}")
                    }
                    right.setTextColor(if (validTarget) p.secondaryText else p.mutedText)
                    row.contentDescription = if (validTarget) {
                        val roleBit = roleLabel?.let { ", $it" }.orEmpty()
                        "${entry.title}$roleBit, ${tr("розділ ${entry.spineIndex + 1}", "chapter ${entry.spineIndex + 1}")}"
                    } else {
                        "${entry.title}, ${tr("недоступно", "unavailable")}"
                    }
                }
            }
            return row
        }
    }

    init {
        root = FrameLayout(activity).apply {
            visibility = View.GONE
            isClickable = true
        }
        sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, d(8), 0, d(8))
        }

        // Top bar: Back | Search EditText | Clear | Jump to current
        backBtn = UiTheme.iconView(activity, R.drawable.ic_chevron_left, padDp = 10) { hide() }.apply {
            tag = "toc_back_btn"
            contentDescription = tr("Закрити зміст", "Close contents")
        }
        searchInput = EditText(activity).apply {
            tag = "toc_search_input"
            background = null
            hint = tr("Пошук розділу…", "Search chapters…")
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(d(6), d(8), d(6), d(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!isVisible()) return
                    if (activeTab == TAB_CONTENTS) {
                        clearSearchBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                        invalidateSearch()
                        listView.isEnabled = false
                        searchHandler.postDelayed(runSearch, 160L)
                    } else if (activeTab == TAB_PAGES) {
                        clearSearchBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                        reloadPrintPages(s?.toString().orEmpty())
                    }
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnEditorActionListener { _, actionId, event ->
                val isGo = actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (isGo && activeTab == TAB_PAGES) {
                    val query = text?.toString().orEmpty()
                    val exact = EpubNavigationHelper.findPrintedPages(pageList, query)
                    if (exact.size == 1) {
                        hide()
                        onSelectPrintPage?.invoke(exact[0])
                        return@setOnEditorActionListener true
                    }
                    reloadPrintPages(query)
                    hideKeyboard()
                    return@setOnEditorActionListener true
                }
                false
            }
        }
        clearSearchBtn = UiTheme.iconView(activity, R.drawable.ic_close, padDp = 11) {
            searchInput.text.clear()
        }.apply {
            tag = "toc_clear_search_btn"
            contentDescription = tr("Очистити пошук", "Clear search")
            visibility = View.GONE
        }
        jumpCurBtn = UiTheme.iconView(activity, R.drawable.ic_target, padDp = 10) {
            if (activeTab != TAB_CONTENTS || searchInput.text.isNotEmpty()) {
                searchInput.text.clear()
                switchTab(TAB_CONTENTS)
            } else {
                scrollToCurrent()
            }
            hideKeyboard()
        }.apply {
            tag = "toc_jump_current_btn"
            contentDescription = tr("До поточного розділу", "Jump to current chapter")
        }
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(6), 0, d(6), 0)
            addView(backBtn, LinearLayout.LayoutParams(d(48), d(48)))
            addView(searchInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(clearSearchBtn, LinearLayout.LayoutParams(d(48), d(48)))
            addView(jumpCurBtn, LinearLayout.LayoutParams(d(48), d(48)))
        }

        // Book header: cover + title + author
        coverImg = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x22888888)
            UiTheme.clipRounded(this, d(6).toFloat())
        }
        titleTv = TextView(activity).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        authorTv = TextView(activity).apply {
            textSize = 13f
            maxLines = 1
        }
        val bookHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(8), d(16), d(10))
            addView(coverImg, LinearLayout.LayoutParams(d(46), d(64)))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(d(12), 0, 0, 0)
                addView(titleTv)
                addView(authorTv)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        sectionBannerTv = TextView(activity).apply {
            tag = "toc_section_banner"
            textSize = 12f
            setPadding(d(16), d(6), d(16), d(6))
            isAccessibilityHeading = true
            visibility = View.GONE
        }

        listView = ListView(activity).apply {
            tag = "toc_list_view"
            adapter = this@TocSheetController.adapter
            dividerHeight = 1
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            setOnItemClickListener { _, _, position, _ ->
                when (activeTab) {
                    TAB_CONTENTS -> {
                        val item = tocRows.getOrNull(position) ?: return@setOnItemClickListener
                        when (item) {
                            is RowItem.StartOfMainContent -> {
                                hide()
                                onJumpStartOfMainContent?.invoke()
                            }
                            is RowItem.CurrentMarker -> hide()
                            is RowItem.Chapter -> {
                                hide()
                                onSelectChapter(item.entry)
                            }
                        }
                    }
                    TAB_BOOKMARKS -> {
                        val bm = bookmarks.getOrNull(position) ?: return@setOnItemClickListener
                        hide()
                        onSelectBookmark(bm)
                    }
                    TAB_PAGES -> {
                        val entry = filteredPageList.getOrNull(position) ?: return@setOnItemClickListener
                        hide()
                        onSelectPrintPage?.invoke(entry)
                    }
                    TAB_LANDMARKS -> {
                        val lm = landmarks.getOrNull(position) ?: return@setOnItemClickListener
                        hide()
                        onSelectLandmark?.invoke(lm)
                    }
                }
            }
        }

        fun makeTabButton(label: String, tabTag: String, a11yDesc: String? = null, onClick: () -> Unit): TextView =
            TextView(activity).apply {
                tag = tabTag
                text = label
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                isSingleLine = true
                minHeight = d(48)
                setPadding(d(14), d(10), d(14), d(10))
                if (a11yDesc != null) contentDescription = a11yDesc
                setOnClickListener { onClick() }
            }

        tocTabBtn = makeTabButton(tr("Зміст", "Contents"), "toc_tab_contents") { switchTab(TAB_CONTENTS) }
        bmTabBtn = makeTabButton(tr("Закладки", "Bookmarks"), "toc_tab_bookmarks") { switchTab(TAB_BOOKMARKS) }
        pagesTabBtn = makeTabButton(
            tr("Стор.", "Pages"),
            "toc_tab_pages",
            tr("Друковані сторінки", "Print pages"),
        ) { switchTab(TAB_PAGES) }.apply { visibility = View.GONE }
        landmarksTabBtn = makeTabButton(
            tr("Орієнтири", "Landmarks"),
            "toc_tab_landmarks",
            tr("Орієнтири видання", "Publisher landmarks"),
        ) { switchTab(TAB_LANDMARKS) }.apply { visibility = View.GONE }
        bookSearchBtn = makeTabButton(tr("У тексті", "Search"), "toc_tab_search") {
            hide()
            onOpenBookSearch?.invoke()
        }.apply {
            visibility = if (onOpenBookSearch != null) View.VISIBLE else View.GONE
        }
        notesTabBtn = if (onOpenAnnotations != null) {
            makeTabButton(tr("Нотатки", "Notes"), "toc_tab_notes") {
                hide()
                onOpenAnnotations.invoke()
            }
        } else null
        vocabTabBtn = if (onOpenVocabulary != null) {
            makeTabButton(tr("Словник", "Vocabulary"), "toc_tab_vocabulary") {
                hide()
                onOpenVocabulary.invoke()
            }
        } else null
        glossaryTabBtn = if (onOpenGlossary != null) {
            makeTabButton(tr("Глосарій", "Glossary"), "toc_tab_glossary") {
                hide()
                onOpenGlossary.invoke()
            }
        } else null

        val tabsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(10), d(6), d(10), d(6))
            addView(tocTabBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f))
            addView(bmTabBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            addView(pagesTabBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            addView(landmarksTabBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            addView(bookSearchBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            notesTabBtn?.let {
                addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            }
            vocabTabBtn?.let {
                addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            }
            glossaryTabBtn?.let {
                addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
            }
        }
        val tabsScroller = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(tabsRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        sheet.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.addView(bookHeader, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.addView(sectionBannerTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        emptyState = TextView(activity).apply {
            tag = "toc_empty_state"
            gravity = Gravity.CENTER
            setPadding(d(20), d(16), d(20), d(16))
            visibility = View.GONE
        }
        val listArea = FrameLayout(activity).apply {
            addView(listView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(emptyState, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        sheet.addView(listArea, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        sheet.addView(tabsScroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun isVisible(): Boolean = root.visibility == View.VISIBLE

    fun updatePublicationNavigation(
        pageList: List<PrintPageEntry>,
        landmarks: List<LandmarkEntry>,
        spine: List<SpineItem> = emptyList(),
    ) {
        this.pageList = pageList
        this.landmarks = landmarks
        if (spine.isNotEmpty()) this.spineItems = spine
        updateOptionalTabVisibility()
        if (activeTab == TAB_PAGES && !hasPagesTab()) {
            activeTab = TAB_CONTENTS
        } else if (activeTab == TAB_LANDMARKS && !hasLandmarksTab()) {
            activeTab = TAB_CONTENTS
        }
        if (isVisible()) {
            when (activeTab) {
                TAB_CONTENTS -> reloadCurrentFilter()
                TAB_PAGES -> reloadPrintPages(searchInput.text?.toString().orEmpty())
                TAB_LANDMARKS -> reloadLandmarks()
                else -> adapter.notifyDataSetChanged()
            }
            styleTabs(UiTheme.readerPalette(prefs))
        }
    }

    private fun hasPagesTab(): Boolean = pageList.isNotEmpty() && onSelectPrintPage != null
    private fun hasLandmarksTab(): Boolean = landmarks.isNotEmpty() && onSelectLandmark != null

    private fun updateOptionalTabVisibility() {
        pagesTabBtn.visibility = if (hasPagesTab()) View.VISIBLE else View.GONE
        landmarksTabBtn.visibility = if (hasLandmarksTab()) View.VISIBLE else View.GONE
    }

    fun show(bookRecord: BookRecord, coverBmp: Bitmap?, activeChapterIndex: Int, initialTab: Int = TAB_CONTENTS) {
        book = bookRecord
        currentChapter = activeChapterIndex
        titleTv.text = bookRecord.title
        authorTv.text = "${bookRecord.author}  ·  ${bookRecord.chapterCount} ${tr("розд.", "ch.")}"
        coverImg.setImageBitmap(coverBmp)
        searchInput.setText("")
        updateOptionalTabVisibility()
        applyPalette()
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            root.accessibilityPaneTitle = tr("Зміст і навігація", "Contents and navigation")
        }
        root.visibility = View.VISIBLE
        val safeTab = when (initialTab) {
            TAB_PAGES -> if (hasPagesTab()) TAB_PAGES else TAB_CONTENTS
            TAB_LANDMARKS -> if (hasLandmarksTab()) TAB_LANDMARKS else TAB_CONTENTS
            TAB_BOOKMARKS -> TAB_BOOKMARKS
            else -> TAB_CONTENTS
        }
        switchTab(safeTab)
    }

    fun hide() {
        val wasVisible = root.visibility == View.VISIBLE
        invalidateSearch()
        hideKeyboard()
        root.visibility = View.GONE
        if (wasVisible) onDismiss?.invoke()
    }

    fun destroy() {
        invalidateSearch()
        searchWorker.shutdownNow()
    }

    private fun hideKeyboard() {
        val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }

    private fun invalidateSearch() {
        ++searchGeneration
        searchHandler.removeCallbacks(runSearch)
        searchTask?.cancel(false)
    }

    private fun reloadCurrentFilter() = reloadToc(searchInput.text.toString())

    fun applyPalette() {
        val p = UiTheme.readerPalette(prefs)
        root.setBackgroundColor(p.sheetBg)
        sheet.setBackgroundColor(p.sheetBg)
        backBtn.setColorFilter(p.primaryText)
        jumpCurBtn.setColorFilter(p.primaryText)
        clearSearchBtn.setColorFilter(p.primaryText)
        sectionBannerTv.setTextColor(p.secondaryText)
        sectionBannerTv.setBackgroundColor(p.cardBg)
        emptyState.setTextColor(p.secondaryText)
        searchInput.setTextColor(p.primaryText)
        searchInput.setHintTextColor(p.mutedText)
        titleTv.setTextColor(p.primaryText)
        authorTv.setTextColor(p.secondaryText)
        listView.divider = ColorDrawable(p.divider)
        listView.dividerHeight = 1
        styleTabs(p)
        adapter.notifyDataSetChanged()
    }

    fun switchTab(tab: Int) {
        invalidateSearch()
        val resolvedTab = when (tab) {
            TAB_PAGES -> if (hasPagesTab()) TAB_PAGES else TAB_CONTENTS
            TAB_LANDMARKS -> if (hasLandmarksTab()) TAB_LANDMARKS else TAB_CONTENTS
            TAB_BOOKMARKS -> TAB_BOOKMARKS
            else -> TAB_CONTENTS
        }
        activeTab = resolvedTab
        val b = book ?: return
        val showSearch = resolvedTab == TAB_CONTENTS || resolvedTab == TAB_PAGES
        searchInput.visibility = if (showSearch) View.VISIBLE else View.INVISIBLE
        if (resolvedTab == TAB_PAGES) {
            searchInput.hint = tr("Друкована сторінка (iv, 12)…", "Go to printed page (iv, 12)…")
            searchInput.imeOptions = EditorInfo.IME_ACTION_GO
        } else {
            searchInput.hint = tr("Пошук розділу…", "Search chapters…")
            searchInput.imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        if (searchInput.text.isNotEmpty()) {
            searchInput.setText("")
        }
        clearSearchBtn.visibility = View.GONE

        when (resolvedTab) {
            TAB_CONTENTS -> {
                sectionBannerTv.visibility = View.GONE
                tocRows = emptyList()
                adapter.notifyDataSetChanged()
                reloadCurrentFilter()
            }
            TAB_BOOKMARKS -> {
                sectionBannerTv.visibility = View.GONE
                hideKeyboard()
                refreshBookmarks()
            }
            TAB_PAGES -> {
                sectionBannerTv.text = tr(
                    "Друковані сторінки видання (окремо від приблизних)",
                    "Publisher print pages (distinct from reflow estimates)",
                )
                sectionBannerTv.visibility = View.VISIBLE
                reloadPrintPages("")
            }
            TAB_LANDMARKS -> {
                sectionBannerTv.text = tr("Орієнтири видання", "Publisher landmarks")
                sectionBannerTv.visibility = View.VISIBLE
                hideKeyboard()
                reloadLandmarks()
            }
        }
        styleTabs(UiTheme.readerPalette(prefs))
    }

    private fun reloadPrintPages(query: String) {
        filteredPageList = EpubNavigationHelper.filterPrintedPages(pageList, query)
        listView.isEnabled = true
        adapter.notifyDataSetChanged()
        showListMessage(
            when {
                pageList.isEmpty() -> tr("У книзі немає друкованої нумерації", "No printed page list in this book")
                filteredPageList.isEmpty() -> tr("Друковану сторінку не знайдено", "No matching printed page")
                else -> null
            },
        )
        if (query.isBlank()) {
            val idx = filteredPageList.indexOfFirst { it.spineIndex == currentChapter }
            if (idx >= 0) listView.setSelection((idx - 2).coerceAtLeast(0))
        } else {
            listView.setSelection(0)
        }
    }

    fun refreshBookmarks() {
        val b = book ?: return
        bookmarks = db.listBookmarks(b.id)
        oversizedBookmarkIds = runCatching {
            val activeScope = ReaderSyncCoordinator.verifiedDestination(activity)?.scope
            com.holos.reader.epub.SyncLocalStore.getOversizedBookmarkIdsForBook(
                db.readableDatabase, b.id, activeScope,
            )
        }.getOrDefault(emptySet())
        if (activeTab == TAB_BOOKMARKS) {
            listView.isEnabled = true
            adapter.notifyDataSetChanged()
            showListMessage(tr("Закладок ще немає", "No bookmarks yet").takeIf { bookmarks.isEmpty() })
        }
    }

    private fun confirmDeleteUnplacedBookmark(bookmark: BookmarkRecord) {
        val syncEnabled = ReaderSyncCoordinator.verifiedDestination(activity) != null
        val dialog = AlertDialog.Builder(activity)
            .setTitle(tr("Видалити закладку?", "Remove bookmark?"))
            .setMessage(bookmarkDeleteConfirmationMessage(isEn(), syncEnabled, bookmark.excerpt))
            .setPositiveButton(tr("Видалити", "Remove")) { _, _ ->
                onDeleteBookmark?.invoke(bookmark)
                refreshBookmarks()
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .create()
        UiTheme.showThemedDialog(dialog, UiTheme.readerPalette(prefs))
    }

    private fun reloadLandmarks() {
        listView.isEnabled = true
        adapter.notifyDataSetChanged()
        showListMessage(tr("У книзі немає орієнтирів", "No landmarks in this book").takeIf { landmarks.isEmpty() })
    }

    private fun showListMessage(message: String?) {
        emptyState.text = message
        emptyState.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun styleTabs(p: UiPalette) {
        fun styleOne(btn: TextView, selected: Boolean) {
            btn.background = if (selected) UiTheme.rounded(p.cardBg, d(12).toFloat()) else null
            btn.setTextColor(if (selected) p.primaryText else p.secondaryText)
            btn.isSelected = selected
        }
        styleOne(tocTabBtn, activeTab == TAB_CONTENTS)
        styleOne(bmTabBtn, activeTab == TAB_BOOKMARKS)
        styleOne(pagesTabBtn, activeTab == TAB_PAGES)
        styleOne(landmarksTabBtn, activeTab == TAB_LANDMARKS)
        bookSearchBtn.background = null
        bookSearchBtn.setTextColor(p.secondaryText)
        notesTabBtn?.let {
            it.background = null
            it.setTextColor(p.secondaryText)
        }
        vocabTabBtn?.let {
            it.background = null
            it.setTextColor(p.secondaryText)
        }
        glossaryTabBtn?.let {
            it.background = null
            it.setTextColor(p.secondaryText)
        }
    }

    private fun reloadToc(filter: String) {
        val b = book ?: return
        invalidateSearch()
        val generation = searchGeneration
        val chapter = currentChapter
        val generatedPrefix = tr("Розділ ", "Chapter ")
        val bodymatter = if (filter.isBlank() && onJumpStartOfMainContent != null) {
            EpubNavigationHelper.findLandmarkByType(landmarks, "bodymatter")
                ?.takeIf { EpubNavigationHelper.isValidNavigationTarget(it.spineIndex, b.chapterCount) }
        } else null
        listView.isEnabled = false
        showListMessage(tr("Пошук розділів…", "Finding chapters…").takeIf { tocRows.isEmpty() })
        searchTask = searchWorker.submit {
            val result = try {
                runCatching { db.reconcileTocTitles(b) }
                val entries = db.queryToc(b.id, filter, generatedPrefix)
                buildList<RowItem> {
                    if (bodymatter != null) {
                        add(RowItem.StartOfMainContent(bodymatter))
                    }
                    var markerInserted = false
                    for (entry in entries) {
                        add(RowItem.Chapter(entry))
                        if (!markerInserted && filter.isBlank() && entry.spineIndex == chapter) {
                            add(RowItem.CurrentMarker(chapter))
                            markerInserted = true
                        }
                    }
                }
            } catch (error: Exception) {
                android.util.Log.w("TocSheetController", "Could not load chapters", error)
                null
            }
            searchHandler.post {
                if (generation != searchGeneration || !isVisible() || activeTab != TAB_CONTENTS) return@post
                tocRows = result.orEmpty()
                listView.isEnabled = true
                adapter.notifyDataSetChanged()
                showListMessage(
                    when {
                        result == null -> tr("Не вдалося завантажити зміст", "Could not load chapters")
                        result.isEmpty() -> tr("Розділів не знайдено", "No chapters found")
                        else -> null
                    },
                )
                if (filter.isBlank()) scrollToCurrent() else listView.setSelection(0)
            }
        }
    }

    private fun scrollToCurrent() {
        val idx = tocRows.indexOfFirst { it is RowItem.CurrentMarker }
            .takeIf { it >= 0 }
            ?: tocRows.indexOfFirst { it is RowItem.Chapter && it.entry.spineIndex == currentChapter }
        if (idx >= 0) {
            listView.setSelection((idx - 3).coerceAtLeast(0))
        }
    }
}
