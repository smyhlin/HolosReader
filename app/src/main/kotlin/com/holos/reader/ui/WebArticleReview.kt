package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.web.WebArticle

internal fun showWebArticleReview(
    activity: Activity,
    theme: ReaderTheme,
    draft: LibraryImportSession.ArticleDraft,
    onCancel: () -> Unit,
    onImport: () -> Boolean,
): AlertDialog {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
    val builder = UiTheme.dialogBuilder(activity, theme)
    val context = builder.context
    val colors = UiTheme.palette(theme)
    val title = EditText(context).apply {
        hint = tr("Назва книги", "Book title")
        contentDescription = hint
        setSingleLine()
        filters = arrayOf(InputFilter.LengthFilter(400))
        setTextColor(colors.primaryText)
        setHintTextColor(colors.mutedText)
        setText(draft.title)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                draft.title = s.toString()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }
    val status = TextView(context).apply {
        setTextColor(colors.primaryText)
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val form = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(4), dp(16), dp(12))
        addView(title)
        addView(TextView(context).apply {
            text = draft.article.sources.mapIndexed { index, uri ->
                val prefix = if (draft.article.sources.size == 1) tr("Джерело", "Source") else tr("Сторінка ${index + 1}", "Page ${index + 1}")
                "$prefix: $uri"
            }.joinToString("\n")
            setTextColor(colors.mutedText)
        })
        addView(TextView(context).apply {
            text = tr("Зніміть позначки з уривків, які слід пропустити.", "Uncheck any sections you want to leave out.")
            setTextColor(colors.primaryText)
        })
        addView(status)
        for ((index, block) in draft.article.blocks.withIndex()) {
            addView(CheckBox(context).apply {
                text = when (block.kind) {
                    WebArticle.Kind.UNORDERED_ITEM, WebArticle.Kind.ORDERED_ITEM -> "• ${block.text}"
                    else -> block.text
                }
                setTextColor(colors.primaryText)
                if (block.kind == WebArticle.Kind.HEADING || block.kind == WebArticle.Kind.SUBHEADING) {
                    setTypeface(typeface, Typeface.BOLD)
                }
                minimumHeight = dp(48)
                isChecked = index !in draft.excluded
                setOnCheckedChangeListener { _, checked ->
                    if (checked) draft.excluded.remove(index) else draft.excluded.add(index)
                    status.visibility = View.GONE
                }
            })
        }
    }
    val dialog = UiTheme.showThemedDialog(
        builder.setTitle(tr("Перегляд статті", "Review article"))
            .setView(ScrollView(context).apply { addView(form) })
            .setOnCancelListener { onCancel() }
            .setNegativeButton(tr("Скасувати", "Cancel")) { _, _ -> onCancel() }
            .setPositiveButton(tr("Імпортувати", "Import"), null),
        theme,
    )
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        when {
            draft.title.isBlank() -> {
                title.error = tr("Введіть назву.", "Enter a title.")
                title.requestFocus()
            }
            draft.excluded.size == draft.article.blocks.size -> {
                status.text = tr("Виберіть хоча б один уривок.", "Keep at least one section.")
                status.visibility = View.VISIBLE
                status.announceForAccessibility(status.text)
            }
            else -> if (onImport()) dialog.dismiss()
        }
    }
    return dialog
}
