package com.holos.reader.epub

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.holos.reader.tts.ProgressEvent
import com.holos.reader.tts.ReaderPreferences
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end Android SQLite & backup instrumentation tests for #191:
 * - Atomic II (v11) -> v12 migration preserving existing library & zero `books` column conflicts
 * - Books in multiple collections & collection deletion preserving books & reading progress
 * - Series ordering (1, 1.5, 2, 10, missing index, same-title books) & Ukrainian sorting
 * - Separated user metadata surviving `refreshImportedMetadata` and resetting cleanly
 * - Saved views & active-filter-scoped bulk actions
 * - SQLite portable backup round-trip for collections, user metadata, and saved views
 */
object LibraryCollectionsSeriesInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(context: Context): List<Case> {
        fun case(name: String, body: (Fixture) -> Unit) = Case(name) { Fixture(context).use(body) }
        return listOf(
            case("migratesFromAtomicTwoV11WithoutAlteringBooksColumns", ::migratesFromAtomicTwoV11WithoutAlteringBooksColumns),
            case("multiCollectionMembershipAndDeleteCollectionPreservesBooksAndProgress", ::multiCollectionMembershipAndDeleteCollectionPreservesBooksAndProgress),
            case("seriesOrderingFractionalMissingSameTitleAndUkrainianSort", ::seriesOrderingFractionalMissingSameTitleAndUkrainianSort),
            case("userMetadataSeparatedFromImportedMetadataSurvivesRefresh", ::userMetadataSeparatedFromImportedMetadataSurvivesRefresh),
            case("savedViewsAndBulkActionsRespectActiveFilter", ::savedViewsAndBulkActionsRespectActiveFilter),
            case("portableBackupRoundTripsCollectionsUserMetadataAndSavedViews", ::portableBackupRoundTripsCollectionsUserMetadataAndSavedViews),
        )
    }

    private fun migratesFromAtomicTwoV11WithoutAlteringBooksColumns(f: Fixture) {
        val dbFile = f.testContext.getDatabasePath("holos_reader.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { legacy ->
            legacy.execSQL("""
                CREATE TABLE books (
                    id TEXT PRIMARY KEY,
                    file_name TEXT NOT NULL,
                    title TEXT NOT NULL,
                    author TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    language TEXT NOT NULL,
                    cover_file TEXT,
                    chapter_count INTEGER NOT NULL,
                    last_chapter INTEGER NOT NULL DEFAULT 0,
                    last_block INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'UNREAD',
                    tags TEXT NOT NULL DEFAULT '',
                    reading_time_sec INTEGER NOT NULL DEFAULT 0,
                    added_at INTEGER NOT NULL,
                    last_read_at INTEGER NOT NULL DEFAULT 0,
                    content_sha256 TEXT,
                    web_content_sha256 TEXT,
                    parser_version INTEGER NOT NULL DEFAULT 1
                )
            """)
            legacy.execSQL("""
                CREATE TABLE spine (
                    book_id TEXT NOT NULL, idx INTEGER NOT NULL, item_id TEXT NOT NULL,
                    href TEXT NOT NULL, media_type TEXT NOT NULL, linear INTEGER NOT NULL DEFAULT 1,
                    PRIMARY KEY (book_id, idx)
                )
            """)
            legacy.execSQL("""
                CREATE TABLE toc (
                    book_id TEXT NOT NULL, ord INTEGER NOT NULL, title TEXT NOT NULL,
                    href TEXT NOT NULL, spine_idx INTEGER NOT NULL, depth INTEGER NOT NULL DEFAULT 0,
                    fragment TEXT, PRIMARY KEY (book_id, ord)
                )
            """)
            legacy.execSQL("""
                CREATE TABLE bookmarks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL,
                    chapter_idx INTEGER NOT NULL, block_idx INTEGER NOT NULL,
                    excerpt TEXT NOT NULL, created_at INTEGER NOT NULL, locator_json TEXT
                )
            """)
            legacy.execSQL("""
                CREATE TABLE reading_activity (
                    day_key TEXT PRIMARY KEY, seconds INTEGER NOT NULL DEFAULT 0, pages INTEGER NOT NULL DEFAULT 0
                )
            """)
            BookSearchIndex.createTables(legacy)
            AnnotationStore.createTables(legacy)
            legacy.insert("books", null, ContentValues().apply {
                put("id", "v11-book")
                put("file_name", "v11-book.epub")
                put("title", "Існуюча книга")
                put("author", "Автор v11")
                put("description", "Опис")
                put("language", "uk")
                put("chapter_count", 5)
                put("last_chapter", 2)
                put("last_block", 4)
                put("status", "READING")
                put("tags", "legacy")
                put("reading_time_sec", 420L)
                put("added_at", 1000L)
                put("last_read_at", 2000L)
                put("parser_version", 4)
            })
            legacy.version = 11
        }

        val db = f.openDb()
        val migrated = checkNotNull(db.getBook("v11-book")) { "Legacy v11 book missing after migration" }
        ensure(migrated.title == "Існуюча книга" && migrated.lastChapterIndex == 2 && migrated.readingTimeSec == 420L,
            "Legacy v11 book fields must remain intact")

        val col = db.createCollection("Після міграції")
        db.addBooksToCollection(col.id, listOf("v11-book"))
        db.updateBookUserMetadata("v11-book", "Оновлена назва", null, null, "Міграція", 1.5)
        val updated = checkNotNull(db.getBook("v11-book"))
        ensure(updated.title == "Оновлена назва" && updated.importedTitle == "Існуюча книга",
            "User metadata must remain separated from imported title after v11->v12 migration")
        ensure(col.id in updated.collectionIds, "Migrated book must join collections cleanly")
    }

    private fun multiCollectionMembershipAndDeleteCollectionPreservesBooksAndProgress(f: Fixture) {
        val db = f.openDb()
        val b1 = db.importFromUri(Uri.fromFile(f.epub("m1.epub", "Книга Альфа")), "m1.epub")
        val b2 = db.importFromUri(Uri.fromFile(f.epub("m2.epub", "Книга Бета")), "m2.epub")
        db.updateProgress(b1.id, chapterIndex = 1, blockIndex = 3, addSeconds = 180L, event = ProgressEvent.CONSUMED_READING)

        val cFav = db.createCollection("Улюблене")
        val cSci = db.createCollection("Фантастика")
        db.addBooksToCollection(cFav.id, listOf(b1.id, b2.id))
        db.addBooksToCollection(cSci.id, listOf(b1.id))

        ensure(db.listBooks(collectionId = cFav.id).map { it.id }.toSet() == setOf(b1.id, b2.id),
            "Favorite collection should contain both books")
        ensure(db.listBooks(collectionId = cSci.id).map { it.id } == listOf(b1.id),
            "Sci-fi collection should contain b1")
        ensure(db.getBook(b1.id)!!.collectionIds.toSet() == setOf(cFav.id, cSci.id),
            "Book must belong to multiple collections simultaneously")

        ensure(db.deleteCollection(cFav.id), "deleteCollection should return true")
        val allAfter = db.listBooks()
        ensure(allAfter.map { it.id }.toSet() == setOf(b1.id, b2.id),
            "Deleting a collection must leave underlying books visible in library")
        val b1After = checkNotNull(db.getBook(b1.id))
        ensure(b1After.lastChapterIndex == 1 && b1After.lastBlockIndex == 3 && b1After.readingTimeSec == 180L,
            "Deleting a collection must preserve reading progress")
        ensure(b1After.collectionIds == listOf(cSci.id),
            "Remaining collection membership must be preserved")
    }

    private fun seriesOrderingFractionalMissingSameTitleAndUkrainianSort(f: Fixture) {
        val db = f.openDb()
        val b10 = db.importFromUri(Uri.fromFile(f.epub("s10.epub", "Том 10", body = "ch10")), "s10.epub")
        val bNull = db.importFromUri(Uri.fromFile(f.epub("snull.epub", "Додаток", body = "chnull")), "snull.epub")
        val b2 = db.importFromUri(Uri.fromFile(f.epub("s2.epub", "Том 2", body = "ch2")), "s2.epub")
        val b15 = db.importFromUri(Uri.fromFile(f.epub("s15.epub", "Інтерлюдія", body = "ch15")), "s15.epub")
        val b1a = db.importFromUri(Uri.fromFile(f.epub("s1a.epub", "Однакова Назва", body = "ch1a")), "s1a.epub")
        val b1b = db.importFromUri(Uri.fromFile(f.epub("s1b.epub", "Однакова Назва", body = "ch1b")), "s1b.epub")
        val bG = db.importFromUri(Uri.fromFile(f.epub("sg.epub", "Ґанок", body = "chg")), "sg.epub")
        val bH = db.importFromUri(Uri.fromFile(f.epub("sh.epub", "Гори", body = "chh")), "sh.epub")
        val bD = db.importFromUri(Uri.fromFile(f.epub("sd.epub", "Дім", body = "chd")), "sd.epub")

        db.updateBookUserMetadata(b10.id, null, null, null, "Хроніки", 10.0)
        db.updateBookUserMetadata(bNull.id, null, null, null, "Хроніки", null)
        db.updateBookUserMetadata(b2.id, null, null, null, "Хроніки", 2.0)
        db.updateBookUserMetadata(b15.id, null, null, null, "Хроніки", 1.5)
        db.updateBookUserMetadata(b1a.id, null, null, null, "Хроніки", 1.0)
        db.updateBookUserMetadata(b1b.id, null, null, null, "Хроніки", 1.0)

        val bySeries = db.listBooks(sortBy = LibrarySortMode.SERIES)
        val firstTwo = bySeries.take(2).map { it.id }.toSet()
        ensure(firstTwo == setOf(b1a.id, b1b.id), "Same-title volume 1 books must appear first")
        val expectedTail = listOf(b15.id, b2.id, b10.id, bNull.id, bH.id, bG.id, bD.id)
        ensure(bySeries.drop(2).map { it.id } == expectedTail,
            "Series order mismatch: got=${bySeries.map { "${it.title}(${it.seriesIndex})" }}")

        val byTitle = db.listBooks(sortBy = LibrarySortMode.TITLE).filter { it.id in setOf(bH.id, bG.id, bD.id) }
        ensure(byTitle.map { it.title } == listOf("Гори", "Ґанок", "Дім"),
            "Ukrainian title sort must place Ґ between Г and Д, got=${byTitle.map { it.title }}")
    }

    private fun userMetadataSeparatedFromImportedMetadataSurvivesRefresh(f: Fixture) {
        val db = f.openDb()
        val epubFile = f.epub(
            "series_meta.epub",
            title = "Імпортована назва",
            author = "Імпортований автор",
            extraMeta = """
                <meta id="c1" property="belongs-to-collection">Імпортована серія</meta>
                <meta refines="#c1" property="collection-type">series</meta>
                <meta refines="#c1" property="group-position">1</meta>
            """.trimIndent(),
        )
        val book = db.importFromUri(Uri.fromFile(epubFile), "series_meta.epub")
        ensure(book.seriesName == "Імпортована серія" && book.seriesIndex == 1.0,
            "Imported EPUB 3 series metadata should be recorded")

        db.updateBookUserMetadata(
            bookId = book.id,
            titleOverride = "Користувацька назва",
            authorOverride = "Користувацький автор",
            descriptionOverride = "Користувацький опис",
            seriesName = "Користувацька серія",
            seriesIndex = 1.5,
        )
        val refreshed = checkNotNull(db.refreshImportedMetadata(book.id))
        ensure(refreshed.title == "Користувацька назва" && refreshed.importedTitle == "Імпортована назва",
            "Refresh must not wipe user title override")
        ensure(refreshed.seriesName == "Користувацька серія" && refreshed.seriesIndex == 1.5,
            "Refresh must not wipe user series override")

        db.clearBookUserMetadata(book.id)
        val reset = checkNotNull(db.getBook(book.id))
        ensure(reset.title == "Імпортована назва" && reset.seriesName == "Імпортована серія" && reset.seriesIndex == 1.0,
            "Clearing user edits must cleanly restore imported metadata")
    }

    private fun savedViewsAndBulkActionsRespectActiveFilter(f: Fixture) {
        val db = f.openDb()
        val b1 = db.importFromUri(Uri.fromFile(f.epub("v1.epub", "Вітер", body = "v1")), "v1.epub")
        val b2 = db.importFromUri(Uri.fromFile(f.epub("v2.epub", "Вода", body = "v2")), "v2.epub")
        db.updateStatus(listOf(b1.id), ReadingStatus.READING)
        val col = db.createCollection("Читати зараз")
        db.addBooksToCollection(col.id, listOf(b1.id, b2.id))

        val saved = db.saveLibraryView(
            SavedLibraryView(
                id = "",
                name = "Активні у колекції",
                statusFilter = "READING",
                collectionId = col.id,
                sortBy = LibrarySortMode.TITLE,
            ),
        )
        val listedViews = db.listSavedViews()
        ensure(listedViews.any { it.id == saved.id && it.name == "Активні у колекції" }, "Saved view must persist")

        val visible = db.listBooks(
            searchQuery = saved.searchQuery,
            sortBy = saved.sortBy,
            statusFilter = saved.statusFilter,
            collectionId = saved.collectionId,
        )
        ensure(visible.map { it.id } == listOf(b1.id), "Saved view must filter to b1 only")

        val effective = LibrarySortAndFilter.resolveEffectiveBulkSelection(setOf(b1.id, b2.id), visible)
        db.updateBulkSeries(effective, "Нова серія")
        ensure(db.getBook(b1.id)?.seriesName == "Нова серія", "Visible selected book must be updated")
        ensure(db.getBook(b2.id)?.seriesName == null, "Hidden book outside active filter must NOT be mutated")
    }

    private fun portableBackupRoundTripsCollectionsUserMetadataAndSavedViews(f: Fixture) {
        val db1 = f.openDb()
        val prefs1 = ReaderPreferences(f.testContext)
        val b1 = db1.importFromUri(Uri.fromFile(f.epub("bk1.epub", "Оригінал", body = "backup-body")), "bk1.epub")
        val col1 = db1.createCollection("Колекція А")
        val col2 = db1.createCollection("Колекція Б")
        db1.addBooksToCollection(col1.id, listOf(b1.id))
        db1.addBooksToCollection(col2.id, listOf(b1.id))
        db1.updateBookUserMetadata(b1.id, "Своя назва", null, null, "Своя серія", 2.5)
        db1.saveLibraryView(
            SavedLibraryView(
                id = "sv1",
                name = "Мій вид",
                statusFilter = "ALL",
                collectionId = col1.id,
                sortBy = LibrarySortMode.SERIES,
            ),
        )

        val archive = File(f.root, "roundtrip.zip")
        val baos = ByteArrayOutputStream()
        PortableLibraryBackup.exportArchive(db1.createBackupStore(prefs1), baos, includePublications = false)
        archive.writeBytes(baos.toByteArray())

        Fixture(f.baseContext).use { f2 ->
            val db2 = f2.openDb()
            val prefs2 = ReaderPreferences(f2.testContext)
            val report = PortableLibraryBackup.restoreArchive(db2.createBackupStore(prefs2), archive, RestoreMode.REPLACE)
            ensure(report.collectionsRestored == 2 && report.bookCollectionsRestored == 2 &&
                report.userMetadataRestored == 1 && report.savedViewsRestored == 1,
                "Backup restore report counts mismatch: $report")
            val restoredBook = checkNotNull(db2.getBook(b1.id))
            ensure(restoredBook.title == "Своя назва" && restoredBook.importedTitle == "Оригінал",
                "Restored book must keep separated imported vs user title")
            ensure(restoredBook.seriesName == "Своя серія" && restoredBook.seriesIndex == 2.5,
                "Restored book must keep series & fractional index")
            ensure(restoredBook.collectionIds.toSet() == setOf(col1.id, col2.id),
                "Restored book must keep multi-collection membership")
            val restoredView = db2.listSavedViews().single()
            ensure(restoredView.name == "Мій вид" && restoredView.collectionId == col1.id &&
                restoredView.sortBy == LibrarySortMode.SERIES,
                "Restored saved view must match")
        }
    }

    private fun ensure(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError(msg)
    }

    private class Fixture(val baseContext: Context) : Closeable {
        val root = File(baseContext.cacheDir, "b12-test-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val sources = File(root, "src").apply { mkdirs() }
        private val isolatedFilesDir = File(root, "files").apply { mkdirs() }
        private val dbDir = File(root, "db").apply { mkdirs() }
        private var openedDb: BookDatabase? = null

        val testContext: Context = object : ContextWrapper(baseContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = isolatedFilesDir
            override fun getDatabasePath(name: String): File = File(dbDir, name)
        }

        fun openDb(): BookDatabase {
            openedDb?.close()
            return BookDatabase(testContext).also { openedDb = it }
        }

        fun epub(
            name: String,
            title: String,
            author: String = "Автор",
            body: String = title,
            extraMeta: String = "",
        ): File {
            val out = File(sources, name)
            val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:${UUID.randomUUID()}</dc:identifier>
    <dc:title>$title</dc:title>
    <dc:creator>$author</dc:creator>
    <dc:language>uk</dc:language>
    $extraMeta
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
</package>"""
            ZipOutputStream(FileOutputStream(out)).use { zos ->
                val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED; size = mime.size.toLong(); compressedSize = mime.size.toLong()
                    crc = CRC32().apply { update(mime) }.value
                })
                zos.write(mime); zos.closeEntry()
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<container version="1.0"><rootfiles><rootfile full-path="OEBPS/package.opf"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/package.opf"))
                zos.write(opf.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
                zos.write("""<html xmlns="http://www.w3.org/1999/xhtml"><body><p>$body 1</p></body></html>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("OEBPS/ch2.xhtml"))
                zos.write("""<html xmlns="http://www.w3.org/1999/xhtml"><body><p>$body 2</p></body></html>""".toByteArray())
                zos.closeEntry()
            }
            return out
        }

        override fun close() {
            runCatching { openedDb?.close() }
            root.deleteRecursively()
        }
    }
}
