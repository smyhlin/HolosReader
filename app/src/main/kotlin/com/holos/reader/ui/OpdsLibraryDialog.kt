package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.text.InputFilter
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.R
import com.holos.reader.opds.OpdsHttpException
import com.holos.reader.opds.OpdsLimitException
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.OpdsTask
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Future
import javax.net.ssl.SSLException
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import com.holos.reader.epub.BookDatabase
import com.holos.reader.opds.OpdsAuthDocument
import com.holos.reader.opds.OpdsClient
import com.holos.reader.opds.OpdsEntry
import com.holos.reader.opds.OpdsFeed
import com.holos.reader.opds.OpdsUnsupportedReason
import com.holos.reader.opds.requireHttps
import com.holos.reader.tts.ReaderTheme
import java.io.InputStream
import java.net.URI
import java.util.concurrent.ExecutorService

internal class OpdsLibraryDialog(
    private val activity: Activity,
    private val theme: ReaderTheme,
    private val worker: ExecutorService,
    private val importEpub: (InputStream, String) -> BookDatabase.ImportedBook,
    private val refreshLibrary: () -> Unit,
) {
    private var currentUsername: String = ""
    private val preferences = activity.getSharedPreferences("opds_catalogs", Context.MODE_PRIVATE)
    private val palette = UiTheme.palette(theme)
    private var activeDialog: AlertDialog? = null
    private var activeRequest: OpdsRequest? = null
    private var activeJob: Future<*>? = null
    private var closed = false
    private class Page(val feed: OpdsFeed, var index: Int = 0, var offset: Int = 0)
    private val history = ArrayDeque<Page>()

    /** Called by the library when its Activity is destroyed or another catalog browser opens. */
    fun close() {
        closed = true
        activeRequest?.cancel()
        activeJob?.cancel(true)
        activeDialog?.dismiss()
        activeDialog = null
        history.clear()
    }

    private fun available() = !closed && !activity.isFinishing && !activity.isDestroyed
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

    private fun builder(title: String): AlertDialog.Builder =
        UiTheme.dialogBuilder(activity, theme).setTitle(title)

    private fun AlertDialog.Builder.showThemed(): AlertDialog {
        activeDialog?.dismiss()
        return UiTheme.showThemedDialog(this, theme).also { activeDialog = it }
    }

    fun show() {
        if (!available()) return
        history.clear()
        val saved = preferences.getStringSet("urls", emptySet()).orEmpty().sorted()
        val choices = saved + tr("Додати каталог", "Add catalog")
        builder(tr("Каталоги OPDS", "OPDS catalogs"))
            .setItems(choices.toTypedArray()) { _, index -> sourceForm(saved.getOrNull(index)) }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .showThemed()
    }

    private fun sourceForm(saved: String?, draftUrl: String = saved.orEmpty(), draftUser: String = "") {
        val url = field(tr("HTTPS-адреса OPDS", "OPDS HTTPS URL"), InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(draftUrl)
        }
        val user = field(tr("Ім’я користувача (необов’язково)", "Username (optional)")).apply { setText(draftUser) }
        val password = field(tr("Пароль (необов’язково)", "Password (optional)"), InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val remember = CheckBox(activity).apply {
            text = tr("Запам’ятати адресу каталогу", "Remember catalog address")
            setTextColor(palette.primaryText)
            minHeight = dp(48)
            isChecked = saved != null
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(TextView(activity).apply {
                text = tr(
                    "OPDS 1 та OPDS 2 · публічні й приватні HTTPS-каталоги. Пароль використовується лише для цього підключення й не зберігається.",
                    "OPDS 1 and OPDS 2 · public and private HTTPS catalogs. Your password is used for this connection only and is never saved.",
                )
                setTextColor(palette.secondaryText)
                textSize = 14f
                setPadding(0, dp(4), 0, dp(12))
            })
            listOf(url, user, password, remember).forEach { addView(it) }
        }
        val dialog = builder(tr("Підключення до каталогу", "Connect to catalog"))
            .setView(ScrollView(activity).apply { addView(form) })
            .setPositiveButton(tr("Відкрити", "Open"), null)
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> show() }
            .setOnCancelListener { show() }
            .apply {
                if (saved != null) setNeutralButton(tr("Видалити адресу", "Remove URL")) { _, _ ->
                    updateSaved(remove = saved)
                    show()
                }
            }
            .showThemed()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val address = try {
                requireHttps(URI(url.text.toString().trim()))
            } catch (_: Exception) {
                url.error = tr("Введіть HTTPS-адресу без пароля в URL", "Enter an HTTPS URL without embedded credentials")
                return@setOnClickListener
            }
            val client = try {
                OpdsClient(address, user.text.toString(), password.text.toString())
            } catch (_: IllegalArgumentException) {
                user.error = tr("Перевірте ім’я користувача", "Check the username")
                return@setOnClickListener
            }
            val rememberAddress = remember.isChecked
            if (rememberAddress && address.rawQuery != null) {
                url.error = tr("Для адреси з параметрами вимкніть збереження", "Turn off remembering for a URL with query parameters")
                return@setOnClickListener
            }
            password.text.clear()
            dialog.dismiss()
            val username = user.text.toString()
            currentUsername = username
            load(
                client = client,
                action = { c, req -> c.feed(address, req) },
                back = { sourceForm(saved, address.toASCIIString(), username) },
            ) { activeClient, feed ->
                if (rememberAddress) updateSaved(add = address.toASCIIString(), remove = saved)
                openFeed(activeClient, feed)
            }
        }
    }

    private fun updateSaved(add: String? = null, remove: String? = null) {
        val urls = preferences.getStringSet("urls", emptySet()).orEmpty().toMutableSet()
        remove?.let(urls::remove)
        add?.let(urls::add)
        preferences.edit().putStringSet("urls", urls).apply()
    }

    private fun field(label: String, variation: Int = 0) = EditText(activity).apply {
        hint = label
        inputType = InputType.TYPE_CLASS_TEXT or variation
        isSingleLine = true
        setTextColor(palette.primaryText)
        setHintTextColor(palette.secondaryText)
        minHeight = dp(48)
        filters = arrayOf(InputFilter.LengthFilter(4096))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    private class Choice(
        val label: String, val detail: String, val icon: Int, val enabled: Boolean = true, val select: () -> Unit,
    )

    private fun openFeed(client: OpdsClient, feed: OpdsFeed, remember: Boolean = true) {
        if (!available()) return
        if (remember) {
            history.addLast(Page(feed))
            // Retain only a bounded browsing trail; each server feed may be up to 2 MB.
            while (history.size > 12) history.removeFirst()
        }
        val page = history.lastOrNull() ?: Page(feed)
        fun current() = openFeed(client, feed, remember = false)
        fun back() {
            if (history.size > 1) {
                history.removeLast()
                openFeed(client, history.last().feed, remember = false)
            } else show()
        }
        val choices = buildList {
            feed.search?.let { description ->
                add(Choice(tr("Пошук у каталозі", "Search catalog"), tr("За назвою або автором", "Find a title or author"), R.drawable.ic_search) {
                    val input = field(tr("Пошуковий запит", "Search query")).apply {
                        filters = arrayOf(InputFilter.LengthFilter(1024))
                    }
                    val search = builder(tr("Пошук у каталозі", "Search catalog"))
                        .setView(input)
                        .setPositiveButton(tr("Шукати", "Search"), null)
                        .setNegativeButton(tr("Назад", "Back")) { _, _ -> current() }
                        .setOnCancelListener { current() }
                        .showThemed()
                    search.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val query = input.text.toString().trim()
                        if (query.isEmpty()) {
                            input.error = tr("Введіть назву або автора", "Enter a title or author")
                        } else {
                            search.dismiss()
                            load(client, { c, req -> c.search(description, query, req) }, ::current) { activeClient, nextFeed ->
                                openFeed(activeClient, nextFeed)
                            }
                        }
                    }
                })
            }
            val atomFacets = feed.facets.filter { facet ->
                feed.entries.none { it.catalog == facet.href }
            }
            if (atomFacets.isNotEmpty()) {
                add(Choice(
                    tr("Фільтри каталогу", "Catalog filters"),
                    atomFacets.joinToString(" · ") { facet ->
                        if (facet.active) "✓ ${facet.title}" else facet.title
                    },
                    R.drawable.ic_label,
                ) {
                    val labels = atomFacets.map { facet ->
                        val countText = facet.count?.let { " ($it)" }.orEmpty()
                        val activeMark = if (facet.active) "✓ " else ""
                        "${facet.group}: $activeMark${facet.title}$countText"
                    }.toTypedArray()
                    builder(tr("Фільтри каталогу", "Catalog filters"))
                        .setItems(labels) { _, idx ->
                            val chosen = atomFacets[idx]
                            load(client, { c, req -> c.feed(chosen.href, req) }, ::current) { activeClient, nextFeed ->
                                openFeed(activeClient, nextFeed)
                            }
                        }
                        .setNegativeButton(tr("Назад", "Back")) { _, _ -> current() }
                        .setOnCancelListener { current() }
                        .showThemed()
                })
            }
            if (feed.entries.isEmpty() && feed.unsupported.isEmpty()) {
                add(Choice(
                    tr("Немає доступних EPUB", "No available EPUBs"),
                    tr("На цій сторінці немає підтримуваних книг або підкаталогів.", "This page has no supported books or subcatalogs."),
                    R.drawable.ic_book, enabled = false,
                ) {})
            }
            feed.entries.forEach { entry ->
                val action = if (entry.epub != null) tr("EPUB · відомості та завантаження", "EPUB · details and download")
                    else tr("Відкрити каталог", "Browse catalog")
                val seriesLabel = entry.series?.let { s ->
                    entry.seriesPosition?.let { pos -> "$s #$pos" } ?: s
                }
                val detail = listOfNotNull(
                    entry.section,
                    seriesLabel,
                    entry.authors.joinToString(", ").takeIf(String::isNotBlank),
                    action,
                ).joinToString(" · ")
                add(Choice(entry.title, detail, if (entry.epub != null) R.drawable.ic_book else R.drawable.ic_link) {
                    openEntry(client, entry) { active -> openFeed(active, feed, remember = false) }
                })
            }
            feed.unsupported.forEach { item ->
                val reason = when (item.reason) {
                    OpdsUnsupportedReason.LOAN -> tr("Позичання не підтримується", "Library loan is not supported")
                    OpdsUnsupportedReason.PURCHASE -> tr("Покупка не підтримується", "Purchase link is not supported")
                    OpdsUnsupportedReason.PROTECTED_OR_INDIRECT -> tr("Захищене або непряме завантаження не підтримується", "Protected or indirect acquisition is not supported")
                }
                val detail = listOfNotNull(item.authors.joinToString(", ").takeIf(String::isNotBlank), reason).joinToString(" · ")
                add(Choice(item.title, detail, R.drawable.ic_book, enabled = false) {})
            }
            feed.previous?.let { previous ->
                add(Choice(tr("Попередня сторінка", "Previous page"), "", R.drawable.ic_chevron_left) {
                    load(client, { c, req -> c.feed(previous, req) }, ::current) { activeClient, nextFeed ->
                        openFeed(activeClient, nextFeed)
                    }
                })
            }
            feed.next?.let { next ->
                add(Choice(tr("Наступна сторінка", "Next page"), "", R.drawable.ic_chevron_right) {
                    load(client, { c, req -> c.feed(next, req) }, ::current) { activeClient, nextFeed ->
                        openFeed(activeClient, nextFeed)
                    }
                })
            }
        }
        val dialog = builder(feed.title.ifBlank { tr("Каталог OPDS", "OPDS catalog") }.take(200))
            .setAdapter(ChoiceAdapter(choices)) { _, index -> if (choices[index].enabled) choices[index].select() }
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> back() }
            .setOnCancelListener { back() }
            .showThemed()
        dialog.listView.setSelectionFromTop(page.index, page.offset)
        dialog.setOnDismissListener {
            page.index = dialog.listView.firstVisiblePosition
            page.offset = dialog.listView.getChildAt(0)?.top ?: 0
        }
    }

    private class ChoiceViews(val icon: ImageView, val title: TextView, val detail: TextView)

    private inner class ChoiceAdapter(private val choices: List<Choice>) : BaseAdapter() {
        override fun getCount() = choices.size
        override fun getItem(position: Int) = choices[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = choices[position].enabled
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                val icon = ImageView(activity).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setColorFilter(palette.accentBlue)
                }
                addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
                val title = TextView(activity).apply {
                    textSize = 16f
                    setTextColor(palette.primaryText)
                    setTypeface(typeface, Typeface.BOLD)
                }
                val detail = TextView(activity).apply {
                    textSize = 13f
                    setTextColor(palette.secondaryText)
                    setPadding(0, dp(4), 0, 0)
                }
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    addView(title)
                    addView(detail)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                tag = ChoiceViews(icon, title, detail)
            }
            val choice = choices[position]
            val views = row.tag as ChoiceViews
            views.icon.setImageResource(choice.icon)
            views.title.text = choice.label.take(200)
            views.detail.text = choice.detail.take(500)
            views.detail.visibility = if (choice.detail.isBlank()) View.GONE else View.VISIBLE
            row.contentDescription = listOf(choice.label.take(200), choice.detail.take(500)).filter(String::isNotBlank).joinToString(", ")
            return row
        }
    }

    private fun openEntry(client: OpdsClient, entry: OpdsEntry, back: (OpdsClient) -> Unit) {
        val epubLinks = entry.allEpubLinks
        val catalog = entry.catalog
        if (epubLinks.isEmpty() && catalog != null) {
            load(client, { c, req -> c.feed(catalog, req) }, { back(client) }) { activeClient, nextFeed ->
                openFeed(activeClient, nextFeed)
            }
            return
        }
        val summary = entry.summary?.let { android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim() }
        val seriesLine = entry.series?.let { s ->
            val label = entry.seriesPosition?.let { pos -> "$s #$pos" } ?: s
            tr("Серія: $label", "Series: $label")
        }
        builder(entry.title.take(200))
            .setMessage((entry.authors + listOfNotNull(seriesLine, summary)).joinToString("\n").take(12000).ifBlank { tr("Формат EPUB", "EPUB format") })
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> back(client) }
            .setOnCancelListener { back(client) }
            .apply {
                if (epubLinks.isNotEmpty()) setPositiveButton(tr("Додати EPUB", "Add EPUB")) { _, _ ->
                    load(
                        client = client,
                        action = { c, request -> c.acquireAny(epubLinks, request) { input -> importEpub(input, entry.title) } },
                        back = { back(client) },
                        changesLibrary = true,
                        title = tr("Додавання EPUB…", "Adding EPUB…"),
                    ) { activeClient, imported ->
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
                                "EPUB доступний у бібліотеці",
                                "EPUB is available in the library",
                            )
                        }
                        Toast.makeText(activity, toast, Toast.LENGTH_SHORT).show()
                        back(activeClient)
                    }
                }
                if (catalog != null) setNeutralButton(tr("Відкрити каталог", "Browse catalog")) { _, _ ->
                    load(client, { c, req -> c.feed(catalog, req) }, { back(client) }) { activeClient, nextFeed ->
                        openFeed(activeClient, nextFeed)
                    }
                }
            }
            .showThemed()
    }

    private fun <T> signInAndRetry(
        client: OpdsClient,
        authDoc: OpdsAuthDocument?,
        action: (OpdsClient, OpdsRequest) -> T,
        back: () -> Unit,
        changesLibrary: Boolean,
        title: String,
        done: (OpdsClient, T) -> Unit,
    ) {
        val user = field(tr("Ім’я користувача", "Username")).apply { setText(currentUsername) }
        val password = field(tr("Пароль", "Password"), InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val header = authDoc?.description ?: tr(
            "Сеанс або облікові дані для ${client.origin.host} відхилено. Введіть нові дані для цього підключення (пароль не зберігається).",
            "Credentials for ${client.origin.host} were rejected or expired. Enter updated credentials for this session (passwords are never saved).",
        )
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(20)
            setPadding(padding, 0, padding, 0)
            addView(TextView(activity).apply {
                text = header
                setTextColor(palette.secondaryText)
                textSize = 14f
                setPadding(0, dp(4), 0, dp(12))
            })
            addView(user)
            addView(password)
        }
        val dialogTitle = authDoc?.title?.takeIf(String::isNotBlank) ?: tr("Вхід до каталогу", "Catalog sign-in")
        val dialog = builder(dialogTitle.take(200))
            .setView(ScrollView(activity).apply { addView(form) })
            .setPositiveButton(tr("Увійти", "Sign in"), null)
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> back() }
            .setOnCancelListener { back() }
            .showThemed()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val nextUser = user.text.toString()
            val nextClient = try {
                OpdsClient(client.origin, nextUser, password.text.toString())
            } catch (_: IllegalArgumentException) {
                user.error = tr("Перевірте ім’я користувача", "Check the username")
                return@setOnClickListener
            }
            password.text.clear()
            currentUsername = nextUser
            dialog.dismiss()
            load(nextClient, action, back, changesLibrary, title, done)
        }
    }

    private fun <T> load(
        client: OpdsClient,
        action: (OpdsClient, OpdsRequest) -> T,
        back: () -> Unit,
        changesLibrary: Boolean = false,
        title: String = tr("Завантаження каталогу…", "Loading catalog…"),
        done: (OpdsClient, T) -> Unit,
    ) {
        if (!available()) return
        val request = OpdsRequest()
        activeRequest = request
        val pending = builder(title)
            .setView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(16), dp(24), dp(16))
                addView(ProgressBar(activity), LinearLayout.LayoutParams(dp(32), dp(32)))
                addView(TextView(activity).apply {
                    text = tr("Підключення захищено HTTPS. Можна скасувати.", "Connecting securely over HTTPS. You can cancel.")
                    textSize = 14f
                    setTextColor(palette.secondaryText)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
            })
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
        val job = OpdsTask(
            action = { action(client, request) },
            settled = {
                // An import can commit before cancellation or network cleanup fails. Refresh
                // after the worker unwinds, independently of the Future's cancelled state.
                if (changesLibrary) activity.runOnUiThread {
                    if (!activity.isDestroyed && !activity.isFinishing) refreshLibrary()
                }
            },
        ) { result ->
            activity.runOnUiThread {
                if (!available() || !pending.isShowing || activeRequest !== request) return@runOnUiThread
                activeRequest = null
                activeJob = null
                pending.dismiss()
                result.fold({ value -> done(client, value) }) { error ->
                    val authError = error as? OpdsHttpException
                    val canSignIn = authError != null && (authError.status == 401 || authError.status == 403) &&
                        (authError.authDocument == null || authError.authDocument.supportsBasic)
                    builder(tr("Не вдалося завантажити", "Couldn’t load this item"))
                        .setMessage(errorMessage(error))
                        .apply {
                            if (canSignIn) {
                                setPositiveButton(tr("Увійти", "Sign in")) { _, _ ->
                                    signInAndRetry(client, authError?.authDocument, action, back, changesLibrary, title, done)
                                }
                                setNeutralButton(tr("Повторити", "Retry")) { _, _ ->
                                    load(client, action, back, changesLibrary, title, done)
                                }
                            } else {
                                setPositiveButton(tr("Повторити", "Retry")) { _, _ ->
                                    load(client, action, back, changesLibrary, title, done)
                                }
                            }
                        }
                        .setNegativeButton(tr("Назад", "Back")) { _, _ -> back() }
                        .setOnCancelListener { back() }
                        .showThemed()
                }
            }
        }
        activeJob = job
        fun cancel() {
            if (activeRequest === request) {
                activeRequest = null
                activeJob = null
            }
            request.cancel()
            job.cancel(true)
            if (available()) back()
        }
        pending.setOnCancelListener { cancel() }
        pending.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            pending.dismiss()
            cancel()
        }
        try {
            worker.execute(job)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            job.reject(error)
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
        is OpdsLimitException -> tr("Файл перевищує ліміт: 2 МБ для каталогу або 512 МБ для EPUB.", "This response is too large: catalogs are limited to 2 MB and EPUBs to 512 MB.")
        is IllegalArgumentException, is org.xml.sax.SAXException, is java.util.zip.ZipException -> tr(
            "Це не підтримуваний каталог OPDS або коректний EPUB. Перевірте посилання. DRM, покупки й позичання не підтримуються.",
            "This is not a supported OPDS catalog or valid EPUB. Check the link. DRM, purchases, and loans are not supported.",
        )
        else -> tr("Перевірте з’єднання, доступний простір і посилання на каталог або EPUB, а потім повторіть.", "Check your connection, free storage, and the catalog or EPUB link, then retry.")
    }
}
