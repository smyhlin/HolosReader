package com.holos.reader.glossary

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.holos.reader.dictionary.UkrainianMorphology
import com.holos.reader.util.BoundedJson

/**
 * Spoiler-aware per-edition glossary and character reference (#198).
 *
 * Key guarantees:
 * - Scoped per edition (`editionKey = contentSha256 ?: bookId`) so multiple editions never leak
 *   spoilers or misalign locations across revisions.
 * - Supports multiple characters/entities sharing the exact same canonical name or alias via
 *   explicit `disambiguator` and distinct `entryId`.
 * - Every fact cites its exact [BookLocation] (`spineIndex`, `blockIndex`, offsets, locatorJson).
 * - Default projection shows ONLY evidence at or before the current reading position; progress
 *   rollback immediately re-hides later facts as spoilers unless explicitly revealed in-session.
 * - 100% offline; requires zero network or generated content.
 */
data class BookLocation(
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int = 0,
    val endOffset: Int = 0,
) : Comparable<BookLocation> {
    override fun compareTo(other: BookLocation): Int {
        if (spineIndex != other.spineIndex) return spineIndex.compareTo(other.spineIndex)
        if (blockIndex != other.blockIndex) return blockIndex.compareTo(other.blockIndex)
        return startOffset.compareTo(other.startOffset)
    }

    fun citationLabel(): String = "Ch. ${spineIndex + 1}, ¶ ${blockIndex + 1}"
}

enum class GlossaryCategory(val code: String, val labelUk: String, val labelEn: String) {
    CHARACTER("CHARACTER", "Персонаж", "Character"),
    PLACE("PLACE", "Місце", "Place"),
    RANK("RANK", "Звання / Титул", "Rank / Title"),
    ORGANIZATION("ORGANIZATION", "Організація", "Organization"),
    TERM("TERM", "Термін", "Term");

    companion object {
        fun fromCode(code: String?): GlossaryCategory =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: CHARACTER
    }
}

enum class GlossarySourceKind(val code: String) {
    MANUAL("MANUAL"),
    SELECTION("SELECTION"),
    PUBLICATION("PUBLICATION");

    companion object {
        fun fromCode(code: String?): GlossarySourceKind =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: MANUAL
    }
}

data class GlossaryEntry(
    val id: Long = 0L,
    val bookId: String,
    val editionKey: String,
    val canonicalName: String,
    val disambiguator: String = "",
    val category: GlossaryCategory = GlossaryCategory.CHARACTER,
    val aliases: List<String> = emptyList(),
    val firstLocation: BookLocation = BookLocation(0, 0),
    val firstLocatorJson: String? = null,
    val sourceKind: GlossarySourceKind = GlossarySourceKind.MANUAL,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
) {
    fun displayTitle(): String =
        if (disambiguator.isBlank()) canonicalName else "$canonicalName ($disambiguator)"
}

data class GlossaryFact(
    val id: Long = 0L,
    val entryId: Long,
    val bookId: String,
    val editionKey: String,
    val factText: String,
    val excerpt: String = "",
    val location: BookLocation,
    val locatorJson: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class SpoilerFilteredEntry(
    val entry: GlossaryEntry,
    val visibleFacts: List<GlossaryFact>,
    val hiddenFutureFacts: List<GlossaryFact>,
    val isFutureIntroduction: Boolean,
    val spoilersRevealed: Boolean,
    val matchedAlias: String? = null,
) {
    val hiddenFutureCount: Int get() = hiddenFutureFacts.size
}

/**
 * Pure-Kotlin spoiler-aware filter & inflection-aware alias matcher (#198).
 */
object GlossarySpoilerFilter {

    fun filterEntry(
        entry: GlossaryEntry,
        facts: List<GlossaryFact>,
        currentLocation: BookLocation,
        revealedEntryIds: Set<Long> = emptySet(),
        matchedAlias: String? = null,
    ): SpoilerFilteredEntry {
        val sortedFacts = facts.sortedBy { it.location }
        val revealed = entry.id in revealedEntryIds
        val isFutureIntro = entry.firstLocation > currentLocation

        val visible = ArrayList<GlossaryFact>()
        val hidden = ArrayList<GlossaryFact>()
        for (fact in sortedFacts) {
            if (revealed || fact.location <= currentLocation) {
                visible.add(fact)
            } else {
                hidden.add(fact)
            }
        }
        return SpoilerFilteredEntry(
            entry = entry,
            visibleFacts = visible,
            hiddenFutureFacts = hidden,
            isFutureIntroduction = isFutureIntro && !revealed,
            spoilersRevealed = revealed,
            matchedAlias = matchedAlias,
        )
    }

    /**
     * Filters all entries for an edition at [currentLocation]. Entries whose first appearance
     * is strictly after [currentLocation] are hidden unless [includeFutureEntries] is true or
     * the entry is explicitly in [revealedEntryIds].
     */
    fun filterAll(
        entries: List<GlossaryEntry>,
        factsByEntryId: Map<Long, List<GlossaryFact>>,
        currentLocation: BookLocation,
        revealedEntryIds: Set<Long> = emptySet(),
        includeFutureEntries: Boolean = false,
    ): List<SpoilerFilteredEntry> {
        val out = ArrayList<SpoilerFilteredEntry>()
        for (entry in entries) {
            val filtered = filterEntry(
                entry = entry,
                facts = factsByEntryId[entry.id].orEmpty(),
                currentLocation = currentLocation,
                revealedEntryIds = revealedEntryIds,
            )
            if (includeFutureEntries || !filtered.isFutureIntroduction || filtered.visibleFacts.isNotEmpty()) {
                out.add(filtered)
            }
        }
        return out
    }

    /**
     * Matches selected text or a search query against canonical names and aliases using
     * Ukrainian inflection & apostrophe normalization. Returns ALL matching entries so two
     * characters sharing the same name or alias are both surfaced with disambiguators.
     */
    fun matchSelection(
        entries: List<GlossaryEntry>,
        factsByEntryId: Map<Long, List<GlossaryFact>>,
        selectedText: String,
        currentLocation: BookLocation,
        revealedEntryIds: Set<Long> = emptySet(),
    ): List<SpoilerFilteredEntry> {
        val queryCandidates = UkrainianMorphology.candidateLemmas(selectedText).map { it.lemma }.toSet()
        val normQuery = UkrainianMorphology.normalizeForLookup(selectedText)
        if (normQuery.isEmpty()) return emptyList()

        val matches = ArrayList<SpoilerFilteredEntry>()
        for (entry in entries) {
            val matchedTerm = findMatchedTerm(entry, normQuery, queryCandidates)
            if (matchedTerm != null) {
                val filtered = filterEntry(
                    entry = entry,
                    facts = factsByEntryId[entry.id].orEmpty(),
                    currentLocation = currentLocation,
                    revealedEntryIds = revealedEntryIds,
                    matchedAlias = matchedTerm,
                )
                matches.add(filtered)
            }
        }
        return matches
    }

    private fun findMatchedTerm(
        entry: GlossaryEntry,
        normQuery: String,
        queryCandidates: Set<String>,
    ): String? {
        val terms = listOf(entry.canonicalName) + entry.aliases
        for (term in terms) {
            val normTerm = UkrainianMorphology.normalizeForLookup(term)
            if (normTerm.isEmpty()) continue
            if (normTerm == normQuery || normTerm in queryCandidates) return term
            val termCandidates = UkrainianMorphology.candidateLemmas(term).map { it.lemma }.toSet()
            if (normQuery in termCandidates || queryCandidates.any { it in termCandidates }) {
                return term
            }
        }
        return null
    }
}

/**
 * Pure-Kotlin publication glossary extractor for EPUB `<dl><dt><dd>` glossary sections.
 */
object PublicationGlossaryParser {
    private val dlItemRegex = Regex(
        "<dt[^>]*>(.*?)</dt>\\s*<dd[^>]*>(.*?)</dd>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val htmlTagRegex = Regex("<[^>]+>")

    data class ParsedGlossaryItem(
        val term: String,
        val description: String,
    )

    fun parseDefinitionListHtml(html: String): List<ParsedGlossaryItem> {
        val out = ArrayList<ParsedGlossaryItem>()
        for (m in dlItemRegex.findAll(html)) {
            val dt = htmlTagRegex.replace(m.groupValues[1], " ").replace(Regex("\\s+"), " ").trim()
            val dd = htmlTagRegex.replace(m.groupValues[2], " ").replace(Regex("\\s+"), " ").trim()
            if (dt.isNotEmpty() && dd.isNotEmpty()) {
                out.add(ParsedGlossaryItem(dt, dd))
            }
        }
        return out
    }
}

/**
 * SQLite persistence for spoiler-aware per-edition glossary entries and facts.
 * Stock Android 10 (API 29 / SQLite 3.22) safe.
 */
object GlossaryStore {

    fun editionKeyFor(bookId: String, contentSha256: String?): String =
        contentSha256?.takeIf { it.isNotBlank() } ?: bookId

    fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS glossary_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                canonical_name TEXT NOT NULL,
                disambiguator TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT 'CHARACTER',
                aliases_json TEXT NOT NULL DEFAULT '[]',
                first_spine_index INTEGER NOT NULL DEFAULT 0,
                first_block_index INTEGER NOT NULL DEFAULT 0,
                first_start_offset INTEGER NOT NULL DEFAULT 0,
                first_end_offset INTEGER NOT NULL DEFAULT 0,
                first_locator_json TEXT,
                source_kind TEXT NOT NULL DEFAULT 'MANUAL',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS glossary_facts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_id INTEGER NOT NULL,
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                fact_text TEXT NOT NULL,
                excerpt TEXT NOT NULL DEFAULT '',
                spine_index INTEGER NOT NULL DEFAULT 0,
                block_index INTEGER NOT NULL DEFAULT 0,
                start_offset INTEGER NOT NULL DEFAULT 0,
                end_offset INTEGER NOT NULL DEFAULT 0,
                locator_json TEXT,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(entry_id) REFERENCES glossary_entries(id) ON DELETE CASCADE
            )
            """
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_glossary_entries_edition ON glossary_entries(book_id, edition_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_glossary_facts_entry ON glossary_facts(entry_id, spine_index, block_index)")
    }

    fun insertEntry(db: SQLiteDatabase, entry: GlossaryEntry): Long {
        val cv = ContentValues().apply {
            put("book_id", entry.bookId)
            put("edition_key", entry.editionKey)
            put("canonical_name", entry.canonicalName.trim())
            put("disambiguator", entry.disambiguator.trim())
            put("category", entry.category.code)
            put("aliases_json", encodeStringList(entry.aliases))
            put("first_spine_index", entry.firstLocation.spineIndex)
            put("first_block_index", entry.firstLocation.blockIndex)
            put("first_start_offset", entry.firstLocation.startOffset)
            put("first_end_offset", entry.firstLocation.endOffset)
            put("first_locator_json", entry.firstLocatorJson)
            put("source_kind", entry.sourceKind.code)
            put("created_at", entry.createdAtMs)
            put("updated_at", entry.updatedAtMs)
        }
        return db.insert("glossary_entries", null, cv)
    }

    fun updateAliases(db: SQLiteDatabase, entryId: Long, aliases: List<String>) {
        val cv = ContentValues().apply {
            put("aliases_json", encodeStringList(aliases.map { it.trim() }.filter { it.isNotEmpty() }.distinct()))
            put("updated_at", System.currentTimeMillis())
        }
        db.update("glossary_entries", cv, "id = ?", arrayOf(entryId.toString()))
    }

    fun insertFact(db: SQLiteDatabase, fact: GlossaryFact): Long {
        val cv = ContentValues().apply {
            put("entry_id", fact.entryId)
            put("book_id", fact.bookId)
            put("edition_key", fact.editionKey)
            put("fact_text", fact.factText.trim())
            put("excerpt", fact.excerpt.trim())
            put("spine_index", fact.location.spineIndex)
            put("block_index", fact.location.blockIndex)
            put("start_offset", fact.location.startOffset)
            put("end_offset", fact.location.endOffset)
            put("locator_json", fact.locatorJson)
            put("created_at", fact.createdAtMs)
        }
        return db.insert("glossary_facts", null, cv)
    }

    fun deleteEntry(db: SQLiteDatabase, entryId: Long) {
        db.delete("glossary_facts", "entry_id = ?", arrayOf(entryId.toString()))
        db.delete("glossary_entries", "id = ?", arrayOf(entryId.toString()))
    }

    fun clearForBook(db: SQLiteDatabase, bookId: String) {
        db.delete("glossary_facts", "book_id = ?", arrayOf(bookId))
        db.delete("glossary_entries", "book_id = ?", arrayOf(bookId))
    }

    fun listEntriesForEdition(db: SQLiteDatabase, bookId: String, editionKey: String): List<GlossaryEntry> {
        val out = ArrayList<GlossaryEntry>()
        db.rawQuery(
            """
            SELECT id, book_id, edition_key, canonical_name, disambiguator, category, aliases_json,
                   first_spine_index, first_block_index, first_start_offset, first_end_offset,
                   first_locator_json, source_kind, created_at, updated_at
            FROM glossary_entries
            WHERE book_id = ? AND edition_key = ?
            ORDER BY first_spine_index ASC, first_block_index ASC, canonical_name ASC, id ASC
            """,
            arrayOf(bookId, editionKey),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    GlossaryEntry(
                        id = c.getLong(0),
                        bookId = c.getString(1),
                        editionKey = c.getString(2),
                        canonicalName = c.getString(3),
                        disambiguator = c.getString(4),
                        category = GlossaryCategory.fromCode(c.getString(5)),
                        aliases = decodeStringList(c.getString(6)),
                        firstLocation = BookLocation(c.getInt(7), c.getInt(8), c.getInt(9), c.getInt(10)),
                        firstLocatorJson = c.getString(11),
                        sourceKind = GlossarySourceKind.fromCode(c.getString(12)),
                        createdAtMs = c.getLong(13),
                        updatedAtMs = c.getLong(14),
                    )
                )
            }
        }
        return out
    }

    fun listFactsForEdition(db: SQLiteDatabase, bookId: String, editionKey: String): Map<Long, List<GlossaryFact>> {
        val out = LinkedHashMap<Long, MutableList<GlossaryFact>>()
        db.rawQuery(
            """
            SELECT id, entry_id, book_id, edition_key, fact_text, excerpt,
                   spine_index, block_index, start_offset, end_offset, locator_json, created_at
            FROM glossary_facts
            WHERE book_id = ? AND edition_key = ?
            ORDER BY spine_index ASC, block_index ASC, id ASC
            """,
            arrayOf(bookId, editionKey),
        ).use { c ->
            while (c.moveToNext()) {
                val fact = GlossaryFact(
                    id = c.getLong(0),
                    entryId = c.getLong(1),
                    bookId = c.getString(2),
                    editionKey = c.getString(3),
                    factText = c.getString(4),
                    excerpt = c.getString(5),
                    location = BookLocation(c.getInt(6), c.getInt(7), c.getInt(8), c.getInt(9)),
                    locatorJson = c.getString(10),
                    createdAtMs = c.getLong(11),
                )
                out.getOrPut(fact.entryId) { ArrayList() }.add(fact)
            }
        }
        return out
    }

    private fun encodeStringList(items: List<String>): String {
        val sb = StringBuilder()
        sb.append('[')
        items.forEachIndexed { idx, s ->
            if (idx > 0) sb.append(',')
            sb.append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    else -> sb.append(ch)
                }
            }
            sb.append('"')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = runCatching { BoundedJson("{\"a\":$raw}").read()["a"] as? List<*> }.getOrNull() ?: return emptyList()
        return parsed.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }
}
