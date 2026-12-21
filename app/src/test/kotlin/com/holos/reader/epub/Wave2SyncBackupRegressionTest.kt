package com.holos.reader.epub

import com.holos.reader.audiobook.AudiobookChapter
import com.holos.reader.audiobook.AudiobookChapterSource
import com.holos.reader.audiobook.AudiobookFallbackProgress
import com.holos.reader.audiobook.AudiobookManifest
import com.holos.reader.audiobook.AudiobookOriginKind
import com.holos.reader.audiobook.AudiobookPlaybackState
import com.holos.reader.audiobook.AudiobookPlayerBackend
import com.holos.reader.audiobook.AudiobookPlayerFactory
import com.holos.reader.audiobook.AudiobookProgressRecorder
import com.holos.reader.audiobook.AudiobookScheduler
import com.holos.reader.audiobook.AudiobookServiceBridge
import com.holos.reader.audiobook.AudiobookSourceFormat
import com.holos.reader.audiobook.AudiobookStatePersistence
import com.holos.reader.audiobook.AudiobookTrack
import com.holos.reader.audiobook.LocalAudiobookPlaybackController
import com.holos.reader.remote.SyncConflictPresentation
import com.holos.reader.remote.SyncConflictRecord
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncPositionConflictDisplayInfo
import com.holos.reader.remote.SyncWireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

class Wave2SyncBackupRegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // --- R824: Control characters in editionGroupId ---

    @Test
    fun r824_editionGroupIdSanitizesControlCharsAndPreservesCleanIds() {
        val clean = SyncWireCodec.editionGroupId("Clean Title", "Clean Author")
        assertEquals("work:clean title|clean author", clean)
        assertFalse(SyncWireCodec.hasControlChars(clean))

        val dirty1 = SyncWireCodec.editionGroupId("Book\u0000One\u0007", "Author\u001FName")
        val dirty2 = SyncWireCodec.editionGroupId("Book\u0001One\u0007", "Author\u001FName")
        assertFalse("Must not contain ASCII control chars", SyncWireCodec.hasControlChars(dirty1))
        assertFalse("Must not contain ASCII control chars", SyncWireCodec.hasControlChars(dirty2))
        assertTrue(dirty1.toByteArray(Charsets.UTF_8).size <= 256)
        assertTrue(dirty1.contains("#ctl:"))
        assertNotEquals("Distinct control-char inputs must not collide", dirty1, dirty2)

        val persisted = SyncWireCodec.sanitizePersistedEditionGroupId("work:foo\u0000bar|baz\u007F")
        assertFalse(SyncWireCodec.hasControlChars(persisted))
        assertTrue(persisted.contains("#ctl:"))
        assertTrue(persisted.toByteArray(Charsets.UTF_8).size <= 256)
    }

    // --- R836: Verified local destination formatting for position conflicts ---

    @Test
    fun r836_positionConflictDisplayFormatsResolvedDestinationAndEditionNotice() {
        val sameEdition = SyncPositionConflictDisplayInfo(
            resolvedSpineIndex = 2,
            resolvedBlockIndex = 9,
            isDifferentEdition = false,
        )
        assertEquals("Chapter 3, block 10", SyncConflictPresentation.formatPositionRemoteDisplay(sameEdition, isUkrainian = false))
        assertEquals("Розділ 3, блок 10", SyncConflictPresentation.formatPositionRemoteDisplay(sameEdition, isUkrainian = true))

        val otherEdition = SyncPositionConflictDisplayInfo(
            resolvedSpineIndex = 4,
            resolvedBlockIndex = 1,
            isDifferentEdition = true,
        )
        val en = SyncConflictPresentation.formatPositionRemoteDisplay(otherEdition, isUkrainian = false)
        val uk = SyncConflictPresentation.formatPositionRemoteDisplay(otherEdition, isUkrainian = true)
        assertTrue(en.contains("Chapter 5, block 2"))
        assertTrue(en.contains("another edition"))
        assertTrue(uk.contains("Розділ 5, блок 2"))
        assertTrue(uk.contains("іншого видання"))
    }

    // --- R837: Superseded non-blocking POSITION conflicts filtered out ---

    @Test
    fun r837_filterReviewableConflictsExcludesSupersededNonblockingPositionConflicts() {
        val stalePos = SyncConflictRecord(
            id = 1L,
            entityType = SyncEntityType.POSITION,
            syncId = "pos:work:a|b",
            bookId = "b1",
            localJson = "{}",
            remoteJson = "{}",
            remoteDeviceLabel = "Phone",
            remoteUpdatedAtMs = 100L,
            serverRevision = 3L,
            destinationScope = "acct1",
            blocksPush = false,
        )
        val activePos = stalePos.copy(id = 2L, syncId = "pos:work:c|d", serverRevision = 7L)
        val blockingPos = stalePos.copy(id = 3L, syncId = "pos:work:e|f", serverRevision = 2L, blocksPush = true)

        val result = SyncConflictPresentation.filterReviewableConflicts(
            conflicts = listOf(stalePos, activePos, blockingPos),
            bookId = null,
            currentPositionRevision = { _, syncId, _ ->
                when (syncId) {
                    "pos:work:a|b" -> 5L
                    "pos:work:c|d" -> 7L
                    "pos:work:e|f" -> 5L
                    else -> 0L
                }
            },
        )
        assertEquals(listOf(2L, 3L), result.map { it.id })
    }

    // --- R876: JSON value cap aligned with 16 MiB payload limit ---

    @Test
    fun r876_jsonValueCapRaisedAboveLegacyHalfMillionLimit() {
        assertTrue(
            "MAX_BACKUP_JSON_VALUES should be >= 2_500_000 for large libraries",
            PortableLibraryBackup.MAX_BACKUP_JSON_VALUES >= 2_500_000,
        )
    }

    // --- R877: Audiobook checkpoint round-trip + legacy seconds/chapter fallback ---

    private class SimpleMemoryStore : LibraryBackupStore {
        val books = LinkedHashMap<String, BackupBookEntry>()
        val savedViews = LinkedHashMap<String, SavedLibraryView>()
        val stagedCheckpoints = LinkedHashMap<String, BackupAudiobookCheckpoint>()
        var lastReplaceMode: Boolean? = null

        override fun snapshotBooks() = books.values.toList()
        override fun snapshotBookmarks() = emptyList<BackupBookmarkEntry>()
        override fun snapshotAnnotations() = emptyList<BackupAnnotationEntry>()
        override fun snapshotReadingActivity() = emptyList<BackupActivityEntry>()
        override fun snapshotSafePreferences() = emptyMap<String, Any>()
        override fun snapshotSavedViews() = savedViews.values.toList()
        override fun readPublicationBytes(bookId: String): ByteArray? = null
        override fun applySafePreferences(prefs: Map<String, Any>) {}

        override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
            block(object : LibraryBackupTxn {
                override fun clearAllData() { books.clear(); savedViews.clear() }
                override fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry? =
                    contentSha256?.let { sha -> books.values.firstOrNull { it.contentSha256.equals(sha, true) } }
                        ?: books[id]
                override fun insertBook(entry: BackupBookEntry) { books[entry.id] = entry }
                override fun updateBook(entry: BackupBookEntry) { books[entry.id] = entry }
                override fun hasPublicationFile(bookId: String) = false
                override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {}
                override fun listBookmarksForBook(bookId: String) = emptyList<BackupBookmarkEntry>()
                override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) {}
                override fun listUnlinkedAnnotationsForBook(bookId: String) = emptyList<BookAnnotation>()
                override fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation? = null
                override fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity) = false
                override fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?) {}
                override fun updateAnnotation(ann: BookAnnotation) {}
                override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {}
                override fun listSavedViews() = savedViews.values.toList()
                override fun upsertSavedView(view: SavedLibraryView) { savedViews[view.id] = view }
                override fun stageAudiobookCheckpoints(checkpoints: Map<String, BackupAudiobookCheckpoint>, replaceMode: Boolean) {
                    stagedCheckpoints.clear()
                    stagedCheckpoints.putAll(checkpoints)
                    lastReplaceMode = replaceMode
                }
            })
        }
    }

    @Test
    fun r877_audiobookCheckpointExportsAndRemapsOnRestore() {
        val src = SimpleMemoryStore()
        src.books["ab-src"] = BackupBookEntry(
            id = "ab-src",
            contentSha256 = "aaaa1111",
            title = "Audio Book",
            author = "Narrator",
            fileName = "ab-src.epub",
            lastChapterIndex = 1,
            lastBlockIndex = 15,
            audiobookCheckpoint = BackupAudiobookCheckpoint(
                globalPositionMs = 15_500L,
                chapterIndex = 1,
                trackIndex = 1,
                trackLocalMs = 5_500L,
                playbackSpeed = 1.25f,
                updatedAtMs = 5_000L,
                completed = false,
            ),
        )
        val zipFile = File(tmp.root, "ab_backup.zip")
        FileOutputStream(zipFile).use { fos ->
            PortableLibraryBackup.exportArchive(src, fos, includePublications = false, appVersion = "6.1.2")
        }

        val dst = SimpleMemoryStore()
        dst.books["ab-local"] = BackupBookEntry(
            id = "ab-local",
            contentSha256 = "aaaa1111",
            title = "Audio Book",
            author = "Narrator",
            fileName = "ab-local.epub",
        )
        PortableLibraryBackup.restoreArchive(dst, zipFile, RestoreMode.MERGE)
        val remapped = dst.stagedCheckpoints["ab-local"]
        assertNotNull("Checkpoint must be remapped to destination book ID", remapped)
        assertEquals(15_500L, remapped!!.globalPositionMs)
        assertEquals(1, remapped.trackIndex)
        assertEquals(5_500L, remapped.trackLocalMs)
        assertEquals(false, dst.lastReplaceMode)
    }

    @Test
    fun r877_legacySecondsFallbackAndUnknownDurationChapterFallback() {
        val manifestKnown = AudiobookManifest(
            originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
            sourceFormat = AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP,
            title = "Test",
            author = "Author",
            totalDurationMs = 30_000L,
            hasEmbeddedChapters = true,
            tracks = listOf(
                AudiobookTrack(0, "OEBPS/media/t0.wav", "t0.wav", "audio/wav", 10_000L, false, "Ch1"),
                AudiobookTrack(1, "OEBPS/media/t1.wav", "t1.wav", "audio/wav", 10_000L, false, "Ch2"),
                AudiobookTrack(2, "OEBPS/media/t2.wav", "t2.wav", "audio/wav", 10_000L, false, "Ch3"),
            ),
            chapters = listOf(
                AudiobookChapter(0, "Ch1", 0, 0L, 10_000L, 0L, 10_000L, AudiobookChapterSource.W3C_READING_ORDER),
                AudiobookChapter(1, "Ch2", 1, 0L, 10_000L, 10_000L, 20_000L, AudiobookChapterSource.W3C_READING_ORDER),
                AudiobookChapter(2, "Ch3", 2, 0L, 10_000L, 20_000L, 30_000L, AudiobookChapterSource.W3C_READING_ORDER),
            ),
        )
        val emptyPersist = object : AudiobookStatePersistence {
            override fun load(bookId: String): AudiobookPlaybackState? = null
            override fun save(state: AudiobookPlaybackState, syncCommit: Boolean) {}
        }
        val dummyFactory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend =
                error("not called")
        }
        val dummyScheduler = object : AudiobookScheduler {
            override fun post(action: Runnable) {}
            override fun postDelayed(action: Runnable, delayMs: Long) {}
            override fun removeCallbacks(action: Runnable) {}
        }
        val dummyBridge = object : AudiobookServiceBridge {
            override fun bind(
                controller: LocalAudiobookPlaybackController,
                onSkipNext: () -> Unit,
                onSkipPrev: () -> Unit,
                onSeekFraction: (Float) -> Unit,
            ) {}
            override fun start(
                title: String, subtitle: String, bookId: String, album: String,
                positionMs: Long, durationMs: Long, speed: Float, sessionGen: Long,
            ) {}
            override fun refresh(title: String, subtitle: String, album: String, positionMs: Long, durationMs: Long, speed: Float) {}
            override fun requestResume() {}
            override fun releaseIfOwner(controller: LocalAudiobookPlaybackController, stopService: Boolean) {}
        }

        val ctrlKnown = LocalAudiobookPlaybackController(
            bookId = "ab1",
            bookFile = File(tmp.root, "ab1.zip"),
            initialManifest = manifestKnown,
            statePersistence = emptyPersist,
            progressRecorder = AudiobookProgressRecorder { _, _, _, _, _, _, _ -> },
            playerFactory = dummyFactory,
            scheduler = dummyScheduler,
            serviceBridge = dummyBridge,
            fallbackProgressProvider = { AudiobookFallbackProgress(chapterIndex = 1, globalSeconds = 15, completed = false) },
        )
        val restoredKnown = ctrlKnown.restoreSavedState()
        assertEquals(1, restoredKnown.trackIndex)
        assertEquals(5_000L, restoredKnown.trackLocalMs)
        assertEquals(15_000L, restoredKnown.globalPositionMs)

        val manifestUnknown = manifestKnown.copy(
            tracks = listOf(
                AudiobookTrack(0, "OEBPS/media/t0.wav", "t0.wav", "audio/wav", 0L, false, "Ch1"),
                AudiobookTrack(1, "OEBPS/media/t1.wav", "t1.wav", "audio/wav", 0L, false, "Ch2"),
                AudiobookTrack(2, "OEBPS/media/t2.wav", "t2.wav", "audio/wav", 10_000L, false, "Ch3"),
            ),
        )
        val ctrlUnknown = LocalAudiobookPlaybackController(
            bookId = "ab2",
            bookFile = File(tmp.root, "ab2.zip"),
            initialManifest = manifestUnknown,
            statePersistence = emptyPersist,
            progressRecorder = AudiobookProgressRecorder { _, _, _, _, _, _, _ -> },
            playerFactory = dummyFactory,
            scheduler = dummyScheduler,
            serviceBridge = dummyBridge,
            fallbackProgressProvider = { AudiobookFallbackProgress(chapterIndex = 2, globalSeconds = 25, completed = false) },
        )
        val restoredUnknown = ctrlUnknown.restoreSavedState()
        assertEquals(2, restoredUnknown.trackIndex)
        assertEquals(2, restoredUnknown.chapterIndex)

        val ctrlUnread = LocalAudiobookPlaybackController(
            bookId = "ab3",
            bookFile = File(tmp.root, "ab3.zip"),
            initialManifest = manifestKnown,
            statePersistence = emptyPersist,
            progressRecorder = AudiobookProgressRecorder { _, _, _, _, _, _, _ -> },
            playerFactory = dummyFactory,
            scheduler = dummyScheduler,
            serviceBridge = dummyBridge,
            fallbackProgressProvider = { AudiobookFallbackProgress(chapterIndex = 0, globalSeconds = 0, completed = false) },
        )
        val restoredUnread = ctrlUnread.restoreSavedState()
        assertEquals(0, restoredUnread.trackIndex)
        assertEquals(0L, restoredUnread.globalPositionMs)
    }

    // --- R878: Saved views merge reserves exact IDs before name fallback ---

    @Test
    fun r878_savedViewsMergeReservesExactIdMatchesBeforeNameFallback() {
        val src = SimpleMemoryStore()
        src.savedViews["v-new"] = SavedLibraryView(
            id = "v-new", name = "Sci-Fi", sortBy = "TITLE", statusFilter = "ALL",
            createdAtMs = 100L, updatedAtMs = 500L,
        )
        src.savedViews["v-keep"] = SavedLibraryView(
            id = "v-keep", name = "Space Opera", sortBy = "RECENT", statusFilter = "READING",
            createdAtMs = 100L, updatedAtMs = 600L,
        )
        val zipFile = File(tmp.root, "views_backup.zip")
        FileOutputStream(zipFile).use { fos ->
            PortableLibraryBackup.exportArchive(src, fos, includePublications = false, appVersion = "6.1.2")
        }

        val dst = SimpleMemoryStore()
        dst.savedViews["v-keep"] = SavedLibraryView(
            id = "v-keep", name = "Sci-Fi", sortBy = "RECENT", statusFilter = "ALL",
            createdAtMs = 100L, updatedAtMs = 200L,
        )
        PortableLibraryBackup.restoreArchive(dst, zipFile, RestoreMode.MERGE)
        assertEquals(2, dst.savedViews.size)
        assertEquals("Sci-Fi", dst.savedViews["v-new"]?.name)
        assertEquals("Space Opera", dst.savedViews["v-keep"]?.name)
    }
}
