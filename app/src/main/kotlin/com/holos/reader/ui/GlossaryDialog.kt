package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.glossary.BookLocation
import com.holos.reader.glossary.GlossaryCategory
import com.holos.reader.glossary.GlossaryEntry
import com.holos.reader.glossary.GlossaryFact
import com.holos.reader.glossary.GlossarySourceKind
import com.holos.reader.glossary.GlossarySpoilerFilter
import com.holos.reader.glossary.GlossaryStore
import com.holos.reader.glossary.SpoilerFilteredEntry
import com.holos.reader.tts.ReaderPreferences

/**
 * Spoiler-aware per-edition glossary and character reference dialog (#198).
 *
 * - Defaults to evidence at or before [currentLocation].
 * - Explicitly gates later facts behind a per-entry Reveal Spoilers button.
 * - Supports multiple characters with the same name or alias via disambiguator.
 * - Cites exact book location for every fact and allows jumping to occurrences.
 */
object GlossaryDialog {

    fun showList(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        currentLocation: BookLocation,
        initialQuery: String = "",
        onJumpToLocation: (BookLocation, String?) -> Unit,
        onDismissed: (() -> Unit)? = null,
    ): AlertDialog {
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val p = UiTheme.readerPalette(prefs)
        val editionKey = GlossaryStore.editionKeyFor(book.id, book.contentSha256)
        val revealedIds = HashSet<Long>()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(10), d(14), d(10))
            setBackgroundColor(p.sheetBg)
        }

        val headerTv = TextView(activity).apply {
            text = tr(
                "Позиція захисту від спойлерів: ${currentLocation.citationLabel()}",
                "Spoiler guard position: ${currentLocation.citationLabel()}",
            )
            textSize = 12f
            setTextColor(p.secondaryText)
            tag = "glossary_position_label"
        }
        root.addView(headerTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(6) })

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchEt = EditText(activity).apply {
            setText(initialQuery)
            hint = tr("Пошук за ім'ям або псевдонімом...", "Search name or alias...")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
            setSingleLine(true)
            tag = "glossary_search_input"
        }
        val addBtn = Button(activity).apply {
            text = tr("+ Запис", "+ Entry")
            tag = "glossary_add_btn"
        }
        topRow.addView(searchEt, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topRow.addView(addBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = d(6) })
        root.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "glossary_list_container"
        }
        val scroll = ScrollView(activity).apply { addView(listContainer) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, d(300)))

        val dialog = AlertDialog.Builder(activity)
            .setTitle(tr("Глосарій без спойлерів", "Spoiler-Aware Glossary"))
            .setView(root)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        fun reload() {
            listContainer.removeAllViews()
            val allEntries = db.listGlossaryEntries(book.id, editionKey)
            val factsByEntry = db.listGlossaryFacts(book.id, editionKey)
            val q = searchEt.text.toString().trim()
            val items: List<SpoilerFilteredEntry> = if (q.isNotEmpty()) {
                GlossarySpoilerFilter.matchSelection(allEntries, factsByEntry, q, currentLocation, revealedIds)
            } else {
                GlossarySpoilerFilter.filterAll(allEntries, factsByEntry, currentLocation, revealedIds, includeFutureEntries = false)
            }

            if (items.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = tr(
                        "Немає записів глосарію до поточної позиції читання.",
                        "No glossary entries visible up to your current reading position.",
                    )
                    setTextColor(p.secondaryText)
                    setPadding(d(8), d(16), d(8), d(16))
                })
                return
            }

            for (item in items) {
                val entry = item.entry
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(d(10), d(8), d(10), d(8))
                    setBackgroundColor(p.cardBg)
                }
                val titleTv = TextView(activity).apply {
                    text = "${entry.displayTitle()} · ${AppStrings.t(activity, entry.category.labelUk, entry.category.labelEn)}"
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(p.primaryText)
                }
                card.addView(titleTv)

                val metaText = buildString {
                    append(tr("Перша поява: ", "First seen: ")).append(entry.firstLocation.citationLabel())
                    if (entry.aliases.isNotEmpty()) {
                        append(" · ").append(tr("Псевдоніми: ", "Aliases: ")).append(entry.aliases.joinToString(", "))
                    }
                }
                card.addView(TextView(activity).apply {
                    text = metaText
                    textSize = 12f
                    setTextColor(p.secondaryText)
                })

                for (fact in item.visibleFacts) {
                    val factTv = TextView(activity).apply {
                        text = "• [${fact.location.citationLabel()}] ${fact.factText}"
                        textSize = 13f
                        setTextColor(p.primaryText)
                        setPadding(0, d(4), 0, d(2))
                        setOnClickListener {
                            dialog.dismiss()
                            onJumpToLocation(fact.location, fact.locatorJson)
                        }
                    }
                    card.addView(factTv)
                }

                if (item.hiddenFutureCount > 0) {
                    val revealBtn = Button(activity).apply {
                        text = tr(
                            "Показати ${item.hiddenFutureCount} пізніших фактів (спойлер)",
                            "Reveal ${item.hiddenFutureCount} later spoiler(s)",
                        )
                        tag = "glossary_reveal_${entry.id}"
                        setOnClickListener {
                            revealedIds.add(entry.id)
                            reload()
                        }
                    }
                    card.addView(revealBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })
                }

                val addFactBtn = Button(activity).apply {
                    text = tr("+ Додати факт у поточній позиції", "+ Add fact at current location")
                    setOnClickListener {
                        showAddFactDialog(activity, db, book, editionKey, entry, currentLocation) { reload() }
                    }
                }
                card.addView(addFactBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })

                listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })
            }
        }

        addBtn.setOnClickListener {
            showCreateEntryDialog(
                activity = activity,
                db = db,
                prefs = prefs,
                book = book,
                initialName = searchEt.text.toString().trim(),
                initialFact = "",
                currentLocation = currentLocation,
                locatorJson = null,
                onSaved = { reload() },
            )
        }

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { reload() }
        })

        dialog.setOnDismissListener { onDismissed?.invoke() }
        reload()
        dialog.show()
        return dialog
    }

    fun showCreateEntryDialog(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        initialName: String,
        initialFact: String,
        currentLocation: BookLocation,
        locatorJson: String?,
        onSaved: () -> Unit,
    ) {
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val editionKey = GlossaryStore.editionKeyFor(book.id, book.contentSha256)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(10), d(16), d(10))
        }
        val nameEt = EditText(activity).apply {
            setText(initialName)
            hint = tr("Канонічне ім'я / термін", "Canonical name / term")
        }
        val disambigEt = EditText(activity).apply {
            hint = tr("Уточнення (для тезок, напр. 'старший')", "Disambiguator (for shared names, e.g. 'the elder')")
        }
        val aliasesEt = EditText(activity).apply {
            hint = tr("Псевдоніми через кому (напр. Тінь, Вартовий)", "Aliases comma-separated (e.g. Shadow, Watchman)")
        }
        val factEt = EditText(activity).apply {
            setText(initialFact)
            hint = tr("Факт у позиції ${currentLocation.citationLabel()}", "Fact at ${currentLocation.citationLabel()}")
        }
        container.addView(nameEt)
        container.addView(disambigEt)
        container.addView(aliasesEt)
        container.addView(factEt)

        AlertDialog.Builder(activity)
            .setTitle(tr("Новий запис глосарію", "New Glossary Entry"))
            .setView(container)
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                val name = nameEt.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val aliases = aliasesEt.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                val entryId = db.addGlossaryEntry(
                    GlossaryEntry(
                        bookId = book.id,
                        editionKey = editionKey,
                        canonicalName = name,
                        disambiguator = disambigEt.text.toString().trim(),
                        category = GlossaryCategory.CHARACTER,
                        aliases = aliases,
                        firstLocation = currentLocation,
                        firstLocatorJson = locatorJson,
                        sourceKind = GlossarySourceKind.SELECTION,
                    )
                )
                val factText = factEt.text.toString().trim()
                if (factText.isNotEmpty() && entryId > 0L) {
                    db.addGlossaryFact(
                        GlossaryFact(
                            entryId = entryId,
                            bookId = book.id,
                            editionKey = editionKey,
                            factText = factText,
                            location = currentLocation,
                            locatorJson = locatorJson,
                        )
                    )
                }
                Toast.makeText(activity, tr("Додано в глосарій", "Added to glossary"), Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .show()
    }

    private fun showAddFactDialog(
        activity: Activity,
        db: BookDatabase,
        book: BookRecord,
        editionKey: String,
        entry: GlossaryEntry,
        currentLocation: BookLocation,
        onSaved: () -> Unit,
    ) {
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val factEt = EditText(activity).apply {
            hint = tr("Факт у позиції ${currentLocation.citationLabel()}", "Fact at ${currentLocation.citationLabel()}")
        }
        AlertDialog.Builder(activity)
            .setTitle("${entry.displayTitle()} · ${currentLocation.citationLabel()}")
            .setView(factEt)
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                val text = factEt.text.toString().trim()
                if (text.isNotEmpty()) {
                    db.addGlossaryFact(
                        GlossaryFact(
                            entryId = entry.id,
                            bookId = book.id,
                            editionKey = editionKey,
                            factText = text,
                            location = currentLocation,
                        )
                    )
                    onSaved()
                }
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .show()
    }
}
