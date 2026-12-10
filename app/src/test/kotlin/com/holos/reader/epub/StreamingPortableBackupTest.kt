package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class StreamingPortableBackupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * File-backed backup store that forbids calling legacy whole-file ByteArray methods
     * so tests prove export & restore stream EPUBs with a bounded buffer (#459).
     */
    private class StrictStreamingFileStore(private val rootDir: File) : LibraryBackupStore {
        val books = LinkedHashMap<String, BackupBookEntry>()
        val pubFiles = LinkedHashMap<String, File>()
        var streamReads = 0
        var streamInstalls = 0

        override fun snapshotBooks(): List<BackupBookEntry> = books.values.toList()
        override fun snapshotBookmarks(): List<BackupBookmarkEntry> = emptyList()
        override fun snapshotAnnotations(): List<BackupAnnotationEntry> = emptyList()
        override fun snapshotReadingActivity(): List<BackupActivityEntry> = emptyList()
        override fun snapshotSafePreferences(): Map<String, Any> = emptyMap()

        override fun readPublicationBytes(bookId: String): ByteArray? {
            throw AssertionError("Export must use openPublicationStream(), not readPublicationBytes()")
        }

        override fun openPublicationStream(bookId: String): InputStream? {
            val file = pubFiles[bookId] ?: return null
            if (!file.exists() || file.length() <= 0L) return null
            streamReads++
            return file.inputStream()
        }

        override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
            val snapBooks = LinkedHashMap(books)
            val snapFiles = LinkedHashMap(pubFiles)
            val created = ArrayList<File>()
            try {
                block(object : LibraryBackupTxn {
                    override fun clearAllData() {
                        books.clear()
                        pubFiles.clear()
                    }
                    override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? {
                        if (!contentSha256.isNullOrBlank()) {
                            books.values.firstOrNull { it.contentSha256.equals(contentSha256, ignoreCase = true) }?.let { return it }
                        }
                        return books[id]
                    }
                    override fun insertBook(entry: BackupBookEntry) { books[entry.id] = entry }
                    override fun updateBook(entry: BackupBookEntry) { books[entry.id] = entry }
                    override fun hasPublicationFile(bookId: String): Boolean = pubFiles[bookId]?.let { it.exists() && it.length() > 0L } == true
                    override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {
                        throw AssertionError("Restore must use installPublicationStream(), not installPublicationBytes()")
                    }
                    override fun installPublicationStream(
                        bookId: String,
                        fileName: String,
                        expectedSizeBytes: Long,
                        expectedSha256: String,
                        openStream: () -> InputStream,
                    ) {
                        streamInstalls++
                        val outFile = File(rootDir, "restored-$bookId-${System.nanoTime()}.epub")
                        created.add(outFile)
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(64 * 1024)
                        var written = 0L
                        openStream().use { input ->
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n > 0) {
                                        fos.write(buf, 0, n)
                                        md.update(buf, 0, n)
                                        written += n
                                    }
                                }
                            }
                        }
                        assertEquals(expectedSizeBytes, written)
                        assertEquals(expectedSha256, PortableLibraryBackup.digestToHex(md.digest()))
                        pubFiles[bookId] = outFile
                    }
                    override fun listBookmarksForBook(bookId: String): List<BackupBookmarkEntry> = emptyList()
                    override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) = Unit
                    override fun listAnnotationsForBook(bookId: String): List<BookAnnotation> = emptyList()
                    override fun insertAnnotation(ann: BookAnnotation): Long = 1L
                    override fun updateAnnotation(id: Long, colorHex: String, noteText: String, updatedAtMs: Long) = Unit
                    override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) = Unit
                })
            } catch (t: Throwable) {
                books.clear(); books.putAll(snapBooks)
                pubFiles.clear(); pubFiles.putAll(snapFiles)
                created.forEach { it.delete() }
                throw t
            }
        }

        override fun applySafePreferences(prefs: Map<String, Any>) = Unit
    }

    private fun writeSyntheticEpub(file: File, sizeBytes: Int, seedByte: Byte): String {
        val md = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(64 * 1024) { idx -> ((seedByte.toInt() + idx) and 0xFF).toByte() }
        var remaining = sizeBytes
        FileOutputStream(file).use { fos ->
            while (remaining > 0) {
                val n = minOf(remaining, chunk.size)
                fos.write(chunk, 0, n)
                md.update(chunk, 0, n)
                remaining -= n
            }
        }
        return PortableLibraryBackup.digestToHex(md.digest())
    }

    @Test
    fun r459_streamingExportPreviewAndRestoreRoundTripWithoutBufferingWholeEpubs() {
        val srcDir = tmp.newFolder("src")
        val dstDir = tmp.newFolder("dst")
        val srcStore = StrictStreamingFileStore(srcDir)

        val expectedShas = HashMap<String, String>()
        for (i in 1..4) {
            val id = "book-$i"
            val f = File(srcDir, "$id.epub")
            val sha = writeSyntheticEpub(f, 512 * 1024 + i * 137, i.toByte())
            expectedShas[id] = sha
            srcStore.books[id] = BackupBookEntry(
                id = id, contentSha256 = sha, title = "Book $i", author = "Author $i", fileName = "$id.epub",
            )
            srcStore.pubFiles[id] = f
        }

        val archive = File(tmp.root, "backup.zip")
        val manifest = FileOutputStream(archive).use { fos ->
            PortableLibraryBackup.exportArchive(srcStore, fos, includePublications = true)
        }
        assertEquals(4, srcStore.streamReads)
        assertEquals(4, manifest.publications.size)
        for ((id, sha) in expectedShas) {
            assertEquals(sha, manifest.publications[id]?.sha256)
        }

        val preview = PortableLibraryBackup.inspectArchive(archive)
        assertEquals(4, preview.manifest.publications.size)

        // Merge restore
        val dstStore = StrictStreamingFileStore(dstDir)
        val mergeReport = PortableLibraryBackup.restoreArchive(dstStore, archive, RestoreMode.MERGE)
        assertEquals(4, mergeReport.booksCreated)
        assertEquals(4, mergeReport.booksReattached)
        assertEquals(4, dstStore.streamInstalls)
        for ((id, sha) in expectedShas) {
            val restored = dstStore.pubFiles[id]!!
            assertEquals(sha, PortableLibraryBackup.sha256Hex(restored.readBytes()))
        }

        // Replace restore
        val replaceReport = PortableLibraryBackup.restoreArchive(dstStore, archive, RestoreMode.REPLACE)
        assertEquals(4, replaceReport.booksCreated)
        assertEquals(4, replaceReport.booksReattached)
        assertEquals(8, dstStore.streamInstalls)
    }

    @Test
    fun r459_corruptedPublicationChecksumFailsBeforeMutatingLibrary() {
        val srcDir = tmp.newFolder("src_corrupt")
        val dstDir = tmp.newFolder("dst_corrupt")
        val srcStore = StrictStreamingFileStore(srcDir)
        val f = File(srcDir, "b1.epub")
        val sha = writeSyntheticEpub(f, 128 * 1024, 7)
        srcStore.books["b1"] = BackupBookEntry(id = "b1", contentSha256 = sha, title = "B1", author = "A1", fileName = "b1.epub")
        srcStore.pubFiles["b1"] = f

        val goodZip = File(tmp.root, "good.zip")
        FileOutputStream(goodZip).use { PortableLibraryBackup.exportArchive(srcStore, it, includePublications = true) }

        // Tamper 1 byte inside publications/b1.epub while keeping manifest.json unchanged
        val badZip = File(tmp.root, "bad.zip")
        ZipFile(goodZip).use { zf ->
            ZipOutputStream(FileOutputStream(badZip)).use { zos ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    val bytes = zf.getInputStream(e).use { it.readBytes() }
                    if (e.name == "publications/b1.epub") {
                        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
                    }
                    zos.putNextEntry(ZipEntry(e.name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        }

        val dstStore = StrictStreamingFileStore(dstDir)
        dstStore.books["existing"] = BackupBookEntry(id = "existing", contentSha256 = null, title = "Keep Me", author = "A", fileName = "keep.epub")
        try {
            PortableLibraryBackup.restoreArchive(dstStore, badZip, RestoreMode.REPLACE)
            fail("Expected BackupValidationException")
        } catch (e: BackupValidationException) {
            assertTrue(e.message!!.contains("checksum", ignoreCase = true))
        }
        assertTrue(dstStore.books.containsKey("existing"))
        assertEquals(0, dstStore.streamInstalls)
    }

    @Test
    fun r459_cancelledRestorePreservesExistingLibrary() {
        val srcDir = tmp.newFolder("src_cancel")
        val dstDir = tmp.newFolder("dst_cancel")
        val srcStore = StrictStreamingFileStore(srcDir)
        val f = File(srcDir, "b1.epub")
        val sha = writeSyntheticEpub(f, 128 * 1024, 9)
        srcStore.books["b1"] = BackupBookEntry(id = "b1", contentSha256 = sha, title = "B1", author = "A1", fileName = "b1.epub")
        srcStore.pubFiles["b1"] = f

        val archive = File(tmp.root, "cancel.zip")
        FileOutputStream(archive).use { PortableLibraryBackup.exportArchive(srcStore, it, includePublications = true) }

        val dstStore = StrictStreamingFileStore(dstDir)
        dstStore.books["keep"] = BackupBookEntry(id = "keep", contentSha256 = null, title = "Keep", author = "A", fileName = "k.epub")
        val cancelled = AtomicBoolean(true)
        try {
            PortableLibraryBackup.restoreArchive(dstStore, archive, RestoreMode.REPLACE, isCancelled = { cancelled.get() })
            fail("Expected BackupCancelledException")
        } catch (_: BackupCancelledException) {
            // expected
        }
        assertTrue(dstStore.books.containsKey("keep"))
        assertFalse(dstStore.books.containsKey("b1"))
    }
}
