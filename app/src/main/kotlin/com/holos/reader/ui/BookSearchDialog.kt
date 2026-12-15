package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.BookSearchHit
import com.holos.reader.epub.BookSearchIndex
import com.holos.reader.epub.EpubSession
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.SpineItem
import com.holos.reader.tts.ReaderPreferences
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-text search dialog across the currently open book (#213, #188).
 */
object BookSearchDialog {

    internal class DialogHandle(
        val dialog: AlertDialog,
        val input: EditText,
        val acuteBox: CheckBox,
        val indexStatusTv: TextView,
        val statusTv: TextView,
        val retryBtn: Button,
        val loadMoreBtn: Button,
        val listView: ListView,
        val hitsProvider: () -> List<BookSearchHit>,
    )

    fun show(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        sessionProvider: () -> EpubSession?,
        onSelectHit: (BookSearchHit) -> Unit,
        initialQuery: String = "",
    ) {
        showInternal(
            activity = activity,
            db = db,
            prefs = prefs,
            book = book,
            sessionProvider = sessionProvider,
            onSelectHit = onSelectHit,
            initialQuery = initialQuery,
        )
    }

    internal fun showInternal(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        sessionProvider: () -> EpubSession?,
        onSelectHit: (BookSearchHit) -> Unit,
        debounceMs: Long = 220L,
        beforeQueryHook: ((query: String, ignoreAcute: Boolean, append: Boolean) -> Unit)? = null,
        afterQueryHook: ((query: String, ignoreAcute: Boolean, append: Boolean) -> Unit)? = null,
        initialQuery: String = "",
    ): DialogHandle {
        val p = UiTheme.readerPalette(prefs)
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()
        fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

        val cancelled = AtomicBoolean(false)
        val pagination = com.holos.reader.epub.SearchPaginationGuard(initialIgnoreAcute = true)
        val indexWorker = Executors.newSingleThreadExecutor()
        val queryWorker = Executors.newSingleThreadExecutor()
        val mainHandler = Handler(Looper.getMainLooper())

        val hits = ArrayList<BookSearchHit>()
        var currentQuery = ""
        var ignoreAcute = true
        var debouncePending = false
        var lastFailedAppend = false
        var lastFailedTailRefresh = false
        var lastIndexedChaptersReported = -1

        val indexStatusTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(p.secondaryText)
            setPadding(0, d(4), 0, d(2))
            text = tr("Підготовка індексу книги…", "Preparing book index…")
        }
        val statusTv = TextView(activity).apply {
            textSize = 12f
            setTextColor(p.secondaryText)
            setPadding(0, d(2), 0, d(6))
            text = ""
        }
        val retryBtn = Button(activity).apply {
            text = tr("Повторити запит", "Retry search")
            visibility = View.GONE
        }

        val input = EditText(activity).apply {
            hint = tr("Пошук у тексті книги…", "Search inside book…")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
            setSingleLine(true)
            textSize = 15f
            background = UiTheme.rounded(p.cardBg, d(12).toFloat(), p.divider, 1)
            setPadding(d(12), d(10), d(12), d(10))
        }

        val acuteBox = CheckBox(activity).apply {
            text = tr("Ігнорувати наголоси (́)", "Ignore stress marks (́)")
            isChecked = true
            setTextColor(p.secondaryText)
            textSize = 12f
        }

        val loadMoreBtn = Button(activity).apply {
            text = tr("Показати ще", "Load more")
            visibility = View.GONE
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = hits.size
            override fun getItem(position: Int): Any = hits[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val box = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(10), d(10), d(10), d(10))
                    addView(TextView(activity).apply {
                        tag = "chapter"
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                    })
                    addView(TextView(activity).apply {
                        tag = "snippet"
                        textSize = 14f
                        maxLines = 3
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, d(3), 0, 0)
                    })
                }
                val item = hits[position]
                box.findViewWithTag<TextView>("chapter").apply {
                    text = "${item.chapterTitle}  •  #${item.spineIndex + 1}"
                    setTextColor(p.accentBlue)
                }
                box.findViewWithTag<TextView>("snippet").apply {
                    text = item.snippet
                    setTextColor(p.primaryText)
                }
                return box
            }
        }

        val listView = ListView(activity).apply {
            this.adapter = adapter
            dividerHeight = 1
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(12), d(16), d(8))
            setBackgroundColor(p.sheetBg)
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(acuteBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(indexStatusTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(statusTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(retryBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, d(300)))
            addView(loadMoreBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }

        val dialog = UiTheme.dialogBuilder(activity, p)
            .setTitle(tr("Пошук у книзі", "Search in book"))
            .setView(container)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        val spine = db.getAllSpineHrefs(book.id).mapIndexed { idx, href -> SpineItem(idx, "s$idx", href, "application/xhtml+xml") }
        val chapterTitles = db.queryToc(book.id).associate { it.spineIndex to it.title }

        fun runQuery(query: String, append: Boolean, tailRefresh: Boolean = false) {
            val q = query.trim()
            retryBtn.visibility = View.GONE
            if (q.length < 2) {
                pagination.invalidateImmediate()
                hits.clear()
                loadMoreBtn.visibility = View.GONE
                loadMoreBtn.isEnabled = true
                statusTv.text = ""
                adapter.notifyDataSetChanged()
                return
            }
            val queryIgnoreAcute = ignoreAcute
            val gen = pagination.beginQuery(q, queryIgnoreAcute, append, tailRefresh = tailRefresh) ?: return
            if (!append) {
                loadMoreBtn.visibility = View.GONE
                loadMoreBtn.isEnabled = true
            } else if (!tailRefresh) {
                loadMoreBtn.isEnabled = false
            }
            val cursorRow = if (append) pagination.nextCursorRowId else 0L
            val cursorOff = if (append) pagination.nextCursorCharOffset else -1
            queryWorker.execute {
                if (cancelled.get() || pagination.currentGeneration() != gen) return@execute
                beforeQueryHook?.invoke(q, queryIgnoreAcute, append)
                if (cancelled.get() || pagination.currentGeneration() != gen) return@execute
                val result = runCatching {
                    BookSearchIndex.searchPage(
                        db = db.readableDatabase,
                        book = book,
                        spine = spine,
                        chapterTitles = chapterTitles,
                        query = q,
                        ignoreCombiningAcute = queryIgnoreAcute,
                        limit = BookSearchIndex.DEFAULT_PAGE_SIZE,
                        afterRowId = cursorRow,
                        afterCharOffset = cursorOff,
                    )
                }
                afterQueryHook?.invoke(q, queryIgnoreAcute, append)
                mainHandler.post {
                    if (cancelled.get() || pagination.currentGeneration() != gen) return@post
                    val err = result.exceptionOrNull()
                    if (err != null) {
                        pagination.failQuery(gen)
                        lastFailedAppend = append
                        lastFailedTailRefresh = tailRefresh
                        loadMoreBtn.isEnabled = true
                        statusTv.text = tr("Помилка пошуку: ${err.message ?: "SQLite"}", "Search error: ${err.message ?: "SQLite"}")
                        retryBtn.visibility = View.VISIBLE
                        return@post
                    }
                    val page = result.getOrThrow()
                    if (!pagination.commitPage(gen, q, queryIgnoreAcute, page.nextCursorRowId, page.nextCursorCharOffset, page.hasMore)) {
                        return@post
                    }
                    if (!append) hits.clear()
                    hits.addAll(page.hits)
                    loadMoreBtn.isEnabled = true
                    loadMoreBtn.visibility = if (pagination.hasMore) View.VISIBLE else View.GONE
                    statusTv.text = if (hits.isEmpty()) {
                        tr("Нічого не знайдено", "No matches found")
                    } else {
                        tr("Знайдено: ${hits.size}${if (pagination.hasMore) "+" else ""}", "Matches: ${hits.size}${if (pagination.hasMore) "+" else ""}")
                    }
                    adapter.notifyDataSetChanged()
                    if (!debouncePending && currentQuery.trim() == q && ignoreAcute == queryIgnoreAcute &&
                        pagination.needsTailRefresh(currentQuery, ignoreAcute)
                    ) {
                        runQuery(currentQuery, append = true, tailRefresh = true)
                    }
                }
            }
        }
        retryBtn.setOnClickListener { runQuery(currentQuery, append = lastFailedAppend, tailRefresh = lastFailedTailRefresh) }

        val debounceRunnable = Runnable {
            debouncePending = false
            runQuery(currentQuery, append = false)
        }

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                currentQuery = s?.toString().orEmpty()
                pagination.invalidateImmediate()
                hits.clear()
                loadMoreBtn.visibility = View.GONE
                loadMoreBtn.isEnabled = true
                retryBtn.visibility = View.GONE
                if (currentQuery.trim().length < 2) {
                    statusTv.text = ""
                }
                adapter.notifyDataSetChanged()
                mainHandler.removeCallbacks(debounceRunnable)
                debouncePending = true
                mainHandler.postDelayed(debounceRunnable, debounceMs)
            }
        })

        acuteBox.setOnCheckedChangeListener { _, checked ->
            ignoreAcute = checked
            mainHandler.removeCallbacks(debounceRunnable)
            debouncePending = false
            pagination.invalidateImmediate()
            hits.clear()
            loadMoreBtn.visibility = View.GONE
            loadMoreBtn.isEnabled = true
            retryBtn.visibility = View.GONE
            adapter.notifyDataSetChanged()
            runQuery(currentQuery, append = false)
        }

        loadMoreBtn.setOnClickListener {
            runQuery(currentQuery, append = true)
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val hit = hits.getOrNull(position) ?: return@setOnItemClickListener
            cancelled.set(true)
            dialog.dismiss()
            onSelectHit(hit)
        }

        dialog.setOnDismissListener {
            cancelled.set(true)
            debouncePending = false
            mainHandler.removeCallbacks(debounceRunnable)
            indexWorker.shutdownNow()
            queryWorker.shutdownNow()
        }

        indexWorker.execute {
            val session = sessionProvider()
            if (session == null) {
                mainHandler.post {
                    if (!cancelled.get()) statusTv.text = tr("Книга недоступна для індексації", "Book unavailable for indexing")
                }
                return@execute
            }
            try {
                BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase,
                    bookId = book.id,
                    contentSha256 = book.contentSha256,
                    parserVersion = book.parserVersion,
                    totalChapters = spine.size,
                    cancelled = cancelled,
                    loadChapterBlocks = { chIdx ->
                        session.borrowZip { zip ->
                            val parsed = EpubStreamingParser.parseChapterWithAnchors(zip, spine[chIdx])
                            if (parsed.missingResource) throw com.holos.reader.epub.MissingChapterResourceException(chIdx)
                            parsed.blocks
                        } ?: throw IllegalStateException("EPUB zip unavailable")
                    },
                    isBookCurrent = {
                        db.getBook(book.id)?.let {
                            it.contentSha256 == book.contentSha256 && it.parserVersion == book.parserVersion
                        } == true
                    },
                    onProgress = { prog ->
                        mainHandler.post {
                            if (!cancelled.get()) {
                                val finishedAll = prog.complete || prog.indexedChapters >= prog.totalChapters
                                indexStatusTv.text = if (prog.missingChapters > 0 && finishedAll) {
                                    tr(
                                        "Індекс неповний (${prog.indexedChapters}/${prog.totalChapters}, пропущено ${prog.missingChapters})",
                                        "Index incomplete (${prog.indexedChapters}/${prog.totalChapters}, missing ${prog.missingChapters})",

                                    )
                                } else if (prog.error != null) {
                                    tr("Помилка індексації: ${prog.error}", "Indexing error: ${prog.error}")
                                } else if (prog.complete) {
                                    tr("Індекс готовий (${prog.totalChapters} розд.)", "Index ready (${prog.totalChapters} ch.)")
                                } else {
                                    tr("Індексація: ${prog.indexedChapters} / ${prog.totalChapters}…", "Indexing: ${prog.indexedChapters} / ${prog.totalChapters}…")
                                }
                                val advanced = prog.indexedChapters > lastIndexedChaptersReported
                                lastIndexedChaptersReported = prog.indexedChapters
                                pagination.onIndexProgress(prog.indexedChapters)
                                if (!debouncePending && currentQuery.trim().length >= 2) {
                                    if (hits.isEmpty() && (advanced || finishedAll)) {
                                        runQuery(currentQuery, append = false)
                                    } else if (pagination.needsTailRefresh(currentQuery, ignoreAcute)) {
                                        runQuery(currentQuery, append = true, tailRefresh = true)
                                    }
                                }
                            }
                        }
                    },
                )
            } catch (_: Exception) {
                // Handled by indexBookIncremental progress callback or cancellation
            }
        }

        if (initialQuery.isNotBlank()) {
            val trimmed = initialQuery.trim().take(120)
            input.setText(trimmed)
            input.setSelection(trimmed.length)
        }
        UiTheme.showThemedDialog(dialog, p)
        return DialogHandle(
            dialog = dialog,
            input = input,
            acuteBox = acuteBox,
            indexStatusTv = indexStatusTv,
            statusTv = statusTv,
            retryBtn = retryBtn,
            loadMoreBtn = loadMoreBtn,
            listView = listView,
            hitsProvider = { hits.toList() },
        )
    }
}
