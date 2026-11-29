package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.OpdsTask
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.web.CachedFeedEntry
import com.holos.reader.web.FeedRef
import com.holos.reader.web.FeedSource
import com.holos.reader.web.FeedStore
import com.holos.reader.web.WebArticle
import com.holos.reader.web.WebArticles
import com.holos.reader.web.WebFeeds
import com.holos.reader.web.WebImportException
import com.holos.reader.web.WebProblem
import com.holos.reader.web.webImportUrl
import java.net.URI
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class FeedLibraryDialog(
    private val activity: Activity,
    private val theme: ReaderTheme,
    private val worker: Executor,
    private val errorText: (WebImportException) -> String,
    private val review: (WebArticle, FeedRef) -> Unit,
) {
    private val app = activity.applicationContext
    private var dialog: AlertDialog? = null
    private var task: OpdsTask<*>? = null
    private var request: OpdsRequest? = null
    private var generation = 0L
    private var closed = false

    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    fun show() = loadSources()

    fun close() {
        closed = true
        cancel()
        dialog?.dismiss()
        dialog = null
    }

    private fun loadSources() = perform(
        tr("Відкриваємо підписки…", "Opening subscriptions…"), ::close,
        { FeedStore(app).use { it.sources() } }, ::showSources,
    )

    private fun showSources(sources: List<FeedSource>) {
        val items = mutableListOf(IconMenuItem(R.drawable.ic_add, tr("Додати стрічку", "Add feed")) { enterUrl() })
        for (source in sources) {
            val unread = tr("Нових: ${source.unread}", "New: ${source.unread}")
            val checked = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(source.checkedAt))
            val update = if (source.error == null) tr("Перевірено $checked", "Checked $checked")
                else tr("Помилка оновлення · $checked", "Refresh failed · $checked")
            items += IconMenuItem(R.drawable.ic_book, source.title, "$unread · $update") { loadEntries(source) }
        }
        showMenu(tr("Підписки на стрічки", "Feed subscriptions"), items)
    }

    private fun enterUrl() {
        val builder = UiTheme.dialogBuilder(activity, theme)
        val colors = UiTheme.palette(theme)
        val context = builder.context
        val urlField = EditText(context).apply {
            hint = "https://"
            contentDescription = tr("URL стрічки", "Feed URL")
            filters = arrayOf(InputFilter.LengthFilter(4096))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(colors.primaryText)
            setHintTextColor(colors.mutedText)
        }
        dialog = UiTheme.showThemedDialog(
            builder.setTitle(tr("Додати стрічку", "Add feed"))
                .setView(LinearLayout(context).apply {
                    setPadding(dp(16), dp(8), dp(16), 0)
                    addView(urlField, LinearLayout.LayoutParams(-1, -2))
                })
                .setNegativeButton(tr("Назад", "Back")) { _, _ -> loadSources() }
                .setOnCancelListener { loadSources() }
                .setPositiveButton(tr("Переглянути", "Preview"), null), theme,
        ).also { box ->
            box.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = try { webImportUrl(urlField.text.toString()) } catch (error: WebImportException) {
                    urlField.error = errorText(error)
                    return@setOnClickListener
                }
                preview(url)
            }
        }
    }

    private fun preview(url: URI) {
        val token = OpdsRequest()
        perform(tr("Завантажуємо стрічку…", "Loading feed…"), ::enterUrl, {
            checkNotNull(WebFeeds.fetch(url, token))
        }, { page ->
            dialog = UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(activity, theme).setTitle(page.title)
                    .setMessage(listOf(url.host,
                        tr("Останні записи", "Recent entries")).plus(page.entries.take(8).map { "• ${it.title}" }).joinToString("\n"))
                    .setNegativeButton(tr("Назад", "Back")) { _, _ -> enterUrl() }
                    .setOnCancelListener { enterUrl() }
                    .setPositiveButton(tr("Підписатися", "Subscribe")) { _, _ ->
                        perform(tr("Зберігаємо підписку…", "Saving subscription…"), ::loadSources,
                            { FeedStore(app).use { it.add(url, page) } }, { loadSources() })
                    }, theme,
            )
        }, token = token, retry = { preview(url) })
    }

    private fun loadEntries(source: FeedSource) = perform(
        tr("Відкриваємо записи…", "Opening entries…"), ::loadSources,
        {
            FeedStore(app).use { store ->
                val current = store.sources().firstOrNull { it.id == source.id }
                current?.let { it to store.entries(it) }
            }
        }, { result -> if (result == null) loadSources() else showEntries(result.first, result.second) },
    )

    private fun showEntries(source: FeedSource, entries: List<CachedFeedEntry>) {
        val items = mutableListOf(
            IconMenuItem(R.drawable.ic_book, tr("Оновити стрічку", "Refresh feed")) { refresh(source) },
            IconMenuItem(R.drawable.ic_delete, tr("Відписатися", "Unsubscribe")) { confirmRemove(source) },
        )
        for (entry in entries) {
            val state = when {
                entry.failed -> tr("Помилка імпорту", "Import failed")
                entry.saved -> tr("Збережено", "Saved")
                entry.seen -> tr("Переглянуто", "Seen")
                else -> tr("Нове", "New")
            }
            val detail = listOf(state, entry.summary).filter(String::isNotBlank).joinToString(" · ")
            items += IconMenuItem(R.drawable.ic_book, entry.title, detail) { open(source, entry) }
        }
        showMenu(source.title, items, tr("До підписок", "All subscriptions"), ::loadSources)
    }

    private fun refresh(source: FeedSource) {
        val token = OpdsRequest()
        perform(tr("Оновлюємо стрічку…", "Refreshing feed…"), { loadEntries(source) }, {
            val page = try {
                WebFeeds.fetch(source.url, token, source.etag, source.modified)
            } catch (error: WebImportException) {
                if (!Thread.currentThread().isInterrupted) FeedStore(app).use { it.refreshFailed(source, error.problem) }
                throw error
            }
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            FeedStore(app).use { it.refreshed(source, page) }
        }, {
            Toast.makeText(activity, tr("Стрічку оновлено.", "Feed refreshed."), Toast.LENGTH_SHORT).show()
            loadEntries(source)
        }, token = token, retry = { refresh(source) })
    }

    private fun open(source: FeedSource, entry: CachedFeedEntry) {
        val token = OpdsRequest()
        perform(tr("Завантажуємо матеріал…", "Loading entry…"), { loadEntries(source) }, {
            try {
                val cached = FeedStore(app).use { it.article(entry) }
                val article = cached ?: entry.url?.let { WebArticles.fetch(it, token) }
                    ?: throw WebImportException(WebProblem.UNSUPPORTED)
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                FeedStore(app).use { it.seen(entry.ref) }
                article
            } catch (error: WebImportException) {
                if (!Thread.currentThread().isInterrupted) FeedStore(app).use { it.failed(entry.ref) }
                throw error
            }
        }, { article ->
            close()
            review(article, entry.ref)
        }, token = token, retry = { open(source, entry) })
    }

    private fun confirmRemove(source: FeedSource) {
        dialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, theme).setTitle(tr("Відписатися?", "Unsubscribe?"))
                .setMessage(tr("Збережені книги залишаться в бібліотеці.", "Saved books will stay in your library."))
                .setNegativeButton(tr("Назад", "Back")) { _, _ -> loadEntries(source) }
                .setOnCancelListener { loadEntries(source) }
                .setPositiveButton(tr("Відписатися", "Unsubscribe")) { _, _ ->
                    perform(tr("Видаляємо підписку…", "Removing subscription…"), ::loadSources,
                        { FeedStore(app).use { it.remove(source) } }, { loadSources() })
                }, theme,
        )
    }

    private fun showMenu(title: String, items: List<IconMenuItem>, backLabel: String? = null, back: (() -> Unit)? = null) {
        val rows = if (backLabel != null && back != null) listOf(IconMenuItem(R.drawable.ic_close, backLabel) { back() }) + items else items
        dialog = UiTheme.showIconMenuDialog(activity, theme, title, rows, cancelLabel = tr("Закрити", "Close"))
    }

    private fun cancel() {
        generation++
        request?.cancel()
        request = null
        task?.cancel(true)
        task = null
    }

    private fun <T> perform(
        message: String,
        back: () -> Unit,
        action: () -> T,
        done: (T) -> Unit,
        token: OpdsRequest? = null,
        retry: (() -> Unit)? = null,
    ) {
        if (closed) return
        cancel()
        dialog?.dismiss()
        val current = generation
        request = token
        fun leave() {
            cancel()
            back()
        }
        dialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, theme).setMessage(message)
                .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> leave() }
                .setOnCancelListener { leave() }, theme,
        )
        val work = OpdsTask(action) { result ->
            activity.runOnUiThread {
                if (closed || current != generation || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                request = null
                task = null
                dialog?.dismiss()
                result.fold(done) { error ->
                    val detail = when {
                        error is WebImportException && error.problem == WebProblem.UNSUPPORTED ->
                            tr("Формат стрічки або матеріал не підтримується.", "The feed format or entry is unsupported.")
                        error is WebImportException -> errorText(error)
                        else -> tr("Не вдалося виконати дію.", "Could not complete the action.")
                    }
                    val failure = UiTheme.dialogBuilder(activity, theme).setMessage(detail)
                        .setNegativeButton(tr("Назад", "Back")) { _, _ -> back() }
                        .setOnCancelListener { back() }
                    retry?.let { again -> failure.setPositiveButton(tr("Спробувати ще раз", "Try again")) { _, _ -> again() } }
                    dialog = UiTheme.showThemedDialog(failure, theme)
                }
            }
        }
        task = work
        try { worker.execute(work) } catch (error: RejectedExecutionException) { work.reject(error) }
    }
}
