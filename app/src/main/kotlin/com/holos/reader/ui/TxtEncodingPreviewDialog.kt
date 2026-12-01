package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.holos.reader.epub.TxtImporter
import com.holos.reader.tts.ReaderTheme
import java.util.Locale

internal fun showTxtEncodingPreviewDialog(
    activity: Activity,
    theme: ReaderTheme,
    draft: LibraryImportSession.TxtImportDraft,
    onCancel: () -> Unit,
    onConfirm: (charsetOverride: String?) -> Boolean,
): AlertDialog {
    val en = AppStrings.isEnglish(activity)
    fun t(uk: String, eng: String): String = if (en) eng else uk

    val builder = UiTheme.dialogBuilder(activity, theme)
    val ctx = builder.context
    val palette = UiTheme.palette(theme)
    val dp = activity.resources.displayMetrics.density
    fun d(v: Int): Int = (v * dp).toInt()

    val options = TxtImporter.PREVIEW_CHARSET_OPTIONS
    val optionLabels = options.map { opt ->
        if (opt.charsetName == null) {
            val bomTag = if (draft.preview.hadBom) " (BOM)" else ""
            t(
                "Автовизначення (${draft.preview.detectedCharset}$bomTag)",
                "Auto-detect (${draft.preview.detectedCharset}$bomTag)",
            )
        } else {
            opt.label(en)
        }
    }

    val metaTv = TextView(ctx).apply {
        tag = "txt_preview_meta"
        textSize = 12.5f
        setTextColor(palette.secondaryText)
        setPadding(0, 0, 0, d(8))
    }

    val charsetLabel = TextView(ctx).apply {
        text = t("Кодування тексту:", "Text encoding:")
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(palette.primaryText)
        setPadding(0, 0, 0, d(4))
    }

    val spinnerAdapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, optionLabels).apply {
        setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }

    val charsetSpinner = Spinner(ctx).apply {
        tag = "txt_preview_charset_spinner"
        contentDescription = t("Вибір кодування тексту", "Select text encoding")
        adapter = spinnerAdapter
        val initialIdx = options.indexOfFirst { opt ->
            opt.charsetName.equals(draft.selectedCharsetOverride, ignoreCase = true)
        }.coerceAtLeast(0)
        setSelection(initialIdx, false)
    }

    val statusTv = TextView(ctx).apply {
        tag = "txt_preview_status"
        textSize = 12.5f
        setPadding(0, d(8), 0, d(8))
    }

    val previewTv = TextView(ctx).apply {
        tag = "txt_preview_text"
        textSize = 13f
        typeface = Typeface.MONOSPACE
        setTextColor(palette.primaryText)
        setLineSpacing(0f, 1.2f)
        setPadding(d(10), d(10), d(10), d(10))
    }

    val previewScroll = ScrollView(ctx).apply {
        background = GradientDrawable().apply {
            setColor(palette.cardBg)
            setStroke(d(1), palette.divider)
            cornerRadius = d(8).toFloat()
        }
        addView(previewTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(d(20), d(12), d(20), d(4))
        addView(metaTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(charsetLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(charsetSpinner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(statusTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(previewScroll, LinearLayout.LayoutParams(MATCH_PARENT, d(240)))
    }

    var resolved = false
    var dialog: AlertDialog? = null

    fun renderPreview(preview: TxtImporter.EncodingPreview) {
        val fileLabel = draft.displayName?.takeIf { it.isNotBlank() } ?: t("Текстовий файл", "Text file")
        val sizeText = formatByteSize(preview.byteSize)
        val truncNote = if (preview.truncated) {
            t(" · показано перші 64 КБ", " · showing first 64 KB")
        } else {
            ""
        }
        val ambigNote = if (preview.isAmbiguous && !preview.isManualOverride) {
            t(
                "\nМожлива неоднозначність кодування — перевірте текст або оберіть кодування вручну.",
                "\nEncoding may be ambiguous — verify the preview or choose an encoding manually.",
            )
        } else {
            ""
        }
        metaTv.text = "$fileLabel ($sizeText$truncNote)$ambigNote"

        if (preview.decodeError != null) {
            statusTv.setTextColor(palette.accentBlue)
            statusTv.text = t(
                "Не вдалося декодувати як ${preview.selectedCharset}: ${preview.decodeError}",
                "Could not decode as ${preview.selectedCharset}: ${preview.decodeError}",
            )
            previewTv.text = ""
        } else {
            statusTv.setTextColor(palette.secondaryText)
            val modeText = if (preview.isManualOverride) {
                t("Вручну: ${preview.selectedCharset}", "Manual: ${preview.selectedCharset}")
            } else {
                t("Визначено: ${preview.selectedCharset}", "Detected: ${preview.selectedCharset}")
            }
            statusTv.text = t(
                "$modeText · розділів (орієнтовно): ${preview.estimatedChapterCount} · рядків у зразку: ${preview.sampleLineCount}",
                "$modeText · est. chapters: ${preview.estimatedChapterCount} · sample lines: ${preview.sampleLineCount}",
            )
            previewTv.text = preview.previewText
        }

        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = preview.decodeError == null
    }

    dialog = UiTheme.showThemedDialog(
        builder
            .setTitle(t("Попередній перегляд тексту", "Text Import Preview"))
            .setView(root)
            .setNegativeButton(t("Скасувати", "Cancel")) { _, _ ->
                if (!resolved) {
                    resolved = true
                    onCancel()
                }
            }
            .setPositiveButton(t("Імпортувати", "Import"), null)
            .setOnCancelListener {
                if (!resolved) {
                    resolved = true
                    onCancel()
                }
            },
        theme,
    )

    renderPreview(draft.preview)

    charsetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            val opt = options.getOrNull(position) ?: return
            draft.selectedCharsetOverride = opt.charsetName
            val updated = try {
                TxtImporter.previewFile(draft.stagedRawFile, charsetOverride = opt.charsetName)
            } catch (e: Exception) {
                draft.preview.copy(
                    selectedCharset = opt.charsetName ?: draft.preview.detectedCharset,
                    isManualOverride = opt.charsetName != null,
                    previewText = "",
                    decodeError = e.message ?: e.javaClass.simpleName,
                )
            }
            draft.preview = updated
            renderPreview(updated)
        }

        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }

    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
        if (resolved || draft.preview.decodeError != null) return@setOnClickListener
        if (onConfirm(draft.selectedCharsetOverride)) {
            resolved = true
            dialog.dismiss()
        }
    }

    return dialog
}

private fun formatByteSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
