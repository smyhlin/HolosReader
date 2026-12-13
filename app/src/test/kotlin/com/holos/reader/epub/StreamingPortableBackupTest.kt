package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class StreamingPortableBackupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Synthetic publication bytes generated on demand, without keeping source EPUBs in heap or on disk. */
    private class GeneratedPublication(val size: Int, private val marker: Byte) {
        fun open(): InputStream = object : InputStream() {
            private var remaining = size

            override fun read(): Int {
                if (remaining == 0) return -1
                remaining--
                return marker.toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (remaining == 0) return -1
                val count = minOf(remaining, len)
                b.fill(marker, off, off + count)
                remaining -= count
                return count
            }
        }

        fun sha256(): String {
            val md = MessageDigest.getInstance("SHA-256")
            val chunk = ByteArray(16 * 1024) { marker }
            var offset = 0
            while (offset < size) {
                val count = minOf(chunk.size, size - offset)
                md.update(chunk, 0, count)
                offset += count
            }
            return PortableLibraryBackup.digestToHex(md.digest())
        }
    }

    /** JVM fixture with real staging files; the codec's whole-file adapters are deliberately unavailable. */
    private class StreamingFileStore(
        private val root: File,
        private val stageDirectory: (String) -> File = { root },
    ) : LibraryBackupStore {
        val books = LinkedHashMap<String, BackupBookEntry>()
        val generated = HashMap<String, GeneratedPublication>()
        val files = HashMap<String, File>()

        override fun snapshotBooks(): List<BackupBookEntry> = books.values.toList()
        override fun snapshotBookmarks(): List<BackupBookmarkEntry> = emptyList()
        override fun snapshotAnnotations(): List<BackupAnnotationEntry> = emptyList()
        override fun snapshotReadingActivity(): List<BackupActivityEntry> = emptyList()
        override fun snapshotSafePreferences(): Map<String, Any> = emptyMap()
        override fun applySafePreferences(prefs: Map<String, Any>) = Unit

        override fun readPublicationBytes(bookId: String): ByteArray? =
            error("Use the publication stream for export")

        override fun openPublicationStream(bookId: String): InputStream? =
            generated[bookId]?.open() ?: files[bookId]?.inputStream()

        override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
            val originalBooks = LinkedHashMap(books)
            val originalFiles = HashMap(files)
            val created = ArrayList<File>()
            try {
                block(object : LibraryBackupTxn {
                    override fun clearAllData() {
                        books.clear()
                        files.clear()
                    }

                    override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? =
                        contentSha256?.let { sha ->
                            books.values.firstOrNull { it.contentSha256.equals(sha, ignoreCase = true) }
                        } ?: books[id]

                    override fun insertBook(entry: BackupBookEntry) { books[entry.id] = entry }
                    override fun updateBook(entry: BackupBookEntry) { books[entry.id] = entry }
                    override fun hasPublicationFile(bookId: String): Boolean = files[bookId]?.isFile == true

                    override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {
                        error("Use the publication stream for restore")
                    }

                    override fun installPublicationStream(
                        bookId: String,
                        fileName: String,
                        expectedSizeBytes: Long,
                        expectedSha256: String,
                        openStream: () -> InputStream,
                    ) {
                        val stage = File.createTempFile("restore-", ".stage", stageDirectory(bookId))
                        created.add(stage)
                        val md = MessageDigest.getInstance("SHA-256")
                        var written = 0L
                        val buf = ByteArray(64 * 1024)
                        openStream().use { input ->
                            stage.outputStream().use { out ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    written += n
                                    if (written > expectedSizeBytes) {
                                        throw IOException("Publication stream exceeded expected size for $bookId")
                                    }
                                    out.write(buf, 0, n)
                                    md.update(buf, 0, n)
                                }
                            }
                        }
                        val streamSha = PortableLibraryBackup.digestToHex(md.digest())
                        if (written != expectedSizeBytes || !streamSha.equals(expectedSha256, ignoreCase = true)) {
                            throw IOException("Publication stream verification failed for $bookId")
                        }
                        val dest = File(root, "${stage.nameWithoutExtension}.epub")
                        if (!stage.renameTo(dest)) throw IOException("Cannot install $bookId")
                        created.add(dest)
                        files[bookId] = dest
                        books[bookId]?.let { existing ->
                            books[bookId] = existing.copy(
                                fileName = dest.name,
                                contentSha256 = SqliteLibraryBackupStore.resolveInstalledContentSha256(
                                    existing.contentSha256,
                                    streamSha,
                                ),
                            )
                        }
                    }

                    override fun listBookmarksForBook(bookId: String): List<BackupBookmarkEntry> = emptyList()
                    override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) = Unit
                    override fun listUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation> = emptyList()
                    override fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation? = null
                    override fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity): Boolean = false
                    override fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?) {
                        error("Streaming publication fixtures have no annotations")
                    }

                    override fun updateAnnotation(ann: BookAnnotation) {
                        error("Streaming publication fixtures have no annotations")
                    }
                    override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) = Unit
                })
            } catch (e: Throwable) {
                books.clear()
                books.putAll(originalBooks)
                files.clear()
                files.putAll(originalFiles)
                created.forEach { it.delete() }
                throw e
            }
            val active = files.values.toSet()
            originalFiles.values.forEach { if (it !in active) it.delete() }
        }

        fun addBook(index: Int): String {
            val id = "book-$index"
            books[id] = BackupBookEntry(id, null, "Book $index", "Author $index", fileName = "$id.epub")
            return id
        }

        fun addGeneratedBook(index: Int, publication: GeneratedPublication) {
            generated[addBook(index)] = publication
        }

        fun seedLocalBook(): Pair<BackupBookEntry, File> {
            val file = File(root, "local.epub").apply { writeText("Existing publication") }
            val book = BackupBookEntry("local-id", sha256(file), "Local book", "Author", fileName = file.name)
            books[book.id] = book
            files[book.id] = file
            return book to file
        }
    }

    @Test
    fun r459_streamingExportPreviewAndRestoreRoundTripWithoutBufferingWholeEpubs() {
        val src = StreamingFileStore(tmp.newFolder())
        val expected = (1..6).associate { index ->
            val publication = GeneratedPublication(48 * 1024 * 1024 + index * 137, index.toByte())
            src.addGeneratedBook(index, publication)
            "book-$index" to (publication.size.toLong() to publication.sha256())
        }
        val archive = tmp.newFile("large.zip")
        val manifest = archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = true) }
        assertEquals(6, manifest.bookCount)
        assertEquals(expected, manifest.publications.mapValues { (_, ref) -> ref.sizeBytes to ref.sha256 })

        val preview = PortableLibraryBackup.inspectArchive(archive)
        assertEquals((1..6).map { "Book $it" }, preview.bookTitles)
        assertEquals(expected, preview.manifest.publications.mapValues { (_, ref) -> ref.sizeBytes to ref.sha256 })

        val dst = StreamingFileStore(tmp.newFolder())
        val (local, localFile) = dst.seedLocalBook()
        for (mode in listOf(RestoreMode.MERGE, RestoreMode.REPLACE)) {
            val report = PortableLibraryBackup.restoreArchive(dst, archive, mode)
            assertEquals(6, report.booksCreated)
            assertEquals(6, report.booksReattached)
            assertEquals(0, report.booksDetached)
            val expectedIds = if (mode == RestoreMode.MERGE) expected.keys + local.id else expected.keys
            assertEquals(expectedIds, dst.books.keys)
            assertEquals(expectedIds, dst.files.keys)
            assertEquals(mode == RestoreMode.MERGE, localFile.isFile)
            for ((id, info) in expected) {
                val restored = dst.files.getValue(id)
                assertEquals(id, info.first, restored.length())
                assertEquals(id, info.second, sha256(restored))
            }
        }
    }

    @Test
    fun r469_previewsAndRestoresFiveThousandIncludedEpubs() {
        val sourceDir = tmp.newFolder()
        val src = StreamingFileStore(sourceDir)
        val hashBuffer = ByteArray(64 * 1024)
        val expected = (1..5_000).associate { index ->
            val id = src.addBook(index)
            val publication = smallEpub(File(sourceDir, "$id.epub"), id)
            src.files[id] = publication
            id to (publication.length() to sha256(publication, hashBuffer))
        }

        val archive = tmp.newFile("included-epubs.zip")
        archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = true) }
        val preview = PortableLibraryBackup.inspectArchive(archive)
        assertEquals(5_000, preview.manifest.bookCount)
        assertEquals((1..5_000).map { "Book $it" }, preview.bookTitles)
        assertEquals(expected, preview.manifest.publications.mapValues { (_, ref) -> ref.sizeBytes to ref.sha256 })

        val dst = StreamingFileStore(tmp.newFolder())
        val report = PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.REPLACE)
        assertEquals(5_000, report.booksCreated)
        assertEquals(5_000, report.booksReattached)
        assertEquals(0, report.booksDetached)
        assertEquals(expected.keys, dst.books.keys)
        assertEquals(expected.keys, dst.files.keys)
        for ((id, info) in expected) {
            val restored = dst.files.getValue(id)
            assertEquals(id, info.first, restored.length())
            assertEquals(id, info.second, sha256(restored, hashBuffer))
        }
    }

    @Test
    fun r469_rejectsTooManyIncludedEpubsOnExportButAllowsMetadataOnly() {
        val src = StreamingFileStore(tmp.newFolder())
        val publication = smallEpub(tmp.newFile("source.epub"), "source")
        for (index in 1..10_001) {
            src.files[src.addBook(index)] = publication
        }

        val archive = tmp.newFile("over-limit-export.zip")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = true) }
        }
        assertTrue(failure.message.orEmpty().contains("at most 10000 EPUB files"))

        archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }
        val preview = PortableLibraryBackup.inspectArchive(archive)
        assertFalse(preview.manifest.includePublications)
        assertTrue(preview.manifest.publications.isEmpty())
        assertEquals(10_001, preview.bookTitles.size)
    }

    @Test
    fun r469_rejectsTooManyDeclaredPublicationsBeforeReplacingLibrary() {
        val epub = smallEpub(tmp.newFile("publication.epub"), "source").readBytes()
        val digest = PortableLibraryBackup.sha256Hex(epub)
        val books = (1..10_001).joinToString(",") { """{"id":"book-$it","fileName":"book-$it.epub"}""" }
        val payload = """{"schemaVersion":2,"books":[$books]}""".toByteArray()
        val refs = (1..10_001).joinToString(",") { index ->
            """"book-$index":{"entryName":"publications/book-$index.epub","sha256":"$digest","sizeBytes":${epub.size}}"""
        }
        val manifest = """
            {"schemaVersion":2,"format":"holos-library-backup","includePublications":true,
            "payloadSha256":"${PortableLibraryBackup.sha256Hex(payload)}","publicationFiles":{$refs}}
        """.trimIndent().toByteArray()
        val archive = tmp.newFile("over-limit-restore.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(PortableLibraryBackup.MANIFEST_ENTRY))
            zip.write(manifest)
            zip.putNextEntry(ZipEntry(PortableLibraryBackup.PAYLOAD_ENTRY))
            zip.write(payload)
            for (index in 1..10_001) {
                zip.putNextEntry(ZipEntry("publications/book-$index.epub"))
                zip.write(epub)
            }
        }

        val root = tmp.newFolder()
        val dst = StreamingFileStore(root)
        val (local, localFile) = dst.seedLocalBook()
        val previewError = assertThrows(BackupValidationException::class.java) {
            PortableLibraryBackup.inspectArchive(archive)
        }
        assertTrue(previewError.message.orEmpty().contains("at most 10000 EPUB files"))
        val restoreError = assertThrows(BackupValidationException::class.java) {
            PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.REPLACE)
        }
        assertTrue(restoreError.message.orEmpty().contains("at most 10000 EPUB files"))
        assertLocalLibraryIntact(root, dst, local, localFile)
    }

    @Test
    fun r459_mergeMatchesLegacySchemaV1PublicationHashWhenBookHashIsMissing() {
        val dst = StreamingFileStore(tmp.newFolder())
        val (local, localFile) = dst.seedLocalBook()
        val archive = legacyArchive(localFile, local.contentSha256!!.uppercase(Locale.US))

        val report = PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.MERGE)

        assertEquals(0, report.booksCreated)
        assertEquals(1, report.booksMerged)
        assertEquals(0, report.booksReattached)
        assertEquals(setOf(local.id), dst.books.keys)
        assertEquals(7, dst.books.getValue(local.id).lastBlockIndex)
        assertEquals(mapOf(local.id to localFile), dst.files)
        assertEquals(local.contentSha256, sha256(localFile))
    }

    @Test
    fun r459_metadataOnlyRoundTripLeavesBookDetached() {
        val src = StreamingFileStore(tmp.newFolder())
        src.addGeneratedBook(1, GeneratedPublication(128 * 1024, 1))
        val archive = tmp.newFile("metadata-only.zip")
        archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = false) }
        val preview = PortableLibraryBackup.inspectArchive(archive)
        assertFalse(preview.manifest.includePublications)
        assertTrue(preview.manifest.publications.isEmpty())
        assertEquals(listOf("Book 1"), preview.bookTitles)

        val dst = StreamingFileStore(tmp.newFolder())
        val report = PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.REPLACE)
        assertEquals(1, report.booksCreated)
        assertEquals(1, report.booksDetached)
        assertEquals(0, report.booksReattached)
        assertEquals("Book 1", dst.books.getValue("book-1").title)
        assertNull(dst.books.getValue("book-1").contentSha256)
        assertTrue(dst.files.isEmpty())
    }

    @Test
    fun r459_corruptedPublicationChecksumFailsBeforeMutatingLibrary() {
        val root = tmp.newFolder()
        val dst = StreamingFileStore(root)
        val (local, localFile) = dst.seedLocalBook()
        val sha = checkNotNull(local.contentSha256)
        val differentSha = (if (sha[0] == '0') "1" else "0") + sha.drop(1)
        for (invalidSha in listOf("not-a-sha256", differentSha)) {
            val archive = legacyArchive(localFile, invalidSha)
            val previewError = assertThrows(BackupValidationException::class.java) {
                PortableLibraryBackup.inspectArchive(archive)
            }
            assertTrue(previewError.message.orEmpty().contains("Publication checksum mismatch"))

            val restoreError = assertThrows(BackupValidationException::class.java) {
                PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.REPLACE)
            }
            assertTrue(restoreError.message.orEmpty().contains("Publication checksum mismatch"))
            assertLocalLibraryIntact(root, dst, local, localFile)
        }
    }

    @Test
    fun r459_cancelledDuringSecondStagePreservesExistingLibrary() {
        val archive = twoPublicationArchive()
        val root = tmp.newFolder()
        val dst = StreamingFileStore(root)
        val (local, localFile) = dst.seedLocalBook()
        var reachedPartialStage = false
        assertThrows(BackupCancelledException::class.java) {
            PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.REPLACE, isCancelled = {
                reachedPartialStage = dst.files.containsKey("book-1") &&
                    root.listFiles().orEmpty().any { it.extension == "stage" && it.length() > 0L }
                reachedPartialStage
            })
        }
        assertTrue("Cancelled after installing one publication and partially staging the next", reachedPartialStage)
        assertLocalLibraryIntact(root, dst, local, localFile)
    }

    @Test
    fun r459_storageFailureDuringSecondStageRollsBackFirstPublication() {
        val archive = twoPublicationArchive()
        val root = tmp.newFolder()
        val notADirectory = tmp.newFile("stage-obstruction")
        var firstPublication: File? = null
        val dst = StreamingFileStore(root) { id ->
            if (id == "book-2") {
                firstPublication = root.listFiles().orEmpty().single { it.extension == "epub" && it.name != "local.epub" }
                notADirectory
            } else root
        }
        val (local, localFile) = dst.seedLocalBook()

        assertThrows(IOException::class.java) {
            PortableLibraryBackup.restoreArchive(dst, archive, RestoreMode.REPLACE)
        }
        assertFalse(checkNotNull(firstPublication).exists())
        assertLocalLibraryIntact(root, dst, local, localFile)
    }

    private fun smallEpub(file: File, id: String): File {
        val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        // Use a DOS-representable timestamp so the EPUB mimetype has no ZIP extra field.
        val zipTime = 962_409_600_000L
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("mimetype").apply {
                time = zipTime
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = size
                crc = CRC32().apply { update(mime) }.value
            })
            zip.write(mime)
            val entries = mapOf(
                "META-INF/container.xml" to """
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                """.trimIndent(),
                "content.opf" to """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:holos:test:$id</dc:identifier>
                        <dc:title>Fixture $id</dc:title><dc:language>en</dc:language>
                        <meta property="dcterms:modified">2020-01-01T00:00:00Z</meta>
                      </metadata>
                      <manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml" properties="nav"/></manifest>
                      <spine><itemref idref="chapter"/></spine>
                    </package>
                """.trimIndent(),
                "chapter.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                      <head><title>Fixture</title></head>
                      <body>
                        <nav epub:type="toc"><ol><li><a href="chapter.xhtml#text">Chapter</a></li></ol></nav>
                        <p id="text">Synthetic publication.</p>
                      </body>
                    </html>
                """.trimIndent(),
            )
            for ((path, text) in entries) {
                zip.putNextEntry(ZipEntry(path).apply { time = zipTime })
                zip.write(text.toByteArray(Charsets.UTF_8))
            }
        }
        return file
    }

    private fun twoPublicationArchive(): File {
        val src = StreamingFileStore(tmp.newFolder())
        src.addGeneratedBook(1, GeneratedPublication(128 * 1024, 1))
        src.addGeneratedBook(2, GeneratedPublication(128 * 1024, 2))
        return tmp.newFile("two-publications.zip").also { archive ->
            archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = true) }
        }
    }

    private fun legacyArchive(publication: File, declaredSha256: String): File {
        val payload = """
            {"books":[{"id":"archived-id","title":"Archived Book","fileName":"archived.epub",
            "lastBlockIndex":7,"lastReadAtMs":2000}]}
        """.trimIndent().toByteArray()
        val manifest = """
            {"schemaVersion":1,"format":"holos-library-backup","includePublications":true,
            "payloadSha256":"${PortableLibraryBackup.sha256Hex(payload)}",
            "publicationFiles":{"archived-id":{"entryName":"publications/archived-id.epub","sha256":"$declaredSha256"}}}
        """.trimIndent().toByteArray()
        return tmp.newFile().also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("library.json"))
                zip.write(payload)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("publications/archived-id.epub"))
                publication.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    @Test
    fun restorePreservesLogicalTxtAndFb2ContentShaAcrossReplaceAndMerge() {
        val wrappedTxtEpub = tmp.newFile("wrapped-txt.epub").apply { writeBytes("PK\u0003\u0004wrapped-txt-epub".toByteArray()) }
        val wrappedFb2Epub = tmp.newFile("wrapped-fb2.epub").apply { writeBytes("PK\u0003\u0004wrapped-fb2-epub".toByteArray()) }
        val nativeEpub = tmp.newFile("native.epub").apply { writeBytes("PK\u0003\u0004native-epub".toByteArray()) }
        val wrappedTxtSha = sha256(wrappedTxtEpub)
        val wrappedFb2Sha = sha256(wrappedFb2Epub)
        val nativeEpubSha = sha256(nativeEpub)
        val logicalTxtSha = "1111111111111111111111111111111111111111111111111111111111111111"
        val logicalFb2Sha = "2222222222222222222222222222222222222222222222222222222222222222"

        // Direct unit check on the SQLite helper
        assertEquals(logicalTxtSha, SqliteLibraryBackupStore.resolveInstalledContentSha256(logicalTxtSha, wrappedTxtSha))
        assertEquals(wrappedTxtSha, SqliteLibraryBackupStore.resolveInstalledContentSha256(null, wrappedTxtSha))
        assertEquals(wrappedTxtSha, SqliteLibraryBackupStore.resolveInstalledContentSha256("   ", wrappedTxtSha))

        // 1. Export a library containing a converted TXT book, a converted FB2 book, and a native EPUB
        val src = StreamingFileStore(tmp.newFolder("src-r620"))
        src.books["txt-1"] = BackupBookEntry("txt-1", logicalTxtSha, "Converted TXT", "Author", fileName = "txt-1.epub")
        src.files["txt-1"] = wrappedTxtEpub
        src.books["fb2-1"] = BackupBookEntry("fb2-1", logicalFb2Sha, "Converted FB2", "Author", fileName = "fb2-1.epub")
        src.files["fb2-1"] = wrappedFb2Epub
        src.books["epub-1"] = BackupBookEntry("epub-1", nativeEpubSha, "Native EPUB", "Author", fileName = "epub-1.epub")
        src.files["epub-1"] = nativeEpub

        val archive = tmp.newFile("r620-backup.zip")
        archive.outputStream().use { PortableLibraryBackup.exportArchive(src, it, includePublications = true) }

        // 2. REPLACE restore must preserve logical TXT/FB2 digests (not overwrite with wrapped EPUB SHAs)
        val dstReplace = StreamingFileStore(tmp.newFolder("dst-replace-r620"))
        PortableLibraryBackup.restoreArchive(dstReplace, archive, RestoreMode.REPLACE)
        assertEquals(logicalTxtSha, dstReplace.books["txt-1"]?.contentSha256)
        assertEquals(logicalFb2Sha, dstReplace.books["fb2-1"]?.contentSha256)
        assertEquals(nativeEpubSha, dstReplace.books["epub-1"]?.contentSha256)
        assertEquals(wrappedTxtSha, sha256(dstReplace.files.getValue("txt-1")))
        assertEquals(wrappedFb2Sha, sha256(dstReplace.files.getValue("fb2-1")))

        // Re-merging the same archive must match existing logical digests without creating duplicates
        val repeatMerge = PortableLibraryBackup.restoreArchive(dstReplace, archive, RestoreMode.MERGE)
        assertEquals(0, repeatMerge.booksCreated)
        assertEquals(3, repeatMerge.booksMerged)
        assertEquals(logicalTxtSha, dstReplace.books["txt-1"]?.contentSha256)

        // 3. MERGE into a detached FB2 book reattaches the wrapped EPUB while preserving logicalFb2Sha
        val dstDetached = StreamingFileStore(tmp.newFolder("dst-detached-r620"))
        dstDetached.books["local-fb2"] = BackupBookEntry("local-fb2", logicalFb2Sha, "Converted FB2", "Author", fileName = "")
        val mergeReport = PortableLibraryBackup.restoreArchive(dstDetached, archive, RestoreMode.MERGE)
        assertEquals(1, mergeReport.booksMerged)
        assertEquals(3, mergeReport.booksReattached)
        assertEquals(logicalFb2Sha, dstDetached.books["local-fb2"]?.contentSha256)
        assertEquals(wrappedFb2Sha, sha256(dstDetached.files.getValue("local-fb2")))

        // 4. Legacy archive omitting contentSha256 still falls back to installed publication SHA-256
        val legacyArchive = legacyArchive(nativeEpub, nativeEpubSha)
        val dstLegacy = StreamingFileStore(tmp.newFolder("dst-legacy-r620"))
        PortableLibraryBackup.restoreArchive(dstLegacy, legacyArchive, RestoreMode.REPLACE)
        assertEquals(nativeEpubSha, dstLegacy.books["archived-id"]?.contentSha256)

        // 5. Corrupted publication member still fails verification and rolls back cleanly
        val corruptedArchive = tmp.newFile("r620-corrupt.zip")
        ZipOutputStream(corruptedArchive.outputStream()).use { zos ->
            java.util.zip.ZipFile(archive).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    zos.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "publications/txt-1.epub") {
                        val tampered = wrappedTxtEpub.readBytes().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
                        zos.write(tampered)
                    } else {
                        zf.getInputStream(entry).use { it.copyTo(zos) }
                    }
                    zos.closeEntry()
                }
            }
        }
        val rollbackRoot = tmp.newFolder("dst-rollback-r620")
        val dstRollback = StreamingFileStore(rollbackRoot)
        val localFile = File(rollbackRoot, "existing.epub").apply { writeBytes("local-only".toByteArray()) }
        val localEntry = BackupBookEntry("local-1", sha256(localFile), "Local", "Author", fileName = localFile.name)
        dstRollback.books["local-1"] = localEntry
        dstRollback.files["local-1"] = localFile
        try {
            PortableLibraryBackup.restoreArchive(dstRollback, corruptedArchive, RestoreMode.REPLACE)
            org.junit.Assert.fail("Corrupted publication member should fail verification")
        } catch (_: Exception) {
            // expected
        }
        assertLocalLibraryIntact(rollbackRoot, dstRollback, localEntry, localFile)
    }

    @Test
    fun pendingBackupExportStatePreservesChoiceAcrossRecreationAndRequiresRetryWhenLost() {
        // 1. Checked request survives simulated save/restore across Activity recreation
        val originalChecked = PendingBackupExportState()
        originalChecked.start(includePublications = true)
        val savedChecked = originalChecked.includePublications
        assertEquals(true, savedChecked)

        val recreatedChecked = PendingBackupExportState(savedChecked)
        val checkedResult = recreatedChecked.consumeOnResult(resultOk = true)
        assertEquals(PendingBackupExportState.Result.Proceed(true), checkedResult)
        // Consumed once: subsequent result without a new start requires explicit retry
        assertEquals(PendingBackupExportState.Result.LostRequiresRetry, recreatedChecked.consumeOnResult(resultOk = true))

        // 2. Unchecked request stays metadata-only through recreation
        val originalUnchecked = PendingBackupExportState()
        originalUnchecked.start(includePublications = false)
        val recreatedUnchecked = PendingBackupExportState(originalUnchecked.includePublications)
        assertEquals(PendingBackupExportState.Result.Proceed(false), recreatedUnchecked.consumeOnResult(resultOk = true))

        // 3. Cancelling a checked request clears it and cannot leak into a later unchecked export
        val cancelledChecked = PendingBackupExportState()
        cancelledChecked.start(includePublications = true)
        assertEquals(PendingBackupExportState.Result.Cancelled, cancelledChecked.consumeOnResult(resultOk = false))
        assertEquals(null, cancelledChecked.includePublications)
        assertEquals(PendingBackupExportState.Result.LostRequiresRetry, cancelledChecked.consumeOnResult(resultOk = true))
        cancelledChecked.start(includePublications = false)
        assertEquals(PendingBackupExportState.Result.Proceed(false), cancelledChecked.consumeOnResult(resultOk = true))

        // 4. Lost session (fresh Activity with no saved pending flag) requires explicit retry, not silent false
        val lostState = PendingBackupExportState()
        assertEquals(PendingBackupExportState.Result.LostRequiresRetry, lostState.consumeOnResult(resultOk = true))

        // 5. Summary reports actual embedded EPUB count in both EN and UK
        assertEquals(
            "Backup saved: 2 books (1 EPUBs), 3 annotations",
            PendingBackupExportState.formatExportSummary(bookCount = 2, epubCount = 1, annotationCount = 3, english = true),
        )
        assertEquals(
            "Збережено: 2 книг (EPUB: 1), 3 нотаток",
            PendingBackupExportState.formatExportSummary(bookCount = 2, epubCount = 1, annotationCount = 3, english = false),
        )
    }

    private fun assertLocalLibraryIntact(root: File, dst: StreamingFileStore, local: BackupBookEntry, localFile: File) {
        assertEquals(mapOf(local.id to local), dst.books)
        assertEquals(mapOf(local.id to localFile), dst.files)
        assertEquals(setOf(localFile), root.listFiles().orEmpty().toSet())
        assertEquals(local.contentSha256, sha256(localFile))
    }

    private companion object {
        fun sha256(file: File, chunk: ByteArray = ByteArray(64 * 1024)): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    md.update(chunk, 0, count)
                }
            }
            return PortableLibraryBackup.digestToHex(md.digest())
        }
    }
}
