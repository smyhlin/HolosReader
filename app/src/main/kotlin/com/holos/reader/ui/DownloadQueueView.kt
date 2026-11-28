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
        setPadding(padding, padding, padding, padding)
        setOnClickListener {
            val items = ModelDownloadService.queuedDownloads.map { entry ->
                IconMenuItem(
                    R.drawable.ic_delete,
                    entry.title,
                    AppStrings.t(activity, "Прибрати з черги", "Remove from queue"),
                ) { ModelDownloadService.removeQueued(entry.key) }
            }
            if (items.isNotEmpty()) {
                UiTheme.showIconMenuDialog(
                    activity,
                    theme(),
                    AppStrings.t(activity, "Черга завантажень", "Download queue"),
                    items,
                    cancelLabel = AppStrings.t(activity, "Закрити", "Close"),
                )
            }
        }
        render(ModelDownloadService.queuedDownloads)
    }

    fun render(entries: List<ModelDownloadService.QueuedDownload>) {
        val palette = UiTheme.palette(theme())
        text = AppStrings.t(activity, "У черзі: ${entries.size}", "Queued: ${entries.size}")
        setTextColor(palette.primaryText)
        background = UiTheme.rounded(palette.cardBg, 10 * resources.displayMetrics.density)
        visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
    }
}
