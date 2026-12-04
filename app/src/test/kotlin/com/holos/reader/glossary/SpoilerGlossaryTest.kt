package com.holos.reader.glossary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoilerGlossaryTest {

    @Test
    fun twoCharactersSharingSameNameAndAliasDisambiguateAndMatchUkrainianInflections() {
        val elder = GlossaryEntry(
            id = 1L,
            bookId = "book-a",
            editionKey = "edition-1",
            canonicalName = "Олександр",
            disambiguator = "старший літописець",
            category = GlossaryCategory.CHARACTER,
            aliases = listOf("Тінь", "Хранитель"),
            firstLocation = BookLocation(0, 1),
        )
        val spy = GlossaryEntry(
            id = 2L,
            bookId = "book-a",
            editionKey = "edition-1",
            canonicalName = "Олександр",
            disambiguator = "таємний розвідник",
            category = GlossaryCategory.CHARACTER,
            aliases = listOf("Тінь", "Північний вартовий"),
            firstLocation = BookLocation(1, 0),
        )
        val facts = mapOf(
            1L to listOf(
                GlossaryFact(10L, 1L, "book-a", "edition-1", "Веде монастирський літопис.", location = BookLocation(0, 1)),
                GlossaryFact(11L, 1L, "book-a", "edition-1", "У фіналі виявляється батьком спадкоємця.", location = BookLocation(5, 3)),
            ),
            2L to listOf(
                GlossaryFact(20L, 2L, "book-a", "edition-1", "Прибув до фортеці під іменем Тінь.", location = BookLocation(1, 0)),
                GlossaryFact(21L, 2L, "book-a", "edition-1", "Зрадив гарнізон у четвертому розділі.", location = BookLocation(3, 4)),
            ),
        )

        // Match by Ukrainian inflected alias "Тінню" at Ch. 2 ¶ 1
        val current = BookLocation(1, 1)
        val matched = GlossarySpoilerFilter.matchSelection(
            entries = listOf(elder, spy),
            factsByEntryId = facts,
            selectedText = "Тінню",
            currentLocation = current,
        )
        assertEquals(2, matched.size)
        assertEquals("Олександр (старший літописець)", matched[0].entry.displayTitle())
        assertEquals("Олександр (таємний розвідник)", matched[1].entry.displayTitle())

        // Both have 1 visible fact and 1 hidden future spoiler
        assertEquals(1, matched[0].visibleFacts.size)
        assertEquals(1, matched[0].hiddenFutureCount)
        assertEquals("Ch. 1, ¶ 2", matched[0].visibleFacts.first().location.citationLabel())

        assertEquals(1, matched[1].visibleFacts.size)
        assertEquals(1, matched[1].hiddenFutureCount)
        assertEquals("Ch. 2, ¶ 1", matched[1].visibleFacts.first().location.citationLabel())

        // Match by Ukrainian inflected canonical name "Олександрові"
        val byName = GlossarySpoilerFilter.matchSelection(
            entries = listOf(elder, spy),
            factsByEntryId = facts,
            selectedText = "Олександрові",
            currentLocation = current,
        )
        assertEquals(2, byName.size)
    }

    @Test
    fun progressRollbackReHidesFutureSpoilersAndExplicitRevealWorks() {
        val entry = GlossaryEntry(
            id = 7L,
            bookId = "book-a",
            editionKey = "edition-1",
            canonicalName = "Марко",
            aliases = listOf("Ворон"),
            firstLocation = BookLocation(0, 0),
        )
        val facts = listOf(
            GlossaryFact(1L, 7L, "book-a", "edition-1", "Вартовий південної брами.", location = BookLocation(0, 2)),
            GlossaryFact(2L, 7L, "book-a", "edition-1", "Знаходить загублений ключ.", location = BookLocation(2, 1)),
            GlossaryFact(3L, 7L, "book-a", "edition-1", "Очолює повстання наприкінці книги.", location = BookLocation(6, 0)),
        )

        // At Ch. 7 (past end): all 3 facts visible
        val atEnd = GlossarySpoilerFilter.filterEntry(entry, facts, BookLocation(6, 5))
        assertEquals(3, atEnd.visibleFacts.size)
        assertEquals(0, atEnd.hiddenFutureCount)

        // Progress rollback back to Ch. 1 ¶ 3: facts from Ch. 3 & Ch. 7 are re-hidden!
        val rolledBack = GlossarySpoilerFilter.filterEntry(entry, facts, BookLocation(0, 3))
        assertEquals(1, rolledBack.visibleFacts.size)
        assertEquals(2, rolledBack.hiddenFutureCount)
        assertFalse(rolledBack.spoilersRevealed)

        // Explicit reveal shows all 3 facts
        val revealed = GlossarySpoilerFilter.filterEntry(entry, facts, BookLocation(0, 3), revealedEntryIds = setOf(7L))
        assertEquals(3, revealed.visibleFacts.size)
        assertEquals(0, revealed.hiddenFutureCount)
        assertTrue(revealed.spoilersRevealed)
    }

    @Test
    fun publicationGlossaryHtmlExtractsTermsOffline() {
        val html = """
            <section epub:type="glossary">
              <dl>
                <dt>Літописець</dt>
                <dd>Автор хроніки подій у князівстві.</dd>
                <dt>Тінь</dt>
                <dd>Псевдонім таємного посланця північної вежі.</dd>
              </dl>
            </section>
        """.trimIndent()
        val parsed = PublicationGlossaryParser.parseDefinitionListHtml(html)
        assertEquals(2, parsed.size)
        assertEquals("Літописець", parsed[0].term)
        assertTrue(parsed[0].description.contains("хроніки"))
        assertEquals("Тінь", parsed[1].term)
    }

    @Test
    fun searchBySharedAliasAtEarlyPositionMustNotLeakFuturePersonOrFutureOnlyAlias() {
        val earlyPerson = GlossaryEntry(
            id = 101L,
            bookId = "book-leak",
            editionKey = "ed-1",
            canonicalName = "Марта",
            disambiguator = "годинникарка",
            category = GlossaryCategory.CHARACTER,
            aliases = listOf("Тінь"),
            firstLocation = BookLocation(0, 0),
        )
        val futurePerson = GlossaryEntry(
            id = 102L,
            bookId = "book-leak",
            editionKey = "ed-1",
            canonicalName = "Роман",
            disambiguator = "зрадник фіналу",
            category = GlossaryCategory.CHARACTER,
            aliases = listOf("Тінь", "МайбутнійПсевдонім"),
            firstLocation = BookLocation(4, 2),
        )
        val facts = mapOf(
            101L to listOf(
                GlossaryFact(1001L, 101L, "book-leak", "ed-1", "Марта лагодила годинник.", location = BookLocation(0, 0)),
            ),
            102L to listOf(
                GlossaryFact(1002L, 102L, "book-leak", "ed-1", "Роман з'являється лише у 5 розділі.", location = BookLocation(4, 2)),
            ),
        )

        val earlyCutoff = BookLocation(0, 3)

        // Searching shared alias early must return ONLY the already-introduced person
        val sharedMatches = GlossarySpoilerFilter.matchSelection(
            entries = listOf(earlyPerson, futurePerson),
            factsByEntryId = facts,
            selectedText = "Тінь",
            currentLocation = earlyCutoff,
        )
        assertEquals("Future person leaked into shared-alias search", 1, sharedMatches.size)
        assertEquals(101L, sharedMatches.single().entry.id)

        // Searching a future-only alias must match the exact empty result of an ordinary unknown query
        val futureOnlyMatches = GlossarySpoilerFilter.matchSelection(
            entries = listOf(earlyPerson, futurePerson),
            factsByEntryId = facts,
            selectedText = "МайбутнійПсевдонім",
            currentLocation = earlyCutoff,
        )
        val unknownMatches = GlossarySpoilerFilter.matchSelection(
            entries = listOf(earlyPerson, futurePerson),
            factsByEntryId = facts,
            selectedText = "НеіснуючеІм'я",
            currentLocation = earlyCutoff,
        )
        assertEquals("Future-only alias leaked differently from unknown query", unknownMatches.size, futureOnlyMatches.size)
        assertTrue(futureOnlyMatches.isEmpty())
    }
}
