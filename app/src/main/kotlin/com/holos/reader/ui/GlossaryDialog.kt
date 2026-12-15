package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.database.sqlite.SQLiteException
import com.holos.reader.epub.PublicationLocator
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.glossary.BookLocation
import com.holos.reader.glossary.CutoffPrecision
import com.holos.reader.glossary.GlossaryAliasEvidence
import com.holos.reader.glossary.GlossaryCategory
import com.holos.reader.glossary.GlossaryEntry
import com.holos.reader.glossary.GlossaryFact
import com.holos.reader.glossary.GlossaryMetadataClaimKind
import com.holos.reader.glossary.GlossaryMetadataEvidence
import com.holos.reader.glossary.GlossarySourceKind
import com.holos.reader.glossary.GlossaryStore
import com.holos.reader.glossary.RevealedXRayDetails
import com.holos.reader.glossary.SafeXRayCard
import com.holos.reader.glossary.SafeXRayEngine
import com.holos.reader.glossary.SafeXRayResult
import com.holos.reader.glossary.XRayBlockText
import com.holos.reader.glossary.XRayCutoff
import com.holos.reader.glossary.XRayRecapKind
import com.holos.reader.glossary.XRayScope
import com.holos.reader.tts.ReaderPreferences
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Spoilerless X-Ray & per-edition glossary reference dialog (#198 + X-Ray overhaul).
 *
 * Guarantees:
 * - Binds strictly [SafeXRayCard] projections in browse, search, selection, and default detail views.
 * - Never exposes future aliases, future disambiguators, future counts, or raw hidden facts by default.
 * - Supports "In this chapter" and "Book so far" tabs, offline unannotated lookup, alias linking
 *   with citation review, link correction, and neutral per-entry scoped spoiler reveal.
 * - Runs bounded chapter indexing off the UI thread and discards stale callbacks on query change,
 *   rollback, edition change, or dialog dismissal.
 */
object GlossaryDialog {

    private val xrayExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HolosXRayWorker").apply { isDaemon = true }
    }

    fun showList(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        currentLocation: BookLocation,
        initialQuery: String = "",
        onJumpToLocation: (BookLocation, String?) -> Boolean,
        onDismissed: (() -> Unit)? = null,
        cutoff: XRayCutoff = XRayCutoff.blockStart(currentLocation.spineIndex, currentLocation.blockIndex),
        initialScope: XRayScope = XRayScope.IN_THIS_CHAPTER,
        loadChapterBlocks: ((Int) -> List<XRayBlockText>)? = null,
        loadChapterBlocksTyped: ((Int) -> XRayChapterLoadResult)? = null,
        spineHrefs: List<String> = emptyList(),
        selectionExcerpt: String = "",
        selectionLocatorJson: String? = null,
    ): AlertDialog {
        val chapterLoader: ((Int) -> XRayChapterLoadResult)? = loadChapterBlocksTyped
            ?: loadChapterBlocks?.let { legacy ->
                { si ->
                    runCatching { XRayChapterLoadResult.Loaded(legacy(si)) }
                        .getOrElse { XRayChapterLoadResult.Unavailable }
                }
            }
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val isUk = !AppStrings.isEnglish(activity)
        val p = UiTheme.readerPalette(prefs)
        val editionKey = GlossaryStore.editionKeyFor(book.id, book.contentSha256)
        val effectiveCutoff = cutoff
        val selectedLocation = PublicationLocator.fromJson(selectionLocatorJson)?.takeIf { locator ->
            locator.publicationId == book.id && locator.spineIndex == cutoff.spineIndex &&
                locator.blockIndex == cutoff.blockIndex && locator.endOffset == cutoff.endExclusiveOffset &&
                locator.endOffset > locator.startOffset
        }?.let { BookLocation(it.spineIndex, it.blockIndex, it.startOffset, it.endOffset) }
        val authoringLocation = selectedLocation ?: effectiveCutoff.toBookLocation()

        var activeScope = if (initialQuery.isNotBlank()) XRayScope.BOOK_SO_FAR else initialScope
        val queryGen = AtomicLong(0L)
        val dismissed = AtomicBoolean(false)

        data class CachedEditionSnapshot(
            val entries: List<GlossaryEntry>,
            val factsByEntry: Map<Long, List<GlossaryFact>>,
            val aliasEvByEntry: Map<Long, List<GlossaryAliasEvidence>>,
            val metaEvByEntry: Map<Long, List<GlossaryMetadataEvidence>>,
            val mentions: List<com.holos.reader.glossary.XRayMention>,
            val blockTextsByKey: Map<Pair<Int, Int>, String>,
            val coverage: XRayCoverageReport = XRayCoverageReport(emptySet()),
        )
        val cachedSnapshot = java.util.concurrent.atomic.AtomicReference<CachedEditionSnapshot?>(null)
        val searchHandler = android.os.Handler(android.os.Looper.getMainLooper())

        fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = d(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(d(1).coerceAtLeast(1), stroke)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(10), d(14), d(10))
            setBackgroundColor(p.sheetBg)
        }

        val headerTv = TextView(activity).apply {
            text = effectiveCutoff.citationLabel(isUk)
            textSize = 12f
            setTextColor(p.secondaryText)
            tag = "glossary_position_label"
        }
        root.addView(headerTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })

        // Scope tabs: "In this chapter" vs "Book so far"
        val tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chapterTabBtn = TextView(activity).apply {
            text = tr("У цьому розділі", "In this chapter")
            textSize = 13f
            gravity = Gravity.CENTER
            minHeight = d(40)
            setPadding(d(10), d(8), d(10), d(8))
            tag = "glossary_tab_chapter"
        }
        val bookTabBtn = TextView(activity).apply {
            text = tr("Книга до цього місця", "Book so far")
            textSize = 13f
            gravity = Gravity.CENTER
            minHeight = d(40)
            setPadding(d(10), d(8), d(10), d(8))
            tag = "glossary_tab_book"
        }
        tabRow.addView(chapterTabBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = d(6) })
        tabRow.addView(bookTabBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(tabRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })

        fun updateTabVisuals() {
            val chActive = activeScope == XRayScope.IN_THIS_CHAPTER
            chapterTabBtn.background = rounded(if (chActive) p.accentBlue else p.cardBg, 10, if (chActive) null else p.divider)
            chapterTabBtn.setTextColor(if (chActive) Color.WHITE else p.primaryText)
            chapterTabBtn.setTypeface(null, if (chActive) Typeface.BOLD else Typeface.NORMAL)

            bookTabBtn.background = rounded(if (!chActive) p.accentBlue else p.cardBg, 10, if (!chActive) null else p.divider)
            bookTabBtn.setTextColor(if (!chActive) Color.WHITE else p.primaryText)
            bookTabBtn.setTypeface(null, if (!chActive) Typeface.BOLD else Typeface.NORMAL)
        }
        updateTabVisuals()

        // Search + Add Entry row
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchEt = EditText(activity).apply {
            setText(initialQuery)
            hint = tr("Пошук за ім'ям або фразою…", "Search name or phrase…")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
            setSingleLine(true)
            minHeight = d(44)
            background = rounded(p.cardBg, 10, p.divider)
            setPadding(d(12), d(8), d(12), d(8))
            tag = "glossary_search_input"
        }
        val addBtn = Button(activity).apply {
            text = tr("+ Запис", "+ Entry")
            tag = "glossary_add_btn"
            setTextColor(p.accentBlue)
            background = rounded(p.cardBg, 10, p.divider)
            setPadding(d(12), d(6), d(12), d(6))
            isEnabled = effectiveCutoff.isResolved
            minHeight = d(44)
        }
        topRow.addView(searchEt, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topRow.addView(addBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = d(6) })
        root.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })

        val loadingRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(d(4), d(4), d(4), d(6))
            addView(ProgressBar(activity), LinearLayout.LayoutParams(d(18), d(18)).apply { rightMargin = d(8) })
            addView(TextView(activity).apply {
                text = tr("Індексація до поточної позиції…", "Indexing up to current position…")
                textSize = 12f
                setTextColor(p.secondaryText)
            })
        }
        root.addView(loadingRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "glossary_list_container"
        }
        root.addView(listContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val scroll = ScrollView(activity).apply { addView(root) }

        val dialog = UiTheme.dialogBuilder(activity, p)
            .setTitle(tr("X-Ray та глосарій без спойлерів", "Spoilerless X-Ray & Glossary"))
            .setView(scroll)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        lateinit var triggerReload: (Boolean) -> Unit
        val runSearch = Runnable { triggerReload(false) }
        if (selectedLocation != null) {
            root.addView(Button(activity).apply {
                text = tr("Прив’язати псевдонім у цьому уривку", "Link an alias at this passage")
                minHeight = d(48)
                tag = "glossary_link_selected_passage"
                setOnClickListener {
                    showLinkAliasDialog(
                        activity = activity,
                        db = db,
                        prefs = prefs,
                        book = book,
                        editionKey = editionKey,
                        aliasSurface = searchEt.text.toString().trim(),
                        evidenceLocation = selectedLocation,
                        evidenceLocatorJson = selectionLocatorJson,
                        evidenceExcerpt = selectionExcerpt,
                        cutoff = effectiveCutoff,
                        onLinked = { triggerReload(true) },
                    )
                }
            }, root.indexOfChild(loadingRow), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun renderResult(result: SafeXRayResult, unavailableInScope: Set<Int> = emptySet(), onRetryMissing: (() -> Unit)? = null) {
            listContainer.removeAllViews()
            if (result.isUnresolved) {
                listContainer.addView(TextView(activity).apply {
                    text = tr(
                        "Поточну позицію в книзі ще не визначено. Прокрутіть або відкрийте розділ і повторіть спробу.",
                        "Current reading position is not resolved yet. Open a chapter and try again.",
                    )
                    setTextColor(p.secondaryText)
                    setPadding(d(8), d(16), d(8), d(16))
                    tag = "glossary_empty_state"
                })
                return
            }

            // R338: Disclose incomplete coverage when one or more eligible chapters could not be indexed,
            // while keeping verified matches clickable and allowing in-dialog retry without leaking future chapters.
            if (unavailableInScope.isNotEmpty()) {
                val missingCount = unavailableInScope.size
                val banner = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(p.cardBg, 10, p.divider)
                    setPadding(d(12), d(10), d(12), d(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = d(10) }
                    tag = "glossary_incomplete_coverage"
                }
                banner.addView(TextView(activity).apply {
                    text = tr(
                        "Неповне охоплення: не вдалося проіндексувати $missingCount розд. до поточної позиції.",
                        "Incomplete coverage: $missingCount chapter(s) up to your current position could not be indexed.",
                    )
                    setTextColor(p.primaryText)
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (onRetryMissing != null) {
                    banner.addView(Button(activity).apply {
                        text = tr("Повторити", "Retry")
                        isAllCaps = false
                        setOnClickListener { onRetryMissing() }
                    })
                }
                listContainer.addView(banner)
            }

            if (result.cards.isEmpty()) {
                if (unavailableInScope.isNotEmpty()) return
                // Neutral empty state: identical for future-only queries and ordinary unknown queries!
                listContainer.addView(TextView(activity).apply {
                    text = if (result.query.isNotEmpty()) {
                        tr(
                            "До поточної позиції читання збігів не знайдено.",
                            "No matches found up to your current reading position.",
                        )
                    } else if (result.scope == XRayScope.IN_THIS_CHAPTER) {
                        tr(
                            "У цьому розділі до поточної позиції ще немає записів або згадок.",
                            "No entries or mentions found in this chapter up to here.",
                        )
                    } else {
                        tr(
                            "Немає записів глосарію до поточної позиції читання.",
                            "No glossary entries visible up to your current reading position.",
                        )
                    }
                    setTextColor(p.secondaryText)
                    setPadding(d(8), d(16), d(8), d(16))
                    tag = "glossary_empty_state"
                })
                return
            }

            fun appendCards(start: Int) {
                val end = (start + 40).coerceAtMost(result.cards.size)
                for (index in start until end) {
                    val card = result.cards[index]
                    val cardView = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(d(12), d(10), d(12), d(10))
                        background = rounded(p.cardBg, 10, p.divider)
                        contentDescription = card.accessibilitySummary
                        tag = "glossary_card_${card.cardKey}"
                    }

                    val titleLine = buildString {
                        append(card.displayTitle)
                        if (card.safeDisambiguator.isNotBlank()) {
                            append(" (").append(card.safeDisambiguator).append(')')
                        }
                        card.category?.let { cat ->
                            append(" · ").append(AppStrings.t(activity, cat.labelUk, cat.labelEn))
                        }
                    }
                    cardView.addView(TextView(activity).apply {
                        text = titleLine
                        textSize = 15f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.primaryText)
                    })

                    val metaText = buildString {
                        append(tr("Перша поява: ", "First seen: ")).append(card.firstSeenCitation)
                        append(" · ").append(tr("Згадок: ", "Mentions: ")).append(card.mentionCount)
                        if (card.establishedAliases.isNotEmpty()) {
                            append(" · ").append(tr("Псевдоніми: ", "Aliases: ")).append(card.establishedAliases.joinToString(", "))
                        }
                    }
                    cardView.addView(TextView(activity).apply {
                        text = metaText
                        textSize = 12f
                        setTextColor(p.secondaryText)
                        setPadding(0, d(2), 0, d(4))
                    })

                    // Preview up to 2 safe recap items on the list card
                    card.recapItems.take(2).forEach { recap ->
                        val prefix = if (recap.kind == XRayRecapKind.VERBATIM_QUOTATION) {
                            tr("Цитата", "Quote") + " [${recap.citationLabel}]: «${recap.text}»"
                        } else {
                            "• [${recap.citationLabel}] ${recap.text}"
                        }
                        cardView.addView(TextView(activity).apply {
                            text = prefix
                            textSize = 13f
                            setTextColor(p.primaryText)
                            maxLines = 3
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, d(2), 0, d(2))
                        })
                    }

                    // Action buttons row
                    val actionsRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, d(6), 0, 0)
                    }
                    val detailsBtn = Button(activity).apply {
                        text = tr("Детальніше", "Details")
                        textSize = 12f
                        tag = "glossary_details_${card.cardKey}"
                        setOnClickListener {
                            showCardDetailsDialog(
                                activity = activity,
                                db = db,
                                prefs = prefs,
                                book = book,
                                editionKey = editionKey,
                                card = card,
                                cutoff = effectiveCutoff,
                                selectionLocatorJson = selectionLocatorJson,
                                onJumpToLocation = { loc, locJson ->
                                    onJumpToLocation(loc, locJson).also { moved -> if (moved) dialog.dismiss() }
                                },
                                onMutated = { triggerReload(true) },
                            )
                        }
                    }
                    actionsRow.addView(detailsBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

                    if (!card.isSavedInGlossary) {
                        val saveBtn = Button(activity).apply {
                            text = tr("Зберегти", "Save to glossary")
                            textSize = 12f
                            tag = "glossary_save_${card.cardKey}"
                            setOnClickListener {
                                showCreateEntryDialog(
                                    activity = activity,
                                    db = db,
                                    prefs = prefs,
                                    book = book,
                                    initialName = card.displayTitle,
                                    initialFact = "",
                                    currentLocation = authoringLocation,
                                    locatorJson = selectionLocatorJson,
                                    onSaved = { triggerReload(true) },
                                )
                            }
                        }
                        actionsRow.addView(saveBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = d(6) })

                    }

                    cardView.addView(actionsRow)
                    listContainer.addView(cardView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(8) })
                }
                if (end < result.cards.size) {
                    listContainer.addView(Button(activity).apply {
                        text = tr("Показати ще", "Show more")
                        minHeight = d(48)
                        setOnClickListener {
                            listContainer.removeView(this)
                            appendCards(end)
                        }
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
            }
            appendCards(0)
        }

        triggerReload = { forceDbReload ->
            searchHandler.removeCallbacks(runSearch)
            if (forceDbReload) cachedSnapshot.set(null)
            val gen = queryGen.incrementAndGet()
            val q = searchEt.text.toString().trim()
            val scopeSnapshot = activeScope
            val existingSnapshot = cachedSnapshot.get()
            val needDbLoad = forceDbReload || existingSnapshot == null
            loadingRow.visibility = if (needDbLoad && chapterLoader != null && effectiveCutoff.isResolved) View.VISIBLE else View.GONE

            xrayExecutor.execute {
                if (dismissed.get() || queryGen.get() != gen) return@execute
                try {
                    val snapshot = if (!forceDbReload && existingSnapshot != null) {
                        existingSnapshot
                    } else {
                        val blockTextsByKey = HashMap<Pair<Int, Int>, String>()
                        val unavailableSpines = LinkedHashSet<Int>()
                        if (effectiveCutoff.isResolved && chapterLoader != null) {
                            val maxSpine = effectiveCutoff.spineIndex.coerceAtLeast(0)
                            for (si in 0..maxSpine) {
                                if (dismissed.get() || queryGen.get() != gen) return@execute
                                if (!db.isXRayChapterIndexed(book.id, editionKey, book.parserVersion, si)) {
                                    when (val loadRes = runCatching { chapterLoader(si) }.getOrElse { XRayChapterLoadResult.Unavailable }) {
                                        is XRayChapterLoadResult.Unavailable -> {
                                            unavailableSpines.add(si)
                                        }
                                        is XRayChapterLoadResult.Loaded -> {
                                            val blocks = loadRes.blocks
                                            val href = spineHrefs.getOrNull(si).orEmpty()
                                            val occ = if (href.isNotEmpty()) spineHrefs.subList(0, si).count { it == href } else 0
                                            db.indexXRayChapter(
                                                bookId = book.id,
                                                editionKey = editionKey,
                                                parserVersion = book.parserVersion,
                                                spineIndex = si,
                                                blocks = blocks,
                                                spineHref = href,
                                                hrefOccurrence = occ,
                                                contentSha256 = book.contentSha256,
                                                isCancelled = { dismissed.get() || queryGen.get() != gen },
                                            )
                                            if (si == effectiveCutoff.spineIndex) {
                                                blocks.forEach { b -> blockTextsByKey[si to b.blockIndex] = b.text }
                                            }
                                        }
                                    }
                                } else if (si == effectiveCutoff.spineIndex) {
                                    when (val loadRes = runCatching { chapterLoader(si) }.getOrElse { XRayChapterLoadResult.Unavailable }) {
                                        is XRayChapterLoadResult.Loaded -> {
                                            loadRes.blocks.forEach { b -> blockTextsByKey[si to b.blockIndex] = b.text }
                                        }
                                        is XRayChapterLoadResult.Unavailable -> {
                                            unavailableSpines.add(si)
                                        }
                                    }
                                }
                            }
                        }
                        if (dismissed.get() || queryGen.get() != gen) return@execute

                        val loaded = CachedEditionSnapshot(
                            entries = db.listGlossaryEntries(book.id, editionKey),
                            factsByEntry = db.listGlossaryFacts(book.id, editionKey),
                            aliasEvByEntry = db.listGlossaryAliasEvidence(book.id, editionKey),
                            metaEvByEntry = db.listGlossaryMetadataEvidence(book.id, editionKey),
                            mentions = if (effectiveCutoff.isResolved) {
                                db.listXRayMentionsUpToSpine(book.id, editionKey, book.parserVersion, effectiveCutoff.spineIndex)
                            } else {
                                emptyList()
                            },
                            blockTextsByKey = blockTextsByKey,
                            coverage = XRayCoverageReport(unavailableSpines),
                        )
                        if (dismissed.get() || queryGen.get() != gen) return@execute
                        cachedSnapshot.set(loaded)
                        loaded
                    }
                    if (dismissed.get() || queryGen.get() != gen) return@execute

                    val result = SafeXRayEngine.project(
                        entries = snapshot.entries,
                        factsByEntryId = snapshot.factsByEntry,
                        aliasEvidenceByEntryId = snapshot.aliasEvByEntry,
                        metadataEvidenceByEntryId = snapshot.metaEvByEntry,
                        mentions = snapshot.mentions,
                        cutoff = effectiveCutoff,
                        scope = scopeSnapshot,
                        query = q,
                        isUkrainian = isUk,
                        blockTextsByKey = snapshot.blockTextsByKey,
                    )
                    val missingInScope = if (effectiveCutoff.isResolved) {
                        snapshot.coverage.unavailableInScope(scopeSnapshot, effectiveCutoff.spineIndex)
                    } else emptySet()

                    activity.runOnUiThread {
                        if (dismissed.get() || queryGen.get() != gen || activity.isFinishing || activity.isDestroyed) {
                            return@runOnUiThread
                        }
                        loadingRow.visibility = View.GONE
                        renderResult(result, missingInScope) { triggerReload(true) }
                    }
                } catch (_: Exception) {
                    activity.runOnUiThread {
                        if (!dismissed.get() && queryGen.get() == gen && !activity.isFinishing && !activity.isDestroyed) {
                            loadingRow.visibility = View.GONE
                            listContainer.removeAllViews()
                            listContainer.addView(Button(activity).apply {
                                text = tr("Повторити пошук", "Retry glossary lookup")
                                minHeight = d(48)
                                setOnClickListener { triggerReload(true) }
                            })
                        }
                    }
                }
            }
        }

        chapterTabBtn.setOnClickListener {
            if (activeScope != XRayScope.IN_THIS_CHAPTER) {
                activeScope = XRayScope.IN_THIS_CHAPTER
                updateTabVisuals()
                triggerReload(false)
            }
        }
        bookTabBtn.setOnClickListener {
            if (activeScope != XRayScope.BOOK_SO_FAR) {
                activeScope = XRayScope.BOOK_SO_FAR
                updateTabVisuals()
                triggerReload(false)
            }
        }

        addBtn.setOnClickListener {
            showCreateEntryDialog(
                activity = activity,
                db = db,
                prefs = prefs,
                book = book,
                initialName = searchEt.text.toString().trim(),
                initialFact = selectionExcerpt,
                currentLocation = authoringLocation,
                locatorJson = selectionLocatorJson,
                onSaved = { triggerReload(true) },
            )
        }

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                queryGen.incrementAndGet()
                for (i in 0 until listContainer.childCount) {
                    listContainer.getChildAt(i).visibility = View.INVISIBLE
                }
                searchHandler.removeCallbacks(runSearch)
                searchHandler.postDelayed(runSearch, 140L)
            }
        })

        dialog.setOnDismissListener {
            searchHandler.removeCallbacks(runSearch)
            dismissed.set(true)
            queryGen.incrementAndGet()
            cachedSnapshot.set(null)
            onDismissed?.invoke()
        }
        UiTheme.showThemedDialog(dialog, p)
        triggerReload(true)
        return dialog
    }

    private fun showCardDetailsDialog(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        editionKey: String,
        card: SafeXRayCard,
        cutoff: XRayCutoff,
        selectionLocatorJson: String?,
        onJumpToLocation: (BookLocation, String?) -> Boolean,
        onMutated: () -> Unit,
    ) {
        val dp = activity.resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val isUk = !AppStrings.isEnglish(activity)
        val p = UiTheme.readerPalette(prefs)

        // Scoped reveal state: strictly local to this single open detail dialog!
        var revealedDetails: RevealedXRayDetails? = null
        var activeOccurrenceIndex = 0

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(12), d(16), d(12))
            setBackgroundColor(p.sheetBg)
        }
        val scroll = ScrollView(activity).apply { addView(container) }
        val detailDialog = UiTheme.dialogBuilder(activity, p)
            .setTitle(card.displayTitle)
            .setView(scroll)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()

        lateinit var bindDetails: () -> Unit
        bindDetails = {
            container.removeAllViews()

            // Header metadata
            val subline = buildList {
                if (card.safeDisambiguator.isNotBlank()) add(card.safeDisambiguator)
                card.category?.let { add(AppStrings.t(activity, it.labelUk, it.labelEn)) }
                add(tr("Перша поява: ${card.firstSeenCitation}", "First seen: ${card.firstSeenCitation}"))
                add(tr("Остання згадка: ${card.mostRecentCitation}", "Most recent: ${card.mostRecentCitation}"))
            }.joinToString(" · ")
            container.addView(TextView(activity).apply {
                text = subline
                textSize = 12.5f
                setTextColor(p.secondaryText)
                setPadding(0, 0, 0, d(8))
            })

            if (card.establishedAliases.isNotEmpty()) {
                container.addView(TextView(activity).apply {
                    text = tr("Відомі псевдоніми: ", "Established aliases: ") + card.establishedAliases.joinToString(", ")
                    textSize = 13f
                    setTextColor(p.primaryText)
                    setPadding(0, 0, 0, d(8))
                })
            }

            // "What you know so far" section
            container.addView(TextView(activity).apply {
                text = tr("Що відомо до цього місця", "What you know so far")
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(p.primaryText)
                setPadding(0, d(4), 0, d(4))
            })
            if (card.recapItems.isEmpty()) {
                container.addView(TextView(activity).apply {
                    text = tr("Немає збережених фактів до поточної позиції.", "No authored facts up to this point.")
                    textSize = 13f
                    setTextColor(p.secondaryText)
                })
            } else {
                for (recap in card.recapItems) {
                    val label = if (recap.kind == XRayRecapKind.VERBATIM_QUOTATION) {
                        tr("Цитата", "Quotation") + " [${recap.citationLabel}]: «${recap.text}»"
                    } else {
                        "• [${recap.citationLabel}] ${recap.text}"
                    }
                    container.addView(TextView(activity).apply {
                        text = label
                        textSize = 13.5f
                        setTextColor(p.primaryText)
                        setPadding(0, d(4), 0, d(4))
                        setOnClickListener {
                            if (onJumpToLocation(recap.location, recap.locatorJson)) detailDialog.dismiss()
                        }
                    })
                }
            }

            // "Seen in" section with Prev / Next eligible occurrence navigation
            container.addView(TextView(activity).apply {
                text = tr("Згадки (${card.occurrences.size})", "Seen in (${card.occurrences.size})")
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(p.primaryText)
                setPadding(0, d(10), 0, d(4))
            })
            if (card.occurrences.isNotEmpty()) {
                val safeIdx = activeOccurrenceIndex.coerceIn(0, card.occurrences.lastIndex)
                val currentOcc = card.occurrences[safeIdx]
                if (card.occurrences.size > 1) {
                    val navRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    navRow.addView(Button(activity).apply {
                        text = tr("← Попередня", "← Prev")
                        isEnabled = safeIdx > 0
                        setOnClickListener {
                            activeOccurrenceIndex = (safeIdx - 1).coerceAtLeast(0)
                            bindDetails()
                        }
                    })
                    navRow.addView(TextView(activity).apply {
                        text = "${safeIdx + 1} / ${card.occurrences.size}"
                        textSize = 12.5f
                        gravity = Gravity.CENTER
                        setTextColor(p.secondaryText)
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    navRow.addView(Button(activity).apply {
                        text = tr("Наступна →", "Next →")
                        isEnabled = safeIdx < card.occurrences.lastIndex
                        setOnClickListener {
                            activeOccurrenceIndex = (safeIdx + 1).coerceAtMost(card.occurrences.lastIndex)
                            bindDetails()
                        }
                    })
                    container.addView(navRow)
                }
                container.addView(TextView(activity).apply {
                    text = "[${currentOcc.citationLabel}] «${currentOcc.excerpt}»"
                    textSize = 13f
                    setTextColor(p.primaryText)
                    setPadding(d(8), d(6), d(8), d(6))
                    setBackgroundColor(p.cardBg)
                    setOnClickListener {
                        if (onJumpToLocation(currentOcc.location, currentOcc.locatorJson)) detailDialog.dismiss()
                    }
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })

                val jumpBtn = Button(activity).apply {
                    text = tr("Перейти до ${currentOcc.citationLabel}", "Jump to ${currentOcc.citationLabel}")
                    tag = "glossary_jump_occurrence"
                    setOnClickListener {
                        if (onJumpToLocation(currentOcc.location, currentOcc.locatorJson)) detailDialog.dismiss()
                    }
                }
                container.addView(jumpBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })
            }

            // Management actions for saved entries
            val entryId = card.entryId
            if (entryId != null) {
                val addFactBtn = Button(activity).apply {
                    text = tr("+ Додати факт у поточній позиції", "+ Add fact at current location")
                    setOnClickListener {
                        val authoredAt = PublicationLocator.fromJson(selectionLocatorJson)?.let {
                            BookLocation(it.spineIndex, it.blockIndex, it.startOffset, it.endOffset)
                        } ?: cutoff.toBookLocation()
                        showAddFactDialog(activity, db, book, editionKey, entryId, card.displayTitle, authoredAt, selectionLocatorJson) {
                            detailDialog.dismiss()
                            onMutated()
                        }
                    }
                }
                container.addView(addFactBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })

                // Allow correcting/unlinking eligible user-authored alias links
                val eligibleLinks = db.listGlossaryAliasEvidence(book.id, editionKey)[entryId].orEmpty()
                    .filter { cutoff.isLocationEligible(it.evidenceLocation, isBlockOnlyLegacy = it.evidenceLocation.startOffset == 0 && it.evidenceLocation.endOffset == 0) }
                if (eligibleLinks.isNotEmpty()) {
                    container.addView(TextView(activity).apply {
                        text = tr("Прив’язані псевдоніми", "Linked aliases")
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.primaryText)
                        setPadding(0, d(8), 0, d(2))
                    })
                    for (link in eligibleLinks) {
                        val linkRow = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        val cit = SafeXRayEngine.formatCitation(link.evidenceLocation, isUk)
                        linkRow.addView(TextView(activity).apply {
                            text = "${link.aliasText} ($cit)"
                            textSize = 12.5f
                            setTextColor(p.secondaryText)
                        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                        linkRow.addView(Button(activity).apply {
                            text = tr("Відв’язати", "Unlink")
                            textSize = 11.5f
                            setOnClickListener {
                                db.deleteGlossaryAliasEvidence(link.id)
                                Toast.makeText(activity, tr("Зв’язок видалено", "Alias link removed"), Toast.LENGTH_SHORT).show()
                                detailDialog.dismiss()
                                onMutated()
                            }
                        })
                        container.addView(linkRow)
                    }
                }

                // Neutral scoped reveal button: identical text whether future details exist or not!
                val revealed = revealedDetails
                if (revealed == null) {
                    val revealBtn = Button(activity).apply {
                        text = tr("Перевірити пізніші деталі (можливі спойлери)", "Check later details (may contain spoilers)")
                        tag = "glossary_reveal_$entryId"
                        setOnClickListener {
                            UiTheme.dialogBuilder(activity, p)
                                .setTitle(tr("Показати можливі спойлери?", "Reveal potential spoilers?"))
                                .setMessage(
                                    tr(
                                        "Це може показати факти або псевдоніми з пізніших розділів лише для цього запису в цьому вікні.",
                                        "This may show facts or aliases from later chapters for this entry only in this open view.",
                                    )
                                )
                                .setPositiveButton(tr("Показати", "Reveal")) { _, _ ->
                                    val entry = db.listGlossaryEntries(book.id, editionKey).firstOrNull { it.id == entryId }
                                        ?: return@setPositiveButton
                                    val facts = db.listGlossaryFacts(book.id, editionKey)[entryId].orEmpty()
                                    val aliases = db.listGlossaryAliasEvidence(book.id, editionKey)[entryId].orEmpty()
                                    val metas = db.listGlossaryMetadataEvidence(book.id, editionKey)[entryId].orEmpty()
                                    revealedDetails = SafeXRayEngine.queryRevealedDetails(entry, facts, aliases, metas, cutoff)
                                    bindDetails()
                                }
                                .setNegativeButton(tr("Скасувати", "Cancel"), null)
                                .show()
                        }
                    }
                    container.addView(revealBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })
                } else {
                    container.addView(TextView(activity).apply {
                        text = tr("Пізніші та непідтверджені деталі (спойлер)", "Later & unanchored details (spoilers)")
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.accentBlue)
                        setPadding(0, d(10), 0, d(4))
                    })
                    if (!revealed.hasAdditionalInfo) {
                        container.addView(TextView(activity).apply {
                            text = tr("Пізніших деталей для цього запису немає.", "No later details recorded for this entry.")
                            textSize = 12.5f
                            setTextColor(p.secondaryText)
                        })
                    } else {
                        if (revealed.legacyDisambiguator.isNotBlank()) {
                            container.addView(TextView(activity).apply {
                                text = tr("Уточнення: ", "Disambiguator: ") + revealed.legacyDisambiguator
                                textSize = 13f
                                setTextColor(p.primaryText)
                            })
                        }
                        if (revealed.legacyAliases.isNotEmpty()) {
                            container.addView(TextView(activity).apply {
                                text = tr("Збережені псевдоніми: ", "Legacy aliases: ") + revealed.legacyAliases.joinToString(", ")
                                textSize = 13f
                                setTextColor(p.primaryText)
                            })
                        }
                        for (f in revealed.laterFacts) {
                            val cit = SafeXRayEngine.formatCitation(f.location, isUk)
                            container.addView(TextView(activity).apply {
                                text = "• [$cit] ${f.factText}"
                                textSize = 13f
                                setTextColor(p.primaryText)
                                setPadding(0, d(3), 0, d(3))
                            })
                        }
                        for (al in revealed.laterAliasLinks) {
                            val cit = SafeXRayEngine.formatCitation(al.evidenceLocation, isUk)
                            container.addView(TextView(activity).apply {
                                text = "• [$cit] ${tr("Псевдонім", "Alias")}: ${al.aliasText}"
                                textSize = 13f
                                setTextColor(p.primaryText)
                                setPadding(0, d(2), 0, d(2))
                            })
                        }
                    }
                    container.addView(Button(activity).apply {
                        text = tr("Сховати пізніші деталі", "Hide later details")
                        tag = "glossary_hide_reveal_$entryId"
                        setOnClickListener {
                            revealedDetails = null
                            bindDetails()
                        }
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(6) })
                }
            }
        }

        bindDetails()
        UiTheme.showThemedDialog(detailDialog, p)
    }

    fun showLinkAliasDialog(
        activity: Activity,
        db: BookDatabase,
        prefs: ReaderPreferences,
        book: BookRecord,
        editionKey: String,
        aliasSurface: String,
        evidenceLocation: BookLocation,
        evidenceLocatorJson: String?,
        evidenceExcerpt: String,
        cutoff: XRayCutoff,
        onLinked: () -> Unit,
    ) {
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val isUk = !AppStrings.isEnglish(activity)
        val p = UiTheme.readerPalette(prefs)

        // Show ONLY entries already eligible at cutoff so linking never leaks future entries!
        val allEntries = db.listGlossaryEntries(book.id, editionKey)
        val factsByEntry = db.listGlossaryFacts(book.id, editionKey)
        val aliasEvByEntry = db.listGlossaryAliasEvidence(book.id, editionKey)
        val metaEvByEntry = db.listGlossaryMetadataEvidence(book.id, editionKey)
        val eligibleCards = SafeXRayEngine.project(
            entries = allEntries,
            factsByEntryId = factsByEntry,
            aliasEvidenceByEntryId = aliasEvByEntry,
            metadataEvidenceByEntryId = metaEvByEntry,
            mentions = emptyList(),
            cutoff = cutoff,
            scope = XRayScope.BOOK_SO_FAR,
            query = "",
            isUkrainian = isUk,
        ).cards.filter { it.entryId != null }

        if (eligibleCards.isEmpty()) {
            Toast.makeText(
                activity,
                tr("Спочатку збережіть принаймні один запис глосарію.", "Save at least one glossary entry first."),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        val labels = eligibleCards.map { c ->
            val sub = c.safeDisambiguator.ifBlank { c.firstSeenCitation }
            "${c.displayTitle} ($sub)"
        }
        val cit = SafeXRayEngine.formatCitation(evidenceLocation, isUk)
        val aliasInput = EditText(activity).apply {
            hint = tr("Псевдонім", "Alias")
            setSingleLine(true)
            if (aliasSurface.length <= 80 && aliasSurface.none { it in ".?!\n" }) setText(aliasSurface)
        }
        val entries = android.widget.Spinner(activity).apply {
            adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, labels)
            contentDescription = tr("Запис глосарія", "Glossary entry")
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, padding)
            addView(TextView(activity).apply { text = "$cit · $evidenceExcerpt" })
            addView(aliasInput)
            addView(entries)
        }
        val dialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, p)
                .setTitle(tr("Прив’язати псевдонім", "Link an alias"))
                .setView(ScrollView(activity).apply { addView(form) })
                .setPositiveButton(tr("Прив’язати", "Link"), null)
                .setNegativeButton(tr("Скасувати", "Cancel"), null),
            p,
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val enteredAlias = aliasInput.text.toString().trim()
            if (com.holos.reader.glossary.XRayTextScanner.normalizePhrase(enteredAlias).isEmpty()) {
                aliasInput.error = tr("Введіть псевдонім", "Enter an alias")
                return@setOnClickListener
            }
            val chosen = eligibleCards.getOrNull(entries.selectedItemPosition) ?: return@setOnClickListener
            val targetEntryId = chosen.entryId ?: return@setOnClickListener
            db.linkGlossaryAliasEvidence(
                GlossaryAliasEvidence(
                    entryId = targetEntryId,
                    bookId = book.id,
                    editionKey = editionKey,
                    aliasText = enteredAlias,
                    evidenceLocation = evidenceLocation,
                    evidenceLocatorJson = evidenceLocatorJson,
                    evidenceExcerpt = evidenceExcerpt.take(240),
                    sourceKind = GlossarySourceKind.SELECTION,
                )
            )
            dialog.dismiss()
            onLinked()
        }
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
        val p = UiTheme.readerPalette(prefs)
        val editionKey = GlossaryStore.editionKeyFor(book.id, book.contentSha256)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(10), d(16), d(10))
        }
        val nameEt = EditText(activity).apply {
            tag = "glossary_entry_name"
            setText(initialName)
            hint = tr("Канонічне ім'я / термін", "Canonical name / term")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
        }
        val disambigEt = EditText(activity).apply {
            tag = "glossary_entry_disambiguator"
            hint = tr("Уточнення (для тезок, напр. 'старший')", "Disambiguator (for shared names, e.g. 'the elder')")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
        }
        val aliasesEt = EditText(activity).apply {
            tag = "glossary_entry_aliases"
            hint = tr("Псевдоніми через кому (напр. Тінь, Вартовий)", "Aliases comma-separated (e.g. Shadow, Watchman)")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
        }
        val factEt = EditText(activity).apply {
            tag = "glossary_entry_fact"
            setText(initialFact)
            hint = tr("Факт у позиції ${currentLocation.citationLabel()}", "Fact at ${currentLocation.citationLabel()}")
            setTextColor(p.primaryText)
            setHintTextColor(p.secondaryText)
        }
        container.addView(nameEt)
        container.addView(disambigEt)
        container.addView(aliasesEt)
        container.addView(factEt)

        val dialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, p)
                .setTitle(tr("Новий запис глосарію", "New Glossary Entry"))
                .setView(ScrollView(activity).apply { addView(container) })
                .setPositiveButton(tr("Зберегти", "Save"), null)
                .setNegativeButton(tr("Скасувати", "Cancel"), null),
            p,
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!dialog.isShowing) return@setOnClickListener
            val name = nameEt.text.toString().trim()
            if (name.isEmpty()) {
                val message = tr("Введіть ім’я або термін", "Enter a name or term")
                nameEt.requestFocus()
                nameEt.error = message
                nameEt.announceForAccessibility(message)
                return@setOnClickListener
            }
            val disambig = disambigEt.text.toString().trim()
            val aliases = aliasesEt.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val factText = factEt.text.toString().trim()

            val bundle = buildCreateEntryBundle(
                bookId = book.id,
                editionKey = editionKey,
                canonicalName = name,
                disambiguator = disambig,
                aliases = aliases,
                factText = factText,
                evidenceLocation = currentLocation,
                evidenceLocatorJson = locatorJson,
            )

            try {
                db.addGlossaryEntryAtomic(
                    entry = bundle.entry,
                    initialFact = bundle.initialFact,
                    aliasEvidences = bundle.aliasEvidences,
                    metadataEvidences = bundle.metadataEvidences,
                )
            } catch (_: SQLiteException) {
                Toast.makeText(activity, tr("Не вдалося зберегти запис", "Could not save entry"), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            Toast.makeText(activity, tr("Додано в глосарій", "Added to glossary"), Toast.LENGTH_SHORT).show()
            onSaved()
        }
    }

    internal data class CreateEntryBundle(
        val entry: GlossaryEntry,
        val initialFact: GlossaryFact?,
        val aliasEvidences: List<GlossaryAliasEvidence>,
        val metadataEvidences: List<GlossaryMetadataEvidence>,
    )

    internal fun buildCreateEntryBundle(
        bookId: String,
        editionKey: String,
        canonicalName: String,
        disambiguator: String,
        aliases: List<String>,
        factText: String,
        evidenceLocation: BookLocation,
        evidenceLocatorJson: String?,
    ): CreateEntryBundle {
        // Keep entry, fact, alias, and disambiguator bound to one immutable evidence pair.
        val parsedLoc = com.holos.reader.epub.PublicationLocator.fromJson(evidenceLocatorJson)
        val canonicalLocation = if (parsedLoc != null && parsedLoc.spineIndex >= 0 && parsedLoc.blockIndex >= 0) {
            BookLocation(parsedLoc.spineIndex, parsedLoc.blockIndex)
        } else {
            evidenceLocation
        }
        val aliasEvidences = aliases.map { alias ->
            GlossaryAliasEvidence(
                entryId = 0L,
                bookId = bookId,
                editionKey = editionKey,
                aliasText = alias,
                evidenceLocation = canonicalLocation,
                evidenceLocatorJson = evidenceLocatorJson,
                sourceKind = GlossarySourceKind.SELECTION,
            )
        }
        val metaEvidences = buildList {
            if (disambiguator.isNotEmpty()) {
                add(
                    GlossaryMetadataEvidence(
                        entryId = 0L,
                        bookId = bookId,
                        editionKey = editionKey,
                        claimKind = GlossaryMetadataClaimKind.DISAMBIGUATOR,
                        claimValue = disambiguator,
                        evidenceLocation = canonicalLocation,
                        evidenceLocatorJson = evidenceLocatorJson,
                        sourceKind = GlossarySourceKind.SELECTION,
                    ),
                )
            }
        }
        val initialFactObj = if (factText.isNotEmpty()) {
            GlossaryFact(
                entryId = 0L,
                bookId = bookId,
                editionKey = editionKey,
                factText = factText,
                location = canonicalLocation,
                locatorJson = evidenceLocatorJson,
            )
        } else null
        return CreateEntryBundle(
            entry = GlossaryEntry(
                bookId = bookId,
                editionKey = editionKey,
                canonicalName = canonicalName,
                disambiguator = "",
                category = GlossaryCategory.CHARACTER,
                aliases = emptyList(),
                firstLocation = canonicalLocation,
                firstLocatorJson = evidenceLocatorJson,
                sourceKind = GlossarySourceKind.SELECTION,
            ),
            initialFact = initialFactObj,
            aliasEvidences = aliasEvidences,
            metadataEvidences = metaEvidences,
        )
    }

    private fun showAddFactDialog(
        activity: Activity,
        db: BookDatabase,
        book: BookRecord,
        editionKey: String,
        entryId: Long,
        displayName: String,
        currentLocation: BookLocation,
        locatorJson: String?,
        onSaved: () -> Unit,
    ) {
        fun tr(uk: String, en: String): String = AppStrings.t(activity, uk, en)
        val factEt = EditText(activity).apply {
            hint = tr("Факт у позиції ${currentLocation.citationLabel()}", "Fact at ${currentLocation.citationLabel()}")
        }
        AlertDialog.Builder(activity)
            .setTitle("$displayName · ${currentLocation.citationLabel()}")
            .setView(factEt)
            .setPositiveButton(tr("Зберегти", "Save")) { _, _ ->
                val text = factEt.text.toString().trim()
                if (text.isNotEmpty()) {
                    db.addGlossaryFact(
                        GlossaryFact(
                            entryId = entryId,
                            bookId = book.id,
                            editionKey = editionKey,
                            factText = text,
                            location = currentLocation,
                            locatorJson = locatorJson,
                        )
                    )
                    onSaved()
                }
            }
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .show()
    }
}

sealed class XRayChapterLoadResult {
    data class Loaded(val blocks: List<XRayBlockText>) : XRayChapterLoadResult()
    data object Unavailable : XRayChapterLoadResult()
}

data class XRayCoverageReport(
    val unavailableSpines: Set<Int>,
) {
    /**
     * R338: Derive scope-specific missing chapters strictly at or before [currentSpine] so
     * future chapters are never surfaced and earlier failures do not mark IN_THIS_CHAPTER incomplete.
     */
    fun unavailableInScope(scope: XRayScope, currentSpine: Int): Set<Int> = when (scope) {
        XRayScope.IN_THIS_CHAPTER -> unavailableSpines.filterTo(LinkedHashSet()) { it == currentSpine }
        else -> unavailableSpines.filterTo(LinkedHashSet()) { it in 0..currentSpine }
    }
}
