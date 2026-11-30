package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class AnnotationKind(val code: String) {
    HIGHLIGHT("HIGHLIGHT"),
    NOTE("NOTE");

    companion object {
        fun fromCode(code: String?): AnnotationKind =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: HIGHLIGHT
    }
}

enum class AnnotationColor(val hex: String, val fillArgb: Int, val labelUk: String, val labelEn: String) {
    YELLOW("#FDE047", 0x55FDE047, "Жовтий", "Yellow"),
    GREEN("#86EFAC", 0x5586EFAC, "Зелений", "Green"),
    BLUE("#93C5FD", 0x5593C5FD, "Блакитний", "Blue"),
    PINK("#F9A8D4", 0x55F9A8D4, "Рожевий", "Pink");

    companion object {
        fun fromHex(hex: String?): AnnotationColor =
            entries.firstOrNull { it.hex.equals(hex, ignoreCase = true) } ?: YELLOW
    }
}

data class BookAnnotation(
    val id: Long = 0L,
    val bookId: String,
    val kind: AnnotationKind = AnnotationKind.HIGHLIGHT,
    val colorHex: String = AnnotationColor.YELLOW.hex,
    val noteText: String = "",
    val quote: String,
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val locatorJson: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
) {
    fun color(): AnnotationColor = AnnotationColor.fromHex(colorHex)
    fun locator(): PublicationLocator? = PublicationLocator.fromJson(locatorJson)
}

object AnnotationStore {
    fun createTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS annotations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'HIGHLIGHT',
                color_hex TEXT NOT NULL DEFAULT '#FDE047',
                note_text TEXT NOT NULL DEFAULT '',
                quote TEXT NOT NULL,
                spine_idx INTEGER NOT NULL,
                block_idx INTEGER NOT NULL,
                start_offset INTEGER NOT NULL DEFAULT 0,
                end_offset INTEGER NOT NULL DEFAULT 0,
                locator_json TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ann_book_spine ON annotations(book_id, spine_idx, block_idx)")
    }

    fun insert(db: SQLiteDatabase, ann: BookAnnotation): Long {
        val now = System.currentTimeMillis()
        return db.insert("annotations", null, ContentValues().apply {
            put("book_id", ann.bookId)
            put("kind", ann.kind.code)
            put("color_hex", ann.colorHex)
            put("note_text", ann.noteText)
            put("quote", ann.quote)
            put("spine_idx", ann.spineIndex)
            put("block_idx", ann.blockIndex)
            put("start_offset", ann.startOffset)
            put("end_offset", ann.endOffset)
            if (ann.locatorJson != null) put("locator_json", ann.locatorJson)
            put("created_at", ann.createdAtMs.takeIf { it > 0L } ?: now)
            put("updated_at", now)
        })
    }

    fun update(db: SQLiteDatabase, id: Long, colorHex: String, noteText: String) {
        val kind = if (noteText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE
        db.update("annotations", ContentValues().apply {
            put("kind", kind.code)
            put("color_hex", colorHex)
            put("note_text", noteText)
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id.toString()))
    }

    fun delete(db: SQLiteDatabase, id: Long) { db.delete("annotations", "id=?", arrayOf(id.toString())) }
    fun clearForBook(db: SQLiteDatabase, bookId: String) { db.delete("annotations", "book_id=?", arrayOf(bookId)) }

    fun listForBook(db: SQLiteDatabase, bookId: String): List<BookAnnotation> = query(
        db,
        "SELECT id, book_id, kind, color_hex, note_text, quote, spine_idx, block_idx, start_offset, end_offset, locator_json, created_at, updated_at " +
            "FROM annotations WHERE book_id=? ORDER BY spine_idx ASC, block_idx ASC, start_offset ASC, created_at ASC",
        arrayOf(bookId),
    )

    fun listForChapter(db: SQLiteDatabase, bookId: String, spineIndex: Int): List<BookAnnotation> = query(
        db,
        "SELECT id, book_id, kind, color_hex, note_text, quote, spine_idx, block_idx, start_offset, end_offset, locator_json, created_at, updated_at " +
            "FROM annotations WHERE book_id=? AND spine_idx=? ORDER BY block_idx ASC, start_offset ASC",
        arrayOf(bookId, spineIndex.toString()),
    )

    private fun query(db: SQLiteDatabase, sql: String, args: Array<String>): List<BookAnnotation> {
        val out = ArrayList<BookAnnotation>()
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(BookAnnotation(
                    c.getLong(0), c.getString(1), AnnotationKind.fromCode(c.getString(2)),
                    c.getString(3), c.getString(4), c.getString(5), c.getInt(6), c.getInt(7),
                    c.getInt(8), c.getInt(9), c.getString(10), c.getLong(11), c.getLong(12),
                ))
            }
        }
        return out
    }
}

object AnnotationExporter {
    const val JSON_SCHEMA_VERSION = 1

    private fun isoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    fun toMarkdown(bookTitle: String, bookAuthor: String, annotations: List<BookAnnotation>, chapterTitles: Map<Int, String> = emptyMap()): String = buildString {
        append("# ").append(bookTitle.trim()).append('\n')
        if (bookAuthor.isNotBlank()) append('_').append(bookAuthor.trim()).append("_\n")
        append('\n')
        if (annotations.isEmpty()) { append("_No highlights or notes._\n"); return@buildString }
        for (ann in annotations) {
            val ch = chapterTitles[ann.spineIndex] ?: "Chapter ${ann.spineIndex + 1}"
            append("## ").append(ch).append(" (Block ").append(ann.blockIndex).append(")\n")
            append("- **Type:** ").append(ann.kind.code.lowercase(Locale.US))
            append(" · **Color:** `").append(ann.colorHex).append("` · **Date:** ").append(isoUtc(ann.createdAtMs)).append('\n')
            append("\n> ").append(ann.quote.replace('\n', ' ').trim()).append("\n\n")
            if (ann.noteText.isNotBlank()) append(ann.noteText.trim()).append("\n\n")
        }
    }

    fun toVersionedJson(bookTitle: String, bookAuthor: String, contentSha256: String?, annotations: List<BookAnnotation>): String = buildString {
        append("{\n  \"schemaVersion\": ").append(JSON_SCHEMA_VERSION).append(",\n")
        append("  \"book\": {\n    \"title\": ").append(jStr(bookTitle)).append(",\n    \"author\": ").append(jStr(bookAuthor))
        if (!contentSha256.isNullOrBlank()) append(",\n    \"contentSha256\": ").append(jStr(contentSha256))
        append("\n  },\n  \"annotations\": [")
        annotations.forEachIndexed { idx, ann ->
            if (idx > 0) append(',')
            append("\n    {\n      \"kind\": ").append(jStr(ann.kind.code))
            append(",\n      \"color\": ").append(jStr(ann.colorHex))
            append(",\n      \"quote\": ").append(jStr(ann.quote))
            append(",\n      \"note\": ").append(jStr(ann.noteText))
            append(",\n      \"spineIndex\": ").append(ann.spineIndex)
            append(",\n      \"blockIndex\": ").append(ann.blockIndex)
            append(",\n      \"startOffset\": ").append(ann.startOffset)
            append(",\n      \"endOffset\": ").append(ann.endOffset)
            append(",\n      \"createdAt\": ").append(jStr(isoUtc(ann.createdAtMs)))
            append(",\n      \"updatedAt\": ").append(jStr(isoUtc(ann.updatedAtMs)))
            if (!ann.locatorJson.isNullOrBlank()) append(",\n      \"locator\": ").append(ann.locatorJson)
            append("\n    }")
        }
        if (annotations.isNotEmpty()) append("\n  ")
        append("]\n}\n")
    }

    private fun jStr(v: String): String = buildString(v.length + 2) {
        append('"')
        for (ch in v) when (ch) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
        }
        append('"')
    }
}
