package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.dictionary.VocabularyEntry
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.tts.ReaderPreferences

/**
 * Offline vocabulary review & study history dialog (#194) with review tracking, optional jump
 * back to context, and Markdown/CSV SAF export.
 */
internal data class VocabularyReviewCardText(
    val definitionText: String?,
    val exampleText: String?,
    val contextText: String?,
)

object VocabularyReviewDialog {

    internal fun formatReviewCardText(
        item: VocabularyEntry,
        exampleLabel: String,
        contextLabel: String,
    ): VocabularyReviewCardText {
        val def = item.definition.trim().takeIf { it.isNotEmpty() }
        val ex = item.example.trim().takeIf { it.isNotEmpty() }?.let { "$exampleLabel: $it" }
        val ctx = item.contextSnippet.trim().takeIf { it.isNotEmpty() }?.let { "$contextLabel: $it" }
        return VocabularyReviewCardText(
            definitionText = def,
            exampleText = ex,
            contextText = ctx,
        )
    }

    fun show(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        onJump: (VocabularyEntry) -> Unit,
        onExportMarkdown: () -> Unit,
        onExportCsv: () -> Unit,
        onDismissed: (() -> Unit)? = null,
    ): AlertDialog {
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val p = UiTheme.readerPalette(prefs)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(10), d(14), d(10))
            setBackgroundColor(p.sheetBg)
        }

        val exportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, d(8))
        }
        val exportMdBtn = Button(activity).apply {
            text = tr("Експорт MD", "Export MD")
            tag = "vocab_export_md_btn"
            setTextColor(p.primaryText)
            background = UiTheme.rounded(p.cardBg, d(10).toFloat(), p.divider, 1)
            setOnClickListener { onExportMarkdown() }
        }
        val exportCsvBtn = Button(activity).apply {
            text = tr("Експорт CSV", "Export CSV")
            tag = "vocab_export_csv_btn"
            setTextColor(p.primaryText)
            background = UiTheme.rounded(p.cardBg, d(10).toFloat(), p.divider, 1)
            setOnClickListener { onExportCsv() }
        }
        exportRow.addView(exportMdBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        exportRow.addView(exportCsvBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
        root.addView(exportRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "vocab_list_container"
        }
        val scroll = ScrollView(activity).apply { addView(listContainer) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, d(300)))

        val dialog = UiTheme.dialogBuilder(activity, p)
            .setTitle(tr("Збережений словник", "Saved Vocabulary"))
            .setView(root)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        fun reload() {
            listContainer.removeAllViews()
            val items = db.listVocabularyForBook(book.id)
            exportRow.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            if (items.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = tr("Ще немає збережених слів для цієї книги.", "No saved vocabulary words for this book yet.")
                    setTextColor(p.secondaryText)
                    setPadding(d(8), d(16), d(8), d(16))
                })
                return
            }
            for (item in items) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(10), d(8), d(10), d(8))
                    setBackgroundColor(p.cardBg)
                }
                val title = TextView(activity).apply {
                    val head = item.stressedForm.ifBlank { item.lemma }
                    val posPart = item.partOfSpeech.trim().takeIf { it.isNotEmpty() }?.let { " [$it]" } ?: ""
                    text = "$head$posPart (${item.sourceLang} → ${item.targetLang})" + if (item.mastered) " ✓" else ""
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(p.primaryText)
                }
                val sub = TextView(activity).apply {
                    text = buildString {
                        if (item.translation.isNotBlank()) append(item.translation).append(" · ")
                        append("Ch. ${item.spineIndex + 1}, ¶ ${item.blockIndex + 1}")
                        append(" · ").append(tr("Повторень: ${item.reviewCount}", "Reviews: ${item.reviewCount}"))
                    }
                    textSize = 12f
                    setTextColor(p.secondaryText)
                }
                val cardText = formatReviewCardText(
                    item = item,
                    exampleLabel = tr("Приклад", "Example"),
                    contextLabel = tr("Контекст", "Context"),
                )
                val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val reviewBtn = Button(activity).apply {
                    text = if (item.mastered) tr("Повторити", "Review again") else tr("Вивчено", "Mark reviewed")
                    tag = "vocab_review_btn_${item.id}"
                    setOnClickListener {
                        db.markVocabularyReviewed(item.id, mastered = !item.mastered)
                        reload()
                    }
                }
                val jumpBtn = Button(activity).apply {
                    text = tr("До тексту", "Go to passage")
                    setOnClickListener {
                        dialog.dismiss()
                        onJump(item)
                    }
                }
                val delBtn = Button(activity).apply {
                    text = tr("Видалити", "Delete")
                    setOnClickListener {
                        db.deleteVocabularyEntry(item.id)
                        reload()
                    }
                }
                btnRow.addView(reviewBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                btnRow.addView(jumpBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(4) })
                btnRow.addView(delBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = d(4) })

                card.addView(title)
                card.addView(sub)
                cardText.definitionText?.let { defStr ->
                    card.addView(TextView(activity).apply {
                        text = defStr
                        textSize = 13f
                        setTextColor(p.primaryText)
                        setPadding(0, d(4), 0, d(2))
                    })
                }
                cardText.exampleText?.let { exStr ->
                    card.addView(TextView(activity).apply {
                        text = exStr
                        textSize = 13f
                        setTypeface(null, Typeface.ITALIC)
                        setTextColor(p.primaryText)
                        setPadding(0, d(2), 0, d(2))
                        tag = "vocab_example_${item.id}"
                    })
                }
                cardText.contextText?.let { ctxStr ->
                    card.addView(TextView(activity).apply {
                        text = ctxStr
                        textSize = 12f
                        setTextColor(p.secondaryText)
                        setPadding(0, d(2), 0, d(4))
                    })
                }
                card.addView(btnRow)
                listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })
            }
        }

        dialog.setOnDismissListener { onDismissed?.invoke() }
        reload()
        UiTheme.showThemedDialog(dialog, p)
        return dialog
    }
}
