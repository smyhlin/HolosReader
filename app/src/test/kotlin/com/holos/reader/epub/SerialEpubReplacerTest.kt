package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SerialEpubReplacerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeValidEpub(target: File, bodyText: String): String {
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write("<container version='1.0'/>".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write("<package version='3.0'/>".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/chapter.xhtml"))
            zos.write("<html xmlns='http://www.w3.org/1999/xhtml'><body><p>$bodyText</p></body></html>".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return SerialEpubReplacer.computeSha256(target)
    }

    @Test
    fun r637AtomicReplaceSucceedsUpdatesPointerAndRemovesOldFileOnlyAfterCommit() {
        val booksDir = tmp.newFolder("books")
        val bookId = "book-1"
        val oldName = "$bookId.epub"
        val oldFile = File(booksDir, oldName)
        val oldSha = writeValidEpub(oldFile, "Chapter revision A")

        val staged = File.createTempFile("serial-replace-", ".part", booksDir)
        val newSha = writeValidEpub(staged, "Chapter revision B")

        var dbFileName = oldName
        var sawOldFileDuringTx = false
        var sawRecoveryDuringTx = false
        val outcome = SerialEpubReplacer.replaceAtomically(
            booksDir = booksDir,
            bookId = bookId,
            oldFileName = oldName,
            oldSha256 = oldSha,
            stagedFile = staged,
            newSha256 = newSha,
            commitDbUpdate = { newFileName ->
                // Before DB commit, the old EPUB and recovery record must both still be intact.
                sawOldFileDuringTx = oldFile.isFile && SerialEpubReplacer.computeSha256(oldFile) == oldSha
                sawRecoveryDuringTx = SerialEpubReplacer.recoveryFile(booksDir, bookId).isFile
                dbFileName = newFileName
            },
            readCurrentDbFileName = { dbFileName },
        )

        assertTrue(sawOldFileDuringTx)
        assertTrue(sawRecoveryDuringTx)
        assertNotEquals(oldName, outcome.newFileName)
        assertEquals(outcome.newFileName, dbFileName)
        assertFalse(oldFile.isFile)
        assertFalse(SerialEpubReplacer.recoveryFile(booksDir, bookId).isFile)
        val committedFile = File(booksDir, outcome.newFileName)
        assertTrue(committedFile.isFile)
        assertEquals(newSha, SerialEpubReplacer.computeSha256(committedFile))
    }

    @Test
    fun r637DbOrCommitFailurePreservesPriorEpubAndAllowsCleanRetry() {
        val booksDir = tmp.newFolder("books-rollback")
        val bookId = "book-rollback"
        val oldName = "$bookId.epub"
        val oldFile = File(booksDir, oldName)
        val oldSha = writeValidEpub(oldFile, "Original good chapter")
        var dbFileName = oldName

        // Simulate failure during books/toc update or endTransaction commit.
        val staged1 = File.createTempFile("serial-replace-", ".part", booksDir)
        val newSha = writeValidEpub(staged1, "Revised chapter B")
        try {
            SerialEpubReplacer.replaceAtomically(
                booksDir = booksDir,
                bookId = bookId,
                oldFileName = oldName,
                oldSha256 = oldSha,
                stagedFile = staged1,
                newSha256 = newSha,
                commitDbUpdate = { _ ->
                    throw IllegalStateException("Simulated SQLite commit failure")
                },
                readCurrentDbFileName = { dbFileName },
            )
            fail("Expected commit failure")
        } catch (_: IllegalStateException) {
            // Expected
        }

        // Old EPUB and DB pointer are completely intact; staged file and recovery record cleaned up.
        assertEquals(oldName, dbFileName)
        assertTrue(oldFile.isFile)
        assertEquals(oldSha, SerialEpubReplacer.computeSha256(oldFile))
        assertFalse(SerialEpubReplacer.recoveryFile(booksDir, bookId).isFile)
        assertEquals(listOf(oldName), booksDir.list()?.toList())

        // Subsequent retry succeeds cleanly.
        val staged2 = File.createTempFile("serial-replace-", ".part", booksDir)
        writeValidEpub(staged2, "Revised chapter B")
        val outcome = SerialEpubReplacer.replaceAtomically(
            booksDir = booksDir,
            bookId = bookId,
            oldFileName = oldName,
            oldSha256 = oldSha,
            stagedFile = staged2,
            newSha256 = newSha,
            commitDbUpdate = { newName -> dbFileName = newName },
            readCurrentDbFileName = { dbFileName },
        )
        assertEquals(outcome.newFileName, dbFileName)
        assertEquals(listOf(outcome.newFileName), booksDir.list()?.toList())
        assertEquals(newSha, SerialEpubReplacer.computeSha256(File(booksDir, outcome.newFileName)))
    }

    @Test
    fun r637RestartRecoveryHandlesCrashBeforeAndAfterCommitWithoutDeletingLastGoodCopy() {
        val booksDir = tmp.newFolder("books-recovery")
        val bookId = "book-crash"
        val oldName = "$bookId.epub"
        val oldFile = File(booksDir, oldName)
        val oldSha = writeValidEpub(oldFile, "Version 1")

        // 1. Simulate crash before DB commit (DB unreadable during failure so both files + recovery remain).
        val staged = File.createTempFile("serial-replace-", ".part", booksDir)
        val newSha = writeValidEpub(staged, "Version 2")
        var dbFileName = oldName
        var dbAvailable = false
        try {
            SerialEpubReplacer.replaceAtomically(
                booksDir = booksDir,
                bookId = bookId,
                oldFileName = oldName,
                oldSha256 = oldSha,
                stagedFile = staged,
                newSha256 = newSha,
                commitDbUpdate = { _ -> throw RuntimeException("Simulated process death before commit") },
                readCurrentDbFileName = {
                    if (!dbAvailable) throw RuntimeException("DB closed")
                    dbFileName
                },
            )
            fail("Expected failure")
        } catch (_: RuntimeException) {
            // Expected
        }
        val recFile = SerialEpubReplacer.recoveryFile(booksDir, bookId)
        assertTrue(recFile.isFile)
        val rec = SerialEpubReplacer.readRecoveryRecord(recFile)!!
        val newFile = File(booksDir, rec.newFileName)
        assertTrue(oldFile.isFile)
        assertTrue(newFile.isFile)

        // Restart recovery with DB still pointing to oldName removes orphaned newFile & recovery record.
        dbAvailable = true
        SerialEpubReplacer.recoverPendingReplaces(booksDir) { dbFileName }
        assertTrue(oldFile.isFile)
        assertFalse(newFile.isFile)
        assertFalse(recFile.isFile)

        // 2. Simulate crash AFTER DB commit but before post-commit cleanup.
        val stagedPost = File.createTempFile("serial-replace-", ".part", booksDir)
        val newShaPost = writeValidEpub(stagedPost, "Version 3")
        dbAvailable = false
        try {
            SerialEpubReplacer.replaceAtomically(
                booksDir = booksDir,
                bookId = bookId,
                oldFileName = oldName,
                oldSha256 = oldSha,
                stagedFile = stagedPost,
                newSha256 = newShaPost,
                commitDbUpdate = { newName ->
                    dbFileName = newName
                    throw RuntimeException("Simulated crash right after commit")
                },
                readCurrentDbFileName = {
                    if (!dbAvailable) throw RuntimeException("DB closed")
                    dbFileName
                },
            )
            fail("Expected failure")
        } catch (_: RuntimeException) {
            // Expected
        }
        assertTrue(recFile.isFile)
        val postRec = SerialEpubReplacer.readRecoveryRecord(recFile)!!
        val postNewFile = File(booksDir, postRec.newFileName)
        assertTrue(oldFile.isFile)
        assertTrue(postNewFile.isFile)

        // Restart recovery sees DB committed to postRec.newFileName -> deletes oldFile, keeps postNewFile.
        dbAvailable = true
        SerialEpubReplacer.recoverPendingReplaces(booksDir) { dbFileName }
        assertFalse(oldFile.isFile)
        assertTrue(postNewFile.isFile)
        assertFalse(recFile.isFile)

        // 3. Never delete the last usable copy: if DB points to old file but old file is missing, keep newFile.
        val oldMissingBook = "book-last-copy"
        val missingOldName = "$oldMissingBook.epub"
        val missingOldFile = File(booksDir, missingOldName)
        val missingOldSha = writeValidEpub(missingOldFile, "Old copy")
        val stagedLast = File.createTempFile("serial-replace-", ".part", booksDir)
        val lastNewSha = writeValidEpub(stagedLast, "Only surviving copy")
        var lastDbName = missingOldName
        var lastDbReadable = false
        try {
            SerialEpubReplacer.replaceAtomically(
                booksDir = booksDir,
                bookId = oldMissingBook,
                oldFileName = missingOldName,
                oldSha256 = missingOldSha,
                stagedFile = stagedLast,
                newSha256 = lastNewSha,
                commitDbUpdate = { _ -> throw RuntimeException("Crash") },
                readCurrentDbFileName = {
                    if (!lastDbReadable) throw RuntimeException("DB closed")
                    lastDbName
                },
            )
            fail("Expected failure")
        } catch (_: RuntimeException) {
            // Expected
        }
        val lastRecFile = SerialEpubReplacer.recoveryFile(booksDir, oldMissingBook)
        val lastRec = SerialEpubReplacer.readRecoveryRecord(lastRecFile)!!
        val lastNewFile = File(booksDir, lastRec.newFileName)
        assertTrue(missingOldFile.delete()) // Old copy externally lost!
        lastDbReadable = true
        SerialEpubReplacer.recoverPendingReplaces(booksDir) { lastDbName }
        // Must NOT delete lastNewFile since oldFile is gone.
        assertTrue(lastNewFile.isFile)
        assertTrue(lastRecFile.isFile)
    }

    @Test
    fun r637InvalidStagedEpubRejectedBeforeTouchingDbOrPriorFile() {
        val booksDir = tmp.newFolder("books-invalid")
        val bookId = "book-invalid"
        val oldName = "$bookId.epub"
        val oldFile = File(booksDir, oldName)
        val oldSha = writeValidEpub(oldFile, "Safe original")

        val corrupt = File.createTempFile("serial-replace-", ".part", booksDir)
        corrupt.writeText("not-a-zip-file")
        val corruptSha = SerialEpubReplacer.computeSha256(corrupt)
        var dbCalled = false

        try {
            SerialEpubReplacer.replaceAtomically(
                booksDir = booksDir,
                bookId = bookId,
                oldFileName = oldName,
                oldSha256 = oldSha,
                stagedFile = corrupt,
                newSha256 = corruptSha,
                commitDbUpdate = { dbCalled = true },
                readCurrentDbFileName = { oldName },
            )
            fail("Expected validation failure")
        } catch (_: Exception) {
            // Expected
        }

        assertFalse(dbCalled)
        assertTrue(oldFile.isFile)
        assertEquals(oldSha, SerialEpubReplacer.computeSha256(oldFile))
        assertFalse(SerialEpubReplacer.recoveryFile(booksDir, bookId).isFile)
    }
}
