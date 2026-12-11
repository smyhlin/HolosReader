package com.holos.reader

import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BackupActivityEntry
import com.holos.reader.epub.BackupAnnotationEntry
import com.holos.reader.epub.BackupAnnotationSyncIdentity
import com.holos.reader.epub.BackupBookEntry
import com.holos.reader.epub.BackupBookmarkEntry
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.LibraryBackupStore
import com.holos.reader.epub.LibraryBackupTxn
import com.holos.reader.epub.PortableLibraryBackup
import com.holos.reader.epub.ReadingStatus
import com.holos.reader.epub.RestoreMode
import com.holos.reader.tts.LiveTimedFrameDemuxInputStream
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineStorageManager
import com.holos.reader.tts.TimingCapability
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneCEIntegrityTest {

    private fun writeValidWavGeneration(dir: File, namePrefix: String): File {
        val targetWav = File(dir, "$namePrefix.wav")
        val tmpWav = File(dir, "$namePrefix.wav.part")
        // Minimal valid 24kHz mono PCM16 WAV (100 samples = 200 bytes data)
        val pcmBytes = 200
        val hdr = ByteBuffer.allocate(44 + pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + pcmBytes)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1) // PCM
        hdr.putShort(1) // mono
        hdr.putInt(24000)
        hdr.putInt(24000 * 2)
        hdr.putShort(2)
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(pcmBytes)
        tmpWav.writeBytes(hdr.array())
        OfflineAudioCache.publishAtomically(
            tmpWav = tmpWav,
            entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 100L)),
            sampleRate = 24000,
            dataBytes = pcmBytes.toLong(),
            targetWav = targetWav,
        )
        return targetWav
    }

    @Test
    fun r401_pruneStalePreservesValidServerSavedChaptersAndPrunesStaleLocalGenerations() {
        val dir = Files.createTempDirectory("r401_cache").toFile()
        try {
            val localCurrentRecipe = "1111222233334444"
            val localStaleRecipe = "aaaabbbbccccdddd"
            val remoteChapterRecipe80 = "a".repeat(40) + "b".repeat(40)
            val remoteEmotionRecipe72 = "c".repeat(40) + "d".repeat(32)

            val localCurrentWav = writeValidWavGeneration(dir, "book1_ch0_$localCurrentRecipe")
            val localStaleWav = writeValidWavGeneration(dir, "book1_ch1_$localStaleRecipe")
            val remoteValidWav = writeValidWavGeneration(dir, "book1_ch2_$remoteChapterRecipe80")
            val remoteEmotionValidWav = writeValidWavGeneration(dir, "book1_ch3_$remoteEmotionRecipe72")
            // Invalid remote file (no ready/idx sidecar) must still be pruned
            val remoteBrokenWav = File(dir, "book1_ch4_${"e".repeat(80)}.wav").apply { writeBytes(ByteArray(32)) }

            val res = OfflineStorageManager.pruneStale(listOf(dir), currentRecipeHex = localCurrentRecipe)
            assertTrue("Expected stale local + broken remote files deleted", res.deletedFiles >= 4)
            assertTrue("Current local chapter must survive", localCurrentWav.exists())
            assertFalse("Stale local chapter must be pruned", localStaleWav.exists())
            assertTrue("Valid server-saved ReaderChapterCache chapter must survive (#401)", remoteValidWav.exists())
            assertTrue("Valid server-saved ReaderEmotionCache chapter must survive (#401)", remoteEmotionValidWav.exists())
            assertFalse("Broken incomplete remote chapter must be pruned", remoteBrokenWav.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r391_reclaimAbandonedStagingRemovesOrphansAndPreservesActiveWriterAndPublishedAudio() {
        val dir = Files.createTempDirectory("r391_staging").toFile()
        try {
            val published = writeValidWavGeneration(dir, "book2_ch0_${"f".repeat(80)}")
            val abandonedAudio = File(dir, ".reader-audio-orphan1").apply {
                mkdirs()
                File(this, "partial.wav").writeBytes(ByteArray(1024))
            }
            val abandonedEmotion = File(dir, ".reader-emotion-orphan2").apply {
                mkdirs()
                File(this, "partial.wav").writeBytes(ByteArray(2048))
            }
            val activeWriter = File(dir, ".reader-audio-active3").apply {
                mkdirs()
                File(this, "inflight.wav").writeBytes(ByteArray(512))
            }

            OfflineStorageManager.acquireStagingDir(activeWriter).use {
                val res = OfflineStorageManager.reclaimAbandonedStaging(listOf(dir))
                assertEquals(2, res.deletedFiles)
                assertEquals(1, res.skippedActiveFiles)
                assertEquals(3072L, res.freedBytes)
                assertFalse("Abandoned .reader-audio-* dir must be deleted", abandonedAudio.exists())
                assertFalse("Abandoned .reader-emotion-* dir must be deleted", abandonedEmotion.exists())
                assertTrue("Active staging dir must be preserved", activeWriter.exists())
                assertTrue("Published generation must be preserved", published.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r386_and_r366_backupExportsAndRestores2000AnnotationsAndDisclosesGlossaryVocabularyOmissions() {
        assertTrue(
            "R366: DOCUMENTED_EXCLUSIONS must disclose glossary omissions",
            "glossary_entries_and_facts" in PortableLibraryBackup.DOCUMENTED_EXCLUSIONS,
        )
        assertTrue(
            "R366: DOCUMENTED_EXCLUSIONS must disclose vocabulary omissions",
            "vocabulary_cards_and_review_history" in PortableLibraryBackup.DOCUMENTED_EXCLUSIONS,
        )

        val annotations = (1..2000).map { i ->
            BackupAnnotationEntry(
                bookId = "b1",
                bookContentSha256 = "0".repeat(64),
                kind = AnnotationKind.NOTE,
                colorHex = "#FFE066",
                noteText = "Synthetic annotation note #$i with Cyrillic текст",
                quote = "Quote #$i",
                spineIndex = i % 10,
                blockIndex = i % 50,
                startOffset = 0,
                endOffset = 10,
                locatorJson = null,
                createdAtMs = 1000L + i,
                updatedAtMs = 2000L + i,
            )
        }
        val book = BackupBookEntry(
            id = "b1",
            contentSha256 = "0".repeat(64),
            title = "Large Annotated Book",
            author = "Author",
            fileName = "book.epub",
            chapterCount = 10,
            lastChapterIndex = 2,
            lastBlockIndex = 5,
            status = ReadingStatus.READING,
            readingTimeSec = 3600L,
            addedAtMs = 1000L,
            lastReadAtMs = 5000L,
        )

        class MemBackupStore(
            val books: MutableList<BackupBookEntry> = mutableListOf(),
            val exportedAnnots: MutableList<BackupAnnotationEntry> = mutableListOf(),
            val restoredAnnots: MutableList<BookAnnotation> = mutableListOf(),
        ) : LibraryBackupStore {
            override fun snapshotBooks() = books.toList()
            override fun snapshotBookmarks() = emptyList<BackupBookmarkEntry>()
            override fun snapshotAnnotations() = exportedAnnots.toList()
            override fun snapshotReadingActivity() = emptyList<BackupActivityEntry>()
            override fun snapshotSafePreferences(): Map<String, Any> = mapOf("theme" to "DARK")
            override fun readPublicationBytes(bookId: String) = null
            override fun applySafePreferences(prefs: Map<String, Any>) {}
            override fun runInTransaction(block: (LibraryBackupTxn) -> Unit) {
                block(object : LibraryBackupTxn {
                    override fun clearAllData() { books.clear(); restoredAnnots.clear() }
                    override fun findBookBySha256OrId(contentSha256: String?, id: String) =
                        books.firstOrNull { (contentSha256 != null && it.contentSha256 == contentSha256) || it.id == id }
                    override fun insertBook(entry: BackupBookEntry) { books.add(entry) }
                    override fun updateBook(entry: BackupBookEntry) {
                        books.removeAll { it.id == entry.id }
                        books.add(entry)
                    }
                    override fun hasPublicationFile(bookId: String) = false
                    override fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray) {}
                    override fun listBookmarksForBook(bookId: String) = emptyList<BackupBookmarkEntry>()
                    override fun insertBookmark(bookId: String, entry: BackupBookmarkEntry) {}
                    override fun listUnlinkedAnnotationsForBook(bookId: String) = restoredAnnots.filter { it.bookId == bookId }
                    override fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation? =
                        error("Expected only unlinked annotations")
                    override fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity): Boolean =
                        error("Expected only unlinked annotations")
                    override fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?) {
                        check(syncIdentity == null)
                        restoredAnnots.add(ann)
                    }
                    override fun updateAnnotation(ann: BookAnnotation) = error("Expected only unlinked annotations")
                    override fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean) {}
                })
            }
        }

        val srcStore = MemBackupStore(mutableListOf(book), annotations.toMutableList())
        val zipFile = Files.createTempFile("r386_2000_notes", ".zip").toFile()
        try {
            zipFile.outputStream().use { out ->
                val manifest = PortableLibraryBackup.exportArchive(srcStore, out, includePublications = false)
                assertEquals(2000, manifest.annotationCount)
            }
            val preview = PortableLibraryBackup.inspectArchive(zipFile)
            assertEquals(2000, preview.manifest.annotationCount)

            val dstMerge = MemBackupStore()
            PortableLibraryBackup.restoreArchive(dstMerge, zipFile, RestoreMode.MERGE)
            assertEquals(2000, dstMerge.restoredAnnots.size)

            val dstReplace = MemBackupStore()
            PortableLibraryBackup.restoreArchive(dstReplace, zipFile, RestoreMode.REPLACE)
            assertEquals(2000, dstReplace.restoredAnnots.size)
        } finally {
            zipFile.delete()
        }
    }

    @Test
    fun r383_framedDemuxDistinguishesMissingTimingEndFromPresentTimingEnd() {
        fun frame(type: Int, payload: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.BIG_ENDIAN)
            buf.put(type.toByte())
            buf.putInt(payload.size)
            buf.put(payload)
            return buf.array()
        }

        val audioChunk = ByteArray(16) { 1 }
        // Case 1: Clean EOF after audio frame WITHOUT TIMING_END -> sawTimingEndFrame must be false!
        val truncatedWire = frame(TimingCapability.LIVE_FRAME_AUDIO, audioChunk)
        val demuxMissingEnd = LiveTimedFrameDemuxInputStream(
            raw = ByteArrayInputStream(truncatedWire),
            onSpanFrame = {},
            onEndFrame = {},
        )
        val readBytes = demuxMissingEnd.readBytes()
        assertEquals(16, readBytes.size)
        assertFalse("Missing TIMING_END must leave sawTimingEndFrame == false", demuxMissingEnd.sawTimingEndFrame)

        // Case 2: Valid audio frame followed by TIMING_END -> sawTimingEndFrame must be true!
        val completeWire = ByteArrayOutputStream().apply {
            write(frame(TimingCapability.LIVE_FRAME_AUDIO, audioChunk))
            write(frame(TimingCapability.LIVE_FRAME_TIMING_END, """{"totalFrames":8,"speechFrames":8,"spanCount":0,"sampleRate":24000}""".toByteArray()))
        }.toByteArray()
        var sawEndCallback = false
        val demuxWithEnd = LiveTimedFrameDemuxInputStream(
            raw = ByteArrayInputStream(completeWire),
            onSpanFrame = {},
            onEndFrame = { sawEndCallback = true },
        )
        assertEquals(16, demuxWithEnd.readBytes().size)
        assertTrue("Present TIMING_END must set sawTimingEndFrame == true", demuxWithEnd.sawTimingEndFrame)
        assertTrue(sawEndCallback)
    }
}
