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
        val annotationIdentities = HashMap<Long, BackupAnnotationSyncIdentity>()
        val deletedAnnotationIdentities = HashSet<BackupAnnotationSyncIdentity>()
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
                syncIdentity = annotationIdentities[a.id],
            )
        }
        override fun snapshotReadingActivity(): List<BackupActivityEntry> = activity.values.toList()
        override fun snapshotSafePreferences(): Map<String, Any> = HashMap(preferences)
        override fun readPublicationBytes(bookId: String): ByteArray? = publications[bookId]?.copyOf()

        override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
            val snapBooks = LinkedHashMap(books)
            val snapBookmarks = ArrayList(bookmarks)
            val snapAnnotations = ArrayList(annotations)
            val snapAnnotationIdentities = HashMap(annotationIdentities)
            val snapActivity = LinkedHashMap(activity)
            val snapPubs = LinkedHashMap<String, ByteArray>().apply { for ((k, v) in publications) put(k, v.copyOf()) }
            val snapNextId = nextAnnId
            try {
                block(object : LibraryBackupTxn {
                    override fun clearAllData() {
                        books.clear(); bookmarks.clear(); annotations.clear(); activity.clear(); annotationIdentities.clear()
                    }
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
                    override fun listUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation> =
                        annotations.filter { it.bookId == bookId && it.id !in annotationIdentities }
                    override fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation? =
                        annotations.firstOrNull { annotationIdentities[it.id] == identity }
                    override fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity): Boolean =
                        identity in deletedAnnotationIdentities
                    override fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?) {
                        val id = nextAnnId++
                        annotations.add(ann.copy(id = id))
                        if (syncIdentity != null) annotationIdentities[id] = syncIdentity
                    }
                    override fun updateAnnotation(ann: BookAnnotation) {
                        annotations[annotations.indexOfFirst { it.id == ann.id }] = ann
                    }
                    override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {
                        upsertReadingActivity(BackupActivityEntry(dayKey, seconds, pages), replace)
                    }

                    override fun upsertReadingActivity(entry: BackupActivityEntry, replace: Boolean) {
                        activity[entry.dayKey] = PortableLibraryBackup.mergeDailyActivity(
                            existing = if (replace) null else activity[entry.dayKey],
                            incoming = entry,
                            replace = replace,
                        )
                    }
                })
            } catch (t: Throwable) {
                books.clear(); books.putAll(snapBooks)
                bookmarks.clear(); bookmarks.addAll(snapBookmarks)
                annotations.clear(); annotations.addAll(snapAnnotations)
                annotationIdentities.clear(); annotationIdentities.putAll(snapAnnotationIdentities)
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
        src.annotationIdentities[ann1.id] = BackupAnnotationSyncIdentity("a".repeat(32), "ann-original")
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

        val badSchemaZip = rewriteBackup(backupZip, "bad-schema.zip", schemaVersion = 99)
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, badSchemaZip, RestoreMode.MERGE) }

        assertEquals(priorBooks, dst.books.keys.toSet())
        assertEquals(priorAnns, dst.annotations.map { it.noteText })
    }


    @Test
    fun restoreV1PreservesUnlinkedNotesAndDoesNotGuessEvenOnAnIdenticalAnchor() {
        val src = InMemoryBackupStore()
        src.books["book"] = BackupBookEntry("book", null, "Book", "Author", fileName = "book.epub")
        val local = BookAnnotation(
            1L, "book", AnnotationKind.NOTE, noteText = "The original note", quote = "same passage",
            spineIndex = 0, blockIndex = 1, startOffset = 0, endOffset = 12, createdAtMs = 100L, updatedAtMs = 200L,
        )
        val other = local.copy(id = 2L, noteText = "Distinct note. Same anchor, same creation time.", updatedAtMs = 300L)
        val original = BackupAnnotationSyncIdentity("a".repeat(32), "shared-id")
        src.annotations.addAll(listOf(local, other, other.copy(id = 3L)))
        src.annotationIdentities[1L] = original
        val sourceZip = tmp.newFile("with-sync-identity.zip")
        sourceZip.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }
        // Keep an extra identity field in the v1 payload: legacy archives cannot assert ownership.
        val legacyZip = rewriteBackup(sourceZip, "v1.zip", schemaVersion = 1)

        val dst = InMemoryBackupStore()
        dst.books.putAll(src.books)
        dst.annotations.add(local.copy(id = 10L))
        dst.annotationIdentities[10L] = original
        val first = PortableLibraryBackup.restoreArchive(dst, legacyZip, RestoreMode.MERGE)
        assertEquals(3, first.unlinkedAnnotationsRestored)
        assertEquals(listOf(local.noteText, local.noteText, other.noteText, other.noteText), dst.annotations.map { it.noteText })
        assertEquals(mapOf(10L to original), dst.annotationIdentities)

        val second = PortableLibraryBackup.restoreArchive(dst, legacyZip, RestoreMode.MERGE)
        assertEquals(3, second.annotationsSkippedDuplicate)
        assertEquals(4, dst.annotations.size)
    }

    @Test
    fun backupRestoresIdenticalIdsAcrossOwnersAndHonorsOnlyTheMatchingTombstone() {
        val src = InMemoryBackupStore()
        src.books["book"] = BackupBookEntry("book", null, "Book", "Author", fileName = "book.epub")
        val ann = BookAnnotation(
            1L, "book", AnnotationKind.NOTE, noteText = "First owner", quote = "same passage",
            spineIndex = 0, blockIndex = 1, startOffset = 0, endOffset = 12, createdAtMs = 100L, updatedAtMs = 200L,
        )
        val first = BackupAnnotationSyncIdentity("a".repeat(32), "shared-id")
        val second = BackupAnnotationSyncIdentity("b".repeat(32), "shared-id")
        val third = BackupAnnotationSyncIdentity(first.ownerScope, "different-id")
        src.annotations.addAll(listOf(ann, ann.copy(id = 2L, noteText = "Second owner"), ann.copy(id = 3L, noteText = "Distinct note")))
        src.annotationIdentities.putAll(mapOf(1L to first, 2L to second, 3L to third))
        val zip = tmp.newFile("scoped-notes.zip")
        zip.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }

        val dst = InMemoryBackupStore()
        dst.deletedAnnotationIdentities.add(second)
        val report = PortableLibraryBackup.restoreArchive(dst, zip, RestoreMode.MERGE)
        assertEquals(1, report.annotationsSkippedSyncDeleted)
        assertEquals(listOf("First owner", "Distinct note"), dst.annotations.map { it.noteText })
        assertEquals(setOf(first, third), dst.annotationIdentities.values.toSet())

        val invalidZip = rewriteBackup(zip, "invalid-scope.zip") { it.replace(first.ownerScope, "not-a-hash") }
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, invalidZip, RestoreMode.REPLACE) }
        val duplicateZip = rewriteBackup(zip, "duplicate-identity.zip") { it.replace(second.ownerScope, first.ownerScope) }
        assertValidationFails { PortableLibraryBackup.restoreArchive(dst, duplicateZip, RestoreMode.REPLACE) }
        assertEquals(listOf("First owner", "Distinct note"), dst.annotations.map { it.noteText })
    }

    private fun rewriteBackup(
        original: File,
        name: String,
        schemaVersion: Int = PortableLibraryBackup.SCHEMA_VERSION,
        transformPayload: (String) -> String = { it },
    ): File {
        val versionField = "\"schemaVersion\": ${PortableLibraryBackup.SCHEMA_VERSION}"
        val rewrittenField = "\"schemaVersion\": $schemaVersion"
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val file = tmp.newFile(name)
        ZipFile(original).use { source ->
            val oldPayload = source.getInputStream(source.getEntry("library.json")).use { it.readBytes() }
            val newPayload = transformPayload(oldPayload.toString(Charsets.UTF_8).replace(versionField, rewrittenField))
                .toByteArray(Charsets.UTF_8)
            val newManifest = source.getInputStream(source.getEntry("manifest.json")).bufferedReader().use { it.readText() }
                .replace(versionField, rewrittenField).replace(digest(oldPayload), digest(newPayload))
            ZipOutputStream(file.outputStream()).use { dest ->
                for ((entry, bytes) in listOf("manifest.json" to newManifest.toByteArray(Charsets.UTF_8), "library.json" to newPayload)) {
                    dest.putNextEntry(ZipEntry(entry))
                    dest.write(bytes)
                    dest.closeEntry()
                }
                for (entry in source.entries()) {
                    if (entry.name == "manifest.json" || entry.name == "library.json") continue
                    dest.putNextEntry(ZipEntry(entry.name))
                    source.getInputStream(entry).use { it.copyTo(dest) }
                    dest.closeEntry()
                }
            }
        }
        return file
    }

    private fun buildRepeatedHrefEpub(
        name: String,
        files: List<Pair<String, List<String>>>,
        spineFileIndices: List<Int>,
    ): Pair<File, String> {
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
            val manifestItems = files.indices.joinToString("\n") { i ->
                """<item id="f$i" href="${files[i].first}" media-type="application/xhtml+xml"/>"""
            }
            val spineItems = spineFileIndices.joinToString("\n") { idx ->
                """<itemref idref="f$idx"/>"""
            }
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="uid">urn:uuid:a08-repeated-href</dc:identifier><dc:title>Repeated Href Fixture</dc:title><dc:creator>A08 Test</dc:creator><dc:language>en</dc:language></metadata><manifest>$manifestItems</manifest><spine>$spineItems</spine></package>""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            files.forEachIndexed { i, (href, paras) ->
                val body = paras.mapIndexed { pIdx, p -> """<p id="p${i}_$pIdx">$p</p>""" }.joinToString("\n")
                zos.putNextEntry(ZipEntry("OEBPS/$href"))
                zos.write("""<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>Section $i</title></head><body>$body</body></html>""".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        val bytes = baos.toByteArray()
        file.writeBytes(bytes)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return file to sha
    }

    @Test
    fun mergeRemapsBookmarkAndAnnotationLocatorPublicationIdAcrossDifferingBookIdsAndRepeatedHref() {
        val (epubV1, shaV1) = buildRepeatedHrefEpub(
            "a08-repeated-v1.epub",
            files = listOf(
                "ch0.xhtml" to listOf("Chapter zero unrelated note quote for isolation check.", "Second paragraph of chapter zero."),
                "shared.xhtml" to listOf("Shared interlude heading.", "Repeated interlude body with occurrence-sensitive bookmark anchor."),
            ),
            spineFileIndices = listOf(0, 1, 1), // spine[0]=ch0, spine[1]=shared (occ 0), spine[2]=shared (occ 1)
        )
        val metaV1 = EpubStreamingParser.parsePackage(epubV1)
        assertEquals(3, metaV1.spine.size)
        val blocksCh0 = ZipFile(epubV1).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV1.spine[0]).blocks }
        val blocksShared = ZipFile(epubV1).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV1.spine[2]).blocks }

        // Library A holds the publication under local bookId "lib-a-book"
        val libA = InMemoryBackupStore()
        libA.books["lib-a-book"] = BackupBookEntry(
            id = "lib-a-book", contentSha256 = shaV1, title = "Repeated Href Fixture", author = "A08 Test",
            fileName = "lib-a-book.epub", chapterCount = 3, lastChapterIndex = 2, lastBlockIndex = 1,
            status = ReadingStatus.READING, tags = "source-a", readingTimeSec = 300L,
            addedAtMs = 1000L, lastReadAtMs = 5000L, spineHrefs = metaV1.spine.map { it.href },
        )
        libA.publications["lib-a-book"] = epubV1.readBytes()

        val bmLocA = PublicationLocatorResolver.capture(
            publicationId = "lib-a-book", contentSha256 = shaV1, spine = metaV1.spine,
            spineIndex = 2, blocks = blocksShared, blockIndex = 1, startOffset = 0, endOffset = 42,
        )
        assertEquals(1, bmLocA.hrefOccurrence)
        libA.bookmarks.add(
            BackupBookmarkEntry(
                bookId = "lib-a-book", bookContentSha256 = shaV1, chapterIndex = 2, blockIndex = 1,
                excerpt = blocksShared[1].text.take(60), createdAtMs = 2000L, locatorJson = bmLocA.toJson(),
            ),
        )

        val noteLocA = PublicationLocatorResolver.capture(
            publicationId = "lib-a-book", contentSha256 = shaV1, spine = metaV1.spine,
            spineIndex = 0, blocks = blocksCh0, blockIndex = 0, startOffset = 0, endOffset = 33,
        )
        libA.annotations.add(
            BookAnnotation(
                id = 1L, bookId = "lib-a-book", kind = AnnotationKind.NOTE, colorHex = AnnotationColor.BLUE.hex,
                noteText = "Unrelated note in chapter 0", quote = noteLocA.quote, spineIndex = 0, blockIndex = 0,
                startOffset = noteLocA.startOffset, endOffset = noteLocA.endOffset, locatorJson = noteLocA.toJson(),
                createdAtMs = 2100L, updatedAtMs = 2100L,
            ),
        )

        val occ1HighlightLocA = PublicationLocatorResolver.capture(
            publicationId = "lib-a-book", contentSha256 = shaV1, spine = metaV1.spine,
            spineIndex = 2, blocks = blocksShared, blockIndex = 1, startOffset = 0, endOffset = 23,
        )
        libA.annotations.add(
            BookAnnotation(
                id = 2L, bookId = "lib-a-book", kind = AnnotationKind.HIGHLIGHT, colorHex = AnnotationColor.YELLOW.hex,
                noteText = "", quote = occ1HighlightLocA.quote, spineIndex = 2, blockIndex = 1,
                startOffset = occ1HighlightLocA.startOffset, endOffset = occ1HighlightLocA.endOffset,
                locatorJson = occ1HighlightLocA.toJson(), createdAtMs = 2200L, updatedAtMs = 2200L,
            ),
        )

        val backupZip = tmp.newFile("a08-lib-a-backup.zip")
        FileOutputStream(backupZip).use { PortableLibraryBackup.exportArchive(libA, it, includePublications = true) }

        // Library B holds the exact same SHA under a differing local bookId "lib-b-book"
        val libB = InMemoryBackupStore()
        libB.books["lib-b-book"] = BackupBookEntry(
            id = "lib-b-book", contentSha256 = shaV1, title = "Repeated Href Fixture", author = "A08 Test",
            fileName = "lib-b-book.epub", chapterCount = 3, lastChapterIndex = 0, lastBlockIndex = 0,
            status = ReadingStatus.READING, tags = "target-b", readingTimeSec = 100L,
            addedAtMs = 1500L, lastReadAtMs = 3000L, spineHrefs = metaV1.spine.map { it.href },
        )
        libB.publications["lib-b-book"] = epubV1.readBytes()

        // Local highlight on 1st copy (occ 0) with identical block/offsets/quote as A's 2nd copy (occ 1)
        val occ0HighlightLocB = PublicationLocatorResolver.capture(
            publicationId = "lib-b-book", contentSha256 = shaV1, spine = metaV1.spine,
            spineIndex = 1, blocks = blocksShared, blockIndex = 1, startOffset = 0, endOffset = 23,
        )
        libB.annotations.add(
            BookAnnotation(
                id = 10L, bookId = "lib-b-book", kind = AnnotationKind.HIGHLIGHT, colorHex = AnnotationColor.GREEN.hex,
                noteText = "", quote = occ0HighlightLocB.quote, spineIndex = 1, blockIndex = 1,
                startOffset = occ0HighlightLocB.startOffset, endOffset = occ0HighlightLocB.endOffset,
                locatorJson = occ0HighlightLocB.toJson(), createdAtMs = 1900L, updatedAtMs = 1900L,
            ),
        )

        val report = PortableLibraryBackup.restoreArchive(libB, backupZip, RestoreMode.MERGE)
        assertEquals(1, report.booksMerged)
        assertEquals(1, report.bookmarksAdded)
        assertEquals("Both chapter-0 note and occ-1 highlight must be added without colliding with occ-0", 2, report.annotationsAdded)

        // 1. Bookmark bookId AND serialized locatorJson publicationId MUST both be remapped to "lib-b-book"
        val restoredBm = libB.bookmarks.single()
        assertEquals("lib-b-book", restoredBm.bookId)
        val restoredBmLoc = requireNotNull(PublicationLocator.fromJson(restoredBm.locatorJson))
        assertEquals("Bookmark locatorJson must remap publicationId to targetBookId", "lib-b-book", restoredBmLoc.publicationId)
        assertEquals(1, restoredBmLoc.hrefOccurrence)
        assertEquals("OEBPS/shared.xhtml", restoredBmLoc.spineHref)

        // 2. All merged annotations have remapped publicationId and keep occ-0 & occ-1 distinct
        assertEquals(3, libB.annotations.size)
        assertTrue(libB.annotations.all { it.bookId == "lib-b-book" && it.locator()?.publicationId == "lib-b-book" })
        assertEquals(setOf(0, 1), libB.annotations.filter { it.locator()?.spineHref == "OEBPS/shared.xhtml" }.map { it.locator()!!.hrefOccurrence }.toSet())

        // 3. Unrelated chapter-0 note stays isolated to spine 0 and never paints onto spine 1 or 2
        val resolvedCh0 = ChapterAnnotationResolver.resolveForChapter("lib-b-book", shaV1, metaV1.spine, 0, blocksCh0, libB.annotations)
        val resolvedOcc0 = ChapterAnnotationResolver.resolveForChapter("lib-b-book", shaV1, metaV1.spine, 1, blocksShared, libB.annotations)
        val resolvedOcc1 = ChapterAnnotationResolver.resolveForChapter("lib-b-book", shaV1, metaV1.spine, 2, blocksShared, libB.annotations)
        assertEquals(1, resolvedCh0[0]?.size)
        assertEquals("Unrelated note in chapter 0", resolvedCh0[0]!![0].annotation.noteText)
        assertEquals(1, resolvedOcc0[1]?.size)
        assertEquals(AnnotationColor.GREEN.hex, resolvedOcc0[1]!![0].annotation.colorHex)
        assertEquals(1, resolvedOcc1[1]?.size)
        assertEquals(AnnotationColor.YELLOW.hex, resolvedOcc1[1]!![0].annotation.colorHex)

        // 4. Shifted revised edition (different SHA, same local bookId "lib-b-book") relocates occ-1 bookmark to spine 3
        val (epubV2, shaV2) = buildRepeatedHrefEpub(
            "a08-repeated-v2-shifted.epub",
            files = listOf(
                "prologue.xhtml" to listOf("Inserted prologue shifting all subsequent spine indices."),
                "ch0.xhtml" to listOf("Chapter zero unrelated note quote for isolation check.", "Second paragraph of chapter zero."),
                "shared.xhtml" to listOf("Shared interlude heading.", "Repeated interlude body with occurrence-sensitive bookmark anchor."),
            ),
            spineFileIndices = listOf(0, 1, 2, 2), // spine[2]=shared (occ 0), spine[3]=shared (occ 1)
        )
        val metaV2 = EpubStreamingParser.parsePackage(epubV2)
        val blocksV2Shared = ZipFile(epubV2).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV2.spine[3]).blocks }
        val shiftedRes = PublicationLocatorResolver.resolve(restoredBmLoc, "lib-b-book", shaV2, metaV2.spine) { blocksV2Shared }
        val relocated = shiftedRes as? LocatorResolution.Relocated
            ?: error("Expected Relocated to spine 3 on shifted edition, got $shiftedRes")
        assertEquals(3, relocated.spineIndex)
        assertEquals(1, relocated.blockIndex)
        assertEquals("spine_shifted", relocated.reason)

        // 5. Mismatched / absent-anchor edition reports Unresolved cleanly without bogus highlight painting
        val (epubV3, shaV3) = buildRepeatedHrefEpub(
            "a08-absent-anchor-v3.epub",
            files = listOf(
                "ch0.xhtml" to listOf("Completely rewritten chapter zero without the original phrase."),
                "shared.xhtml" to listOf("Completely rewritten interlude with absent anchor."),
            ),
            spineFileIndices = listOf(0, 1, 1),
        )
        val metaV3 = EpubStreamingParser.parsePackage(epubV3)
        val blocksV3Ch0 = ZipFile(epubV3).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV3.spine[0]).blocks }
        val blocksV3Shared = ZipFile(epubV3).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV3.spine[2]).blocks }
        val absentBmRes = PublicationLocatorResolver.resolve(restoredBmLoc, "lib-b-book", shaV3, metaV3.spine) { idx ->
            if (idx == 0) blocksV3Ch0 else blocksV3Shared
        }
        assertEquals(LocatorResolution.Unresolved("quote_not_found"), absentBmRes)

        val mismatchPubRes = PublicationLocatorResolver.resolve(restoredBmLoc, "completely-other-book", shaV3, metaV3.spine) { blocksV3Shared }
        assertEquals(LocatorResolution.Unresolved("publication_mismatch"), mismatchPubRes)

        assertTrue(ChapterAnnotationResolver.resolveForChapter("lib-b-book", shaV3, metaV3.spine, 0, blocksV3Ch0, libB.annotations).isEmpty())
        val statusesV3 = ChapterAnnotationResolver.inspectBookAnnotations("lib-b-book", shaV3, metaV3.spine, libB.annotations) { idx ->
            if (idx == 0) blocksV3Ch0 else blocksV3Shared
        }
        val ch0Status = statusesV3.first { it.annotation.noteText == "Unrelated note in chapter 0" }
        assertEquals(AnnotationResolutionKind.UNRESOLVED, ch0Status.kind)
        assertEquals("quote_not_found", ch0Status.reason)
        assertEquals("Unrelated note in chapter 0", ch0Status.annotation.noteText)
    }

    @Test
    fun versionedJsonImportRemapsLocatorPublicationId() {
        val spine = listOf(SpineItem(0, "c0", "OEBPS/ch0.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Start text. Important quote here. End text."))
        val loc = PublicationLocatorResolver.capture("book-source", "sha-v1", spine, 0, blocks, 0, 12, 32)
        val ann = BookAnnotation(1L, "book-source", AnnotationKind.NOTE, AnnotationColor.YELLOW.hex, "Imported note", loc.quote, 0, 0, loc.startOffset, loc.endOffset, loc.toJson(), 1_700_000_000_000L, 1_700_000_050_000L)
        val json = AnnotationExporter.toVersionedJson("Book", "Author", "sha-v1", listOf(ann))
        val parsed = AnnotationExporter.fromVersionedJson(json, targetBookId = "book-target")
        assertEquals("book-target", parsed.annotations[0].bookId)
        assertEquals("book-target", parsed.annotations[0].locator()?.publicationId)
    }

    @Test
    fun metadataOnlyBackupPreservesCanonicalTxtSourceCharsetForRelinkIdentity() {
        val rawBytes = "Привіт, світе! Це тестовий текст українською мовою для перевірки кодування.\n\nДругий абзац."
            .toByteArray(java.nio.charset.Charset.forName("KOI8-U"))
        val rawFile = tmp.newFile("story.txt").apply { writeBytes(rawBytes) }
        val rawSha = PortableLibraryBackup.sha256Hex(rawBytes)

        val pkgKoi8 = tmp.newFile("pkg-koi8.epub")
        val prepKoi8 = BookImportRegistry.prepareStagedFile(
            stagedRawFile = rawFile,
            rawSha256 = rawSha,
            displayName = "story.txt",
            packagedEpubTarget = pkgKoi8,
            mimeType = "text/plain",
            charsetOverride = "KOI8-U",
        )
        val pkgWin1251 = tmp.newFile("pkg-win1251.epub")
        val prepWin1251 = BookImportRegistry.prepareStagedFile(
            stagedRawFile = rawFile,
            rawSha256 = rawSha,
            displayName = "story.txt",
            packagedEpubTarget = pkgWin1251,
            mimeType = "text/plain",
            charsetOverride = "windows-1251",
        )
        assertEquals("KOI8-U", prepKoi8.sourceCharset)
        assertEquals("windows-1251", prepWin1251.sourceCharset)
        assertEquals(rawSha, prepKoi8.sourceSha256)
        assertEquals(rawSha, prepWin1251.sourceSha256)
        org.junit.Assert.assertNotEquals(prepKoi8.contentSha256, prepWin1251.contentSha256)

        // Export metadata-only backup with non-canonical alias casings to verify canonicalization
        val src = InMemoryBackupStore()
        src.books["b-koi8"] = BackupBookEntry(
            id = "b-koi8",
            contentSha256 = prepKoi8.contentSha256,
            title = "Story (KOI8-U)",
            author = "Author",
            fileName = "b-koi8.epub",
            sourceSha256 = prepKoi8.sourceSha256,
            sourceCharset = "koi8-u",
        )
        src.books["b-1251"] = BackupBookEntry(
            id = "b-1251",
            contentSha256 = prepWin1251.contentSha256,
            title = "Story (1251)",
            author = "Author",
            fileName = "b-1251.epub",
            sourceSha256 = prepWin1251.sourceSha256,
            sourceCharset = "cp1251",
        )
        val archive = tmp.newFile("r621-metadata-only.zip")
        archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }

        // 1. REPLACE restore keeps both books distinct and restores canonical sourceCharset + sourceSha256
        val dstReplace = InMemoryBackupStore()
        PortableLibraryBackup.restoreArchive(dstReplace, archive, RestoreMode.REPLACE)
        assertEquals(2, dstReplace.books.size)
        val restoredKoi8 = dstReplace.books.getValue("b-koi8")
        val restored1251 = dstReplace.books.getValue("b-1251")
        assertEquals("KOI8-U", restoredKoi8.sourceCharset)
        assertEquals("windows-1251", restored1251.sourceCharset)
        assertEquals(rawSha, restoredKoi8.sourceSha256)
        assertEquals(rawSha, restored1251.sourceSha256)

        // Locate / relink using restored sourceCharset reproduces each book's exact derived contentSha256
        val relinkKoi8 = BookImportRegistry.prepareStagedFile(
            stagedRawFile = rawFile,
            rawSha256 = rawSha,
            displayName = "story.txt",
            packagedEpubTarget = tmp.newFile("relink-koi8.epub"),
            mimeType = "text/plain",
            charsetOverride = restoredKoi8.sourceCharset,
        )
        assertEquals(restoredKoi8.contentSha256, relinkKoi8.contentSha256)
        val relink1251 = BookImportRegistry.prepareStagedFile(
            stagedRawFile = rawFile,
            rawSha256 = rawSha,
            displayName = "story.txt",
            packagedEpubTarget = tmp.newFile("relink-1251.epub"),
            mimeType = "text/plain",
            charsetOverride = restored1251.sourceCharset,
        )
        assertEquals(restored1251.contentSha256, relink1251.contentSha256)

        // Modified TXT file still fails identity check even with restored sourceCharset
        val modifiedBytes = rawBytes + "\nExtra line".toByteArray(Charsets.UTF_8)
        val modifiedFile = tmp.newFile("story-modified.txt").apply { writeBytes(modifiedBytes) }
        val relinkModified = BookImportRegistry.prepareStagedFile(
            stagedRawFile = modifiedFile,
            rawSha256 = PortableLibraryBackup.sha256Hex(modifiedBytes),
            displayName = "story-modified.txt",
            packagedEpubTarget = tmp.newFile("relink-mod.epub"),
            mimeType = "text/plain",
            charsetOverride = restoredKoi8.sourceCharset,
        )
        org.junit.Assert.assertNotEquals(restoredKoi8.contentSha256, relinkModified.contentSha256)

        // 2. MERGE backfills missing sourceCharset/sourceSha256 on an existing detached book
        val dstMerge = InMemoryBackupStore()
        dstMerge.books["local-koi8"] = BackupBookEntry(
            id = "local-koi8",
            contentSha256 = prepKoi8.contentSha256,
            title = "Story (KOI8-U)",
            author = "Author",
            fileName = "local-koi8.epub",
            sourceSha256 = null,
            sourceCharset = null,
        )
        PortableLibraryBackup.restoreArchive(dstMerge, archive, RestoreMode.MERGE)
        assertEquals("KOI8-U", dstMerge.books.getValue("local-koi8").sourceCharset)
        assertEquals(rawSha, dstMerge.books.getValue("local-koi8").sourceSha256)

        // 3. Older archive omitting sourceCharset does not erase existing local sourceCharset on MERGE
        val legacySrc = InMemoryBackupStore()
        legacySrc.books["b-koi8"] = BackupBookEntry(
            id = "b-koi8",
            contentSha256 = prepKoi8.contentSha256,
            title = "Story (KOI8-U)",
            author = "Author",
            fileName = "b-koi8.epub",
            sourceSha256 = null,
            sourceCharset = null,
        )
        val legacyArchive = tmp.newFile("r621-legacy.zip")
        legacyArchive.outputStream().use { PortableLibraryBackup.exportArchive(legacySrc, it, includePublications = false) }
        PortableLibraryBackup.restoreArchive(dstMerge, legacyArchive, RestoreMode.MERGE)
        assertEquals("KOI8-U", dstMerge.books.getValue("local-koi8").sourceCharset)
    }

    @Test
    fun portableBackupRoundTripsDailyReadingAndListeningBreakdownIdempotently() {
        val day = "2026-12-13"
        val src = InMemoryBackupStore()
        src.activity[day] = BackupActivityEntry(
            dayKey = day,
            seconds = 600L,
            pages = 7L,
            readingSeconds = 120L,
            listeningSeconds = 480L,
        )
        val archive = tmp.newFile("r618-modality.zip")
        archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }

        // 1. REPLACE into empty store preserves exact readingSeconds/listeningSeconds/seconds/pages
        val dstReplace = InMemoryBackupStore()
        PortableLibraryBackup.restoreArchive(dstReplace, archive, RestoreMode.REPLACE)
        assertEquals(
            BackupActivityEntry(day, seconds = 600L, pages = 7L, readingSeconds = 120L, listeningSeconds = 480L),
            dstReplace.activity[day],
        )

        // 2. MERGE into empty store preserves exact breakdown, and repeating MERGE is strictly idempotent
        val dstEmptyMerge = InMemoryBackupStore()
        PortableLibraryBackup.restoreArchive(dstEmptyMerge, archive, RestoreMode.MERGE)
        assertEquals(
            BackupActivityEntry(day, seconds = 600L, pages = 7L, readingSeconds = 120L, listeningSeconds = 480L),
            dstEmptyMerge.activity[day],
        )
        PortableLibraryBackup.restoreArchive(dstEmptyMerge, archive, RestoreMode.MERGE)
        assertEquals(
            BackupActivityEntry(day, seconds = 600L, pages = 7L, readingSeconds = 120L, listeningSeconds = 480L),
            dstEmptyMerge.activity[day],
        )

        // 3. MERGE into existing activity on same date keeps max per modality and keeps sum == total
        val dstExisting = InMemoryBackupStore()
        dstExisting.activity[day] = BackupActivityEntry(
            dayKey = day,
            seconds = 350L,
            pages = 10L,
            readingSeconds = 250L,
            listeningSeconds = 100L,
        )
        PortableLibraryBackup.restoreArchive(dstExisting, archive, RestoreMode.MERGE)
        val merged = dstExisting.activity.getValue(day)
        assertEquals(250L, merged.readingSeconds)
        assertEquals(480L, merged.listeningSeconds)
        assertEquals(730L, merged.seconds)
        assertEquals(10L, merged.pages)
        // Repeating the merge produces identical result
        PortableLibraryBackup.restoreArchive(dstExisting, archive, RestoreMode.MERGE)
        assertEquals(merged, dstExisting.activity[day])

        // 4. Legacy archive without readingSeconds/listeningSeconds preserves existing local listeningSeconds on MERGE
        val legacySrc = InMemoryBackupStore()
        legacySrc.activity[day] = BackupActivityEntry(
            dayKey = day,
            seconds = 900L,
            pages = 12L,
            readingSeconds = null,
            listeningSeconds = null,
        )
        val legacyArchive = tmp.newFile("r618-legacy.zip")
        legacyArchive.outputStream().use { PortableLibraryBackup.exportArchive(legacySrc, it, includePublications = false) }
        PortableLibraryBackup.restoreArchive(dstExisting, legacyArchive, RestoreMode.MERGE)
        val afterLegacy = dstExisting.activity.getValue(day)
        assertEquals(900L, afterLegacy.seconds)
        assertEquals(480L, afterLegacy.listeningSeconds)
        assertEquals(420L, afterLegacy.readingSeconds)
        assertEquals(12L, afterLegacy.pages)
        // Repeating legacy merge is also idempotent
        PortableLibraryBackup.restoreArchive(dstExisting, legacyArchive, RestoreMode.MERGE)
        assertEquals(afterLegacy, dstExisting.activity[day])
    }

    @Test
    fun r613_largeVersionedAnnotationExportsRoundTripAndRespectBounds() {
        fun buildAnnotations(count: Int): List<BookAnnotation> = (0 until count).map { i ->
            val loc = PublicationLocator(
                publicationId = "book-large",
                contentSha256 = "a".repeat(64),
                spineHref = "Text/ch${i % 10}.xhtml",
                spineIndex = i % 10,
                blockIndex = i,
                startOffset = 0,
                endOffset = 18,
                quote = "Annotated quote #$i",
                prefixContext = "Prefix context $i ",
                suffixContext = " suffix context $i",
                anchorId = "p-$i",
            )
            BookAnnotation(
                id = i.toLong() + 1L,
                bookId = "book-large",
                kind = AnnotationKind.NOTE,
                colorHex = AnnotationColor.YELLOW.hex,
                noteText = "Detailed note body #$i",
                quote = "Annotated quote #$i",
                spineIndex = i % 10,
                blockIndex = i,
                startOffset = 0,
                endOffset = 18,
                locatorJson = loc.toJson(),
                createdAtMs = 1_767_225_600_000L + i * 1000L,
                updatedAtMs = 1_767_225_600_000L + i * 1000L,
            )
        }

        // Verify 644, 645 (old failure cliff), and 1,000 annotations with full locators round-trip cleanly.
        for (count in listOf(644, 645, 1_000)) {
            val source = buildAnnotations(count)
            val json = AnnotationExporter.toVersionedJson("Long Novel", "Author", "a".repeat(64), source)
            val restored = AnnotationExporter.fromVersionedJson(json, targetBookId = "book-restored")
            assertEquals(count, restored.annotations.size)
            assertEquals("Detailed note body #${count - 1}", restored.annotations.last().noteText)
            assertEquals("p-${count - 1}", PublicationLocator.fromJson(restored.annotations.last().locatorJson)!!.anchorId)
        }

        // Verify over-boundary export fails cleanly (never silently truncates).
        val overLimit = List(AnnotationExporter.MAX_EXPORT_ANNOTATIONS + 1) { i ->
            BookAnnotation(
                id = i.toLong() + 1L, bookId = "b", kind = AnnotationKind.HIGHLIGHT,
                colorHex = AnnotationColor.YELLOW.hex, noteText = "", quote = "q",
                spineIndex = 0, blockIndex = i, startOffset = 0, endOffset = 1,
            )
        }
        var exportFailed = false
        try {
            AnnotationExporter.toVersionedJson("Too Many", "Author", null, overLimit)
        } catch (_: IllegalArgumentException) {
            exportFailed = true
        }
        assertTrue("Expected over-limit annotation export to fail cleanly", exportFailed)

        // Verify over-boundary JSON import fails cleanly.
        val overJson = buildString {
            append("{\"schemaVersion\":1,\"book\":{\"title\":\"T\",\"author\":\"A\"},\"annotations\":[")
            repeat(AnnotationExporter.MAX_EXPORT_ANNOTATIONS + 1) { i ->
                if (i > 0) append(',')
                append("{\"quote\":\"q\"}")
            }
            append("]}")
        }
        var importFailed = false
        try {
            AnnotationExporter.fromVersionedJson(overJson, targetBookId = "b")
        } catch (_: IllegalArgumentException) {
            importFailed = true
        }
        assertTrue("Expected over-limit annotation import to fail cleanly", importFailed)

        // Verify default BoundedJson limit (20,000 values) remains intact for unrelated callers.
        val manyScalars = "{\"a\":[" + (1..20_001).joinToString(",") + "]}"
        var defaultBoundedFailed = false
        try {
            com.holos.reader.util.BoundedJson(manyScalars).read()
        } catch (_: IllegalArgumentException) {
            defaultBoundedFailed = true
        }
        assertTrue("Expected default BoundedJson 20,000 limit to stay intact", defaultBoundedFailed)
    }

    private fun assertValidationFails(block: () -> Unit) {
        try { block(); fail("Expected BackupValidationException") } catch (_: BackupValidationException) {}
    }
}
