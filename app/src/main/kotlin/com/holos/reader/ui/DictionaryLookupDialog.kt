package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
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
import com.holos.reader.dictionary.DictionaryDirection
import com.holos.reader.dictionary.DictionaryEntry
import com.holos.reader.dictionary.DictionaryLookupMode
import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupResult
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.LocalDictionaryEngine
import com.holos.reader.dictionary.OptionalServerDictionaryClient
import com.holos.reader.dictionary.OptionalServerLookupConfig
import com.holos.reader.dictionary.ServerLookupContinuation
import com.holos.reader.dictionary.ServerLookupOutcome
import com.holos.reader.dictionary.UkrainianMorphology
import com.holos.reader.dictionary.VocabularyEntry
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.glossary.GlossaryStore
import com.holos.reader.tts.ReaderPreferences
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline-first dictionary lookup & translation dialog (#194) with optional opt-in server
 * disclosure (HolosReaderServer #28) and zero reading-position or narration disruption.
 */
/**
 * Pure-JVM state guards for [DictionaryLookupDialog] (#363, #378).
 */
internal object DictionaryLookupGuard {
    data class CapturedLookupEvidence(
        val book: BookRecord,
        val location: com.holos.reader.glossary.BookLocation,
        val locator: com.holos.reader.epub.PublicationLocator,
        val locatorJson: String,
    )

    /**
     * Captures a single immutable evidence pair (BookLocation + PublicationLocator JSON) at
     * dictionary lookup time so TTS or Media Overlay chapter auto-advance never mixes the
     * newly active chapter with the lookup paragraph's locator when adding to the glossary.
     */
    fun captureLookupEvidence(
        book: BookRecord,
        spine: List<com.holos.reader.epub.SpineItem>,
        spineIndex: Int,
        blocks: List<com.holos.reader.epub.ReaderBlock>,
        block: com.holos.reader.epub.ReaderBlock,
        preCapturedLocator: com.holos.reader.epub.PublicationLocator? = null,
    ): CapturedLookupEvidence {
        val loc = preCapturedLocator ?: com.holos.reader.epub.PublicationLocatorResolver.capture(
            publicationId = book.id,
            contentSha256 = book.contentSha256,
            spine = spine,
            spineIndex = spineIndex,
            blocks = blocks,
            blockIndex = block.index,
            startOffset = 0,
            endOffset = block.text.length.coerceAtMost(200),
        )
        return CapturedLookupEvidence(
            book = book,
            location = com.holos.reader.glossary.BookLocation(loc.spineIndex, loc.blockIndex),
            locator = loc,
            locatorJson = loc.toJson(),
        )
    }

    fun isSnapshotCoherent(
        result: DictionaryLookupResult?,
        liveQuery: String,
        liveTargetLang: String,
    ): Boolean {
        if (result == null) return false
        return result.query.trim() == liveQuery.trim() &&
            result.targetLang.equals(liveTargetLang, ignoreCase = true)
    }

    fun shouldAcceptServerCallback(
        requestSeq: Long,
        activeSeq: Long,
        requestQuery: String,
        liveQuery: String,
        requestTargetLang: String,
        liveTargetLang: String,
    ): Boolean =
        requestSeq == activeSeq &&
            requestQuery.trim() == liveQuery.trim() &&
            requestTargetLang.equals(liveTargetLang, ignoreCase = true)

    fun chooseDisplayResultAfterServerSuccess(
        serverResult: DictionaryLookupResult,
        existingLocal: DictionaryLookupResult?,
    ): Pair<DictionaryLookupResult, Boolean> {
        val serverMissed = serverResult.entries.isEmpty() || serverResult.status == DictionaryLookupStatus.NOT_FOUND
        if (serverMissed && existingLocal != null && existingLocal.isOfflineLocal && existingLocal.entries.isNotEmpty() &&
            isSnapshotCoherent(existingLocal, serverResult.query, serverResult.targetLang) &&
            existingLocal.resolvedSourceLang.equals(serverResult.resolvedSourceLang, ignoreCase = true)
        ) {
            return existingLocal to true // preserved local entry after server no-match
        }
        return serverResult to false
    }

    /**
     * R565: Builds human-distinguishable chip labels for multi-sense results.
     * Starts with headword (+ POS) and progressively refines colliding labels using
     * translation, definition, example, and finally a 1-based ordinal suffix when
     * entries share identical prefixes or blank fields.
     */
    fun formatSenseChipLabels(entries: List<DictionaryEntry>): List<String> {
        if (entries.isEmpty()) return emptyList()
        val labels = entries.map { e ->
            if (e.partOfSpeech.isNotBlank()) "${e.stressedHeadword} (${e.partOfSpeech})" else e.stressedHeadword
        }.toMutableList()

        fun refineCollidingGroups(extractor: (DictionaryEntry) -> String, maxLen: Int) {
            val groups = labels.indices.groupBy { labels[it] }
            for ((_, indices) in groups) {
                if (indices.size <= 1) continue
                val values = indices.map { extractor(entries[it]).trim() }
                if (values.any { it.isNotEmpty() } && values.distinct().size > 1) {
                    for (idx in indices) {
                        val v = extractor(entries[idx]).trim()
                        if (v.isNotEmpty()) {
                            labels[idx] = "${labels[idx]} · ${v.take(maxLen)}"
                        }
                    }
                }
            }
        }

        refineCollidingGroups({ it.translation }, 24)
        refineCollidingGroups({ it.definition }, 24)
        refineCollidingGroups({ it.example }, 28)

        val finalGroups = labels.indices.groupBy { labels[it] }
        for ((_, indices) in finalGroups) {
            if (indices.size <= 1) continue
            indices.forEachIndexed { pos, idx ->
                labels[idx] = "${labels[idx]} #${pos + 1}"
            }
        }
        return labels
    }

    /**
     * R608: Tracks the currently displayed result, selected sense index, and origin/mode badge
     * so switching senses within the same response preserves Lookup/Translate, cached, and
     * offline-fallback attribution while a fresh lookup replaces it cleanly.
     */
    data class DisplayedSenseState(
        val result: DictionaryLookupResult,
        val selectedIndex: Int,
        val sourceBadge: String,
    ) {
        fun switchSense(newIndex: Int): DisplayedSenseState =
            copy(selectedIndex = newIndex.coerceIn(0, (result.entries.size - 1).coerceAtLeast(0)))
    }

    fun resolveSourceBadge(
        result: DictionaryLookupResult,
        explicitBadge: String?,
        offlineDefault: String = "Offline",
        serverDefault: String = "Server",
    ): String =
        explicitBadge?.takeIf { it.isNotBlank() }
            ?: if (result.isOfflineLocal) offlineDefault else serverDefault

    fun isContinuationCoherent(
        continuation: ServerLookupContinuation?,
        result: DictionaryLookupResult?,
        liveQuery: String,
        liveTargetLang: String,
        liveOrigin: String,
    ): Boolean {
        if (continuation == null || result == null || result.isOfflineLocal || !result.truncated) return false
        return isSnapshotCoherent(result, liveQuery, liveTargetLang) &&
            continuation.disclosure.selectedTextToSend.trim() == liveQuery.trim() &&
            continuation.disclosure.targetLang.equals(liveTargetLang, ignoreCase = true) &&
            continuation.disclosure.sourceLang.equals(result.resolvedSourceLang, ignoreCase = true) &&
            continuation.origin == liveOrigin.trim().trimEnd('/') &&
            continuation.nextOffset > 0 &&
            (continuation.totalMatches == null || continuation.nextOffset < continuation.totalMatches)
    }
}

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
        var selectedSourceLang = prefs.dictionarySourceLang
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
            text = tr("Напрямок…", "Direction…")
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
        val loadMoreBtn = Button(activity).apply {
            text = tr("Завантажити ще…", "Load more…")
            textSize = 12f
            visibility = View.GONE
            isEnabled = false
            tag = "dict_load_more_btn"
        }
        root.addView(altLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(altScroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(loadMoreBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = d(4) })

        // Result card (R768: flows naturally inside outer dialog ScrollView so all actions stay reachable)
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
        root.addView(resultContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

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

        // R336: Discoverable opt-in settings path for optional server dictionary & translation (independent of narration).
        val serverSettingsBtn = Button(activity).apply {
            text = tr("Налаштування серверного словника...", "Server dictionary settings...")
            textSize = 12f
            tag = "dict_server_settings_btn"
        }
        root.addView(serverSettingsBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })

        var currentResult: DictionaryLookupResult? = null
        var lastLocalResult: DictionaryLookupResult? = null
        var selectedEntryIndex = 0
        var currentModeBadge: String? = null
        var activeContinuation: ServerLookupContinuation? = null
        var activeContinuationConfig: OptionalServerLookupConfig? = null
        var activeServerCancel: AtomicBoolean? = null
        var lookupSeq = 0L

        fun updateLoadMoreButton() {
            val canLoadMore = DictionaryLookupGuard.isContinuationCoherent(
                continuation = activeContinuation,
                result = currentResult,
                liveQuery = queryEt.text.toString(),
                liveTargetLang = selectedTargetLang,
                liveOrigin = activeContinuationConfig?.baseOrigin.orEmpty(),
            )
            loadMoreBtn.visibility = if (canLoadMore) View.VISIBLE else View.GONE
            loadMoreBtn.isEnabled = canLoadMore
        }

        fun cancelPendingServerRequest() {
            activeServerCancel?.set(true)
            activeServerCancel = null
            lookupSeq++
        }

        fun invalidateServerRequest() {
            activeServerCancel?.set(true)
            activeServerCancel = null
            activeContinuation = null
            activeContinuationConfig = null
            loadMoreBtn.visibility = View.GONE
            loadMoreBtn.isEnabled = false
            lookupSeq++
        }

        fun matchesSelection(result: DictionaryLookupResult?, query: String): Boolean =
            DictionaryLookupGuard.isSnapshotCoherent(result, query, selectedTargetLang) &&
                result?.resolvedSourceLang == DictionaryDirection.resolveSource(selectedSourceLang, query)

        fun refreshResultActions() {
            val result = currentResult
            val isCurrent = matchesSelection(result, queryEt.text.toString())
            saveVocabBtn.isEnabled = isCurrent && result != null &&
                result.status != DictionaryLookupStatus.MISSING_DICTIONARY &&
                (result.entries.isNotEmpty() || result.normalizedQuery.isNotEmpty())
            addGlossaryBtn.isEnabled = isCurrent && !result?.query.isNullOrBlank()
        }

        fun showDirectionPicker(
            title: String,
            rawWord: String,
            directions: List<DictionaryDirection>,
            onSelected: (DictionaryDirection) -> Unit,
        ) {
            val labels = directions.map { direction ->
                val source = DictionaryDirection.resolveSource(direction.source, rawWord).uppercase(Locale.ROOT)
                val from = if (direction.source == "auto") tr("Авто ($source)", "Auto ($source)") else source
                "$from → ${direction.target.uppercase(Locale.ROOT)}"
            }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(labels) { _, index -> onSelected(directions[index]) }
                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                .show()
        }

        fun renderSelectedEntry(
            res: DictionaryLookupResult,
            idx: Int,
            modeBadge: String? = null,
        ) {
            currentResult = res
            selectedEntryIndex = idx.coerceIn(0, (res.entries.size - 1).coerceAtLeast(0))
            val sourceTag = DictionaryLookupGuard.resolveSourceBadge(
                result = res,
                explicitBadge = modeBadge,
                offlineDefault = tr("Офлайн", "Offline"),
                serverDefault = tr("Сервер", "Server"),
            )
            currentModeBadge = sourceTag
            val truncationSuffix = if (res.truncated) {
                val note = res.totalMatches?.let { total ->
                    tr("показано ${res.entries.size} з $total", "showing ${res.entries.size} of $total")
                } ?: tr("частковий список", "partial results")
                " · $note"
            } else {
                ""
            }
            val dirText = "${res.resolvedSourceLang.uppercase()} → ${res.targetLang.uppercase()} · $sourceTag$truncationSuffix"
            dirLabel.text = dirText

            altChipsRow.removeAllViews()
            if (res.entries.size > 1) {
                altLabel.visibility = View.VISIBLE
                altScroller.visibility = View.VISIBLE
                val chipLabels = DictionaryLookupGuard.formatSenseChipLabels(res.entries)
                res.entries.forEachIndexed { i, _ ->
                    val chipLabel = chipLabels[i]
                    val chip = TextView(activity).apply {
                        text = chipLabel
                        textSize = 12f
                        setPadding(d(10), d(6), d(10), d(6))
                        setTextColor(if (i == selectedEntryIndex) p.sheetBg else p.primaryText)
                        background = GradientDrawable().apply {
                            cornerRadius = d(14).toFloat()
                            setColor(if (i == selectedEntryIndex) p.accentBlue else p.cardBg)
                        }
                        tag = "dict_alt_chip_$i"
                        setOnClickListener { renderSelectedEntry(res, i, modeBadge = sourceTag) }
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
                    val langSuffix = if (entry.targetLang.isNotBlank() && !entry.targetLang.equals(res.targetLang, ignoreCase = true)) {
                        " (${entry.targetLang.uppercase(java.util.Locale.ROOT)})"
                    } else ""
                    "${tr("Переклад", "Translation")}$langSuffix: ${entry.translation}"
                } else ""
                translationTv.visibility = if (entry.translation.isNotBlank()) View.VISIBLE else View.GONE
                definitionTv.text = entry.definition
                definitionTv.visibility = if (entry.definition.isNotBlank()) View.VISIBLE else View.GONE
                exampleTv.text = entry.example
                exampleTv.visibility = if (entry.example.isNotBlank()) View.VISIBLE else View.GONE
            } else if (res.status == DictionaryLookupStatus.MISSING_DICTIONARY) {
                headwordTv.text = tr("Словник не встановлено", "Dictionary pack missing")
                metaTv.text = dirText
                translationTv.visibility = View.GONE
                definitionTv.text = res.missingPackMessage.orEmpty()
                definitionTv.visibility = View.VISIBLE
                exampleTv.visibility = View.GONE
            } else {
                headwordTv.text = res.query.ifBlank { tr("Немає запиту", "No query") }
                metaTv.text = if (res.isOfflineLocal) {
                    tr("Збігів у локальних словниках не знайдено", "No local dictionary entry found")
                } else {
                    tr("Збігів на сервері та в локальних словниках не знайдено", "No match on server or local dictionary")
                }
                translationTv.visibility = View.GONE
                definitionTv.text = tr(
                    "Ви все одно можете зберегти слово для повторення або додати його в глосарій.",
                    "You can still save this word to vocabulary or add it to the spoiler-aware glossary.",
                )
                definitionTv.visibility = View.VISIBLE
                exampleTv.visibility = View.GONE
            }
            refreshResultActions()
            updateLoadMoreButton()
        }

        fun runOfflineLookup(rawWord: String) {
            invalidateServerRequest()
            val req = DictionaryLookupRequest(
                selectedText = rawWord,
                sourceLang = selectedSourceLang,
                targetLang = selectedTargetLang,
                preferBilingual = prefs.dictionaryPreferBilingual,
            )
            val res = engine.lookup(req)
            lastLocalResult = res
            renderSelectedEntry(res, 0)
        }

        // R363: Fence Save/Glossary actions whenever query input diverges from displayed result snapshot.
        queryEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                invalidateServerRequest()
                refreshResultActions()
            }
        })

        serverSettingsBtn.setOnClickListener {
            cancelPendingServerRequest()
            val sLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(d(20), d(10), d(20), d(4))
            }
            val enableCb = CheckBox(activity).apply {
                text = tr(
                    "Увімкнути опційний серверний словник і переклад (окремо від озвучення)",
                    "Enable optional server dictionary & translation (separate from narration)",
                )
                isChecked = prefs.dictionaryServerLookupEnabled
                tag = "dict_settings_enable_cb"
            }
            val originEt = EditText(activity).apply {
                hint = tr("Адреса сервера (https://...)", "Server origin (https://...)")
                setText(prefs.dictionaryServerOrigin)
                isSingleLine = true
                tag = "dict_settings_origin_et"
            }
            val tokenEt = EditText(activity).apply {
                hint = tr("Токен доступу (опційно)", "Bearer token (optional)")
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(prefs.dictionaryServerToken)
                isSingleLine = true
                tag = "dict_settings_token_et"
            }
            val externalCb = CheckBox(activity).apply {
                text = tr(
                    "Дозволити зовнішні провайдери перекладу (якщо налаштовано на сервері)",
                    "Allow external translation providers (if configured on server)",
                )
                isChecked = prefs.dictionaryServerAllowExternal
                tag = "dict_settings_external_cb"
            }
            sLayout.addView(enableCb)
            sLayout.addView(originEt)
            sLayout.addView(tokenEt)
            sLayout.addView(externalCb)

            AlertDialog.Builder(activity)
                .setTitle(tr("Серверний словник", "Server Dictionary"))
                .setView(sLayout)
                .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                    val newEnabled = enableCb.isChecked
                    val newOrigin = originEt.text.toString().trim()
                    val newToken = tokenEt.text.toString().trim()
                    val newExternal = externalCb.isChecked
                    val changed = newEnabled != prefs.dictionaryServerLookupEnabled ||
                        newOrigin != prefs.dictionaryServerOrigin ||
                        newToken != prefs.dictionaryServerToken ||
                        newExternal != prefs.dictionaryServerAllowExternal
                    prefs.dictionaryServerLookupEnabled = newEnabled
                    prefs.dictionaryServerOrigin = newOrigin
                    prefs.dictionaryServerToken = newToken
                    prefs.dictionaryServerAllowExternal = newExternal
                    serverActionsRow.visibility = if (prefs.dictionaryServerLookupEnabled) View.VISIBLE else View.GONE
                    if (changed || !newEnabled) {
                        invalidateServerRequest()
                    } else {
                        updateLoadMoreButton()
                    }
                }
                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                .show()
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
            cancelPendingServerRequest()
            val directionSeq = lookupSeq
            val rawWord = queryEt.text.toString()
            val installed = engine.supportedLanguagePairs()
            val detected = DictionaryDirection.resolveSource("auto", rawWord)
            val automaticTargets = (listOf("en", "uk", "de", selectedTargetLang) +
                installed.filter { it.first == detected }.map { it.second }).distinct()
            val directions = automaticTargets.map { DictionaryDirection("auto", it) } +
                installed.sortedWith(compareBy({ it.first }, { it.second }))
                    .map { DictionaryDirection(it.first, it.second) }
            showDirectionPicker(tr("Напрямок офлайн-словника", "Offline dictionary direction"), rawWord, directions) {
                if (directionSeq != lookupSeq) return@showDirectionPicker
                selectedSourceLang = it.source
                selectedTargetLang = it.target
                prefs.dictionarySourceLang = it.source
                prefs.dictionaryTargetLang = it.target
                runOfflineLookup(rawWord)
            }
        }

        val dialogScroll = ScrollView(activity).apply {
            isFillViewport = true
            tag = "dict_outer_scroll"
            addView(root, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(tr("Офлайн-словник", "Offline Dictionary"))
            .setView(dialogScroll)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        saveVocabBtn.setOnClickListener {
            val res = currentResult ?: return@setOnClickListener
            // R363: Never mix an un-looked-up query edit with a previous result snapshot.
            if (!matchesSelection(res, queryEt.text.toString())) {
                Toast.makeText(activity, tr("Натисніть «Пошук» для оновлення", "Tap Lookup to refresh"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val entry = res.entries.getOrNull(selectedEntryIndex)
            val surface = res.query.trim()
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
                    partOfSpeech = entry?.partOfSpeech.orEmpty(),
                    definition = entry?.definition.orEmpty(),
                    translation = entry?.translation.orEmpty(),
                    example = entry?.example.orEmpty(),
                    // R444: Save the selected entry's actual language pair (e.g. bilingual fallback uk->en).
                    sourceLang = entry?.sourceLang?.ifBlank { res.resolvedSourceLang } ?: res.resolvedSourceLang,
                    targetLang = entry?.targetLang?.ifBlank { res.targetLang } ?: res.targetLang,
                    dictionaryName = entry?.packName ?: "Manual",
                    contextSnippet = com.holos.reader.dictionary.VocabularyStore.buildContextSnippet(
                        paragraphText = paragraphText,
                        query = surface,
                        locatorJson = locatorJson,
                    ),
                    spineIndex = spineIndex,
                    blockIndex = blockIndex,
                    locatorJson = locatorJson,
                )
            )
            Toast.makeText(activity, tr("Збережено у словник", "Saved to vocabulary"), Toast.LENGTH_SHORT).show()
        }

        addGlossaryBtn.setOnClickListener {
            val res = currentResult ?: return@setOnClickListener
            if (!matchesSelection(res, queryEt.text.toString())) {
                Toast.makeText(activity, tr("Натисніть «Пошук» для оновлення", "Tap Lookup to refresh"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val entry = res.entries.getOrNull(selectedEntryIndex)
            val word = res.query.trim().ifBlank { entry?.headword.orEmpty() }
            dialog.dismiss()
            val hint = listOfNotNull(entry?.definition, entry?.translation, entry?.example)
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            onAddToGlossary(word, hint)
        }

        reviewVocabBtn.setOnClickListener {
            dialog.dismiss()
            onOpenVocabulary()
        }

        fun confirmServerRequest(
            cfg: OptionalServerLookupConfig,
            req: DictionaryLookupRequest,
            mode: DictionaryLookupMode,
            isCurrentSelection: () -> Boolean,
        ) {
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
                    if (!isCurrentSelection()) return@setPositiveButton
                    selectedSourceLang = req.sourceLang
                    selectedTargetLang = req.targetLang
                    if (matchesSelection(lastLocalResult, req.selectedText)) {
                        invalidateServerRequest()
                    } else {
                        runOfflineLookup(req.selectedText)
                    }
                    val cancelToken = AtomicBoolean(false)
                    activeServerCancel = cancelToken
                    val requestSeq = lookupSeq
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
                            // R363: Discard stale/late async server callbacks if query, target, or request sequence changed.
                            if (!DictionaryLookupGuard.shouldAcceptServerCallback(
                                    requestSeq = requestSeq,
                                    activeSeq = lookupSeq,
                                    requestQuery = req.selectedText,
                                    liveQuery = queryEt.text.toString(),
                                    requestTargetLang = req.targetLang,
                                    liveTargetLang = selectedTargetLang,
                                )
                            ) {
                                return@runOnUiThread
                            }
                            when (outcome) {
                                is ServerLookupOutcome.Success -> {
                                    // R378: Preserve a matching local definition when the server finds no match (fresh or cached).
                                    val (chosen, preservedLocal) = DictionaryLookupGuard.chooseDisplayResultAfterServerSuccess(
                                        serverResult = outcome.result,
                                        existingLocal = lastLocalResult,
                                    )
                                    if (preservedLocal) {
                                        activeContinuation = null
                                        activeContinuationConfig = null
                                        Toast.makeText(
                                            activity,
                                            tr("На сервері не знайдено — показано локальний словник", "No server match — showing local dictionary"),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        renderSelectedEntry(
                                            chosen,
                                            0,
                                            modeBadge = tr("Офлайн · на сервері не знайдено", "Offline · no server match"),
                                        )
                                    } else {
                                        activeContinuation = outcome.continuation
                                        activeContinuationConfig = if (outcome.continuation != null) cfg else null
                                        val baseBadge = if (outcome.mode == DictionaryLookupMode.TRANSLATE) {
                                            tr("Сервер · Переклад", "Server · Translate")
                                        } else {
                                            tr("Сервер · Словник", "Server · Lookup")
                                        }
                                        val badge = if (outcome.fromCache) "$baseBadge (${tr("кеш", "cached")})" else baseBadge
                                        renderSelectedEntry(chosen, 0, modeBadge = badge)
                                    }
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

        fun launchOptionalServerRequest(mode: DictionaryLookupMode) {
            val rawWord = queryEt.text.toString().trim()
            if (rawWord.isEmpty()) return
            val cfg = OptionalServerLookupConfig(
                enabled = prefs.dictionaryServerLookupEnabled,
                baseOrigin = prefs.dictionaryServerOrigin,
                bearerToken = prefs.dictionaryServerToken,
                allowExternalProviderTransfer = prefs.dictionaryServerAllowExternal,
            )
            invalidateServerRequest()
            val requestSeq = lookupSeq
            val requestTarget = selectedTargetLang
            val cancelToken = AtomicBoolean(false)
            activeServerCancel = cancelToken

            fun isCurrentSelection(): Boolean = dialog.isShowing && DictionaryLookupGuard.shouldAcceptServerCallback(
                requestSeq, lookupSeq, rawWord, queryEt.text.toString(), requestTarget, selectedTargetLang,
            )

            lookupExecutor.execute {
                val capability = OptionalServerDictionaryClient.discoverCapability(cfg, cancelToken)
                val directions = capability?.selectableDirections(rawWord, mode).orEmpty()
                activity.runOnUiThread {
                    if (!isCurrentSelection()) return@runOnUiThread
                    if (directions.isEmpty()) {
                        val message = if (capability == null) {
                            tr("Серверний словник недоступний. Офлайн-пошук доступний.", "Server dictionary unavailable. You can still look up words offline.")
                        } else {
                            tr("Сервер не підтримує мовні напрямки для цієї дії.", "Server offers no language directions for this action.")
                        }
                        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val title = if (mode == DictionaryLookupMode.TRANSLATE) {
                        tr("Напрямок перекладу на сервері", "Server translation direction")
                    } else {
                        tr("Напрямок пошуку на сервері", "Server lookup direction")
                    }
                    showDirectionPicker(title, rawWord, directions) { direction ->
                        if (isCurrentSelection()) {
                            val req = DictionaryLookupRequest(
                                selectedText = rawWord,
                                sourceLang = direction.source,
                                targetLang = direction.target,
                                preferBilingual = prefs.dictionaryPreferBilingual,
                            )
                            confirmServerRequest(cfg, req, mode, ::isCurrentSelection)
                        }
                    }
                }
            }
        }

        loadMoreBtn.setOnClickListener {
            val res = currentResult ?: return@setOnClickListener
            val cont = activeContinuation ?: return@setOnClickListener
            val cfg = activeContinuationConfig ?: return@setOnClickListener
            if (!DictionaryLookupGuard.isContinuationCoherent(
                    continuation = cont,
                    result = res,
                    liveQuery = queryEt.text.toString(),
                    liveTargetLang = selectedTargetLang,
                    liveOrigin = cfg.baseOrigin,
                )
            ) {
                activeContinuation = null
                activeContinuationConfig = null
                updateLoadMoreButton()
                return@setOnClickListener
            }
            activeServerCancel?.set(true)
            val cancelToken = AtomicBoolean(false)
            activeServerCancel = cancelToken
            val requestSeq = ++lookupSeq
            val preservedBadge = currentModeBadge
            loadMoreBtn.isEnabled = false
            lookupExecutor.execute {
                val outcome = OptionalServerDictionaryClient.loadNextPage(
                    config = cfg,
                    currentResult = res,
                    continuation = cont,
                    cancelled = cancelToken,
                )
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (!DictionaryLookupGuard.shouldAcceptServerCallback(
                            requestSeq = requestSeq,
                            activeSeq = lookupSeq,
                            requestQuery = cont.disclosure.selectedTextToSend,
                            liveQuery = queryEt.text.toString(),
                            requestTargetLang = cont.disclosure.targetLang,
                            liveTargetLang = selectedTargetLang,
                        )
                    ) {
                        return@runOnUiThread
                    }
                    when (outcome) {
                        is ServerLookupOutcome.Success -> {
                            val liveSelected = currentResult?.entries?.getOrNull(selectedEntryIndex)
                            val restoredIndex = if (liveSelected != null) {
                                outcome.result.entries.indexOfFirst { it == liveSelected }
                                    .takeIf { it >= 0 } ?: selectedEntryIndex
                            } else {
                                selectedEntryIndex
                            }
                            activeContinuation = outcome.continuation
                            activeContinuationConfig = if (outcome.continuation != null) cfg else null
                            renderSelectedEntry(outcome.result, restoredIndex, modeBadge = preservedBadge)
                        }
                        is ServerLookupOutcome.Unsupported -> {
                            activeContinuation = null
                            activeContinuationConfig = null
                            Toast.makeText(activity, outcome.reason, Toast.LENGTH_SHORT).show()
                            updateLoadMoreButton()
                        }
                        is ServerLookupOutcome.Unavailable -> {
                            Toast.makeText(activity, outcome.reason, Toast.LENGTH_SHORT).show()
                            updateLoadMoreButton()
                        }
                        is ServerLookupOutcome.Timeout -> {
                            Toast.makeText(activity, outcome.reason, Toast.LENGTH_SHORT).show()
                            updateLoadMoreButton()
                        }
                        is ServerLookupOutcome.Disabled,
                        is ServerLookupOutcome.Cancelled -> updateLoadMoreButton()
                    }
                }
            }
        }

        serverLookupBtn.setOnClickListener { launchOptionalServerRequest(DictionaryLookupMode.LOOKUP) }
        serverTranslateBtn.setOnClickListener { launchOptionalServerRequest(DictionaryLookupMode.TRANSLATE) }

        dialog.setOnDismissListener {
            invalidateServerRequest()
            onDismissed?.invoke()
        }
        runOfflineLookup(initialQuery)
        dialog.show()
        return dialog
    }
}
