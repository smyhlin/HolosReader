package com.holos.reader.ui

import android.app.Activity
import android.view.View
import android.widget.TextView
import com.holos.reader.R
import com.holos.reader.tts.ModelDownloadService
import com.holos.reader.tts.ReaderTheme

internal class DownloadQueueView(
    private val activity: Activity,
    private val theme: () -> ReaderTheme,
) : TextView(activity) {
    init {
        val padding = (12 * resources.displayMetrics.density).toInt()
        textSize = 13f
        minHeight = (48 * resources.displayMetrics.density).toInt()
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(padding, padding, padding, padding)
        setOnClickListener {
            val items = buildList {
                ModelDownloadService.activeDownload?.takeUnless { ModelDownloadService.status?.cancelling == true }?.let { active ->
                    add(IconMenuItem(
                        R.drawable.ic_close,
                        active.title,
                        AppStrings.t(activity, "Скасувати поточне завантаження", "Cancel active download"),
                    ) { ModelDownloadService.cancelActive(active.key) })
                }
                addAll(ModelDownloadService.queuedDownloads.map { entry ->
                IconMenuItem(
                    R.drawable.ic_delete,
                    entry.title,
                    AppStrings.t(activity, "Прибрати з черги", "Remove from queue"),
                ) { ModelDownloadService.removeQueued(entry.key) }
                })
            }
            if (items.isNotEmpty()) {
                UiTheme.showIconMenuDialog(
                    activity,
                    theme(),
                    AppStrings.t(activity, "Завантаження", "Downloads"),
                    items,
                    cancelLabel = AppStrings.t(activity, "Закрити", "Close"),
                )
            }
        }
        render(ModelDownloadService.queuedDownloads)
    }

    fun render(entries: List<ModelDownloadService.QueuedDownload>) {
        val palette = UiTheme.palette(theme())
        val active = ModelDownloadService.activeDownload
        val status = ModelDownloadService.status
        text = buildList {
            if (active != null) {
                add(if (status?.cancelling == true) AppStrings.t(activity, "Скасування…", "Cancelling…") else active.title)
                status?.percent?.let { add("$it%") }
            }
            if (entries.isNotEmpty()) add(AppStrings.t(activity, "У черзі: ${entries.size}", "Queued: ${entries.size}"))
        }.joinToString(" · ")
        isEnabled = entries.isNotEmpty() || (active != null && status?.cancelling != true)
        contentDescription = text.toString() + ". " + AppStrings.t(activity, "Керувати завантаженнями", "Manage downloads")
        setTextColor(palette.primaryText)
        background = UiTheme.rounded(palette.cardBg, 10 * resources.displayMetrics.density)
        visibility = if (entries.isEmpty() && active == null) View.GONE else View.VISIBLE
    }
}
