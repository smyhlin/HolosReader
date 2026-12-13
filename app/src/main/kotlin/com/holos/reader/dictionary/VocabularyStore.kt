package com.holos.reader.dictionary

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Persistent offline vocabulary study list with book context & SAF export (#194).
 * Stock Android 10 (API 29 / SQLite 3.22) safe DDL & CRUD.
 */
data class VocabularyEntry(
    val id: Long = 0L,
    val bookId: String,
    val editionKey: String,
    val surfaceForm: String,
    val lemma: String,
    val stressedForm: String,
    val definition: String,
    val translation: String,
    val example: String = "",
    val sourceLang: String,
    val targetLang: String,
    val dictionaryName: String,
    val contextSnippet: String,
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int = 0,
    val endOffset: Int = 0,
    val locatorJson: String? = null,
    val reviewCount: Int = 0,
    val mastered: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
)

object VocabularyStore {

    fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vocabulary_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL,
                surface_form TEXT NOT NULL,
                lemma TEXT NOT NULL,
                stressed_form TEXT NOT NULL DEFAULT '',
                definition TEXT NOT NULL DEFAULT '',
                translation TEXT NOT NULL DEFAULT '',
                example TEXT NOT NULL DEFAULT '',
                source_lang TEXT NOT NULL DEFAULT 'uk',
                target_lang TEXT NOT NULL DEFAULT 'en',
                dictionary_name TEXT NOT NULL DEFAULT '',
                context_snippet TEXT NOT NULL DEFAULT '',
                spine_index INTEGER NOT NULL DEFAULT 0,
                block_index INTEGER NOT NULL DEFAULT 0,
                start_offset INTEGER NOT NULL DEFAULT 0,
                end_offset INTEGER NOT NULL DEFAULT 0,
                locator_json TEXT,
                review_count INTEGER NOT NULL DEFAULT 0,
                mastered INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """
        )
        ensureExampleColumn(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vocab_book ON vocabulary_entries(book_id, updated_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vocab_lemma ON vocabulary_entries(book_id, lemma)")
    }

    private fun ensureExampleColumn(db: SQLiteDatabase) {
        var hasExample = false
        db.rawQuery("PRAGMA table_info(vocabulary_entries)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx).equals("example", ignoreCase = true)) {
                    hasExample = true
                    break
                }
            }
        }
        if (!hasExample) {
            db.execSQL("ALTER TABLE vocabulary_entries ADD COLUMN example TEXT NOT NULL DEFAULT ''")
        }
    }

    /**
     * Stable sense identity within a book and language pair (#395, #642).
     * Distinguishes stressed homographs (e.g. за́мок vs замо́к), distinct definitions, and distinct
     * dictionary usage examples while matching re-saves of the same sense so review history is preserved.
     */
    fun senseKey(entry: VocabularyEntry): String =
        "${entry.bookId}\u0000${entry.lemma}\u0000${entry.sourceLang}\u0000${entry.targetLang}" +
            "\u0000${entry.stressedForm}\u0000${entry.definition}\u0000${entry.translation}\u0000${entry.example}"

    fun saveOrUpdate(db: SQLiteDatabase, entry: VocabularyEntry): Long {
        val now = System.currentTimeMillis()
        val existingId = db.rawQuery(
            """
            SELECT id FROM vocabulary_entries
            WHERE book_id = ? AND lemma = ? AND source_lang = ? AND target_lang = ?
              AND stressed_form = ? AND definition = ? AND translation = ? AND example = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(
                entry.bookId,
                entry.lemma,
                entry.sourceLang,
                entry.targetLang,
                entry.stressedForm,
                entry.definition,
                entry.translation,
                entry.example,
            ),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

        val cv = ContentValues().apply {
            put("book_id", entry.bookId)
            put("edition_key", entry.editionKey)
            put("surface_form", entry.surfaceForm)
            put("lemma", entry.lemma)
            put("stressed_form", entry.stressedForm)
            put("definition", entry.definition)
            put("translation", entry.translation)
            put("example", entry.example)
            put("source_lang", entry.sourceLang)
            put("target_lang", entry.targetLang)
            put("dictionary_name", entry.dictionaryName)
            put("context_snippet", entry.contextSnippet)
            put("spine_index", entry.spineIndex)
            put("block_index", entry.blockIndex)
            put("start_offset", entry.startOffset)
            put("end_offset", entry.endOffset)
            put("locator_json", entry.locatorJson)
            put("updated_at", now)
        }
        return if (existingId != null) {
            db.update("vocabulary_entries", cv, "id = ?", arrayOf(existingId.toString()))
            existingId
        } else {
            cv.put("review_count", entry.reviewCount)
            cv.put("mastered", if (entry.mastered) 1 else 0)
            cv.put("created_at", entry.createdAtMs)
            db.insert("vocabulary_entries", null, cv)
        }
    }

    fun listForBook(db: SQLiteDatabase, bookId: String): List<VocabularyEntry> =
        query(db, "WHERE book_id = ? ORDER BY updated_at DESC, id DESC", arrayOf(bookId))

    fun listAll(db: SQLiteDatabase): List<VocabularyEntry> =
        query(db, "ORDER BY updated_at DESC, id DESC", null)

    fun markReviewed(db: SQLiteDatabase, id: Long, mastered: Boolean? = null) {
        val now = System.currentTimeMillis()
        if (mastered != null) {
            db.execSQL(
                "UPDATE vocabulary_entries SET review_count = review_count + 1, mastered = ?, updated_at = ? WHERE id = ?",
                arrayOf<Any>(if (mastered) 1 else 0, now, id),
            )
        } else {
            db.execSQL(
                "UPDATE vocabulary_entries SET review_count = review_count + 1, updated_at = ? WHERE id = ?",
                arrayOf<Any>(now, id),
            )
        }
    }

    fun delete(db: SQLiteDatabase, id: Long) {
        db.delete("vocabulary_entries", "id = ?", arrayOf(id.toString()))
    }

    fun clearForBook(db: SQLiteDatabase, bookId: String) {
        db.delete("vocabulary_entries", "book_id = ?", arrayOf(bookId))
    }

    private fun query(db: SQLiteDatabase, clause: String, args: Array<String>?): List<VocabularyEntry> {
        val out = ArrayList<VocabularyEntry>()
        db.rawQuery(
            """
            SELECT id, book_id, edition_key, surface_form, lemma, stressed_form, definition, translation,
                   example, source_lang, target_lang, dictionary_name, context_snippet, spine_index, block_index,
                   start_offset, end_offset, locator_json, review_count, mastered, created_at, updated_at
            FROM vocabulary_entries $clause
            """,
            args,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    VocabularyEntry(
                        id = c.getLong(0),
                        bookId = c.getString(1),
                        editionKey = c.getString(2),
                        surfaceForm = c.getString(3),
                        lemma = c.getString(4),
                        stressedForm = c.getString(5),
                        definition = c.getString(6),
                        translation = c.getString(7),
                        example = c.getString(8).orEmpty(),
                        sourceLang = c.getString(9),
                        targetLang = c.getString(10),
                        dictionaryName = c.getString(11),
                        contextSnippet = c.getString(12),
                        spineIndex = c.getInt(13),
                        blockIndex = c.getInt(14),
                        startOffset = c.getInt(15),
                        endOffset = c.getInt(16),
                        locatorJson = c.getString(17),
                        reviewCount = c.getInt(18),
                        mastered = c.getInt(19) != 0,
                        createdAtMs = c.getLong(20),
                        updatedAtMs = c.getLong(21),
                    )
                )
            }
        }
        return out
    }
}

object VocabularyExporter {
    fun toMarkdown(bookTitle: String, entries: List<VocabularyEntry>): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        append("# Vocabulary — ").append(bookTitle.ifBlank { "HolosReader" }).append("\n\n")
        for (e in entries) {
            val head = e.stressedForm.ifBlank { e.lemma }
            append("## ").append(head)
            if (e.surfaceForm.isNotBlank() && !e.surfaceForm.equals(head, ignoreCase = true)) {
                append(" (from *").append(e.surfaceForm).append("*)")
            }
            append('\n')
            append("- **Direction:** ").append(e.sourceLang).append(" → ").append(e.targetLang)
            append(" · **Location:** Ch. ").append(e.spineIndex + 1).append(", ¶ ").append(e.blockIndex + 1)
            append(" · **Reviews:** ").append(e.reviewCount)
            if (e.mastered) append(" (Mastered)")
            append('\n')
            if (e.translation.isNotBlank()) append("- **Translation:** ").append(e.translation).append('\n')
            if (e.definition.isNotBlank()) append("- **Definition:** ").append(e.definition).append('\n')
            if (e.example.isNotBlank()) append("- **Example:** ").append(e.example).append('\n')
            if (e.contextSnippet.isNotBlank()) append("> ").append(e.contextSnippet).append('\n')
            if (e.dictionaryName.isNotBlank()) {
                append("- **Source:** ").append(e.dictionaryName)
                    .append(" · Saved ").append(fmt.format(Date(e.createdAtMs))).append('\n')
            }
            append('\n')
        }
    }

    fun toCsv(entries: List<VocabularyEntry>): String = buildString {
        append("surface_form,lemma,stressed_form,source_lang,target_lang,translation,definition,example,context_snippet,chapter,paragraph,review_count,mastered,dictionary_name\n")
        for (e in entries) {
            append(csvCell(e.surfaceForm)).append(',')
            append(csvCell(e.lemma)).append(',')
            append(csvCell(e.stressedForm)).append(',')
            append(csvCell(e.sourceLang)).append(',')
            append(csvCell(e.targetLang)).append(',')
            append(csvCell(e.translation)).append(',')
            append(csvCell(e.definition)).append(',')
            append(csvCell(e.example)).append(',')
            append(csvCell(e.contextSnippet)).append(',')
            append(e.spineIndex + 1).append(',')
            append(e.blockIndex + 1).append(',')
            append(e.reviewCount).append(',')
            append(if (e.mastered) "true" else "false").append(',')
            append(csvCell(e.dictionaryName)).append('\n')
        }
    }

    private fun csvCell(s: String): String {
        val clean = s.replace("\r\n", " ").replace('\n', ' ')
        return if (',' in clean || '"' in clean) {
            '"' + clean.replace("\"", "\"\"") + '"'
        } else clean
    }
}
