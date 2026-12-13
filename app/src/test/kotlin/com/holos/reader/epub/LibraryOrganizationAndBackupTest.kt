package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LibraryOrganizationAndBackupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun book(
        id: String,
        title: String,
        author: String = "Автор",
        status: ReadingStatus = ReadingStatus.UNREAD,
        seriesName: String? = null,
        seriesIndex: Double? = null,
        collectionIds: List<String> = emptyList(),
        addedAtMs: Long = 1000L,
        lastReadAtMs: Long = 0L,
        importedTitle: String = title,
        importedAuthor: String = author,
    ): BookRecord = BookRecord(
        id = id,
        fileName = "$id.epub",
        title = title,
        author = author,
        chapterCount = 10,
        status = status,
        addedAtMs = addedAtMs,
        lastReadAtMs = lastReadAtMs,
        importedTitle = importedTitle,
        importedAuthor = importedAuthor,
        seriesName = seriesName,
        seriesIndex = seriesIndex,
        collectionIds = collectionIds,
    )

    @Test
    fun ukrainianCollationOrdersSpecialLettersProperly() {
        val unsorted = listOf("Яблуко", "Їжак", "Іскра", "Ґанок", "Гори", "Єнот", "Ехо", "Жито", "Индик", "Йорж", "Дім", "Абетка", "ґанок")
        val sorted = unsorted.sortedWith(UkrainianCollation)
        // Verify strict Ukrainian alphabet order: А < Г < Ґ/ґ < Д < Е < Є < Ж < И < І < Ї < Й < Я
        val idx = sorted.withIndex().associate { it.value to it.index }
        assertTrue(idx.getValue("Абетка") < idx.getValue("Гори"))
        assertTrue(idx.getValue("Гори") < idx.getValue("Ґанок"))
        assertTrue(idx.getValue("Ґанок") < idx.getValue("Дім"))
        assertTrue(idx.getValue("ґанок") < idx.getValue("Дім"))
        assertTrue(idx.getValue("Дім") < idx.getValue("Ехо"))
        assertTrue(idx.getValue("Ехо") < idx.getValue("Єнот"))
        assertTrue(idx.getValue("Єнот") < idx.getValue("Жито"))
        assertTrue(idx.getValue("Жито") < idx.getValue("Индик"))
        assertTrue(idx.getValue("Индик") < idx.getValue("Іскра"))
        assertTrue(idx.getValue("Іскра") < idx.getValue("Їжак"))
        assertTrue(idx.getValue("Їжак") < idx.getValue("Йорж"))
        assertTrue(idx.getValue("Йорж") < idx.getValue("Яблуко"))
    }

    @Test
    fun seriesOrderingHandlesFractionalMissingIndicesAndSameTitleBooks() {
        val books = listOf(
            book(id = "b10", title = "Том Десятий", seriesName = "Хроніки", seriesIndex = 10.0),
            book(id = "b_null_b", title = "Додаток", seriesName = "Хроніки", seriesIndex = null, addedAtMs = 2000L),
            book(id = "b_null_a", title = "Додаток", seriesName = "Хроніки", seriesIndex = null, addedAtMs = 1000L),
            book(id = "b2", title = "Том Другий", seriesName = "Хроніки", seriesIndex = 2.0),
            book(id = "b1_5", title = "Інтерлюдія", seriesName = "Хроніки", seriesIndex = 1.5),
            book(id = "b1_dup2", title = "Початок", seriesName = "Хроніки", seriesIndex = 1.0, addedAtMs = 1000L),
            book(id = "b1_dup1", title = "Початок", seriesName = "Хроніки", seriesIndex = 1.0, addedAtMs = 1000L),
            book(id = "standalone_ya", title = "Янтар", seriesName = null),
            book(id = "standalone_a", title = "Айстра", seriesName = null),
            book(id = "series_g", title = "Книга", seriesName = "Ґрунт", seriesIndex = 1.0),
        )

        val ordered = LibrarySortAndFilter.sort(books, LibrarySortMode.SERIES)
        assertEquals(
            listOf(
                "series_g",   // Series "Ґрунт" precedes "Хроніки" in Ukrainian order
                "b1_dup1",    // Series "Хроніки" #1, same title deterministic tie-break by id
                "b1_dup2",    // Series "Хроніки" #1
                "b1_5",       // #1.5
                "b2",         // #2
                "b10",        // #10 (numeric, after #2)
                "b_null_a",   // missing index comes after numbered volumes, tie-break by addedAtMs
                "b_null_b",
                "standalone_a", // standalone books come after series, sorted in Ukrainian order
                "standalone_ya",
            ),
            ordered.map { it.id },
        )
    }

    @Test
    fun seriesIndexFormatterParsesFractionalAndUkrainianComma() {
        assertEquals(1.0, SeriesIndexFormatter.parse("1")!!, 1e-6)
        assertEquals(1.5, SeriesIndexFormatter.parse("1.5")!!, 1e-6)
        assertEquals(1.5, SeriesIndexFormatter.parse("1,5")!!, 1e-6)
        assertEquals(10.0, SeriesIndexFormatter.parse("10")!!, 1e-6)
        assertNull(SeriesIndexFormatter.parse(""))
        assertNull(SeriesIndexFormatter.parse("-1"))
        assertNull(SeriesIndexFormatter.parse("abc"))

        assertEquals("1", SeriesIndexFormatter.format(1.0))
        assertEquals("1.5", SeriesIndexFormatter.format(1.5))
        assertEquals("10", SeriesIndexFormatter.format(10.0))
        assertEquals("Хроніки #1.5", SeriesIndexFormatter.formatSeriesBadge("Хроніки", 1.5))
        assertEquals("Хроніки", SeriesIndexFormatter.formatSeriesBadge("Хроніки", null))
    }

    @Test
    fun multiCollectionFilteringAndBulkSelectionUnderActiveFilter() {
        val books = listOf(
            book(id = "b1", title = "Книга 1", status = ReadingStatus.READING, collectionIds = listOf("c_sci", "c_fav")),
            book(id = "b2", title = "Книга 2", status = ReadingStatus.UNREAD, collectionIds = listOf("c_sci")),
            book(id = "b3", title = "Книга 3", status = ReadingStatus.FINISHED, collectionIds = listOf("c_fav")),
        )

        val sciBooks = LibrarySortAndFilter.filterAndSort(books, LibraryQuerySpec(collectionId = "c_sci"))
        assertEquals(listOf("b1", "b2"), sciBooks.map { it.id })

        val favBooks = LibrarySortAndFilter.filterAndSort(books, LibraryQuerySpec(collectionId = "c_fav"))
        assertEquals(listOf("b1", "b3"), favBooks.map { it.id })

        // User had selected b1 and b2, then switched filter to READING (only b1 visible)
        val visibleReading = LibrarySortAndFilter.filterAndSort(books, LibraryQuerySpec(statusFilter = "READING"))
        val effective = LibrarySortAndFilter.resolveEffectiveBulkSelection(setOf("b1", "b2", "b3"), visibleReading)
        assertEquals(listOf("b1"), effective)
    }

    @Test
    fun userMetadataRemainsSeparateFromImportedMetadata() {
        val meta = BookUserMetadata(
            bookId = "book-1",
            titleOverride = "Моя назва",
            seriesName = "Моя серія",
            seriesIndex = 1.5,
            importedSeriesName = "Original Series",
            importedSeriesIndex = 1.0,
            updatedAtMs = 5000L,
        )
        assertTrue(meta.hasUserEdits())
        assertEquals("Моя назва", meta.effectiveTitle("Imported Title"))
        assertEquals("Моя серія", meta.effectiveSeriesName())
        assertEquals(1.5, meta.effectiveSeriesIndex()!!, 1e-6)

        // Refreshing imported series must NOT wipe user edits
        val refreshed = meta.withRefreshedImportedSeries("Updated Imported Series", 2.0)
        assertEquals("Моя серія", refreshed.effectiveSeriesName())
        assertEquals(1.5, refreshed.effectiveSeriesIndex()!!, 1e-6)
        assertEquals("Updated Imported Series", refreshed.importedSeriesName)
        assertEquals(2.0, refreshed.importedSeriesIndex!!, 1e-6)

        // Clearing user overrides restores the refreshed imported series
        val reset = refreshed.clearUserOverrides(nowMs = 6000L)
        assertFalse(reset.hasUserEdits())
        assertEquals("Imported Title", reset.effectiveTitle("Imported Title"))
        assertEquals("Updated Imported Series", reset.effectiveSeriesName())
        assertEquals(2.0, reset.effectiveSeriesIndex()!!, 1e-6)
    }

    @Test
    fun epubParserExtractsEpub3AndCalibreSeriesMetadata() {
        fun writeEpub(name: String, extraMeta: String): File {
            val f = tmp.newFile(name)
            val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:1234</dc:identifier>
    <dc:title>Test Book</dc:title>
    <dc:creator>Test Author</dc:creator>
    <dc:language>uk</dc:language>
    $extraMeta
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="ch1"/></spine>
</package>"""
            ZipOutputStream(FileOutputStream(f)).use { zos ->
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
                zos.write("""<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Hello</p></body></html>""".toByteArray())
                zos.closeEntry()
            }
            return f
        }

        val epub3 = writeEpub(
            "epub3_series.epub",
            """
            <meta id="c1" property="belongs-to-collection">Сага про Вітер</meta>
            <meta refines="#c1" property="collection-type">series</meta>
            <meta refines="#c1" property="group-position">1.5</meta>
            """.trimIndent(),
        )
        val parsed3 = EpubStreamingParser.parsePackage(epub3)
        assertEquals("Сага про Вітер", parsed3.seriesName)
        assertEquals(1.5, parsed3.seriesIndex!!, 1e-6)

        val epub2 = writeEpub(
            "calibre_series.epub",
            """
            <meta name="calibre:series" content="Космічні Хроніки"/>
            <meta name="calibre:series_index" content="10"/>
            """.trimIndent(),
        )
        val parsed2 = EpubStreamingParser.parsePackage(epub2)
        assertEquals("Космічні Хроніки", parsed2.seriesName)
        assertEquals(10.0, parsed2.seriesIndex!!, 1e-6)
    }

    private class FullInMemoryBackupStore : LibraryBackupStore {
        val books = LinkedHashMap<String, BackupBookEntry>()
        val collections = LinkedHashMap<String, LibraryCollection>()
        val bookCollections = LinkedHashSet<Pair<String, String>>()
        val userMetadata = LinkedHashMap<String, BookUserMetadata>()
        val savedViews = LinkedHashMap<String, SavedLibraryView>()

        override fun snapshotBooks(): List<BackupBookEntry> = books.values.toList()
        override fun snapshotBookmarks(): List<BackupBookmarkEntry> = emptyList()
        override fun snapshotAnnotations(): List<BackupAnnotationEntry> = emptyList()
        override fun snapshotReadingActivity(): List<BackupActivityEntry> = emptyList()
        override fun snapshotSafePreferences(): Map<String, Any> = emptyMap()
        override fun readPublicationBytes(bookId: String): ByteArray? = null
        override fun snapshotCollections(): List<LibraryCollection> = collections.values.toList()
        override fun snapshotBookCollections(): List<BackupBookCollectionEntry> =
            bookCollections.map { (cid, bid) -> BackupBookCollectionEntry(cid, bid, books[bid]?.contentSha256, 100L) }
        override fun snapshotUserMetadata(): List<BackupUserMetadataEntry> =
            userMetadata.values.map { m ->
                BackupUserMetadataEntry(
                    bookId = m.bookId,
                    bookContentSha256 = books[m.bookId]?.contentSha256,
                    titleOverride = m.titleOverride,
                    authorOverride = m.authorOverride,
                    descriptionOverride = m.descriptionOverride,
                    seriesName = m.seriesName,
                    seriesIndex = m.seriesIndex,
                    seriesIndexCleared = m.seriesIndexCleared,
                    importedSeriesName = m.importedSeriesName,
                    importedSeriesIndex = m.importedSeriesIndex,
                    updatedAtMs = m.updatedAtMs,
                )
            }
        override fun snapshotSavedViews(): List<SavedLibraryView> = savedViews.values.toList()

        override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
            block(object : LibraryBackupTxn {
                override fun clearAllData() {
                    books.clear(); collections.clear(); bookCollections.clear(); userMetadata.clear(); savedViews.clear()
                }
                override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? {
                    if (!contentSha256.isNullOrBlank()) {
                        books.values.firstOrNull { it.contentSha256.equals(contentSha256, ignoreCase = true) }?.let { return it }
                    }
                    return books[id]
                }
                override fun insertBook(entry: BackupBookEntry) { books[entry.id] = entry }
                override fun updateBook(entry: BackupBookEntry) { books[entry.id] = entry }
                override fun hasPublicationFile(bookId: String): Boolean = false
                override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {}
                override fun listBookmarksForBook(bookId: String): List<BackupBookmarkEntry> = emptyList()
                override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) {}
                override fun listUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation> = emptyList()
                override fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation? =
                    error("Not part of this fixture")
                override fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity): Boolean =
                    error("Not part of this fixture")
                override fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?) =
                    error("Not part of this fixture")
                override fun updateAnnotation(ann: BookAnnotation) = error("Not part of this fixture")
                override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {}
                override fun listCollections(): List<LibraryCollection> = collections.values.toList()
                override fun upsertCollection(collection: LibraryCollection) { collections[collection.id] = collection }
                override fun addBookToCollection(collectionId: String, bookId: String, addedAtMs: Long) {
                    bookCollections.add(collectionId to bookId)
                }
                override fun getUserMetadata(bookId: String): BookUserMetadata? = userMetadata[bookId]
                override fun upsertUserMetadata(meta: BookUserMetadata) { userMetadata[meta.bookId] = meta }
                override fun listSavedViews(): List<SavedLibraryView> = savedViews.values.toList()
                override fun upsertSavedView(view: SavedLibraryView) { savedViews[view.id] = view }
            })
        }

        override fun applySafePreferences(prefs: Map<String, Any>) {}
    }

    @Test
    fun portableBackupRoundTripsCollectionsUserMetadataAndSavedViewsWithShaRemap() {
        val src = FullInMemoryBackupStore()
        val sha = "a".repeat(64)
        src.books["orig-book"] = BackupBookEntry(
            id = "orig-book",
            contentSha256 = sha,
            title = "Imported Title",
            author = "Imported Author",
            fileName = "orig-book.epub",
        )
        src.collections["col-1"] = LibraryCollection("col-1", "Улюблене", 100L, 200L)
        src.collections["col-2"] = LibraryCollection("col-2", "Фантастика", 100L, 200L)
        src.bookCollections.add("col-1" to "orig-book")
        src.bookCollections.add("col-2" to "orig-book")
        src.userMetadata["orig-book"] = BookUserMetadata(
            bookId = "orig-book",
            titleOverride = "Користувацька назва",
            seriesName = "Сага",
            seriesIndex = 1.5,
            importedSeriesName = "Original Saga",
            importedSeriesIndex = 1.0,
            updatedAtMs = 500L,
        )
        src.savedViews["view-1"] = SavedLibraryView(
            id = "view-1",
            name = "Фантастика за серіями",
            searchQuery = "Сага",
            statusFilter = "READING",
            collectionId = "col-2",
            sortBy = LibrarySortMode.SERIES,
            createdAtMs = 100L,
            updatedAtMs = 300L,
        )

        val archive = tmp.newFile("library_org_backup.zip")
        val baos = ByteArrayOutputStream()
        val manifest = PortableLibraryBackup.exportArchive(src, baos)
        archive.writeBytes(baos.toByteArray())
        assertEquals(2, manifest.collectionCount)
        assertEquals(1, manifest.userMetadataCount)
        assertEquals(1, manifest.savedViewCount)

        // MERGE into destination where same book has a different local ID ("local-book") but same SHA-256
        val dst = FullInMemoryBackupStore()
        dst.books["local-book"] = BackupBookEntry(
            id = "local-book",
            contentSha256 = sha,
            title = "Imported Title",
            author = "Imported Author",
            fileName = "local-book.epub",
        )
        val report = PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.MERGE)
        assertEquals(2, report.collectionsRestored)
        assertEquals(2, report.bookCollectionsRestored)
        assertEquals(1, report.userMetadataRestored)
        assertEquals(1, report.savedViewsRestored)

        // Verify book membership remapped to local-book in BOTH collections
        assertTrue(("col-1" to "local-book") in dst.bookCollections)
        assertTrue(("col-2" to "local-book") in dst.bookCollections)

        // Verify separated user metadata remapped to local-book while imported title stayed intact
        assertEquals("Imported Title", dst.books["local-book"]?.title)
        val restoredMeta = dst.userMetadata["local-book"]!!
        assertEquals("Користувацька назва", restoredMeta.titleOverride)
        assertEquals("Сага", restoredMeta.seriesName)
        assertEquals(1.5, restoredMeta.seriesIndex!!, 1e-6)
        assertEquals("Original Saga", restoredMeta.importedSeriesName)

        // Verify saved view restored cleanly
        val restoredView = dst.savedViews["view-1"]!!
        assertEquals("Фантастика за серіями", restoredView.name)
        assertEquals("col-2", restoredView.collectionId)
        assertEquals(LibrarySortMode.SERIES, restoredView.sortBy)
    }

    @Test
    fun bulkAddTagsUnionsNormalizedTagsPerBookAndIgnoresBlankInputs() {
        val booksTags = linkedMapOf(
            "a" to "Mystery",
            "b" to "History",
            "c" to "Sci-Fi",
        )
        // Blank, whitespace, and comma-only inputs must be strict no-ops
        assertNull(LibraryTagUtils.mergeAddedTags("Mystery", ""))
        assertNull(LibraryTagUtils.mergeAddedTags("Mystery", "   "))
        assertNull(LibraryTagUtils.mergeAddedTags("Mystery", " , ,  , "))

        // Bulk add "Classics" to books a and b, leaving untargeted book c untouched
        for (id in listOf("a", "b")) {
            LibraryTagUtils.mergeAddedTags(booksTags.getValue(id), "Classics")?.let { booksTags[id] = it }
        }
        assertEquals("Mystery, Classics", booksTags["a"])
        assertEquals("History, Classics", booksTags["b"])
        assertEquals("Sci-Fi", booksTags["c"])

        // Adding "Classics, Mystery" twice creates no duplicates or empty tokens and preserves order
        repeat(2) {
            for (id in listOf("a", "b")) {
                LibraryTagUtils.mergeAddedTags(booksTags.getValue(id), " Classics,  mystery , ")?.let { booksTags[id] = it }
            }
        }
        assertEquals("Mystery, Classics", booksTags["a"])
        assertEquals("History, Classics, mystery", booksTags["b"])

        // Verify both original tags remain searchable via LibrarySortAndFilter
        val records = listOf(
            book(id = "a", title = "Book A").copy(tags = booksTags.getValue("a")),
            book(id = "b", title = "Book B").copy(tags = booksTags.getValue("b")),
            book(id = "c", title = "Book C").copy(tags = booksTags.getValue("c")),
        )
        assertEquals(listOf("a", "b"), LibrarySortAndFilter.filterAndSort(records, LibraryQuerySpec(searchQuery = "Mystery")).map { it.id })
        assertEquals(listOf("b"), LibrarySortAndFilter.filterAndSort(records, LibraryQuerySpec(searchQuery = "History")).map { it.id })
        assertEquals(listOf("a", "b"), LibrarySortAndFilter.filterAndSort(records, LibraryQuerySpec(searchQuery = "Classics")).map { it.id })
        assertEquals(listOf("c"), LibrarySortAndFilter.filterAndSort(records, LibraryQuerySpec(searchQuery = "Sci-Fi")).map { it.id })
    }

    @Test
    fun mergeBackupReservesIdMatchesBeforeNameFallbackSoRenamedAndNewSameNameCollectionsStayDistinct() {
        fun buildArchive(collections: List<LibraryCollection>, fileName: String): File {
            val src = FullInMemoryBackupStore()
            src.books["b1"] = BackupBookEntry("b1", "sha-b1", "Book 1", "Author", fileName = "b1.epub")
            src.books["b2"] = BackupBookEntry("b2", "sha-b2", "Book 2", "Author", fileName = "b2.epub")
            for (c in collections) src.collections[c.id] = c
            src.bookCollections.add("c1" to "b1")
            src.bookCollections.add("c2" to "b2")
            src.savedViews["v-zulu"] = SavedLibraryView(
                id = "v-zulu",
                name = "Zulu View",
                collectionId = "c2",
                updatedAtMs = 2000L,
            )
            return tmp.newFile(fileName).also { f ->
                f.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }
            }
        }

        val c1Renamed = LibraryCollection("c1", "Alpha", createdAtMs = 100L, updatedAtMs = 200L)
        val c2NewZulu = LibraryCollection("c2", "Zulu", createdAtMs = 150L, updatedAtMs = 200L)
        val forwardArchive = buildArchive(listOf(c1Renamed, c2NewZulu), "r626-forward.zip")
        val reversedArchive = buildArchive(listOf(c2NewZulu, c1Renamed), "r626-reversed.zip")

        // 1 & 2. Both forward [c1, c2] and reversed [c2, c1] order keep c1 (Alpha) and c2 (Zulu) distinct
        for (archive in listOf(forwardArchive, reversedArchive)) {
            val dst = FullInMemoryBackupStore()
            dst.books["b1"] = BackupBookEntry("b1", "sha-b1", "Book 1", "Author", fileName = "b1.epub")
            dst.collections["c1"] = LibraryCollection("c1", "Zulu", createdAtMs = 100L, updatedAtMs = 100L)
            dst.bookCollections.add("c1" to "b1")

            PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.MERGE)
            assertEquals(2, dst.collections.size)
            assertEquals("Alpha", dst.collections["c1"]?.name)
            assertEquals("Zulu", dst.collections["c2"]?.name)
            assertEquals(setOf("b1"), dst.bookCollections.filter { it.first == "c1" }.map { it.second }.toSet())
            assertEquals(setOf("b2"), dst.bookCollections.filter { it.first == "c2" }.map { it.second }.toSet())
            assertEquals("c2", dst.savedViews["v-zulu"]?.collectionId)

            // 3. Repeat MERGE is idempotent with zero duplicates
            PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.MERGE)
            assertEquals(2, dst.collections.size)
            assertEquals("Alpha", dst.collections["c1"]?.name)
            assertEquals("Zulu", dst.collections["c2"]?.name)
        }

        // 4. REPLACE mode restores both collections cleanly
        val dstReplace = FullInMemoryBackupStore()
        PortableLibraryBackup.restoreArchive(dstReplace, reversedArchive, RestoreMode.REPLACE)
        assertEquals(2, dstReplace.collections.size)
        assertEquals("Alpha", dstReplace.collections["c1"]?.name)
        assertEquals("Zulu", dstReplace.collections["c2"]?.name)

        // 5. Independent libraries with different IDs sharing an unambiguous name still merge by name
        val dstIndep = FullInMemoryBackupStore()
        dstIndep.collections["local-zulu"] = LibraryCollection("local-zulu", "Zulu", createdAtMs = 50L, updatedAtMs = 50L)
        val singleSrc = FullInMemoryBackupStore()
        singleSrc.books["b2"] = BackupBookEntry("b2", "sha-b2", "Book 2", "Author", fileName = "b2.epub")
        singleSrc.collections["backup-zulu"] = LibraryCollection("backup-zulu", "Zulu", createdAtMs = 100L, updatedAtMs = 150L)
        singleSrc.bookCollections.add("backup-zulu" to "b2")
        val indepArchive = tmp.newFile("r626-indep.zip").also { f ->
            f.outputStream().use { PortableLibraryBackup.exportArchive(singleSrc, it, includePublications = false) }
        }
        PortableLibraryBackup.restoreArchive(dstIndep, indepArchive, RestoreMode.MERGE)
        assertEquals(1, dstIndep.collections.size)
        assertEquals("local-zulu", dstIndep.collections.keys.single())
        assertEquals(setOf("b2"), dstIndep.bookCollections.filter { it.first == "local-zulu" }.map { it.second }.toSet())

        // 6. Newer local rename survives older archive while archive's distinct same-name collection stays separate
        val dstNewerLocal = FullInMemoryBackupStore()
        dstNewerLocal.collections["c1"] = LibraryCollection("c1", "Zulu", createdAtMs = 100L, updatedAtMs = 500L)
        PortableLibraryBackup.restoreArchive(dstNewerLocal, reversedArchive, RestoreMode.MERGE)
        assertEquals(2, dstNewerLocal.collections.size)
        assertEquals("Zulu", dstNewerLocal.collections["c1"]?.name) // local newer (500 > 200) survived
        assertEquals("Zulu", dstNewerLocal.collections["c2"]?.name) // c2 stayed separate, did not hijack c1
    }

    @Test
    fun resetToImportedTombstoneSurvivesOlderBackupMergeAndPropagatesByTimestamp() {
        val editedAt100NoSeries = BookUserMetadata(
            bookId = "b-noseries",
            titleOverride = "Custom Title",
            authorOverride = "Custom Author",
            descriptionOverride = "Custom Desc",
            updatedAtMs = 100L,
        )
        val editedAt100WithSeries = BookUserMetadata(
            bookId = "b-series",
            titleOverride = "Custom Series Title",
            seriesName = "Custom Saga",
            seriesIndex = 2.0,
            importedSeriesName = "Publisher Saga",
            importedSeriesIndex = 1.0,
            updatedAtMs = 100L,
        )

        // Build older backup (t=100) containing custom edits for both books
        val oldSrc = FullInMemoryBackupStore()
        oldSrc.books["b-noseries"] = BackupBookEntry("b-noseries", "sha-ns", "Imported Title", "Imported Author", fileName = "ns.epub")
        oldSrc.books["b-series"] = BackupBookEntry("b-series", "sha-s", "Imported Series Book", "Imported Author", fileName = "s.epub")
        oldSrc.userMetadata["b-noseries"] = editedAt100NoSeries
        oldSrc.userMetadata["b-series"] = editedAt100WithSeries
        val olderBackup = tmp.newFile("r629-old.zip").also { f ->
            f.outputStream().use { PortableLibraryBackup.exportArchive(oldSrc, it, includePublications = false) }
        }

        // 1. Resetting both books at t=200 produces dated reset-to-imported tombstones (even without series)
        val resetAt200NoSeries = editedAt100NoSeries.clearUserOverrides(nowMs = 200L)
        val resetAt200WithSeries = editedAt100WithSeries.clearUserOverrides(nowMs = 200L)
        assertFalse(resetAt200NoSeries.hasUserEdits())
        assertEquals(200L, resetAt200NoSeries.updatedAtMs)
        assertFalse(resetAt200WithSeries.hasUserEdits())
        assertEquals("Publisher Saga", resetAt200WithSeries.importedSeriesName)
        assertEquals(1.0, resetAt200WithSeries.importedSeriesIndex!!, 1e-6)

        // Merging older backup (t=100) into reset device (t=200) must NOT resurrect cleared edits
        val resetDevice = FullInMemoryBackupStore()
        resetDevice.books["b-noseries"] = BackupBookEntry("b-noseries", "sha-ns", "Imported Title", "Imported Author", fileName = "ns.epub")
        resetDevice.books["b-series"] = BackupBookEntry("b-series", "sha-s", "Imported Series Book", "Imported Author", fileName = "s.epub")
        resetDevice.userMetadata["b-noseries"] = resetAt200NoSeries
        resetDevice.userMetadata["b-series"] = resetAt200WithSeries
        val mergeOldReport = PortableLibraryBackup.restoreArchive(resetDevice, olderBackup, RestoreMode.MERGE)
        assertFalse(resetDevice.userMetadata.getValue("b-noseries").hasUserEdits())
        assertFalse(resetDevice.userMetadata.getValue("b-series").hasUserEdits())
        assertEquals("Imported Title", resetDevice.userMetadata.getValue("b-noseries").effectiveTitle("Imported Title"))
        assertEquals("Publisher Saga", resetDevice.userMetadata.getValue("b-series").effectiveSeriesName())
        assertTrue(mergeOldReport.outcomes.filter { it.entityType == "user_metadata" }.all { it.status == RestoreItemStatus.KEPT_LOCAL_NEWER })

        // 2. Exporting the reset device (t=200) and merging into another device holding older edits (t=100)
        // clears the older edits while preserving imported series metadata
        val resetBackup = tmp.newFile("r629-reset.zip").also { f ->
            f.outputStream().use { PortableLibraryBackup.exportArchive(resetDevice, it, includePublications = false) }
        }
        val otherDevice = FullInMemoryBackupStore()
        otherDevice.books["b-noseries"] = BackupBookEntry("b-noseries", "sha-ns", "Imported Title", "Imported Author", fileName = "ns.epub")
        otherDevice.books["b-series"] = BackupBookEntry("b-series", "sha-s", "Imported Series Book", "Imported Author", fileName = "s.epub")
        otherDevice.userMetadata["b-noseries"] = editedAt100NoSeries
        otherDevice.userMetadata["b-series"] = editedAt100WithSeries
        val propagateReport = PortableLibraryBackup.restoreArchive(otherDevice, resetBackup, RestoreMode.MERGE)
        assertFalse(otherDevice.userMetadata.getValue("b-noseries").hasUserEdits())
        assertFalse(otherDevice.userMetadata.getValue("b-series").hasUserEdits())
        assertEquals("Publisher Saga", otherDevice.userMetadata.getValue("b-series").importedSeriesName)
        assertEquals(200L, otherDevice.userMetadata.getValue("b-noseries").updatedAtMs)
        assertTrue(propagateReport.outcomes.filter { it.entityType == "user_metadata" }.all { it.status == RestoreItemStatus.UPDATED_FROM_BACKUP })

        // 3. Repeat MERGE at equal timestamp is idempotent and reports SKIPPED_DUPLICATE
        val repeatReport = PortableLibraryBackup.restoreArchive(otherDevice, resetBackup, RestoreMode.MERGE)
        assertTrue(repeatReport.outcomes.filter { it.entityType == "user_metadata" }.all { it.status == RestoreItemStatus.SKIPPED_DUPLICATE })

        // 4. Equal-timestamp tie-break keeps local deterministically (does not silently overwrite local)
        val tieDevice = FullInMemoryBackupStore()
        tieDevice.books["b-noseries"] = BackupBookEntry("b-noseries", "sha-ns", "Imported Title", "Imported Author", fileName = "ns.epub")
        tieDevice.userMetadata["b-noseries"] = BookUserMetadata(
            bookId = "b-noseries",
            titleOverride = "Local Same-Timestamp Title",
            updatedAtMs = 200L,
        )
        val tieReport = PortableLibraryBackup.restoreArchive(tieDevice, resetBackup, RestoreMode.MERGE)
        assertEquals("Local Same-Timestamp Title", tieDevice.userMetadata.getValue("b-noseries").titleOverride)
        assertEquals(
            RestoreItemStatus.KEPT_LOCAL_NEWER,
            tieReport.outcomes.first { it.entityType == "user_metadata" && it.key == "b-noseries" }.status,
        )

        // 5. Newer edit (t=300) wins over older reset (t=200)
        val newerSrc = FullInMemoryBackupStore()
        newerSrc.books["b-noseries"] = BackupBookEntry("b-noseries", "sha-ns", "Imported Title", "Imported Author", fileName = "ns.epub")
        newerSrc.userMetadata["b-noseries"] = BookUserMetadata(
            bookId = "b-noseries",
            titleOverride = "Fresh Edit After Reset",
            updatedAtMs = 300L,
        )
        val newerBackup = tmp.newFile("r629-newer.zip").also { f ->
            f.outputStream().use { PortableLibraryBackup.exportArchive(newerSrc, it, includePublications = false) }
        }
        PortableLibraryBackup.restoreArchive(otherDevice, newerBackup, RestoreMode.MERGE)
        assertEquals("Fresh Edit After Reset", otherDevice.userMetadata.getValue("b-noseries").titleOverride)
        assertEquals(300L, otherDevice.userMetadata.getValue("b-noseries").updatedAtMs)

        // 6. REPLACE mode honors the archive's reset tombstone regardless of local timestamp
        PortableLibraryBackup.restoreArchive(otherDevice, resetBackup, RestoreMode.REPLACE)
        assertFalse(otherDevice.userMetadata.getValue("b-noseries").hasUserEdits())
        assertEquals(200L, otherDevice.userMetadata.getValue("b-noseries").updatedAtMs)
    }

    @Test
    fun seriesIndexInputValidationRejectsInvalidNumbersWithoutErasingSavedOverride() {
        // Invalid, negative, and non-finite inputs must return Invalid (distinct from Blank)
        for (bad in listOf("2..5", "-1", "-0.5", "abc", "NaN", "Infinity", "-Infinity", "1e999")) {
            assertEquals(
                "Expected Invalid for '$bad'",
                SeriesIndexFormatter.ParseResult.Invalid,
                SeriesIndexFormatter.parseInput(bad),
            )
        }
        // Blank/whitespace input returns Blank (intentional clear)
        assertEquals(SeriesIndexFormatter.ParseResult.Blank, SeriesIndexFormatter.parseInput(""))
        assertEquals(SeriesIndexFormatter.ParseResult.Blank, SeriesIndexFormatter.parseInput("   "))
        assertEquals(SeriesIndexFormatter.ParseResult.Blank, SeriesIndexFormatter.parseInput(null))

        // Both decimal dot and decimal comma parse to 2.5
        assertEquals(SeriesIndexFormatter.ParseResult.Valid(2.5), SeriesIndexFormatter.parseInput("2.5"))
        assertEquals(SeriesIndexFormatter.ParseResult.Valid(2.5), SeriesIndexFormatter.parseInput("2,5"))
        assertEquals(SeriesIndexFormatter.ParseResult.Valid(0.0), SeriesIndexFormatter.parseInput("0"))

        // Simulate editor save guard: invalid input leaves saved override 2.0 intact
        var stored = BookUserMetadata(
            bookId = "b1",
            seriesName = "Saga",
            seriesIndex = 2.0,
            importedSeriesName = "Saga",
            importedSeriesIndex = 1.0,
            updatedAtMs = 100L,
        )
        fun trySaveVolume(rawVol: String): Boolean {
            val parsed = SeriesIndexFormatter.parseInput(rawVol)
            if (parsed is SeriesIndexFormatter.ParseResult.Invalid) return false
            stored = stored.copy(
                seriesIndex = (parsed as? SeriesIndexFormatter.ParseResult.Valid)?.value,
                seriesIndexCleared = parsed is SeriesIndexFormatter.ParseResult.Blank && stored.importedSeriesIndex != null,
                updatedAtMs = 200L,
            )
            return true
        }

        assertFalse(trySaveVolume("2..5"))
        assertEquals(2.0, stored.effectiveSeriesIndex()!!, 1e-6)
        assertFalse(trySaveVolume("-1"))
        assertEquals(2.0, stored.effectiveSeriesIndex()!!, 1e-6)

        // Valid decimal comma updates to 2.5
        assertTrue(trySaveVolume("2,5"))
        assertEquals(2.5, stored.effectiveSeriesIndex()!!, 1e-6)

        // Intentional blank clears effective volume (distinct from Reset to imported which restores 1.0)
        assertTrue(trySaveVolume(""))
        assertNull(stored.effectiveSeriesIndex())
        assertTrue(stored.seriesIndexCleared)
        assertEquals(1.0, stored.clearUserOverrides(300L).effectiveSeriesIndex()!!, 1e-6)
    }

    @Test
    fun savedViewActiveCheckmarkClearsWhenQueryOrFiltersDiverge() {
        val alphaView = SavedLibraryView(
            id = "v-alpha",
            name = "Alpha titles",
            searchQuery = "Alpha",
            statusFilter = "READING",
            collectionId = "col-1",
            seriesFilter = "Saga",
            sortBy = LibrarySortMode.TITLE,
        )
        val views = listOf(alphaView)
        val exactQuery = LibraryQuerySpec(
            searchQuery = "Alpha",
            sortBy = LibrarySortMode.TITLE,
            statusFilter = "READING",
            collectionId = "col-1",
            seriesFilter = "Saga",
        )

        // Exact match keeps checkmark active
        assertEquals("v-alpha", SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery))
        // Whitespace-padded search text still matches
        assertEquals("v-alpha", SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(searchQuery = " Alpha ")))

        // Clearing search (e.g. Back button or fresh launch) removes stale checkmark
        assertNull(SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(searchQuery = "")))
        // Changing search query, status, sort, collection, or series removes stale checkmark
        assertNull(SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(searchQuery = "Beta")))
        assertNull(SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(statusFilter = "ALL")))
        assertNull(SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(sortBy = LibrarySortMode.RECENT)))
        assertNull(SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(collectionId = null)))
        assertNull(SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery.copy(seriesFilter = null)))

        // Reapplying the saved view restores exact match and checkmark without modifying the saved view
        assertEquals("v-alpha", SavedLibraryView.resolveActiveId(views, "v-alpha", exactQuery))
        assertEquals("Alpha", alphaView.searchQuery)
        assertEquals("READING", alphaView.statusFilter)
    }
}
