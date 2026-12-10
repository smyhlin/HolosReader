package com.holos.reader.epub

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.holos.reader.remote.ReaderSyncCoordinator
import com.holos.reader.remote.SqliteSyncBookStore
import com.holos.reader.remote.SyncBookRef
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncOp
import com.holos.reader.remote.SyncPullResponse
import com.holos.reader.remote.SyncPushResponse
import com.holos.reader.remote.SyncRemoteEvent
import com.holos.reader.remote.SyncRunResult
import com.holos.reader.remote.SyncStatusResponse
import com.holos.reader.remote.SyncTransport
import com.holos.reader.remote.SyncWireCodec
import com.holos.reader.tts.ReaderPreferences
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Real-SQLite, real-disk atomic restore recovery regression suite (#190).
 * Uses real [BookDatabase], real [SqliteLibraryBackupStore], real [ReaderPreferences],
 * and real openable EPUB files on disk with simulated restart (reopening DB + prefs).
 */
object PortableBackupRecoveryInstrumentedTests {
    private const val TAG = "A05Recovery"

    data class Case(val name: String, val run: () -> Unit)

    private class SimulatedCrashException(message: String) : RuntimeException(message)

    fun cases(context: Context): List<Case> {
        fun case(name: String, body: (Fixture) -> Unit) = Case(name) { Fixture(context).use(body) }
        return listOf(
            case("replaceInterruptedBetweenSqliteCommitAndFilePromotion", ::replaceInterruptedBetweenSqliteCommitAndFilePromotion),
            case("replaceInterruptedBetweenPromotingPub1AndPub2", ::replaceInterruptedBetweenPromotingPub1AndPub2),
            case("replaceInterruptedBetweenStagingPub1AndPub2", ::replaceInterruptedBetweenStagingPub1AndPub2),
            case("replaceInterruptedByCancellation", ::replaceInterruptedByCancellation),
            case("replaceFailsOnControlledLocalStorageError", ::replaceFailsOnControlledLocalStorageError),
            case("mergeMatchFromPublicationHashKeepsLocalId", ::mergeMatchFromPublicationHashKeepsLocalId),
            case("replaceHandlesObstructedLegacyFileNameWithImmutableGeneration", ::replaceHandlesObstructedLegacyFileNameWithImmutableGeneration),
            case("mergeModeCrashBeforeAndAfterCommit", ::mergeModeCrashBeforeAndAfterCommit),
            case("replaceWithRestorePreferencesFalsePreservesOldPreferences", ::replaceWithRestorePreferencesFalsePreservesOldPreferences),
            case("orphanTempAndUnreferencedGenerationFilesCleanedIdempotentlyOnStartup", ::orphanTempAndUnreferencedGenerationFilesCleanedIdempotentlyOnStartup),
            case("legacyRestoredNotesStayUnlinkedThroughAnEditAndTombstone", ::legacyRestoredNotesStayUnlinkedThroughAnEditAndTombstone),
            Case("restoredSyncedAnnotationTracksOnlyItsOriginalOwner") {
                Fixture(context).use { source ->
                    Fixture(context).use { target -> restoredSyncedAnnotationTracksOnlyItsOriginalOwner(source, target) }
                }
            },
        )
    }

    private class AnnotationLog(private val book: SyncBookRef, private val ownerId: String) : SyncTransport {
        val origin = "https://library.example.invalid"
        val scope = ReaderSyncCoordinator.computeLogScope(origin, "multi-owner-v1", ownerId)
        private val events = ArrayList<SyncRemoteEvent>()

        fun append(syncId: String, revision: Long, note: String? = null) {
            val seq = events.size.toLong() + 1L
            events.add(
                SyncRemoteEvent(
                    serverSeq = seq,
                    eventId = "$ownerId-event-$seq",
                    deviceId = "another-device",
                    deviceLabel = "Another device",
                    entityType = SyncEntityType.ANNOTATION,
                    syncId = syncId,
                    bookSha256 = book.contentSha256,
                    editionGroupId = book.editionGroupId,
                    op = if (note != null) SyncOp.UPSERT else SyncOp.DELETE,
                    revision = revision,
                    clientUpdatedAtMs = 1_000L + seq,
                    serverReceivedAtMs = 2_000L + seq,
                    payloadJson = if (note == null) "{}" else SyncWireCodec.encodeAnnotationPayload(
                        AnnotationKind.NOTE.code, AnnotationColor.GREEN.hex, note, "A shared passage", 0, 0, 0, 16, null,
                    ),
                ),
            )
        }

        override fun pushEvents(bodyJson: String): SyncPushResponse = error("Unexpected push during pull-only scenario")

        override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
            val pending = events.filter { it.serverSeq > sinceSeq }
            return SyncPullResponse(sinceSeq, events.size.toLong(), pending.size > limit, pending.take(limit))
        }

        override fun syncStatus(): SyncStatusResponse {
            val latestSeq = events.size.toLong()
            val byId = events.associateBy { it.syncId }
            val live = byId.values.count { it.op == SyncOp.UPSERT }
            val deleted = byId.size - live
            return SyncStatusResponse(1, ownerId, latestSeq, latestSeq, 0, 0, live, deleted)
        }

        fun coordinator(db: BookDatabase) = ReaderSyncCoordinator(
            deviceId = "test-device",
            deviceLabel = "Test device",
            store = SqliteSyncBookStore(db),
            logScopeProvider = { scope },
            transportProvider = { this },
        )
    }

    private fun restoredSyncedAnnotationTracksOnlyItsOriginalOwner(source: Fixture, target: Fixture) {
        val epub = buildEpubBytes("Restored notes", "A shared passage")
        val book = ByteArrayInputStream(epub).use { source.db.importAcquiredEpub(it, "notes.epub") }
        val ref = SyncBookRef(book.id, book.contentSha256, book.title, book.author, 0, 0)
        val originalId = "ann-colliding-id"
        val primaryOwner = "primary-account"
        val original = AnnotationLog(ref, primaryOwner).apply {
            append(originalId, 1L, "Original note")
            append("ann-another-note", 1L, "Distinct note")
        }
        val originalBeforeBackup = original.coordinator(source.db)
        ensure(originalBeforeBackup.syncNow() is SyncRunResult.Synced, "Source did not sync its two notes")
        val seed = source.db.listAnnotations(book.id).single { it.noteText == "Original note" }
        val pendingId = source.db.addAnnotation(seed.copy(id = 0L, noteText = "Pending local note"))
        val pending = source.db.listAnnotations(book.id).single { it.id == pendingId }
        val queued = originalBeforeBackup.queueAnnotationUpsert(ref, pending, eventId = "pending-event")
        val archive = File(source.root, "synced-annotations.zip")
        archive.outputStream().use {
            PortableLibraryBackup.exportArchive(source.db.createBackupStore(source.prefs), it, includePublications = true)
        }
        ZipFile(archive).use { zip ->
            val payload = zip.getInputStream(zip.getEntry("library.json")).bufferedReader().use { it.readText() }
            ensure(originalId in payload, "Archive omitted the proven synced annotation")
            ensure(queued.syncId !in payload, "Archive exported the identity of an unconfirmed outbox event")
            ensure(primaryOwner !in payload && original.origin !in payload, "Archive exposed raw account/origin data")
        }

        val targetStore = target.db.createBackupStore(target.prefs)
        val restored = PortableLibraryBackup.restoreArchive(targetStore, archive, RestoreMode.MERGE)
        ensure(restored.annotationsAdded == 3 && restored.unlinkedAnnotationsRestored == 1, "Backup did not distinguish proven and pending notes")
        val restoredBook = target.db.listBooks().single()
        val epubSha = sha256(epub)
        ensure(restoredBook.contentSha256 == epubSha && sha256(target.db.getBookFile(restoredBook).readBytes()) == epubSha,
            "The restored EPUB and book identity must match the archived bytes")
        fun notes() = target.db.listAnnotations(restoredBook.id).associate { it.id to it.noteText }
        val initial = notes()
        val originalRow = initial.entries.single { it.value == "Original note" }.key
        ensure(targetStore.snapshotAnnotations().none { it.syncIdentity != null }, "Import treated archive claims as remote proof")
        val primary = original.coordinator(target.db)
        ensure(primary.syncNow() is SyncRunResult.Synced, "Target failed initial same-owner pull")
        ensure(notes() == initial, "Initial pull duplicated or replaced a restored row: ${notes()}")
        ensure(targetStore.snapshotAnnotations().single { it.noteText == "Original note" }.syncIdentity ==
            BackupAnnotationSyncIdentity(original.scope, originalId), "Authenticated pull did not establish exportable ownership")

        val another = AnnotationLog(ref, "another-account").apply { append(originalId, 10L, "Other account's note") }
        val switched = another.coordinator(target.db)
        ensure(switched.syncNow() is SyncRunResult.Synced, "Target failed another owner's pull")
        ensure(notes()[originalRow] == "Original note" && "Other account's note" in notes().values,
            "Another account overwrote the restored note")
        another.append(originalId, 11L)
        ensure(switched.syncNow() is SyncRunResult.Synced, "Target failed another owner's tombstone pull")
        ensure(notes() == initial, "Another account's tombstone touched the restored note")

        original.append(originalId, 2L, "Later edit")
        ensure(primary.syncNow() is SyncRunResult.Synced, "Target failed original owner's edit pull")
        ensure(notes() == initial + (originalRow to "Later edit"), "Same-owner edit did not reach the original row")
        original.append(originalId, 3L)
        ensure(primary.syncNow() is SyncRunResult.Synced, "Target failed original owner's tombstone pull")
        ensure(notes() == initial - originalRow, "Same-owner delete did not remove only the original row")

        val restoredAgain = PortableLibraryBackup.restoreArchive(targetStore, archive, RestoreMode.MERGE)
        ensure(restoredAgain.annotationsSkippedSyncDeleted == 1 && notes() == initial - originalRow,
            "Restoring the same archive resurrected its tombstoned note")
    }

    private fun legacyRestoredNotesStayUnlinkedThroughAnEditAndTombstone(f: Fixture) {
        val epub = buildEpubBytes("Legacy notes", "A shared passage")
        val book = ByteArrayInputStream(epub).use { f.db.importAcquiredEpub(it, "legacy.epub") }
        val ref = SyncBookRef(book.id, book.contentSha256, book.title, book.author, 0, 0)
        val syncId = "ann-original"
        val remote = AnnotationLog(ref, "original-owner").apply { append(syncId, 1L, "Same text") }
        val sync = remote.coordinator(f.db)
        ensure(sync.syncNow() is SyncRunResult.Synced, "Target did not sync original note before legacy restore")
        val originalId = f.db.listAnnotations(book.id).single().id

        val payload = """{
          "schemaVersion": 1,
          "books": [{
            "id": "legacy-book", "contentSha256": "${ref.contentSha256}",
            "title": "Legacy notes", "fileName": "legacy.epub"
          }],
          "annotations": [{
            "bookId": "legacy-book", "kind": "NOTE", "colorHex": "#86EFAC", "noteText": "Same text",
            "quote": "A shared passage", "spineIndex": 0, "blockIndex": 0, "startOffset": 0, "endOffset": 16,
            "createdAtMs": 1001, "updatedAtMs": 1001
          }, {
            "bookId": "legacy-book", "kind": "NOTE", "colorHex": "#86EFAC", "noteText": "Different note",
            "quote": "A shared passage", "spineIndex": 0, "blockIndex": 0, "startOffset": 0, "endOffset": 16,
            "createdAtMs": 1001, "updatedAtMs": 1001
          }]
        }""".trimIndent().toByteArray(Charsets.UTF_8)
        val manifest = """{
          "schemaVersion": 1, "format": "holos-library-backup", "payloadSha256": "${sha256(payload)}"
        }""".trimIndent().toByteArray(Charsets.UTF_8)
        val zip = File(f.root, "legacy-notes.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            for ((name, bytes) in listOf("manifest.json" to manifest, "library.json" to payload)) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }

        val report = PortableLibraryBackup.restoreArchive(f.db.createBackupStore(f.prefs), zip, RestoreMode.MERGE)
        val unlinked = f.db.listAnnotations(book.id).filterNot { it.id == originalId }.associate { it.id to it.noteText }
        ensure(report.unlinkedAnnotationsRestored == 2 && unlinked.values.toSet() == setOf("Same text", "Different note"),
            "Legacy restore guessed an identity or collapsed distinct notes")
        ensure(AnnotationStore.unlinkedIdsForBook(f.db.readableDatabase, book.id) == unlinked.keys,
            "Manual reconciliation did not distinguish the local-only copies")

        remote.append(syncId, 2L, "Remote edit")
        ensure(sync.syncNow() is SyncRunResult.Synced, "Target failed subsequent edit pull")
        ensure(f.db.listAnnotations(book.id).associate { it.id to it.noteText } == unlinked + (originalId to "Remote edit"),
            "Remote edit linked a legacy note by guess")
        remote.append(syncId, 3L)
        ensure(sync.syncNow() is SyncRunResult.Synced, "Target failed subsequent tombstone pull")
        ensure(f.db.listAnnotations(book.id).associate { it.id to it.noteText } == unlinked,
            "Remote delete removed an unlinked legacy note")
    }

    /** (a) Interrupt right between SQLite commit and post-commit file promotion/cleanup. */
    private fun replaceInterruptedBetweenSqliteCommitAndFilePromotion(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        val crashed = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun afterSqliteCommitBeforePostCommit() {
                    throw SimulatedCrashException("crash_after_sqlite_commit_before_post_commit")
                }
            })
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.REPLACE, restorePreferences = true)
        }.exceptionOrNull()
        ensure(crashed is SimulatedCrashException, "Expected simulated crash, got $crashed")

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_a_after_commit_before_promote")
        Log.i(TAG, diag.report)
        assertMatchesOldOrNewGeneration(diag, oldGen, newGen)
    }

    /** (b) Interrupt between promoting/processing publication 1 and publication 2. */
    private fun replaceInterruptedBetweenPromotingPub1AndPub2(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        val crashed = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun afterPostCommitPublication(index: Int, bookId: String, targetFile: File) {
                    if (index == 0) {
                        throw SimulatedCrashException("crash_between_pub1_and_pub2")
                    }
                }
            })
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.REPLACE, restorePreferences = true)
        }.exceptionOrNull()
        ensure(crashed is SimulatedCrashException, "Expected simulated crash, got $crashed")

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_b_between_pub1_and_pub2")
        Log.i(TAG, diag.report)
        assertMatchesOldOrNewGeneration(diag, oldGen, newGen)
    }

    /** (c) Interrupt during cancellation. */
    private fun replaceInterruptedByCancellation(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        var firstInstalled = false
        var partiallyStaged = false
        val err = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun afterStagePublication(index: Int, bookId: String, stagedFile: File) {
                    if (index == 0) firstInstalled = true
                }
            })
            PortableLibraryBackup.restoreArchive(
                store = store,
                archiveFile = newGen.archiveFile,
                mode = RestoreMode.REPLACE,
                restorePreferences = true,
                isCancelled = {
                    partiallyStaged = firstInstalled && f.books.listFiles().orEmpty().any {
                        it.extension == "stage" && it.length() > 0L
                    }
                    partiallyStaged
                },
            )
        }.exceptionOrNull()
        ensure(partiallyStaged && err is BackupCancelledException, "Expected cancellation during second stage, got $err")
        assertMatchesOldGeneration(f.inspectLibraryState("case_c_cancelled_before_restart"), oldGen)

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_c_cancelled")
        Log.i(TAG, diag.report)
        assertMatchesOldGeneration(diag, oldGen)
    }

    /** (b2) Interrupt BEFORE SQLite commit, between staging publication 1 and publication 2. */
    private fun replaceInterruptedBetweenStagingPub1AndPub2(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        val crashed = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun afterStagePublication(index: Int, bookId: String, stagedFile: File) {
                    if (index == 0) throw SimulatedCrashException("crash_between_staging_pub1_and_pub2")
                }
            })
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.REPLACE, restorePreferences = true)
        }.exceptionOrNull()
        ensure(crashed is SimulatedCrashException, "Expected simulated crash, got $crashed")

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_b2_between_staging_pub1_and_pub2")
        Log.i(TAG, diag.report)
        assertMatchesOldGeneration(diag, oldGen)
    }

    /** (d1) Controlled local storage error in private test dir (read-only booksDir during staging). */
    private fun replaceFailsOnControlledLocalStorageError(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        ensure(f.books.setWritable(false), "Could not make private test booksDir read-only")
        try {
            val err = runCatching {
                val store = SqliteLibraryBackupStore(f.db, f.prefs)
                PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.REPLACE, restorePreferences = true)
            }.exceptionOrNull()
            ensure(err is IOException, "Expected IOException on read-only booksDir, got $err")
            Log.i(TAG, "case_d1_storage_error caught: ${err?.javaClass?.simpleName}: ${err?.message}")
        } finally {
            f.books.setWritable(true)
        }

        assertMatchesOldGeneration(f.inspectLibraryState("case_d1_storage_error_before_restart"), oldGen)
        f.simulateRestart()
        val diag = f.inspectLibraryState("case_d1_storage_error")
        Log.i(TAG, diag.report)
        assertMatchesOldGeneration(diag, oldGen)
    }

    private fun mergeMatchFromPublicationHashKeepsLocalId(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val store = SqliteLibraryBackupStore(f.db, f.prefs)
        val original = store.snapshotBooks().first { it.id == oldGen.books.first().id }
        val archivedId = "other-device-id"
        val source = object : LibraryBackupStore by store {
            override fun snapshotBooks() = listOf(original.copy(id = archivedId, contentSha256 = null))
            override fun snapshotAnnotations() = emptyList<BackupAnnotationEntry>()
            override fun snapshotBookmarks() = listOf(
                BackupBookmarkEntry(archivedId, null, 1, 4, "Other device bookmark", 2_500L),
            )
            override fun openPublicationStream(bookId: String): InputStream? = store.openPublicationStream(original.id)
        }
        val archive = File(f.books.parentFile, "missing-metadata-hash.zip")
        archive.outputStream().use { PortableLibraryBackup.exportArchive(source, it, includePublications = true) }

        val report = PortableLibraryBackup.restoreArchive(store, archive, RestoreMode.MERGE, restorePreferences = false)
        ensure(
            report.booksCreated == 0 && report.booksMerged == 1 && report.booksReattached == 0,
            "Expected the existing EPUB to be reused: $report",
        )
        ensure(
            store.snapshotBookmarks().any { it.bookId == original.id && it.excerpt == "Other device bookmark" },
            "The backup bookmark did not follow the EPUB to its local book ID",
        )
        assertMatchesOldGeneration(f.inspectLibraryState("case_merge_match_from_publication_hash"), oldGen)
    }

    /** (d2) Obstructed legacy destination name & colliding existing filename succeed via immutable generation files. */
    private fun replaceHandlesObstructedLegacyFileNameWithImmutableGeneration(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        val obstruction = File(f.books, newGen.book2FileName).apply { mkdirs() }
        File(obstruction, "blocker.lock").writeText("occupied")
        try {
            val store = SqliteLibraryBackupStore(f.db, f.prefs)
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.REPLACE, restorePreferences = true)
        } finally {
            obstruction.deleteRecursively()
        }

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_d2_obstructed_legacy_name")
        Log.i(TAG, diag.report)
        assertMatchesOldOrNewGeneration(diag, oldGen, newGen)
        val newErrs = checkGeneration(diag, newGen)
        ensure(newErrs.isEmpty(), "Expected clean NEW_GEN after immutable restore: $newErrs")
    }

    /** (e) MERGE mode: crash before commit preserves old gen; retry crashing after commit recovers to full merged gen. */
    private fun mergeModeCrashBeforeAndAfterCommit(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        val preCrash = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun beforeSqliteCommit() { throw SimulatedCrashException("merge_crash_before_commit") }
            })
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.MERGE, restorePreferences = true)
        }.exceptionOrNull()
        ensure(preCrash is SimulatedCrashException, "Expected pre-commit crash, got $preCrash")

        f.simulateRestart()
        val diagPre = f.inspectLibraryState("case_e_merge_pre_commit")
        Log.i(TAG, diagPre.report)
        assertMatchesOldGeneration(diagPre, oldGen)

        val postCrash = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun afterSqliteCommitBeforePostCommit() { throw SimulatedCrashException("merge_crash_after_commit") }
            })
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.MERGE, restorePreferences = true)
        }.exceptionOrNull()
        ensure(postCrash is SimulatedCrashException, "Expected post-commit crash, got $postCrash")

        f.simulateRestart()
        val diagPost = f.inspectLibraryState("case_e_merge_post_commit")
        Log.i(TAG, diagPost.report)
        val mergedGen = GenerationSpec(
            label = "MERGED_GEN",
            books = oldGen.books + newGen.books,
            book1FileName = oldGen.book1FileName,
            book2FileName = newGen.book2FileName,
            fontSp = newGen.fontSp,
            theme = newGen.theme,
            speed = newGen.speed,
        )
        val mergedErrs = checkGeneration(diagPost, mergedGen)
        ensure(mergedErrs.isEmpty(), "Expected consistent MERGED_GEN after restart:\n${mergedErrs.joinToString("\n")}\n${diagPost.report}")
    }

    /** (f) REPLACE with restorePreferences=false preserves old preferences even after post-commit crash. */
    private fun replaceWithRestorePreferencesFalsePreservesOldPreferences(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val newGen = f.createNewGenerationArchive(reuseFirstFileName = oldGen.book1FileName)

        val crashed = runCatching {
            val store = SqliteLibraryBackupStore(f.db, f.prefs, object : RestoreFaultHook {
                override fun afterSqliteCommitBeforePostCommit() { throw SimulatedCrashException("replace_no_prefs_crash") }
            })
            PortableLibraryBackup.restoreArchive(store, newGen.archiveFile, RestoreMode.REPLACE, restorePreferences = false)
        }.exceptionOrNull()
        ensure(crashed is SimulatedCrashException, "Expected simulated crash, got $crashed")

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_f_no_prefs")
        Log.i(TAG, diag.report)
        val expected = newGen.copy(fontSp = oldGen.fontSp, theme = oldGen.theme, speed = oldGen.speed)
        val errs = checkGeneration(diag, expected)
        ensure(errs.isEmpty(), "Expected NEW_GEN with OLD prefs:\n${errs.joinToString("\n")}\n${diag.report}")
    }

    /** (g) Orphaned .stage and unreferenced pub-<gen>-*.epub files are cleaned idempotently on startup. */
    private fun orphanTempAndUnreferencedGenerationFilesCleanedIdempotentlyOnStartup(f: Fixture) {
        val oldGen = f.seedOldGeneration()
        val orphanStage = File(f.books, "restore-deadbeef0000-0.stage").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val orphanGen = File(f.books, "pub-deadbeef0000-orphan.epub").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        ensure(orphanStage.exists() && orphanGen.exists(), "Orphan test files must exist before restart")

        f.simulateRestart()
        val diag = f.inspectLibraryState("case_g_orphan_cleanup")
        Log.i(TAG, diag.report)
        ensure(!orphanStage.exists(), "Orphan .stage file was not cleaned on startup")
        ensure(!orphanGen.exists(), "Unreferenced pub-*.epub file was not cleaned on startup")
        assertMatchesOldGeneration(diag, oldGen)
    }

    private data class ExpectedBook(
        val id: String,
        val title: String,
        val sha256: String,
        val lastChapter: Int,
        val lastBlock: Int,
        val noteText: String,
        val expectedChapterText: String,
    )

    private data class GenerationSpec(
        val label: String,
        val books: List<ExpectedBook>,
        val book1FileName: String,
        val book2FileName: String,
        val fontSp: Float,
        val theme: Int,
        val speed: Float,
        val archiveFile: File = File(""),
    )

    private data class LibraryDiagnostic(
        val label: String,
        val books: List<BookRecord>,
        val annotationsByBook: Map<String, List<BookAnnotation>>,
        val diskFilesSha: Map<String, String>,
        val reopenResults: Map<String, String>,
        val fontSp: Float,
        val theme: Int,
        val speed: Float,
        val report: String,
    )

    private fun assertMatchesOldOrNewGeneration(diag: LibraryDiagnostic, oldGen: GenerationSpec, newGen: GenerationSpec) {
        val oldErrors = checkGeneration(diag, oldGen)
        if (oldErrors.isEmpty()) return
        val newErrors = checkGeneration(diag, newGen)
        if (newErrors.isEmpty()) return
        throw AssertionError(
            "Inconsistent library state after simulated restart (${diag.label})!\n" +
                "--- Old Gen mismatches (${oldErrors.size}) ---\n${oldErrors.joinToString("\n")}\n" +
                "--- New Gen mismatches (${newErrors.size}) ---\n${newErrors.joinToString("\n")}\n" +
                "--- Recorded State ---\n${diag.report}",
        )
    }

    private fun assertMatchesOldGeneration(diag: LibraryDiagnostic, oldGen: GenerationSpec) {
        val oldErrors = checkGeneration(diag, oldGen)
        if (oldErrors.isNotEmpty()) {
            throw AssertionError(
                "Cancelled restore did not preserve Old Gen (${diag.label})!\n" +
                    oldErrors.joinToString("\n") + "\n--- Recorded State ---\n${diag.report}",
            )
        }
    }

    private fun checkGeneration(diag: LibraryDiagnostic, gen: GenerationSpec): List<String> {
        val errs = ArrayList<String>()
        val expectedIds = gen.books.map { it.id }.toSet()
        val actualIds = diag.books.map { it.id }.toSet()
        if (actualIds != expectedIds) {
            errs.add("DB book IDs mismatch: expected=$expectedIds actual=$actualIds")
        }
        val activeFileNames = diag.books.map { it.fileName }.toSet()
        val strayFiles = diag.diskFilesSha.keys.filter { it !in activeFileNames }
        if (strayFiles.isNotEmpty()) {
            errs.add("Orphaned/stray files in booksDir: $strayFiles")
        }
        for (exp in gen.books) {
            val rec = diag.books.firstOrNull { it.id == exp.id }
            if (rec == null) {
                errs.add("Missing DB row for ${exp.id}")
                continue
            }
            if (rec.lastChapterIndex != exp.lastChapter || rec.lastBlockIndex != exp.lastBlock) {
                errs.add("Progress mismatch for ${exp.id}: expected=${exp.lastChapter}:${exp.lastBlock} actual=${rec.lastChapterIndex}:${rec.lastBlockIndex}")
            }
            val fileSha = diag.diskFilesSha[rec.fileName]
            if (fileSha == null) {
                errs.add("Missing publication file on disk for ${exp.id} (${rec.fileName})")
            } else if (!fileSha.equals(exp.sha256, ignoreCase = true)) {
                errs.add("SHA-256 mismatch for ${exp.id} (${rec.fileName}): expected=${exp.sha256.take(12)} actual=${fileSha.take(12)}")
            }
            val reopen = diag.reopenResults[exp.id] ?: "NOT_CHECKED"
            if (!reopen.startsWith("OPEN_OK:") || !reopen.contains(exp.expectedChapterText)) {
                errs.add("Reopen failed for ${exp.id}: $reopen")
            }
            val notes = diag.annotationsByBook[exp.id].orEmpty().map { it.noteText }
            if (exp.noteText !in notes) {
                errs.add("Missing note for ${exp.id}: expected='${exp.noteText}' actual=$notes")
            }
        }
        if (diag.fontSp != gen.fontSp || diag.theme != gen.theme || diag.speed != gen.speed) {
            errs.add("Prefs mismatch: expected=(${gen.fontSp},${gen.theme},${gen.speed}) actual=(${diag.fontSp},${diag.theme},${diag.speed})")
        }
        return errs
    }

    private class Fixture(base: Context) : Closeable {
        val runId = UUID.randomUUID().toString().take(8)
        val root = File(base.cacheDir, "backup-recovery-$runId").apply { mkdirs() }
        private val prefNames = HashSet<String>()
        private val isolated = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(root, "databases/$name").apply { parentFile?.mkdirs() }
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
            override fun deleteDatabase(name: String): Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val scoped = "a05_${runId}_$name"
                prefNames.add(scoped)
                return base.getSharedPreferences(scoped, mode)
            }
        }

        var db = BookDatabase(isolated)
            private set
        var prefs = ReaderPreferences(isolated)
            private set
        val books: File get() = db.booksDirectory()

        fun seedOldGeneration(): GenerationSpec {
            val epub1Bytes = buildEpubBytes("Old Alpha", "Old Alpha Chapter One Unique Text")
            val epub2Bytes = buildEpubBytes("Old Beta", "Old Beta Chapter One Unique Text")
            val b1 = ByteArrayInputStream(epub1Bytes).use { db.importAcquiredEpub(it, "old_alpha.epub") }
            val b2 = ByteArrayInputStream(epub2Bytes).use { db.importAcquiredEpub(it, "old_beta.epub") }

            db.updateProgress(b1.id, 1, 3)
            db.updateProgress(b2.id, 1, 2)
            AnnotationStore.insert(
                db.writableDatabase,
                BookAnnotation(
                    id = 0L, bookId = b1.id, kind = AnnotationKind.NOTE, colorHex = AnnotationColor.YELLOW.hex,
                    noteText = "old-alpha-note", quote = "Old Alpha Chapter One Unique Text",
                    spineIndex = 0, blockIndex = 0, startOffset = 0, endOffset = 10,
                    createdAtMs = 1_000L, updatedAtMs = 1_000L,
                ),
            )
            AnnotationStore.insert(
                db.writableDatabase,
                BookAnnotation(
                    id = 0L, bookId = b2.id, kind = AnnotationKind.NOTE, colorHex = AnnotationColor.GREEN.hex,
                    noteText = "old-beta-note", quote = "Old Beta Chapter One Unique Text",
                    spineIndex = 0, blockIndex = 0, startOffset = 0, endOffset = 10,
                    createdAtMs = 1_000L, updatedAtMs = 1_000L,
                ),
            )
            prefs.applySafePreferences(mapOf("font_sp" to 18f, "theme" to 1, "speed" to 1.0f))

            return GenerationSpec(
                label = "OLD_GEN",
                books = listOf(
                    ExpectedBook(b1.id, "Old Alpha", sha256(epub1Bytes), 1, 3, "old-alpha-note", "Old Alpha Chapter One Unique Text"),
                    ExpectedBook(b2.id, "Old Beta", sha256(epub2Bytes), 1, 2, "old-beta-note", "Old Beta Chapter One Unique Text"),
                ),
                book1FileName = b1.fileName,
                book2FileName = b2.fileName,
                fontSp = 18f,
                theme = 1,
                speed = 1.0f,
            )
        }

        fun createNewGenerationArchive(reuseFirstFileName: String?): GenerationSpec {
            val epub1Bytes = buildEpubBytes("New Gamma", "New Gamma Chapter One Distinct Content")
            val epub2Bytes = buildEpubBytes("New Delta", "New Delta Chapter One Distinct Content")
            val sha1 = sha256(epub1Bytes)
            val sha2 = sha256(epub2Bytes)
            val fn1 = reuseFirstFileName ?: "new_gamma.epub"
            val fn2 = "new_delta.epub"
            val id1 = "new-gamma-id"
            val id2 = "new-delta-id"

            val srcStore = object : LibraryBackupStore {
                override fun snapshotBooks() = listOf(
                    BackupBookEntry(
                        id = id1, contentSha256 = sha1, title = "New Gamma", author = "Gen2 Author",
                        fileName = fn1, chapterCount = 2, lastChapterIndex = 1, lastBlockIndex = 7,
                        status = ReadingStatus.READING, tags = "gen2", readingTimeSec = 120,
                        addedAtMs = 2_000L, lastReadAtMs = 2_500L,
                        spineHrefs = listOf("OEBPS/one.xhtml", "OEBPS/two.xhtml"),
                    ),
                    BackupBookEntry(
                        id = id2, contentSha256 = sha2, title = "New Delta", author = "Gen2 Author",
                        fileName = fn2, chapterCount = 2, lastChapterIndex = 1, lastBlockIndex = 5,
                        status = ReadingStatus.READING, tags = "gen2", readingTimeSec = 90,
                        addedAtMs = 2_000L, lastReadAtMs = 2_600L,
                        spineHrefs = listOf("OEBPS/one.xhtml", "OEBPS/two.xhtml"),
                    ),
                )
                override fun snapshotBookmarks() = listOf(
                    BackupBookmarkEntry(id1, sha1, 1, 7, "Gamma bm", 2_500L),
                )
                override fun snapshotAnnotations() = listOf(
                    BackupAnnotationEntry(
                        id1, sha1, AnnotationKind.NOTE, AnnotationColor.BLUE.hex,
                        "new-gamma-note", "New Gamma Chapter One Distinct Content",
                        0, 0, 0, 10, null, 2_000L, 2_000L,
                    ),
                    BackupAnnotationEntry(
                        id2, sha2, AnnotationKind.NOTE, AnnotationColor.PINK.hex,
                        "new-delta-note", "New Delta Chapter One Distinct Content",
                        0, 0, 0, 10, null, 2_000L, 2_000L,
                    ),
                )
                override fun snapshotReadingActivity() = listOf(BackupActivityEntry("2026-12-01", 210L, 12L))
                override fun snapshotSafePreferences(): Map<String, Any> = mapOf("font_sp" to 24f, "theme" to 2, "speed" to 1.5f)
                override fun readPublicationBytes(bookId: String): ByteArray? = when (bookId) {
                    id1 -> epub1Bytes
                    id2 -> epub2Bytes
                    else -> null
                }
                override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) = error("export only")
                override fun applySafePreferences(prefs: Map<String, Any>) = error("export only")
            }

            val zipFile = File(root, "new-gen-${UUID.randomUUID().toString().take(6)}.zip")
            FileOutputStream(zipFile).use { fos ->
                PortableLibraryBackup.exportArchive(srcStore, fos, includePublications = true, createdAtMs = 2_700L)
            }

            return GenerationSpec(
                label = "NEW_GEN",
                books = listOf(
                    ExpectedBook(id1, "New Gamma", sha1, 1, 7, "new-gamma-note", "New Gamma Chapter One Distinct Content"),
                    ExpectedBook(id2, "New Delta", sha2, 1, 5, "new-delta-note", "New Delta Chapter One Distinct Content"),
                ),
                book1FileName = fn1,
                book2FileName = fn2,
                fontSp = 24f,
                theme = 2,
                speed = 1.5f,
                archiveFile = zipFile,
            )
        }

        fun simulateRestart() {
            db.close()
            db = BookDatabase(isolated)
            prefs = ReaderPreferences(isolated)
        }

        fun inspectLibraryState(label: String): LibraryDiagnostic {
            val allBooks = db.listBooks(searchQuery = "", sortBy = "RECENT", statusFilter = "ALL")
            val annsByBook = allBooks.associate { b -> b.id to AnnotationStore.listForBook(db.readableDatabase, b.id) }
            val diskSha = LinkedHashMap<String, String>()
            books.listFiles().orEmpty().sortedBy { it.name }.forEach { f ->
                diskSha[f.name] = if (f.isFile) sha256(f.readBytes()) else "DIR"
            }
            val reopen = LinkedHashMap<String, String>()
            for (b in allBooks) {
                val file = db.getBookFile(b)
                reopen[b.id] = if (!file.exists() || !file.isFile) {
                    "MISSING_FILE(${b.fileName})"
                } else {
                    runCatching {
                        val spine = db.getSpineItem(b.id, 0) ?: error("no_spine_0")
                        EpubSession(file).use { sess ->
                            val ch = checkNotNull(sess.borrowZip { EpubStreamingParser.parseChapterWithAnchors(it, spine) })
                            "OPEN_OK:" + ch.blocks.joinToString(" ") { it.text }
                        }
                    }.getOrElse { "OPEN_FAILED:${it.javaClass.simpleName}:${it.message}" }
                }
            }
            val report = buildString {
                appendLine("[$label] DB books (${allBooks.size}):")
                for (b in allBooks) {
                    appendLine("  id=${b.id} title='${b.title}' fileName=${b.fileName} sha=${b.contentSha256?.take(12)} pos=${b.lastChapterIndex}:${b.lastBlockIndex} notes=${annsByBook[b.id]?.map { it.noteText }}")
                }
                appendLine("[$label] Disk files (${diskSha.size}):")
                for ((name, sha) in diskSha) {
                    appendLine("  $name -> ${sha.take(12)}")
                }
                appendLine("[$label] Reopen:")
                for ((id, res) in reopen) {
                    appendLine("  $id -> $res")
                }
                val sp = prefs.exportSafePreferences()
                val fontSpVal = (sp["font_sp"] as? Number)?.toFloat() ?: -1f
                val themeVal = (sp["theme"] as? Number)?.toInt() ?: -1
                val speedVal = (sp["speed"] as? Number)?.toFloat() ?: -1f
                appendLine("[$label] Prefs: fontSp=$fontSpVal theme=$themeVal speed=$speedVal")
            }
            val sp = prefs.exportSafePreferences()
            val fontSpVal = (sp["font_sp"] as? Number)?.toFloat() ?: -1f
            val themeVal = (sp["theme"] as? Number)?.toInt() ?: -1
            val speedVal = (sp["speed"] as? Number)?.toFloat() ?: -1f
            return LibraryDiagnostic(label, allBooks, annsByBook, diskSha, reopen, fontSpVal, themeVal, speedVal, report)
        }

        override fun close() {
            runCatching { db.close() }
            for (pn in prefNames) runCatching { isolated.deleteSharedPreferences(pn) }
            root.deleteRecursively()
        }
    }

    private fun buildEpubBytes(title: String, chapterOneText: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="uid">urn:uuid:${title.hashCode()}</dc:identifier><dc:title>$title</dc:title><dc:creator>A05 Synthetic</dc:creator><dc:language>en</dc:language></metadata><manifest><item id="c1" href="one.xhtml" media-type="application/xhtml+xml"/><item id="c2" href="two.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/one.xhtml"))
            zos.write("""<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch 1</title></head><body><p>$chapterOneText</p></body></html>""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/two.xhtml"))
            zos.write("""<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch 2</title></head><body><p>$title Chapter Two</p></body></html>""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun ensure(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError(msg)
    }
}
