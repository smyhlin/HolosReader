package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unit tests for Batch 3 Milestone 4 (#53).
 */
class Batch3Milestone4Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun createValidChapter(dir: File, bookId: String, ch: Int, recipeHex: String): File {
        val wav = File(dir, "${bookId}_ch${ch}_${recipeHex}.wav")
        val dataBytes = 20L
        val hdr = ByteArray(44)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt((36L + dataBytes).toInt())
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(24000)
        bb.putInt(48000)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes.toInt())
        wav.outputStream().use { out ->
            out.write(hdr)
            out.write(ByteArray(dataBytes.toInt()))
        }
        OfflineAudioCache.indexFileFor(wav).writeText("0\t0\t5\n")
        OfflineAudioCache.readyFileFor(wav).writeText("version=2\nsampleRate=24000\ndataBytes=$dataBytes\nblockCount=1\n")
        return wav
    }

    @Test
    fun `offline storage manager groups by book, separates stale vs valid, and skips active files (#53)`() {
        val dir = tmp.newFolder("offline_chapters")
        val curRecipe = "abcdef012345"
        val oldRecipe = "000000000001"

        val b1Valid = createValidChapter(dir, "book1", 0, curRecipe)
        val b1Stale = createValidChapter(dir, "book1", 1, oldRecipe)
        val b2Valid = createValidChapter(dir, "book2", 0, curRecipe)
        val b2Broken = File(dir, "book2_ch1_${curRecipe}.wav.part").apply { writeBytes(ByteArray(100)) }

        val scan = OfflineStorageManager.scan(listOf(dir), currentRecipeHex = curRecipe)
        assertEquals(2, scan.size)
        val s1 = scan.first { it.bookId == "book1" }
        val s2 = scan.first { it.bookId == "book2" }
        assertEquals(1, s1.validChapterCount)
        assertTrue(s1.validBytes > 0L)
        assertTrue(s1.staleBytes > 0L)
        assertEquals(1, s2.validChapterCount)
        assertEquals(100L, s2.staleBytes)

        // Prune stale must remove b1Stale + b2Broken while preserving b1Valid and b2Valid
        val pruned = OfflineStorageManager.pruneStale(listOf(dir), currentRecipeHex = curRecipe)
        assertTrue(pruned.freedBytes > 0L)
        assertTrue(b1Valid.exists())
        assertFalse(b1Stale.exists())
        assertTrue(b2Valid.exists())
        assertFalse(b2Broken.exists())

        // Mark b2Valid as active -> clearAll must skip it and delete only b1Valid
        OfflineStorageManager.acquireRead(b2Valid)!!.use {
            val cleared = OfflineStorageManager.clearAll(listOf(dir))
            assertFalse(b1Valid.exists())
            assertTrue("Active file must NOT be deleted", b2Valid.exists())
            assertEquals(3, cleared.skippedActiveFiles)
        }

        // Simulated deletion failure must be reported accurately
        val failRes = OfflineStorageManager.deleteBook(listOf(dir), "book2", deleter = { false })
        assertEquals(0L, failRes.freedBytes)
        assertEquals(3, failRes.failedFiles)
        assertTrue(b2Valid.exists())
    }
    @Test
    fun activeGenerationSurvivesRemovalUntilTheLastReaderCloses() {
        val dir = tmp.newFolder()
        val wav = createValidChapter(dir, "book", 0, "abcdef")
        val first = OfflineStorageManager.acquireRead(wav)!!
        val second = OfflineStorageManager.acquireRead(wav)!!
        try {
            first.close()
            first.close()
            assertEquals(null, OfflineStorageManager.acquireWrite(wav))
            val result = OfflineStorageManager.deleteBook(listOf(dir), "book", protectedWavPaths = emptySet())
            assertEquals(3, result.skippedActiveFiles)
            assertTrue(wav.isFile)
        } finally {
            first.close()
            second.close()
        }
        OfflineStorageManager.acquireWrite(wav)!!.use {
            assertEquals(null, OfflineStorageManager.acquireRead(wav))
            assertEquals(null, OfflineStorageManager.acquireWrite(wav))
            assertEquals(3, OfflineStorageManager.clearAll(listOf(dir)).skippedActiveFiles)
        }
        assertEquals(3, OfflineStorageManager.clearAll(listOf(dir)).deletedFiles)
        assertFalse(wav.exists())
    }

    @Test
    fun prunePreservesCurrentGenerationThatCompletesAfterScan() {
        val dir = tmp.newFolder()
        val malformed = File(dir, "book_ch0_abcdef.wav").apply { writeText("old incomplete") }
        val publishing = File(dir, "book_ch1_abcdef.wav").apply { writeText("incomplete") }
        assertTrue(malformed.setLastModified(1_000L))
        assertTrue(publishing.setLastModified(2_000L))

        val result = OfflineStorageManager.pruneStale(listOf(dir), currentRecipeHex = "abcdef", deleter = { file ->
            if (file == malformed) {
                OfflineStorageManager.acquireWrite(publishing)!!.use {
                    createValidChapter(dir, "book", 1, "abcdef")
                }
            }
            file.delete()
        })
        assertEquals(1, result.deletedFiles)
        assertTrue(OfflineAudioCache.validate(publishing) != null)
    }

    @Test
    fun r652_pruneStalePreservesServerSavedChapterThatCommitsBetweenScanAndDelete() {
        val dir = tmp.newFolder()
        val serverRecipe = "a".repeat(80)
        val localCurrentRecipe = "abcdef"
        val staleLocal = File(dir, "book_ch0_000000.wav").apply { writeText("old local") }
        val committingServer = File(dir, "book_ch1_${serverRecipe}.wav").apply { writeText("incomplete") }
        val abandonedServer = File(dir, "book_ch2_${serverRecipe}.wav").apply { writeText("abandoned") }
        assertTrue(staleLocal.setLastModified(1_000L))
        assertTrue(committingServer.setLastModified(2_000L))
        assertTrue(abandonedServer.setLastModified(3_000L))

        val result = OfflineStorageManager.pruneStale(
            directories = listOf(dir),
            currentRecipeHex = localCurrentRecipe,
            deleter = { file ->
                if (file == staleLocal) {
                    OfflineStorageManager.acquireWrite(committingServer)!!.use {
                        createValidChapter(dir, "book", 1, serverRecipe)
                    }
                }
                file.delete()
            },
        )
        assertEquals(2, result.deletedFiles)
        assertFalse(staleLocal.exists())
        assertFalse(abandonedServer.exists())
        assertTrue(OfflineAudioCache.validate(committingServer) != null)

        // deleteBook (preserveNewlyValid = false) still removes the valid server-saved chapter
        val delBook = OfflineStorageManager.deleteBook(listOf(dir), "book")
        assertTrue(delBook.deletedFiles >= 3)
        assertFalse(committingServer.exists())
    }

    @Test
    fun r653_timingSidecarGroupedWithValidChapterSurvivesPruneAndDeletedWithBook() {
        val dir = tmp.newFolder()
        val curRecipe = "abcdef"
        val validWav = createValidChapter(dir, "book1", 0, curRecipe)
        val timingSidecar = File(dir, "${validWav.name}.timing.v1.json").apply {
            writeText("""{"version":1,"spans":[]}""")
        }
        val legacyWav = createValidChapter(dir, "book1", 1, curRecipe)
        val detachedTiming = File(dir, "book1_ch9_${curRecipe}.wav.timing.v1.json").apply {
            writeText("""{"version":1,"spans":[]}""")
        }

        val scan = OfflineStorageManager.scan(listOf(dir), currentRecipeHex = curRecipe)
        val book = scan.single { it.bookId == "book1" }
        assertEquals(2, book.validChapterCount)
        assertEquals(detachedTiming.length(), book.staleBytes)
        assertTrue(book.totalBytes >= validWav.length() + timingSidecar.length() + legacyWav.length() + detachedTiming.length())

        // Idle pruneStale removes only detachedTiming, preserving valid timingSidecar and legacyWav
        val pruned = OfflineStorageManager.pruneStale(listOf(dir), currentRecipeHex = curRecipe)
        assertEquals(1, pruned.deletedFiles)
        assertFalse(detachedTiming.exists())
        assertTrue(timingSidecar.exists())
        assertTrue(validWav.exists())
        assertTrue(legacyWav.exists())

        // deleteBook removes timingSidecar together with its chapter, respecting active read lease
        OfflineStorageManager.acquireRead(validWav)!!.use {
            val leasedDel = OfflineStorageManager.deleteBook(listOf(dir), "book1")
            assertEquals(4, leasedDel.skippedActiveFiles)
            assertTrue(timingSidecar.exists())
            assertFalse(legacyWav.exists())
        }
        val finalDel = OfflineStorageManager.deleteBook(listOf(dir), "book1")
        assertEquals(4, finalDel.deletedFiles)
        assertFalse(timingSidecar.exists())
        assertFalse(validWav.exists())
    }

    @Test
    fun r658_pruneStalePreservesCurrentLocalChapterDigestRendersAndDeletesObsolete() {
        val dir = tmp.newFolder()
        val baseRecipe = AudioCacheRecipe(
            modelId = "uk-v1",
            selectedVoice = "voice-a",
            adaptiveVoicesEnabled = false,
            speechSpeed = 1.0f,
        )
        val obsoleteBase = baseRecipe.copy(selectedVoice = "voice-old")
        val digestCh0 = AudioCacheRecipe.chapterContentDigest(
            listOf(com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Перший розділ")),
        )
        val digestCh1 = AudioCacheRecipe.chapterContentDigest(
            listOf(com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Другий розділ")),
        )
        val digestCh0Updated = AudioCacheRecipe.chapterContentDigest(
            listOf(com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Оновлений перший розділ")),
        )

        val ch0Key = baseRecipe.copy(chapterContentDigest = digestCh0).cacheKeyHex()
        val ch1Key = baseRecipe.copy(chapterContentDigest = digestCh1).cacheKeyHex()
        val obsoleteKey = obsoleteBase.copy(chapterContentDigest = digestCh0).cacheKeyHex()
        val baseHex = baseRecipe.cacheKeyHex()

        fun publishLocalChapter(chIdx: Int, keyHex: String, digest: String, manifestBaseHex: String?): File {
            val target = File(dir, "book1_ch${chIdx}_${keyHex}.wav")
            val tmpWav = File(dir, "tmp_${chIdx}_${keyHex}.wav")
            val dataBytes = 2400L
            val hdr = ByteArray(44)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray(Charsets.US_ASCII))
            bb.putInt((36L + dataBytes).toInt())
            bb.put("WAVE".toByteArray(Charsets.US_ASCII))
            bb.put("fmt ".toByteArray(Charsets.US_ASCII))
            bb.putInt(16)
            bb.putShort(1)
            bb.putShort(1)
            bb.putInt(24000)
            bb.putInt(48000)
            bb.putShort(2)
            bb.putShort(16)
            bb.put("data".toByteArray(Charsets.US_ASCII))
            bb.putInt(dataBytes.toInt())
            tmpWav.outputStream().use { out ->
                out.write(hdr)
                out.write(ByteArray(dataBytes.toInt()) { 1 })
            }
            val ok = OfflineAudioCache.publishAtomically(
                tmpWav = tmpWav,
                entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 1200L)),
                sampleRate = 24000,
                dataBytes = dataBytes,
                targetWav = target,
                contentDigest = digest,
                baseRecipeHex = manifestBaseHex,
            )
            assertTrue(ok)
            return target
        }

        // ch0 has explicit baseRecipeHex in manifest; ch1 simulates pre-fix render (contentDigest only)
        val ch0Wav = publishLocalChapter(0, ch0Key, digestCh0, baseHex)
        val ch1Wav = publishLocalChapter(1, ch1Key, digestCh1, null)
        val oldWav = publishLocalChapter(0, obsoleteKey, digestCh0, obsoleteBase.cacheKeyHex())

        // With currentRecipe + baseHex (as Settings passes), BOTH ch0 and ch1 are current; only oldWav is stale
        val scan = OfflineStorageManager.scan(listOf(dir), currentRecipeHex = baseHex, currentRecipe = baseRecipe)
        val book = scan.single { it.bookId == "book1" }
        assertEquals(2, book.validChapterCount)
        val oldGroupBytes = book.generations.single { it.recipeHex == obsoleteKey }.totalBytes
        assertEquals(oldGroupBytes, book.staleBytes)

        // Prune Stale deletes ONLY obsolete render, preserving both ch0 and ch1
        val pruned = OfflineStorageManager.pruneStale(listOf(dir), currentRecipeHex = baseHex, currentRecipe = baseRecipe)
        assertEquals(3, pruned.deletedFiles)
        assertFalse(oldWav.exists())
        assertTrue(ch0Wav.exists())
        assertTrue(ch1Wav.exists())
        assertTrue(OfflineAudioCache.validate(ch0Wav, expectedContentDigest = digestCh0) != null)
        assertTrue(OfflineAudioCache.validate(ch1Wav, expectedContentDigest = digestCh1) != null)

        // After text replacement with unchanged block IDs, old audio cannot validate for new digest; replacement survives prune
        assertTrue(OfflineAudioCache.validate(ch0Wav, expectedContentDigest = digestCh0Updated) == null)
        val ch0UpdatedKey = baseRecipe.copy(chapterContentDigest = digestCh0Updated).cacheKeyHex()
        val ch0UpdatedWav = publishLocalChapter(0, ch0UpdatedKey, digestCh0Updated, baseHex)
        val pruned2 = OfflineStorageManager.pruneStale(listOf(dir), currentRecipeHex = baseHex, currentRecipe = baseRecipe)
        assertEquals(0, pruned2.deletedFiles)
        assertTrue(OfflineAudioCache.validate(ch0UpdatedWav, expectedContentDigest = digestCh0Updated) != null)

        // Explicit book deletion still deletes all remaining chapters
        val del = OfflineStorageManager.deleteBook(listOf(dir), "book1")
        assertEquals(9, del.deletedFiles)
        assertFalse(ch0Wav.exists())
        assertFalse(ch1Wav.exists())
        assertFalse(ch0UpdatedWav.exists())
    }

}
