package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class AnnotationsAndPortableBackupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class InMemoryBackupStore : LibraryBackupStore {
        val books = LinkedHashMap<String, BackupBookEntry>()
        val bookmarks = ArrayList<BackupBookmarkEntry>()
        val annotations = ArrayList<BookAnnotation>()
        val activity = LinkedHashMap<String, BackupActivityEntry>()
        val preferences = LinkedHashMap<String, Any>()
        val publications = LinkedHashMap<String, ByteArray>()
        private var nextAnnId = 1L

        override fun snapshotBooks(): List<BackupBookEntry> = books.values.toList()
        override fun snapshotBookmarks(): List<BackupBookmarkEntry> = bookmarks.toList()
        override fun snapshotAnnotations(): List<BackupAnnotationEntry> = annotations.map { a ->
            BackupAnnotationEntry(
                bookId = a.bookId, bookContentSha256 = books[a.bookId]?.contentSha256,
                kind = a.kind, colorHex = a.colorHex, noteText = a.noteText, quote = a.quote,
                spineIndex = a.spineIndex, blockIndex = a.blockIndex, startOffset = a.startOffset,
                endOffset = a.endOffset, locatorJson = a.locatorJson, createdAtMs = a.createdAtMs, updatedAtMs = a.updatedAtMs,
            )
        }
        override fun snapshotReadingActivity(): List<BackupActivityEntry> = activity.values.toList()
        override fun snapshotSafePreferences(): Map<String, Any> = HashMap(preferences)
        override fun readPublicationBytes(bookId: String): ByteArray? = publications[bookId]?.copyOf()

        override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
            val snapBooks = LinkedHashMap(books)
            val snapBookmarks = ArrayList(bookmarks)
            val snapAnnotations = ArrayList(annotations)
            val snapActivity = LinkedHashMap(activity)
            val snapPubs = LinkedHashMap<String, ByteArray>().apply { for ((k, v) in publications) put(k, v.copyOf()) }
            val snapNextId = nextAnnId
            try {
                block(object : LibraryBackupTxn {
                    override fun clearAllData() { books.clear(); bookmarks.clear(); annotations.clear(); activity.clear() }
                    override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? {
                        if (!contentSha256.isNullOrBlank()) {
                            books.values.firstOrNull { it.contentSha256.equals(contentSha256, ignoreCase = true) }?.let { return it }
                        }
                        return books[id]
                    }
                    override fun insertBook(entry: BackupBookEntry) { books[entry.id] = entry }
                    override fun updateBook(entry: BackupBookEntry) { books[entry.id] = entry }
                    override fun hasPublicationFile(bookId: String): Boolean = publications[bookId]?.isNotEmpty() == true
                    override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) { publications[bookId] = epubBytes.copyOf() }
                    override fun listBookmarksForBook(bookId: String): List<BackupBookmarkEntry> = bookmarks.filter { it.bookId == bookId }
                    override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) { bookmarks.add(entry.copy(bookId = bookId)) }
                    override fun listAnnotationsForBook(bookId: String): List<BookAnnotation> = annotations.filter { it.bookId == bookId }
                    override fun insertAnnotation(ann: BookAnnotation): Long {
                        val id = nextAnnId++
                        annotations.add(ann.copy(id = id))
                        return id
                    }
                    override fun updateAnnotation(id: Long, colorHex: String, noteText: String, updatedAtMs: Long) {
                        val idx = annotations.indexOfFirst { it.id == id }
                        if (idx >= 0) {
                            val cur = annotations[idx]
                            annotations[idx] = cur.copy(
                                kind = if (noteText.isBlank()) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE,
                                colorHex = colorHex, noteText = noteText, updatedAtMs = updatedAtMs,
                            )
                        }
                    }
                    override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {
                        val cur = activity[dayKey]
                        activity[dayKey] = if (cur == null || replace) BackupActivityEntry(dayKey, seconds, pages)
                        else BackupActivityEntry(dayKey, maxOf(cur.seconds, seconds), maxOf(cur.pages, pages))
                    }
                })
            } catch (t: Throwable) {
                books.clear(); books.putAll(snapBooks)
                bookmarks.clear(); bookmarks.addAll(snapBookmarks)
                annotations.clear(); annotations.addAll(snapAnnotations)
                activity.clear(); activity.putAll(snapActivity)
                publications.clear(); publications.putAll(snapPubs)
                nextAnnId = snapNextId
                throw t
            }
        }

        override fun applySafePreferences(prefs: Map<String, Any>) {
            preferences.putAll(PortableLibraryBackup.filterSafePreferences(prefs))
        }
    }

    private fun buildSyntheticEpub(name: String, chapters: List<Pair<String, List<String>>>): Pair<File, String> {
        val file = tmp.newFile(name)
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; size = mime.size.toLong(); compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime); zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            val manifestItems = chapters.indices.joinToString("\n") { i -> """<item id="c$i" href="ch$i.xhtml" media-type="application/xhtml+xml"/>""" }
            val spineItems = chapters.indices.joinToString("\n") { i -> """<itemref idref="c$i"/>""" }
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="uid">urn:uuid:w12-synthetic</dc:identifier><dc:title>Synthetic Edition</dc:title><dc:creator>W12 Test</dc:creator><dc:language>uk</dc:language></metadata><manifest>$manifestItems</manifest><spine>$spineItems</spine></package>""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            chapters.forEachIndexed { i, (title, paras) ->
                val body = paras.mapIndexed { idx, p -> """<p id="p${i}_$idx">$p</p>""" }.joinToString("\n")
                zos.putNextEntry(ZipEntry("OEBPS/ch$i.xhtml"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>$title</title></head><body>$body</body></html>""".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        val bytes = baos.toByteArray()
        file.writeBytes(bytes)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return file to sha
    }

    @Test
    fun sameBlockChapterTransitionsAndColdReopenAndStaleGenerationGuard() {
        val (epubV1, shaV1) = buildSyntheticEpub(
            "edition-v1.epub",
            listOf(
                "Chapter A" to listOf("Перший абзац розділу А з унікальним реченням для перевірки.", "Другий абзац розділу А."),
                "Chapter B" to listOf("Перший абзац розділу Б у тому самому блоці нуль.", "Другий абзац розділу Б."),
            ),
        )
        val meta = EpubStreamingParser.parsePackage(epubV1)
        val blocksA = ZipFile(epubV1).use { EpubStreamingParser.parseChapterWithAnchors(it, meta.spine[0]).blocks }
        val blocksB = ZipFile(epubV1).use { EpubStreamingParser.parseChapterWithAnchors(it, meta.spine[1]).blocks }

        val locA0 = PublicationLocatorResolver.capture("book-1", shaV1, meta.spine, 0, blocksA, 0, 0, 22)
        val annA0 = BookAnnotation(
            id = 10L, bookId = "book-1", kind = AnnotationKind.NOTE, colorHex = AnnotationColor.GREEN.hex,
            noteText = "Нотатка для А/0", quote = locA0.quote, spineIndex = 0, blockIndex = 0,
            startOffset = locA0.startOffset, endOffset = locA0.endOffset, locatorJson = locA0.toJson(),
            createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        )
        val persisted = listOf(annA0)
        val state = ChapterAnnotationState()

        val resolvedA1 = ChapterAnnotationResolver.resolveForChapter("book-1", shaV1, meta.spine, 0, blocksA, persisted)
        assertTrue(state.tryCommit("book-1", 0, chapterGen = 1L, expectedChapterGen = 1L, resolved = resolvedA1))
        assertEquals(1, state.spansForBlock("book-1", 0, 0).size)

        val resolvedB = ChapterAnnotationResolver.resolveForChapter("book-1", shaV1, meta.spine, 1, blocksB, persisted)
        assertTrue(state.tryCommit("book-1", 1, chapterGen = 2L, expectedChapterGen = 2L, resolved = resolvedB))
        assertTrue("Chapter B block 0 must have zero highlights", state.spansForBlock("book-1", 1, 0).isEmpty())

        // Stale load from gen=1 arrives late while on gen=2 -> MUST be ignored
        assertFalse(state.tryCommit("book-1", 0, chapterGen = 1L, expectedChapterGen = 2L, resolved = resolvedA1))
        assertTrue(state.spansForBlock("book-1", 1, 0).isEmpty())

        // Cold reopen Chapter A (fresh state, gen=3) without editing -> persisted A/0 highlight paints immediately
        val coldState = ChapterAnnotationState()
        val resolvedColdA = ChapterAnnotationResolver.resolveForChapter("book-1", shaV1, meta.spine, 0, blocksA, persisted)
        assertTrue(coldState.tryCommit("book-1", 0, chapterGen = 3L, expectedChapterGen = 3L, resolved = resolvedColdA))
        assertEquals(1, coldState.spansForBlock("book-1", 0, 0).size)
        assertEquals(locA0.startOffset, coldState.spansForBlock("book-1", 0, 0)[0].startOffset)
        assertEquals(locA0.endOffset, coldState.spansForBlock("book-1", 0, 0)[0].endOffset)
    }

    @Test
    fun revisedEditionRelocatesShiftedContentAndKeepsUnresolvedVisible() {
        val (epubV1, shaV1) = buildSyntheticEpub(
            "rev-v1.epub",
            listOf("Chapter 1" to listOf("Му\u0301дрий мандрівник зупинився біля річки.", "Цей абзац буде видалено у другому виданні.")),
        )
        val (epubV2, shaV2) = buildSyntheticEpub(
            "rev-v2.epub",
            listOf("Chapter 1" to listOf("Нова передмова редакції, що зсунула індекси блоків.", "Додатковий вступний абзац.", "Му\u0301дрий мандрівник зупинився біля річки.")),
        )
        val meta1 = EpubStreamingParser.parsePackage(epubV1)
        val blocks1 = ZipFile(epubV1).use { EpubStreamingParser.parseChapterWithAnchors(it, meta1.spine[0]).blocks }
        val meta2 = EpubStreamingParser.parsePackage(epubV2)
        val blocks2 = ZipFile(epubV2).use { EpubStreamingParser.parseChapterWithAnchors(it, meta2.spine[0]).blocks }

        val locShift = PublicationLocatorResolver.capture("book-rev", shaV1, meta1.spine, 0, blocks1, 0, 0, 19)
        val locDeleted = PublicationLocatorResolver.capture("book-rev", shaV1, meta1.spine, 0, blocks1, 1, 0, 20)
        val annShift = BookAnnotation(1L, "book-rev", AnnotationKind.NOTE, AnnotationColor.BLUE.hex, "Зсунутий блок", locShift.quote, 0, 0, locShift.startOffset, locShift.endOffset, locShift.toJson(), 1000L, 1000L)
        val annDeleted = BookAnnotation(2L, "book-rev", AnnotationKind.NOTE, AnnotationColor.PINK.hex, "Збережена нотатка", locDeleted.quote, 0, 1, locDeleted.startOffset, locDeleted.endOffset, locDeleted.toJson(), 1000L, 1000L)

        val resolvedV2 = ChapterAnnotationResolver.resolveForChapter("book-rev", shaV2, meta2.spine, 0, blocks2, listOf(annShift, annDeleted))
        assertTrue(resolvedV2[0].isNullOrEmpty())
        assertEquals(1, resolvedV2[2]?.size)
        assertTrue(resolvedV2[2]!![0].relocated)
        assertEquals(locShift.quote, blocks2[2].text.substring(resolvedV2[2]!![0].startOffset, resolvedV2[2]!![0].endOffset))

        val statuses = ChapterAnnotationResolver.inspectBookAnnotations("book-rev", shaV2, meta2.spine, listOf(annShift, annDeleted)) { blocks2 }
        assertEquals(AnnotationResolutionKind.RELOCATED, statuses[0].kind)
        assertEquals(AnnotationResolutionKind.UNRESOLVED, statuses[1].kind)
        assertEquals("Збережена нотатка", statuses[1].annotation.noteText)
        assertEquals(locDeleted.quote, statuses[1].annotation.quote)
    }

    @Test
    fun portableAnnotationJsonExportsW3cSelectorsAndRoundTrips() {
        val spine = listOf(SpineItem(0, "c0", "OEBPS/ch0.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Початок тексту. Ключова цитата тут. Кінець тексту."))
        val loc = PublicationLocatorResolver.capture("book-1", "sha-abc", spine, 0, blocks, 0, 16, 35)
        val ann = BookAnnotation(1L, "book-1", AnnotationKind.NOTE, AnnotationColor.YELLOW.hex, "Мої думки", loc.quote, 0, 0, loc.startOffset, loc.endOffset, loc.toJson(), 1_700_000_000_000L, 1_700_000_050_000L)

        val json = AnnotationExporter.toVersionedJson("Книга", "Автор", "sha-abc", listOf(ann))
        assertTrue(json.contains("\"TextQuoteSelector\""))
        assertTrue(json.contains("\"TextPositionSelector\""))
        assertTrue(json.contains("\"prefix\":"))
        assertTrue(json.contains("\"suffix\":"))
        assertFalse(json.contains("Bearer"))

        val parsed = AnnotationExporter.fromVersionedJson(json, targetBookId = "book-2")
        assertEquals(1, parsed.schemaVersion)
        assertEquals("sha-abc", parsed.contentSha256)
        assertEquals(1, parsed.annotations.size)
        assertEquals("Мої думки", parsed.annotations[0].noteText)
        assertEquals(loc.quote, parsed.annotations[0].quote)
        assertNotNull(parsed.annotations[0].locator())
    }

    @Test
    fun durableEndToEndBackupRestoreDuplicateConflictCancelAndCorruption() {
        val (epubFile, epubSha) = buildSyntheticEpub("durable.epub", listOf("Ch1" to listOf("Абзац для експорту та відновлення.")))
        val meta = EpubStreamingParser.parsePackage(epubFile)
        val blocks = ZipFile(epubFile).use { EpubStreamingParser.parseChapterWithAnchors(it, meta.spine[0]).blocks }
        val loc = PublicationLocatorResolver.capture("b1", epubSha, meta.spine, 0, blocks, 0, 0, 18)

        val src = InMemoryBackupStore()
        src.books["b1"] = BackupBookEntry(
            id = "b1", contentSha256 = epubSha, title = "Durable Book", author = "Author",
            fileName = "b1.epub", chapterCount = 1, lastChapterIndex = 0, lastBlockIndex = 0,
            status = ReadingStatus.READING, tags = "sci-fi", readingTimeSec = 600L,
            addedAtMs = 1000L, lastReadAtMs = 5000L, spineHrefs = listOf("OEBPS/ch0.xhtml"),
        )
        src.publications["b1"] = epubFile.readBytes()
        src.bookmarks.add(BackupBookmarkEntry("b1", epubSha, 0, 0, "Абзац для експорту", 2000L, loc.toJson()))
        val ann1 = BookAnnotation(1L, "b1", AnnotationKind.NOTE, AnnotationColor.GREEN.hex, "Edited note v2", loc.quote, 0, 0, loc.startOffset, loc.endOffset, loc.toJson(), 2000L, 4000L)
        val annDeleted = BookAnnotation(2L, "b1", AnnotationKind.HIGHLIGHT, AnnotationColor.PINK.hex, "", "temp", 0, 0, 0, 4, null, 2100L, 2100L)
        src.annotations.addAll(listOf(ann1, annDeleted))
        src.annotations.removeAll { it.id == 2L }
        src.activity["2026-12-01"] = BackupActivityEntry("2026-12-01", 600L, 12L)
        src.preferences["font_sp"] = 21f
        src.preferences["theme"] = 2
        src.preferences["server_auth_token"] = "Bearer SECRET-TOKEN-DO-NOT-EXPORT"
        src.preferences["lan_url"] = "http://192.168.1.99:8080"
        src.preferences["custom_voice_embedding"] = "/data/custom_voices/me.npy"

        val backupZip = tmp.newFile("library-backup.zip")
        val manifest = FileOutputStream(backupZip).use {
            PortableLibraryBackup.exportArchive(src, it, includePublications = true, createdAtMs = 1_700_000_000_000L)
        }
        assertEquals(PortableLibraryBackup.SCHEMA_VERSION, manifest.schemaVersion)
        assertEquals(PortableLibraryBackup.DOCUMENTED_EXCLUSIONS, manifest.excluded)
        assertEquals(1, manifest.bookCount)
        assertEquals(1, manifest.annotationCount)

        ZipFile(backupZip).use { zf ->
            val payloadText = zf.getInputStream(zf.getEntry("library.json")).readBytes().toString(Charsets.UTF_8)
            val manifestText = zf.getInputStream(zf.getEntry("manifest.json")).readBytes().toString(Charsets.UTF_8)
            assertFalse(payloadText.contains("SECRET-TOKEN"))
            assertFalse(payloadText.contains("192.168.1.99"))
            assertFalse(payloadText.contains("custom_voice"))
            assertTrue(manifestText.contains("server_credentials_and_tokens"))
        }

        val preview = PortableLibraryBackup.inspectArchive(backupZip)
        assertEquals(1, preview.manifest.bookCount)
        assertEquals(2, preview.preferenceKeyCount)

        val dst = InMemoryBackupStore()
        val firstRestore = PortableLibraryBackup.restoreArchive(dst, backupZip, RestoreMode.MERGE)
        assertEquals(1, firstRestore.booksCreated)
        assertEquals(1, firstRestore.booksReattached)
        assertEquals(1, firstRestore.annotationsAdded)
        assertEquals("Edited note v2", dst.annotations[0].noteText)

        // Duplicate import MUST be idempotent
        val dupRestore = PortableLibraryBackup.restoreArchive(dst, backupZip, RestoreMode.MERGE)
        assertEquals(0, dupRestore.booksCreated)
        assertEquals(1, dupRestore.annotationsSkippedDuplicate)
        assertEquals(1, dupRestore.bookmarksSkippedDuplicate)
        assertEquals(600L, dst.activity["2026-12-01"]?.seconds)

        // Conflict handling: newer local note MUST NOT be overwritten
        dst.annotations[0] = dst.annotations[0].copy(noteText = "Newer local note v3", updatedAtMs = 9000L)
        val conflictReport = PortableLibraryBackup.restoreArchive(dst, backupZip, RestoreMode.MERGE)
        assertEquals(1, conflictReport.annotationsKeptLocalNewer)
        assertEquals("Newer local note v3", dst.annotations[0].noteText)

        // Equal-timestamp diverging conflict preserves BOTH notes
        dst.annotations[0] = dst.annotations[0].copy(noteText = "Same-time local branch", updatedAtMs = 4000L)
        val equalConflict = PortableLibraryBackup.restoreArchive(dst, backupZip, RestoreMode.MERGE)
        assertEquals(1, equalConflict.annotationsConflictPreserved)
        assertEquals(2, dst.annotations.size)

        // Cancelled REPLACE restore mid-transaction MUST roll back and leave prior library 100% intact
        val priorBooks = dst.books.keys.toSet()
        val priorAnns = dst.annotations.map { it.noteText }
        val checks = AtomicInteger(0)
        try {
            PortableLibraryBackup.restoreArchive(dst, backupZip, RestoreMode.REPLACE, isCancelled = { checks.incrementAndGet() >= 5 })
            fail("Expected BackupCancelledException")
        } catch (_: BackupCancelledException) {}
        assertEquals(priorBooks, dst.books.keys.toSet())
        assertEquals(priorAnns, dst.annotations.map { it.noteText })

        // Missing, truncated, partial (missing declared EPUB), and unsupported schema version
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, File(tmp.root, "missing.zip"), RestoreMode.MERGE) }
        val truncated = tmp.newFile("truncated.zip").apply { writeBytes(backupZip.readBytes().copyOf(40)) }
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, truncated, RestoreMode.MERGE) }

        val partialZip = tmp.newFile("partial.zip")
        ZipFile(backupZip).use { zf ->
            ZipOutputStream(FileOutputStream(partialZip)).use { zos ->
                for (name in listOf("manifest.json", "library.json")) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(zf.getInputStream(zf.getEntry(name)).readBytes())
                    zos.closeEntry()
                }
            }
        }
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, partialZip, RestoreMode.MERGE) }

        val badSchemaZip = tmp.newFile("bad-schema.zip")
        ZipFile(backupZip).use { zf ->
            val mText = zf.getInputStream(zf.getEntry("manifest.json")).readBytes().toString(Charsets.UTF_8)
                .replace("\"schemaVersion\": 1", "\"schemaVersion\": 99")
            ZipOutputStream(FileOutputStream(badSchemaZip)).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json")); zos.write(mText.toByteArray(Charsets.UTF_8)); zos.closeEntry()
                zos.putNextEntry(ZipEntry("library.json")); zos.write(zf.getInputStream(zf.getEntry("library.json")).readBytes()); zos.closeEntry()
            }
        }
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, badSchemaZip, RestoreMode.MERGE) }

        assertEquals(priorBooks, dst.books.keys.toSet())
        assertEquals(priorAnns, dst.annotations.map { it.noteText })
    }

    private fun assertValidationFails(block: () -> Unit) {
        try { block(); fail("Expected BackupValidationException") } catch (_: BackupValidationException) {}
    }
}
