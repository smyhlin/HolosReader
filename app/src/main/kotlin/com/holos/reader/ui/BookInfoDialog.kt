package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationAccessibilityMetadata
import com.holos.reader.epub.ReaderAccessibilitySemantics
import com.holos.reader.tts.ReaderTheme
import java.util.Locale

/**
 * Discoverable Book Info & Publication Accessibility dialog (#209).
 *
 * Clearly distinguishes publisher-declared EPUB Accessibility 1.1 metadata
 * (accessMode, accessibilityFeature, accessibilityHazard, accessibilitySummary)
 * from absent publisher declarations, and scales cleanly at 200% font scale in
 * portrait and landscape.
 */
object BookInfoDialog {

    fun show(
        activity: Activity,
        theme: ReaderTheme,
        book: BookRecord,
        fileSizeBytes: Long,
        accessibilityMetadata: PublicationAccessibilityMetadata?,
        onDismiss: (() -> Unit)? = null,
        onEditMetadata: (() -> Unit)? = null,
        collectionNames: String? = null,
    ): AlertDialog {
        val en = AppStrings.isEnglish(activity)
        val p = UiTheme.palette(theme)
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, enText: String): String = if (en) enText else uk

        val dialogTitle = tr("Інформація про книгу", "Book Info")
        val report = ReaderAccessibilitySemantics.formatPublicationAccessibility(accessibilityMetadata, en = en)

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(18), d(16), d(18), d(12))
            if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = dialogTitle
        }

        fun addSectionHeading(text: String, topMarginDp: Int = 12) {
            content.addView(
                TextView(activity).apply {
                    this.text = text
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(p.primaryText)
                    isAccessibilityHeading = true
                    setPadding(0, d(topMarginDp), 0, d(6))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
        }

        fun addMetaRow(label: String, value: String, muted: Boolean = false) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, d(4), 0, d(6))
                isFocusable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                contentDescription = "$label: $value"
            }
            row.addView(
                TextView(activity).apply {
                    text = label
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(p.secondaryText)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
            row.addView(
                TextView(activity).apply {
                    text = value
                    textSize = 14f
                    setTextColor(if (muted) p.secondaryText else p.primaryText)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
            content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        // Section 1: Publication metadata
        addSectionHeading(tr("Відомості про видання", "Publication details"), topMarginDp = 0)
        addMetaRow(tr("Назва", "Title"), book.title.ifBlank { "—" })
        addMetaRow(tr("Автор", "Author"), book.author.ifBlank { "—" })
        addMetaRow(tr("Мова", "Language"), book.language.ifBlank { "—" })
        addMetaRow(
            tr("Прогрес", "Progress"),
            tr(
                "${book.progressPercent}% (розд. ${book.lastChapterIndex + 1} із ${book.chapterCount.coerceAtLeast(1)})",
                "${book.progressPercent}% (ch. ${book.lastChapterIndex + 1} of ${book.chapterCount.coerceAtLeast(1)})",
            ),
        )
        addMetaRow(tr("Статус", "Status"), book.status.label(en))
        if (book.tags.isNotBlank()) {
            addMetaRow(tr("Теги", "Tags"), book.tags)
        }
        val sizeMb = fileSizeBytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        addMetaRow(
            tr("Розмір файлу", "File size"),
            String.format(Locale.US, "%.2f %s", sizeMb, tr("МБ", "MB")),
        )
        if (book.description.isNotBlank()) {
            addMetaRow(tr("Опис", "Description"), book.description.trim())
        }

        val seriesBadge = com.holos.reader.epub.SeriesIndexFormatter.formatSeriesBadge(book.seriesName, book.seriesIndex)
        if (!seriesBadge.isNullOrBlank()) {
            addMetaRow(tr("Серія", "Series"), seriesBadge)
        }
        if (!collectionNames.isNullOrBlank()) {
            addMetaRow(tr("Колекції", "Collections"), collectionNames)
        }

        // Section 2: Publisher-declared accessibility metadata
        addSectionHeading(tr("Доступність видання", "Publication accessibility"), topMarginDp = 16)

        val statusCard = LinearLayout(activity).apply {
            tag = if (report.hasDeclaration) "book_info_a11y_declared" else "book_info_a11y_absent"
            orientation = LinearLayout.VERTICAL
            setPadding(d(12), d(10), d(12), d(10))
            background = UiTheme.rounded(
                p.cardBg,
                d(10).toFloat(),
                if (report.hasDeclaration) p.accentBlue else p.divider,
                d(1),
            )
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "${report.statusTitle}. ${report.statusDetail}"
        }
        statusCard.addView(
            TextView(activity).apply {
                text = report.statusTitle
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (report.hasDeclaration) p.accentBlue else p.primaryText)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        statusCard.addView(
            TextView(activity).apply {
                text = report.statusDetail
                textSize = 13f
                setTextColor(p.secondaryText)
                setPadding(0, d(4), 0, 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        content.addView(
            statusCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = d(10)
            },
        )

        for (field in report.fields) {
            addMetaRow(field.label, field.value, muted = !field.declared)
        }

        val scroll = ScrollView(activity).apply {
            tag = "book_info_scroll"
            isFillViewport = false
            addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val builder = UiTheme.dialogBuilder(activity, theme)
            .setTitle(dialogTitle)
            .setView(scroll)
            .setPositiveButton(tr("Закрити", "Close"), null)
        if (onEditMetadata != null) {
            builder.setNeutralButton(tr("Редагувати", "Edit")) { _, _ -> onEditMetadata() }
        }
        val dialog = UiTheme.showThemedDialog(builder, theme)

        dialog.setOnDismissListener {
            onDismiss?.invoke()
        }
        return dialog
    }
}
