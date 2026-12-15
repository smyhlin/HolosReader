package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import com.holos.reader.R
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ScrollView
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import java.util.concurrent.atomic.AtomicLong
import android.widget.TextView
import android.widget.Toast
import android.widget.CheckBox
import com.holos.reader.epub.BackupCancelledException
import com.holos.reader.epub.BackupPreview
import com.holos.reader.epub.PendingBackupExportState
import android.widget.HorizontalScrollView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.LibrarySortAndFilter
import com.holos.reader.epub.LibrarySortMode
import com.holos.reader.epub.LibraryQuerySpec
import com.holos.reader.epub.SavedLibraryView
import com.holos.reader.epub.SeriesIndexFormatter
import com.holos.reader.epub.PortableLibraryBackup
import com.holos.reader.epub.ReadingStatus
import com.holos.reader.epub.RestoreMode
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.HolosModelManager
import com.holos.reader.tts.LiteRtBundle
import com.holos.reader.tts.LiteRtRuntime
import com.holos.reader.tts.ModelDownloadService
import com.holos.reader.tts.DownloadRequestResult
import com.holos.reader.tts.TtsModelCatalog
import com.holos.reader.tts.TtsModelId
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.update.GitHubUpdater
import com.holos.reader.web.WebImportException
import com.holos.reader.web.WebProblem
import com.holos.reader.web.webImportUrl
import java.util.concurrent.Executors

/**
 * Local-first Readest-inspired Bookshelf (zero cloud/sync bloat):
 * - Top Search Pill (`Search in N books... | +`) + View Options (`⋯`) + App Menu (`☰`)
 * - `+` local import menu: Local File, Directory (batch import), Pasted Text
 * - Grid (2–4 columns + `+` tile) and List (cover, title, author, description, progress %) views
 * - Sort (Recent/Title/Author/Progress/Added) & Status filter (All/Reading/Unread/Finished)
 * - Long-press Multi-Select mode with bottom action panel (Open, Tag, Status, Details, Delete, Cancel)
 * - Local Reading Statistics, Open Last Book on Start, HolosTTS model banner, and persistent bottom mini-player
 */
class LibraryActivity : Activity() {

    private fun tr(uk: String, en: String): String = AppStrings.t(this, uk, en)

    private val worker = Executors.newFixedThreadPool(2)
    private val queryExecutor = Executors.newSingleThreadExecutor()
    private val queryGen = AtomicLong(0L)
    private val searchHandler = Handler(Looper.getMainLooper())
    private val debouncedSearchRunnable = Runnable { refreshBooks() }
    private lateinit var db: BookDatabase
    private lateinit var prefs: ReaderPreferences
    private lateinit var importSession: LibraryImportSession
    private data class RetainedLibraryState(
        val importSession: LibraryImportSession,
        var opdsSession: OpdsRetainedSession? = null,
    )
    private var opdsDialog: OpdsLibraryDialog? = null
    private var retainedOpdsSession: OpdsRetainedSession? = null
    private var importErrorDialog: AlertDialog? = null
    private var narrationChoiceDialog: AlertDialog? = null
    private var narrationSetupNeeded = false
    private var articleDialog: AlertDialog? = null
    private var rtfPreviewDialog: AlertDialog? = null
    internal var txtPreviewDialog: AlertDialog? = null
        private set
    private var feedDialog: FeedLibraryDialog? = null
    private var restoredSelection: Set<String>? = null
    private var restoredScroll: Parcelable? = null
    private var loadingBooks = true
    private var loadError = false
    private var miniPlayerDismissed = false
    private lateinit var clearSearch: ImageView
    private lateinit var collectionChip: TextView
    private lateinit var savedViewChip: TextView
    private lateinit var clearFiltersChip: TextView
    private lateinit var libraryStatus: TextView
    private lateinit var emptyState: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptyMessage: TextView
    private lateinit var emptyAction: Button
    private lateinit var importBar: LinearLayout
    private lateinit var importStatus: TextView
    private lateinit var cancelImport: Button

    private var searchQuery: String = ""
    private var displayedSearchQuery: String? = null
    private var selectionMode: Boolean = false
    private val selectedIds = LinkedHashSet<String>()
    private var currentBooks: List<BookRecord> = emptyList()
    private var autoOpenedOnce: Boolean = false
    private var externalOpenPending: Boolean = false
    private var pendingRelinkBookId: String? = null
    private val coverCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun loadCoverCached(path: String, maxW: Int = 480, maxH: Int = 720): Bitmap? {
        val key = "$path@${maxW}x$maxH"
        coverCache.get(key)?.let { return it }
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            val sample = com.holos.reader.epub.BoundedImageSizing.computeSampleSize(
                srcWidth = opts.outWidth,
                srcHeight = opts.outHeight,
                maxWidthPx = maxW,
                maxHeightPx = maxH,
                maxPixels = com.holos.reader.epub.BoundedImageSizing.DEFAULT_MAX_COVER_PIXELS,
            )
            val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }) ?: return null
            coverCache.put(key, bmp)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    private fun bindCoverAsync(target: ImageView, path: String?, maxW: Int, maxH: Int) {
        val key = if (path != null) "$path@${maxW}x$maxH" else null
        target.tag = key
        if (path == null || key == null) {
            target.setImageDrawable(null)
            return
        }
        coverCache.get(key)?.let {
            target.setImageBitmap(it)
            return
        }
        target.setImageDrawable(null)
        worker.execute {
            val bmp = loadCoverCached(path, maxW, maxH)
            if (bmp != null && target.tag == key && !isFinishing && !isDestroyed) {
                runOnUiThread {
                    if (target.tag == key && !isFinishing && !isDestroyed) {
                        target.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    // Views
    private lateinit var frameRoot: FrameLayout
    private lateinit var mainCol: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var topRightNormal: LinearLayout
    private lateinit var selectAllBtn: TextView
    private lateinit var modelBanner: LinearLayout
    private lateinit var modelStatusTv: TextView
    private lateinit var modelProgress: ProgressBar
    private lateinit var downloadModelBtn: TextView
    private lateinit var downloadQueue: DownloadQueueView
    private val queueObserver: (List<ModelDownloadService.QueuedDownload>) -> Unit = { downloadQueue.render(it) }
    private lateinit var booksHost: FrameLayout
    private lateinit var booksGridView: GridView
    private lateinit var booksListView: ListView
    private lateinit var gridAdapter: LibraryGridAdapter
    private lateinit var listAdapter: LibraryListAdapter
    private lateinit var miniPlayerPill: LinearLayout
    private lateinit var miniCover: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var multiSelectBar: LinearLayout

    private val dp get() = resources.displayMetrics.density
    private fun d(v: Int): Int = (v * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = BookDatabase(this)
        prefs = ReaderPreferences(this)
        val retained = lastNonConfigurationInstance
        importSession = when (retained) {
            is RetainedLibraryState -> retained.importSession
            is LibraryImportSession -> retained
            else -> LibraryImportSession(applicationContext)
        }
        retainedOpdsSession = (retained as? RetainedLibraryState)?.opdsSession?.takeIf { it.isRestorable() }
        searchQuery = savedInstanceState?.getString("library.search").orEmpty()
        autoOpenedOnce = (savedInstanceState?.getBoolean("library.autoOpened") ?: false) || importSession.state.running
        pendingRelinkBookId = savedInstanceState?.getString("library.relink")
        if (savedInstanceState?.getBoolean(PendingBackupExportState.STATE_PRESENT_KEY) == true) {
            pendingBackupExport.start(
                savedInstanceState.getBoolean(PendingBackupExportState.STATE_INCLUDE_PUBS_KEY),
            )
        }
        miniPlayerDismissed = savedInstanceState?.getBoolean("library.miniDismissed") ?: false
        restoredSelection = savedInstanceState?.getStringArrayList("library.selection")?.toSet()
        @Suppress("DEPRECATION")
        restoredScroll = savedInstanceState?.getParcelable("library.scroll")

        buildUi()
        applyTheme()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                if (!consumeLibraryBack()) finish()
            }
        }

        // Open EPUB directly if launched via "Open with" or "Share / Send a copy" (e.g. from Google Drive)
        handleIncomingIntent(intent)
        if (savedInstanceState?.getBoolean("library.importing") == true && !importSession.state.running && lastNonConfigurationInstance == null) {
            Toast.makeText(this, tr("Імпорт перервано. Уже додані книги збережено; оберіть файли знову, щоб продовжити.", "Import was interrupted. Added books are safe; select the files again to continue."), Toast.LENGTH_LONG).show()
        }
        retainedOpdsSession?.takeIf { it.isRestorable() }?.let { session ->
            frameRoot.post {
                if (!isFinishing && !isDestroyed && session.isRestorable()) {
                    opdsDialog = createOpdsDialog(session).also { it.restoreFromRetained() }
                }
            }
        }
    }

    private fun createOpdsDialog(session: OpdsRetainedSession = OpdsRetainedSession()): OpdsLibraryDialog {
        retainedOpdsSession = session
        return OpdsLibraryDialog(
            activity = this,
            theme = prefs.theme,
            worker = worker,
            importEpub = db::importAcquiredEpubWithStatus,
            refreshLibrary = ::refreshBooks,
            listLibraryBooks = { db.listBooks() },
            isBookAvailable = { !db.isDetached(it) },
            openLibraryBook = { book ->
                opdsDialog?.close()
                retainedOpdsSession = null
                openBook(book)
            },
            retainedSession = session,
        )
    }

    override fun onRetainNonConfigurationInstance(): Any =
        RetainedLibraryState(importSession, opdsDialog?.detachForConfigChange() ?: retainedOpdsSession)

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("library.search", searchQuery)
        outState.putBoolean("library.autoOpened", autoOpenedOnce)
        outState.putString("library.relink", pendingRelinkBookId)
        pendingBackupExport.includePublications?.let { includePubs ->
            outState.putBoolean(PendingBackupExportState.STATE_PRESENT_KEY, true)
            outState.putBoolean(PendingBackupExportState.STATE_INCLUDE_PUBS_KEY, includePubs)
        }
        outState.putBoolean("library.miniDismissed", miniPlayerDismissed)
        outState.putStringArrayList("library.selection", ArrayList(selectedIds))
        outState.putParcelable("library.scroll", if (prefs.isGridView) booksGridView.onSaveInstanceState() else booksListView.onSaveInstanceState())
        outState.putBoolean("library.importing", importSession.state.running)
        super.onSaveInstanceState(outState)
    }

    private fun consumeLibraryBack(): Boolean = when {
        selectionMode -> { exitSelectionMode(); true }
        searchQuery.isNotEmpty() -> { searchInput.setText(""); true }
        else -> false
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (!consumeLibraryBack()) super.onBackPressed()
    }

    override fun onNewIntent(newIntent: Intent?) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        handleIncomingIntent(newIntent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val uri: Uri? = when (incoming.action) {
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: incoming.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
            else -> incoming.data ?: incoming.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        }
        if (uri != null) {
            externalOpenPending = true
            autoOpenedOnce = true
            incoming.data = null
            incoming.removeExtra(Intent.EXTRA_STREAM)
            incoming.clipData = null
            importSingleUri(uri)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::prefs.isInitialized) checkNarrationStartup()
    }

    override fun onResume() {
        super.onResume()
        canShowDownloadSuccess = true
        applyTheme()
        refreshBooks()
        com.holos.reader.remote.ReaderSyncController.retryPendingIfOnline(this)
        importSession.attach(::renderImportState)
        if (!autoOpenedOnce && !externalOpenPending && prefs.openLastBookOnStart && intent?.data == null && intent?.action != Intent.ACTION_SEND) {
            autoOpenedOnce = true
            prefs.lastBookId?.let { id ->
                db.getBook(id)?.let { openBook(it) }
            }
        }
    }

    private var canShowDownloadSuccess = false
    private var syncNetworkCallback: Any? = null

    override fun onPause() {
        importSession.detach()
        canShowDownloadSuccess = false
        super.onPause()
    }

    private val modelDownloadObserver: (ModelDownloadService.Status?) -> Unit = { status ->
        downloadQueue.render(ModelDownloadService.queuedDownloads)
        if (status == null) {
            modelProgress.visibility = View.GONE
            downloadModelBtn.isEnabled = true
            downloadModelBtn.alpha = 1f
        } else if (status.isModel) {
            modelProgress.visibility = if (status.running) View.VISIBLE else View.GONE
            modelProgress.isIndeterminate = status.running && status.percent == null
            modelProgress.progress = status.percent ?: 0
            downloadModelBtn.isEnabled = true
            downloadModelBtn.alpha = 1f
            downloadModelBtn.text = tr("Обрати голос", "Choose a voice")
            modelStatusTv.text = if (status.running) "${status.title} · ${status.message}" else status.message
            modelBanner.visibility = if (status.running || status.failed) View.VISIBLE else View.GONE
        }
    }

    override fun onStart() {
        super.onStart()
        syncNetworkCallback = com.holos.reader.remote.ReaderSyncController.registerNetworkRetryCallback(this)
        ModelDownloadService.observe(
            modelDownloadObserver,
            refreshInstalled = { if (it.isModel) checkModelStatus() },
            showSuccess = { result ->
                if (canShowDownloadSuccess && !isFinishing) {
                    Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                    true
                } else false
            },
        )
        ModelDownloadService.observeQueue(queueObserver)
        if (ModelDownloadService.status?.isModel != true) checkModelStatus()
    }

    override fun onStop() {
        com.holos.reader.remote.ReaderSyncController.unregisterNetworkRetryCallback(syncNetworkCallback)
        syncNetworkCallback = null
        ModelDownloadService.removeObserver(modelDownloadObserver)
        ModelDownloadService.removeQueueObserver(queueObserver)
        super.onStop()
    }

    override fun onDestroy() {
        feedDialog?.close()
        if (isChangingConfigurations) {
            retainedOpdsSession = opdsDialog?.detachForConfigChange() ?: retainedOpdsSession
        } else {
            opdsDialog?.close()
            retainedOpdsSession?.cancelAndClear()
            retainedOpdsSession = null
        }
        importErrorDialog?.dismiss()
        narrationChoiceDialog?.setOnDismissListener(null)
        narrationChoiceDialog?.dismiss()
        articleDialog?.dismiss()
        rtfPreviewDialog?.dismiss()
        txtPreviewDialog?.dismiss()
        importSession.detach()
        if (!isChangingConfigurations) importSession.close()
        queryGen.incrementAndGet()
        coverCache.evictAll()
        searchHandler.removeCallbacks(debouncedSearchRunnable)
        queryExecutor.shutdown()
        worker.shutdown()
        Thread({
            queryExecutor.awaitTermination(Long.MAX_VALUE, java.util.concurrent.TimeUnit.NANOSECONDS)
            worker.awaitTermination(Long.MAX_VALUE, java.util.concurrent.TimeUnit.NANOSECONDS)
            db.close()
        }, "HolosLibraryCleanup").apply { isDaemon = true }.start()
        super.onDestroy()
    }

    private fun buildUi() {
        frameRoot = FrameLayout(this).apply { fitsSystemWindows = true }
        mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(12), d(14), 0)
        }

        // Top Bar: [ 🔍 Search in N books... | + ]  (⋯)  (☰)
        searchInput = EditText(this).apply {
            background = null
            textSize = 14f
            isSingleLine = true
            contentDescription = tr("Пошук книг за назвою, автором або тегом", "Search books by title, author, or tag")
            setText(searchQuery)
            setPadding(d(6), d(8), d(6), d(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val nextQuery = s?.toString().orEmpty()
                    if (nextQuery == searchQuery) return
                    searchQuery = nextQuery
                    clearSearch.visibility = if (nextQuery.isEmpty()) View.GONE else View.VISIBLE
                    queryGen.incrementAndGet()
                    if (selectionMode) exitSelectionMode()
                    searchHandler.removeCallbacks(debouncedSearchRunnable)
                    searchHandler.postDelayed(debouncedSearchRunnable, 200L)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        val searchIcon = UiTheme.iconView(this, R.drawable.ic_search, padDp = 6, tagName = "secondary_icon").apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        clearSearch = UiTheme.iconView(this, R.drawable.ic_close, padDp = 12, tagName = "secondary_icon") {
            searchInput.setText("")
        }.apply {
            contentDescription = tr("Очистити пошук", "Clear search")
            visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
        }
        val plusInPill = UiTheme.iconView(this, R.drawable.ic_add, padDp = 12, tagName = "secondary_icon") { showImportMenu() }.apply { contentDescription = tr("Додати книгу", "Add book") }
        val searchPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "pill_bg"
            setPadding(d(8), d(2), d(4), d(2))
            addView(searchIcon, LinearLayout.LayoutParams(d(32), d(32)))
            addView(searchInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(clearSearch, LinearLayout.LayoutParams(d(48), d(48)))
            addView(View(context).apply { tag = "divider_line" }, LinearLayout.LayoutParams(1, d(18)))
            addView(plusInPill, LinearLayout.LayoutParams(d(48), d(48)))
        }

        val viewMenuBtn = UiTheme.iconView(this, R.drawable.ic_more_horiz, padDp = 12, tagName = "primary_icon") { showViewOptionsMenu() }.apply { contentDescription = tr("Вигляд, сортування та фільтр", "View, sort, and filter") }
        val appMenuBtn = UiTheme.iconView(this, R.drawable.ic_menu, padDp = 12, tagName = "primary_icon") { showAppMenu() }.apply { contentDescription = tr("Меню застосунку", "App menu") }
        topRightNormal = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(viewMenuBtn, LinearLayout.LayoutParams(d(48), d(48)).apply { leftMargin = d(4) })
            addView(appMenuBtn, LinearLayout.LayoutParams(d(48), d(48)))
        }
        selectAllBtn = TextView(this).apply {
            text = tr("Усі", "All")
            minHeight = d(48)
            gravity = Gravity.CENTER
            contentDescription = tr("Вибрати всі видимі книги", "Select all visible books")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            tag = "primary_icon"
            visibility = View.GONE
            setPadding(d(10), d(6), d(6), d(6))
            setOnClickListener {
                if (currentBooks.all { it.id in selectedIds }) {
                    exitSelectionMode()
                } else {
                    selectedIds.addAll(currentBooks.map { it.id })
                    renderBooks()
                }
            }
        }

        val stackToolbar = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 360
        val topRow = LinearLayout(this).apply {
            orientation = if (stackToolbar) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(searchPill, if (stackToolbar) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(topRightNormal, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (stackToolbar) gravity = Gravity.END
            })
            addView(selectAllBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (stackToolbar) gravity = Gravity.END
            })
        }

        // Compact HolosTTS model status banner (auto-hides once model is downloaded)
        modelStatusTv = TextView(this).apply { textSize = 12f; tag = "primary_text" }
        modelProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        downloadModelBtn = TextView(this).apply {
            text = tr("Обрати голос", "Choose a voice")
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(d(12), d(9), d(12), d(9))
            minHeight = d(48)
            setOnClickListener {
                if (ModelDownloadService.status?.let { it.isModel && (it.running || it.failed) } == true) {
                    openModelSelector(isFirstLaunch = false)
                } else {
                    showNarrationChoice()
                }
            }
        }
        modelBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "pill_bg"
            visibility = View.GONE
            setPadding(d(12), d(10), d(12), d(10))
            addView(modelStatusTv)
            addView(modelProgress, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(6) })
            addView(downloadModelBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })
        }

        gridAdapter = LibraryGridAdapter()
        listAdapter = LibraryListAdapter()
        booksGridView = GridView(this).apply {
            numColumns = prefs.gridColumns
            horizontalSpacing = d(10)
            verticalSpacing = d(14)
            clipToPadding = false
            setPadding(0, d(10), 0, d(110))
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            adapter = gridAdapter
        }
        booksListView = ListView(this).apply {
            divider = null
            dividerHeight = 0
            clipToPadding = false
            setPadding(0, d(10), 0, d(110))
            adapter = listAdapter
        }
        emptyTitle = TextView(this).apply {
            textSize = 23f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD); tag = "primary_text"
        }
        emptyMessage = TextView(this).apply {
            textSize = 15f; gravity = Gravity.CENTER; tag = "secondary_icon"
            setPadding(0, d(12), 0, d(16))
        }
        emptyAction = Button(this).apply {
            minHeight = d(48)
            isAllCaps = false
            textSize = 15f
            setPadding(d(20), d(12), d(20), d(12))
            setOnClickListener {
                when {
                    loadError -> refreshBooks()
                    searchQuery.isNotBlank() || prefs.statusFilter != "ALL" || prefs.collectionFilter != null || prefs.seriesFilter != null -> {
                        prefs.statusFilter = "ALL"
                        prefs.collectionFilter = null
                        prefs.seriesFilter = null
                        prefs.activeSavedViewId = null
                        searchInput.setText("")
                        refreshBooks()
                    }
                    else -> showImportMenu()
                }
            }
        }
        emptyState = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(d(24), d(24), d(24), d(100))
            addView(emptyTitle); addView(emptyMessage)
            addView(emptyAction, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        booksHost = FrameLayout(this).apply {
            addView(booksGridView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(booksListView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(ScrollView(context).apply {
                isFillViewport = true
                addView(emptyState, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                tag = "empty_host"
            }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        mainCol.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        mainCol.addView(modelBanner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(10) })
        downloadQueue = DownloadQueueView(this) { prefs.theme }
        mainCol.addView(downloadQueue, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(10) })
        importStatus = TextView(this).apply {
            textSize = 13f; tag = "primary_text"
            maxLines = 3; ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        cancelImport = Button(this).apply {
            text = tr("Скасувати", "Cancel"); minHeight = d(48); isAllCaps = false
            setOnClickListener { importSession.cancel() }
        }
        importBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            tag = "pill_bg"; setPadding(d(12), d(4), d(4), d(4)); visibility = View.GONE
            addView(importStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(cancelImport, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        mainCol.addView(importBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })
        fun makeFilterChip(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            tag = "pill_bg_chip"
            minHeight = d(40)
            gravity = Gravity.CENTER
            contentDescription = desc
            setPadding(d(12), d(6), d(12), d(6))
            setOnClickListener { onClick() }
        }
        collectionChip = makeFilterChip(
            tr("Колекції", "Collections"),
            tr("Фільтр за колекцією або керування колекціями", "Filter by collection or manage collections"),
        ) { showCollectionsDialog() }
        savedViewChip = makeFilterChip(
            tr("Збережені види", "Saved Views"),
            tr("Застосувати або зберегти поточний вигляд бібліотеки", "Apply or save the current library view"),
        ) { showSavedViewsDialog() }
        clearFiltersChip = makeFilterChip(
            tr("Скинути фільтри", "Reset filters"),
            tr("Скинути активні фільтри колекції, серії та статусу", "Reset active collection, series, and status filters"),
        ) {
            prefs.statusFilter = "ALL"
            prefs.collectionFilter = null
            prefs.seriesFilter = null
            prefs.activeSavedViewId = null
            if (searchQuery.isNotEmpty()) searchInput.setText("") else refreshBooks()
        }.apply { visibility = View.GONE }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(collectionChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(8) })
            addView(savedViewChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(8) })
            addView(clearFiltersChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        mainCol.addView(chipScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })
        libraryStatus = TextView(this).apply {
            textSize = 12f; tag = "secondary_icon"; setPadding(d(4), d(8), d(4), d(2))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        mainCol.addView(libraryStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        mainCol.addView(booksHost, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Persistent Floating Mini-Player Pill (bottom)
        miniPlayerPill = buildMiniPlayerPill()

        // Multi-Select Bottom Action Panel (Screenshot 5 — local-only: Open, Tag, Status, Details, Delete, Cancel)
        multiSelectBar = buildMultiSelectPanel().apply { visibility = View.GONE }

        frameRoot.addView(mainCol, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frameRoot.addView(miniPlayerPill, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = d(14); rightMargin = d(14); bottomMargin = d(14)
        })
        frameRoot.addView(multiSelectBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = d(14); rightMargin = d(14); bottomMargin = d(14)
        })
        multiSelectBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBooksBottomPadding() }
        miniPlayerPill.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBooksBottomPadding() }
        setContentView(frameRoot)
        renderBooks()
    }

    private fun buildMiniPlayerPill(): LinearLayout {
        miniCover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x33888888)
            UiTheme.clipRounded(this, d(8).toFloat())
        }
        miniTitle = TextView(this).apply {
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            tag = "primary_text"
        }
        val playBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_play)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(d(10), d(10), d(10), d(10))
            tag = "play_circle"
        }
        val closeBtn = UiTheme.iconView(this, R.drawable.ic_close, padDp = 8, tagName = "secondary_icon") {
            miniPlayerDismissed = true
            miniPlayerPill.visibility = View.GONE
        }.apply { contentDescription = tr("Сховати продовження читання", "Dismiss continue reading") }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "pill_bg"
            elevation = d(6).toFloat()
            visibility = View.GONE
            setPadding(d(10), d(8), d(10), d(8))
            addView(miniCover, LinearLayout.LayoutParams(d(38), d(38)))
            addView(miniTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(12); rightMargin = d(8) })
            addView(playBtn, LinearLayout.LayoutParams(d(38), d(38)))
            addView(closeBtn, LinearLayout.LayoutParams(d(48), d(48)).apply { leftMargin = d(4) })
            setOnClickListener {
                prefs.lastBookId?.let { id -> db.getBook(id)?.let { openBook(it) } }
            }
        }
    }

    private fun buildMultiSelectPanel(): LinearLayout {
        fun actionTile(iconRes: Int, label: String, isDanger: Boolean = false, onClick: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(d(6), d(10), d(6), d(10))
                val iv = ImageView(context).apply {
                    setImageResource(iconRes)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (isDanger) setColorFilter(0xFFE53935.toInt()) else tag = "primary_icon"
                }
                addView(iv, LinearLayout.LayoutParams(d(22), d(22)).apply { bottomMargin = d(4) })
                addView(TextView(context).apply {
                    text = label
                    textSize = 11f
                    gravity = Gravity.CENTER
                    if (isDanger) setTextColor(0xFFE53935.toInt()) else tag = "secondary_icon"
                })
                setOnClickListener { onClick() }
            }
        }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(actionTile(R.drawable.ic_book, tr("Відкрити", "Open")) {
                effectiveSelectedIds().firstOrNull()?.let { id -> db.getBook(id)?.let { openBook(it) } }
                exitSelectionMode()
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(actionTile(R.drawable.ic_bookmark, tr("Колекції", "Collections")) { showAssignCollectionsDialog() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(actionTile(R.drawable.ic_label, tr("Тег", "Tag")) { showTagSelectedDialog() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(actionTile(R.drawable.ic_check, tr("Статус", "Status")) { showStatusSelectedDialog() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(actionTile(R.drawable.ic_info, tr("Метадані", "Metadata")) { showSelectedDetailsDialog() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(actionTile(R.drawable.ic_delete, tr("Видалити", "Delete"), isDanger = true) { deleteSelectedBooks() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(actionTile(R.drawable.ic_close, tr("Скасувати", "Cancel")) { exitSelectionMode() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "pill_bg"
            elevation = d(10).toFloat()
            setPadding(d(8), d(8), d(8), d(8))
            addView(row1)
            addView(row2)
        }
    }

    private fun applyTheme() {
        UiTheme.applySystemBars(this, prefs.theme)
        val p = UiTheme.palette(prefs.theme)
        frameRoot.setBackgroundColor(p.canvasBg)
        mainCol.setBackgroundColor(p.canvasBg)
        searchInput.setTextColor(p.primaryText)
        searchInput.setHintTextColor(p.secondaryText)
        downloadModelBtn.background = UiTheme.rounded(p.cardBg, d(12).toFloat(), p.accentBlue, d(1))
        downloadModelBtn.setTextColor(p.primaryText)
        emptyAction.backgroundTintList = null
        emptyAction.background = UiTheme.rounded(p.primaryText, d(14).toFloat())
        emptyAction.setTextColor(p.canvasBg)
        modelProgress.progressTintList = ColorStateList.valueOf(p.accentBlue)
        modelProgress.progressBackgroundTintList = ColorStateList.valueOf(p.divider)
        downloadQueue.render(ModelDownloadService.queuedDownloads)

        fun walk(v: View) {
            when (v.tag) {
                "pill_bg" -> v.background = UiTheme.rounded(p.cardBg, d(22).toFloat())
                "pill_bg_chip" -> {
                    v.background = UiTheme.rounded(p.cardBg, d(16).toFloat(), p.divider, d(1))
                    (v as? TextView)?.setTextColor(p.primaryText)
                }
                "divider_line" -> v.setBackgroundColor(p.divider)
                "primary_text", "primary_icon" -> {
                    (v as? TextView)?.setTextColor(p.primaryText)
                    (v as? ImageView)?.setColorFilter(p.primaryText)
                }
                "secondary_icon" -> {
                    (v as? TextView)?.setTextColor(p.secondaryText)
                    (v as? ImageView)?.setColorFilter(p.secondaryText)
                }
                "muted_icon" -> {
                    (v as? TextView)?.setTextColor(p.mutedText)
                    (v as? ImageView)?.setColorFilter(p.mutedText)
                }
                "play_circle" -> {
                    v.background = UiTheme.circle(p.playBtnBg)
                    (v as? TextView)?.setTextColor(p.playBtnFg)
                    (v as? ImageView)?.setColorFilter(p.playBtnFg)
                }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(frameRoot)
    }

    private fun refreshBooks() {
        val gen = queryGen.incrementAndGet()
        val q = searchQuery
        val sort = prefs.sortBy
        val filter = prefs.statusFilter
        val colFilter = prefs.collectionFilter
        val serFilter = prefs.seriesFilter
        queryExecutor.execute {
            val activeCol = colFilter?.let { db.getCollection(it) }
            val resolvedColId = activeCol?.id
            if (colFilter != null && resolvedColId == null) {
                prefs.collectionFilter = null
            }
            val persistedViewId = prefs.activeSavedViewId
            if (!persistedViewId.isNullOrBlank()) {
                val effectiveQuery = LibraryQuerySpec(
                    searchQuery = q,
                    sortBy = sort,
                    statusFilter = filter,
                    collectionId = resolvedColId,
                    seriesFilter = serFilter,
                )
                val validatedViewId = SavedLibraryView.resolveActiveId(
                    db.listSavedViews(),
                    persistedViewId,
                    effectiveQuery,
                )
                if (validatedViewId != persistedViewId) {
                    prefs.activeSavedViewId = validatedViewId
                }
            }
            val result = runCatching { db.listBooks(q, sort, filter, resolvedColId, serFilter) }
            val loaded = result.getOrNull()
            if (queryGen.get() != gen || isFinishing || isDestroyed) return@execute
            runOnUiThread {
                if (queryGen.get() != gen || isFinishing || isDestroyed) return@runOnUiThread
                loadingBooks = false
                loadError = loaded == null
                if (loaded == null) { renderBooks(); return@runOnUiThread }
                currentBooks = loaded
                displayedSearchQuery = q
                restoredSelection?.let { ids ->
                    selectedIds.addAll(loaded.map { it.id }.filter { it in ids })
                    selectionMode = selectedIds.isNotEmpty()
                    topRightNormal.visibility = if (selectionMode) View.GONE else View.VISIBLE
                    selectAllBtn.visibility = if (selectionMode) View.VISIBLE else View.GONE
                    multiSelectBar.visibility = if (selectionMode) View.VISIBLE else View.GONE
                    restoredSelection = null
                }
                if (selectionMode) {
                    selectedIds.retainAll(loaded.mapTo(HashSet()) { it.id })
                    if (selectedIds.isEmpty()) exitSelectionMode()
                }
                searchInput.hint = tr("Пошук книг…", "Search books…")
                renderBooks()
                restoredScroll?.let {
                    if (prefs.isGridView) booksGridView.onRestoreInstanceState(it) else booksListView.onRestoreInstanceState(it)
                    restoredScroll = null
                }
                updateMiniPlayer()
            }
        }
    }

    private fun updateMiniPlayer() {
        val last = prefs.lastBookId?.let { db.getBook(it) } ?: currentBooks.firstOrNull { it.lastReadAtMs > 0L }
        if (last != null && !selectionMode && !miniPlayerDismissed && currentBooks.isNotEmpty()) {
            miniTitle.text = last.title
            miniPlayerPill.contentDescription = tr("Продовжити читання: ${last.title}", "Continue reading: ${last.title}")
            bindCoverAsync(miniCover, db.getCoverFile(last)?.absolutePath, d(64), d(96))
            miniPlayerPill.visibility = View.VISIBLE
        } else {
            miniPlayerPill.visibility = View.GONE
        }
        updateBooksBottomPadding()
    }

    private fun updateBooksBottomPadding() {
        if (!::multiSelectBar.isInitialized) return
        val overlayHeight = when {
            selectionMode -> multiSelectBar.height
            ::miniPlayerPill.isInitialized && miniPlayerPill.visibility == View.VISIBLE -> miniPlayerPill.height
            else -> 0
        }
        val bottom = overlayHeight + d(28)
        booksGridView.setPadding(0, d(10), 0, bottom)
        booksListView.setPadding(0, d(10), 0, bottom)
    }

    private fun renderBooks() {
        updateBooksBottomPadding()
        val empty = currentBooks.isEmpty()
        booksHost.findViewWithTag<View>("empty_host").visibility = if (empty) View.VISIBLE else View.GONE
        libraryStatus.text = when {
            selectionMode -> tr("Обрано: ${selectedIds.size} із ${currentBooks.size}", "${selectedIds.size} of ${currentBooks.size} selected")
            loadingBooks -> tr("Завантаження бібліотеки…", "Loading library…")
            loadError -> tr("Не вдалося оновити бібліотеку", "Could not refresh the library")
            else -> {
                val filter = when (prefs.statusFilter) {
                    "READING" -> tr("Читаю", "Reading")
                    "UNREAD" -> tr("Непрочитані", "Unread")
                    "FINISHED" -> tr("Прочитані", "Finished")
                    else -> tr("Усі книги", "All books")
                }
                val colLabel = prefs.collectionFilter?.let { db.getCollection(it)?.name }?.let { " · $it" }.orEmpty()
                val serLabel = prefs.seriesFilter?.let { " · $it" }.orEmpty()
                "$filter$colLabel$serLabel · ${currentBooks.size}" + if (searchQuery.isNotBlank()) tr(" · Результати пошуку", " · Search results") else ""
            }
        }
        val activeColName = prefs.collectionFilter?.let { db.getCollection(it)?.name }
        collectionChip.text = if (activeColName != null) "${tr("Колекція", "Collection")}: $activeColName" else tr("Колекції", "Collections")
        val hasAnyFilter = prefs.statusFilter != "ALL" || prefs.collectionFilter != null || prefs.seriesFilter != null || searchQuery.isNotBlank()
        clearFiltersChip.visibility = if (hasAnyFilter) View.VISIBLE else View.GONE
        if (empty) {
            val filtered = hasAnyFilter
            emptyTitle.text = when {
                loadingBooks -> tr("Відкриваємо бібліотеку", "Opening your library")
                loadError -> tr("Бібліотека недоступна", "Library unavailable")
                filtered -> tr("Книг не знайдено", "No matching books")
                else -> tr("Ваша наступна історія", "Your next story")
            }
            emptyMessage.text = when {
                loadingBooks -> tr("Ще мить…", "Just a moment…")
                loadError -> tr("Не вдалося прочитати бібліотеку. Спробуйте ще раз.", "Your library could not be read. Try again.")
                filtered -> tr("Спробуйте іншу назву, автора або скиньте фільтри.", "Try another title or author, or clear your filters.")
                else -> tr("Додайте EPUB із пристрою, каталогу OPDS або власний текст. Читайте офлайн у зручному темпі.", "Add an EPUB from your device, browse an OPDS catalog, or bring your own text. Read offline at your own pace.")
            }
            emptyAction.text = when {
                loadError -> tr("Спробувати ще раз", "Try again")
                filtered -> tr("Очистити пошук і фільтри", "Clear search and filters")
                else -> tr("Додати першу книгу", "Add your first book")
            }
            emptyAction.visibility = if (loadingBooks) View.GONE else View.VISIBLE
        }
        if (prefs.isGridView) {
            booksGridView.numColumns = prefs.gridColumns
            booksGridView.visibility = if (empty) View.GONE else View.VISIBLE
            booksListView.visibility = View.GONE
            gridAdapter.notifyDataSetChanged()
        } else {
            booksGridView.visibility = View.GONE
            booksListView.visibility = if (empty) View.GONE else View.VISIBLE
            listAdapter.notifyDataSetChanged()
        }
    }

    private inner class LibraryGridAdapter : BaseAdapter() {
        override fun hasStableIds(): Boolean = false
        override fun getCount(): Int = currentBooks.size + 1
        override fun getItem(position: Int): Any? = currentBooks.getOrNull(position)
        override fun getItemId(position: Int): Long =
            if (position < currentBooks.size) currentBooks[position].id.hashCode().toLong() else Long.MIN_VALUE
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (position < currentBooks.size) 0 else 1

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = UiTheme.palette(prefs.theme)
            val cols = prefs.gridColumns
            val coverHeight = when (cols) {
                2 -> d(230)
                4 -> d(125)
                else -> d(162)
            }
            if (position >= currentBooks.size) {
                val addView = (convertView as? TextView) ?: TextView(this@LibraryActivity).apply {
                    text = "+"
                    contentDescription = tr("Додати книгу", "Add book")
                    textSize = 36f
                    gravity = Gravity.CENTER
                    setOnClickListener { showImportMenu() }
                }
                addView.setTextColor(p.mutedText)
                addView.background = UiTheme.rounded(p.cardBg, d(10).toFloat())
                addView.height = coverHeight
                return addView
            }

            val book = currentBooks[position]
            val card: LinearLayout
            val coverImg: ImageView
            val checkTv: TextView
            val titleTv: TextView
            val metaTv: TextView
            if (convertView is LinearLayout && convertView.tag is Array<*>) {
                card = convertView
                @Suppress("UNCHECKED_CAST")
                val holder = convertView.tag as Array<View>
                coverImg = holder[0] as ImageView
                checkTv = holder[1] as TextView
                titleTv = holder[2] as TextView
                metaTv = holder[3] as TextView
            } else {
                val coverFrame = FrameLayout(this@LibraryActivity)
                coverImg = ImageView(this@LibraryActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    UiTheme.clipRounded(this, d(10).toFloat())
                }
                coverFrame.addView(coverImg, FrameLayout.LayoutParams(MATCH_PARENT, coverHeight))
                checkTv = TextView(this@LibraryActivity).apply {
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                }
                coverFrame.addView(checkTv, FrameLayout.LayoutParams(d(26), d(26), Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = d(6); bottomMargin = d(6)
                })
                titleTv = TextView(this@LibraryActivity).apply {
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(d(2), d(6), d(2), 0)
                }
                metaTv = TextView(this@LibraryActivity).apply {
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(d(2), d(2), d(2), 0)
                }
                card = LinearLayout(this@LibraryActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(coverFrame)
                    addView(titleTv)
                    addView(metaTv)
                    tag = arrayOf<View>(coverImg, checkTv, titleTv, metaTv)
                }
            }

            val lp = coverImg.layoutParams
            if (lp.height != coverHeight) {
                lp.height = coverHeight
                coverImg.layoutParams = lp
            }
            coverImg.background = UiTheme.rounded(p.cardBg, d(10).toFloat())
            bindCoverAsync(coverImg, db.getCoverFile(book)?.absolutePath, d(240), d(360))
            if (selectionMode) {
                val isSel = book.id in selectedIds
                checkTv.visibility = View.VISIBLE
                checkTv.text = if (isSel) "✓" else ""
                checkTv.background = if (isSel) UiTheme.circle(p.accentBlue) else UiTheme.rounded(0x66000000, d(14).toFloat(), Color.WHITE, d(2))
            } else {
                checkTv.visibility = View.GONE
            }
            titleTv.text = book.title
            titleTv.setTextColor(p.primaryText)
            val seriesBadge = SeriesIndexFormatter.formatSeriesBadge(book.seriesName, book.seriesIndex)
            metaTv.text = if (seriesBadge != null) "$seriesBadge · ${book.progressPercent}%" else "${book.progressPercent}%  ·  ${book.chapterCount} ${tr("розд.", "ch.")}"
            metaTv.setTextColor(p.secondaryText)
            describeBook(card, book)
            card.setOnClickListener {
                if (selectionMode) toggleSelection(book.id) else openBook(book)
            }
            card.setOnLongClickListener {
                enterSelectionMode(book.id)
                true
            }
            return card
        }
    }

    private inner class LibraryListAdapter : BaseAdapter() {
        override fun hasStableIds(): Boolean = false
        override fun getCount(): Int = currentBooks.size + 1
        override fun getItem(position: Int): Any? = currentBooks.getOrNull(position)
        override fun getItemId(position: Int): Long =
            if (position < currentBooks.size) currentBooks[position].id.hashCode().toLong() else Long.MIN_VALUE
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (position < currentBooks.size) 0 else 1

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = UiTheme.palette(prefs.theme)
            if (position >= currentBooks.size) {
                val wrap = (convertView as? FrameLayout) ?: FrameLayout(this@LibraryActivity).apply {
                    setPadding(0, d(14), 0, 0)
                    addView(TextView(this@LibraryActivity).apply {
                        text = tr("+  Імпортувати книги", "+  Import Books")
                        textSize = 14f
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        setPadding(d(14), d(14), d(14), d(14))
                        setOnClickListener { showImportMenu() }
                    }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
                val pill = wrap.getChildAt(0) as TextView
                pill.setTextColor(p.primaryText)
                pill.background = UiTheme.rounded(p.cardBg, d(16).toFloat())
                return wrap
            }

            val book = currentBooks[position]
            val container: LinearLayout
            val coverImg: ImageView
            val titleTv: TextView
            val authorTv: TextView
            val descTv: TextView
            val metaTv: TextView
            val checkTv: TextView
            val dividerView: View

            if (convertView is LinearLayout && convertView.tag is Array<*>) {
                container = convertView
                @Suppress("UNCHECKED_CAST")
                val h = convertView.tag as Array<View>
                coverImg = h[0] as ImageView
                titleTv = h[1] as TextView
                authorTv = h[2] as TextView
                descTv = h[3] as TextView
                metaTv = h[4] as TextView
                checkTv = h[5] as TextView
                dividerView = h[6]
            } else {
                val row = LinearLayout(this@LibraryActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d(4), d(10), d(4), d(10))
                }
                coverImg = ImageView(this@LibraryActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    UiTheme.clipRounded(this, d(8).toFloat())
                }
                titleTv = TextView(this@LibraryActivity).apply {
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                authorTv = TextView(this@LibraryActivity).apply {
                    textSize = 13f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                descTv = TextView(this@LibraryActivity).apply {
                    textSize = 12f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, d(4), 0, 0)
                }
                metaTv = TextView(this@LibraryActivity).apply {
                    textSize = 12f
                    setPadding(0, d(4), 0, 0)
                }
                val info = LinearLayout(this@LibraryActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(12), 0, d(4), 0)
                    addView(titleTv)
                    addView(authorTv)
                    addView(descTv)
                    addView(metaTv)
                }
                checkTv = TextView(this@LibraryActivity).apply {
                    textSize = 20f
                }
                row.addView(coverImg, LinearLayout.LayoutParams(d(66), d(96)))
                row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                row.addView(checkTv)
                dividerView = View(this@LibraryActivity)
                container = LinearLayout(this@LibraryActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(dividerView, LinearLayout.LayoutParams(MATCH_PARENT, 1))
                    tag = arrayOf<View>(coverImg, titleTv, authorTv, descTv, metaTv, checkTv, dividerView)
                }
            }

            coverImg.background = UiTheme.rounded(p.cardBg, d(8).toFloat())
            bindCoverAsync(coverImg, db.getCoverFile(book)?.absolutePath, d(240), d(360))
            titleTv.text = book.title
            titleTv.setTextColor(p.primaryText)
            authorTv.text = book.author
            authorTv.setTextColor(p.secondaryText)
            if (book.description.isNotBlank()) {
                descTv.visibility = View.VISIBLE
                descTv.text = book.description
                descTv.setTextColor(p.secondaryText)
            } else {
                descTv.visibility = View.GONE
            }
            val seriesBadge = SeriesIndexFormatter.formatSeriesBadge(book.seriesName, book.seriesIndex)
            val seriesPrefix = if (seriesBadge != null) "$seriesBadge  ·  " else ""
            val tagSuffix = if (book.tags.isNotBlank()) "  ·  ${book.tags}" else ""
            metaTv.text = "$seriesPrefix${book.progressPercent}%  ·  ${book.chapterCount} ${tr("розд.", "ch.")}$tagSuffix"
            metaTv.setTextColor(p.secondaryText)
            if (selectionMode) {
                val isSel = book.id in selectedIds
                checkTv.visibility = View.VISIBLE
                checkTv.text = if (isSel) "✓" else "○"
                checkTv.setTextColor(if (isSel) p.accentBlue else p.mutedText)
            } else {
                checkTv.visibility = View.GONE
            }
            dividerView.setBackgroundColor(p.divider)
            describeBook(container, book)
            container.setOnClickListener {
                if (selectionMode) toggleSelection(book.id) else openBook(book)
            }
            container.setOnLongClickListener {
                enterSelectionMode(book.id)
                true
            }
            return container
        }
    }

    private fun describeBook(view: View, book: BookRecord) {
        view.isFocusable = true
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                view.getChildAt(index).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }
        view.contentDescription = listOfNotNull(
            book.title, book.author.takeIf { it.isNotBlank() },
            tr("Прочитано ${book.progressPercent}%", "${book.progressPercent}% read"),
        ).joinToString(". ")
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = if (selectionMode) "android.widget.CheckBox" else "android.widget.Button"
                info.isCheckable = selectionMode
                info.isChecked = selectionMode && book.id in selectedIds
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                    AccessibilityNodeInfo.ACTION_LONG_CLICK,
                    tr("Вибрати книгу", "Select book"),
                ))
            }
        }
    }

    // --- Selection Mode ---

    private fun enterSelectionMode(firstId: String) {
        if (displayedSearchQuery != searchQuery || currentBooks.none { it.id == firstId }) return
        selectionMode = true
        selectedIds.clear()
        selectedIds.add(firstId)
        topRightNormal.visibility = View.GONE
        selectAllBtn.visibility = View.VISIBLE
        miniPlayerPill.visibility = View.GONE
        multiSelectBar.visibility = View.VISIBLE
        renderBooks()
    }

    private fun toggleSelection(id: String) {
        if (id in selectedIds) selectedIds.remove(id) else selectedIds.add(id)
        if (selectedIds.isEmpty()) exitSelectionMode() else renderBooks()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selectedIds.clear()
        topRightNormal.visibility = View.VISIBLE
        selectAllBtn.visibility = View.GONE
        multiSelectBar.visibility = View.GONE
        renderBooks()
        updateMiniPlayer()
    }

    // --- Menus & Dialogs ---

    private fun AlertDialog.Builder.showThemed(): AlertDialog = UiTheme.showThemedDialog(this, prefs.theme)

    private fun showImportMenu() {
        if (importSession.state.running) {
            Toast.makeText(this, tr("Дочекайтеся поточного імпорту або скасуйте його.", "Wait for the current import or cancel it first."), Toast.LENGTH_SHORT).show()
            return
        }
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Додати книгу", "Add Book"),
            listOf(
                IconMenuItem(
                    R.drawable.ic_file_import,
                    AppStrings.t(this, "З локального файлу", "From local file"),
                    AppStrings.t(this, "EPUB, FB2, TXT, MD, HTML або RTF на пристрої", "Pick EPUB, FB2, TXT, MD, HTML, or RTF files"),
                ) {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, com.holos.reader.epub.BookImportRegistry.PICKER_MIME_TYPES)
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }, REQ_PICK_FILE)
                },
                IconMenuItem(
                    R.drawable.ic_download,
                    AppStrings.t(this, "З Google Диску", "From Google Drive"),
                    AppStrings.t(this, "Відкрити у встановленому додатку Google Drive", "Open in installed Google Drive app"),
                ) {
                    openFromGoogleDrive()
                },
                IconMenuItem(R.drawable.ic_layout, tr("Імпортувати папку з книгами", "Import book folder"), tr("Пакетне додавання EPUB, FB2, TXT, MD, HTML і RTF з папки (з локальними ілюстраціями)", "Batch import EPUB, FB2, TXT, MD, HTML, and RTF files from a folder (with local images)")) {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_PICK_DIR)
                },
                IconMenuItem(R.drawable.ic_book, tr("Каталоги OPDS", "OPDS catalogs"), tr("Знайти EPUB в онлайн-каталозі", "Find EPUBs in an online catalog")) {
                    opdsDialog?.close()
                    retainedOpdsSession = null
                    opdsDialog = createOpdsDialog().also { it.show() }
                },
                IconMenuItem(R.drawable.ic_link, tr("З вебпосилання", "From web URL"), tr("Переглянути статтю перед імпортом", "Review an article before importing")) {
                    showWebUrlDialog()
                },
                IconMenuItem(R.drawable.ic_bookmark, tr("Підписки на стрічки", "Feed subscriptions"), "RSS · Atom · JSON Feed") {
                    feedDialog?.close()
                    feedDialog = FeedLibraryDialog(
                        activity = this,
                        theme = prefs.theme,
                        worker = worker,
                        errorText = ::webErrorText,
                        review = { article, ref ->
                            autoOpenedOnce = true
                            showArticleReview(importSession.reviewArticle(article, ref))
                        },
                        onLibraryChanged = ::refreshBooks,
                    ).also { it.show() }
                },
                IconMenuItem(R.drawable.ic_font, tr("Зі вставленого тексту", "From pasted text"), tr("Створити книгу з буфера обміну", "Create a book from clipboard text")) {
                    showPasteTextDialog()
                },
            ),
        )
    }

    private fun showWebUrlDialog() {
        val context = UiTheme.dialogBuilder(this, prefs.theme).context
        val colors = UiTheme.palette(prefs.theme)
        val input = EditText(context).apply {
            hint = tr("До 5 HTTPS-посилань, по одному на рядок", "Up to 5 HTTPS URLs, one per line")
            contentDescription = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 5
            setTextColor(colors.primaryText)
            setHintTextColor(colors.mutedText)
            filters = arrayOf(android.text.InputFilter.LengthFilter(20484))
        }
        val box = LinearLayout(context).apply {
            setPadding(d(16), d(8), d(16), 0)
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Імпорт із вебсторінки", "Import from the web"))
            .setView(box)
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Переглянути", "Preview"), null)
            .showThemed()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val urls = try { com.holos.reader.web.WebArticles.pageUrls(input.text.toString()) } catch (error: WebImportException) {
                input.error = webErrorText(error)
                return@setOnClickListener
            }
            if (importSession.fetchArticle(urls)) {
                autoOpenedOnce = true
                dialog.dismiss()
            } else showImportBusy()
        }
    }

    private fun showArticleReview(draft: LibraryImportSession.ArticleDraft) {
        if (articleDialog?.isShowing == true) return
        articleDialog = showWebArticleReview(this, prefs.theme, draft,
            onCancel = { importSession.discardArticle(draft) },
            onImport = { importSession.importArticle(draft).also { if (!it) showImportBusy() } })
    }

    private fun showRtfImportPreview(draft: LibraryImportSession.RtfDraft) {
        if (rtfPreviewDialog?.isShowing == true) return
        val p = draft.preview
        val skippedLine = if (p.skippedDestinations.isNotEmpty()) {
            tr(
                "\nПропущені непідтримувані блоки: ${p.skippedDestinations.joinToString(", ")}",
                "\nSkipped unsupported blocks: ${p.skippedDestinations.joinToString(", ")}",
            )
        } else {
            ""
        }
        val sampleText = p.sampleParagraphs.joinToString("\n\n")
        val body = buildString {
            append(tr("Назва: ${p.title}", "Title: ${p.title}"))
            p.author?.takeIf { it.isNotBlank() }?.let {
                append('\n').append(tr("Автор: $it", "Author: $it"))
            }
            append('\n').append(
                tr(
                    "Кодування: ${p.charsetName} · Розділів: ${p.chapterCount} · Абзаців: ${p.paragraphCount}",
                    "Encoding: ${p.charsetName} · Chapters: ${p.chapterCount} · Paragraphs: ${p.paragraphCount}",
                ),
            )
            append(skippedLine)
            if (sampleText.isNotBlank()) {
                append("\n\n").append(sampleText)
            }
        }
        val colors = UiTheme.palette(prefs.theme)
        val tv = TextView(this).apply {
            tag = "rtf_preview_dialog_text"
            text = body
            setTextColor(colors.primaryText)
            setPadding(d(20), d(12), d(20), d(8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        rtfPreviewDialog = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Попередній перегляд RTF", "RTF Import Preview"))
            .setView(scroll)
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ ->
                rtfPreviewDialog = null
                importSession.discardRtf(draft)
                Toast.makeText(this, tr("Імпорт скасовано", "Import cancelled"), Toast.LENGTH_SHORT).show()
            }
            .setOnCancelListener {
                rtfPreviewDialog = null
                importSession.discardRtf(draft)
            }
            .setPositiveButton(tr("Імпортувати", "Import")) { _, _ ->
                if (importSession.confirmRtfImport(draft)) rtfPreviewDialog = null else showImportBusy()
            }
            .showThemed()
    }

    private fun showTxtPreview(draft: LibraryImportSession.TxtImportDraft) {
        if (txtPreviewDialog?.isShowing == true) return
        txtPreviewDialog = showTxtEncodingPreviewDialog(
            activity = this,
            theme = prefs.theme,
            draft = draft,
            onCancel = {
                txtPreviewDialog = null
                importSession.discardTxtDraft(draft)
                Toast.makeText(this, tr("Імпорт скасовано", "Import cancelled"), Toast.LENGTH_SHORT).show()
            },
            onConfirm = { charsetOverride ->
                importSession.confirmTxtImport(draft, charsetOverride).also { started ->
                    if (started) txtPreviewDialog = null else showImportBusy()
                }
            },
        )
    }

    private fun webErrorText(error: WebImportException): String = when (error.problem) {
        WebProblem.URL -> tr("Введіть адресу HTTPS без облікових даних.", "Enter an HTTPS URL without credentials.")
        WebProblem.OFFLINE -> tr("Не вдалося знайти сайт. Перевірте мережу й адресу.", "Could not reach the site. Check the network and address.")
        WebProblem.TLS -> tr("Не вдалося перевірити захищене підключення.", "Could not verify the secure connection.")
        WebProblem.TIMEOUT -> tr("Час очікування сайту минув.", "The site took too long to respond.")
        WebProblem.HTTP -> tr("Сайт повернув помилку ${error.httpStatus}.", "The site returned HTTP ${error.httpStatus}.")
        WebProblem.TOO_LARGE -> tr("Вміст завеликий для імпорту.", "The content is too large to import.")
        WebProblem.UNSUPPORTED -> tr("Не знайдено придатної статті.", "No readable article was found.")
        WebProblem.NETWORK -> tr("Не вдалося завантажити вміст через HTTPS.", "Could not fetch the content over HTTPS.")
    }

    private fun showPasteTextDialog() {
        val p = UiTheme.palette(prefs.theme)
        val titleEt = EditText(this).apply { hint = tr("Назва (напр., Розділ 1)", "Title (e.g., Chapter 1)"); setTextColor(p.primaryText); setHintTextColor(p.mutedText) }
        val bodyEt = EditText(this).apply {
            hint = tr("Вставте текст…", "Paste text…")
            setTextColor(p.primaryText)
            setHintTextColor(p.mutedText)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 6
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(10), d(16), d(4))
            addView(titleEt)
            addView(bodyEt)
        }
        val dialog = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Створити книгу з тексту", "Create Book from Text"))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(tr("Створити", "Create"), null)
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = bodyEt.text.toString().trim()
            if (text.isEmpty()) {
                bodyEt.error = tr("Додайте текст книги", "Add some book text")
                bodyEt.requestFocus()
            } else if (text.length > 2_000_000) {
                bodyEt.error = tr("Текст завеликий. Імпортуйте EPUB або розділіть текст.", "Text is too large. Import an EPUB or split the text.")
            } else if (importSession.createText(titleEt.text.toString().ifBlank { tr("Вставлений текст", "Pasted text") }, text)) {
                autoOpenedOnce = true
                dialog.dismiss()
            }
        }
    }

    private fun sortDisplayLabel(code: String): String = when (code) {
        "TITLE" -> tr("За назвою", "Title")
        "AUTHOR" -> tr("За автором", "Author")
        LibrarySortMode.SERIES -> tr("За серіями", "Series")
        "PROGRESS" -> tr("За прогресом", "Progress")
        else -> tr("Останні прочитані", "Recently Read")
    }

    private fun statusFilterLabel(code: String): String = when (code) {
        "READING" -> tr("Читаю", "Reading")
        "UNREAD" -> tr("Непрочитані", "Unread")
        "FINISHED" -> tr("Прочитані", "Finished")
        else -> tr("Усі книги", "All books")
    }

    private fun showSortDialog() {
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Сортування книг", "Sort Books"),
            listOf(
                IconMenuItem(R.drawable.ic_timer, tr("Останні прочитані", "Recently Read"), checked = prefs.sortBy == "RECENT") {
                    prefs.sortBy = "RECENT"; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_font, tr("За назвою", "Title"), checked = prefs.sortBy == "TITLE") {
                    prefs.sortBy = "TITLE"; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_book, tr("За автором", "Author"), checked = prefs.sortBy == "AUTHOR") {
                    prefs.sortBy = "AUTHOR"; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_bookmark, tr("За серіями", "Series"), checked = prefs.sortBy == LibrarySortMode.SERIES) {
                    prefs.sortBy = LibrarySortMode.SERIES; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_stats, tr("За прогресом", "Progress"), checked = prefs.sortBy == "PROGRESS") {
                    prefs.sortBy = "PROGRESS"; refreshBooks()
                },
            ),
            cancelLabel = tr("Скасувати", "Cancel"),
            singleChoice = true,
        )
    }

    private fun showViewOptionsMenu() {
        val items = buildList {
            add(IconMenuItem(R.drawable.ic_menu, tr("Список", "List"), checked = !prefs.isGridView) {
                prefs.isGridView = false; refreshBooks()
            })
            add(IconMenuItem(R.drawable.ic_layout, tr("Сітка", "Grid"), tr("Колонок: ${prefs.gridColumns}", "Columns: ${prefs.gridColumns}"), checked = prefs.isGridView) {
                prefs.isGridView = true; refreshBooks()
            })
            if (prefs.isGridView) {
                add(IconMenuItem(R.drawable.ic_more_horiz, tr("Колонок у сітці: ${prefs.gridColumns}", "Grid columns: ${prefs.gridColumns}"), tr("Перемкнути 2 / 3 / 4", "Switch 2 / 3 / 4")) {
                    prefs.gridColumns = when (prefs.gridColumns) { 2 -> 3; 3 -> 4; else -> 2 }; refreshBooks()
                })
            }
            add(IconMenuItem(R.drawable.ic_timer, tr("Сортування", "Sort by"), sortDisplayLabel(prefs.sortBy)) {
                showSortDialog()
            })
            add(IconMenuItem(R.drawable.ic_bookmark, tr("Колекції", "Collections"), tr("Фільтрувати або керувати колекціями", "Filter or manage collections")) {
                showCollectionsDialog()
            })
            add(IconMenuItem(R.drawable.ic_layout, tr("Збережені види", "Saved Views"), tr("Швидке перемикання збережених фільтрів", "Switch or save library filter views")) {
                showSavedViewsDialog()
            })
            add(IconMenuItem(R.drawable.ic_label, tr("Фільтр статусу", "Status Filter"), statusFilterLabel(prefs.statusFilter)) {
                showStatusFilterDialog()
            })
        }
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Вигляд полиці", "Library View"),
            items,
        )
    }

    private fun showStatusFilterDialog() {
        val cur = prefs.statusFilter
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Фільтр за статусом", "Filter by Status"),
            listOf(
                IconMenuItem(R.drawable.ic_label, tr("Усі книги", "All books"), checked = cur == "ALL") {
                    prefs.statusFilter = "ALL"; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_book, tr("Читаю", "Reading"), checked = cur == "READING") {
                    prefs.statusFilter = "READING"; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_bookmark, tr("Непрочитані", "Unread"), checked = cur == "UNREAD") {
                    prefs.statusFilter = "UNREAD"; refreshBooks()
                },
                IconMenuItem(R.drawable.ic_check, tr("Прочитані", "Finished"), checked = cur == "FINISHED") {
                    prefs.statusFilter = "FINISHED"; refreshBooks()
                },
            ),
            cancelLabel = tr("Скасувати", "Cancel"),
            singleChoice = true,
        )
    }

    private fun showAppMenu() {
        val darkOn = UiTheme.palette(prefs.theme).isDark
        val en = AppStrings.isEnglish(this)
        val liteRtActive = LiteRtRuntime.available && LiteRtBundle.isInstalled(this) &&
            prefs.selectedTtsModelId != TtsModelId.SUPERTONIC_3 &&
            prefs.onnxAccelerator == HolosEngineHolder.EP_LITERT
        val activeModelSubtitle = if (liteRtActive) {
            "HolosTTS GPU (LiteRT) · ★★★★★ 4.9/5"
        } else {
            TtsModelCatalog.byId(prefs.selectedTtsModelId).let { "${it.displayName(en)} · ${it.qualityBadge}" }
        }
        val themeLabel = if (en) prefs.theme.labelEn else prefs.theme.label
        UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            "HolosReader",
            listOf(
                IconMenuItem(R.drawable.ic_settings, tr("Налаштування читання", "Reading Settings"), tr("Шрифт, макет, тема, поведінка, TTS", "Font, layout, theme, behavior, TTS")) {
                    startActivity(Intent(this, ReaderSettingsActivity::class.java))
                },
                IconMenuItem(R.drawable.ic_stats, tr("Статистика читання", "Reading Statistics"), tr("Графіки часу, активність та серії", "Time charts, activity & streaks")) {
                    startActivity(Intent(this, StatisticsActivity::class.java))
                },
                IconMenuItem(R.drawable.ic_font, tr("Словник наголосів", "Stress Dictionary"), tr("Редагувати stress_user.txt", "Edit stress_user.txt")) {
                    startActivity(Intent(this, StressEditorActivity::class.java))
                },
                IconMenuItem(R.drawable.ic_palette, tr("Темна тема", "Dark Theme"), tr("Активна: $themeLabel", "Active: $themeLabel"), checked = darkOn) {
                    prefs.theme = if (darkOn) ReaderTheme.LIGHT else ReaderTheme.DARK
                    applyTheme()
                    renderBooks()
                },
                IconMenuItem(R.drawable.ic_book, tr("Відкривати останню книгу", "Open Last Book"), tr("Автостарт при запуску застосунку", "Auto-open on app launch"), checked = prefs.openLastBookOnStart) {
                    prefs.openLastBookOnStart = !prefs.openLastBookOnStart
                },
                IconMenuItem(
                    R.drawable.ic_headphones,
                    AppStrings.t(this, "Модель TTS", "TTS Model"),
                    activeModelSubtitle,
                ) {
                    openModelSelector(isFirstLaunch = false)
                },
                IconMenuItem(
                    R.drawable.ic_download,
                    tr("Резервна копія та відновлення", "Backup & Restore"),
                    tr("Портативний архів бібліотеки, нотаток і налаштувань", "Portable library, annotations & settings archive"),
                ) {
                    showBackupRestoreDialog()
                },
                IconMenuItem(R.drawable.ic_info, tr("Про програму", "About"), tr("GitHub, HolosTTS, словники та джерела", "GitHub, HolosTTS, dictionaries & credits")) {
                    UiTheme.showAboutDialog(this, prefs.theme)
                },
            ),
        )
    }

    private fun showStatsDialog() {
        val s = db.getReadingStats()
        val mins = s.totalReadingSec / 60L
        val hrs = mins / 60L
        val remMin = mins % 60L
        val msg = tr("Усього книг: ${s.totalBooks}\nЗараз читається: ${s.readingBooks}\nЗавершено: ${s.finishedBooks}\nПройдено розділів: ${s.totalChaptersRead}\nЧас читання/прослуховування: ${hrs} год ${remMin} хв", "Total books: ${s.totalBooks}\nReading: ${s.readingBooks}\nFinished: ${s.finishedBooks}\nChapters read: ${s.totalChaptersRead}\nReading/listening time: ${hrs}h ${remMin}m")
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Статистика читання", "Reading Statistics"))
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .showThemed()
    }

    private fun effectiveSelectedIds(): List<String> =
        LibrarySortAndFilter.resolveEffectiveBulkSelection(selectedIds, currentBooks)

    private fun showCollectionsDialog() {
        val collections = db.listCollections()
        val counts = db.getCollectionBookCounts()
        val labels = ArrayList<String>()
        labels.add(tr("Усі книги", "All books"))
        for (c in collections) {
            val cnt = counts[c.id] ?: 0
            val mark = if (prefs.collectionFilter == c.id) "✓ " else ""
            labels.add("$mark${c.name} ($cnt)")
        }
        labels.add(tr("+ Нова колекція", "+ New collection"))
        if (collections.isNotEmpty()) {
            labels.add(tr("Керувати колекціями…", "Manage collections…"))
        }
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Колекції", "Collections"))
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which == 0 -> {
                        prefs.collectionFilter = null
                        prefs.activeSavedViewId = null
                        refreshBooks()
                    }
                    which <= collections.size -> {
                        prefs.collectionFilter = collections[which - 1].id
                        prefs.activeSavedViewId = null
                        refreshBooks()
                    }
                    which == collections.size + 1 -> showCreateCollectionDialog { created ->
                        prefs.collectionFilter = created.id
                        refreshBooks()
                    }
                    else -> showManageCollectionsDialog()
                }
            }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .showThemed()
    }

    private fun showCreateCollectionDialog(onCreated: (com.holos.reader.epub.LibraryCollection) -> Unit = {}) {
        val p = UiTheme.palette(prefs.theme)
        val et = EditText(this).apply {
            hint = tr("Назва колекції", "Collection name")
            setTextColor(p.primaryText)
            setHintTextColor(p.mutedText)
        }
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Нова колекція", "New Collection"))
            .setView(et)
            .setPositiveButton(tr("Створити", "Create")) { _, _ ->
                val name = et.text.toString().trim()
                if (name.isNotEmpty()) {
                    val created = db.createCollection(name)
                    onCreated(created)
                }
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
    }

    private fun showManageCollectionsDialog() {
        val collections = db.listCollections()
        if (collections.isEmpty()) return
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Керувати колекціями", "Manage Collections"))
            .setItems(collections.map { it.name }.toTypedArray()) { _, which ->
                val col = collections[which]
                UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(col.name)
                    .setItems(arrayOf(tr("Перейменувати", "Rename"), tr("Видалити колекцію", "Delete collection"))) { _, action ->
                        if (action == 0) {
                            val p = UiTheme.palette(prefs.theme)
                            val et = EditText(this).apply {
                                setText(col.name)
                                setTextColor(p.primaryText)
                            }
                            UiTheme.dialogBuilder(this, prefs.theme)
                                .setTitle(tr("Перейменувати колекцію", "Rename Collection"))
                                .setView(et)
                                .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                                    val newName = et.text.toString().trim()
                                    if (newName.isNotEmpty()) {
                                        db.renameCollection(col.id, newName)
                                        refreshBooks()
                                    }
                                }
                                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                                .showThemed()
                        } else {
                            UiTheme.dialogBuilder(this, prefs.theme)
                                .setTitle(tr("Видалити колекцію «${col.name}»?", "Delete collection “${col.name}”?"))
                                .setMessage(tr("Книги та прогрес читання залишаться у бібліотеці.", "Underlying books and reading progress remain in your library."))
                                .setPositiveButton(tr("Видалити", "Delete")) { _, _ ->
                                    if (prefs.collectionFilter == col.id) prefs.collectionFilter = null
                                    db.deleteCollection(col.id)
                                    refreshBooks()
                                }
                                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                                .showThemed()
                        }
                    }
                    .showThemed()
            }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .showThemed()
    }

    private fun currentLibraryQuerySpec(): LibraryQuerySpec = LibraryQuerySpec(
        searchQuery = searchQuery,
        sortBy = prefs.sortBy,
        statusFilter = prefs.statusFilter,
        collectionId = prefs.collectionFilter,
        seriesFilter = prefs.seriesFilter,
    )

    private fun showSavedViewsDialog() {
        val views = db.listSavedViews()
        val activeViewId = SavedLibraryView.resolveActiveId(views, prefs.activeSavedViewId, currentLibraryQuerySpec())
        if (prefs.activeSavedViewId != activeViewId) {
            prefs.activeSavedViewId = activeViewId
        }
        val labels = ArrayList<String>()
        for (v in views) {
            val mark = if (activeViewId == v.id) "✓ " else ""
            labels.add("$mark${v.name}")
        }
        labels.add(tr("+ Зберегти поточний вигляд", "+ Save current view"))
        if (views.isNotEmpty()) {
            labels.add(tr("Видалити збережений вигляд…", "Delete saved view…"))
        }
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Збережені види", "Saved Views"))
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < views.size -> {
                        val v = views[which]
                        prefs.statusFilter = v.statusFilter
                        prefs.collectionFilter = v.collectionId
                        prefs.seriesFilter = v.seriesFilter
                        prefs.sortBy = v.sortBy
                        prefs.activeSavedViewId = v.id
                        if (searchQuery != v.searchQuery) {
                            searchInput.setText(v.searchQuery)
                        } else {
                            refreshBooks()
                        }
                    }
                    which == views.size -> {
                        val p = UiTheme.palette(prefs.theme)
                        val et = EditText(this).apply {
                            hint = tr("Назва вигляду (напр., Фантастика у процесі)", "View name (e.g., Sci-Fi Reading)")
                            setTextColor(p.primaryText)
                            setHintTextColor(p.mutedText)
                        }
                        UiTheme.dialogBuilder(this, prefs.theme)
                            .setTitle(tr("Зберегти поточний вигляд", "Save Current View"))
                            .setView(et)
                            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                                val name = et.text.toString().trim()
                                if (name.isNotEmpty()) {
                                    val saved = db.saveLibraryView(
                                        SavedLibraryView(
                                            id = "",
                                            name = name,
                                            searchQuery = searchQuery,
                                            statusFilter = prefs.statusFilter,
                                            collectionId = prefs.collectionFilter,
                                            seriesFilter = prefs.seriesFilter,
                                            sortBy = prefs.sortBy,
                                        ),
                                    )
                                    prefs.activeSavedViewId = saved.id
                                    Toast.makeText(this, tr("Вигляд збережено", "View saved"), Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton(tr("Скасувати", "Cancel"), null)
                            .showThemed()
                    }
                    else -> {
                        UiTheme.dialogBuilder(this, prefs.theme)
                            .setTitle(tr("Видалити збережений вигляд", "Delete Saved View"))
                            .setItems(views.map { it.name }.toTypedArray()) { _, idx ->
                                val target = views[idx]
                                db.deleteSavedView(target.id)
                                if (prefs.activeSavedViewId == target.id) prefs.activeSavedViewId = null
                                refreshBooks()
                            }
                            .showThemed()
                    }
                }
            }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .showThemed()
    }

    private fun showAssignCollectionsDialog() {
        val targetIds = effectiveSelectedIds()
        if (targetIds.isEmpty()) return
        val collections = db.listCollections()
        if (collections.isEmpty()) {
            showCreateCollectionDialog { created ->
                db.addBooksToCollection(created.id, targetIds)
                exitSelectionMode()
                refreshBooks()
            }
            return
        }
        val names = collections.map { it.name }.toTypedArray()
        val selectedByBook = targetIds.map { db.listCollectionIdsForBook(it).toSet() }
        val checked = BooleanArray(collections.size) { idx ->
            val cid = collections[idx].id
            selectedByBook.all { cid in it }
        }
        val initialChecked = checked.copyOf()
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Колекції (${targetIds.size})", "Collections (${targetIds.size})"))
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNeutralButton(tr("+ Нова", "+ New")) { _, _ ->
                showCreateCollectionDialog { created ->
                    db.addBooksToCollection(created.id, targetIds)
                    exitSelectionMode()
                    refreshBooks()
                }
            }
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                collections.forEachIndexed { idx, col ->
                    if (checked[idx] != initialChecked[idx]) {
                        if (checked[idx]) db.addBooksToCollection(col.id, targetIds)
                        else db.removeBooksFromCollection(col.id, targetIds)
                    }
                }
                exitSelectionMode()
                refreshBooks()
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
    }

    private fun showTagSelectedDialog() {
        val targetIds = effectiveSelectedIds()
        if (targetIds.isEmpty()) return
        val p = UiTheme.palette(prefs.theme)
        val et = EditText(this).apply { hint = tr("Напр.: LitRPG, Ранобе, Улюблене", "e.g.: LitRPG, Light Novel, Favorites"); setTextColor(p.primaryText); setHintTextColor(p.mutedText) }
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Додати тег (${targetIds.size})", "Add Tag (${targetIds.size})"))
            .setView(et)
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                db.addTags(targetIds, et.text.toString())
                exitSelectionMode()
                refreshBooks()
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
    }

    private fun showStatusSelectedDialog() {
        val targetIds = effectiveSelectedIds()
        if (targetIds.isEmpty()) return
        val statuses = ReadingStatus.entries.toTypedArray()
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Змінити статус (${targetIds.size})", "Change Status (${targetIds.size})"))
            .setItems(statuses.map { it.label(AppStrings.isEnglish(this)) }.toTypedArray()) { _, which ->
                db.updateStatus(targetIds, statuses[which])
                exitSelectionMode()
                refreshBooks()
            }
            .showThemed()
    }

    private fun showSelectedDetailsDialog() {
        val targetIds = effectiveSelectedIds()
        if (targetIds.isEmpty()) return
        if (targetIds.size > 1) {
            val p = UiTheme.palette(prefs.theme)
            val et = EditText(this).apply {
                hint = tr("Назва серії (порожньо — прибрати)", "Series name (blank to clear)")
                setTextColor(p.primaryText)
                setHintTextColor(p.mutedText)
            }
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(tr("Призначити серію (${targetIds.size})", "Assign Series (${targetIds.size})"))
                .setView(et)
                .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                    val s = et.text.toString().trim()
                    db.updateBulkSeries(targetIds, s, clearSeriesIndex = s.isEmpty())
                    exitSelectionMode()
                    refreshBooks()
                }
                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                .showThemed()
            return
        }
        val b = db.getBook(targetIds.first()) ?: return
        val file = db.getBookFile(b)
        val sizeBytes = file.length()
        val colNames = db.listCollections().filter { it.id in b.collectionIds }.joinToString(", ") { it.name }.ifBlank { null }
        worker.execute {
            val a11yMeta = runCatching {
                if (file.exists()) com.holos.reader.epub.EpubStreamingParser.parsePackage(file).accessibility else null
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                BookInfoDialog.show(
                    activity = this,
                    theme = prefs.theme,
                    book = b,
                    fileSizeBytes = sizeBytes,
                    accessibilityMetadata = a11yMeta,
                    onEditMetadata = { showEditMetadataDialog(b) },
                    collectionNames = colNames,
                )
            }
        }
    }

    private fun showEditMetadataDialog(book: BookRecord) {
        val p = UiTheme.palette(prefs.theme)
        fun field(hintText: String, value: String): EditText = EditText(this).apply {
            hint = hintText
            setText(value)
            setTextColor(p.primaryText)
            setHintTextColor(p.mutedText)
        }
        val titleEt = field(tr("Назва", "Title"), book.title)
        val authorEt = field(tr("Автор", "Author"), book.author)
        val seriesEt = field(tr("Серія", "Series"), book.seriesName.orEmpty())
        val volEt = field(tr("Номер у серії (напр. 1, 1.5, 10)", "Volume number (e.g. 1, 1.5, 10)"), SeriesIndexFormatter.format(book.seriesIndex).orEmpty()).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { error = null }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        val descEt = field(tr("Опис", "Description"), book.description).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(8), d(16), d(4))
            addView(titleEt)
            addView(authorEt)
            addView(seriesEt)
            addView(volEt)
            addView(descEt)
        }
        val dialog = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Редагувати метадані", "Edit Metadata"))
            .setView(ScrollView(this).apply { addView(box) })
            .setNeutralButton(tr("Скинути до імпортованих", "Reset to imported")) { _, _ ->
                db.clearBookUserMetadata(book.id)
                exitSelectionMode()
                refreshBooks()
            }
            .setPositiveButton(tr("Зберегти", "Save"), null)
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val volResult = SeriesIndexFormatter.parseInput(volEt.text.toString())
            if (volResult is SeriesIndexFormatter.ParseResult.Invalid) {
                val errMsg = tr(
                    "Введіть коректний невід’ємний номер тому (напр. 1 або 2.5)",
                    "Enter a valid non-negative volume number (e.g. 1 or 2.5)",
                )
                volEt.error = errMsg
                volEt.requestFocus()
                volEt.announceForAccessibility(errMsg)
                return@setOnClickListener
            }
            val newTitle = titleEt.text.toString().trim()
            val newAuthor = authorEt.text.toString().trim()
            val newSeries = seriesEt.text.toString().trim()
            val parsedVol = (volResult as? SeriesIndexFormatter.ParseResult.Valid)?.value
            val clearedVol = volResult is SeriesIndexFormatter.ParseResult.Blank && book.importedSeriesIndex != null
            val newDesc = descEt.text.toString()
            db.updateBookUserMetadata(
                bookId = book.id,
                titleOverride = newTitle.takeIf { it != book.importedTitle },
                authorOverride = newAuthor.takeIf { it != book.importedAuthor },
                descriptionOverride = newDesc.takeIf { it != book.importedDescription },
                seriesName = newSeries.takeIf { it != (book.importedSeriesName ?: "") },
                seriesIndex = parsedVol,
                seriesIndexCleared = clearedVol,
            )
            dialog.dismiss()
            exitSelectionMode()
            refreshBooks()
        }
    }

    private fun deleteSelectedBooks() {
        val booksToDelete = effectiveSelectedIds()
        if (booksToDelete.isEmpty()) return
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Видалити ${booksToDelete.size} книг(и)?", "Delete ${booksToDelete.size} book(s)?"))
            .setMessage(tr("Книги, закладки та збережене аудіо буде видалено з HolosReader. Оригінальні файли, які ви обрали для імпорту, залишаться на місці.", "This removes the books, bookmarks, and saved audio from HolosReader. The original files you selected for import stay in their original location."))
            .setPositiveButton(tr("Видалити", "Delete")) { _, _ ->
                exitSelectionMode()
                worker.execute {
                    val result = runCatching { db.deleteBooks(booksToDelete) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (result.isFailure) Toast.makeText(this, tr("Не вдалося видалити книги", "Could not delete the books"), Toast.LENGTH_LONG).show()
                        refreshBooks()
                    }
                }
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
    }

    // --- Model & Import Workers ---

    private fun checkNarrationStartup() {
        if (!hasWindowFocus() || isFinishing || isDestroyed) return
        if (prefs.firstLaunchNarrationChoiceHandled) {
            GitHubUpdater.checkInBackground(this, prefs)
        } else if (narrationSetupNeeded && ModelDownloadService.status?.isModel != true) {
            showNarrationChoice()
        }
    }

    private fun showNarrationChoice() {
        if (narrationChoiceDialog != null) return
        fun rememberChoice() {
            prefs.firstLaunchNarrationChoiceHandled = true
        }
        narrationChoiceDialog = UiTheme.showIconMenuDialog(
            this,
            prefs.theme,
            tr("Як озвучувати книги?", "How would you like to listen?"),
            listOf(
                IconMenuItem(
                    R.drawable.ic_headphones,
                    tr("Озвучення на пристрої", "On-device narration"),
                    tr("Оберіть голос і завантажте модель.", "Choose a voice and download its model."),
                ) {
                    rememberChoice()
                    openModelSelector(isFirstLaunch = true)
                },
                IconMenuItem(
                    R.drawable.ic_link,
                    tr("Підключитися до сервера", "Connect to a server"),
                    tr("Введіть HTTPS-адресу свого сервера.", "Enter your server’s HTTPS address."),
                ) {
                    rememberChoice()
                    ReaderServerDialog(this, prefs.theme).show {
                        if (!isFinishing && !isDestroyed) checkModelStatus()
                    }
                },
            ),
            cancelLabel = tr("Не зараз", "Not now"),
        ).apply {
            setOnDismissListener {
                narrationChoiceDialog = null
                if (!isChangingConfigurations && !isDestroyed && !isFinishing) {
                    rememberChoice()
                    checkNarrationStartup()
                }
            }
        }
    }

    private fun openModelSelector(isFirstLaunch: Boolean) {
        ModelSelectorDialog.show(
            activity = this,
            prefs = prefs,
            isFirstLaunch = isFirstLaunch,
            onLiteRtSelected = {
                if (LiteRtBundle.isInstalled(this)) {
                    if (prefs.selectedTtsModelId == TtsModelId.SUPERTONIC_3) {
                        prefs.selectedTtsModelId = TtsModelId.HOLOS_FP32
                    }
                    prefs.onnxAccelerator = HolosEngineHolder.EP_LITERT
                    HolosEngineHolder.resetEngine()
                    modelBanner.visibility = View.GONE
                    Toast.makeText(
                        this,
                        AppStrings.t(this, "Активна модель: HolosTTS GPU (LiteRT)", "Active model: HolosTTS GPU (LiteRT)"),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    downloadLiteRtFromLibrary()
                }
            },
        ) { chosenId ->
            if (HolosModelManager.isModelReady(this, chosenId)) {
                prefs.selectedTtsModelId = chosenId
                if (prefs.onnxAccelerator == HolosEngineHolder.EP_LITERT) {
                    prefs.onnxAccelerator = HolosEngineHolder.EP_AUTO
                }
                HolosEngineHolder.resetEngine()
                modelBanner.visibility = View.GONE
                val spec = TtsModelCatalog.byId(chosenId)
                Toast.makeText(
                    this,
                    AppStrings.t(this, "Активна модель: ${spec.displayName(false)}", "Active model: ${spec.displayName(true)}"),
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                modelBanner.visibility = View.VISIBLE
                downloadModelBtn.visibility = View.VISIBLE
                downloadModel(chosenId)
            }
        }
    }

    private fun downloadLiteRtFromLibrary() {
        val p = UiTheme.palette(prefs.theme)
        val statusView = TextView(this).apply {
            text = AppStrings.t(this@LibraryActivity, "Підключення до Hugging Face…", "Connecting to Hugging Face…")
            textSize = 14f
            setTextColor(p.primaryText)
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (16 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, padV)
        }
        val dlg = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(AppStrings.t(this, "Завантаження HolosTTS GPU (LiteRT)", "Downloading HolosTTS GPU (LiteRT)"))
                .setView(statusView)
                .setCancelable(false),
            prefs.theme,
        )
        val appCtx = applicationContext
        worker.execute {
            val res = runCatching {
                LiteRtBundle.downloadPinnedBundle(appCtx) { idx, total, name ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            statusView.text = AppStrings.t(
                                this@LibraryActivity,
                                "Завантаження ($idx/$total): $name…",
                                "Downloading ($idx/$total): $name…",
                            )
                        }
                    }
                }
            }
            runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (res.isSuccess) {
                    if (prefs.selectedTtsModelId == TtsModelId.SUPERTONIC_3) {
                        prefs.selectedTtsModelId = TtsModelId.HOLOS_FP32
                    }
                    prefs.onnxAccelerator = HolosEngineHolder.EP_LITERT
                    prefs.accelProbeReportJson = null
                    prefs.firstLaunchNarrationChoiceHandled = true
                    HolosEngineHolder.resetEngine()
                    modelBanner.visibility = View.GONE
                    Toast.makeText(
                        this,
                        AppStrings.t(this, "HolosTTS GPU (LiteRT) готовий до роботи!", "HolosTTS GPU (LiteRT) is ready!"),
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        AppStrings.t(this, "Помилка завантаження LiteRT: ${res.exceptionOrNull()?.message}", "LiteRT download failed: ${res.exceptionOrNull()?.message}"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun checkModelStatus() {
        worker.execute {
            try {
                val ready = HolosModelManager.hasAnyModelReady(this) || (LiteRtRuntime.available && LiteRtBundle.isInstalled(this))
                runOnUiThread {
                    if (isFinishing || isDestroyed || ModelDownloadService.status?.isModel == true) return@runOnUiThread
                    val server = ReaderServerSettings(this)
                    narrationSetupNeeded = !ready && server.forNarration() == null
                    if (ready || server.configured() != null) {
                        prefs.firstLaunchNarrationChoiceHandled = true
                    }
                    modelBanner.visibility = if (narrationSetupNeeded) View.VISIBLE else View.GONE
                    if (narrationSetupNeeded) {
                        modelStatusTv.text = tr("Щоб слухати книги, налаштуйте озвучення.", "Set up narration to listen to your books.")
                        downloadModelBtn.text = tr("Налаштувати озвучення", "Set up narration")
                    }
                    checkNarrationStartup()
                }
                if (ready && ReaderServerSettings(this).forNarration() == null) {
                    HolosEngineHolder.getStressifier(this)
                }
            } catch (e: Exception) {
                runOnUiThread { modelStatusTv.text = tr("Помилка: ${e.message}", "Error: ${e.message}") }
            }
        }
    }

    private fun downloadModel(modelId: TtsModelId) {
        if (ModelDownloadService.startModel(this, modelId) == DownloadRequestResult.STARTED) {
            prefs.selectedTtsModelId = modelId
        }
    }

    private fun openFromGoogleDrive() {
        val gdrivePkg = "com.google.android.apps.docs"
        val epubMimes = com.holos.reader.epub.BookImportRegistry.PICKER_MIME_TYPES

        // Tier 1: Direct picker inside the installed Google Drive app
        val directPicker = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, epubMimes)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            setPackage(gdrivePkg)
        }
        if (directPicker.resolveActivity(packageManager) != null) {
            try {
                startActivityForResult(directPicker, REQ_PICK_FILE)
                return
            } catch (_: Exception) {
                // Fall through to SAF / Drive app launch
            }
        }

        // Tier 2: System SAF file picker pre-pointed at Google Drive storage root
        val safDriveIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, epubMimes)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    Uri.parse("content://com.google.android.apps.docs.storage/root"),
                )
            }
        }
        if (safDriveIntent.resolveActivity(packageManager) != null) {
            try {
                startActivityForResult(safDriveIntent, REQ_PICK_FILE)
                return
            } catch (_: Exception) {
                // Fall through to launching Drive app directly
            }
        }

        // Tier 3: Launch the installed Google Drive app so the user can tap "Open with / Send a copy -> HolosReader"
        val launchDrive = packageManager.getLaunchIntentForPackage(gdrivePkg)
        if (launchDrive != null) {
            Toast.makeText(
                this,
                AppStrings.t(
                    this,
                    tr("Оберіть .epub у Google Drive → «Надіслати копію» або «Відкрити за допомогою» → HolosReader", "Pick an .epub in Google Drive → Share / Open with → HolosReader"),
                    "Pick an .epub in Google Drive → Share / Open with → HolosReader",
                ),
                Toast.LENGTH_LONG,
            ).show()
            startActivity(launchDrive)
        } else {
            Toast.makeText(
                this,
                AppStrings.t(this, "Додаток Google Drive не встановлено", "Google Drive app is not installed"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    @Deprecated("Zero-AndroidX compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) {
            if (requestCode == REQ_RELINK_EPUB) pendingRelinkBookId = null
            if (requestCode == REQ_EXPORT_BACKUP) pendingBackupExport.consumeOnResult(resultOk = false)
            return
        }
        when (requestCode) {
            REQ_RELINK_EPUB -> {
                val uri = data.data
                val bookId = pendingRelinkBookId
                pendingRelinkBookId = null
                if (uri != null && bookId != null) {
                    autoOpenedOnce = true
                    confirmRelink(bookId, uri)
                }
            }
            REQ_PICK_FILE -> {
                val clip = data.clipData
                if (clip != null && clip.itemCount > 1) {
                    val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it)?.uri }
                    importMultipleUris(uris)
                } else {
                    val single = data.data ?: clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                    if (single != null) importSingleUri(single)
                }
            }
            REQ_PICK_DIR -> data.data?.let { importDirectoryUri(it) }
            REQ_EXPORT_BACKUP -> {
                val uri = data.data
                when (val result = pendingBackupExport.consumeOnResult(resultOk = uri != null)) {
                    is PendingBackupExportState.Result.Proceed -> if (uri != null) {
                        runPortableBackupExport(uri, result.includePublications)
                    }
                    PendingBackupExportState.Result.LostRequiresRetry -> {
                        if (uri != null) {
                            runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
                        }
                        Toast.makeText(
                            this,
                            tr(
                                "Параметри експорту втрачено. Відкрийте «Портативна резервна копія» і повторіть експорт.",
                                "Export options were lost. Open Portable Library Backup and restart the export.",
                            ),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    PendingBackupExportState.Result.Cancelled -> Unit
                }
            }
            REQ_IMPORT_BACKUP -> data.data?.let { uri ->
                inspectAndConfirmPortableRestore(uri)
            }
        }
    }

    private val pendingBackupExport = PendingBackupExportState()

    private fun showBackupRestoreDialog() {
        val p = UiTheme.palette(prefs.theme)
        val dp = resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()
        val includeEpubsCb = CheckBox(this).apply {
            text = tr("Додати оригінальні EPUB файли", "Include original EPUB files")
            setTextColor(p.primaryText)
            isChecked = false
        }
        val infoTv = TextView(this).apply {
            text = tr(
                "Експортує прогрес, закладки, нотатки, теги, активність та безпечні налаштування (schema v${PortableLibraryBackup.SCHEMA_VERSION}).\nНе включає: авторський глосарій (псевдоніми й факти), картки словника та історію повторень, токени сервера, власні голоси, аудіокеш та ONNX-моделі.",
                "Exports progress, bookmarks, annotations, tags, activity, and safe preferences (schema v${PortableLibraryBackup.SCHEMA_VERSION}).\nNot included: authored glossary entries/aliases/facts, vocabulary cards and review history, server credentials/tokens, custom voice embeddings, offline audio cache, ONNX models.",
            )
            textSize = 13f
            setTextColor(p.secondaryText)
            setPadding(0, 0, 0, d(10))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(20), d(12), d(20), d(4))
            addView(infoTv)
            addView(includeEpubsCb)
        }
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Портативна резервна копія", "Portable Library Backup"))
            .setView(box)
            .setPositiveButton(tr("Експортувати", "Export Backup")) { _, _ ->
                pendingBackupExport.start(includeEpubsCb.isChecked)
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, "holos-library-backup.zip")
                }, REQ_EXPORT_BACKUP)
            }
            .setNeutralButton(tr("Відновити", "Restore")) { _, _ ->
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream"))
                }, REQ_IMPORT_BACKUP)
            }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .showThemed()
    }

    private fun runPortableBackupExport(uri: Uri, includePublications: Boolean) {
        Thread({
            try {
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Cannot open backup output")
                val m = out.use {
                    PortableLibraryBackup.exportArchive(db.createBackupStore(prefs), it, includePublications)
                }
                runOnUiThread {
                    Toast.makeText(
                        this,
                        PendingBackupExportState.formatExportSummary(
                            bookCount = m.bookCount,
                            epubCount = m.publications.size,
                            annotationCount = m.annotationCount,
                            english = AppStrings.isEnglish(this),
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } catch (e: Throwable) {
                if (e is Error && e !is OutOfMemoryError) throw e
                runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
                runOnUiThread {
                    Toast.makeText(this, tr("Помилка: ${e.message}", "Backup failed: ${e.message}"), Toast.LENGTH_LONG).show()
                }
            }
        }, "HolosBackupExport").start()
    }

    private fun inspectAndConfirmPortableRestore(uri: Uri) {
        Thread({
            val tmp = File(cacheDir, "portable-restore-${System.currentTimeMillis()}.zip")
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open backup file")
                input.use { src -> FileOutputStream(tmp).use { dst -> src.copyTo(dst) } }
                val preview = PortableLibraryBackup.inspectArchive(tmp)
                runOnUiThread {
                    if (isFinishing || isDestroyed) { tmp.delete(); return@runOnUiThread }
                    showRestorePreviewDialog(tmp, preview)
                }
            } catch (e: Throwable) {
                if (e is Error && e !is OutOfMemoryError) throw e
                tmp.delete()
                runOnUiThread {
                    Toast.makeText(this, tr("Недійсний архів: ${e.message}", "Invalid backup: ${e.message}"), Toast.LENGTH_LONG).show()
                }
            }
        }, "HolosBackupInspect").start()
    }

    private fun showRestorePreviewDialog(tmp: File, preview: BackupPreview) {
        val m = preview.manifest
        val msg = tr(
            "Схема v${m.schemaVersion} (${m.createdAt})\nКниг: ${m.bookCount} (EPUB: ${m.publications.size}) · Закладок: ${m.bookmarkCount} · Нотаток: ${m.annotationCount}\nДнів активності: ${m.activityDayCount} · Налаштувань: ${preview.preferenceKeyCount}\nНе входить до архіву: глосарій (псевдоніми й факти) та картки словника з історією повторень.",
            "Schema v${m.schemaVersion} (${m.createdAt})\nBooks: ${m.bookCount} (EPUBs: ${m.publications.size}) · Bookmarks: ${m.bookmarkCount} · Annotations: ${m.annotationCount}\nActivity days: ${m.activityDayCount} · Preferences: ${preview.preferenceKeyCount}\nNot included in archive: authored glossary aliases/facts and vocabulary cards/review history.",
        )
        val legacyNoteWarning = if (m.schemaVersion == 1 && m.annotationCount > 0) tr(
            "\n\nАрхіви v1 не містять прив’язок нотаток до синхронізації. Відновлені нотатки збережуться окремо й можуть з’явитися поруч із синхронізованими копіями.",
            "\n\nVersion 1 backups do not store note sync links. Restored notes stay separate and may appear alongside synced copies.",
        ) else ""
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Попередній перегляд відновлення", "Restore Backup Preview"))
            .setMessage(msg + legacyNoteWarning)
            .setPositiveButton(tr("Об'єднати", "Merge")) { _, _ -> executePortableRestore(tmp, RestoreMode.MERGE) }
            .setNeutralButton(tr("Замінити", "Replace")) { _, _ -> executePortableRestore(tmp, RestoreMode.REPLACE) }
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> tmp.delete() }
            .setOnCancelListener { tmp.delete() }
            .showThemed()
    }

    private fun executePortableRestore(tmp: File, mode: RestoreMode) {
        val cancelled = AtomicBoolean(false)
        val dlg = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Відновлення…", "Restoring…"))
            .setMessage(tr("Транзакційне відновлення бібліотеки…", "Running transactional restore…"))
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .create()
        dlg.show()
        Thread({
            try {
                val report = PortableLibraryBackup.restoreArchive(
                    store = db.createBackupStore(prefs),
                    archiveFile = tmp,
                    mode = mode,
                    restorePreferences = true,
                    isCancelled = { cancelled.get() },
                )
                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    applyTheme()
                    refreshBooks()
                    val summary = tr(
                        "Готово (${report.mode}): книг +${report.booksCreated}/${report.booksMerged}, нотаток +${report.annotationsAdded}, оновлено ${report.annotationsUpdatedFromBackup}, збережено новіші локальні ${report.annotationsKeptLocalNewer}, конфлікти ${report.annotationsConflictPreserved}",
                        "Done (${report.mode}): books +${report.booksCreated}/${report.booksMerged} merged, annotations +${report.annotationsAdded}, updated ${report.annotationsUpdatedFromBackup}, kept newer local ${report.annotationsKeptLocalNewer}, conflicts preserved ${report.annotationsConflictPreserved}",
                    )
                    val annotationDetails = buildString {
                        if (report.unlinkedAnnotationsRestored > 0) append(
                            tr(
                                "\n\nВідновлено без прив’язки до синхронізації: ${report.unlinkedAnnotationsRestored}. Якщо після синхронізації з’являться дублікати, порівняйте їх у «Виділеннях та нотатках». Лише за потреби видаліть зайву копію з позначкою «Без прив’язки».",
                                "\n\nRestored without a sync link: ${report.unlinkedAnnotationsRestored}. If sync shows duplicates, compare them in Highlights & notes. Remove the copy marked “Unlinked” only if you no longer need it.",
                            ),
                        )
                        if (report.annotationsSkippedSyncDeleted > 0) append(
                            tr(
                                "\n\nНе відновлено нотаток, уже видалених синхронізацією: ${report.annotationsSkippedSyncDeleted}.",
                                "\n\nNot restored because sync already deleted them: ${report.annotationsSkippedSyncDeleted}.",
                            ),
                        )
                    }
                    UiTheme.dialogBuilder(this, prefs.theme)
                        .setTitle(tr("Результат відновлення", "Restore Summary"))
                        .setMessage(summary + annotationDetails)
                        .setPositiveButton("OK", null)
                        .showThemed()
                }
            } catch (_: BackupCancelledException) {
                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    Toast.makeText(this, tr("Відновлення скасовано; бібліотеку збережено", "Restore cancelled; prior library intact"), Toast.LENGTH_LONG).show()
                }
            } catch (e: Throwable) {
                if (e is Error && e !is OutOfMemoryError) throw e
                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    Toast.makeText(this, tr("Помилка відновлення: ${e.message}", "Restore failed (rolled back): ${e.message}"), Toast.LENGTH_LONG).show()
                }
            } finally {
                tmp.delete()
            }
        }, "HolosBackupRestore").start()
    }

    private fun showTxtRelinkEncodingDialog(retry: LibraryImportSession.TxtRelinkEncodingRetry) {
        val options = com.holos.reader.epub.TxtImporter.PREVIEW_CHARSET_OPTIONS.filter { it.charsetName != null }
        val en = AppStrings.isEnglish(this)
        val labels = options.map { it.label(en) }.toTypedArray()
        importErrorDialog = UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Оберіть кодування TXT для перевірки", "Select TXT encoding to verify"))
            .setItems(labels) { _, which ->
                val chosen = options.getOrNull(which)?.charsetName ?: return@setItems
                if (!importSession.relink(retry.bookId, retry.uri, charsetOverride = chosen)) {
                    showImportBusy()
                }
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
    }

    private fun confirmRelink(bookId: String, uri: Uri) {
        val book = db.getBook(bookId) ?: return
        if (!book.contentSha256.isNullOrBlank()) {
            if (!importSession.relink(bookId, uri)) showImportBusy()
            return
        }
        UiTheme.dialogBuilder(this, prefs.theme)
            .setTitle(tr("Підтвердьте оригінальний EPUB", "Confirm the original EPUB"))
            .setMessage(tr(
                "Для «${book.title}» немає контрольної суми. Читалка порівняє шляхи та порядок розділів. " +
                    "Навіть якщо вони збігаються, текст може відрізнятися, а закладки й позиція можуть вказувати на інші уривки. " +
                    "Продовжуйте, лише якщо впевнені, що вибрали оригінальний файл.",
                "There is no saved checksum for “${book.title}”. The reader will compare chapter paths and their order. " +
                    "Even if those match, the text may differ and bookmarks and reading position may point to different passages. " +
                    "Continue only if you are sure you selected the original file.",
            ))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Використати цей EPUB", "Use this EPUB")) { _, _ ->
                if (!importSession.relink(bookId, uri, confirmedLegacy = true)) showImportBusy()
            }
            .showThemed()
    }

    private fun importMultipleUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        autoOpenedOnce = true
        if (!importSession.importUris(uris)) showImportBusy()
    }

    private fun importSingleUri(uri: Uri) = importMultipleUris(listOf(uri))

    private fun importDirectoryUri(treeUri: Uri) {
        autoOpenedOnce = true
        if (!importSession.importDirectory(treeUri)) showImportBusy()
    }

    private fun showImportBusy() {
        Toast.makeText(this, tr("Імпорт уже триває. Дочекайтеся завершення або скасуйте його.", "An import is already running. Wait for it to finish or cancel it."), Toast.LENGTH_LONG).show()
    }

    private fun renderImportState(state: LibraryImportSession.State) {
        if (isFinishing || isDestroyed) return
        if (state.running) { importErrorDialog?.dismiss(); importErrorDialog = null }
        importBar.visibility = if (state.running) View.VISIBLE else View.GONE
        cancelImport.isEnabled = !state.cancelling
        val progress = state.progress
        importStatus.text = if (state.cancelling) {
            tr("Скасування… Уже додані книги збережено.", "Cancelling… Books already added are safe.")
        } else {
            val count = progress.total?.let { "${progress.completed} / $it" } ?: "${progress.completed}"
            tr("Імпорт: $count", "Importing: $count") + progress.name?.take(180)?.let { "\n$it" }.orEmpty()
        }
        importStatus.contentDescription = if (state.cancelling) importStatus.text else
            tr("Імпортовано: ${progress.completed}", "Imported: ${progress.completed}") + progress.name?.let { ". $it" }.orEmpty()
        if (state.running) return
        val outcome = importSession.consumeOutcome()
        if (outcome == null) {
            importSession.articleDraft?.let(::showArticleReview)
            importSession.rtfDraft?.let(::showRtfImportPreview)
            importSession.txtDraft?.let(::showTxtPreview)
            return
        }
        externalOpenPending = false
        refreshBooks()
        when {
            outcome.txtRelinkEncodingRetry != null && !outcome.cancelled -> showTxtRelinkEncodingDialog(outcome.txtRelinkEncodingRetry)
            outcome.txtPreview != null && !outcome.cancelled -> showTxtPreview(outcome.txtPreview)
            outcome.article != null && !outcome.cancelled -> showArticleReview(importSession.reviewArticle(outcome.article))
            outcome.rtfPreview != null && !outcome.cancelled -> showRtfImportPreview(importSession.reviewRtf(outcome.rtfPreview))
            outcome.webError != null -> {
                importErrorDialog = UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(tr("Не вдалося завантажити сторінку", "Could not load the page"))
                    .setMessage(webErrorText(outcome.webError))
                    .setPositiveButton(tr("Спробувати ще раз", "Try again")) { _, _ -> if (!importSession.retry(outcome.attemptId)) showImportBusy() }
                    .setNegativeButton(tr("Закрити", "Close"), null)
                    .showThemed()
            }
            outcome.batch != null -> showBatchImportResult(outcome.batch)
            outcome.book != null && outcome.duplicate && !outcome.cancelled -> {
                Toast.makeText(this, tr("Цей текст уже є в бібліотеці.", "This text is already in your library."), Toast.LENGTH_LONG).show()
                openBook(outcome.book)
            }
            outcome.book != null && !outcome.cancelled -> openBook(outcome.book)
            outcome.book != null -> Toast.makeText(this, tr("Книгу вже додано до бібліотеки", "The book was already added to your library"), Toast.LENGTH_LONG).show()
            outcome.cancelled -> Toast.makeText(this, tr("Імпорт скасовано", "Import cancelled"), Toast.LENGTH_SHORT).show()
            outcome.error != null -> { importErrorDialog = UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(tr("Не вдалося імпортувати книгу", "Could not import the book"))
                .setMessage(tr("Перевірте файл і доступ до нього.\n\n", "Check the file and access to it.\n\n") + outcome.error)
                .setPositiveButton(tr("Спробувати ще раз", "Try again")) { _, _ -> if (!importSession.retry(outcome.attemptId)) showImportBusy() }
                .setNegativeButton(tr("Закрити", "Close"), null)
                .showThemed() }
        }
    }

    private fun showBatchImportResult(result: BookDatabase.BatchImportResult) {
        if (isFinishing || isDestroyed) return
        refreshBooks()
        val summary = (if (result.cancelled) tr("Імпорт скасовано. ", "Import cancelled. ") else "") + AppStrings.t(
            this,
            tr("Додано: ${result.added}. Відновлено: ${result.reattached}. Вже в бібліотеці: ${result.duplicates}. Помилок: ${result.failed}", "Added: ${result.added}. Relinked: ${result.reattached}. Already in library: ${result.duplicates}. Failed: ${result.failed}"),
            "Added: ${result.added}. Restored: ${result.reattached}. Already in library: ${result.duplicates}. Failed: ${result.failed}",
        )
        if (result.failed == 0) {
            Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
            return
        }
        val details = buildList {
            add(summary)
            add("")
            addAll(result.failureDetails)
            val omitted = result.failed - result.failureDetails.size
            if (omitted > 0) add(AppStrings.t(this@LibraryActivity, "І ще помилок: $omitted", "Additional failures: $omitted"))
        }.joinToString("\n")
        UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(this, prefs.theme)
                .setTitle(AppStrings.t(this, "Результат імпорту EPUB", "EPUB import results"))
                .setMessage(details)
                .setPositiveButton(android.R.string.ok, null),
            prefs.theme,
        )
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun openBook(book: BookRecord) {
        if (db.isDetached(book)) {
            val en = AppStrings.isEnglish(this)
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(this, prefs.theme)
                    .setTitle(book.title)
                    .setMessage(
                        if (en) "The local EPUB file is missing (e.g. after cloud restore). Locate the original EPUB to restore bookmarks and reading progress."
                        else "Локальний файл EPUB відсутній (наприклад, після відновлення з хмари). Вкажіть оригінальний EPUB, щоб зберегти закладки й прогрес."
                    )
                    .setPositiveButton(if (en) "Locate original EPUB" else "Знайти оригінальний EPUB") { _, _ ->
                        pendingRelinkBookId = book.id
                        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, com.holos.reader.epub.BookImportRegistry.PICKER_MIME_TYPES)
                        }
                        @Suppress("DEPRECATION")
                        startActivityForResult(pick, REQ_RELINK_EPUB)
                    }
                    .setNegativeButton(if (en) "Cancel" else "Скасувати", null),
                prefs.theme,
            )
            return
        }
        prefs.lastBookId = book.id
        val isAudiobook = com.holos.reader.audiobook.LocalAudiobookImporter.isAudiobookPackage(db.getBookFile(book))
        val targetCls = if (isAudiobook) LocalAudiobookActivity::class.java else ReaderActivity::class.java
        startActivity(Intent(this, targetCls).apply {
            putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
        })
    }

    companion object {
        private const val REQ_PICK_FILE = 1001
        private const val REQ_PICK_DIR = 1002
        private const val REQ_RELINK_EPUB = 1003
        private const val REQ_EXPORT_BACKUP = 1004
        private const val REQ_IMPORT_BACKUP = 1005
    }
}
