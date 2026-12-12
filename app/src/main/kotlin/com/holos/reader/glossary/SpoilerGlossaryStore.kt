package com.holos.reader.glossary

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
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
            val filtered = filterEntry(
                entry = entry,
                facts = factsByEntryId[entry.id].orEmpty(),
                currentLocation = currentLocation,
                revealedEntryIds = revealedEntryIds,
            )
            // Gate future-only entries BEFORE alias matching so a future person or future-only
            // alias can never leak into search results.
            if (filtered.isFutureIntroduction && filtered.visibleFacts.isEmpty()) continue
            val matchedTerm = findMatchedTerm(entry, normQuery, queryCandidates)
            if (matchedTerm != null) {
                matches.add(filtered.copy(matchedAlias = matchedTerm))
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

        // v16 additive tables: evidence-anchored aliases, metadata claims, and derived X-Ray mention cache
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS glossary_alias_evidence (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_id INTEGER NOT NULL,
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                alias_text TEXT NOT NULL,
                normalized_alias TEXT NOT NULL,
                evidence_spine_index INTEGER NOT NULL,
                evidence_block_index INTEGER NOT NULL,
                evidence_start_offset INTEGER NOT NULL DEFAULT 0,
                evidence_end_offset INTEGER NOT NULL DEFAULT 0,
                evidence_locator_json TEXT,
                evidence_excerpt TEXT NOT NULL DEFAULT '',
                source_kind TEXT NOT NULL DEFAULT 'MANUAL',
                created_at INTEGER NOT NULL,
                FOREIGN KEY(entry_id) REFERENCES glossary_entries(id) ON DELETE CASCADE
            )
            """
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS idx_glossary_alias_ev_dedup
            ON glossary_alias_evidence(
                entry_id, book_id, edition_key, normalized_alias,
                evidence_spine_index, evidence_block_index, evidence_start_offset, evidence_end_offset
            )
            """
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_glossary_alias_ev_edition ON glossary_alias_evidence(book_id, edition_key, entry_id)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS glossary_metadata_evidence (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_id INTEGER NOT NULL,
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                claim_kind TEXT NOT NULL,
                claim_value TEXT NOT NULL,
                evidence_spine_index INTEGER NOT NULL,
                evidence_block_index INTEGER NOT NULL,
                evidence_start_offset INTEGER NOT NULL DEFAULT 0,
                evidence_end_offset INTEGER NOT NULL DEFAULT 0,
                evidence_locator_json TEXT,
                source_kind TEXT NOT NULL DEFAULT 'MANUAL',
                created_at INTEGER NOT NULL,
                FOREIGN KEY(entry_id) REFERENCES glossary_entries(id) ON DELETE CASCADE
            )
            """
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_glossary_meta_ev_edition ON glossary_metadata_evidence(book_id, edition_key, entry_id)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS xray_index_state (
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                parser_version INTEGER NOT NULL,
                index_version INTEGER NOT NULL,
                spine_index INTEGER NOT NULL,
                block_count INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY(book_id, edition_key, spine_index)
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS xray_mentions_cache (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                parser_version INTEGER NOT NULL,
                index_version INTEGER NOT NULL,
                spine_index INTEGER NOT NULL,
                block_index INTEGER NOT NULL,
                start_offset INTEGER NOT NULL,
                end_offset INTEGER NOT NULL,
                surface_text TEXT NOT NULL,
                normalized_key TEXT NOT NULL,
                lemma_key TEXT NOT NULL,
                excerpt TEXT NOT NULL,
                is_proper_candidate INTEGER NOT NULL DEFAULT 0,
                locator_json TEXT
            )
            """
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_xray_mentions_ed_spine ON xray_mentions_cache(book_id, edition_key, spine_index, block_index, start_offset)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_xray_mentions_ed_norm ON xray_mentions_cache(book_id, edition_key, normalized_key)")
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

    fun insertEntryAtomic(
        db: SQLiteDatabase,
        entry: GlossaryEntry,
        initialFact: GlossaryFact? = null,
        aliasEvidences: List<GlossaryAliasEvidence> = emptyList(),
        metadataEvidences: List<GlossaryMetadataEvidence> = emptyList(),
    ): Long {
        db.beginTransaction()
        try {
            val entryId = insertEntry(db, entry)
            if (entryId < 0L) throw SQLiteException("Failed to insert glossary entry")
            if (initialFact != null && initialFact.factText.isNotBlank()) {
                if (insertFact(db, initialFact.copy(entryId = entryId)) < 0L) {
                    throw SQLiteException("Failed to insert glossary fact")
                }
            }
            for (ae in aliasEvidences) {
                linkAliasEvidence(db, ae.copy(entryId = entryId))
            }
            for (me in metadataEvidences) {
                if (me.claimValue.isNotBlank() && insertMetadataEvidence(db, me.copy(entryId = entryId)) < 0L) {
                    throw SQLiteException("Failed to insert glossary metadata")
                }
            }
            db.setTransactionSuccessful()
            return entryId
        } finally {
            db.endTransaction()
        }
    }

    fun linkAliasEvidence(db: SQLiteDatabase, evidence: GlossaryAliasEvidence): Long {
        val trimmed = evidence.aliasText.trim()
        val norm = XRayTextScanner.normalizePhrase(trimmed)
        if (trimmed.isEmpty() || norm.isEmpty()) return -1L
        val cv = ContentValues().apply {
            put("entry_id", evidence.entryId)
            put("book_id", evidence.bookId)
            put("edition_key", evidence.editionKey)
            put("alias_text", trimmed)
            put("normalized_alias", norm)
            put("evidence_spine_index", evidence.evidenceLocation.spineIndex)
            put("evidence_block_index", evidence.evidenceLocation.blockIndex)
            put("evidence_start_offset", evidence.evidenceLocation.startOffset)
            put("evidence_end_offset", evidence.evidenceLocation.endOffset)
            put("evidence_locator_json", evidence.evidenceLocatorJson)
            put("evidence_excerpt", evidence.evidenceExcerpt.trim())
            put("source_kind", evidence.sourceKind.code)
            put("created_at", evidence.createdAtMs)
        }
        return db.insertWithOnConflict("glossary_alias_evidence", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun deleteAliasEvidence(db: SQLiteDatabase, evidenceId: Long): Int {
        var entryId = -1L
        var normAlias = ""
        db.rawQuery(
            "SELECT entry_id, normalized_alias FROM glossary_alias_evidence WHERE id = ? LIMIT 1",
            arrayOf(evidenceId.toString()),
        ).use { c ->
            if (c.moveToFirst()) {
                entryId = c.getLong(0)
                normAlias = c.getString(1)
            }
        }
        val deleted = db.delete("glossary_alias_evidence", "id = ?", arrayOf(evidenceId.toString()))
        if (deleted > 0 && entryId > 0L && normAlias.isNotEmpty()) {
            // Also prune any matching copy from legacy aliases_json so an unlinked alias
            // never reappears under "Legacy aliases" on reveal!
            db.rawQuery(
                "SELECT aliases_json FROM glossary_entries WHERE id = ? LIMIT 1",
                arrayOf(entryId.toString()),
            ).use { c ->
                if (c.moveToFirst()) {
                    val existing = decodeStringList(c.getString(0))
                    val pruned = existing.filter { XRayTextScanner.normalizePhrase(it) != normAlias }
                    if (pruned.size != existing.size) {
                        updateAliases(db, entryId, pruned)
                    }
                }
            }
        }
        return deleted
    }

    fun listAliasEvidenceForEdition(
        db: SQLiteDatabase,
        bookId: String,
        editionKey: String,
    ): Map<Long, List<GlossaryAliasEvidence>> {
        val out = LinkedHashMap<Long, MutableList<GlossaryAliasEvidence>>()
        db.rawQuery(
            """
            SELECT id, entry_id, book_id, edition_key, alias_text, normalized_alias,
                   evidence_spine_index, evidence_block_index, evidence_start_offset, evidence_end_offset,
                   evidence_locator_json, evidence_excerpt, source_kind, created_at
            FROM glossary_alias_evidence
            WHERE book_id = ? AND edition_key = ?
            ORDER BY evidence_spine_index ASC, evidence_block_index ASC, evidence_start_offset ASC, id ASC
            """,
            arrayOf(bookId, editionKey),
        ).use { c ->
            while (c.moveToNext()) {
                val item = GlossaryAliasEvidence(
                    id = c.getLong(0),
                    entryId = c.getLong(1),
                    bookId = c.getString(2),
                    editionKey = c.getString(3),
                    aliasText = c.getString(4),
                    normalizedAlias = c.getString(5),
                    evidenceLocation = BookLocation(c.getInt(6), c.getInt(7), c.getInt(8), c.getInt(9)),
                    evidenceLocatorJson = c.getString(10),
                    evidenceExcerpt = c.getString(11),
                    sourceKind = GlossarySourceKind.fromCode(c.getString(12)),
                    createdAtMs = c.getLong(13),
                )
                out.getOrPut(item.entryId) { ArrayList() }.add(item)
            }
        }
        return out
    }

    fun insertMetadataEvidence(db: SQLiteDatabase, evidence: GlossaryMetadataEvidence): Long {
        val trimmed = evidence.claimValue.trim()
        if (trimmed.isEmpty()) return -1L
        val cv = ContentValues().apply {
            put("entry_id", evidence.entryId)
            put("book_id", evidence.bookId)
            put("edition_key", evidence.editionKey)
            put("claim_kind", evidence.claimKind.code)
            put("claim_value", trimmed)
            put("evidence_spine_index", evidence.evidenceLocation.spineIndex)
            put("evidence_block_index", evidence.evidenceLocation.blockIndex)
            put("evidence_start_offset", evidence.evidenceLocation.startOffset)
            put("evidence_end_offset", evidence.evidenceLocation.endOffset)
            put("evidence_locator_json", evidence.evidenceLocatorJson)
            put("source_kind", evidence.sourceKind.code)
            put("created_at", evidence.createdAtMs)
        }
        return db.insert("glossary_metadata_evidence", null, cv)
    }

    fun listMetadataEvidenceForEdition(
        db: SQLiteDatabase,
        bookId: String,
        editionKey: String,
    ): Map<Long, List<GlossaryMetadataEvidence>> {
        val out = LinkedHashMap<Long, MutableList<GlossaryMetadataEvidence>>()
        db.rawQuery(
            """
            SELECT id, entry_id, book_id, edition_key, claim_kind, claim_value,
                   evidence_spine_index, evidence_block_index, evidence_start_offset, evidence_end_offset,
                   evidence_locator_json, source_kind, created_at
            FROM glossary_metadata_evidence
            WHERE book_id = ? AND edition_key = ?
            ORDER BY evidence_spine_index ASC, evidence_block_index ASC, evidence_start_offset ASC, id ASC
            """,
            arrayOf(bookId, editionKey),
        ).use { c ->
            while (c.moveToNext()) {
                val item = GlossaryMetadataEvidence(
                    id = c.getLong(0),
                    entryId = c.getLong(1),
                    bookId = c.getString(2),
                    editionKey = c.getString(3),
                    claimKind = GlossaryMetadataClaimKind.fromCode(c.getString(4)),
                    claimValue = c.getString(5),
                    evidenceLocation = BookLocation(c.getInt(6), c.getInt(7), c.getInt(8), c.getInt(9)),
                    evidenceLocatorJson = c.getString(10),
                    sourceKind = GlossarySourceKind.fromCode(c.getString(11)),
                    createdAtMs = c.getLong(12),
                )
                out.getOrPut(item.entryId) { ArrayList() }.add(item)
            }
        }
        return out
    }

    fun isChapterIndexed(
        db: SQLiteDatabase,
        bookId: String,
        editionKey: String,
        parserVersion: Int,
        spineIndex: Int,
    ): Boolean {
        db.rawQuery(
            """
            SELECT 1 FROM xray_index_state
            WHERE book_id = ? AND edition_key = ? AND spine_index = ?
              AND parser_version = ? AND index_version = ?
            LIMIT 1
            """,
            arrayOf(bookId, editionKey, spineIndex.toString(), parserVersion.toString(), XRayTextScanner.INDEX_VERSION.toString()),
        ).use { c ->
            return c.moveToFirst()
        }
    }

    fun indexChapterMentions(
        db: SQLiteDatabase,
        bookId: String,
        editionKey: String,
        parserVersion: Int,
        spineIndex: Int,
        blocks: List<XRayBlockText>,
        spineHref: String = "",
        hrefOccurrence: Int = 0,
        contentSha256: String? = null,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        if (isCancelled()) return false
        val scanned = ArrayList<XRayMention>(blocks.size * 6)
        for (blk in blocks) {
            if (isCancelled()) return false
            scanned.addAll(XRayTextScanner.scanBlock(blk, bookId, contentSha256, spineHref, hrefOccurrence))
        }
        if (isCancelled()) return false

        db.beginTransaction()
        try {
            if (isCancelled()) return false
            db.delete(
                "xray_mentions_cache",
                "book_id = ? AND edition_key = ? AND spine_index = ?",
                arrayOf(bookId, editionKey, spineIndex.toString()),
            )
            val stmt = db.compileStatement(
                """
                INSERT INTO xray_mentions_cache (
                    book_id, edition_key, parser_version, index_version,
                    spine_index, block_index, start_offset, end_offset,
                    surface_text, normalized_key, lemma_key, excerpt,
                    is_proper_candidate, locator_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """
            )
            try {
                for (m in scanned) {
                    if (isCancelled()) return false
                    stmt.clearBindings()
                    stmt.bindString(1, bookId)
                    stmt.bindString(2, editionKey)
                    stmt.bindLong(3, parserVersion.toLong())
                    stmt.bindLong(4, XRayTextScanner.INDEX_VERSION.toLong())
                    stmt.bindLong(5, m.spineIndex.toLong())
                    stmt.bindLong(6, m.blockIndex.toLong())
                    stmt.bindLong(7, m.startOffset.toLong())
                    stmt.bindLong(8, m.endOffset.toLong())
                    stmt.bindString(9, m.surfaceText)
                    stmt.bindString(10, m.normalizedKey)
                    stmt.bindString(11, m.lemmaKey)
                    stmt.bindString(12, m.excerpt)
                    stmt.bindLong(13, if (m.isProperCandidate) 1L else 0L)
                    if (m.locatorJson != null) stmt.bindString(14, m.locatorJson) else stmt.bindNull(14)
                    stmt.executeInsert()
                }
            } finally {
                stmt.close()
            }
            val stateCv = ContentValues().apply {
                put("book_id", bookId)
                put("edition_key", editionKey)
                put("parser_version", parserVersion)
                put("index_version", XRayTextScanner.INDEX_VERSION)
                put("spine_index", spineIndex)
                put("block_count", blocks.size)
                put("updated_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("xray_index_state", null, stateCv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun listMentionsUpToSpine(
        db: SQLiteDatabase,
        bookId: String,
        editionKey: String,
        parserVersion: Int,
        maxSpineIndex: Int,
    ): List<XRayMention> {
        val out = ArrayList<XRayMention>()
        db.rawQuery(
            """
            SELECT spine_index, block_index, start_offset, end_offset,
                   surface_text, normalized_key, lemma_key, excerpt,
                   is_proper_candidate, locator_json
            FROM xray_mentions_cache
            WHERE book_id = ? AND edition_key = ?
              AND parser_version = ? AND index_version = ?
              AND spine_index <= ?
            ORDER BY spine_index ASC, block_index ASC, start_offset ASC
            """,
            arrayOf(bookId, editionKey, parserVersion.toString(), XRayTextScanner.INDEX_VERSION.toString(), maxSpineIndex.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    XRayMention(
                        spineIndex = c.getInt(0),
                        blockIndex = c.getInt(1),
                        startOffset = c.getInt(2),
                        endOffset = c.getInt(3),
                        surfaceText = c.getString(4),
                        normalizedKey = c.getString(5),
                        lemmaKey = c.getString(6),
                        excerpt = c.getString(7),
                        isProperCandidate = c.getInt(8) != 0,
                        locatorJson = c.getString(9),
                    )
                )
            }
        }
        return out
    }

    fun invalidateDerivedIndex(db: SQLiteDatabase, bookId: String, editionKey: String? = null) {
        if (editionKey != null) {
            db.delete("xray_mentions_cache", "book_id = ? AND edition_key = ?", arrayOf(bookId, editionKey))
            db.delete("xray_index_state", "book_id = ? AND edition_key = ?", arrayOf(bookId, editionKey))
        } else {
            db.delete("xray_mentions_cache", "book_id = ?", arrayOf(bookId))
            db.delete("xray_index_state", "book_id = ?", arrayOf(bookId))
        }
    }

    fun deleteEntry(db: SQLiteDatabase, entryId: Long) {
        db.delete("glossary_alias_evidence", "entry_id = ?", arrayOf(entryId.toString()))
        db.delete("glossary_metadata_evidence", "entry_id = ?", arrayOf(entryId.toString()))
        db.delete("glossary_facts", "entry_id = ?", arrayOf(entryId.toString()))
        db.delete("glossary_entries", "id = ?", arrayOf(entryId.toString()))
    }

    fun clearForBook(db: SQLiteDatabase, bookId: String) {
        db.delete("xray_mentions_cache", "book_id = ?", arrayOf(bookId))
        db.delete("xray_index_state", "book_id = ?", arrayOf(bookId))
        db.delete("glossary_alias_evidence", "book_id = ?", arrayOf(bookId))
        db.delete("glossary_metadata_evidence", "book_id = ?", arrayOf(bookId))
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
