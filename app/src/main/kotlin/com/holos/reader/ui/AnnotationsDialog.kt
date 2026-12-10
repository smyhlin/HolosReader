package com.holos.reader.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.SyncLocalStore
import com.holos.reader.remote.ReaderSyncController
import com.holos.reader.remote.SyncConflictPresentation
import com.holos.reader.remote.SyncConflictRecord
import com.holos.reader.remote.SyncConflictResolution
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncOp
import com.holos.reader.remote.SyncWireCodec
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
object AnnotationsDialog {

    fun showEditor(
        activity: Activity, prefs: ReaderPreferences, quote: String,
        initialColorHex: String = AnnotationColor.YELLOW.hex, initialNote: String = "",
        isEditing: Boolean = false, onSave: (String, String) -> Unit, onDelete: (() -> Unit)? = null,
    ) {
        val p = UiTheme.readerPalette(prefs)
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()
        fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
        var selectedHex = AnnotationColor.fromHex(initialColorHex).hex

        val quoteTv = TextView(activity).apply {
            text = "«${quote.take(220)}»"; textSize = 14f; setTextColor(p.primaryText)
            setTypeface(null, Typeface.ITALIC); setPadding(0, 0, 0, d(10))
        }
        val colorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, d(4), 0, d(10))
        }
        val swatches = ArrayList<Pair<String, View>>()
        fun refreshSwatches() {
            for ((hex, v) in swatches) {
                val c = AnnotationColor.fromHex(hex)
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor((0xFF shl 24) or (c.fillArgb and 0x00FFFFFF))
                    setStroke(d(if (hex.equals(selectedHex, true)) 3 else 1), if (hex.equals(selectedHex, true)) p.accentBlue else p.divider)
                }
            }
        }
        for (color in AnnotationColor.entries) {
            val sw = View(activity).apply {
                contentDescription = tr(color.labelUk, color.labelEn)
                setOnClickListener { selectedHex = color.hex; refreshSwatches() }
            }
            swatches.add(color.hex to sw)
            colorRow.addView(sw, LinearLayout.LayoutParams(d(34), d(34)).apply { rightMargin = d(12) })
        }
        refreshSwatches()

        val noteInput = EditText(activity).apply {
            hint = tr("Додати нотатку…", "Add note…"); setText(initialNote)
            setTextColor(p.primaryText); setHintTextColor(p.secondaryText); minLines = 2; maxLines = 5
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(d(18), d(14), d(18), d(8)); setBackgroundColor(p.sheetBg)
            addView(quoteTv); addView(colorRow); addView(noteInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val b = AlertDialog.Builder(activity)
            .setTitle(if (isEditing) tr("Редагувати нотатку", "Edit annotation") else tr("Виділення та нотатка", "Highlight & note"))
            .setView(root)
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ -> onSave(selectedHex, noteInput.text?.toString()?.trim().orEmpty()) }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
        if (isEditing && onDelete != null) b.setNeutralButton(tr("Видалити", "Delete")) { _, _ -> onDelete() }
        b.show()
    }

    @SuppressLint("SetTextI18n")
    fun showNoteConflictsDialog(
        activity: Activity,
        theme: ReaderTheme,
        bookId: String? = null,
        onResolved: () -> Unit = {},
    ) {
        val p = UiTheme.palette(theme)
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()
        fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

        fun loadConflicts(): List<SyncConflictRecord> {
            val db = BookDatabase(activity.applicationContext)
            return try {
                SyncLocalStore.listUnresolvedConflicts(db.readableDatabase).filter {
                    it.entityType == SyncEntityType.ANNOTATION && (bookId == null || it.bookId == bookId)
                }
            } finally {
                runCatching { db.close() }
            }
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(12), d(16), d(8))
            setBackgroundColor(p.sheetBg)
        }
        val scroll = ScrollView(activity).apply { addView(container) }
        lateinit var dialog: AlertDialog

        fun renderConflicts() {
            container.removeAllViews()
            val conflicts = loadConflicts()
            if (conflicts.isEmpty()) {
                container.addView(TextView(activity).apply {
                    text = tr("Невирішених конфліктів нотаток немає.", "No unresolved note conflicts.")
                    textSize = 14f
                    setTextColor(p.secondaryText)
                    setPadding(0, d(8), 0, d(8))
                })
                return
            }
            for (conflict in conflicts) {
                val view = SyncConflictPresentation.describeAnnotationConflict(conflict)
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(12), d(10), d(12), d(10))
                    background = GradientDrawable().apply {
                        setColor(p.sheetBg)
                        setStroke(d(1), p.divider)
                        cornerRadius = d(8).toFloat()
                    }
                }
                val quote = view.localQuote.ifBlank { view.remoteQuote }
                if (quote.isNotBlank()) {
                    card.addView(TextView(activity).apply {
                        text = "«${quote.take(180)}»"
                        textSize = 13f
                        setTypeface(null, Typeface.ITALIC)
                        setTextColor(p.primaryText)
                    })
                }
                val remoteLabel = view.remoteDeviceLabel.ifBlank { tr("Інший пристрій", "Other device") }
                val localText = if (view.localOp == SyncOp.DELETE) {
                    tr("[Видалено на цьому пристрої]", "[Deleted on this device]")
                } else {
                    view.localNoteText.ifBlank { tr("(без тексту)", "(empty note)") }
                }
                val remoteText = if (view.remoteDeleted) {
                    tr("[Видалено на сервері]", "[Deleted on server]")
                } else {
                    view.remoteNoteText.ifBlank { tr("(без тексту)", "(empty note)") }
                }
                card.addView(TextView(activity).apply {
                    text = tr("Ваша версія:", "Your edit:") + " $localText"
                    textSize = 13f
                    setTextColor(p.primaryText)
                    setPadding(0, d(6), 0, 0)
                })
                card.addView(TextView(activity).apply {
                    text = tr("Версія сервера ($remoteLabel):", "Server version ($remoteLabel):") + " $remoteText"
                    textSize = 13f
                    setTextColor(p.secondaryText)
                    setPadding(0, d(4), 0, d(8))
                })
                val actions = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val actionButtons = ArrayList<Button>(view.availableResolutions.size)
                for (res in view.availableResolutions) {
                    val btnLabel = when (res) {
                        SyncConflictResolution.KEEP_REMOTE ->
                            if (view.remoteDeleted) tr("Прийняти видалення сервера", "Accept server deletion")
                            else tr("Залишити версію сервера", "Keep server version")
                        SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION ->
                            if (view.localOp == SyncOp.DELETE) tr("Видалити (моя зміна)", "Delete (my change)")
                            else tr("Залишити мою версію", "Keep my edit")
                        SyncConflictResolution.KEEP_BOTH ->
                            tr("Залишити обидві версії", "Keep both versions")
                    }
                    val btn = Button(activity).apply {
                        text = btnLabel
                        setOnClickListener {
                            actionButtons.forEach { it.isEnabled = false }
                            ReaderSyncController.resolveConflictAsync(activity.applicationContext, conflict, res) {
                                activity.runOnUiThread {
                                    if (!activity.isFinishing && !activity.isDestroyed) {
                                        onResolved()
                                        if (loadConflicts().isEmpty()) {
                                            if (dialog.isShowing) dialog.dismiss()
                                        } else {
                                            renderConflicts()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    actionButtons.add(btn)
                    actions.addView(btn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
                card.addView(actions)
                container.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
            }
        }

        renderConflicts()
        dialog = AlertDialog.Builder(activity)
            .setTitle(tr("Конфлікти синхронізації нотаток", "Note sync conflicts"))
            .setView(scroll)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()
        dialog.show()
    }

    @SuppressLint("SetTextI18n")
    fun showList(
        activity: Activity, db: BookDatabase, prefs: ReaderPreferences, book: BookRecord,
        onJump: (BookAnnotation) -> Unit, onChanged: () -> Unit,
        onExportMarkdown: () -> Unit, onExportJson: () -> Unit,
        unresolvedIds: Set<Long> = emptySet(),
    ) {
        val p = UiTheme.readerPalette(prefs)
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()
        fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
        val titles = db.queryToc(book.id).associate { it.spineIndex to it.title }
        val items = ArrayList(db.listAnnotations(book.id))
        val emptyTv = TextView(activity).apply {
            text = tr("У цій книзі ще немає нотаток.", "No highlights or notes yet.")
            textSize = 14f; setTextColor(p.secondaryText); gravity = Gravity.CENTER; setPadding(d(16), d(20), d(16), d(20))
            visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        }
        val conflictBtn = Button(activity).apply {
            setTextColor(p.accentBlue)
            visibility = View.GONE
        }
        fun refreshConflictBanner() {
            val count = runCatching {
                SyncLocalStore.listUnresolvedConflicts(db.readableDatabase).count {
                    it.entityType == SyncEntityType.ANNOTATION && it.bookId == book.id
                }
            }.getOrDefault(0)
            if (count > 0) {
                conflictBtn.text = tr("Конфлікти синхронізації нотаток ($count) — переглянути", "Note sync conflicts ($count) — review")
                conflictBtn.visibility = View.VISIBLE
            } else {
                conflictBtn.visibility = View.GONE
            }
        }
        refreshConflictBanner()
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = items.size
            override fun getItem(pos: Int): Any = items[pos]
            override fun getItemId(pos: Int): Long = items[pos].id
            override fun getView(pos: Int, cv: View?, parent: ViewGroup?): View {
                val box = (cv as? LinearLayout) ?: LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(d(12), d(10), d(12), d(10))
                    addView(TextView(activity).apply { tag = "m"; textSize = 12f; setTypeface(null, Typeface.BOLD) })
                    addView(TextView(activity).apply { tag = "q"; textSize = 14f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                    addView(TextView(activity).apply { tag = "n"; textSize = 13f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                }
                val ann = items[pos]
                val ch = titles[ann.spineIndex] ?: tr("Розділ ${ann.spineIndex + 1}", "Chapter ${ann.spineIndex + 1}")
                val badge = if (ann.kind == AnnotationKind.NOTE) tr("Нотатка", "Note") else tr("Виділення", "Highlight")
                val unresolvedTag = if (ann.id in unresolvedIds) " · " + tr("Не знайдено у виданні", "Unresolved anchor") else ""
                val oversizedTag = if (!SyncWireCodec.isPayloadWithinServerLimit(
                        SyncWireCodec.encodeAnnotationPayload(
                            ann.kind.code, ann.colorHex, ann.noteText, ann.quote,
                            ann.spineIndex, ann.blockIndex, ann.startOffset, ann.endOffset, ann.locatorJson,
                        ),
                    )
                ) " · " + tr("Локально (задовга для синхронізації)", "Local only (too large to sync)") else ""
                box.findViewWithTag<TextView>("m").apply {
                    text = "$badge · $ch$unresolvedTag$oversizedTag"
                    setTextColor(if (ann.id in unresolvedIds) p.secondaryText else p.accentBlue)
                }
                box.findViewWithTag<TextView>("q").apply { text = "«${ann.quote}»"; setTextColor(p.primaryText) }
                box.findViewWithTag<TextView>("n").apply {
                    visibility = if (ann.noteText.isNotBlank()) View.VISIBLE else View.GONE
                    text = ann.noteText; setTextColor(p.secondaryText)
                }
                return box
            }
        }
        conflictBtn.setOnClickListener {
            showNoteConflictsDialog(activity, prefs.theme, book.id) {
                items.clear(); items.addAll(db.listAnnotations(book.id))
                emptyTv.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                refreshConflictBanner()
                adapter.notifyDataSetChanged()
                onChanged()
            }
        }
        val listView = ListView(activity).apply { this.adapter = adapter; dividerHeight = 1 }
        val exportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, d(8), 0, d(4))
            addView(Button(activity).apply { text = "MD"; setOnClickListener { onExportMarkdown() } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Button(activity).apply { text = "JSON"; setOnClickListener { onExportJson() } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(8) })
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(d(14), d(10), d(14), d(8)); setBackgroundColor(p.sheetBg)
            addView(conflictBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(6) })
            addView(emptyTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, d(300)))
            addView(exportRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(tr("Виділення та нотатки", "Highlights & notes")).setView(root).setNegativeButton(tr("Закрити", "Close"), null).create()
        listView.setOnItemClickListener { _, _, pos, _ -> items.getOrNull(pos)?.let { dialog.dismiss(); onJump(it) } }
        listView.setOnItemLongClickListener { _, _, pos, _ ->
            val ann = items.getOrNull(pos) ?: return@setOnItemLongClickListener true
            showEditor(activity, prefs, ann.quote, ann.colorHex, ann.noteText, isEditing = true,
                onSave = { hex, note ->
                    db.updateAnnotation(ann.id, hex, note)
                    val updated = db.listAnnotations(book.id).firstOrNull { it.id == ann.id }
                    if (updated != null) ReaderSyncController.onAnnotationSaved(activity.applicationContext, book, updated)
                    items.clear(); items.addAll(db.listAnnotations(book.id)); emptyTv.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE; refreshConflictBanner(); adapter.notifyDataSetChanged(); onChanged()
                },
                onDelete = {
                    ReaderSyncController.onAnnotationDeleted(activity.applicationContext, book, ann.id)
                    db.deleteAnnotation(ann.id)
                    items.clear(); items.addAll(db.listAnnotations(book.id)); emptyTv.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE; refreshConflictBanner(); adapter.notifyDataSetChanged(); onChanged()
                },
            ); true
        }
        dialog.show()
    }
}
