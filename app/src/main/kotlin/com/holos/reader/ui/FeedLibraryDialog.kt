package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.epub.BookDatabase
import com.holos.reader.opds.OpdsRequest
import com.holos.reader.opds.OpdsTask
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.web.AcquisitionPlan
import com.holos.reader.web.CachedFeedEntry
import com.holos.reader.web.ChapterRevisionDiff
import com.holos.reader.web.ChapterRevisionDiffer
import com.holos.reader.web.FeedRef
import com.holos.reader.web.FeedSource
import com.holos.reader.web.FeedStore
import com.holos.reader.web.QueueRunReport
import com.holos.reader.web.SerialQueueSummaryFormatter
import com.holos.reader.web.SerialAcquisitionPlanner
import com.holos.reader.web.SerialChapterStatus
import com.holos.reader.web.SerialChapterLabels
import com.holos.reader.web.SerialChapterBrowser
import com.holos.reader.web.SerialChapterFilter
import com.holos.reader.web.SerialQueueEngine
import com.holos.reader.web.SerialQueueItem
import com.holos.reader.web.SerialQueueStatus
import com.holos.reader.web.WebArticle
import com.holos.reader.web.WebArticles
import com.holos.reader.web.WebFeeds
import com.holos.reader.web.WebImportException
import com.holos.reader.web.WebProblem
import com.holos.reader.web.computeEditionDigest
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
    private val onLibraryChanged: () -> Unit = {},
) {
    private val app = activity.applicationContext
    private val allowLoopbackHttp: Boolean = app.packageName.endsWith(".diagnostic")
    private var dialog: AlertDialog? = null
    private var task: OpdsTask<*>? = null
    private var request: OpdsRequest? = null
    private var activeQueueEngine: SerialQueueEngine? = null
    private var generation = 0L
    private var closed = false
    private var entriesSourceId: Long = -1L
    private var entriesPageIndex: Int = 0
    private var entriesFilter: SerialChapterFilter = SerialChapterFilter.ALL

    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    fun show() = loadSources()

    fun close() {
        closed = true
        cancel()
        dialog?.dismiss()
        dialog = null
    }

    private fun reconcileOrphanedFeedBindings(store: FeedStore) {
        val installedIds = runCatching {
            BookDatabase(app).use { it.getInstalledBookIds() }
        }.getOrNull() ?: return
        store.reconcileOrphanedBookBindings(installedIds)
    }

    private fun loadSources() = perform(
        tr("Відкриваємо підписки…", "Opening subscriptions…"), ::close,
        {
            FeedStore(app).use { store ->
                store.recoverInterruptedQueue()
                reconcileOrphanedFeedBindings(store)
                store.sources()
            }
        }, ::showSources,
    )

    private fun showSources(sources: List<FeedSource>) {
        val items = mutableListOf(IconMenuItem(R.drawable.ic_add, tr("Додати стрічку", "Add feed")) { enterUrl() })
        for (source in sources) {
            val parts = mutableListOf(tr("Нових: ${source.unread}", "New: ${source.unread}"))
            if (source.revisedCount > 0) {
                parts += tr("Оновлень: ${source.revisedCount}", "Revisions: ${source.revisedCount}")
            }
            if (source.activeQueueCount > 0) {
                parts += tr("У черзі: ${source.activeQueueCount}", "Queued: ${source.activeQueueCount}")
            }
            val checked = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(source.checkedAt))
            parts += if (source.error == null) tr("Перевірено $checked", "Checked $checked")
            else tr("Помилка оновлення · $checked", "Refresh failed · $checked")
            items += IconMenuItem(R.drawable.ic_book, source.title, parts.joinToString(" · ")) { loadEntries(source) }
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
                val url = try { webImportUrl(urlField.text.toString(), allowLoopbackHttp) } catch (error: WebImportException) {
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
            checkNotNull(WebFeeds.fetch(url, token, allowLoopbackHttp = allowLoopbackHttp))
        }, { page ->
            val previewHeader = buildString {
                append(url.host)
                append(" · ").append(tr("Розділів: ${page.entries.size}", "Chapters: ${page.entries.size}"))
                if (page.duplicateCount > 0) {
                    append(" · ").append(tr("Дублікатів пропущено: ${page.duplicateCount}", "Duplicates skipped: ${page.duplicateCount}"))
                }
            }
            dialog = UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(activity, theme).setTitle(page.title)
                    .setMessage(listOf(previewHeader, tr("Останні записи", "Recent entries"))
                        .plus(page.entries.take(8).map { "• ${it.title}" }).joinToString("\n"))
                    .setNegativeButton(tr("Назад", "Back")) { _, _ -> enterUrl() }
                    .setOnCancelListener { enterUrl() }
                    .setPositiveButton(tr("Підписатися", "Subscribe")) { _, _ ->
                        perform(tr("Зберігаємо підписку…", "Saving subscription…"), ::loadSources,
                            { FeedStore(app).use { it.add(url, page) } }, { loadSources() })
                    }, theme,
            )
        }, token = token, retry = { preview(url) })
    }

    private fun loadEntries(source: FeedSource, resetNavigation: Boolean = false) {
        if (resetNavigation || source.id != entriesSourceId) {
            entriesSourceId = source.id
            entriesPageIndex = 0
            entriesFilter = SerialChapterFilter.ALL
        }
        perform(
            tr("Відкриваємо записи…", "Opening entries…"), ::loadSources,
            {
                FeedStore(app).use { store ->
                    reconcileOrphanedFeedBindings(store)
                    val current = store.sources().firstOrNull { it.id == source.id }
                    current?.let { Triple(it, store.entries(it), store.listItems(it.id)) }
                }
            }, { result ->
                if (result == null) loadSources() else showEntries(result.first, result.second, result.third)
            },
        )
    }

    private fun showEntries(source: FeedSource, entries: List<CachedFeedEntry>, queueItems: List<SerialQueueItem>) {
        val activeQueue = queueItems.count {
            it.status in setOf(SerialQueueStatus.QUEUED, SerialQueueStatus.RUNNING, SerialQueueStatus.WAITING_RETRY, SerialQueueStatus.PAUSED_OFFLINE)
        }
        val pageSize = SerialChapterBrowser.DEFAULT_PAGE_SIZE
        val page = SerialChapterBrowser.page(
            all = entries,
            pageIndex = entriesPageIndex,
            pageSize = pageSize,
            filter = entriesFilter,
            isRevised = { it.saved && (it.status == SerialChapterStatus.REVISED || it.status == SerialChapterStatus.RENAMED) },
        )
        entriesPageIndex = page.pageIndex
        entriesFilter = page.filter

        val items = mutableListOf(
            IconMenuItem(R.drawable.ic_book, tr("Оновити стрічку", "Refresh feed")) { refresh(source) },
            IconMenuItem(
                R.drawable.ic_download,
                tr("Запланувати офлайн-завантаження", "Plan offline download"),
                tr("Вибрати нові розділи без перезапису збережених", "Queue new chapters without overwriting saved ones"),
            ) { showPlannedAcquisition(source) },
            IconMenuItem(
                R.drawable.ic_download,
                tr("Офлайн-черга ($activeQueue)", "Offline queue ($activeQueue)"),
                tr("Стан, пауза, повтор і скасування завантажень", "Inspect, resume, retry, or cancel queued chapters"),
            ) { showQueueDialog(source) },
            IconMenuItem(R.drawable.ic_delete, tr("Відписатися", "Unsubscribe")) { confirmRemove(source) },
        )
        if (page.revisedTotal > 0) {
            if (page.filter == SerialChapterFilter.ALL) {
                items += IconMenuItem(
                    R.drawable.ic_book,
                    tr("Лише оновлені (${page.revisedTotal})", "Revised only (${page.revisedTotal})"),
                    tr("Переглянути збережені розділи зі змінами", "Jump directly to saved chapters with revisions"),
                ) {
                    entriesFilter = SerialChapterFilter.REVISED
                    entriesPageIndex = 0
                    showEntries(source, entries, queueItems)
                }
            } else {
                items += IconMenuItem(
                    R.drawable.ic_book,
                    tr("Показати всі розділи (${entries.size})", "Show all chapters (${entries.size})"),
                ) {
                    entriesFilter = SerialChapterFilter.ALL
                    entriesPageIndex = 0
                    showEntries(source, entries, queueItems)
                }
            }
        }

        fun prevPageItem(): IconMenuItem {
            val prevStart = (page.pageIndex - 1) * pageSize + 1
            val prevEnd = page.pageIndex * pageSize
            return IconMenuItem(
                R.drawable.ic_book,
                tr("Попередні розділи ($prevStart–$prevEnd)", "Previous chapters ($prevStart–$prevEnd)"),
                tr("Сторінка ${page.pageIndex} з ${page.totalPages}", "Page ${page.pageIndex} of ${page.totalPages}"),
            ) {
                entriesPageIndex = page.pageIndex - 1
                showEntries(source, entries, queueItems)
            }
        }

        fun nextPageItem(): IconMenuItem {
            val nextStart = (page.pageIndex + 1) * pageSize + 1
            val nextEnd = ((page.pageIndex + 2) * pageSize).coerceAtMost(page.totalMatching)
            return IconMenuItem(
                R.drawable.ic_book,
                tr("Наступні розділи ($nextStart–$nextEnd)", "Next chapters ($nextStart–$nextEnd)"),
                tr("Сторінка ${page.pageIndex + 2} з ${page.totalPages}", "Page ${page.pageIndex + 2} of ${page.totalPages}"),
            ) {
                entriesPageIndex = page.pageIndex + 1
                showEntries(source, entries, queueItems)
            }
        }

        if (page.hasPrev) items += prevPageItem()
        if (page.hasNext) items += nextPageItem()

        val queueByKey = queueItems.associateBy { it.entryKey }
        for (entry in page.items) {
            val q = queueByKey[entry.ref.key]
            val state = tr(
                SerialChapterLabels.statusLabel(
                    status = entry.status,
                    saved = entry.saved,
                    seen = entry.seen,
                    failed = entry.failed,
                    queueStatus = q?.status,
                    retryAfterMs = q?.retryAfterMs,
                    isUkrainian = true,
                ),
                SerialChapterLabels.statusLabel(
                    status = entry.status,
                    saved = entry.saved,
                    seen = entry.seen,
                    failed = entry.failed,
                    queueStatus = q?.status,
                    retryAfterMs = q?.retryAfterMs,
                    isUkrainian = false,
                ),
            )
            val detail = listOf("#${entry.chapterOrder + 1}", state, entry.summary).filter(String::isNotBlank).joinToString(" · ")
            items += IconMenuItem(R.drawable.ic_book, entry.title, detail) {
                if (entry.saved && (entry.status == SerialChapterStatus.REVISED || entry.status == SerialChapterStatus.RENAMED)) {
                    openRevisionDiff(source, entry)
                } else {
                    open(source, entry)
                }
            }
        }
        if (page.hasPrev) items += prevPageItem()
        if (page.hasNext) items += nextPageItem()

        val title = when {
            page.filter == SerialChapterFilter.REVISED ->
                "${source.title} · ${tr("Оновлені", "Revised")} (${page.totalMatching})"
            page.totalPages > 1 ->
                "${source.title} (${page.startOffset + 1}–${page.endOffsetExclusive} / ${page.totalMatching})"
            else -> source.title
        }
        showMenu(title, items, tr("До підписок", "All subscriptions"), ::loadSources)
    }

    private fun refresh(source: FeedSource) {
        val token = OpdsRequest()
        perform(tr("Оновлюємо стрічку…", "Refreshing feed…"), { loadEntries(source) }, {
            val page = try {
                WebFeeds.fetch(source.url, token, source.etag, source.modified, allowLoopbackHttp = allowLoopbackHttp)
            } catch (error: WebImportException) {
                if (!Thread.currentThread().isInterrupted) FeedStore(app).use { it.refreshFailed(source, error.problem) }
                throw error
            }
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            FeedStore(app).use { it.refreshed(source, page) }
        }, { summary ->
            val toast = if (summary == null) {
                tr("Стрічка без змін.", "Feed up to date (304).")
            } else {
                tr(
                    "Оновлено: +${summary.newCount} нових, ${summary.revisedCount} змінено, ${summary.renamedCount} перейменовано, ${summary.removedCount} видалено.",
                    "Refreshed: +${summary.newCount} new, ${summary.revisedCount} revised, ${summary.renamedCount} renamed, ${summary.removedCount} removed.",
                )
            }
            Toast.makeText(activity, toast, Toast.LENGTH_LONG).show()
            loadEntries(source)
        }, token = token, retry = { refresh(source) })
    }

    private fun showPlannedAcquisition(source: FeedSource) {
        perform(
            tr("Готуємо план завантаження…", "Planning acquisition…"),
            { loadEntries(source) },
            {
                FeedStore(app).use { store ->
                    reconcileOrphanedFeedBindings(store)
                    store.planAcquisition(source)
                }
            },
            { plan -> renderPlanDialog(source, plan) },
        )
    }

    private fun renderPlanDialog(source: FeedSource, plan: AcquisitionPlan) {
        val msg = buildString {
            append(tr("Заплановано до завантаження: ${plan.toQueue.size}", "Planned to download: ${plan.toQueue.size}"))
            append('\n').append(tr("Вже збережено (пропущено): ${plan.alreadySavedSkipped.size}", "Already saved (skipped): ${plan.alreadySavedSkipped.size}"))
            if (plan.revisionsNeedingReview.isNotEmpty()) {
                append('\n').append(tr("Змінені розділи (потребують перегляду змін): ${plan.revisionsNeedingReview.size}", "Revised chapters (review diff before replacing): ${plan.revisionsNeedingReview.size}"))
            }
            if (plan.removedSkipped.isNotEmpty()) {
                append('\n').append(tr("Видалені зі стрічки (збережено локально): ${plan.removedSkipped.size}", "Removed from feed (kept locally): ${plan.removedSkipped.size}"))
            }
            if (plan.boundedDeferredCount > 0) {
                append('\n').append(tr("Відкладено через ліміт черги: ${plan.boundedDeferredCount}", "Deferred by queue bound: ${plan.boundedDeferredCount}"))
            }
            append('\n').append(tr("Очікуваних HTTP-запитів: ${plan.estimatedHttpRequests} · пауза ${plan.pacingIntervalMs} мс", "Estimated HTTP requests: ${plan.estimatedHttpRequests} · pacing ${plan.pacingIntervalMs} ms"))
            if (plan.toQueue.isNotEmpty()) {
                append("\n\n")
                plan.toQueue.take(6).forEach { append("• ").append(it.title).append('\n') }
                if (plan.toQueue.size > 6) append("… +${plan.toQueue.size - 6}")
            }
        }.trim()
        val builder = UiTheme.dialogBuilder(activity, theme)
            .setTitle(tr("План офлайн-завантаження", "Planned acquisition"))
            .setMessage(msg)
            .setNegativeButton(tr("Назад", "Back")) { _, _ -> loadEntries(source) }
            .setOnCancelListener { loadEntries(source) }
        if (plan.revisionsNeedingReview.isNotEmpty()) {
            builder.setNeutralButton(
                tr("Переглянути оновлені (${plan.revisionsNeedingReview.size})", "Review revised (${plan.revisionsNeedingReview.size})"),
            ) { _, _ ->
                entriesSourceId = source.id
                entriesFilter = SerialChapterFilter.REVISED
                entriesPageIndex = 0
                loadEntries(source)
            }
        }
        if (plan.toQueue.isNotEmpty()) {
            builder.setPositiveButton(tr("Додати в чергу і почати", "Queue & start")) { _, _ ->
                enqueueAndRun(source, plan.toQueue.map { it.entryKey })
            }
        }
        dialog = UiTheme.showThemedDialog(builder, theme)
    }

    private fun enqueueAndRun(source: FeedSource, entryKeys: List<String>) {
        perform(
            tr("Завантажуємо офлайн-чергу…", "Running offline queue…"),
            {
                activeQueueEngine?.stop()
                loadEntries(source)
            },
            {
                FeedStore(app).use { store ->
                    store.enqueue(
                        sourceId = source.id,
                        entryKeys = entryKeys,
                        replaceExisting = false,
                        maxQueueSize = SerialAcquisitionPlanner.DEFAULT_MAX_QUEUE_SIZE,
                        nowMs = System.currentTimeMillis(),
                    )
                    runQueueDrain(store, source.pacingMs)
                }
            },
            { report ->
                onLibraryChanged()
                val text = tr(
                    SerialQueueSummaryFormatter.format(report, isUkrainian = true),
                    SerialQueueSummaryFormatter.format(report, isUkrainian = false),
                )
                Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
                loadEntries(source)
            },
        )
    }

    private fun runQueueDrain(store: FeedStore, pacingMs: Long): QueueRunReport {
        val db = BookDatabase(app)
        val engine = SerialQueueEngine(
            backend = store,
            fetchAndSave = { item, req ->
                val cached = store.entry(FeedRef(item.sourceId, item.entryKey))
                    ?: throw WebImportException(WebProblem.UNSUPPORTED)
                val article = store.article(cached)
                    ?: cached.url?.let { WebArticles.fetch(it, req, allowLoopbackHttp = allowLoopbackHttp) }
                    ?: throw WebImportException(WebProblem.UNSUPPORTED)
                if (Thread.currentThread().isInterrupted || req.isCancelled()) {
                    throw java.io.InterruptedIOException()
                }
                val title = cached.title.ifBlank { article.title }
                val snapshot = ChapterRevisionDiffer.snapshotFromArticle(article)
                val digest = cached.remoteEditionDigest
                    ?: computeEditionDigest(title, cached.summary, snapshot, cached.updatedAt)
                val exclusive = item.replaceExisting && !cached.savedBookId.isNullOrBlank() &&
                    store.isExclusiveBookOwner(cached.ref, cached.savedBookId)
                val (book, duplicate) = if (exclusive) {
                    db.replaceReviewedArticle(cached.savedBookId!!, article, title, article.blocks) to false
                } else {
                    db.importReviewedArticle(article, title, article.blocks, deduplicate = !item.replaceExisting)
                }
                store.savedWithBook(cached.ref, book.id, digest, title, snapshot, exclusiveOwner = !duplicate)
            },
            minSourcePacingMs = pacingMs,
        )
        activeQueueEngine = engine
        return try {
            engine.drain(waitForRetryDelays = true, maxSingleWaitMs = 15_000L)
        } finally {
            if (activeQueueEngine === engine) activeQueueEngine = null
        }
    }

    private fun showQueueDialog(source: FeedSource) {
        perform(
            tr("Відкриваємо чергу…", "Opening queue…"),
            { loadEntries(source) },
            {
                FeedStore(app).use { store ->
                    store.recoverInterruptedQueue()
                    store.listItems(source.id)
                }
            },
            { items ->
                val menuItems = mutableListOf(
                    IconMenuItem(R.drawable.ic_download, tr("Відновити / запустити чергу", "Resume queue")) {
                        perform(
                            tr("Відновлюємо офлайн-чергу…", "Resuming offline queue…"),
                            {
                                activeQueueEngine?.stop()
                                showQueueDialog(source)
                            },
                            {
                                FeedStore(app).use { store ->
                                    store.resumePausedOffline(source.id)
                                    runQueueDrain(store, source.pacingMs)
                                }
                            },
                            {
                                onLibraryChanged()
                                showQueueDialog(source)
                            },
                        )
                    },
                    IconMenuItem(R.drawable.ic_close, tr("Скасувати всю чергу", "Cancel all queued")) {
                        perform(
                            tr("Скасовуємо чергу…", "Cancelling queue…"),
                            { loadEntries(source) },
                            {
                                activeQueueEngine?.cancelSource(source.id)
                                FeedStore(app).use { it.cancelSource(source.id, System.currentTimeMillis()) }
                            },
                            { loadEntries(source) },
                        )
                    },
                )
                for (q in items) {
                    val subtitle = buildString {
                        append(q.status.name)
                        if (q.attemptCount > 0) append(" · #${q.attemptCount}")
                        q.retryAfterMs?.let { append(" · Retry-After ${it / 1000L}s") }
                        q.lastError?.let { append(" · $it") }
                    }
                    menuItems += IconMenuItem(R.drawable.ic_book, q.title, subtitle) {
                        if (q.status in setOf(SerialQueueStatus.QUEUED, SerialQueueStatus.RUNNING, SerialQueueStatus.WAITING_RETRY, SerialQueueStatus.PAUSED_OFFLINE)) {
                            perform(
                                tr("Скасовуємо елемент…", "Cancelling item…"),
                                { showQueueDialog(source) },
                                { FeedStore(app).use { it.cancelItem(q.id, System.currentTimeMillis()) } },
                                { showQueueDialog(source) },
                            )
                        } else {
                            showQueueDialog(source)
                        }
                    }
                }
                showMenu(tr("Офлайн-черга · ${source.title}", "Offline queue · ${source.title}"), menuItems, tr("До розділів", "Back to chapters")) {
                    loadEntries(source)
                }
            },
        )
    }

    private fun openRevisionDiff(source: FeedSource, entry: CachedFeedEntry) {
        val token = OpdsRequest()
        perform(tr("Порівнюємо редакції…", "Comparing revisions…"), { loadEntries(source) }, {
            val candidate = FeedStore(app).use { it.article(entry) }
                ?: entry.url?.let { WebArticles.fetch(it, token, allowLoopbackHttp = allowLoopbackHttp) }
                ?: throw WebImportException(WebProblem.UNSUPPORTED)
            val diff = FeedStore(app).use { it.chapterRevisionDiff(entry, candidate) }
            candidate to diff
        }, { (candidate, diff) ->
            showRevisionDiffDialog(source, entry, candidate, diff)
        }, token = token, retry = { openRevisionDiff(source, entry) })
    }

    private fun showRevisionDiffDialog(
        source: FeedSource,
        entry: CachedFeedEntry,
        candidate: WebArticle,
        diff: ChapterRevisionDiff,
    ) {
        val context = UiTheme.dialogBuilder(activity, theme).context
        val colors = UiTheme.palette(theme)
        val body = TextView(context).apply {
            text = buildString {
                append(tr("Збережений розділ не змінено. Перегляньте відмінності перед заміною:", "Your saved chapter is untouched. Review changes before replacing:"))
                append("\n\n")
                append(diff.formatSummary(maxPreviewLines = 10))
            }
            setTextColor(colors.primaryText)
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        dialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, theme)
                .setTitle(tr("Зміни в розділі", "Chapter revision diff"))
                .setView(ScrollView(context).apply { addView(body) })
                .setNegativeButton(tr("Залишити збережений", "Keep existing")) { _, _ -> loadEntries(source) }
                .setOnCancelListener { loadEntries(source) }
                .setPositiveButton(tr("Замінити розділ", "Replace chapter")) { _, _ ->
                    replaceChapter(source, entry, candidate)
                },
            theme,
        )
    }

    private fun replaceChapter(source: FeedSource, entry: CachedFeedEntry, candidate: WebArticle) {
        perform(tr("Оновлюємо збережений розділ…", "Replacing chapter…"), { loadEntries(source) }, {
            val db = BookDatabase(app)
            val title = entry.title.ifBlank { candidate.title }
            val snapshot = ChapterRevisionDiffer.snapshotFromArticle(candidate)
            val digest = entry.remoteEditionDigest
                ?: computeEditionDigest(title, entry.summary, snapshot, entry.updatedAt)
            val exclusive = !entry.savedBookId.isNullOrBlank() &&
                FeedStore(app).use { it.isExclusiveBookOwner(entry.ref, entry.savedBookId) }
            val (book, duplicate) = if (exclusive) {
                db.replaceReviewedArticle(entry.savedBookId!!, candidate, title, candidate.blocks) to false
            } else {
                db.importReviewedArticle(candidate, title, candidate.blocks, deduplicate = false)
            }
            FeedStore(app).use { it.savedWithBook(entry.ref, book.id, digest, title, snapshot, exclusiveOwner = !duplicate) }
        }, {
            onLibraryChanged()
            Toast.makeText(activity, tr("Розділ оновлено.", "Chapter replaced."), Toast.LENGTH_SHORT).show()
            loadEntries(source)
        })
    }

    private fun open(source: FeedSource, entry: CachedFeedEntry) {
        val token = OpdsRequest()
        perform(tr("Завантажуємо матеріал…", "Loading entry…"), { loadEntries(source) }, {
            try {
                val cached = FeedStore(app).use { it.article(entry) }
                val article = cached ?: entry.url?.let { WebArticles.fetch(it, token, allowLoopbackHttp = allowLoopbackHttp) }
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
        activeQueueEngine?.stop()
        activeQueueEngine = null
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
