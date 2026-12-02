package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.dictionary.DictionaryEntry
import com.holos.reader.dictionary.DictionaryLookupMode
import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupResult
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.LocalDictionaryEngine
import com.holos.reader.dictionary.OptionalServerDictionaryClient
import com.holos.reader.dictionary.OptionalServerLookupConfig
import com.holos.reader.dictionary.ServerLookupOutcome
import com.holos.reader.dictionary.UkrainianMorphology
import com.holos.reader.dictionary.VocabularyEntry
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.glossary.GlossaryStore
import com.holos.reader.tts.ReaderPreferences
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline-first dictionary lookup & translation dialog (#194) with optional opt-in server
 * disclosure (HolosReaderServer #28) and zero reading-position or narration disruption.
 */
object DictionaryLookupDialog {

    private val lookupExecutor = Executors.newSingleThreadExecutor()

    fun show(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        engine: LocalDictionaryEngine,
        initialWord: String,
        paragraphText: String,
        spineIndex: Int,
        blockIndex: Int,
        locatorJson: String?,
        onOpenVocabulary: () -> Unit,
        onAddToGlossary: (selectedWord: String, definitionHint: String) -> Unit,
        onDismissed: (() -> Unit)? = null,
    ): AlertDialog {
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val p = UiTheme.readerPalette(prefs)

        val wordsInBlock = UkrainianMorphology.extractWords(paragraphText, maxWords = 32)
        val initialQuery = initialWord.trim().ifBlank { wordsInBlock.firstOrNull()?.raw.orEmpty() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(12), d(16), d(12))
            setBackgroundColor(p.sheetBg)
        }

        val queryRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val queryEt = EditText(activity).apply {
            setText(initialQuery)
            hint = tr("Слово або фраза...", "Word or phrase...")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
            setSingleLine(true)
            tag = "dict_query_input"
        }
        val lookupBtn = Button(activity).apply {
            text = tr("Шукати", "Look up")
            tag = "dict_lookup_btn"
        }
        queryRow.addView(queryEt, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        queryRow.addView(lookupBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = d(8) })
        root.addView(queryRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Language direction selector row
        var selectedTargetLang = prefs.dictionaryTargetLang
        val dirRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, d(6), 0, d(4))
        }
        val dirLabel = TextView(activity).apply {
            textSize = 12f
            setTextColor(p.secondaryText)
            tag = "dict_direction_label"
        }
        val toggleDirBtn = Button(activity).apply {
            textSize = 12f
            tag = "dict_toggle_direction_btn"
        }
        dirRow.addView(dirLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        dirRow.addView(toggleDirBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(dirRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Quick word picker chips from current paragraph
        val wordChipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, d(4), 0, d(4))
        }
        if (wordsInBlock.isNotEmpty()) {
            val wordScroller = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(wordChipsRow)
            }
            root.addView(wordScroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        // Alternatives / ambiguous lemmas row
        val altLabel = TextView(activity).apply {
            text = tr("Альтернативні леми / значення:", "Alternative lemmas / senses:")
            textSize = 12f
            setTextColor(p.secondaryText)
            visibility = View.GONE
            setPadding(0, d(6), 0, d(2))
        }
        val altChipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "dict_alternatives_row"
        }
        val altScroller = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(altChipsRow)
        }
        root.addView(altLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(altScroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Result card
        val resultScroll = ScrollView(activity)
        val resultContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(8), d(8), d(8), d(8))
        }
        val headwordTv = TextView(activity).apply {
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(p.primaryText)
            tag = "dict_headword"
        }
        val metaTv = TextView(activity).apply {
            textSize = 12f
            setTextColor(p.secondaryText)
            tag = "dict_meta"
        }
        val translationTv = TextView(activity).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(p.accentBlue)
            setPadding(0, d(6), 0, 0)
            tag = "dict_translation"
        }
        val definitionTv = TextView(activity).apply {
            textSize = 14f
            setTextColor(p.primaryText)
            setPadding(0, d(6), 0, 0)
            tag = "dict_definition"
        }
        val exampleTv = TextView(activity).apply {
            textSize = 13f
            setTypeface(null, Typeface.ITALIC)
            setTextColor(p.secondaryText)
            setPadding(0, d(6), 0, 0)
        }
        resultContainer.addView(headwordTv)
        resultContainer.addView(metaTv)
        resultContainer.addView(translationTv)
        resultContainer.addView(definitionTv)
        resultContainer.addView(exampleTv)
        resultScroll.addView(resultContainer)
        root.addView(resultScroll, LinearLayout.LayoutParams(MATCH_PARENT, d(180)))

        // Action buttons row
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, d(8), 0, 0)
        }
        val saveVocabBtn = Button(activity).apply {
            text = tr("Зберегти у словник", "Save word")
            tag = "dict_save_vocab_btn"
        }
        val addGlossaryBtn = Button(activity).apply {
            text = tr("У глосарій", "Add to glossary")
            tag = "dict_add_glossary_btn"
        }
        val reviewVocabBtn = Button(activity).apply {
            text = tr("Мій словник", "Vocabulary")
            tag = "dict_open_vocab_btn"
        }
        actionsRow.addView(saveVocabBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        actionsRow.addView(addGlossaryBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(4) })
        actionsRow.addView(reviewVocabBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(4) })
        root.addView(actionsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Optional server lookup & translation buttons (strictly opt-in, separate from narration)
        val serverActionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (prefs.dictionaryServerLookupEnabled) View.VISIBLE else View.GONE
            setPadding(0, d(4), 0, 0)
        }
        val serverLookupBtn = Button(activity).apply {
            text = tr("Сервер: Словник...", "Server lookup...")
            tag = "dict_server_lookup_btn"
        }
        val serverTranslateBtn = Button(activity).apply {
            text = tr("Сервер: Переклад...", "Server translate...")
            tag = "dict_server_translate_btn"
        }
        serverActionsRow.addView(serverLookupBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        serverActionsRow.addView(serverTranslateBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(4) })
        root.addView(serverActionsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        var currentResult: DictionaryLookupResult? = null
        var selectedEntryIndex = 0
        var activeServerCancel: AtomicBoolean? = null

        fun renderSelectedEntry(
            res: DictionaryLookupResult,
            idx: Int,
            modeBadge: String? = null,
        ) {
            currentResult = res
            selectedEntryIndex = idx.coerceIn(0, (res.entries.size - 1).coerceAtLeast(0))
            val sourceTag = modeBadge ?: if (res.isOfflineLocal) tr("Офлайн", "Offline") else tr("Сервер", "Server")
            val dirText = "${res.resolvedSourceLang.uppercase()} → ${res.targetLang.uppercase()} · $sourceTag"
            dirLabel.text = dirText
            toggleDirBtn.text = tr("Ціль: ${selectedTargetLang.uppercase()}", "Target: ${selectedTargetLang.uppercase()}")

            altChipsRow.removeAllViews()
            if (res.entries.size > 1) {
                altLabel.visibility = View.VISIBLE
                altScroller.visibility = View.VISIBLE
                res.entries.forEachIndexed { i, e ->
                    val chip = TextView(activity).apply {
                        text = if (e.partOfSpeech.isNotBlank()) "${e.stressedHeadword} (${e.partOfSpeech})" else e.stressedHeadword
                        textSize = 12f
                        setPadding(d(10), d(6), d(10), d(6))
                        setTextColor(if (i == selectedEntryIndex) p.sheetBg else p.primaryText)
                        background = GradientDrawable().apply {
                            cornerRadius = d(14).toFloat()
                            setColor(if (i == selectedEntryIndex) p.accentBlue else p.cardBg)
                        }
                        tag = "dict_alt_chip_$i"
                        setOnClickListener { renderSelectedEntry(res, i) }
                    }
                    altChipsRow.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(6) })
                }
            } else {
                altLabel.visibility = View.GONE
                altScroller.visibility = View.GONE
            }

            val entry: DictionaryEntry? = res.entries.getOrNull(selectedEntryIndex)
            if (entry != null) {
                headwordTv.text = entry.stressedHeadword.ifBlank { entry.headword }
                metaTv.text = buildString {
                    if (entry.partOfSpeech.isNotBlank()) append(entry.partOfSpeech).append(" · ")
                    append(entry.packName)
                    if (entry.packLicense.isNotBlank()) append(" (").append(entry.packLicense).append(')')
                }
                translationTv.text = if (entry.translation.isNotBlank()) {
                    "${tr("Переклад", "Translation")}: ${entry.translation}"
                } else ""
                translationTv.visibility = if (entry.translation.isNotBlank()) View.VISIBLE else View.GONE
                definitionTv.text = entry.definition
                exampleTv.text = entry.example
                exampleTv.visibility = if (entry.example.isNotBlank()) View.VISIBLE else View.GONE
                saveVocabBtn.isEnabled = true
            } else if (res.status == DictionaryLookupStatus.MISSING_DICTIONARY) {
                headwordTv.text = tr("Словник не встановлено", "Dictionary pack missing")
                metaTv.text = dirText
                translationTv.visibility = View.GONE
                definitionTv.text = res.missingPackMessage.orEmpty()
                exampleTv.visibility = View.GONE
                saveVocabBtn.isEnabled = false
            } else {
                headwordTv.text = res.query.ifBlank { tr("Немає запиту", "No query") }
                metaTv.text = tr("Збігів у локальних словниках не знайдено", "No local dictionary entry found")
                translationTv.visibility = View.GONE
                definitionTv.text = tr(
                    "Ви все одно можете зберегти слово для повторення або додати його в глосарій.",
                    "You can still save this word to vocabulary or add it to the spoiler-aware glossary.",
                )
                exampleTv.visibility = View.GONE
                saveVocabBtn.isEnabled = res.normalizedQuery.isNotEmpty()
            }
        }

        fun runOfflineLookup(rawWord: String) {
            val req = DictionaryLookupRequest(
                selectedText = rawWord,
                sourceLang = prefs.dictionarySourceLang,
                targetLang = selectedTargetLang,
                preferBilingual = prefs.dictionaryPreferBilingual,
            )
            val res = engine.lookup(req)
            renderSelectedEntry(res, 0)
        }

        for (w in wordsInBlock) {
            val chip = TextView(activity).apply {
                text = w.raw
                textSize = 12f
                setPadding(d(8), d(4), d(8), d(4))
                setTextColor(p.primaryText)
                background = GradientDrawable().apply {
                    cornerRadius = d(12).toFloat()
                    setColor(p.cardBg)
                }
                setOnClickListener {
                    queryEt.setText(w.raw)
                    runOfflineLookup(w.raw)
                }
            }
            wordChipsRow.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = d(4) })
        }

        lookupBtn.setOnClickListener { runOfflineLookup(queryEt.text.toString()) }
        toggleDirBtn.setOnClickListener {
            selectedTargetLang = when (selectedTargetLang) {
                "en" -> "uk"
                "uk" -> "de" // lets user test missing-pack behavior or third-language packs cleanly
                else -> "en"
            }
            prefs.dictionaryTargetLang = selectedTargetLang
            runOfflineLookup(queryEt.text.toString())
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(tr("Офлайн-словник", "Offline Dictionary"))
            .setView(root)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        saveVocabBtn.setOnClickListener {
            val res = currentResult ?: return@setOnClickListener
            val entry = res.entries.getOrNull(selectedEntryIndex)
            val surface = queryEt.text.toString().trim().ifBlank { res.query }
            val lemma = entry?.lemma ?: res.normalizedQuery
            if (lemma.isBlank()) return@setOnClickListener
            val editionKey = GlossaryStore.editionKeyFor(book.id, book.contentSha256)
            db.saveVocabularyEntry(
                VocabularyEntry(
                    bookId = book.id,
                    editionKey = editionKey,
                    surfaceForm = surface,
                    lemma = lemma,
                    stressedForm = entry?.stressedHeadword ?: surface,
                    definition = entry?.definition.orEmpty(),
                    translation = entry?.translation.orEmpty(),
                    sourceLang = res.resolvedSourceLang,
                    targetLang = res.targetLang,
                    dictionaryName = entry?.packName ?: "Manual",
                    contextSnippet = paragraphText.take(220),
                    spineIndex = spineIndex,
                    blockIndex = blockIndex,
                    locatorJson = locatorJson,
                )
            )
            Toast.makeText(activity, tr("Збережено у словник", "Saved to vocabulary"), Toast.LENGTH_SHORT).show()
        }

        addGlossaryBtn.setOnClickListener {
            val res = currentResult
            val entry = res?.entries?.getOrNull(selectedEntryIndex)
            val word = queryEt.text.toString().trim().ifBlank { entry?.headword.orEmpty() }
            dialog.dismiss()
            onAddToGlossary(word, entry?.definition.orEmpty())
        }

        reviewVocabBtn.setOnClickListener {
            dialog.dismiss()
            onOpenVocabulary()
        }

        fun launchOptionalServerRequest(mode: DictionaryLookupMode) {
            val rawWord = queryEt.text.toString().trim()
            if (rawWord.isEmpty()) return
            val cfg = OptionalServerLookupConfig(
                enabled = prefs.dictionaryServerLookupEnabled,
                baseOrigin = prefs.dictionaryServerOrigin,
                bearerToken = prefs.dictionaryServerToken,
                allowExternalProviderTransfer = prefs.dictionaryServerAllowExternal,
            )
            val req = DictionaryLookupRequest(
                selectedText = rawWord,
                sourceLang = prefs.dictionarySourceLang,
                targetLang = selectedTargetLang,
                preferBilingual = prefs.dictionaryPreferBilingual,
            )
            val boundedContext = paragraphText.trim().take(180).takeIf { it.isNotEmpty() }
            val discLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(d(20), d(10), d(20), d(4))
            }
            val discText = TextView(activity).apply {
                text = OptionalServerDictionaryClient.buildDisclosure(cfg, req, approvedContext = null, mode = mode).summaryText()
                textSize = 13f
            }
            discLayout.addView(discText)
            val includeContextCb = CheckBox(activity).apply {
                text = tr("Також надіслати фрагмент контексту (окрема згода)", "Also send bounded context snippet (separate consent)")
                isChecked = false
                tag = "dict_disclosure_context_cb"
                visibility = if (boundedContext != null) View.VISIBLE else View.GONE
            }
            includeContextCb.setOnCheckedChangeListener { _, checked ->
                val ctx = if (checked) boundedContext else null
                discText.text = OptionalServerDictionaryClient.buildDisclosure(cfg, req, approvedContext = ctx, mode = mode).summaryText()
            }
            discLayout.addView(includeContextCb)

            val title = if (mode == DictionaryLookupMode.TRANSLATE) {
                tr("Підтвердити переклад на сервері", "Confirm optional server translation")
            } else {
                tr("Підтвердити пошук на сервері", "Confirm optional server lookup")
            }
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(discLayout)
                .setPositiveButton(tr("Надіслати", "Send")) { _, _ ->
                    activeServerCancel?.set(true)
                    val cancelToken = AtomicBoolean(false)
                    activeServerCancel = cancelToken
                    val approvedCtx = if (includeContextCb.isChecked) boundedContext else null
                    lookupExecutor.execute {
                        val outcome = OptionalServerDictionaryClient.lookupWithFallback(
                            config = cfg.copy(allowApprovedContext = approvedCtx != null),
                            request = req,
                            localEngine = engine,
                            userConfirmedDisclosure = true,
                            approvedContext = approvedCtx,
                            cancelled = cancelToken,
                            mode = mode,
                        )
                        activity.runOnUiThread {
                            if (!dialog.isShowing) return@runOnUiThread
                            when (outcome) {
                                is ServerLookupOutcome.Success -> {
                                    val baseBadge = if (outcome.mode == DictionaryLookupMode.TRANSLATE) {
                                        tr("Сервер · Переклад", "Server · Translate")
                                    } else {
                                        tr("Сервер · Словник", "Server · Lookup")
                                    }
                                    val badge = if (outcome.fromCache) "$baseBadge (${tr("кеш", "cached")})" else baseBadge
                                    renderSelectedEntry(outcome.result, 0, modeBadge = badge)
                                }
                                is ServerLookupOutcome.Disabled -> renderSelectedEntry(outcome.fallback, 0)
                                is ServerLookupOutcome.Unsupported -> {
                                    Toast.makeText(activity, outcome.reason, Toast.LENGTH_SHORT).show()
                                    renderSelectedEntry(outcome.fallback, 0)
                                }
                                is ServerLookupOutcome.Unavailable -> {
                                    Toast.makeText(activity, outcome.reason, Toast.LENGTH_SHORT).show()
                                    renderSelectedEntry(outcome.fallback, 0)
                                }
                                is ServerLookupOutcome.Timeout -> {
                                    Toast.makeText(activity, outcome.reason, Toast.LENGTH_SHORT).show()
                                    renderSelectedEntry(outcome.fallback, 0)
                                }
                                is ServerLookupOutcome.Cancelled -> renderSelectedEntry(outcome.fallback, 0)
                            }
                        }
                    }
                }
                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                .show()
        }

        serverLookupBtn.setOnClickListener { launchOptionalServerRequest(DictionaryLookupMode.LOOKUP) }
        serverTranslateBtn.setOnClickListener { launchOptionalServerRequest(DictionaryLookupMode.TRANSLATE) }

        dialog.setOnDismissListener {
            activeServerCancel?.set(true)
            onDismissed?.invoke()
        }
        runOfflineLookup(initialQuery)
        dialog.show()
        return dialog
    }
}
