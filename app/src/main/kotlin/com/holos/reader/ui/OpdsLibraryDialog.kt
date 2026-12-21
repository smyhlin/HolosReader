package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.Html
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.opds.OpdsAuthDocument
import com.holos.reader.opds.isOpdsStaleEditionAcquisitionError
import com.holos.reader.opds.isSameOrigin
import com.holos.reader.opds.OpdsCredentialSaveException
import com.holos.reader.opds.sameOpdsLogin
import com.holos.reader.opds.OpdsCatalogStore
import com.holos.reader.opds.OpdsChecksumMismatchException
import com.holos.reader.opds.OpdsClient
import com.holos.reader.opds.OpdsEditionMismatchException
import com.holos.reader.opds.OpdsCoverLoader
import com.holos.reader.opds.OpdsEntry
import com.holos.reader.opds.OpdsFeed
import com.holos.reader.opds.OpdsHttpException
import com.holos.reader.opds.OpdsLimitException
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.OpdsSavedCatalog
import com.holos.reader.opds.OpdsTask
import com.holos.reader.opds.OpdsUnsupportedEntry
import com.holos.reader.opds.OpdsUnsupportedReason
import com.holos.reader.opds.computeOpdsAcquisitionKey
import com.holos.reader.opds.OpdsGroupedItem
import com.holos.reader.opds.OpdsParsedVolume
import com.holos.reader.opds.countOpdsGroupedSeries
import com.holos.reader.opds.filterOpdsFeedPage
import com.holos.reader.opds.formatOpdsVolumeNumber
import com.holos.reader.opds.groupOpdsEntries
import com.holos.reader.opds.parseOpdsVolume
import com.holos.reader.opds.formatOpdsUpdatedDate
import com.holos.reader.opds.opdsVisibleListingCount
import com.holos.reader.opds.requireHttps
import com.holos.reader.opds.resolveHolosRefreshUrl
import com.holos.reader.opds.selectedHolosEditionDigest
import com.holos.reader.tts.ReaderTheme
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import javax.net.ssl.SSLException

private typealias Page = OpdsRetainedPage

internal data class OpdsRetainedPage(
    val url: URI,
    val feed: OpdsFeed,
    val reload: (OpdsClient, OpdsRequest) -> OpdsFeed,
    var filter: String = "",
    var index: Int = 0,
    var offset: Int = 0,
    val isSearch: Boolean = false,
    val isSeriesView: Boolean = false,
    var groupSeries: Boolean = true,
    val seriesGroupTitle: String? = null,
    val isCompleteSeries: Boolean = true,
)

/**
 * R375: In-process non-configuration OPDS session retained across Activity recreation (e.g. rotation).
 * Keeps navigation history, filter, scroll offsets, in-memory credentials (never persisted to Bundle),
 * and in-flight download handles alive across config changes, while explicit close cancels everything.
 */
internal data class OpdsDownloadOutcome(
    val acquisition: String,
    val client: OpdsClient,
    val entry: OpdsEntry,
    val originatingPage: OpdsRetainedPage?,
    val result: Result<BookDatabase.ImportedBook>,
)

/**
 * R427: Resolve a verified same-origin fresh catalog start URL when an OPDS pagination link
 * returns HTTP 410 (expired snapshot revision after server restart or TTL expiry).
 */
internal fun resolveExpiredOpdsStartUrl(
    clientOrigin: URI,
    feedStart: URI?,
    catalogUrl: String?,
    expiredPage: URI? = null,
    confirmedHolosCatalog: Boolean = false,
): URI? {
    val candidates = buildList {
        if (feedStart != null) add(feedStart)
        if (!catalogUrl.isNullOrBlank()) {
            val raw = runCatching { URI(catalogUrl.trim()) }.getOrNull()
            if (raw != null) {
                val resolved = if (confirmedHolosCatalog && raw.rawQuery != null) {
                    val kept = raw.rawQuery.split('&').filter { part ->
                        val k = part.substringBefore('=')
                        k != "rev" && k != "page" && k != "page_size"
                    }.joinToString("&").ifEmpty { null }
                    URI(raw.scheme, raw.rawUserInfo, raw.host, raw.port, raw.rawPath, kept, raw.rawFragment)
                } else raw
                add(resolved)
            }
        }
    }
    return candidates.firstOrNull { candidate ->
        candidate.host != null && candidate.rawUserInfo == null && candidate.rawFragment == null &&
            isSameOrigin(clientOrigin, candidate) &&
            (expiredPage == null || (candidate != expiredPage &&
                candidate.rawQuery?.split('&')?.none { it.substringBefore('=') == "rev" } != false)) &&
            (!confirmedHolosCatalog || candidate.rawQuery?.split('&')?.none { it.substringBefore('=') == "rev" } != false)
    }
}

internal class OpdsRetainedSession {
    var showingCatalogs: Boolean = false
    var activeCatalog: OpdsSavedCatalog? = null
    var activeClient: OpdsClient? = null
    var currentUsername: String = ""
    var coverRefreshEpoch: Long = 0L
    var undatedCoverRefreshToken: String? = null
    val history: ArrayDeque<OpdsRetainedPage> = ArrayDeque()
    val downloadRequests: ConcurrentHashMap<String, OpdsRequest> = ConcurrentHashMap()
    val pendingFailures: LinkedHashMap<String, OpdsDownloadOutcome> = LinkedHashMap()
    val generation = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile var closed: Boolean = false

    fun advanceUndatedCoverRefreshToken(): String {
        val nextEpoch = ++coverRefreshEpoch
        val token = "r$nextEpoch-${java.util.UUID.randomUUID()}"
        undatedCoverRefreshToken = token
        return token
    }

    private val outcomeLock = Any()
    private val pendingOutcomes = ArrayDeque<OpdsDownloadOutcome>()
    private var downloadOutcomeAvailableListener: (() -> Unit)? = null

    fun isRestorable(): Boolean = !closed && (showingCatalogs || (activeClient != null && history.isNotEmpty()))

    /**
     * R428 / R449: Enqueue a terminal OPDS download outcome and keep it buffered until the
     * currently attached UI actually consumes it on the main thread via [drainPendingOutcomes].
     * This prevents outcomes dispatched right before a config-change detach from being dropped.
     */
    fun deliverDownloadOutcome(sessionGen: Long, outcome: OpdsDownloadOutcome) {
        val notify = synchronized(outcomeLock) {
            if (closed || generation.get() != sessionGen) return
            pendingOutcomes.addLast(outcome)
            downloadOutcomeAvailableListener
        }
        notify?.invoke()
    }

    fun attachDownloadOutcomeListener(onPendingAvailable: () -> Unit) {
        val hasPending = synchronized(outcomeLock) {
            if (closed) return
            downloadOutcomeAvailableListener = onPendingAvailable
            pendingOutcomes.isNotEmpty()
        }
        if (hasPending) {
            onPendingAvailable()
        }
    }

    fun drainPendingOutcomes(sessionGen: Long): List<OpdsDownloadOutcome> {
        return synchronized(outcomeLock) {
            if (closed || generation.get() != sessionGen || pendingOutcomes.isEmpty()) {
                emptyList()
            } else {
                val drained = pendingOutcomes.toList()
                pendingOutcomes.clear()
                drained
            }
        }
    }

    fun detachDownloadOutcomeListener() {
        synchronized(outcomeLock) {
            downloadOutcomeAvailableListener = null
        }
    }

    fun cancelAndClear() {
        closed = true
        generation.incrementAndGet()
        synchronized(outcomeLock) {
            downloadOutcomeAvailableListener = null
            pendingOutcomes.clear()
        }
        downloadRequests.values.forEach { it.cancel() }
        downloadRequests.clear()
        pendingFailures.clear()
        history.clear()
        activeClient = null
        activeCatalog = null
        currentUsername = ""
        showingCatalogs = false
    }
}

internal class OpdsLibraryDialog(
    private val activity: Activity,
    private val theme: ReaderTheme,
    private val worker: ExecutorService,
    private val importEpub: (InputStream, String) -> BookDatabase.ImportedBook,
    private val refreshLibrary: () -> Unit,
    private val listLibraryBooks: () -> List<BookRecord> = { emptyList() },
    private val openLibraryBook: ((BookRecord) -> Unit)? = null,
    private val isBookAvailable: (BookRecord) -> Boolean = { true },
    private val retainedSession: OpdsRetainedSession = OpdsRetainedSession(),
) {
    private val store = OpdsCatalogStore(activity.getSharedPreferences(OpdsCatalogStore.PREFS_NAME, Context.MODE_PRIVATE))
    private val coverLoader = OpdsCoverLoader(activity)
    private val palette = UiTheme.palette(theme)

    private var browserDialog: Dialog? = null
    private var subDialog: AlertDialog? = null
    private var activeRequest: OpdsRequest? = null
    private var activeJob: Future<*>? = null
    private val downloadRequests: ConcurrentHashMap<String, OpdsRequest> get() = retainedSession.downloadRequests
    private var closed = false

    private var showingCatalogs: Boolean
        get() = retainedSession.showingCatalogs
        set(value) { retainedSession.showingCatalogs = value }
    private var activeCatalog: OpdsSavedCatalog?
        get() = retainedSession.activeCatalog
        set(value) { retainedSession.activeCatalog = value }
    private var activeClient: OpdsClient?
        get() = retainedSession.activeClient
        set(value) { retainedSession.activeClient = value }
    private var currentUsername: String
        get() = retainedSession.currentUsername
        set(value) { retainedSession.currentUsername = value }
    private var libraryBooksCache: List<BookRecord> = emptyList()
    private var invalidateVisibleRows: (() -> Unit)? = null

    private val history: ArrayDeque<OpdsRetainedPage> get() = retainedSession.history

    // Persistent root container inside the full-screen browser Dialog
    private var rootContainer: FrameLayout? = null

    init {
        val attachedGen = retainedSession.generation.get()
        retainedSession.attachDownloadOutcomeListener {
            activity.runOnUiThread {
                if (!available()) return@runOnUiThread
                for (outcome in retainedSession.drainPendingOutcomes(attachedGen)) {
                    handleDownloadOutcomeOnUi(outcome)
                }
            }
        }
    }

    /** Detaches UI views on configuration change without cancelling in-flight downloads or history. */
    fun detachForConfigChange(): OpdsRetainedSession? {
        closed = true
        retainedSession.detachDownloadOutcomeListener()
        coverLoader.shutdown()
        subDialog?.dismiss()
        subDialog = null
        browserDialog?.dismiss()
        browserDialog = null
        rootContainer = null
        invalidateVisibleRows = null
        return retainedSession.takeIf { it.isRestorable() }
    }

    /** Restores a previously retained in-process OPDS session after Activity recreation. */
    fun restoreFromRetained() {
        if (!available() || !retainedSession.isRestorable()) return
        refreshLibraryCacheAsync()
        val client = activeClient
        val currentPage = history.lastOrNull()
        if (!showingCatalogs && client != null && currentPage != null) {
            renderFeedScreen(client, currentPage)
        } else {
            renderCatalogManagerScreen()
        }
    }

    /** Called by the library when its Activity is finishing or the user explicitly closes OPDS. */
    fun close() {
        closed = true
        activeRequest?.cancel()
        activeJob?.cancel(true)
        retainedSession.cancelAndClear()
        coverLoader.shutdown()
        subDialog?.dismiss()
        subDialog = null
        browserDialog?.dismiss()
        browserDialog = null
        rootContainer = null
        invalidateVisibleRows = null
    }

    private fun available() = !closed && !activity.isFinishing && !activity.isDestroyed
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

    private fun dialogBuilder(title: String): AlertDialog.Builder =
        UiTheme.dialogBuilder(activity, theme).setTitle(title)

    private fun AlertDialog.Builder.showSubDialog(): AlertDialog {
        subDialog?.dismiss()
        return UiTheme.showThemedDialog(this, theme).also { subDialog = it }
    }

    private fun ensureBrowserDialog(): FrameLayout {
        rootContainer?.let { existing ->
            if (browserDialog?.isShowing == true) return existing
        }
        val container = FrameLayout(activity).apply {
            setBackgroundColor(palette.canvasBg)
            fitsSystemWindows = true
        }
        val dialog = object : Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar) {
            @Deprecated("Deprecated in Java")
            override fun onBackPressed() {
                handleBackNavigation()
            }
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(container)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(palette.canvasBg))
            @Suppress("DEPRECATION")
            statusBarColor = palette.sheetBg
            @Suppress("DEPRECATION")
            navigationBarColor = palette.canvasBg
        }
        dialog.setOnDismissListener {
            if (browserDialog === dialog && !closed) close()
        }
        dialog.show()
        browserDialog = dialog
        rootContainer = container
        return container
    }

    private fun setScreenContent(view: View) {
        if (!available()) return
        val container = ensureBrowserDialog()
        container.removeAllViews()
        container.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun handleBackNavigation() {
        if (!available()) return
        if (activeRequest != null) {
            cancelActiveLoad()
            return
        }
        if (showingCatalogs) {
            val page = history.lastOrNull()
            val client = activeClient
            if (page != null && client != null) renderFeedScreen(client, page)
            else browserDialog?.dismiss()
            return
        }
        if (history.size > 1) {
            history.removeLast()
            val prev = history.last()
            val client = activeClient
            if (client != null) {
                renderFeedScreen(client, prev)
                return
            }
        }
        if (history.size == 1 && activeClient != null) {
            history.clear()
            activeClient = null
            renderCatalogManagerScreen()
            return
        }
        browserDialog?.dismiss()
    }

    fun show() {
        if (!available()) return
        history.clear()
        refreshLibraryCacheAsync()
        renderCatalogManagerScreen()
    }

    private fun refreshLibraryCacheAsync(onReady: (() -> Unit)? = null) {
        try {
            worker.execute {
                val books = runCatching { listLibraryBooks() }.getOrDefault(emptyList())
                activity.runOnUiThread {
                    if (!available()) return@runOnUiThread
                    libraryBooksCache = books
                    invalidateVisibleRows?.invoke()
                    onReady?.invoke()
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    // =========================================================================
    // 1. Saved Catalogs Manager Screen
    // =========================================================================

    private fun renderCatalogManagerScreen() {
        if (!available()) return
        showingCatalogs = true
        invalidateVisibleRows = null
        val catalogs = store.listCatalogs()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.canvasBg)
        }

        // Top bar
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.sheetBg)
            setPadding(dp(8), dp(8), dp(12), dp(8))
            minimumHeight = dp(56)
        }
        val canReturnToFeed = history.isNotEmpty() && activeClient != null
        val navigationIcon = if (canReturnToFeed) R.drawable.ic_chevron_left else R.drawable.ic_close
        val navigationLabel = if (canReturnToFeed) tr("Назад до каталогу", "Back to catalog") else tr("Закрити", "Close")
        topBar.addView(iconButton(navigationIcon, navigationLabel, ::handleBackNavigation))
        topBar.addView(TextView(activity).apply {
            text = tr("Каталоги OPDS", "OPDS catalogs")
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.primaryText)
            setPadding(dp(8), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(pillButton(
            text = "+ " + tr("Додати", "Add"),
            bgColor = palette.accentBlue,
            fgColor = Color.WHITE,
        ) {
            showCatalogFormDialog(editing = null)
        })
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(dividerView())

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
        }
        val listWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        if (catalogs.isEmpty()) {
            val emptyBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(20), dp(48), dp(20), dp(24))
            }
            emptyBox.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_book)
                setColorFilter(palette.accentBlue)
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { bottomMargin = dp(16) })
            emptyBox.addView(TextView(activity).apply {
                text = tr("Немає збережених каталогів", "No saved catalogs yet")
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.primaryText)
                gravity = Gravity.CENTER
            })
            emptyBox.addView(TextView(activity).apply {
                text = tr(
                    "Додайте публічний або приватний HTTPS-каталог OPDS 1.2 / 2.0. За бажанням логін і пароль можна зберегти зашифровано на пристрої.",
                    "Add a public or private OPDS 1.2 / 2.0 HTTPS catalog. Optionally save your login and password encrypted on this device.",
                )
                textSize = 14f
                setTextColor(palette.secondaryText)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(20))
            })
            emptyBox.addView(pillButton(
                text = tr("Додати каталог OPDS", "Add OPDS catalog"),
                bgColor = palette.accentBlue,
                fgColor = Color.WHITE,
                horizontalPadDp = 20,
                verticalPadDp = 12,
            ) {
                showCatalogFormDialog(editing = null)
            })
            listWrap.addView(emptyBox)
        } else {
            listWrap.addView(TextView(activity).apply {
                text = tr(
                    "Натисніть на каталог, щоб відкрити. Підтримуються OPDS 1.2 та OPDS 2.0.",
                    "Tap a catalog to open it. Supports OPDS 1.2 and OPDS 2.0.",
                )
                textSize = 13f
                setTextColor(palette.secondaryText)
                setPadding(dp(4), 0, dp(4), dp(12))
            })

            catalogs.forEach { cat ->
                listWrap.addView(
                    buildCatalogCard(cat),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(10)
                    },
                )
            }
        }

        scroll.addView(listWrap)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setScreenContent(root)
    }

    private fun buildCatalogCard(catalog: OpdsSavedCatalog): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, 12, strokeColor = palette.divider)
            setPadding(dp(14), dp(12), dp(8), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { openSavedCatalog(catalog) }
        }

        val iconWrap = FrameLayout(activity).apply {
            background = roundedRect(palette.activeCardBg, 10)
        }
        iconWrap.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_book)
            setColorFilter(palette.accentBlue)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        card.addView(iconWrap, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })

        val info = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        info.addView(TextView(activity).apply {
            text = catalog.name
            textSize = 15.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.primaryText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        info.addView(TextView(activity).apply {
            text = catalog.url
            textSize = 12.5f
            setTextColor(palette.secondaryText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        })
        if (catalog.saveCredentials && catalog.username.isNotBlank()) {
            val authNote = if (catalog.hasSavedPassword) {
                tr("Зашифрований вхід: ${catalog.username}", "Saved encrypted login: ${catalog.username}")
            } else {
                tr("Користувач: ${catalog.username}", "Username: ${catalog.username}")
            }
            info.addView(TextView(activity).apply {
                text = authNote
                textSize = 11.5f
                setTextColor(palette.accentBlue)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }
        card.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        card.addView(iconButton(R.drawable.ic_settings, tr("Змінити каталог", "Edit catalog")) {
            showCatalogFormDialog(editing = catalog)
        })
        card.addView(iconButton(R.drawable.ic_delete, tr("Видалити каталог", "Delete catalog")) {
            confirmDeleteCatalog(catalog)
        })
        return card
    }

    private fun confirmDeleteCatalog(catalog: OpdsSavedCatalog) {
        dialogBuilder(tr("Видалити каталог?", "Delete catalog?"))
            .setMessage(
                tr(
                    "Видалити «${catalog.name}» та його збережені облікові дані з пристрою?",
                    "Remove \"${catalog.name}\" and any saved credentials from this device?",
                ),
            )
            .setPositiveButton(tr("Видалити", "Delete")) { _, _ ->
                store.deleteCatalog(catalog.id)
                resetCatalogSessionIfActive(catalog.id)
                renderCatalogManagerScreen()
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showSubDialog()
    }

    private fun resetCatalogSessionIfActive(catalogId: String) {
        if (activeCatalog?.id != catalogId) return
        activeCatalog = null
        activeClient = null
        currentUsername = ""
        history.clear()
        downloadRequests.values.forEach { it.cancel() }
        downloadRequests.clear()
    }

    private fun openSavedCatalog(catalog: OpdsSavedCatalog) {
        val uri = try {
            requireHttps(URI(catalog.url))
        } catch (_: Exception) {
            showCatalogFormDialog(editing = catalog)
            return
        }
        val username = if (catalog.saveCredentials) catalog.username else ""
        val password = if (catalog.saveCredentials) store.decryptPassword(catalog) else ""
        val client = try {
            OpdsClient(uri, username, password)
        } catch (_: IllegalArgumentException) {
            showCatalogFormDialog(editing = catalog)
            return
        }
        activeCatalog = catalog
        activeClient = client
        currentUsername = username
        store.markOpened(catalog.id)
        history.clear()
        loadFeedIntoBrowser(
            client = client,
            url = uri,
            pushToHistory = true,
            onBackOnError = { renderCatalogManagerScreen() },
        )
    }

    // =========================================================================
    // 2. Add / Edit Catalog Form Dialog
    // =========================================================================

    private fun showCatalogFormDialog(
        editing: OpdsSavedCatalog?,
        draftName: String = editing?.name.orEmpty(),
        draftUrl: String = editing?.url.orEmpty(),
        draftUser: String = editing?.username.orEmpty(),
        draftSaveCreds: Boolean = editing?.saveCredentials ?: false,
    ) {
        val nameInput = field(tr("Назва каталогу (необов’язково)", "Catalog name (optional)")).apply {
            setText(draftName)
        }
        val urlInput = field(tr("HTTPS-адреса OPDS", "OPDS HTTPS URL"), InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(draftUrl)
        }
        val userInput = field(tr("Ім’я користувача (необов’язково)", "Username (optional)")).apply {
            setText(draftUser)
        }
        val hasExistingSavedPwd = editing?.hasSavedPassword == true
        val passwordHint = if (hasExistingSavedPwd) {
            tr("Пароль (залиште порожнім, щоб зберегти поточний)", "Password (leave blank to keep saved)")
        } else {
            tr("Пароль (необов’язково)", "Password (optional)")
        }
        val passwordInput = field(passwordHint, InputType.TYPE_TEXT_VARIATION_PASSWORD)

        val rememberCreds = CheckBox(activity).apply {
            text = tr(
                "Запам’ятати логін і пароль (зашифровано на пристрої)",
                "Remember login & password (encrypted on device)",
            )
            setTextColor(palette.primaryText)
            minHeight = dp(48)
            isChecked = draftSaveCreds
        }

        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(10), pad, dp(4))
            if (hasExistingSavedPwd) {
                addView(TextView(activity).apply {
                    text = tr(
                        "Вимкніть запам’ятовування та збережіть зміни, щоб видалити збережений пароль.",
                        "Turn off Remember and save your changes to remove a saved password.",
                    )
                    setTextColor(palette.secondaryText)
                    textSize = 12.5f
                    setPadding(0, 0, 0, dp(10))
                })
            }
            listOf(nameInput, urlInput, userInput, passwordInput).forEach { input ->
                addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                })
            }
            addView(rememberCreds, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
        }

        val titleText = if (editing == null) {
            tr("Новий каталог OPDS", "Add OPDS catalog")
        } else {
            tr("Налаштування каталогу", "Edit catalog")
        }
        val dialog = dialogBuilder(titleText)
            .setView(ScrollView(activity).apply { addView(form) })
            .setPositiveButton(tr("Відкрити", "Open"), null)
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .apply {
                if (editing != null) {
                    setNeutralButton(tr("Зберегти", "Save"), null)
                }
            }
            .showSubDialog()

        fun validateAndPersist(): Triple<OpdsSavedCatalog, OpdsClient, URI>? {
            val address = try {
                requireHttps(URI(urlInput.text.toString().trim()))
            } catch (_: Exception) {
                urlInput.error = tr("Введіть HTTPS-адресу без пароля в URL", "Enter an HTTPS URL without embedded credentials")
                return null
            }
            val username = userInput.text.toString().trim()
            val typedPassword = passwordInput.text.toString()
            val saveCreds = rememberCreds.isChecked
            val effectivePassword = when {
                typedPassword.isNotEmpty() -> typedPassword
                editing != null && hasExistingSavedPwd && saveCreds &&
                    sameOpdsLogin(editing.url, editing.username, address.toASCIIString(), username) -> store.decryptPassword(editing)
                else -> ""
            }
            val client = try {
                OpdsClient(address, username, effectivePassword)
            } catch (_: IllegalArgumentException) {
                userInput.error = tr("Перевірте ім’я користувача", "Check the username")
                return null
            }
            val saved = try {
                store.saveCatalog(
                    id = editing?.id,
                    name = nameInput.text.toString().trim(),
                    url = address.toASCIIString(),
                    username = username,
                    password = typedPassword.takeIf(String::isNotEmpty),
                    saveCredentials = saveCreds,
                )
            } catch (_: OpdsCredentialSaveException) {
                passwordInput.error = credentialSaveError()
                return null
            }
            passwordInput.text.clear()
            return Triple(saved, client, address)
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val result = validateAndPersist() ?: return@setOnClickListener
            val (saved, client, address) = result
            dialog.dismiss()
            activeCatalog = saved
            activeClient = client
            currentUsername = if (saved.saveCredentials) saved.username else userInput.text.toString().trim()
            history.clear()
            loadFeedIntoBrowser(
                client = client,
                url = address,
                pushToHistory = true,
                onBackOnError = { renderCatalogManagerScreen() },
            )
        }

        if (editing != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                if (validateAndPersist() != null) {
                    resetCatalogSessionIfActive(editing.id)
                    dialog.dismiss()
                    renderCatalogManagerScreen()
                }
            }
        }
    }

    // =========================================================================
    // 3. Rich OPDS Feed Browser Screen
    // =========================================================================

    private fun renderFeedScreen(client: OpdsClient, page: Page) {
        if (!available()) return
        showingCatalogs = false
        val feed = page.feed

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.canvasBg)
        }

        // --- Top Bar ---
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.sheetBg)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            minimumHeight = dp(56)
        }
        topBar.addView(iconButton(R.drawable.ic_chevron_left, tr("Назад", "Back")) {
            handleBackNavigation()
        })

        val titleColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        val displayTitle = feed.title.ifBlank { activeCatalog?.name ?: tr("Каталог OPDS", "OPDS catalog") }
        titleColumn.addView(TextView(activity).apply {
            text = displayTitle.take(200)
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.primaryText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val groupedSeriesCount = if (!page.isSeriesView) countOpdsGroupedSeries(feed.entries) else 0
        fun buildBreadcrumb(): String = buildString {
            if (page.isSeriesView) {
                val totalVols = feed.entries.size
                val inLib = feed.entries.count { findBookInLibrary(client, feed, it) != null }
                append(tr("$totalVols томів", "$totalVols volumes"))
                if (inLib > 0) {
                    append(" · ")
                    append(tr("$inLib у бібліотеці", "$inLib in library"))
                }
                return@buildString
            }
            val count = opdsVisibleListingCount(feed)
            if (page.groupSeries && groupedSeriesCount > 0) {
                val groupedTotal = groupOpdsEntries(feed.entries).size + feed.unsupported.size
                append(tr("$groupedTotal серій/книг · $count томів", "$groupedTotal titles · $count vols"))
            } else {
                activeCatalog?.name?.takeIf { it.isNotBlank() && !displayTitle.contains(it, ignoreCase = true) }?.let {
                    append(it).append(" · ")
                }
                append(
                    if (feed.total != null && feed.total > count) {
                        tr("$count із ${feed.total}", "$count of ${feed.total}")
                    } else {
                        tr("$count поз.", "$count items")
                    },
                )
            }
        }
        val breadcrumbTv = TextView(activity).apply {
            text = buildBreadcrumb()
            textSize = 12f
            setTextColor(palette.secondaryText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleColumn.addView(breadcrumbTv)
        topBar.addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (!page.isSeriesView) {
            topBar.addView(compactTopIconButton(R.drawable.ic_redo, tr("Оновити", "Refresh")) {
                coverLoader.clearFailedCache()
                val refreshTarget = if (!page.isSearch) {
                    resolveHolosRefreshUrl(client.origin, page.url, feed)
                } else {
                    page.url
                }
                val unpinnedRefresh = refreshTarget != page.url
                val refreshAction: (OpdsClient, OpdsRequest) -> OpdsFeed = if (unpinnedRefresh) {
                    { c, req -> c.feed(refreshTarget, req) }
                } else {
                    page.reload
                }
                loadGeneric(
                    client = client,
                    title = tr("Оновлення каталогу…", "Refreshing catalog…"),
                    action = refreshAction,
                    onBack = { renderFeedScreen(client, page) },
                    recoverExpiredPageFrom = feed,
                    recoverMissingPageFromStart = unpinnedRefresh,
                ) { refreshedClient, nextFeed ->
                    activeClient = refreshedClient
                    retainedSession.advanceUndatedCoverRefreshToken()
                    val nextUrl = if (page.isSearch) {
                        nextFeed.self ?: page.url
                    } else {
                        nextFeed.self ?: nextFeed.sourceUrl ?: refreshTarget
                    }
                    val nextReload: (OpdsClient, OpdsRequest) -> OpdsFeed = if (page.isSearch) {
                        page.reload
                    } else {
                        { c, req -> c.feed(nextUrl, req) }
                    }
                    val refreshed = page.copy(url = nextUrl, feed = nextFeed, reload = nextReload)
                    if (history.lastOrNull() === page) {
                        history.removeLast()
                        history.addLast(refreshed)
                    }
                    renderFeedScreen(refreshedClient, refreshed)
                }
            })
        }
        topBar.addView(compactTopIconButton(R.drawable.ic_menu, tr("Каталоги", "Catalogs")) {
            renderCatalogManagerScreen()
        })
        topBar.addView(compactTopIconButton(R.drawable.ic_close, tr("Закрити", "Close")) {
            browserDialog?.dismiss()
        })
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(dividerView())

        // --- Search / Filter Bar ---
        val searchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.sheetBg)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(palette.cardBg, 22, strokeColor = palette.divider)
            setPadding(dp(12), 0, dp(8), 0)
            minimumHeight = dp(42)
        }
        searchBox.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(palette.secondaryText)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })

        val searchInput = EditText(activity).apply {
            hint = if (feed.search != null) {
                tr("Фільтр або пошук у каталозі…", "Filter or search catalog…")
            } else {
                tr("Фільтр за назвою, автором…", "Filter by title, author…")
            }
            setText(page.filter)
            setSelection(page.filter.length)
            textSize = 14f
            setTextColor(palette.primaryText)
            setHintTextColor(palette.mutedText)
            background = null
            isSingleLine = true
            imeOptions = if (feed.search != null) EditorInfo.IME_ACTION_SEARCH else EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(256))
            setPadding(0, dp(8), 0, dp(8))
        }
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val clearBtn = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.secondaryText)
            background = null
            contentDescription = tr("Очистити", "Clear")
            visibility = if (page.filter.isNotEmpty()) View.VISIBLE else View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { searchInput.setText("") }
        }
        searchBox.addView(clearBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        searchRow.addView(searchBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val remoteSearchBtn = if (feed.search != null) {
            pillButton(
                text = tr("Пошук", "Search"),
                bgColor = palette.accentBlue,
                fgColor = Color.WHITE,
                horizontalPadDp = 12,
                verticalPadDp = 9,
            ) {
                val q = searchInput.text.toString().trim()
                if (q.isEmpty()) {
                    Toast.makeText(activity, tr("Введіть пошуковий запит", "Enter a search query"), Toast.LENGTH_SHORT).show()
                } else {
                    triggerRemoteSearch(client, feed.search, q, page)
                }
            }.also { btn ->
                searchRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                })
            }
        } else null

        if (feed.search != null) {
            searchInput.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val q = searchInput.text.toString().trim()
                    if (q.isNotEmpty()) triggerRemoteSearch(client, feed.search, q, page)
                    true
                } else false
            }
        }
        root.addView(searchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // --- Entries ListView (created early so chips & series header can interact with it) ---
        val listView = ListView(activity).apply {
            divider = ColorDrawable(palette.divider)
            dividerHeight = dp(1).coerceAtLeast(1)
            setBackgroundColor(palette.canvasBg)
            setPadding(0, dp(4), 0, dp(8))
            clipToPadding = false
        }
        val adapter = FeedEntryAdapter(client, page, feed)
        listView.adapter = adapter

        // --- Series Action Strip (when viewing volumes of a grouped series) ---
        var refreshSeriesBar: (() -> Unit)? = null
        if (page.isSeriesView) {
            val seriesBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(palette.sheetBg)
                setPadding(dp(14), dp(4), dp(14), dp(10))
            }
            val statusTv = TextView(activity).apply {
                textSize = 13f
                setTextColor(palette.secondaryText)
            }
            seriesBar.addView(statusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val dlAllWrap = FrameLayout(activity)
            seriesBar.addView(dlAllWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            fun resolveSeriesClient(): OpdsClient =
                activeClient?.takeIf { it.origin == client.origin } ?: client

            fun updateSeriesBar() {
                val liveClient = resolveSeriesClient()
                val allBooks = feed.entries.filter { it.epub != null }
                val remaining = allBooks.filter { entry ->
                    findBookInLibrary(liveClient, feed, entry) == null &&
                        acquisitionKey(liveClient, entry)?.let(downloadRequests::containsKey) != true
                }
                val inLibCount = allBooks.count { findBookInLibrary(liveClient, feed, it) != null }
                statusTv.text = when {
                    !page.isCompleteSeries && remaining.isEmpty() && inLibCount == allBooks.size ->
                        tr("На цій сторінці у бібліотеці: $inLibCount із ${allBooks.size}", "On this page in library: $inLibCount of ${allBooks.size}")
                    !page.isCompleteSeries && inLibCount > 0 ->
                        tr("На цій сторінці у бібліотеці: $inLibCount із ${allBooks.size}", "On this page in library: $inLibCount of ${allBooks.size}")
                    !page.isCompleteSeries ->
                        tr("Томи серії на цій сторінці (${allBooks.size})", "Series volumes on this page (${allBooks.size})")
                    remaining.isEmpty() && inLibCount == allBooks.size -> tr("Усі томи у бібліотеці", "All volumes in library")
                    inLibCount > 0 -> tr("У бібліотеці: $inLibCount із ${allBooks.size}", "In library: $inLibCount of ${allBooks.size}")
                    else -> tr("Упорядковано за номером тому", "Sorted by volume number")
                }
                breadcrumbTv.text = buildBreadcrumb()
                dlAllWrap.removeAllViews()
                if (remaining.isNotEmpty()) {
                    val btnLabel = if (!page.isCompleteSeries) {
                        tr("Завантажити зі сторінки (${remaining.size})", "Download on page (${remaining.size})")
                    } else if (inLibCount > 0) {
                        tr("Завантажити решту (${remaining.size})", "Download remaining (${remaining.size})")
                    } else {
                        tr("Завантажити всі (${remaining.size})", "Download all (${remaining.size})")
                    }
                    dlAllWrap.addView(pillButton(
                        text = btnLabel,
                        bgColor = palette.accentBlue,
                        fgColor = Color.WHITE,
                        horizontalPadDp = 12,
                        verticalPadDp = 7,
                    ) {
                        val startBatch = {
                            val submitClient = resolveSeriesClient()
                            val toDownload = allBooks.filter { entry ->
                                findBookInLibrary(submitClient, feed, entry) == null &&
                                    acquisitionKey(submitClient, entry)?.let(downloadRequests::containsKey) != true
                            }
                            toDownload.forEach { entry ->
                                downloadEntryInline(submitClient, entry, onStateChanged = {
                                    adapter.notifyDataSetChanged()
                                    updateSeriesBar()
                                })
                            }
                        }
                        if (remaining.size > 3) {
                            dialogBuilder(tr("Завантажити ${remaining.size} томів?", "Download ${remaining.size} volumes?"))
                                .setMessage(tr("Усі відсутні томи серії «${feed.title}» буде додано до бібліотеки.", "All missing volumes of \"${feed.title}\" will be downloaded to your library."))
                                .setPositiveButton(tr("Завантажити", "Download")) { _, _ -> startBatch() }
                                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                                .showSubDialog()
                        } else {
                            startBatch()
                        }
                    })
                }
            }
            updateSeriesBar()
            refreshSeriesBar = ::updateSeriesBar
            root.addView(seriesBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // --- Subsections, Facets & Group Series Chip Strip ---
        val hasHomeChip = !page.isSeriesView && feed.start != null && feed.self != null && feed.start != feed.self
        val hasUpChip = !page.isSeriesView && feed.up != null && feed.up != feed.self && feed.up != feed.start
        val hasGroupChip = !page.isSeriesView && groupedSeriesCount > 0
        val chipStripVisible = hasGroupChip || hasHomeChip || hasUpChip || (!page.isSeriesView && (feed.subsections.isNotEmpty() || feed.facets.isNotEmpty()))
        if (chipStripVisible) {
            val hScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(palette.sheetBg)
                setPadding(dp(12), dp(2), dp(12), dp(10))
                clipToPadding = false
            }
            val chipRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (hasGroupChip) {
                lateinit var groupChip: TextView
                fun syncGroupChip() {
                    val active = page.groupSeries
                    groupChip.text = if (active) {
                        tr("✓ Групувати серії", "✓ Group series")
                    } else {
                        tr("Групувати серії", "Group series")
                    }
                    groupChip.setTextColor(if (active) Color.WHITE else palette.primaryText)
                    groupChip.background = roundedRect(
                        if (active) palette.accentBlue else palette.cardBg,
                        16,
                        if (active) null else palette.divider,
                    )
                }
                groupChip = chipView(
                    label = if (page.groupSeries) tr("✓ Групувати серії", "✓ Group series") else tr("Групувати серії", "Group series"),
                    active = page.groupSeries,
                ) {
                    page.groupSeries = !page.groupSeries
                    syncGroupChip()
                    breadcrumbTv.text = buildBreadcrumb()
                    adapter.applyFilter(page.filter)
                    listView.setSelection(0)
                }
                chipRow.addView(groupChip, chipLayoutParams())
            }
            if (hasHomeChip && feed.start != null) {
                chipRow.addView(chipView(
                    label = tr("Головна", "Home"),
                    active = false,
                ) {
                    loadFeedIntoBrowser(client, feed.start, pushToHistory = true) { renderFeedScreen(client, page) }
                }, chipLayoutParams())
            }
            if (hasUpChip && feed.up != null) {
                chipRow.addView(chipView(
                    label = tr("↑ Вище", "↑ Up"),
                    active = false,
                ) {
                    loadFeedIntoBrowser(client, feed.up, pushToHistory = true) { renderFeedScreen(client, page) }
                }, chipLayoutParams())
            }
            feed.subsections.forEach { sub ->
                val isCurrent = feed.self != null && feed.self == sub.href
                chipRow.addView(chipView(
                    label = sub.title,
                    active = isCurrent,
                ) {
                    if (!isCurrent) {
                        loadFeedIntoBrowser(client, sub.href, pushToHistory = true) { renderFeedScreen(client, page) }
                    }
                }, chipLayoutParams())
            }
            feed.facets.forEach { facet ->
                val label = buildString {
                    if (facet.active) append("✓ ")
                    append(facet.title)
                    facet.count?.let { append(" ($it)") }
                }
                chipRow.addView(chipView(
                    label = label,
                    active = facet.active,
                ) {
                    loadFeedIntoBrowser(client, facet.href, pushToHistory = true) { renderFeedScreen(client, page) }
                }, chipLayoutParams())
            }
            hScroll.addView(chipRow)
            root.addView(hScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(dividerView())

        invalidateVisibleRows = {
            adapter.notifyDataSetChanged()
            refreshSeriesBar?.invoke()
        }
        adapter.applyFilter(page.filter)

        listView.setSelectionFromTop(page.index, page.offset)
        listView.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView?, scrollState: Int) {}
            override fun onScroll(view: android.widget.AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
                page.index = firstVisibleItem
                page.offset = listView.getChildAt(0)?.top ?: 0
            }
        })

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                page.filter = q
                clearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                remoteSearchBtn?.alpha = if (q.isNotBlank()) 1f else 0.7f
                adapter.applyFilter(q)
                listView.setSelection(0)
            }
        })

        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // --- Pagination Footer ---
        if (feed.previous != null || feed.next != null) {
            root.addView(dividerView())
            val footer = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(palette.sheetBg)
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            val prevBtn = pillButton(
                text = "← " + tr("Попередня", "Previous"),
                bgColor = if (feed.previous != null) palette.cardBg else Color.TRANSPARENT,
                fgColor = if (feed.previous != null) palette.primaryText else palette.mutedText,
                strokeColor = if (feed.previous != null) palette.divider else null,
            ) {
                feed.previous?.let { prevUrl ->
                    loadFeedIntoBrowser(client, prevUrl, pushToHistory = true, recoverExpiredPageFrom = feed) {
                        renderFeedScreen(client, page)
                    }
                }
            }.apply { isEnabled = feed.previous != null }

            val nextBtn = pillButton(
                text = tr("Наступна", "Next") + " →",
                bgColor = if (feed.next != null) palette.accentBlue else Color.TRANSPARENT,
                fgColor = if (feed.next != null) Color.WHITE else palette.mutedText,
            ) {
                feed.next?.let { nextUrl ->
                    val liveClient = activeClient?.takeIf { it.origin == client.origin } ?: client
                    if (page.isSeriesView && !page.seriesGroupTitle.isNullOrBlank()) {
                        val seriesTitle = page.seriesGroupTitle
                        val fetchAction: (OpdsClient, OpdsRequest) -> OpdsFeed = { c, req -> c.feed(nextUrl, req) }
                        loadGeneric(
                            client = liveClient,
                            title = tr("Завантаження сторінки серії…", "Loading series page…"),
                            action = fetchAction,
                            onBack = { renderFeedScreen(liveClient, page) },
                        ) { refreshedClient, nextFeed ->
                            this.activeClient = refreshedClient
                            val matchingEntries = groupOpdsEntries(nextFeed.entries)
                                .filterIsInstance<OpdsGroupedItem.Series>()
                                .filter { it.title.equals(seriesTitle, ignoreCase = true) }
                                .flatMap { it.volumes.map { v -> v.entry } }
                                .ifEmpty {
                                    nextFeed.entries.filter { e ->
                                        e.series?.equals(seriesTitle, ignoreCase = true) == true ||
                                            parseOpdsVolume(e)?.seriesTitle?.equals(seriesTitle, ignoreCase = true) == true
                                    }
                                }
                            val filteredFeed = OpdsFeed(
                                title = seriesTitle,
                                entries = matchingEntries,
                                next = nextFeed.next,
                                search = null,
                                self = nextFeed.self,
                                start = nextFeed.start ?: feed.start,
                                sourceUrl = nextFeed.sourceUrl,
                                total = null,
                            )
                            val nextPage = Page(
                                url = nextFeed.self ?: nextUrl,
                                feed = filteredFeed,
                                reload = fetchAction,
                                isSeriesView = true,
                                groupSeries = false,
                                seriesGroupTitle = seriesTitle,
                                isCompleteSeries = false,
                            )
                            history.addLast(nextPage)
                            while (history.size > 16) history.removeFirst()
                            renderFeedScreen(refreshedClient, nextPage)
                        }
                    } else {
                        loadFeedIntoBrowser(liveClient, nextUrl, pushToHistory = true, recoverExpiredPageFrom = feed) {
                            renderFeedScreen(liveClient, page)
                        }
                    }
                }
            }.apply { isEnabled = feed.next != null }

            footer.addView(prevBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            footer.addView(nextBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            })
            root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        setScreenContent(root)
    }

    private fun triggerRemoteSearch(client: OpdsClient, search: com.holos.reader.opds.OpdsSearch, query: String, currentPage: Page) {
        val searchRequest: (OpdsClient, OpdsRequest) -> OpdsFeed = { c, req -> c.search(search, query, req) }
        loadGeneric(
            client = client,
            title = tr("Пошук «$query»…", "Searching \"$query\"…"),
            action = searchRequest,
            onBack = { renderFeedScreen(client, currentPage) },
        ) { activeClient, nextFeed ->
            this.activeClient = activeClient
            val nextPage = Page(nextFeed.self ?: currentPage.url, nextFeed, searchRequest, isSearch = true)
            history.addLast(nextPage)
            while (history.size > 12) history.removeFirst()
            renderFeedScreen(activeClient, nextPage)
        }
    }

    // =========================================================================
    // 4. Rich Feed Entry Adapter
    // =========================================================================

    private sealed interface RowItem {
        data class Entry(val entry: OpdsEntry, val parsed: OpdsParsedVolume? = null) : RowItem
        data class SeriesGroup(val series: OpdsGroupedItem.Series) : RowItem
        data class Unsupported(val item: OpdsUnsupportedEntry) : RowItem
        data class Empty(val filtered: Boolean) : RowItem
    }

    private inner class FeedEntryAdapter(
        private val initialClient: OpdsClient,
        private val page: Page,
        private val feed: OpdsFeed,
    ) : BaseAdapter() {
        // R340: Always resolve the latest re-authenticated session for the same origin.
        private val client: OpdsClient
            get() = activeClient?.takeIf { it.origin == initialClient.origin } ?: initialClient
        private var rows: List<RowItem> = emptyList()

        fun applyFilter(query: String) {
            val trimmed = query.trim()
            val filtered = filterOpdsFeedPage(feed, trimmed, isSeriesView = page.isSeriesView)
            val list = mutableListOf<RowItem>()
            if (page.groupSeries && !page.isSeriesView) {
                groupOpdsEntries(filtered.entries).forEach { grouped ->
                    when (grouped) {
                        is OpdsGroupedItem.Series -> list += RowItem.SeriesGroup(grouped)
                        is OpdsGroupedItem.Single -> list += RowItem.Entry(grouped.entry, grouped.parsed)
                    }
                }
            } else {
                filtered.entries.forEach { entry ->
                    list += RowItem.Entry(entry, parseOpdsVolume(entry))
                }
            }
            filtered.unsupported.forEach { list += RowItem.Unsupported(it) }
            if (filtered.isEmpty) {
                list += RowItem.Empty(filtered = trimmed.isNotEmpty())
            }
            rows = list
            notifyDataSetChanged()
        }

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): RowItem = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 4
        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is RowItem.Entry -> 0
            is RowItem.SeriesGroup -> 1
            is RowItem.Unsupported -> 2
            is RowItem.Empty -> 3
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            return when (val item = rows[position]) {
                is RowItem.Entry -> bindEntryRow(item.entry, item.parsed, convertView)
                is RowItem.SeriesGroup -> bindSeriesRow(item.series, convertView)
                is RowItem.Unsupported -> bindUnsupportedRow(item.item, convertView)
                is RowItem.Empty -> bindEmptyRow(item.filtered)
            }
        }

        private fun bindSeriesRow(series: OpdsGroupedItem.Series, convertView: View?): View {
            val holder: EntryHolder
            val row: LinearLayout
            if (convertView is LinearLayout && convertView.tag is EntryHolder) {
                row = convertView
                holder = convertView.tag as EntryHolder
            } else {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    minimumHeight = dp(86)
                }
                val coverFrame = FrameLayout(activity).apply {
                    background = roundedRect(palette.activeCardBg, 7)
                    clipToOutline = true
                    outlineProvider = roundedOutlineProvider(dp(7).toFloat())
                }
                val coverIv = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                coverFrame.addView(coverIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                row.addView(coverFrame, LinearLayout.LayoutParams(dp(48), dp(70)).apply { marginEnd = dp(12) })

                val center = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val titleTv = TextView(activity).apply {
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.primaryText)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val authorTv = TextView(activity).apply {
                    textSize = 12.5f
                    setTextColor(palette.secondaryText)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
                val metaRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, 0)
                }
                val summaryTv = TextView(activity).apply {
                    textSize = 12f
                    setTextColor(palette.mutedText)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
                center.addView(titleTv)
                center.addView(authorTv)
                center.addView(metaRow)
                center.addView(summaryTv)
                row.addView(center, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })

                val actionWrap = FrameLayout(activity)
                row.addView(actionWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                holder = EntryHolder(coverIv, titleTv, authorTv, metaRow, summaryTv, actionWrap)
                row.tag = holder
            }

            coverLoader.loadEntryCover(
                imageView = holder.coverIv,
                entry = series.coverEntry,
                detail = false,
                client = client,
                targetWidthPx = dp(48),
                targetHeightPx = dp(70),
                undatedRefreshToken = retainedSession.undatedCoverRefreshToken,
                onBitmap = { iv, bmp ->
                    iv.clearColorFilter()
                    iv.setPadding(0, 0, 0, 0)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.setImageBitmap(bmp)
                },
                onPlaceholder = { iv ->
                    val pad = dp(12)
                    iv.setPadding(pad, pad, pad, pad)
                    iv.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    iv.setImageResource(R.drawable.ic_book)
                    iv.setColorFilter(palette.accentBlue)
                },
            )

            holder.titleTv.text = series.title.take(200)

            val authorLine = series.authors.joinToString(", ")
            holder.authorTv.text = authorLine
            holder.authorTv.visibility = if (authorLine.isBlank()) View.GONE else View.VISIBLE

            holder.metaRow.removeAllViews()
            val volCount = series.volumes.size
            holder.metaRow.addView(
                metaPill(tr("$volCount томів", "$volCount vols"), palette.activeCardBg, palette.accentBlue),
                pillMargin(),
            )
            val inLibCount = series.volumes.count { findBookInLibrary(client, feed, it.entry) != null }
            if (inLibCount > 0) {
                holder.metaRow.addView(
                    metaPill("✓ $inLibCount/$volCount", palette.activeCardBg, palette.accentBlue),
                    pillMargin(),
                )
            }
            series.coverEntry.language?.takeIf(String::isNotBlank)?.let { lang ->
                holder.metaRow.addView(metaPill(lang.uppercase(Locale.ROOT).take(6), palette.cardBg, palette.secondaryText), pillMargin())
            }
            formatOpdsUpdatedDate(series.latestUpdated)?.let { date ->
                holder.metaRow.addView(metaPill(date, palette.cardBg, palette.mutedText), pillMargin())
            }
            holder.metaRow.visibility = if (holder.metaRow.childCount > 0) View.VISIBLE else View.GONE

            val nums = series.volumes.mapNotNull { it.volumeNumber }
            val rangeLine = when {
                nums.size >= 2 -> {
                    val first = formatOpdsVolumeNumber(nums.first())
                    val last = formatOpdsVolumeNumber(nums.last())
                    tr("Том $first – Том $last", "Vol. $first – Vol. $last")
                }
                else -> series.volumes.mapNotNull { it.volumeSuffix }.take(3).joinToString(" · ")
            }
            holder.summaryTv.text = rangeLine
            holder.summaryTv.visibility = if (rangeLine.isBlank()) View.GONE else View.VISIBLE

            holder.actionWrap.removeAllViews()
            holder.actionWrap.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                setColorFilter(palette.secondaryText)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))

            row.setOnClickListener {
                val hasMorePages = feed.next != null
                val seriesFeed = OpdsFeed(
                    title = series.title,
                    entries = series.volumes.map { it.entry },
                    next = feed.next,
                    search = null,
                    self = feed.self,
                    start = feed.start,
                    sourceUrl = feed.sourceUrl,
                    total = if (hasMorePages) null else series.volumes.size.toLong(),
                )
                val seriesPage = Page(
                    url = page.url,
                    feed = seriesFeed,
                    reload = page.reload,
                    isSeriesView = true,
                    groupSeries = false,
                    seriesGroupTitle = series.title,
                    isCompleteSeries = !hasMorePages,
                )
                history.addLast(seriesPage)
                while (history.size > 16) history.removeFirst()
                renderFeedScreen(client, seriesPage)
            }
            return row
        }

        private fun bindEntryRow(entry: OpdsEntry, parsed: OpdsParsedVolume?, convertView: View?): View {
            val holder: EntryHolder
            val row: LinearLayout
            if (convertView is LinearLayout && convertView.tag is EntryHolder) {
                row = convertView
                holder = convertView.tag as EntryHolder
            } else {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    minimumHeight = dp(86)
                }
                val coverFrame = FrameLayout(activity).apply {
                    background = roundedRect(palette.activeCardBg, 7)
                    clipToOutline = true
                    outlineProvider = roundedOutlineProvider(dp(7).toFloat())
                }
                val coverIv = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                coverFrame.addView(coverIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                row.addView(coverFrame, LinearLayout.LayoutParams(dp(48), dp(70)).apply { marginEnd = dp(12) })

                val center = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val titleTv = TextView(activity).apply {
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.primaryText)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val authorTv = TextView(activity).apply {
                    textSize = 12.5f
                    setTextColor(palette.secondaryText)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
                val metaRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, 0)
                }
                val summaryTv = TextView(activity).apply {
                    textSize = 12f
                    setTextColor(palette.mutedText)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
                center.addView(titleTv)
                center.addView(authorTv)
                center.addView(metaRow)
                center.addView(summaryTv)
                row.addView(center, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })

                val actionWrap = FrameLayout(activity)
                row.addView(actionWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                holder = EntryHolder(coverIv, titleTv, authorTv, metaRow, summaryTv, actionWrap)
                row.tag = holder
            }

            // Cover thumbnail (tag-checked against view recycling)
            val isBook = entry.epub != null
            val coverW = dp(48)
            val coverH = dp(70)
            coverLoader.loadEntryCover(
                imageView = holder.coverIv,
                entry = entry,
                detail = false,
                client = client,
                targetWidthPx = coverW,
                targetHeightPx = coverH,
                undatedRefreshToken = retainedSession.undatedCoverRefreshToken,
                onBitmap = { iv, bmp ->
                    iv.clearColorFilter()
                    iv.setPadding(0, 0, 0, 0)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.setImageBitmap(bmp)
                },
                onPlaceholder = { iv ->
                    val pad = dp(12)
                    iv.setPadding(pad, pad, pad, pad)
                    iv.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    iv.setImageResource(if (isBook) R.drawable.ic_book else R.drawable.ic_link)
                    iv.setColorFilter(palette.accentBlue)
                },
            )

            val displayRowTitle = if (page.isSeriesView && parsed != null) {
                when {
                    parsed.volumeNumber != null -> tr(
                        "Том ${formatOpdsVolumeNumber(parsed.volumeNumber)}",
                        "Volume ${formatOpdsVolumeNumber(parsed.volumeNumber)}",
                    )
                    !parsed.volumeSuffix.isNullOrBlank() -> parsed.volumeSuffix
                    else -> entry.title
                }
            } else {
                entry.title
            }
            holder.titleTv.text = displayRowTitle.take(200)

            val authorLine = listOfNotNull(
                entry.authors.joinToString(", ").takeIf(String::isNotBlank),
                entry.section?.takeIf(String::isNotBlank),
            ).joinToString(" · ")
            holder.authorTv.text = authorLine
            holder.authorTv.visibility = if (authorLine.isBlank()) View.GONE else View.VISIBLE

            // Metadata pills
            holder.metaRow.removeAllViews()
            val matchedBook = if (isBook) findBookInLibrary(client, feed, entry) else null
            if (isBook) {
                holder.metaRow.addView(metaPill("EPUB", palette.activeCardBg, palette.accentBlue), pillMargin())
            } else {
                holder.metaRow.addView(metaPill(tr("Розділ", "Catalog"), palette.activeCardBg, palette.secondaryText), pillMargin())
                entry.numberOfItems?.let { count ->
                    holder.metaRow.addView(metaPill(tr("Томів: $count", "$count items"), palette.cardBg, palette.secondaryText), pillMargin())
                }
            }
            entry.language?.takeIf(String::isNotBlank)?.let { lang ->
                holder.metaRow.addView(metaPill(lang.uppercase(Locale.ROOT).take(6), palette.cardBg, palette.secondaryText), pillMargin())
            }
            formatOpdsUpdatedDate(entry.updated)?.let { date ->
                holder.metaRow.addView(metaPill(date, palette.cardBg, palette.mutedText), pillMargin())
            }
            entry.series?.let { s ->
                val label = entry.seriesPosition?.let { pos -> "$s #$pos" } ?: s
                holder.metaRow.addView(metaPill(label.take(24), palette.cardBg, palette.secondaryText), pillMargin())
            }
            holder.metaRow.visibility = if (holder.metaRow.childCount > 0) View.VISIBLE else View.GONE

            val rawSummary = plainSummary(entry.summary)
            val acqTitle = entry.acquisitionTitle?.takeIf(String::isNotBlank)
            val previewText = when {
                page.isSeriesView -> acqTitle ?: parsed?.volumeSuffix ?: rawSummary
                !rawSummary.isNullOrBlank() && !isSameOpdsFileName(rawSummary, entry.title) -> rawSummary
                acqTitle != null && !isSameOpdsFileName(acqTitle, entry.title) -> acqTitle
                else -> null
            }
            holder.summaryTv.text = previewText.orEmpty().take(160)
            holder.summaryTv.visibility = if (previewText.isNullOrBlank()) View.GONE else View.VISIBLE

            // Right-side action
            holder.actionWrap.removeAllViews()
            if (isBook) {
                val isDownloading = acquisitionKey(client, entry)?.let(downloadRequests::containsKey) == true
                when {
                    isDownloading -> {
                        holder.actionWrap.addView(
                            ProgressBar(activity).apply {
                                isIndeterminate = true
                                contentDescription = tr("Завантаження · ${entry.title}", "Downloading · ${entry.title}")
                            },
                            FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER),
                        )
                    }
                    matchedBook != null -> {
                        val openBtn = pillButton(
                            text = tr("Відкрити", "Open"),
                            bgColor = palette.activeCardBg,
                            fgColor = palette.accentBlue,
                            strokeColor = palette.accentBlue,
                            horizontalPadDp = 10,
                            verticalPadDp = 7,
                        ) {
                            openLibraryBook?.invoke(matchedBook) ?: Toast.makeText(
                                activity,
                                tr("Книга вже в бібліотеці", "Already in library"),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        holder.actionWrap.addView(openBtn)
                    }
                    else -> {
                        val dlBtn = ImageButton(activity).apply {
                            setImageResource(R.drawable.ic_download)
                            setColorFilter(Color.WHITE)
                            background = roundedRect(palette.accentBlue, 20)
                            contentDescription = tr("Завантажити EPUB · ${entry.title}", "Download EPUB · ${entry.title}")
                            setPadding(dp(10), dp(10), dp(10), dp(10))
                            setOnClickListener {
                                downloadEntryInline(client, entry, onStateChanged = { notifyDataSetChanged() })
                            }
                        }
                        holder.actionWrap.addView(dlBtn, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
                    }
                }
            } else {
                holder.actionWrap.addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    setColorFilter(palette.secondaryText)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            }

            row.setOnClickListener {
                if (!isBook && entry.catalog != null) {
                    loadFeedIntoBrowser(client, entry.catalog, pushToHistory = true) { renderFeedScreen(client, page) }
                } else {
                    showEntryDetailsDialog(client, entry, page) { notifyDataSetChanged() }
                }
            }
            return row
        }

        private fun bindUnsupportedRow(item: OpdsUnsupportedEntry, convertView: View?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                alpha = 0.6f
                addView(TextView(activity).apply {
                    textSize = 14.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.primaryText)
                })
                addView(TextView(activity).apply {
                    textSize = 12.5f
                    setTextColor(palette.secondaryText)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            val titleTv = row.getChildAt(0) as TextView
            val detailTv = row.getChildAt(1) as TextView
            val reason = when (item.reason) {
                OpdsUnsupportedReason.LOAN -> tr("Позичання не підтримується", "Library loan is not supported")
                OpdsUnsupportedReason.PURCHASE -> tr("Покупка не підтримується", "Purchase link is not supported")
                OpdsUnsupportedReason.PROTECTED_OR_INDIRECT -> tr("Захищене або непряме завантаження не підтримується", "Protected or indirect acquisition is not supported")
            }
            titleTv.text = item.title.take(200)
            detailTv.text = listOfNotNull(item.authors.joinToString(", ").takeIf(String::isNotBlank), reason).joinToString(" · ")
            return row
        }

        private fun bindEmptyRow(filtered: Boolean): View = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(48))
            addView(TextView(activity).apply {
                text = if (filtered) {
                    tr("Нічого не знайдено за фільтром", "No matching books on this page")
                } else {
                    tr("Немає доступних EPUB", "No available EPUBs")
                }
                textSize = 15.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.primaryText)
                gravity = Gravity.CENTER
            })
            addView(TextView(activity).apply {
                text = if (filtered) {
                    tr("Спробуйте інший запит або скористайтеся пошуком на сервері.", "Try another keyword or clear the filter.")
                } else {
                    tr("На цій сторінці немає підтримуваних книг або підкаталогів.", "This page has no supported books or subcatalogs.")
                }
                textSize = 13.5f
                setTextColor(palette.secondaryText)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
        }
    }

    private class EntryHolder(
        val coverIv: ImageView,
        val titleTv: TextView,
        val authorTv: TextView,
        val metaRow: LinearLayout,
        val summaryTv: TextView,
        val actionWrap: FrameLayout,
    )

    // =========================================================================
    // 5. Rich Book Details Dialog
    // =========================================================================

    private fun showEntryDetailsDialog(
        client: OpdsClient,
        entry: OpdsEntry,
        page: Page,
        onLibraryChanged: () -> Unit,
    ) {
        val matchedBook = findBookInLibrary(client, page.feed, entry)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(12))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val coverFrame = FrameLayout(activity).apply {
            background = roundedRect(palette.activeCardBg, 8)
            clipToOutline = true
            outlineProvider = roundedOutlineProvider(dp(8).toFloat())
        }
        val coverIv = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        coverFrame.addView(coverIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        header.addView(coverFrame, LinearLayout.LayoutParams(dp(88), dp(128)).apply { marginEnd = dp(14) })

        coverLoader.loadEntryCover(
            imageView = coverIv,
            entry = entry,
            detail = true,
            client = client,
            targetWidthPx = dp(88),
            targetHeightPx = dp(128),
            undatedRefreshToken = retainedSession.undatedCoverRefreshToken,
            onBitmap = { iv, bmp ->
                iv.clearColorFilter()
                iv.setPadding(0, 0, 0, 0)
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                iv.setImageBitmap(bmp)
            },
            onPlaceholder = { iv ->
                val pad = dp(20)
                iv.setPadding(pad, pad, pad, pad)
                iv.scaleType = ImageView.ScaleType.CENTER_INSIDE
                iv.setImageResource(R.drawable.ic_book)
                iv.setColorFilter(palette.accentBlue)
            },
        )

        val parsedVol = parseOpdsVolume(entry)
        val detailTitle = parsedVol?.seriesTitle?.takeIf { entry.series.isNullOrBlank() } ?: entry.title
        val metaCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        metaCol.addView(TextView(activity).apply {
            text = detailTitle.take(200)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.primaryText)
        })
        if (entry.authors.isNotEmpty()) {
            metaCol.addView(TextView(activity).apply {
                text = entry.authors.joinToString(", ")
                textSize = 13.5f
                setTextColor(palette.secondaryText)
                setPadding(0, dp(4), 0, 0)
            })
        }
        if (!entry.series.isNullOrBlank()) {
            val label = entry.seriesPosition?.let { pos -> "${entry.series} #$pos" } ?: entry.series
            metaCol.addView(TextView(activity).apply {
                text = tr("Серія: $label", "Series: $label")
                textSize = 12.5f
                setTextColor(palette.accentBlue)
                setPadding(0, dp(4), 0, 0)
            })
        } else if (parsedVol?.volumeNumber != null) {
            val volText = tr(
                "Том ${formatOpdsVolumeNumber(parsedVol.volumeNumber)}",
                "Volume ${formatOpdsVolumeNumber(parsedVol.volumeNumber)}",
            )
            metaCol.addView(TextView(activity).apply {
                text = volText
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.accentBlue)
                setPadding(0, dp(4), 0, 0)
            })
        }
        val badges = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        if (entry.epub != null) {
            badges.addView(metaPill("EPUB", palette.activeCardBg, palette.accentBlue), pillMargin())
        }
        entry.language?.takeIf(String::isNotBlank)?.let { lang ->
            badges.addView(metaPill(lang.uppercase(Locale.ROOT).take(6), palette.cardBg, palette.secondaryText), pillMargin())
        }
        formatOpdsUpdatedDate(entry.updated)?.let { date ->
            badges.addView(metaPill(date, palette.cardBg, palette.mutedText), pillMargin())
        }
        metaCol.addView(badges)
        if (matchedBook != null) {
            metaCol.addView(TextView(activity).apply {
                text = tr("✓ Вже у бібліотеці", "✓ Already in your library")
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.accentBlue)
                setPadding(0, dp(6), 0, 0)
            })
        }
        header.addView(metaCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(header)

        entry.acquisitionTitle?.takeIf(String::isNotBlank)?.let { acq ->
            content.addView(TextView(activity).apply {
                text = tr("Файл: $acq", "File: $acq")
                textSize = 12.5f
                setTextColor(palette.mutedText)
                setPadding(0, dp(12), 0, 0)
            })
        }

        val summary = plainSummary(entry.summary)
        val acq = entry.acquisitionTitle?.trim()
        val summaryIsDuplicateFilename = !summary.isNullOrBlank() && !acq.isNullOrBlank() && isSameOpdsFileName(summary, acq)
        if (!summary.isNullOrBlank() && !summaryIsDuplicateFilename) {
            content.addView(TextView(activity).apply {
                text = summary.take(8000)
                textSize = 14f
                setTextColor(palette.primaryText)
                setPadding(0, dp(12), 0, 0)
            })
        }

        val b = UiTheme.dialogBuilder(activity, theme)
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton(tr("Закрити", "Close"), null)

        if (matchedBook != null && openLibraryBook != null) {
            b.setPositiveButton(tr("Відкрити в читалці", "Open in reader")) { _, _ ->
                openLibraryBook.invoke(matchedBook)
            }
            if (entry.allEpubLinks.isNotEmpty()) {
                b.setNeutralButton(tr("Завантажити знову", "Re-download")) { _, _ ->
                    downloadEntryInline(client, entry, onStateChanged = onLibraryChanged)
                }
            }
        } else if (entry.allEpubLinks.isNotEmpty()) {
            b.setPositiveButton(tr("Завантажити EPUB", "Download EPUB")) { _, _ ->
                downloadEntryInline(client, entry, onStateChanged = onLibraryChanged)
            }
            if (entry.catalog != null) {
                b.setNeutralButton(tr("Відкрити каталог", "Browse catalog")) { _, _ ->
                    loadFeedIntoBrowser(client, entry.catalog, pushToHistory = true) { renderFeedScreen(client, page) }
                }
            }
        } else if (entry.catalog != null) {
            b.setPositiveButton(tr("Відкрити каталог", "Browse catalog")) { _, _ ->
                loadFeedIntoBrowser(client, entry.catalog, pushToHistory = true) { renderFeedScreen(client, page) }
            }
        }
        val details = b.showSubDialog()
        if (matchedBook == null && openLibraryBook != null) {
            offerLocalEditionReuse(client, page.feed, entry, details, content, onLibraryChanged)
        }
    }

    private fun offerLocalEditionReuse(
        client: OpdsClient,
        feed: OpdsFeed,
        entry: OpdsEntry,
        details: AlertDialog,
        content: LinearLayout,
        onLibraryChanged: () -> Unit,
    ) {
        val digest = entry.selectedHolosEditionDigest(client.origin, feed.sourceUrl) ?: return
        val cachedBooks = libraryBooksCache
        runLocalEditionLookup(
            lookup = {
                cachedBooks.ifEmpty(listLibraryBooks).firstOrNull {
                    digest.equals(it.contentSha256, ignoreCase = true) && isBookAvailable(it)
                }
            },
        ) { book ->
            if (book == null || subDialog !== details || !details.isShowing || activeClient !== client) {
                return@runLocalEditionLookup
            }
            val catalog = client.origin.toASCIIString()
            val account = client.accountName.ifBlank { tr("без входу", "not signed in") }
            content.addView(pillButton(
                text = tr("Використати EPUB із бібліотеки", "Use EPUB from library"),
                bgColor = palette.activeCardBg,
                fgColor = palette.accentBlue,
            ) {
                dialogBuilder(tr("Використати EPUB із бібліотеки?", "Use EPUB from library?"))
                    .setMessage(tr(
                        "Пов’язати «${book.title}» із каталогом $catalog (обліковий запис: $account) і відкрити без завантаження?",
                        "Link “${book.title}” to $catalog (account: $account) and open without downloading?",
                    ))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    .setPositiveButton(tr("Пов’язати й відкрити", "Link and open")) { _, _ ->
                        if (activeClient === client) {
                            runLocalEditionLookup(
                                lookup = {
                                    listLibraryBooks().firstOrNull { it.id == book.id }?.let { current ->
                                        store.reuseLocalEdition(
                                            client.origin, client.accountName, feed.sourceUrl, entry, current, isBookAvailable,
                                        )
                                    }
                                },
                            ) { reused ->
                                if (activeClient === client) {
                                    onLibraryChanged()
                                    if (reused != null) {
                                        openLibraryBook?.invoke(reused)
                                    } else {
                                        Toast.makeText(
                                            activity,
                                            tr("Електронна книга більше недоступна", "The local EPUB is no longer available"),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            }
                        }
                    }
                    .showSubDialog()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
        }
    }

    private fun runLocalEditionLookup(lookup: () -> BookRecord?, onResult: (BookRecord?) -> Unit) {
        try {
            worker.execute {
                val result = runCatching(lookup).getOrNull()
                activity.runOnUiThread { if (available()) onResult(result) }
            }
        } catch (_: RejectedExecutionException) {
            if (available()) onResult(null)
        }
    }

    // =========================================================================
    // 6. Inline EPUB Download & Library Matching
    // =========================================================================

    private fun downloadEntryInline(
        client: OpdsClient,
        entry: OpdsEntry,
        onStateChanged: () -> Unit,
    ) {
        val epubLinks = entry.allEpubLinks
        val acquisition = acquisitionKey(client, entry) ?: return
        val request = OpdsRequest()
        if (downloadRequests.putIfAbsent(acquisition, request) != null) return
        val originatingPage = history.lastOrNull()
        onStateChanged()

        val displayName = entry.acquisitionTitle?.takeIf { it.isNotBlank() }
            ?: entry.summary?.trim()?.takeIf { it.endsWith(".epub", ignoreCase = true) }
            ?: entry.title

        val sessionGen = retainedSession.generation.get()
        val appStore = OpdsCatalogStore(
            activity.applicationContext.getSharedPreferences(OpdsCatalogStore.PREFS_NAME, Context.MODE_PRIVATE),
        )
        val job = OpdsTask(
            action = { client.acquireEntry(entry, originatingPage?.feed?.sourceUrl, request) { input -> importEpub(input, displayName) } },
            settled = {
                activity.runOnUiThread {
                    if (!activity.isDestroyed && !activity.isFinishing) refreshLibrary()
                }
            },
        ) { result ->
            // R428: Persist acquisition link and route terminal outcome through retainedSession so
            // downloads completing during or after Activity recreation update the restored dialog.
            retainedSession.downloadRequests.remove(acquisition, request)
            if (retainedSession.generation.get() != sessionGen || retainedSession.closed) return@OpdsTask
            result.onSuccess { imported ->
                appStore.rememberDownload(acquisition, imported.book.id)
            }
            retainedSession.deliverDownloadOutcome(
                sessionGen,
                OpdsDownloadOutcome(acquisition, client, entry, originatingPage, result),
            )
            activity.runOnUiThread {
                if (available()) onStateChanged()
            }
        }
        try {
            worker.execute(job)
        } catch (error: RejectedExecutionException) {
            job.reject(error)
        }
    }

    private fun acquisitionKey(client: OpdsClient, entry: OpdsEntry): String? =
        computeOpdsAcquisitionKey(client.origin.toASCIIString(), client.accountName, entry)

    private fun findBookInLibrary(client: OpdsClient, feed: OpdsFeed, entry: OpdsEntry): BookRecord? =
        store.findDownloadedBook(client.origin, client.accountName, feed.sourceUrl, entry) { bookId ->
            libraryBooksCache.firstOrNull { it.id == bookId && isBookAvailable(it) }
        }

    private fun plainSummary(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString().trim().takeIf { it.isNotBlank() }
    }

    // =========================================================================
    // 7. Feed Loading, Sign-in Retry & Cancellation
    // =========================================================================

    private fun handleDownloadOutcomeOnUi(outcome: OpdsDownloadOutcome) {
        val (acquisition, client, entry, originatingPage, result) = outcome
        result.fold(
            onSuccess = { imported ->
                val toast = when (imported.status) {
                    BookDatabase.ImportStatus.DUPLICATE -> tr(
                        "Книга вже в бібліотеці — прогрес і закладки збережено",
                        "Already in library — reading progress and bookmarks preserved",
                    )
                    BookDatabase.ImportStatus.REATTACHED -> tr(
                        "Файл книги відновлено в бібліотеці",
                        "Book file restored in the library",
                    )
                    BookDatabase.ImportStatus.CREATED -> tr(
                        "Додано до бібліотеки: ${entry.title.take(60)}",
                        "Added to library: ${entry.title.take(60)}",
                    )
                }
                retainedSession.pendingFailures.remove(acquisition)
                store.rememberDownload(acquisition, imported.book.id)
                libraryBooksCache = (libraryBooksCache.filterNot { it.id == imported.book.id } + imported.book)
                invalidateVisibleRows?.invoke()
                Toast.makeText(activity, toast, Toast.LENGTH_SHORT).show()
                refreshLibrary()
                refreshLibraryCacheAsync()
            },
            onFailure = { error ->
                invalidateVisibleRows?.invoke()
                if (history.lastOrNull() !== originatingPage || activeClient !== client) {
                    return@fold
                }
                retainedSession.pendingFailures[acquisition] = outcome
                showPendingDownloadFailuresDialog()
            },
        )
    }


    private fun showPendingDownloadFailuresDialog() {
        val currentPage = history.lastOrNull()
        val liveClient = activeClient
        val entries = retainedSession.pendingFailures.entries
            .filter { (_, o) -> o.originatingPage === currentPage && liveClient != null && o.client.origin == liveClient.origin }
            .toList()
        if (entries.isEmpty()) return
        if (entries.size == 1) {
            val (acq, outcome) = entries.first()
            val error = outcome.result.exceptionOrNull() ?: return
            val client = activeClient?.takeIf { it.origin == outcome.client.origin } ?: outcome.client
            val authError = error as? OpdsHttpException
            val staleEdition = isOpdsStaleEditionAcquisitionError(client.origin, error)
            val freshStart = if (staleEdition) {
                resolveExpiredOpdsStartUrl(
                    clientOrigin = client.origin,
                    feedStart = outcome.originatingPage?.feed?.start,
                    catalogUrl = activeCatalog?.url,
                    expiredPage = outcome.originatingPage?.url,
                    confirmedHolosCatalog = true,
                )
            } else null
            if (staleEdition && freshStart != null) {
                dialogBuilder(tr("Видання книги змінилося", "Book edition changed"))
                    .setMessage(
                        tr(
                            "Файл цієї книги на сервері оновився після відкриття каталогу. Оновити каталог, щоб побачити нове видання?",
                            "This book's file changed on the server after you opened the catalog. Refresh the catalog to see the current edition?",
                        ),
                    )
                    .setPositiveButton(tr("Оновити каталог", "Refresh catalog")) { _, _ ->
                        retainedSession.pendingFailures.remove(acq)
                        history.clear()
                        loadFeedIntoBrowser(client, freshStart, pushToHistory = false) {
                            renderCatalogManagerScreen()
                        }
                    }
                    .setNegativeButton(tr("Закрити", "Close")) { _, _ ->
                        retainedSession.pendingFailures.remove(acq)
                    }
                    .showSubDialog()
                return
            }
            val canSignIn = authError?.let { err ->
                (err.status == 401 || err.status == 403) &&
                    err.responseUrl?.let { isSameOrigin(client.origin, it) } == true &&
                    (err.authDocument == null || err.authDocument.supportsBasic)
            } == true
            dialogBuilder(tr("Помилка завантаження", "Download failed"))
                .setMessage(errorMessage(error))
                .apply {
                    if (canSignIn) {
                        setPositiveButton(tr("Увійти", "Sign in")) { _, _ ->
                            retainedSession.pendingFailures.remove(acq)
                            promptSignInAndRetry(client, authError?.authDocument) { updatedClient ->
                                downloadEntryInline(updatedClient, outcome.entry) {}
                            }
                        }
                    } else {
                        setPositiveButton(tr("Повторити", "Retry")) { _, _ ->
                            retainedSession.pendingFailures.remove(acq)
                            downloadEntryInline(client, outcome.entry) {}
                        }
                    }
                }
                .setNegativeButton(tr("Закрити", "Close")) { _, _ ->
                    retainedSession.pendingFailures.remove(acq)
                }
                .showSubDialog()
            return
        }

        // R757: Multiple concurrent failures — preserve every volume's title and individual recovery action.
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        for ((acq, outcome) in entries) {
            val error = outcome.result.exceptionOrNull() ?: continue
            val client = activeClient?.takeIf { it.origin == outcome.client.origin } ?: outcome.client
            val authError = error as? OpdsHttpException
            val staleEdition = isOpdsStaleEditionAcquisitionError(client.origin, error)
            val freshStart = if (staleEdition) {
                resolveExpiredOpdsStartUrl(
                    clientOrigin = client.origin,
                    feedStart = outcome.originatingPage?.feed?.start,
                    catalogUrl = activeCatalog?.url,
                    expiredPage = outcome.originatingPage?.url,
                    confirmedHolosCatalog = true,
                )
            } else null
            val canSignIn = authError?.let { err ->
                (err.status == 401 || err.status == 403) &&
                    err.responseUrl?.let { isSameOrigin(client.origin, it) } == true &&
                    (err.authDocument == null || err.authDocument.supportsBasic)
            } == true
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val titleTv = TextView(activity).apply {
                text = outcome.entry.title
                textSize = 14f
                setTextColor(palette.primaryText)
            }
            val actionLabel = when {
                staleEdition && freshStart != null -> tr("Оновити", "Refresh")
                canSignIn -> tr("Увійти", "Sign in")
                else -> tr("Повторити", "Retry")
            }
            val actionBtn = pillButton(actionLabel, palette.accentBlue, Color.WHITE, 10, 6) {
                if (history.lastOrNull() !== outcome.originatingPage) return@pillButton
                val current = activeClient?.takeIf { it.origin == outcome.client.origin } ?: return@pillButton
                retainedSession.pendingFailures.remove(acq)
                subDialog?.dismiss()
                when {
                    staleEdition && freshStart != null -> {
                        history.clear()
                        loadFeedIntoBrowser(current, freshStart, pushToHistory = false) {
                            renderCatalogManagerScreen()
                        }
                    }
                    canSignIn -> {
                        promptSignInAndRetry(current, authError?.authDocument) { updatedClient ->
                            downloadEntryInline(updatedClient, outcome.entry) {}
                        }
                    }
                    else -> {
                        downloadEntryInline(current, outcome.entry) {}
                    }
                }
            }
            row.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(actionBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            container.addView(row)
        }
        val scroll = ScrollView(activity).apply { addView(container) }
        dialogBuilder(tr("Помилки завантаження (${entries.size})", "Download failures (${entries.size})"))
            .setView(scroll)
            .setNegativeButton(tr("Закрити", "Close")) { _, _ ->
                retainedSession.pendingFailures.clear()
            }
            .showSubDialog()
    }

    private fun loadFeedIntoBrowser(
        client: OpdsClient,
        url: URI,
        pushToHistory: Boolean,
        recoverExpiredPageFrom: OpdsFeed? = null,
        onBackOnError: () -> Unit,
    ) {
        val feedRequest: (OpdsClient, OpdsRequest) -> OpdsFeed = { c, req -> c.feed(url, req) }
        loadGeneric(
            client = client,
            title = tr("Завантаження каталогу…", "Loading catalog…"),
            action = feedRequest,
            onBack = onBackOnError,
            recoverExpiredPageFrom = recoverExpiredPageFrom,
        ) { activeClient, feed ->
            this.activeClient = activeClient
            val page = Page(feed.self ?: url, feed, feedRequest)
            if (pushToHistory || history.isEmpty()) {
                history.addLast(page)
                while (history.size > 12) history.removeFirst()
            }
            refreshLibraryCacheAsync()
            renderFeedScreen(activeClient, page)
        }
    }

    private fun cancelActiveLoad() {
        val req = activeRequest
        val job = activeJob
        activeRequest = null
        activeJob = null
        req?.cancel()
        job?.cancel(true)
        if (history.isNotEmpty() && activeClient != null) {
            renderFeedScreen(activeClient!!, history.last())
        } else {
            renderCatalogManagerScreen()
        }
    }

    private fun <T> loadGeneric(
        client: OpdsClient,
        title: String,
        action: (OpdsClient, OpdsRequest) -> T,
        onBack: () -> Unit,
        recoverExpiredPageFrom: OpdsFeed? = null,
        recoverMissingPageFromStart: Boolean = false,
        onSuccess: (OpdsClient, T) -> Unit,
    ) {
        if (!available()) return
        activeRequest?.cancel()
        activeJob?.cancel(true)
        val request = OpdsRequest()
        activeRequest = request

        // Render clean inline loading view inside the full-screen browser
        val loadingRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(palette.canvasBg)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        loadingRoot.addView(ProgressBar(activity), LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(18) })
        loadingRoot.addView(TextView(activity).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.primaryText)
            gravity = Gravity.CENTER
        })
        loadingRoot.addView(TextView(activity).apply {
            text = tr("Підключення захищено HTTPS", "Connecting securely over HTTPS")
            textSize = 13f
            setTextColor(palette.secondaryText)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(20))
        })
        loadingRoot.addView(pillButton(
            text = tr("Скасувати", "Cancel"),
            bgColor = palette.cardBg,
            fgColor = palette.primaryText,
            strokeColor = palette.divider,
            horizontalPadDp = 20,
            verticalPadDp = 10,
        ) {
            cancelActiveLoad()
        })
        setScreenContent(loadingRoot)

        val job = OpdsTask(action = { action(client, request) }) { result ->
            activity.runOnUiThread {
                if (!available() || activeRequest !== request) return@runOnUiThread
                activeRequest = null
                activeJob = null
                result.fold(
                    onSuccess = { value -> onSuccess(client, value) },
                    onFailure = { error ->
                        val authError = error as? OpdsHttpException
                        val canSignIn = authError?.let { error ->
                            (error.status == 401 || error.status == 403) &&
                                error.responseUrl?.let { isSameOrigin(client.origin, it) } == true &&
                                (error.authDocument == null || error.authDocument.supportsBasic)
                        } == true
                        val expiredPage = authError?.takeIf {
                            it.status == 410 || (recoverMissingPageFromStart && it.status == 404)
                        }?.responseUrl?.takeIf { isSameOrigin(client.origin, it) }
                        val freshStart = if (expiredPage != null && recoverExpiredPageFrom != null) {
                            resolveExpiredOpdsStartUrl(client.origin, recoverExpiredPageFrom.start, activeCatalog?.url, expiredPage)
                        } else null
                        if (freshStart != null) {
                            val isMissingPosition = authError?.status == 404
                            dialogBuilder(
                                if (isMissingPosition) {
                                    tr("Сторінку не знайдено", "Catalog page unavailable")
                                } else {
                                    tr("Сторінка каталогу застаріла", "Catalog page expired")
                                },
                            )
                                .setMessage(
                                    if (isMissingPosition) {
                                        tr(
                                            "Цієї сторінки більше немає в оновленому каталозі. Оновити каталог із початку?",
                                            "This page no longer exists in the latest catalog. Refresh the catalog from the start?",
                                        )
                                    } else {
                                        tr(
                                            "Знімок каталогу застарів або сервер перезапустився. Оновити каталог із початку?",
                                            "This catalog snapshot has expired or the server restarted. Refresh the catalog from the start?",
                                        )
                                    },
                                )
                                .setPositiveButton(tr("Оновити каталог", "Refresh catalog")) { _, _ ->
                                    // Use the client that received 410, including any renewed session.
                                    history.clear()
                                    loadFeedIntoBrowser(client, freshStart, pushToHistory = false) { renderCatalogManagerScreen() }
                                }
                                .setNegativeButton(tr("Назад", "Back")) { _, _ -> onBack() }
                                .setOnCancelListener { onBack() }
                                .showSubDialog()
                            return@fold
                        }
                        dialogBuilder(tr("Не вдалося завантажити", "Couldn’t load this item"))
                            .setMessage(errorMessage(error))
                            .apply {
                                if (canSignIn) {
                                    setPositiveButton(tr("Увійти", "Sign in")) { _, _ ->
                                        promptSignInAndRetry(client, authError?.authDocument) { updatedClient ->
                                            loadGeneric(updatedClient, title, action, onBack, recoverExpiredPageFrom, recoverMissingPageFromStart, onSuccess)
                                        }
                                    }
                                    setNeutralButton(tr("Повторити", "Retry")) { _, _ ->
                                        loadGeneric(client, title, action, onBack, recoverExpiredPageFrom, recoverMissingPageFromStart, onSuccess)
                                    }
                                } else {
                                    setPositiveButton(tr("Повторити", "Retry")) { _, _ ->
                                        loadGeneric(client, title, action, onBack, recoverExpiredPageFrom, recoverMissingPageFromStart, onSuccess)
                                    }
                                }
                            }
                            .setNegativeButton(tr("Назад", "Back")) { _, _ -> onBack() }
                            .setOnCancelListener { onBack() }
                            .showSubDialog()
                    },
                )
            }
        }
        activeJob = job
        try {
            worker.execute(job)
        } catch (error: RejectedExecutionException) {
            job.reject(error)
        }
    }

    private fun promptSignInAndRetry(
        client: OpdsClient,
        authDoc: OpdsAuthDocument?,
        onSignedIn: (OpdsClient) -> Unit,
    ) {
        val user = field(tr("Ім’я користувача", "Username")).apply {
            setText(currentUsername.ifBlank { activeCatalog?.username.orEmpty() })
        }
        val password = field(tr("Пароль", "Password"), InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val rememberCreds = CheckBox(activity).apply {
            text = tr(
                "Запам’ятати логін і пароль (зашифровано на пристрої)",
                "Remember login & password (encrypted on device)",
            )
            setTextColor(palette.primaryText)
            minHeight = dp(48)
            isChecked = activeCatalog?.saveCredentials == true
            visibility = if (activeCatalog != null) View.VISIBLE else View.GONE
        }
        val header = authDoc?.description ?: tr(
            "Облікові дані для ${client.origin.host} відхилено або потрібна авторизація.",
            "Credentials for ${client.origin.host} are required or were rejected.",
        )
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(4), pad, 0)
            addView(TextView(activity).apply {
                text = header
                setTextColor(palette.secondaryText)
                textSize = 14f
                setPadding(0, dp(4), 0, dp(10))
            })
            addView(user)
            addView(password)
            addView(rememberCreds)
        }
        val dialogTitle = authDoc?.title?.takeIf(String::isNotBlank) ?: tr("Вхід до каталогу", "Catalog sign-in")
        val returnToPage = {
            val previous = history.lastOrNull()
            val previousClient = activeClient
            if (previous != null && previousClient != null) renderFeedScreen(previousClient, previous)
            else renderCatalogManagerScreen()
        }
        val dialog = dialogBuilder(dialogTitle.take(200))
            .setView(ScrollView(activity).apply { addView(form) })
            .setPositiveButton(tr("Увійти", "Sign in"), null)
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> returnToPage() }
            .setOnCancelListener { returnToPage() }
            .showSubDialog()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val nextUser = user.text.toString().trim()
            val nextPwd = password.text.toString()
            val nextClient = try {
                client.withCredentials(nextUser, nextPwd)
            } catch (_: IllegalArgumentException) {
                user.error = tr("Перевірте ім’я користувача", "Check the username")
                return@setOnClickListener
            }
            try {
                activeCatalog?.takeIf { sameOpdsLogin(it.url, nextUser, client.origin.toASCIIString(), nextUser) }?.let { cat ->
                    val updated = store.updateCredentials(
                        id = cat.id,
                        username = nextUser,
                        password = nextPwd,
                        saveCredentials = rememberCreds.isChecked,
                    )
                    if (updated != null) activeCatalog = updated
                }
            } catch (_: OpdsCredentialSaveException) {
                password.error = credentialSaveError()
                return@setOnClickListener
            }
            password.text.clear()
            currentUsername = nextUser
            activeClient = nextClient
            dialog.dismiss()
            onSignedIn(nextClient)
        }
    }

    // =========================================================================
    // 8. UI Building Helpers & Error Messages
    // =========================================================================

    private fun credentialSaveError(): String = tr(
        "Не вдалося зберегти пароль. Спробуйте ще раз або вимкніть запам’ятовування.",
        "Couldn’t save the password. Try again or turn off Remember.",
    )

    private fun field(label: String, variation: Int = 0) = EditText(activity).apply {
        hint = label
        inputType = InputType.TYPE_CLASS_TEXT or variation
        isSingleLine = true
        textSize = 14.5f
        setTextColor(palette.primaryText)
        setHintTextColor(palette.mutedText)
        background = roundedRect(palette.cardBg, 10, palette.divider)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        minHeight = dp(48)
        filters = arrayOf(InputFilter.LengthFilter(4096))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    private fun compactTopIconButton(resId: Int, desc: String, onClick: () -> Unit): ImageButton =
        ImageButton(activity).apply {
            setImageResource(resId)
            setColorFilter(palette.primaryText)
            background = null
            contentDescription = desc
            minimumWidth = dp(40)
            minimumHeight = dp(44)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setOnClickListener { onClick() }
        }

    private fun isSameOpdsFileName(candidate: String, reference: String): Boolean {
        val a = candidate.trim().removeSuffix(".epub").removeSuffix(".EPUB").lowercase(Locale.ROOT)
        val b = reference.trim().removeSuffix(".epub").removeSuffix(".EPUB").lowercase(Locale.ROOT)
        return a.isNotEmpty() && (a == b || b.endsWith(a))
    }

    private fun iconButton(resId: Int, desc: String, onClick: () -> Unit): ImageButton =
        ImageButton(activity).apply {
            setImageResource(resId)
            setColorFilter(palette.primaryText)
            background = null
            contentDescription = desc
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { onClick() }
        }

    private fun pillButton(
        text: String,
        bgColor: Int,
        fgColor: Int,
        strokeColor: Int? = null,
        horizontalPadDp: Int = 14,
        verticalPadDp: Int = 8,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(fgColor)
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        background = roundedRect(bgColor, 18, strokeColor)
        setPadding(dp(horizontalPadDp), dp(verticalPadDp), dp(horizontalPadDp), dp(verticalPadDp))
        setOnClickListener { onClick() }
    }

    private fun chipView(label: String, active: Boolean, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = label.take(64)
        textSize = 12.5f
        setTypeface(typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
        setTextColor(if (active) Color.WHITE else palette.primaryText)
        background = roundedRect(
            fillColor = if (active) palette.accentBlue else palette.cardBg,
            radiusDp = 16,
            strokeColor = if (active) null else palette.divider,
        )
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onClick() }
    }

    private fun chipLayoutParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        }

    private fun metaPill(text: String, bgColor: Int, fgColor: Int): TextView = TextView(activity).apply {
        this.text = text
        textSize = 10.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(fgColor)
        background = roundedRect(bgColor, 6)
        setPadding(dp(6), dp(2), dp(6), dp(2))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun pillMargin(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        }

    private fun dividerView(): View = View(activity).apply {
        setBackgroundColor(palette.divider)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    private fun roundedRect(fillColor: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeColor != null) setStroke(dp(1).coerceAtLeast(1), strokeColor)
        }

    private fun roundedOutlineProvider(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun errorMessage(error: Throwable): String = when (error) {
        is LinkageError -> tr(
            "Не вдалося запустити читання каталогу. Закрийте й відкрийте застосунок; якщо проблема повториться, перевірте оновлення.",
            "The catalog reader could not start. Close and reopen the app; if this continues, check for updates.",
        )
        is OpdsHttpException -> when (error.status) {
            401, 403 -> {
                val doc = error.authDocument
                if (doc != null && !doc.supportsBasic && doc.unsupportedFlows.isNotEmpty()) {
                    tr(
                        "Цей каталог вимагає непідтримуваний спосіб входу. Підтримується лише HTTPS Basic.",
                        "This catalog requires an unsupported sign-in method. Only HTTPS Basic sign-in is supported.",
                    )
                } else {
                    doc?.description ?: tr(
                        "Каталог не надав доступ. Увійдіть повторно або перевірте ім’я користувача й пароль. Підтримується вхід HTTPS Basic.",
                        "The catalog denied access. Sign in again or check your username and password. HTTPS Basic sign-in is supported.",
                    )
                }
            }
            404 -> tr("Адресу не знайдено. Перевірте посилання на каталог або книгу.", "This address was not found. Check the catalog or book link.")
            429 -> tr("Каталог отримує забагато запитів. Зачекайте трохи й повторіть.", "The catalog is receiving too many requests. Wait a moment, then retry.")
            in 500..599 -> tr("Каталог тимчасово недоступний. Спробуйте пізніше.", "The catalog is temporarily unavailable. Try again shortly.")
            else -> tr("Каталог відхилив запит. Спробуйте ще раз або перевірте адресу.", "The catalog rejected the request. Retry or check the address.")
        }
        is SSLException -> tr(
            "Не вдалося перевірити захищене підключення. Перевірте адресу, дату на пристрої та сертифікат сервера.",
            "The secure connection could not be verified. Check the address, your device date, and the server certificate.",
        )
        is UnknownHostException -> tr("Не вдалося знайти сервер. Перевірте адресу й підключення до інтернету або VPN.", "The server could not be found. Check the address and your internet or VPN connection.")
        is SocketTimeoutException -> tr("Сервер не відповів вчасно. Перевірте підключення й повторіть.", "The server did not respond in time. Check your connection and retry.")
        is OpdsEditionMismatchException -> tr(
            "Сервер повернув інше видання цієї книги, ніж вибране в каталозі. Оновіть каталог і повторіть завантаження.",
            "The server returned a different edition of this book than selected in the catalog. Refresh the catalog and try again.",
        )
        is OpdsChecksumMismatchException -> tr(
            "Контрольна сума завантаженого EPUB не збіглася з очікуваною. Спробуйте ще раз.",
            "The downloaded EPUB checksum did not match what the catalog expected. Try again.",
        )
        is OpdsLimitException -> tr("Файл перевищує ліміт: 2 МБ для каталогу або 512 МБ для EPUB.", "This response is too large: catalogs are limited to 2 MB and EPUBs to 512 MB.")
        is IllegalArgumentException, is org.xml.sax.SAXException, is java.util.zip.ZipException -> tr(
            "Це не підтримуваний каталог OPDS або коректний EPUB. Перевірте посилання. DRM, покупки й позичання не підтримуються.",
            "This is not a supported OPDS catalog or valid EPUB. Check the link. DRM, purchases, and loans are not supported.",
        )
        else -> tr("Перевірте з’єднання, доступний простір і посилання на каталог або EPUB, а потім повторіть.", "Check your connection, free storage, and the catalog or EPUB link, then retry.")
    }
}

