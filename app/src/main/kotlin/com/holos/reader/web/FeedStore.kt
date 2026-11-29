package com.holos.reader.web

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.net.URI

internal data class FeedRef(val sourceId: Long, val key: String)

internal data class FeedSource(
    val id: Long, val url: URI, val title: String, val checkedAt: Long, val error: String?,
    val etag: String?, val modified: String?, val unread: Int,
)

internal data class CachedFeedEntry(
    val ref: FeedRef, val source: URI, val url: URI?, val title: String, val summary: String,
    val seen: Boolean, val saved: Boolean, val failed: Boolean,
)

internal class FeedStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "reader_feeds.db", null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE sources (
                id INTEGER PRIMARY KEY AUTOINCREMENT, url TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
                checked_at INTEGER NOT NULL, error TEXT, etag TEXT, modified TEXT
            )
        """)
        db.execSQL("""
            CREATE TABLE entries (
                source_id INTEGER NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
                entry_key TEXT NOT NULL, url TEXT, title TEXT NOT NULL, summary TEXT NOT NULL,
                body TEXT, html INTEGER NOT NULL, language TEXT NOT NULL, refreshed INTEGER NOT NULL,
                rank INTEGER NOT NULL, seen INTEGER NOT NULL DEFAULT 0, saved INTEGER NOT NULL DEFAULT 0,
                failed INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (source_id, entry_key)
            )
        """)
        db.execSQL("CREATE INDEX feed_entry_order ON entries(source_id, refreshed DESC, rank ASC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun sources(): List<FeedSource> = readableDatabase.rawQuery("""
        SELECT id, url, title, checked_at, error, etag, modified,
            (SELECT COUNT(*) FROM entries WHERE source_id=sources.id AND seen=0)
        FROM sources ORDER BY title COLLATE NOCASE, id
    """, null).use { rows ->
        buildList {
            while (rows.moveToNext()) add(FeedSource(
                rows.getLong(0), URI(rows.getString(1)), rows.getString(2), rows.getLong(3),
                rows.getString(4), rows.getString(5), rows.getString(6), rows.getInt(7),
            ))
        }
    }

    fun entries(source: FeedSource): List<CachedFeedEntry> = readableDatabase.rawQuery("""
        SELECT entry_key, url, title, summary, seen, saved, failed FROM entries WHERE source_id=?
        ORDER BY refreshed DESC, rank, entry_key LIMIT 200
    """, arrayOf(source.id.toString())).use { rows ->
        buildList {
            while (rows.moveToNext()) add(CachedFeedEntry(
                FeedRef(source.id, rows.getString(0)), source.url, rows.getString(1)?.let(::URI),
                rows.getString(2), rows.getString(3), rows.getInt(4) != 0, rows.getInt(5) != 0, rows.getInt(6) != 0,
            ))
        }
    }

    fun add(source: URI, page: FeedPage) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val url = source.normalize().toASCIIString()
            val existing = db.rawQuery("SELECT id FROM sources WHERE url=?", arrayOf(url)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            val now = System.currentTimeMillis()
            val id = existing ?: db.insertOrThrow("sources", null, sourceValues(page, now).apply { put("url", url) })
            if (existing != null) db.update("sources", sourceValues(page, now), "id=?", arrayOf(id.toString()))
            saveEntries(db, id, page, now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun refreshed(source: FeedSource, page: FeedPage?) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val values = page?.let { sourceValues(it, now) } ?: ContentValues().apply {
                put("checked_at", now)
                putNull("error")
            }
            if (db.update("sources", values, "id=?", arrayOf(source.id.toString())) != 0 && page != null) {
                saveEntries(db, source.id, page, now)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun refreshFailed(source: FeedSource, error: WebProblem) {
        writableDatabase.update("sources", ContentValues().apply {
            put("checked_at", System.currentTimeMillis())
            put("error", error.name)
        }, "id=?", arrayOf(source.id.toString()))
    }

    fun remove(source: FeedSource) {
        writableDatabase.delete("sources", "id=?", arrayOf(source.id.toString()))
    }

    fun article(entry: CachedFeedEntry): WebArticle? = readableDatabase.rawQuery(
        "SELECT body, html, language, title FROM entries WHERE source_id=? AND entry_key=?", entry.ref.args(),
    ).use { rows ->
        if (!rows.moveToFirst()) return null
        val body = rows.getString(0) ?: return null
        WebArticles.fromFeed(entry.url ?: entry.source, rows.getString(3), rows.getString(2), body, rows.getInt(1) != 0)
    }

    fun seen(ref: FeedRef) = updateEntry(ref, ContentValues().apply { put("seen", 1) })

    fun saved(ref: FeedRef) = updateEntry(ref, ContentValues().apply {
        put("saved", 1)
        put("failed", 0)
        put("seen", 1)
    })

    fun failed(ref: FeedRef) = updateEntry(ref, ContentValues().apply { put("failed", 1) })

    private fun updateEntry(ref: FeedRef, values: ContentValues) {
        writableDatabase.update("entries", values, "source_id=? AND entry_key=?", ref.args())
    }

    private fun FeedRef.args() = arrayOf(sourceId.toString(), key)

    private fun sourceValues(page: FeedPage, now: Long) = ContentValues().apply {
        put("title", page.title)
        put("checked_at", now)
        putNull("error")
        put("etag", page.etag)
        put("modified", page.modified)
    }

    private fun saveEntries(db: SQLiteDatabase, id: Long, page: FeedPage, now: Long) {
        page.entries.forEachIndexed { index, entry ->
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val values = ContentValues().apply {
                put("url", entry.url?.toASCIIString())
                put("title", entry.title)
                put("summary", entry.summary)
                put("body", entry.body)
                put("html", if (entry.html) 1 else 0)
                put("language", entry.language)
                put("refreshed", now)
                put("rank", index)
            }
            if (db.update("entries", values, "source_id=? AND entry_key=?", arrayOf(id.toString(), entry.key)) == 0) {
                values.put("source_id", id)
                values.put("entry_key", entry.key)
                db.insertOrThrow("entries", null, values)
            }
        }
        db.execSQL("""
            UPDATE entries SET body=NULL WHERE source_id=? AND body IS NOT NULL AND entry_key NOT IN (
                SELECT entry_key FROM entries WHERE source_id=? ORDER BY refreshed DESC, rank, entry_key LIMIT 200
            )
        """, arrayOf(id, id))
    }
}
