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
import android.widget.Toast
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.AnnotationStore
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.SpineItem
import com.holos.reader.epub.SyncLocalStore
import com.holos.reader.remote.AnnotationEditConflictReason
import com.holos.reader.remote.AnnotationEditResult
import com.holos.reader.remote.ReaderSyncCoordinator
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

    /**
     * Immutable paragraph/selection target captured when the paragraph action menu opens so
     * TTS or Media Overlay chapter auto-advance while the menu or editor is open never
     * rebinds the created highlight/note to a later chapter.
     */
    internal data class CapturedNoteTarget(
        val book: BookRecord,
        val spineIndex: Int,
        val blockIndex: Int,
        val quote: String,
        val locator: PublicationLocator,
    ) {
        fun buildAnnotation(colorHex: String, noteText: String): BookAnnotation {
            val trimmedNote = noteText.trim()
            val kind = if (trimmedNote.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
            return BookAnnotation(
                bookId = book.id,
                kind = kind,
                colorHex = colorHex,
                noteText = trimmedNote,
                quote = locator.quote,
                spineIndex = spineIndex,
                blockIndex = blockIndex,
                startOffset = locator.startOffset,
                endOffset = locator.endOffset,
                locatorJson = locator.toJson(),
            )
        }
    }

    internal fun captureNoteTarget(
        book: BookRecord,
        spine: List<SpineItem>,
        spineIndex: Int,
        blocks: List<ReaderBlock>,
        block: ReaderBlock,
    ): CapturedNoteTarget {
        val quote = block.text.take(200)
        val locator = PublicationLocatorResolver.capture(
            publicationId = book.id,
            contentSha256 = book.contentSha256,
            spine = spine,
            spineIndex = spineIndex,
            blocks = blocks,
            blockIndex = block.index,
            startOffset = 0,
            endOffset = quote.length,
        )
        return CapturedNoteTarget(
            book = book,
            spineIndex = spineIndex,
            blockIndex = block.index,
            quote = quote,
            locator = locator,
        )
    }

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
        val colorRow = activity.colorChoices(
            p,
            AnnotationColor.entries.map { color ->
                ColorChoice(color.hex, tr(color.labelUk, color.labelEn), color.fillArgb or 0xFF000000.toInt())
            },
            selectedHex,
        ) { selectedHex = it }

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

    internal fun listSyncConflicts(db: BookDatabase, bookId: String? = null): List<SyncConflictRecord> =
        SyncLocalStore.listUnresolvedConflicts(db.readableDatabase).filter { conflict ->
            if (bookId == null) conflict.entityType == SyncEntityType.ANNOTATION || conflict.blocksPush
            else conflict.entityType == SyncEntityType.ANNOTATION && conflict.bookId == bookId
        }

    @SuppressLint("SetTextI18n")
    internal fun showSyncConflictsDialog(
        activity: Activity,
        theme: ReaderTheme,
        bookId: String? = null,
        onResolved: () -> Unit = {},
    ) {
        val p = UiTheme.palette(theme)
        val appContext = activity.applicationContext
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()
        fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(12), d(16), d(8))
            setBackgroundColor(p.sheetBg)
        }
        val scroll = ScrollView(activity).apply { addView(container) }
        lateinit var dialog: AlertDialog

        fun textView(value: String, muted: Boolean = false, selectable: Boolean = false) = TextView(activity).apply {
            text = value
            textSize = 13f
            setTextColor(if (muted) p.secondaryText else p.primaryText)
            setTextIsSelectable(selectable)
            setPadding(0, d(4), 0, d(4))
        }

        fun describeChange(type: SyncEntityType, envelope: Map<String, Any?>): String {
            if (envelope["op"] == "delete" || envelope["deleted"] == true) return tr("Видалення", "Deletion")
            if (envelope.isEmpty()) return tr("Запис недоступний", "Entry unavailable")
            val payload = (envelope["payload"] as? Map<*, *>) ?: envelope
            val chapterKey = if (type == SyncEntityType.BOOKMARK) "chapterIndex" else "spineIndex"
            val chapter = (payload[chapterKey] as? Number)?.toInt()?.plus(1)
            val block = (payload["blockIndex"] as? Number)?.toInt()?.plus(1)
            val location = if (chapter != null && block != null) {
                tr("Розділ $chapter, блок $block", "Chapter $chapter, block $block")
            } else null
            val excerpt = if (type == SyncEntityType.BOOKMARK) payload["excerpt"] as? String else null
            return when {
                !excerpt.isNullOrBlank() && location != null -> "$location\n$excerpt"
                !excerpt.isNullOrBlank() -> excerpt
                location != null -> location
                else -> tr("Розташування недоступне", "Location unavailable")
            }
        }

        fun renderConflicts(dismissIfEmpty: Boolean = false) {
            container.removeAllViews()
            BookDatabase(appContext).use { db ->
                val conflicts = listSyncConflicts(db, bookId)
                if (conflicts.isEmpty()) {
                    if (dismissIfEmpty) dialog.dismiss()
                    else container.addView(textView(
                        if (bookId != null) tr("Невирішених конфліктів нотаток немає.", "No unresolved note conflicts.")
                        else tr("Немає змін для перегляду.", "No sync changes to review."),
                        muted = true,
                    ))
                    return
                }
                val activeScope = ReaderSyncCoordinator.verifiedDestination(appContext)?.scope
                val titles = HashMap<String, String>()
                for (conflict in conflicts) {
                    val resolutions = ReaderSyncController.conflictResolutions(appContext, db, conflict)
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(d(12), d(10), d(12), d(10))
                        background = GradientDrawable().apply {
                            setColor(p.sheetBg)
                            setStroke(d(1), p.divider)
                            cornerRadius = d(8).toFloat()
                        }
                    }
                    val remoteLabel = conflict.remoteDeviceLabel.ifBlank { tr("Інший пристрій", "Other device") }
                    val typeLabel = when (conflict.entityType) {
                        SyncEntityType.ANNOTATION -> tr("Нотатка", "Note")
                        SyncEntityType.BOOKMARK -> tr("Закладка", "Bookmark")
                        SyncEntityType.POSITION -> tr("Позиція читання", "Reading position")
                    }
                    if (bookId == null) {
                        val title = titles.getOrPut(conflict.bookId) { db.getBook(conflict.bookId)?.title.orEmpty() }
                        card.addView(textView(if (title.isBlank()) typeLabel else "$typeLabel · $title").apply {
                            setTypeface(null, Typeface.BOLD)
                        })
                    }

                    val note = if (conflict.entityType == SyncEntityType.ANNOTATION) {
                        SyncConflictPresentation.describeAnnotationConflict(conflict)
                    } else null
                    val remote = SyncWireCodec.parseJsonObject(conflict.remoteJson).orEmpty()
                    val noRemoteEntry = conflict.hasConfirmedRemoteAbsence
                    val localOp: SyncOp
                    val localText: String
                    val remoteText: String
                    if (note != null) {
                        val sharedQuote = note.localQuote.ifBlank { note.remoteQuote }
                        if (sharedQuote.isNotBlank()) {
                            card.addView(textView("«$sharedQuote»", selectable = true).apply { setTypeface(null, Typeface.ITALIC) })
                        }
                        fun shownColor(hex: String): String =
                            if (hex.isBlank() || note.localColorHex == note.remoteColorHex) ""
                            else "\n" + tr("Колір: $hex", "Color: $hex")

                        localOp = note.localOp
                        localText = if (localOp == SyncOp.DELETE) {
                            tr("[Видалено на цьому пристрої]", "[Deleted on this device]")
                        } else {
                            note.localNoteText.ifBlank { tr("(без тексту)", "(empty note)") } + shownColor(note.localColorHex)
                        }
                        remoteText = when {
                            noRemoteEntry -> tr("[Запису на сервері немає]", "[No entry on server]")
                            !note.hasRemoteVersion -> tr("[Версія сервера недоступна]", "[Server version unavailable]")
                            note.remoteDeleted -> tr("[Видалено на сервері]", "[Deleted on server]")
                            else -> buildString {
                                if (note.remoteQuote.isNotBlank() && note.remoteQuote != sharedQuote) {
                                    append("«").append(note.remoteQuote).append("»\n")
                                }
                                append(note.remoteNoteText.ifBlank { tr("(без тексту)", "(empty note)") })
                                append(shownColor(note.remoteColorHex))
                            }
                        }
                    } else {
                        val local = SyncWireCodec.parseJsonObject(conflict.localJson).orEmpty()
                        localOp = SyncOp.fromWire(local["op"] as? String) ?: SyncOp.UPSERT
                        localText = describeChange(conflict.entityType, local)
                        remoteText = if (noRemoteEntry) tr("[Запису на сервері немає]", "[No entry on server]")
                            else describeChange(conflict.entityType, remote)
                    }
                    card.addView(textView(tr("Ваша версія:", "Your edit:") + "\n$localText", selectable = true))
                    card.addView(textView(
                        tr("Версія сервера ($remoteLabel):", "Server version ($remoteLabel):") + "\n$remoteText",
                        muted = true, selectable = true,
                    ))
                    if (resolutions.isEmpty()) {
                        val unavailable = when {
                            conflict.destinationScope.isBlank() || conflict.destinationScope == "default" ->
                                tr("Початковий акаунт невідомий. Версії можна переглянути й скопіювати.",
                                    "The original account is unknown. You can review and copy these versions.")
                            !conflict.matchesDestination(activeScope) ->
                                tr("Щоб прийняти рішення, увімкніть синхронізацію для початкового акаунта.",
                                    "To resolve this conflict, enable sync for the original account.")
                            else -> tr(
                                "Рішення недоступне: зміна могла застаріти або історію синхронізації ще не перевірено. Версії можна скопіювати.",
                                "This change may be out of date or its sync history may need verification. You can still copy these versions.",
                            )
                        }
                        card.addView(textView(unavailable, muted = true))
                    } else {
                        if (note?.localOp == SyncOp.UPSERT &&
                            (SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION in resolutions ||
                                SyncConflictResolution.KEEP_BOTH in resolutions)
                        ) {
                            val local = SyncWireCodec.parseJsonObject(conflict.localJson).orEmpty()
                            val payload = (local["payload"] as? Map<*, *>) ?: local
                            if (!SyncWireCodec.isPayloadWithinServerLimit(SyncWireCodec.encodeAny(payload))) {
                                card.addView(textView(tr(
                                    "Якщо зберегти вашу версію, вона залишиться лише на цьому пристрої: нотатка завелика для синхронізації.",
                                    "If you keep your edit, it will stay on this device: the note is too large to sync.",
                                ), muted = true))
                            }
                        }
                        val buttons = ArrayList<Button>(resolutions.size)
                        for (resolution in resolutions) {
                            val label = when (resolution) {
                                SyncConflictResolution.KEEP_REMOTE -> when {
                                    noRemoteEntry -> tr("Прийняти відсутність запису", "Accept no server entry")
                                    remote["deleted"] == true -> tr("Прийняти видалення сервера", "Accept server deletion")
                                    else -> tr("Залишити версію сервера", "Keep server version")
                                }
                                SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION -> when {
                                    localOp == SyncOp.DELETE -> tr("Видалити (моя зміна)", "Delete (my change)")
                                    note != null -> tr("Залишити мою версію", "Keep my edit")
                                    else -> tr("Надіслати мою зміну", "Send my change")
                                }
                                SyncConflictResolution.KEEP_BOTH -> {
                                    if (note?.remoteDeleted == true) {
                                        tr("Прийняти видалення й зберегти копію", "Accept deletion and keep a copy")
                                    } else tr("Залишити обидві версії", "Keep both versions")
                                }
                            }
                            val button = Button(activity).apply {
                                text = label
                                setOnClickListener {
                                    buttons.forEach { it.isEnabled = false }
                                    ReaderSyncController.resolveConflictAsync(appContext, conflict, resolution) { resolved ->
                                        if (activity.isFinishing || activity.isDestroyed) return@resolveConflictAsync
                                        if (resolved) onResolved()
                                        if (!dialog.isShowing) return@resolveConflictAsync
                                        if (!resolved) {
                                            Toast.makeText(activity, tr("Не вдалося вирішити конфлікт. Перевірте стан синхронізації.",
                                                "Could not resolve the conflict. Check reading sync."), Toast.LENGTH_SHORT).show()
                                        }
                                        renderConflicts(dismissIfEmpty = resolved)
                                    }
                                }
                            }
                            buttons.add(button)
                            card.addView(button, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                        }
                    }
                    container.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) })
                }
            }
        }

        dialog = UiTheme.dialogBuilder(activity, theme)
            .setTitle(if (bookId != null) tr("Конфлікти синхронізації нотаток", "Note sync conflicts")
                else tr("Перегляд змін синхронізації", "Review reading sync changes"))
            .setView(scroll)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()
        renderConflicts()
        UiTheme.showThemedDialog(dialog, theme)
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
        var unlinkedIds = AnnotationStore.unlinkedIdsForBook(db.readableDatabase, book.id)
        val oversizedById = HashMap<Long, Boolean>()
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
                listSyncConflicts(db, book.id).size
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
                val unplaced = ann.spineIndex < 0 || ann.blockIndex < 0
                val ch = if (unplaced) {
                    tr("Не знайдено у виданні", "Unplaced in this edition")
                } else {
                    titles[ann.spineIndex] ?: tr("Розділ ${ann.spineIndex + 1}", "Chapter ${ann.spineIndex + 1}")
                }
                val badge = if (ann.kind == AnnotationKind.NOTE) tr("Нотатка", "Note") else tr("Виділення", "Highlight")
                val unresolvedTag = if (!unplaced && ann.id in unresolvedIds) " · " + tr("Не знайдено у виданні", "Unresolved anchor") else ""
                val unlinkedTag = if (ann.id in unlinkedIds) " · " + tr("Без прив’язки", "Unlinked") else ""
                val oversized = oversizedById.getOrPut(ann.id) {
                    !SyncWireCodec.isPayloadWithinServerLimit(SyncWireCodec.encodeAnnotationPayload(
                        ann.kind.code, ann.colorHex, ann.noteText, ann.quote,
                        ann.spineIndex, ann.blockIndex, ann.startOffset, ann.endOffset, ann.locatorJson,
                    ))
                }
                val oversizedTag = if (oversized) " · " + tr("Локально (задовга для синхронізації)", "Local only (too large to sync)") else ""
                box.findViewWithTag<TextView>("m").apply {
                    text = "$badge · $ch$unresolvedTag$unlinkedTag$oversizedTag"
                    setTextColor(if (unplaced || ann.id in unresolvedIds) p.secondaryText else p.accentBlue)
                }
                box.findViewWithTag<TextView>("q").apply { text = "«${ann.quote}»"; setTextColor(p.primaryText) }
                box.findViewWithTag<TextView>("n").apply {
                    visibility = if (ann.noteText.isNotBlank()) View.VISIBLE else View.GONE
                    text = ann.noteText; setTextColor(p.secondaryText)
                }
                return box
            }
        }
        fun refreshAnnotations(updated: List<BookAnnotation> = db.listAnnotations(book.id)) {
            items.clear()
            items.addAll(updated)
            oversizedById.clear()
            unlinkedIds = AnnotationStore.unlinkedIdsForBook(db.readableDatabase, book.id)
            emptyTv.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            refreshConflictBanner()
            adapter.notifyDataSetChanged()
            onChanged()
        }
        conflictBtn.setOnClickListener {
            showSyncConflictsDialog(activity, prefs.theme, book.id) { refreshAnnotations() }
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
            val baseline = ReaderSyncController.captureAnnotationEditBaseline(activity.applicationContext, db, book, ann)
            showEditor(
                activity,
                prefs,
                baseline.annotation.quote,
                baseline.annotation.colorHex,
                baseline.annotation.noteText,
                isEditing = true,
                onSave = { hex, note ->
                    when (val res = ReaderSyncController.saveAnnotationEdit(activity.applicationContext, db, book, baseline, hex, note)) {
                        is AnnotationEditResult.Saved -> {
                            refreshAnnotations()
                            if (res.mergedRemoteChanges) {
                                Toast.makeText(
                                    activity,
                                    tr("Оновлено зі збереженням новіших синхронізованих змін.", "Updated with newer synced changes preserved."),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                        is AnnotationEditResult.Conflict -> {
                            refreshAnnotations()
                            if (res.conflictId != null) {
                                showSyncConflictsDialog(activity, prefs.theme, book.id) { refreshAnnotations() }
                            } else if (res.reason == AnnotationEditConflictReason.REMOTE_DELETED) {
                                val draftText = res.draftNoteText.orEmpty()
                                val draftColor = res.draftColorHex ?: baseline.annotation.colorHex
                                UiTheme.showThemedDialog(
                                    UiTheme.dialogBuilder(activity, prefs.theme)
                                        .setTitle(tr("Нотатку змінено під час редагування", "Note changed while editing"))
                                        .setMessage(
                                            tr(
                                                "Цю нотатку було видалено на іншому пристрої під час редагування. Вашу чернетку збережено — ви можете створити її як нову нотатку.",
                                                "This note was deleted elsewhere while you were editing. Your draft was preserved so you can save it as a new note.",
                                            ),
                                        )
                                        .setPositiveButton(tr("Зберегти чернетку як нову нотатку", "Save draft as new note")) { _, _ ->
                                            val recreated = baseline.annotation.copy(
                                                id = 0L,
                                                kind = if (draftText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE,
                                                colorHex = draftColor,
                                                noteText = draftText,
                                            )
                                            val insertedId = db.addAnnotation(recreated)
                                            if (insertedId > 0L) {
                                                ReaderSyncController.onAnnotationSaved(
                                                    activity.applicationContext, book, recreated.copy(id = insertedId),
                                                )
                                            }
                                            refreshAnnotations()
                                        }
                                        .setNegativeButton(tr("Закрити", "Close"), null)
                                        .create(),
                                    prefs.theme,
                                )
                            } else {
                                Toast.makeText(
                                    activity,
                                    tr("Нотатку змінено під час редагування", "Note changed while editing"),
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                        is AnnotationEditResult.Deleted -> refreshAnnotations()
                    }
                },
                onDelete = {
                    when (val res = ReaderSyncController.deleteAnnotationEdit(activity.applicationContext, db, book, baseline)) {
                        is AnnotationEditResult.Deleted -> refreshAnnotations()
                        is AnnotationEditResult.Conflict -> {
                            refreshAnnotations()
                            if (res.conflictId != null) {
                                showSyncConflictsDialog(activity, prefs.theme, book.id) { refreshAnnotations() }
                            } else {
                                Toast.makeText(
                                    activity,
                                    tr(
                                        "Цю нотатку було оновлено, поки вона була відкрита. Перегляньте новішу версію перед видаленням.",
                                        "This note was updated elsewhere while open. Review the newer version before deleting.",
                                    ),
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                        is AnnotationEditResult.Saved -> refreshAnnotations()
                    }
                },
            ); true
        }
        dialog.show()
    }
}
