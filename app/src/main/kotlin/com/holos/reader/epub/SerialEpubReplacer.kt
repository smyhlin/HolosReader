package com.holos.reader.epub

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Atomic, crash-safe EPUB replacement for serial chapter revisions (#637).
 *
 * Strategy:
 * 1. Validate the staged EPUB on the same volume (`booksDir`) before touching any DB or live file.
 * 2. Move the staged EPUB to a distinct immutable filename on `booksDir` so the prior EPUB is
 *    never overwritten before the SQLite transaction commits.
 * 3. Persist an atomic `.serial-replace-<bookId>.recovery` record before starting the DB update.
 * 4. Commit the DB update (`books.file_name`, `title`, hashes, and `toc`) transactionally.
 * 5. Only after the transaction commits and the new file is verified do we remove the old file
 *    and recovery record.
 * 6. On failure or restart, recovery inspects the authoritative DB `file_name` and never deletes
 *    the last usable copy on disk.
 */
internal object SerialEpubReplacer {
    internal const val RECOVERY_PREFIX = ".serial-replace-"
    internal const val RECOVERY_SUFFIX = ".recovery"
    internal const val RECOVERY_TMP_SUFFIX = ".recovery.tmp"

    internal data class RecoveryRecord(
        val bookId: String,
        val oldFileName: String,
        val oldSha256: String,
        val hadOldFile: Boolean,
        val newFileName: String,
        val newSha256: String,
    )

    internal data class ReplaceOutcome(
        val newFileName: String,
        val newSha256: String,
    )

    internal fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    internal fun validateStagedEpub(file: File, expectedSha256: String) {
        check(file.isFile && file.length() > 0L) { "Staged chapter EPUB is missing or empty" }
        val actualSha = computeSha256(file)
        check(actualSha == expectedSha256) { "Staged chapter EPUB checksum mismatch" }
        ZipFile(file).use { zip ->
            val container = zip.getEntry("META-INF/container.xml")
            check(container != null && !container.isDirectory) {
                "Staged chapter EPUB is missing META-INF/container.xml"
            }
            var hasContent = false
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.endsWith(".opf", ignoreCase = true) || name.endsWith(".xhtml", ignoreCase = true)) {
                    hasContent = true
                    break
                }
            }
            check(hasContent) { "Staged chapter EPUB has no OPF or XHTML content" }
        }
    }

    internal fun recoveryFile(booksDir: File, bookId: String): File {
        val safeId = bookId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(booksDir, "$RECOVERY_PREFIX$safeId$RECOVERY_SUFFIX")
    }

    private fun allocateNewFileName(
        booksDir: File,
        bookId: String,
        newSha256: String,
        oldFileName: String,
    ): String {
        val safeId = bookId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val shortHash = newSha256.take(12)
        repeat(16) {
            val nonce = UUID.randomUUID().toString().replace("-", "").take(6)
            val candidate = "${safeId}_${shortHash}_${nonce}.epub"
            if (candidate != oldFileName && !File(booksDir, candidate).exists()) {
                return candidate
            }
        }
        return "${safeId}_${System.nanoTime()}.epub"
    }

    private fun writeRecoveryRecord(booksDir: File, record: RecoveryRecord): File {
        val target = recoveryFile(booksDir, record.bookId)
        val tmp = File(booksDir, "${target.name}.tmp")
        val props = Properties().apply {
            setProperty("bookId", record.bookId)
            setProperty("oldFileName", record.oldFileName)
            setProperty("oldSha256", record.oldSha256)
            setProperty("hadOldFile", record.hadOldFile.toString())
            setProperty("newFileName", record.newFileName)
            setProperty("newSha256", record.newSha256)
        }
        FileOutputStream(tmp).use { out ->
            props.store(out, "HolosReader serial EPUB replace recovery")
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    internal fun readRecoveryRecord(file: File): RecoveryRecord? {
        if (!file.isFile) return null
        return runCatching {
            val props = Properties()
            FileInputStream(file).use { props.load(it) }
            val bookId = props.getProperty("bookId")?.trim().orEmpty()
            val oldFileName = props.getProperty("oldFileName")?.trim().orEmpty()
            val oldSha256 = props.getProperty("oldSha256")?.trim().orEmpty()
            val hadOldFile = props.getProperty("hadOldFile")?.trim()?.toBoolean() ?: false
            val newFileName = props.getProperty("newFileName")?.trim().orEmpty()
            val newSha256 = props.getProperty("newSha256")?.trim().orEmpty()
            if (bookId.isBlank() || oldFileName.isBlank() || newFileName.isBlank() || newSha256.isBlank()) {
                null
            } else {
                RecoveryRecord(
                    bookId = bookId,
                    oldFileName = oldFileName,
                    oldSha256 = oldSha256,
                    hadOldFile = hadOldFile,
                    newFileName = newFileName,
                    newSha256 = newSha256,
                )
            }
        }.getOrNull()
    }

    private fun isFileUsable(file: File, expectedSha256: String): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        if (expectedSha256.isBlank()) return true
        return runCatching { computeSha256(file) == expectedSha256 }.getOrDefault(false)
    }

    /**
     * Atomically replaces a chapter EPUB on `booksDir`.
     *
     * @param booksDir Target directory on the same volume as existing books.
     * @param bookId Stable book ID.
     * @param oldFileName Current `books.file_name`.
     * @param oldSha256 Current `books.content_sha256` (may be blank for legacy rows).
     * @param stagedFile Validated temporary EPUB file created on `booksDir`.
     * @param newSha256 SHA-256 of `stagedFile`.
     * @param checkCancelled Optional cancellation hook invoked before irreversible steps.
     * @param commitDbUpdate Runs the SQLite transaction updating `books` (including `file_name`) and `toc`.
     *   Must throw on rollback/failure and return normally ONLY after `endTransaction()` commits.
     * @param readCurrentDbFileName Reads the committed `books.file_name` for `bookId` (used on error/recovery).
     */
    internal fun replaceAtomically(
        booksDir: File,
        bookId: String,
        oldFileName: String,
        oldSha256: String,
        stagedFile: File,
        newSha256: String,
        checkCancelled: () -> Unit = {},
        commitDbUpdate: (newFileName: String) -> Unit,
        readCurrentDbFileName: (bookId: String) -> String?,
    ): ReplaceOutcome {
        checkCancelled()
        validateStagedEpub(stagedFile, newSha256)

        val oldFile = File(booksDir, oldFileName)
        val hadOldFile = oldFile.isFile
        val effectiveOldSha = when {
            oldSha256.isNotBlank() -> oldSha256
            hadOldFile -> runCatching { computeSha256(oldFile) }.getOrDefault("")
            else -> ""
        }

        val newFileName = allocateNewFileName(booksDir, bookId, newSha256, oldFileName)
        val newFile = File(booksDir, newFileName)
        checkCancelled()
        check(stagedFile.renameTo(newFile)) { "Unable to stage chapter EPUB on books volume" }

        val record = RecoveryRecord(
            bookId = bookId,
            oldFileName = oldFileName,
            oldSha256 = effectiveOldSha,
            hadOldFile = hadOldFile,
            newFileName = newFileName,
            newSha256 = newSha256,
        )
        val recFile = writeRecoveryRecord(booksDir, record)

        var committed = false
        try {
            checkCancelled()
            commitDbUpdate(newFileName)
            committed = true
        } catch (t: Throwable) {
            reconcileAfterFailure(booksDir, record, recFile, readCurrentDbFileName)
            throw t
        }

        if (committed) {
            finalizeAfterCommit(booksDir, record, recFile)
        }
        return ReplaceOutcome(newFileName = newFileName, newSha256 = newSha256)
    }

    private fun finalizeAfterCommit(booksDir: File, record: RecoveryRecord, recFile: File) {
        val newFile = File(booksDir, record.newFileName)
        val oldFile = File(booksDir, record.oldFileName)
        if (isFileUsable(newFile, record.newSha256)) {
            if (record.oldFileName != record.newFileName && oldFile.isFile) {
                oldFile.delete()
            }
            recFile.delete()
        }
    }

    private fun reconcileAfterFailure(
        booksDir: File,
        record: RecoveryRecord,
        recFile: File,
        readCurrentDbFileName: (bookId: String) -> String?,
    ) {
        val currentFileName = runCatching { readCurrentDbFileName(record.bookId) }.getOrElse {
            // DB unreadable right now; preserve both files + recovery record for next open.
            return
        }
        reconcileRecord(booksDir, record, recFile, currentFileName)
    }

    internal fun recoverPendingReplaces(
        booksDir: File,
        readCurrentDbFileName: (bookId: String) -> String?,
    ) {
        val files = booksDir.listFiles() ?: return
        for (file in files) {
            val name = file.name
            if (name.startsWith(RECOVERY_PREFIX) && name.endsWith(RECOVERY_TMP_SUFFIX)) {
                file.delete()
                continue
            }
            if (name.startsWith(RECOVERY_PREFIX) && name.endsWith(RECOVERY_SUFFIX)) {
                val record = readRecoveryRecord(file)
                if (record == null) {
                    file.delete()
                    continue
                }
                val currentFileName = runCatching { readCurrentDbFileName(record.bookId) }.getOrElse {
                    continue
                }
                reconcileRecord(booksDir, record, file, currentFileName)
            }
        }
    }

    private fun reconcileRecord(
        booksDir: File,
        record: RecoveryRecord,
        recFile: File,
        currentFileName: String?,
    ) {
        val oldFile = File(booksDir, record.oldFileName)
        val newFile = File(booksDir, record.newFileName)
        when (currentFileName) {
            null -> {
                // Book no longer exists in DB; remove staging artifacts and recovery record.
                if (newFile.isFile) newFile.delete()
                if (oldFile.isFile) oldFile.delete()
                recFile.delete()
            }
            record.newFileName -> {
                // DB committed the new file pointer. Remove old file only if new file is intact.
                if (isFileUsable(newFile, record.newSha256)) {
                    if (record.oldFileName != record.newFileName && oldFile.isFile) {
                        oldFile.delete()
                    }
                    recFile.delete()
                }
                // Otherwise keep oldFile + recFile intact so we never delete the last usable copy.
            }
            record.oldFileName -> {
                // DB still points to the old file (rolled back or crashed before commit).
                // Delete newFile only if oldFile is intact (or did not exist prior to replace).
                val oldStillGood = !record.hadOldFile || isFileUsable(oldFile, record.oldSha256)
                if (oldStillGood) {
                    if (record.newFileName != record.oldFileName && newFile.isFile) {
                        newFile.delete()
                    }
                    recFile.delete()
                }
                // If oldFile is missing/corrupt while newFile exists, preserve newFile + recFile.
            }
            else -> {
                // DB has moved on to a third filename; clean up both superseded files if distinct.
                if (record.oldFileName != currentFileName && oldFile.isFile) oldFile.delete()
                if (record.newFileName != currentFileName && newFile.isFile) newFile.delete()
                recFile.delete()
            }
        }
    }
}
