package com.holos.reader.epub

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/**
 * SQLite persistence for collections, book-collection memberships, user-edited metadata
 * (kept strictly separate from imported metadata by stable `book_id`), and saved library views (#191).
 *
 * Schema note: uses purely additive tables (`CREATE TABLE IF NOT EXISTS`) with zero changes
 * to the `books` table so migrations merge cleanly alongside sibling branches (e.g., B04 v12).
 */
object LibraryOrganizationStore {

    fun createTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS collections (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS book_collections (
                collection_id TEXT NOT NULL,
                book_id TEXT NOT NULL,
                added_at INTEGER NOT NULL,
                PRIMARY KEY (collection_id, book_id)
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_book_collections_book ON book_collections(book_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_book_collections_col ON book_collections(collection_id)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS book_user_metadata (
                book_id TEXT PRIMARY KEY,
                title_override TEXT,
                author_override TEXT,
                description_override TEXT,
                series_name TEXT,
                series_index REAL,
                series_index_cleared INTEGER NOT NULL DEFAULT 0,
                imported_series_name TEXT,
                imported_series_index REAL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS saved_views (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                search_query TEXT NOT NULL DEFAULT '',
                status_filter TEXT NOT NULL DEFAULT 'ALL',
                collection_id TEXT,
                series_filter TEXT,
                sort_by TEXT NOT NULL DEFAULT 'RECENT',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS reading_activity_modality (
                day_key TEXT PRIMARY KEY,
                reading_sec INTEGER NOT NULL DEFAULT 0,
                listening_sec INTEGER NOT NULL DEFAULT 0
            )
        """)
    }

    fun clearAll(db: SQLiteDatabase) {
        runCatching { db.delete("book_collections", null, null) }
        runCatching { db.delete("collections", null, null) }
        runCatching { db.delete("book_user_metadata", null, null) }
        runCatching { db.delete("saved_views", null, null) }
        runCatching { db.delete("reading_activity_modality", null, null) }
    }

    fun clearForBook(db: SQLiteDatabase, bookId: String) {
        runCatching { db.delete("book_collections", "book_id=?", arrayOf(bookId)) }
        runCatching { db.delete("book_user_metadata", "book_id=?", arrayOf(bookId)) }
    }

    // --- Collections ---

    fun createCollection(
        db: SQLiteDatabase,
        name: String,
        id: String = UUID.randomUUID().toString().replace("-", "").take(12),
        nowMs: Long = System.currentTimeMillis(),
    ): LibraryCollection {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Collection name must not be blank" }
        db.insertWithOnConflict(
            "collections",
            null,
            ContentValues().apply {
                put("id", id)
                put("name", clean)
                put("created_at", nowMs)
                put("updated_at", nowMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        return LibraryCollection(id = id, name = clean, createdAtMs = nowMs, updatedAtMs = nowMs)
    }

    fun upsertCollection(db: SQLiteDatabase, collection: LibraryCollection) {
        db.insertWithOnConflict(
            "collections",
            null,
            ContentValues().apply {
                put("id", collection.id)
                put("name", collection.name.trim())
                put("created_at", collection.createdAtMs)
                put("updated_at", collection.updatedAtMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun renameCollection(
        db: SQLiteDatabase,
        collectionId: String,
        newName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val clean = newName.trim()
        require(clean.isNotEmpty()) { "Collection name must not be blank" }
        return db.update(
            "collections",
            ContentValues().apply {
                put("name", clean)
                put("updated_at", nowMs)
            },
            "id=?",
            arrayOf(collectionId),
        ) > 0
    }

    /**
     * Deletes a collection and its membership links ONLY.
     * Underlying books, progress, bookmarks, annotations, and user metadata remain intact.
     */
    fun deleteCollection(db: SQLiteDatabase, collectionId: String): Boolean {
        db.beginTransaction()
        try {
            db.delete("book_collections", "collection_id=?", arrayOf(collectionId))
            db.update(
                "saved_views",
                ContentValues().apply { putNull("collection_id") },
                "collection_id=?",
                arrayOf(collectionId),
            )
            val removed = db.delete("collections", "id=?", arrayOf(collectionId)) > 0
            db.setTransactionSuccessful()
            return removed
        } finally {
            db.endTransaction()
        }
    }

    fun listCollections(db: SQLiteDatabase): List<LibraryCollection> {
        val out = ArrayList<LibraryCollection>()
        db.rawQuery(
            "SELECT id, name, created_at, updated_at FROM collections",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(LibraryCollection(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3)))
            }
        }
        return out.sortedWith { a, b ->
            UkrainianCollation.compare(a.name, b.name).let { if (it != 0) it else a.id.compareTo(b.id) }
        }
    }

    fun getCollection(db: SQLiteDatabase, collectionId: String): LibraryCollection? {
        db.rawQuery(
            "SELECT id, name, created_at, updated_at FROM collections WHERE id=? LIMIT 1",
            arrayOf(collectionId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return LibraryCollection(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3))
        }
    }

    fun getCollectionBookCounts(db: SQLiteDatabase): Map<String, Int> {
        val out = HashMap<String, Int>()
        db.rawQuery(
            "SELECT bc.collection_id, COUNT(*) FROM book_collections bc INNER JOIN books b ON b.id = bc.book_id GROUP BY bc.collection_id",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out[c.getString(0)] = c.getInt(1)
            }
        }
        return out
    }

    // --- Book <-> Collection Membership ---

    fun addBooksToCollection(
        db: SQLiteDatabase,
        collectionId: String,
        bookIds: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (bookIds.isEmpty()) return
        db.beginTransaction()
        try {
            for (bookId in bookIds) {
                db.insertWithOnConflict(
                    "book_collections",
                    null,
                    ContentValues().apply {
                        put("collection_id", collectionId)
                        put("book_id", bookId)
                        put("added_at", nowMs)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeBooksFromCollection(
        db: SQLiteDatabase,
        collectionId: String,
        bookIds: Collection<String>,
    ) {
        if (bookIds.isEmpty()) return
        db.beginTransaction()
        try {
            for (bookId in bookIds) {
                db.delete("book_collections", "collection_id=? AND book_id=?", arrayOf(collectionId, bookId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setBookCollections(
        db: SQLiteDatabase,
        bookId: String,
        collectionIds: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        db.beginTransaction()
        try {
            db.delete("book_collections", "book_id=?", arrayOf(bookId))
            for (cid in collectionIds.distinct()) {
                db.insertWithOnConflict(
                    "book_collections",
                    null,
                    ContentValues().apply {
                        put("collection_id", cid)
                        put("book_id", bookId)
                        put("added_at", nowMs)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listCollectionIdsForBook(db: SQLiteDatabase, bookId: String): List<String> {
        val out = ArrayList<String>()
        db.rawQuery(
            "SELECT collection_id FROM book_collections WHERE book_id=? ORDER BY added_at ASC, collection_id ASC",
            arrayOf(bookId),
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun loadAllBookCollections(db: SQLiteDatabase): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        db.rawQuery(
            "SELECT book_id, collection_id FROM book_collections ORDER BY added_at ASC, collection_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.getOrPut(c.getString(0)) { ArrayList() }.add(c.getString(1))
            }
        }
        return out
    }

    fun listAllBookCollectionRows(db: SQLiteDatabase): List<Triple<String, String, Long>> {
        val out = ArrayList<Triple<String, String, Long>>()
        db.rawQuery(
            "SELECT collection_id, book_id, added_at FROM book_collections ORDER BY added_at ASC, collection_id ASC, book_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(Triple(c.getString(0), c.getString(1), c.getLong(2)))
            }
        }
        return out
    }

    // --- User Metadata (Separated from Imported Metadata) ---

    fun getUserMetadata(db: SQLiteDatabase, bookId: String): BookUserMetadata? {
        db.rawQuery(
            "SELECT book_id, title_override, author_override, description_override, series_name, series_index, " +
                "series_index_cleared, imported_series_name, imported_series_index, updated_at " +
                "FROM book_user_metadata WHERE book_id=? LIMIT 1",
            arrayOf(bookId),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readMetaRow(c)
        }
    }

    fun loadAllUserMetadata(db: SQLiteDatabase): Map<String, BookUserMetadata> {
        val out = HashMap<String, BookUserMetadata>()
        db.rawQuery(
            "SELECT book_id, title_override, author_override, description_override, series_name, series_index, " +
                "series_index_cleared, imported_series_name, imported_series_index, updated_at " +
                "FROM book_user_metadata",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val meta = readMetaRow(c)
                out[meta.bookId] = meta
            }
        }
        return out
    }

    fun upsertUserMetadata(db: SQLiteDatabase, meta: BookUserMetadata) {
        db.insertWithOnConflict(
            "book_user_metadata",
            null,
            ContentValues().apply {
                put("book_id", meta.bookId)
                if (meta.titleOverride != null) put("title_override", meta.titleOverride) else putNull("title_override")
                if (meta.authorOverride != null) put("author_override", meta.authorOverride) else putNull("author_override")
                if (meta.descriptionOverride != null) put("description_override", meta.descriptionOverride) else putNull("description_override")
                if (meta.seriesName != null) put("series_name", meta.seriesName) else putNull("series_name")
                if (meta.seriesIndex != null) put("series_index", meta.seriesIndex) else putNull("series_index")
                put("series_index_cleared", if (meta.seriesIndexCleared) 1 else 0)
                if (meta.importedSeriesName != null) put("imported_series_name", meta.importedSeriesName) else putNull("imported_series_name")
                if (meta.importedSeriesIndex != null) put("imported_series_index", meta.importedSeriesIndex) else putNull("imported_series_index")
                put("updated_at", meta.updatedAtMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun recordImportedSeries(
        db: SQLiteDatabase,
        bookId: String,
        importedSeriesName: String?,
        importedSeriesIndex: Double?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val cleanName = importedSeriesName?.trim()?.takeIf { it.isNotEmpty() }
        val cleanIdx = importedSeriesIndex?.takeIf { it.isFinite() && it >= 0.0 }
        val existing = getUserMetadata(db, bookId)
        if (existing == null && cleanName == null && cleanIdx == null) return
        val updated = (existing ?: BookUserMetadata(bookId = bookId, updatedAtMs = nowMs))
            .withRefreshedImportedSeries(cleanName, cleanIdx)
        upsertUserMetadata(db, updated)
    }

    fun updateUserEdits(
        db: SQLiteDatabase,
        bookId: String,
        titleOverride: String?,
        authorOverride: String?,
        descriptionOverride: String?,
        seriesName: String?,
        seriesIndex: Double?,
        seriesIndexCleared: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val existing = getUserMetadata(db, bookId)
        val updated = BookUserMetadata(
            bookId = bookId,
            titleOverride = titleOverride?.trim()?.takeIf { it.isNotEmpty() },
            authorOverride = authorOverride?.trim()?.takeIf { it.isNotEmpty() },
            descriptionOverride = descriptionOverride,
            seriesName = seriesName?.trim(),
            seriesIndex = seriesIndex?.takeIf { it.isFinite() && it >= 0.0 },
            seriesIndexCleared = seriesIndexCleared,
            importedSeriesName = existing?.importedSeriesName,
            importedSeriesIndex = existing?.importedSeriesIndex,
            updatedAtMs = nowMs,
        )
        upsertUserMetadata(db, updated)
    }

    fun updateBulkSeries(
        db: SQLiteDatabase,
        bookIds: Collection<String>,
        seriesName: String?,
        clearSeriesIndex: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (bookIds.isEmpty()) return
        val normalized = seriesName?.trim()
        db.beginTransaction()
        try {
            for (bookId in bookIds) {
                val existing = getUserMetadata(db, bookId) ?: BookUserMetadata(bookId = bookId)
                val updated = existing.copy(
                    seriesName = normalized,
                    seriesIndex = if (clearSeriesIndex) null else existing.seriesIndex,
                    seriesIndexCleared = if (clearSeriesIndex) true else existing.seriesIndexCleared,
                    updatedAtMs = nowMs,
                )
                upsertUserMetadata(db, updated)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearUserEdits(
        db: SQLiteDatabase,
        bookId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val existing = getUserMetadata(db, bookId) ?: return
        if (existing.importedSeriesName == null && existing.importedSeriesIndex == null) {
            db.delete("book_user_metadata", "book_id=?", arrayOf(bookId))
        } else {
            upsertUserMetadata(db, existing.clearUserOverrides(nowMs))
        }
    }

    private fun readMetaRow(c: android.database.Cursor): BookUserMetadata =
        BookUserMetadata(
            bookId = c.getString(0),
            titleOverride = if (c.isNull(1)) null else c.getString(1),
            authorOverride = if (c.isNull(2)) null else c.getString(2),
            descriptionOverride = if (c.isNull(3)) null else c.getString(3),
            seriesName = if (c.isNull(4)) null else c.getString(4),
            seriesIndex = if (c.isNull(5)) null else c.getDouble(5),
            seriesIndexCleared = c.getInt(6) != 0,
            importedSeriesName = if (c.isNull(7)) null else c.getString(7),
            importedSeriesIndex = if (c.isNull(8)) null else c.getDouble(8),
            updatedAtMs = c.getLong(9),
        )

    // --- Saved Views ---

    fun saveView(db: SQLiteDatabase, view: SavedLibraryView): SavedLibraryView {
        val cleanName = view.name.trim()
        require(cleanName.isNotEmpty()) { "Saved view name must not be blank" }
        val resolvedId = view.id.ifBlank { UUID.randomUUID().toString().replace("-", "").take(12) }
        val now = if (view.updatedAtMs > 0L) view.updatedAtMs else System.currentTimeMillis()
        val created = if (view.createdAtMs > 0L) view.createdAtMs else now
        val saved = view.copy(id = resolvedId, name = cleanName, createdAtMs = created, updatedAtMs = now)
        db.insertWithOnConflict(
            "saved_views",
            null,
            ContentValues().apply {
                put("id", saved.id)
                put("name", saved.name)
                put("search_query", saved.searchQuery)
                put("status_filter", saved.statusFilter.ifBlank { "ALL" })
                if (saved.collectionId != null) put("collection_id", saved.collectionId) else putNull("collection_id")
                if (saved.seriesFilter != null) put("series_filter", saved.seriesFilter) else putNull("series_filter")
                put("sort_by", saved.sortBy.ifBlank { LibrarySortMode.RECENT })
                put("created_at", saved.createdAtMs)
                put("updated_at", saved.updatedAtMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        return saved
    }

    fun deleteSavedView(db: SQLiteDatabase, viewId: String): Boolean =
        db.delete("saved_views", "id=?", arrayOf(viewId)) > 0

    fun listSavedViews(db: SQLiteDatabase): List<SavedLibraryView> {
        val out = ArrayList<SavedLibraryView>()
        db.rawQuery(
            "SELECT id, name, search_query, status_filter, collection_id, series_filter, sort_by, created_at, updated_at " +
                "FROM saved_views",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    SavedLibraryView(
                        id = c.getString(0),
                        name = c.getString(1),
                        searchQuery = c.getString(2),
                        statusFilter = c.getString(3),
                        collectionId = if (c.isNull(4)) null else c.getString(4),
                        seriesFilter = if (c.isNull(5)) null else c.getString(5),
                        sortBy = c.getString(6),
                        createdAtMs = c.getLong(7),
                        updatedAtMs = c.getLong(8),
                    ),
                )
            }
        }
        return out.sortedWith { a, b ->
            UkrainianCollation.compare(a.name, b.name).let { if (it != 0) it else a.id.compareTo(b.id) }
        }
    }

    // --- Reading vs Listening Modality Activity (#226) ---

    fun upsertModalityActivity(
        db: SQLiteDatabase,
        dayKey: String,
        addReadingSec: Long,
        addListeningSec: Long,
    ) {
        db.execSQL(
            "INSERT OR IGNORE INTO reading_activity_modality(day_key, reading_sec, listening_sec) VALUES(?, 0, 0)",
            arrayOf<Any>(dayKey),
        )
        db.execSQL(
            "UPDATE reading_activity_modality SET reading_sec = reading_sec + ?, listening_sec = listening_sec + ? WHERE day_key = ?",
            arrayOf<Any>(addReadingSec.coerceAtLeast(0L), addListeningSec.coerceAtLeast(0L), dayKey),
        )
    }

    fun listModalityActivity(db: SQLiteDatabase): Map<String, Pair<Long, Long>> {
        val out = LinkedHashMap<String, Pair<Long, Long>>()
        runCatching {
            db.rawQuery(
                "SELECT day_key, reading_sec, listening_sec FROM reading_activity_modality ORDER BY day_key ASC",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    out[c.getString(0)] = c.getLong(1) to c.getLong(2)
                }
            }
        }
        return out
    }
}
