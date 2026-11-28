package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import com.holos.reader.epub.BookRecord
import com.holos.reader.opds.OpdsClient
import com.holos.reader.opds.OpdsEntry
import com.holos.reader.opds.OpdsFeed
import com.holos.reader.opds.requireHttps
import com.holos.reader.tts.ReaderTheme
import java.io.InputStream
import java.net.URI
import java.util.concurrent.ExecutorService

internal class OpdsLibraryDialog(
    private val activity: Activity,
    private val theme: ReaderTheme,
    private val worker: ExecutorService,
    private val importEpub: (InputStream, String) -> BookRecord,
    private val refreshLibrary: () -> Unit,
) {
    private val preferences = activity.getSharedPreferences("opds_catalogs", Context.MODE_PRIVATE)

    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

    private fun builder(title: String): AlertDialog.Builder =
        UiTheme.dialogBuilder(activity, theme).setTitle(title)

    private fun AlertDialog.Builder.showThemed(): AlertDialog = UiTheme.showThemedDialog(this, theme)

    fun show() {
        val saved = preferences.getStringSet("urls", emptySet()).orEmpty().sorted()
        val choices = saved + tr("Додати каталог", "Add catalog")
        builder(tr("Каталоги OPDS", "OPDS catalogs"))
            .setItems(choices.toTypedArray()) { _, index -> sourceForm(saved.getOrNull(index)) }
            .setNegativeButton(tr("Закрити", "Close"), null)
            .showThemed()
    }

    private fun sourceForm(saved: String?) {
        val url = field(tr("HTTPS-адреса OPDS", "OPDS HTTPS URL"), InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(saved.orEmpty())
        }
        val user = field(tr("Ім’я користувача (необов’язково)", "Username (optional)"))
        val password = field(tr("Пароль (необов’язково)", "Password (optional)"), InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val remember = CheckBox(activity).apply {
            text = tr("Зберегти HTTPS-адресу без параметрів", "Remember HTTPS URL without query parameters")
            isChecked = saved != null
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            listOf(url, user, password, remember).forEach { addView(it) }
        }
        val dialog = builder(tr("Підключення до каталогу", "Connect to catalog"))
            .setView(form)
            .setPositiveButton(tr("Відкрити", "Open"), null)
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> show() }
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
            load({ client.feed(address) }, { sourceForm(saved) }) { feed ->
                if (rememberAddress) updateSaved(add = address.toASCIIString(), remove = saved)
                openFeed(client, feed, ::show)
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
    }

    private class Choice(val label: String, val select: () -> Unit)

    private fun openFeed(client: OpdsClient, feed: OpdsFeed, back: () -> Unit) {
        fun current() = openFeed(client, feed, back)
        val choices = buildList {
            feed.search?.let { description ->
                add(Choice(tr("Пошук у каталозі", "Search catalog")) {
                    val input = field(tr("Пошуковий запит", "Search query"))
                    builder(tr("Пошук у каталозі", "Search catalog"))
                        .setView(input)
                        .setPositiveButton(tr("Шукати", "Search")) { _, _ ->
                            val query = input.text.toString().trim()
                            if (query.isEmpty()) current()
                            else load({ client.search(description, query) }, ::current) { openFeed(client, it, ::current) }
                        }
                        .setNegativeButton(tr("Назад", "Back")) { _, _ -> current() }
                        .showThemed()
                })
            }
            feed.entries.forEach { entry ->
                val label = listOf(entry.title, entry.authors.joinToString(", ")).filter(String::isNotBlank).joinToString("\n")
                add(Choice(label) { openEntry(client, entry, ::current) })
            }
            feed.next?.let { next ->
                add(Choice(tr("Наступна сторінка", "Next page")) {
                    load({ client.feed(next) }, ::current) { openFeed(client, it, ::current) }
                })
            }
        }
        builder(feed.title.ifBlank { tr("Каталог OPDS", "OPDS catalog") })
            .apply {
                if (choices.isEmpty()) setMessage(tr("На цій сторінці немає доступних EPUB або підкаталогів.", "This page has no available EPUBs or subcatalogs."))
                else setItems(choices.map { it.label }.toTypedArray()) { _, index -> choices[index].select() }
            }
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> back() }
            .setOnCancelListener { back() }
            .showThemed()
    }

    private fun openEntry(client: OpdsClient, entry: OpdsEntry, back: () -> Unit) {
        val epub = entry.epub
        val catalog = entry.catalog
        if (epub == null && catalog != null) {
            load({ client.feed(catalog) }, back) { openFeed(client, it, back) }
            return
        }
        builder(entry.title)
            .setMessage((entry.authors + listOfNotNull(entry.summary)).joinToString("\n").ifBlank { tr("Формат EPUB", "EPUB format") })
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> back() }
            .setOnCancelListener { back() }
            .apply {
                if (epub != null) setPositiveButton(tr("Додати EPUB", "Add EPUB")) { _, _ ->
                    load({ client.acquire(epub) { input -> importEpub(input, entry.title) } }, back) {
                        refreshLibrary()
                        Toast.makeText(activity, tr("EPUB доступний у бібліотеці", "EPUB is available in the library"), Toast.LENGTH_SHORT).show()
                        back()
                    }
                }
                if (catalog != null) setNeutralButton(tr("Відкрити каталог", "Browse catalog")) { _, _ ->
                    load({ client.feed(catalog) }, back) { openFeed(client, it, back) }
                }
            }
            .showThemed()
    }

    private fun <T> load(action: () -> T, back: () -> Unit, done: (T) -> Unit) {
        val pending = builder(tr("Завантаження…", "Loading…"))
            .setView(ProgressBar(activity))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .showThemed()
        val job = worker.submit {
            val result = try {
                Result.success(action())
            } catch (error: Exception) {
                Result.failure(error)
            }
            activity.runOnUiThread {
                if (!pending.isShowing || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                pending.dismiss()
                result.fold(done) {
                    builder(tr("Помилка OPDS", "OPDS error"))
                        .setMessage(tr(
                            "Перевірте HTTPS-адресу, доступ і формат каталогу або EPUB.",
                            "Check the HTTPS address, access, and catalog or EPUB format.",
                        ))
                        .setPositiveButton(tr("Назад", "Back")) { _, _ -> back() }
                        .setOnCancelListener { back() }
                        .showThemed()
                }
            }
        }
        fun cancel() {
            job.cancel(true)
            if (!activity.isFinishing && !activity.isDestroyed) back()
        }
        pending.setOnCancelListener { cancel() }
        pending.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            pending.dismiss()
            cancel()
        }
    }
}
