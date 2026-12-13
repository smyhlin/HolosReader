package com.holos.reader.glossary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoilerlessXRayTest {

    private data class StoryEditionFixture(
        val blocks: List<XRayBlockText>,
        val entries: List<GlossaryEntry>,
        val factsByEntry: Map<Long, List<GlossaryFact>>,
        val aliasEvByEntry: Map<Long, List<GlossaryAliasEvidence>>,
        val metaEvByEntry: Map<Long, List<GlossaryMetadataEvidence>>,
        val mentions: List<XRayMention>,
        val blockTextsByKey: Map<Pair<Int, Int>, String>,
        val ch3BeforeRevealEnd: Int,
        val ch3AfterRevealEnd: Int,
    )

    private fun buildPairedFixture(editionB: Boolean): StoryEditionFixture {
        val ch1b0 = "🕰️ Марта лагодила годинник."
        val ch1b1 = "Біля мосту чекала Сова."
        val ch2b0 = "У майстерні працював Левко з нижнього кварталу."
        val ch2b1 = "На пристані командував Левко з північної вежі."
        val ch2b2 = "На площі хтось гукнув: Левко, сюди!"
        val ch3b0 = "Марта взяла лист. Лише тоді вона зізналася: Сова — це я."

        val ch3BeforeRevealEnd = ch3b0.indexOf("лист.") + "лист.".length
        val ch3AfterRevealEnd = ch3b0.length

        val blocks = mutableListOf(
            XRayBlockText(0, 0, ch1b0),
            XRayBlockText(0, 1, ch1b1),
            XRayBlockText(1, 0, ch2b0),
            XRayBlockText(1, 1, ch2b1),
            XRayBlockText(1, 2, ch2b2),
            XRayBlockText(2, 0, ch3b0),
        )

        // Back matter <dl> (Ch. 4 = spine 3)
        val backMatterMarker = if (editionB) "Маркер-Фінал-Б" else "Маркер-Фінал-А"
        val backMatterHtml = "<dl><dt>Сова</dt><dd>Таємна постать ($backMatterMarker).</dd></dl>"
        val parsedBackMatter = PublicationGlossaryParser.parseDefinitionListHtml(backMatterHtml)
        blocks.add(XRayBlockText(3, 0, "${parsedBackMatter[0].term}: ${parsedBackMatter[0].description}"))

        if (editionB) {
            // Edition B adds 20 later mentions of Сова and 30 mentions of a future-only villain
            for (i in 1..20) {
                blocks.add(XRayBlockText(4, i, "Пізніше Сова зустріла Зрадника у вежі #$i."))
            }
        }

        val martaStart = ch1b0.indexOf("Марта")
        val martaEnd = martaStart + "Марта".length
        val levko1Start = ch2b0.indexOf("Левко")
        val levko1End = levko1Start + "Левко".length
        val levko2Start = ch2b1.indexOf("Левко")
        val levko2End = levko2Start + "Левко".length
        val revealStart = ch3b0.indexOf("Лише")
        val revealEnd = ch3b0.length

        val martaEntry = GlossaryEntry(
            id = 1L,
            bookId = "story-uk",
            editionKey = if (editionB) "ed-B" else "ed-A",
            canonicalName = "Марта",
            disambiguator = "непідтверджений спойлер", // Legacy unanchored disambiguator: must NOT leak!
            category = GlossaryCategory.CHARACTER,
            aliases = listOf("Сова", "НепідтвердженийПсевдонім"), // Unanchored legacy aliases: must NOT leak!
            firstLocation = BookLocation(0, 0, martaStart, martaEnd),
        )
        val levko1 = GlossaryEntry(
            id = 2L,
            bookId = "story-uk",
            editionKey = if (editionB) "ed-B" else "ed-A",
            canonicalName = "Левко",
            category = GlossaryCategory.CHARACTER,
            firstLocation = BookLocation(1, 0, levko1Start, levko1End),
        )
        val levko2 = GlossaryEntry(
            id = 3L,
            bookId = "story-uk",
            editionKey = if (editionB) "ed-B" else "ed-A",
            canonicalName = "Левко",
            category = GlossaryCategory.CHARACTER,
            firstLocation = BookLocation(1, 1, levko2Start, levko2End),
        )
        val entries = mutableListOf(martaEntry, levko1, levko2)
        if (editionB) {
            entries.add(
                GlossaryEntry(
                    id = 4L,
                    bookId = "story-uk",
                    editionKey = "ed-B",
                    canonicalName = "Зрадник",
                    category = GlossaryCategory.CHARACTER,
                    firstLocation = BookLocation(4, 1, 24, 32),
                )
            )
        }

        val facts = mutableMapOf<Long, MutableList<GlossaryFact>>(
            1L to mutableListOf(
                GlossaryFact(
                    id = 10L, entryId = 1L, bookId = "story-uk", editionKey = martaEntry.editionKey,
                    factText = "Марта лагодила годинник.",
                    excerpt = ch1b0,
                    location = BookLocation(0, 0, martaStart, martaEnd),
                ),
                GlossaryFact(
                    id = 11L, entryId = 1L, bookId = "story-uk", editionKey = martaEntry.editionKey,
                    factText = parsedBackMatter[0].description,
                    location = BookLocation(3, 0, 0, 20),
                ),
            ),
            2L to mutableListOf(
                GlossaryFact(
                    id = 20L, entryId = 2L, bookId = "story-uk", editionKey = levko1.editionKey,
                    factText = "Працював у майстерні нижнього кварталу.",
                    location = BookLocation(1, 0, levko1Start, levko1End),
                ),
            ),
            3L to mutableListOf(
                GlossaryFact(
                    id = 30L, entryId = 3L, bookId = "story-uk", editionKey = levko2.editionKey,
                    factText = "Командував на пристані північної вежі.",
                    location = BookLocation(1, 1, levko2Start, levko2End),
                ),
            ),
        )

        val aliasEvidence = mapOf(
            1L to listOf(
                GlossaryAliasEvidence(
                    id = 100L,
                    entryId = 1L,
                    bookId = "story-uk",
                    editionKey = martaEntry.editionKey,
                    aliasText = "Сова",
                    evidenceLocation = BookLocation(2, 0, revealStart, revealEnd),
                    evidenceExcerpt = ch3b0.substring(revealStart, revealEnd),
                    sourceKind = GlossarySourceKind.SELECTION,
                )
            )
        )

        val mentions = blocks.flatMap { b -> XRayTextScanner.scanBlock(b, "story-uk", martaEntry.editionKey, "ch${b.spineIndex}.xhtml") }
        val textMap = blocks.associate { (it.spineIndex to it.blockIndex) to it.text }

        return StoryEditionFixture(
            blocks = blocks,
            entries = entries,
            factsByEntry = facts,
            aliasEvByEntry = aliasEvidence,
            metaEvByEntry = emptyMap(),
            mentions = mentions,
            blockTextsByKey = textMap,
            ch3BeforeRevealEnd = ch3BeforeRevealEnd,
            ch3AfterRevealEnd = ch3AfterRevealEnd,
        )
    }

    @Test
    fun pairedEditionPrefixEquivalenceHoldsAcrossBrowseSearchSelectionAndAccessibility() {
        val edA = buildPairedFixture(editionB = false)
        val edB = buildPairedFixture(editionB = true)

        val earlyCutoffs = listOf(
            XRayCutoff.exactSelection(0, 1, edA.blocks[1].text.length),
            XRayCutoff.blockStart(1, 2),
            XRayCutoff.exactSelection(2, 0, edA.ch3BeforeRevealEnd),
        )
        val queries = listOf("", "Марта", "Сова", "Левко", "Зрадник", "НевідомеІм'я")
        val scopes = listOf(XRayScope.IN_THIS_CHAPTER, XRayScope.BOOK_SO_FAR)

        for (cutoff in earlyCutoffs) {
            for (scope in scopes) {
                for (q in queries) {
                    val resA = SafeXRayEngine.project(
                        edA.entries, edA.factsByEntry, edA.aliasEvByEntry, edA.metaEvByEntry,
                        edA.mentions, cutoff, scope, q, isUkrainian = true, blockTextsByKey = edA.blockTextsByKey,
                    )
                    val resB = SafeXRayEngine.project(
                        edB.entries, edB.factsByEntry, edB.aliasEvByEntry, edB.metaEvByEntry,
                        edB.mentions, cutoff, scope, q, isUkrainian = true, blockTextsByKey = edB.blockTextsByKey,
                    )
                    fun normalizeEditionSha(json: String?): String? =
                        json?.replace("\"sha\":\"ed-B\"", "\"sha\":\"ed-A\"")
                    fun normalizeResult(r: SafeXRayResult): SafeXRayResult = r.copy(
                        cards = r.cards.map { c ->
                            c.copy(
                                recapItems = c.recapItems.map { it.copy(locatorJson = normalizeEditionSha(it.locatorJson)) },
                                occurrences = c.occurrences.map { it.copy(locatorJson = normalizeEditionSha(it.locatorJson)) },
                            )
                        }
                    )
                    assertEquals(
                        "Prefix equivalence (with source blocks) failed at $cutoff scope=$scope query='$q'",
                        normalizeResult(resA),
                        normalizeResult(resB),
                    )

                    // Also verify prefix equivalence WITHOUT source blocks (cached excerpts & locators only)!
                    val resANoBlocks = SafeXRayEngine.project(
                        edA.entries, edA.factsByEntry, edA.aliasEvByEntry, edA.metaEvByEntry,
                        edA.mentions, cutoff, scope, q, isUkrainian = true, blockTextsByKey = emptyMap(),
                    )
                    val resBNoBlocks = SafeXRayEngine.project(
                        edB.entries, edB.factsByEntry, edB.aliasEvByEntry, edB.metaEvByEntry,
                        edB.mentions, cutoff, scope, q, isUkrainian = true, blockTextsByKey = emptyMap(),
                    )
                    assertEquals(
                        "Prefix equivalence (without source blocks) failed at $cutoff scope=$scope query='$q'",
                        normalizeResult(resANoBlocks),
                        normalizeResult(resBNoBlocks),
                    )
                }
            }
        }

        // Positive control: once cutoff advances past the ending, Edition A and Edition B MUST diverge!
        val lateCutoff = XRayCutoff.exactSelection(4, 20, 100)
        val lateA = SafeXRayEngine.project(
            edA.entries, edA.factsByEntry, edA.aliasEvByEntry, edA.metaEvByEntry,
            edA.mentions, lateCutoff, XRayScope.BOOK_SO_FAR, "Сова", isUkrainian = true, blockTextsByKey = edA.blockTextsByKey,
        )
        val lateB = SafeXRayEngine.project(
            edB.entries, edB.factsByEntry, edB.aliasEvByEntry, edB.metaEvByEntry,
            edB.mentions, lateCutoff, XRayScope.BOOK_SO_FAR, "Сова", isUkrainian = true, blockTextsByKey = edB.blockTextsByKey,
        )
        assertNotEquals("Positive control failed: late views should diverge between Edition A and Edition B", lateA, lateB)
    }

    @Test
    fun sameBlockRevealGatesAliasLinkAndClipsQuotationAtExactUtf16Cutoff() {
        val fx = buildPairedFixture(editionB = false)

        // 1. Cutoff immediately after "Марта взяла лист." in Ch. 3 §1:
        //    - Alias link "Сова" -> "Марта" is NOT eligible yet!
        //    - Rest of sentence ("Лише тоді вона зізналася: Сова — це я.") MUST NOT leak in any excerpt!
        val beforeReveal = XRayCutoff.exactSelection(2, 0, fx.ch3BeforeRevealEnd)
        val sovaBefore = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, beforeReveal, XRayScope.BOOK_SO_FAR, "Сова", isUkrainian = true, blockTextsByKey = fx.blockTextsByKey,
        )
        assertEquals(1, sovaBefore.cards.size)
        assertFalse("Сова must remain an unlinked textual card before reveal", sovaBefore.cards[0].isSavedInGlossary)
        assertEquals("Сова", sovaBefore.cards[0].displayTitle)
        assertTrue(sovaBefore.cards[0].occurrences.none { it.excerpt.contains("зізналася") })

        val martaBefore = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, beforeReveal, XRayScope.BOOK_SO_FAR, "Марта", isUkrainian = true, blockTextsByKey = fx.blockTextsByKey,
        )
        assertEquals(1, martaBefore.cards.size)
        val martaCardBefore = martaBefore.cards[0]
        assertTrue("Established aliases must be empty before reveal", martaCardBefore.establishedAliases.isEmpty())
        assertEquals("Unanchored legacy disambiguator must not leak", "", martaCardBefore.safeDisambiguator)
        assertTrue(
            "Cutoff block excerpt must be clipped before reveal sentence",
            martaCardBefore.occurrences.none { it.excerpt.contains("зізналася") || it.excerpt.contains("Сова") },
        )
        assertTrue(
            "Cutoff block locatorJson suffixContext must NOT leak reveal text",
            martaCardBefore.occurrences.none { (it.locatorJson ?: "").contains("зізналася") || (it.locatorJson ?: "").contains("Сова") },
        )

        // Verify cached-only path (no blockTextsByKey) ALSO never leaks future text in excerpt or locatorJson!
        val martaCachedOnly = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, beforeReveal, XRayScope.BOOK_SO_FAR, "Марта", isUkrainian = true, blockTextsByKey = emptyMap(),
        ).cards.single()
        assertTrue(
            "Cached-only excerpt must NOT leak future text in cutoff block",
            martaCachedOnly.occurrences.none { it.excerpt.contains("зізналася") || it.excerpt.contains("Сова") },
        )
        assertTrue(
            "Cached-only locatorJson must NOT leak future text in cutoff block",
            martaCachedOnly.occurrences.none { (it.locatorJson ?: "").contains("зізналася") || (it.locatorJson ?: "").contains("Сова") },
        )

        // 2. Cutoff after full reveal span in Ch. 3 §1:
        //    - Searching "Сова" NOW resolves to "Марта" with established alias "Сова" and cites earlier mentions!
        val afterReveal = XRayCutoff.exactSelection(2, 0, fx.ch3AfterRevealEnd)
        val sovaAfter = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, afterReveal, XRayScope.BOOK_SO_FAR, "Сова", isUkrainian = true, blockTextsByKey = fx.blockTextsByKey,
        )
        assertEquals(1, sovaAfter.cards.size)
        assertTrue(sovaAfter.cards[0].isSavedInGlossary)
        assertEquals("Марта", sovaAfter.cards[0].displayTitle)
        assertEquals(listOf("Сова"), sovaAfter.cards[0].establishedAliases)

        // 3. Rollback back to beforeReveal restores the exact earlier unlinked view!
        val sovaRolledBack = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, beforeReveal, XRayScope.BOOK_SO_FAR, "Сова", isUkrainian = true, blockTextsByKey = fx.blockTextsByKey,
        )
        assertEquals(sovaBefore, sovaRolledBack)
    }

    @Test
    fun sameNameEntriesDisambiguateByCitationAndAmbiguousMentionDoesNotInflateBothCounts() {
        val fx = buildPairedFixture(editionB = false)
        val cutoff = XRayCutoff.exactSelection(1, 2, fx.blocks[4].text.length)

        val res = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, cutoff, XRayScope.BOOK_SO_FAR, "Левко", isUkrainian = true, blockTextsByKey = fx.blockTextsByKey,
        )

        val savedCards = res.cards.filter { it.isSavedInGlossary }
        val textCards = res.cards.filter { !it.isSavedInGlossary }
        assertEquals("Two distinct Левко entries must appear", 2, savedCards.size)
        assertTrue(savedCards[0].safeDisambiguator.contains("Розд. 2, абз. 1"))
        assertTrue(savedCards[1].safeDisambiguator.contains("Розд. 2, абз. 2"))
        // Neither saved entry's count was inflated by the ambiguous 3rd mention in Ch. 2 §3!
        assertEquals(1, savedCards[0].mentionCount)
        assertEquals(1, savedCards[1].mentionCount)
        // The ambiguous mention remains inspectable as an unattributed textual match
        assertEquals(1, textCards.size)
        assertTrue(textCards[0].isAmbiguousTextMatch)
    }

    @Test
    fun futureOnlyQueryAndUnknownQueryProduceIdenticalNeutralEmptyResult() {
        val fx = buildPairedFixture(editionB = true)
        val earlyCutoff = XRayCutoff.blockStart(1, 0)

        val futureQuery = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, earlyCutoff, XRayScope.BOOK_SO_FAR, "Зрадник", isUkrainian = true,
        )
        val unknownQuery = SafeXRayEngine.project(
            fx.entries, fx.factsByEntry, fx.aliasEvByEntry, fx.metaEvByEntry,
            fx.mentions, earlyCutoff, XRayScope.BOOK_SO_FAR, "АбсолютноНевідомий", isUkrainian = true,
        )
        assertTrue(futureQuery.cards.isEmpty())
        assertTrue(unknownQuery.cards.isEmpty())
        assertEquals(unknownQuery.cutoffLabel, futureQuery.cutoffLabel)
        assertEquals(unknownQuery.isUnresolved, futureQuery.isUnresolved)
    }

    @Test
    fun unresolvedAndBlockStartCutoffsEnforceConservativeBoundariesAndUnannotatedOfflineCard() {
        val block = XRayBlockText(0, 0, "🕰️ Ма́рта лагодила годинник біля Старого Мосту.")
        val mentions = XRayTextScanner.scanBlock(block)

        // Unresolved cutoff -> neutral empty result
        val unresolved = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, XRayCutoff.UNRESOLVED, XRayScope.IN_THIS_CHAPTER, "Марта", isUkrainian = true,
        )
        assertTrue(unresolved.isUnresolved)
        assertTrue(unresolved.cards.isEmpty())

        // BLOCK_START at (0, 0) admits only strictly earlier blocks -> empty
        val atBlockStart = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, XRayCutoff.blockStart(0, 0), XRayScope.BOOK_SO_FAR, "Марта", isUkrainian = true,
        )
        assertTrue(atBlockStart.cards.isEmpty())

        // Exact selection after "Ма́рта" with non-BMP surrogate pair prefix -> finds offline textual card!
        val martaEnd = block.text.indexOf("Ма́рта") + "Ма́рта".length
        val offlineCardRes = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(),
            mentions, XRayCutoff.exactSelection(0, 0, martaEnd), XRayScope.BOOK_SO_FAR, "Марту",
            isUkrainian = true, blockTextsByKey = mapOf((0 to 0) to block.text),
        )
        assertEquals(1, offlineCardRes.cards.size)
        assertFalse(offlineCardRes.cards[0].isSavedInGlossary)
        assertEquals(XRayRecapKind.VERBATIM_QUOTATION, offlineCardRes.cards[0].recapItems[0].kind)
        assertFalse("Excerpt must be clipped before 'Старого Мосту'", offlineCardRes.cards[0].recapItems[0].text.contains("Мосту"))
    }

    @Test
    fun paragraphCandidateExtractionExcludesOrdinarySentenceStarterWords() {
        val block = XRayBlockText(0, 1, "Сьогодні ввечері біля річки стояла Марта.")
        val candidates = XRayTextScanner.extractParagraphCandidates(block, emptyList())
        assertTrue("Sentence starter 'Сьогодні' must not be proposed as a proper name", candidates.none { it.surfaceText == "Сьогодні" })
        assertTrue("Mid-sentence proper name 'Марта' should be proposed", candidates.any { it.surfaceText == "Марта" })
    }

    @Test
    fun scopedRevealReturnsLaterAndLegacyDetailsWithoutMutatingDefaultProjection() {
        val fx = buildPairedFixture(editionB = false)
        val earlyCutoff = XRayCutoff.exactSelection(0, 1, fx.blocks[1].text.length)

        val revealed = SafeXRayEngine.queryRevealedDetails(
            entry = fx.entries[0],
            facts = fx.factsByEntry[1L].orEmpty(),
            aliasEvidences = fx.aliasEvByEntry[1L].orEmpty(),
            metadataEvidences = emptyList(),
            cutoff = earlyCutoff,
        )
        assertTrue(revealed.hasAdditionalInfo)
        assertEquals("непідтверджений спойлер", revealed.legacyDisambiguator)
        assertEquals(1, revealed.laterFacts.size)
        assertEquals(1, revealed.laterAliasLinks.size)
        assertEquals("Сова", revealed.laterAliasLinks[0].aliasText)
    }

    @Test
    fun paragraphPickerEvaluatesEachCandidateAtItsOwnCutoffPreventingSameParagraphLeak() {
        val text = "Біля мосту чекала Сова. Лише наприкінці абзацу Сова зняла маску — таємна командирка."
        val sovaFirstStart = text.indexOf("Сова")
        val sovaFirstEnd = sovaFirstStart + "Сова".length
        val revealStart = text.indexOf("таємна командирка")
        val revealEnd = text.length

        val entry = GlossaryEntry(
            id = 50L,
            bookId = "b",
            editionKey = "ed",
            canonicalName = "Сова",
            category = GlossaryCategory.CHARACTER,
            firstLocation = BookLocation(0, 0, sovaFirstStart, sovaFirstEnd),
        )
        val lateDisambig = mapOf(
            50L to listOf(
                GlossaryMetadataEvidence(
                    id = 501L,
                    entryId = 50L,
                    bookId = "b",
                    editionKey = "ed",
                    claimKind = GlossaryMetadataClaimKind.DISAMBIGUATOR,
                    claimValue = "таємна командирка",
                    evidenceLocation = BookLocation(0, 0, revealStart, revealEnd),
                )
            )
        )

        val candidates = XRayTextScanner.extractParagraphCandidatesPerOffset(
            block = XRayBlockText(0, 0, text),
            entries = listOf(entry),
            factsByEntryId = emptyMap(),
            aliasEvidenceByEntryId = emptyMap(),
            metadataEvidenceByEntryId = lateDisambig,
            mentions = emptyList(),
            isUkrainian = true,
        )
        val earlySova = candidates.firstOrNull { it.surfaceText == "Сова" }
        assertTrue("Expected early Сова candidate", earlySova != null)
        assertFalse(
            "Early Сова candidate must NOT carry disambiguator established later in the same paragraph!",
            earlySova!!.subtitle.contains("командирка"),
        )
    }

    @Test
    fun earlyFactCannotUnlockFutureCanonicalNameOrPublisherFrontMatterSpoiler() {
        // Case A: Canonical name introduced in Ch. 6, early fact in Ch. 1 -> future canonical name must NOT leak
        val futureNameEntry = GlossaryEntry(
            id = 60L,
            bookId = "b",
            editionKey = "ed",
            canonicalName = "ІмператорТіней",
            category = GlossaryCategory.CHARACTER,
            firstLocation = BookLocation(5, 0, 0, 14),
        )
        val earlyFact = mapOf(
            60L to listOf(
                GlossaryFact(601L, 60L, "b", "ed", "Невідомий залишив записку.", location = BookLocation(0, 0, 0, 10)),
            )
        )
        val resA = SafeXRayEngine.project(
            entries = listOf(futureNameEntry),
            factsByEntryId = earlyFact,
            aliasEvidenceByEntryId = emptyMap(),
            metadataEvidenceByEntryId = emptyMap(),
            mentions = emptyList(),
            cutoff = XRayCutoff.blockStart(1, 0),
            scope = XRayScope.BOOK_SO_FAR,
            query = "",
            isUkrainian = true,
        )
        assertTrue(
            "Future canonical name must not be unlocked by an early fact alone",
            resA.cards.none { it.displayTitle.contains("ІмператорТіней") },
        )

        // Case B: Publisher front-matter cast list (spine 0) + benign Ch. 2 narrative fact -> front-matter spoiler stays hidden
        val pubEntry = GlossaryEntry(
            id = 61L,
            bookId = "b",
            editionKey = "ed",
            canonicalName = "Сова",
            category = GlossaryCategory.CHARACTER,
            firstLocation = BookLocation(0, 0, 0, 4),
            sourceKind = GlossarySourceKind.PUBLICATION,
        )
        val pubFacts = mapOf(
            61L to listOf(
                GlossaryFact(610L, 61L, "b", "ed", "ФРОНТ-СПОЙЛЕР: головний зрадник.", location = BookLocation(0, 0, 0, 30)),
                GlossaryFact(611L, 61L, "b", "ed", "Звичайна згадка у другому розділі.", location = BookLocation(1, 0, 0, 30)),
            )
        )
        val resB = SafeXRayEngine.project(
            entries = listOf(pubEntry),
            factsByEntryId = pubFacts,
            aliasEvidenceByEntryId = emptyMap(),
            metadataEvidenceByEntryId = emptyMap(),
            mentions = emptyList(),
            cutoff = XRayCutoff.blockStart(2, 0),
            scope = XRayScope.BOOK_SO_FAR,
            query = "",
            isUkrainian = true,
            includeFrontMatterCast = false,
        )
        assertTrue(
            "Front-matter cast-list spoiler must NOT be unlocked by a Ch. 2 narrative fact",
            resB.cards.flatMap { it.recapItems }.none { it.text.contains("ФРОНТ-СПОЙЛЕР") },
        )
    }

    @Test
    fun lowercaseMultiWordLiteralPhraseMatchesInUnannotatedBook() {
        val block = XRayBlockText(0, 0, "На світанку ранкова варта змінила пости біля брами.")
        val mentions = XRayTextScanner.scanBlock(block, "unannotated", "ed-1", "ch0.xhtml")
        val res = SafeXRayEngine.project(
            entries = emptyList(),
            factsByEntryId = emptyMap(),
            aliasEvidenceByEntryId = emptyMap(),
            metadataEvidenceByEntryId = emptyMap(),
            mentions = mentions,
            cutoff = XRayCutoff.exactSelection(0, 0, block.text.length),
            scope = XRayScope.BOOK_SO_FAR,
            query = "ранкова варта",
            isUkrainian = true,
            blockTextsByKey = mapOf((0 to 0) to block.text),
        )
        assertEquals("Expected literal phrase card for 'ранкова варта'", 1, res.cards.size)
        assertFalse(res.cards[0].isSavedInGlossary)
        assertEquals("ранкова варта", res.cards[0].displayTitle.lowercase())
        assertEquals(1, res.cards[0].mentionCount)
    }

    @Test
    fun literalPhrasePreservesOriginalWhitespaceAndCannotJumpAcrossOtherWords() {
        val blocks = listOf(
            XRayBlockText(0, 0, "Сьогодні ранкова варта прийшла."),
            XRayBlockText(0, 1, "Ранкова й варта прийшла."),
            XRayBlockText(0, 2, "Ранкова. Варта прийшла."),
        )
        val mentions = blocks.flatMap { XRayTextScanner.scanBlock(it, "book", "edition", "ch.xhtml") }
        val result = SafeXRayEngine.project(
            emptyList(), emptyMap(), emptyMap(), emptyMap(), mentions,
            XRayCutoff.blockStart(1, 0), XRayScope.BOOK_SO_FAR, query = "ранкова варта",
        )
        val occurrence = result.cards.single().occurrences.single()
        assertEquals("ранкова варта", XRayTextScanner.normalizePhrase("ранкова варта"))
        assertEquals(0, occurrence.location.blockIndex)
        assertTrue(isExactXRayCitation(occurrence.location, occurrence.locatorJson, "book", "edition",
            listOf("ch.xhtml"), blocks[0].text))
        assertFalse(isExactXRayCitation(occurrence.location, occurrence.locatorJson, "another book", "edition",
            listOf("ch.xhtml"), blocks[0].text))
        assertFalse(isExactXRayCitation(occurrence.location, occurrence.locatorJson, "book", "edition",
            listOf("ch.xhtml"), blocks[0].text.replace("ранкова", "вечірня")))
    }

    @Test
    fun punctuationOnlyQueryDoesNotMatchAllAuthoredEntries() {
        val entry = GlossaryEntry(id = 1, bookId = "book", editionKey = "edition", canonicalName = "Марта")
        val result = SafeXRayEngine.project(
            listOf(entry), emptyMap(), emptyMap(), emptyMap(), emptyList(),
            XRayCutoff.blockStart(1, 0), XRayScope.BOOK_SO_FAR, query = "…",
        )
        assertTrue(result.cards.isEmpty())
    }

    @Test
    fun r614_dictionaryLookupEvidenceStaysBoundToOriginChapterAcrossAutoAdvance() {
        val book = com.holos.reader.epub.BookRecord(
            id = "book-r614",
            title = "Chronicle",
            author = "Author",
            fileName = "chronicle.epub",
            contentSha256 = "sha-r614",
            chapterCount = 2,
        )
        val spine = listOf(
            com.holos.reader.epub.SpineItem(0, "s0", "Text/chA.xhtml", "application/xhtml+xml"),
            com.holos.reader.epub.SpineItem(1, "s1", "Text/chB.xhtml", "application/xhtml+xml"),
        )
        val chapterABlocks = listOf(
            com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Пролог розділу А."),
            com.holos.reader.epub.ReaderBlock(1, com.holos.reader.epub.BlockType.PARAGRAPH, "Другий абзац розділу А."),
            com.holos.reader.epub.ReaderBlock(2, com.holos.reader.epub.BlockType.PARAGRAPH, "Аркадіон — давній маг із північної вежі."),
        )
        val chapterBBlocksShort = listOf(
            com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Короткий розділ Б без третього абзацу."),
        )

        var mutableChapterIndex = 0
        val mutableBlocks = chapterABlocks.toMutableList()

        // Capture immutable lookup evidence when dictionary opens at Chapter A, block 2.
        val evidence = com.holos.reader.ui.DictionaryLookupGuard.captureLookupEvidence(
            book = book,
            spine = spine,
            spineIndex = mutableChapterIndex,
            blocks = mutableBlocks.toList(),
            block = chapterABlocks[2],
        )

        // Simulate TTS/Media Overlay auto-advancing to shorter Chapter B (lacking block index 2).
        mutableChapterIndex = 1
        mutableBlocks.clear()
        mutableBlocks.addAll(chapterBBlocksShort)

        val bundle = com.holos.reader.ui.GlossaryDialog.buildCreateEntryBundle(
            bookId = evidence.book.id,
            editionKey = evidence.book.contentSha256!!,
            canonicalName = "Аркадіон",
            disambiguator = "маг північної вежі",
            aliases = listOf("Арк"),
            factText = "Давній маг із північної вежі.",
            evidenceLocation = evidence.location,
            evidenceLocatorJson = evidence.locatorJson,
        )

        // Entry, fact, alias, and disambiguator all reuse the single Chapter A evidence pair.
        assertEquals(BookLocation(0, 2), bundle.entry.firstLocation)
        assertEquals(evidence.locatorJson, bundle.entry.firstLocatorJson)
        assertEquals(BookLocation(0, 2), bundle.initialFact!!.location)
        assertEquals(evidence.locatorJson, bundle.initialFact!!.locatorJson)
        assertEquals("Давній маг із північної вежі.", bundle.initialFact!!.factText)
        assertEquals(BookLocation(0, 2), bundle.aliasEvidences.single().evidenceLocation)
        assertEquals(evidence.locatorJson, bundle.aliasEvidences.single().evidenceLocatorJson)
        assertEquals(BookLocation(0, 2), bundle.metadataEvidences.single().evidenceLocation)
        assertEquals(evidence.locatorJson, bundle.metadataEvidences.single().evidenceLocatorJson)

        val entry = bundle.entry.copy(id = 101L)
        val fact = bundle.initialFact!!.copy(id = 201L, entryId = 101L)
        val alias = bundle.aliasEvidences.single().copy(id = 301L, entryId = 101L)
        val meta = bundle.metadataEvidences.single().copy(id = 401L, entryId = 101L)

        // At Chapter A, block 3 (after evidence A/2): entry is visible with original definition.
        val atChapterAAfter = SafeXRayEngine.project(
            entries = listOf(entry),
            factsByEntryId = mapOf(101L to listOf(fact)),
            aliasEvidenceByEntryId = mapOf(101L to listOf(alias)),
            metadataEvidenceByEntryId = mapOf(101L to listOf(meta)),
            mentions = emptyList(),
            cutoff = XRayCutoff.blockStart(0, 3),
            scope = XRayScope.BOOK_SO_FAR,
            query = "",
            isUkrainian = true,
        )
        assertEquals(1, atChapterAAfter.cards.size)
        assertEquals("Аркадіон", atChapterAAfter.cards.single().displayTitle)
        assertTrue(atChapterAAfter.cards.single().recapItems.any { it.text.contains("Давній маг") })

        // At Chapter B, block 1: exact citation check succeeds and links back to Chapter A (0, 2).
        val atChapterB = SafeXRayEngine.project(
            entries = listOf(entry),
            factsByEntryId = mapOf(101L to listOf(fact)),
            aliasEvidenceByEntryId = mapOf(101L to listOf(alias)),
            metadataEvidenceByEntryId = mapOf(101L to listOf(meta)),
            mentions = emptyList(),
            cutoff = XRayCutoff.blockStart(1, 1),
            scope = XRayScope.BOOK_SO_FAR,
            query = "",
            isUkrainian = true,
        )
        assertEquals(1, atChapterB.cards.size)
        val recap = atChapterB.cards.single().recapItems.single()
        assertEquals(0, recap.location.spineIndex)
        assertEquals(2, recap.location.blockIndex)
        assertTrue(
            isExactXRayCitation(
                location = recap.location,
                locatorJson = recap.locatorJson,
                bookId = book.id,
                contentSha256 = book.contentSha256!!,
                spineHrefs = spine.map { it.href },
                blockText = chapterABlocks[2].text,
            ),
        )

        // Moving back before evidence (Chapter A, block 1): entry is hidden (spoiler-safe).
        val beforeEvidence = SafeXRayEngine.project(
            entries = listOf(entry),
            factsByEntryId = mapOf(101L to listOf(fact)),
            aliasEvidenceByEntryId = mapOf(101L to listOf(alias)),
            metadataEvidenceByEntryId = mapOf(101L to listOf(meta)),
            mentions = emptyList(),
            cutoff = XRayCutoff.blockStart(0, 1),
            scope = XRayScope.BOOK_SO_FAR,
            query = "",
            isUkrainian = true,
        )
        assertTrue("Entry must remain hidden before its evidence location", beforeEvidence.cards.isEmpty())
    }
}
