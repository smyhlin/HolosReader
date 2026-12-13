package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LocalAudioCacheInvalidationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun baseRecipe(): AudioCacheRecipe = AudioCacheRecipe(
        modelId = "supertonic-v2",
        selectedVoice = "v1",
        adaptiveVoicesEnabled = false,
        speechSpeed = 1.0f,
    )

    private fun writePcm16Wav(file: File, sampleRate: Int = 24000, samples: Int = 2400): Long {
        val dataBytes = samples * 2L
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((36 + dataBytes).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes.toInt())
        }.array()
        FileOutputStream(file).use { out ->
            out.write(hdr)
            out.write(ByteArray(dataBytes.toInt()))
        }
        return dataBytes
    }

    @Test
    fun r643RevisedTextWithIdenticalBlockIdsInvalidatesCacheKeyAndValidation() {
        val dir = tmp.newFolder("offline")
        val blocksNorth = listOf(
            ReaderBlock(index = 0, type = BlockType.HEADING_1, text = "Chapter 1"),
            ReaderBlock(index = 1, type = BlockType.PARAGRAPH, text = "The caravan turned north at dawn."),
        )
        val blocksSouth = listOf(
            ReaderBlock(index = 0, type = BlockType.HEADING_1, text = "Chapter 1"),
            ReaderBlock(index = 1, type = BlockType.PARAGRAPH, text = "The caravan turned south at dawn."),
        )

        // Identical speakable block IDs [0, 1], but different spoken text.
        val spokenNorth = NarrationPlan.spokenBlockIds(blocksNorth)
        val spokenSouth = NarrationPlan.spokenBlockIds(blocksSouth)
        assertEquals(listOf(0, 1), spokenNorth)
        assertEquals(spokenNorth, spokenSouth)

        val digestNorth = AudioCacheRecipe.chapterContentDigest(blocksNorth)
        val digestSouth = AudioCacheRecipe.chapterContentDigest(blocksSouth)
        assertTrue(digestNorth.isNotEmpty())
        assertNotEquals(digestNorth, digestSouth)

        val recipeNorth = baseRecipe().copy(chapterContentDigest = digestNorth)
        val recipeSouth = baseRecipe().copy(chapterContentDigest = digestSouth)
        assertNotEquals(recipeNorth.cacheKeyHex(), recipeSouth.cacheKeyHex())

        // Publish WAV for "north".
        val wavNorth = File(dir, "book1_ch0_${recipeNorth.cacheKeyHex()}.wav")
        val tmpNorth = File(wavNorth.path + ".part")
        val dataBytes = writePcm16Wav(tmpNorth)
        val entries = listOf(
            OfflineAudioCache.BlockEntry(0, 0L, 1200L),
            OfflineAudioCache.BlockEntry(1, 1200L, 1200L),
        )
        assertTrue(
            OfflineAudioCache.publishAtomically(
                tmpWav = tmpNorth,
                entries = entries,
                sampleRate = 24000,
                dataBytes = dataBytes,
                targetWav = wavNorth,
                contentDigest = digestNorth,
            ),
        )

        // Unchanged text reuses cache cleanly.
        assertNotNull(OfflineAudioCache.validate(wavNorth, spokenNorth, digestNorth))

        // After text changes to "south" with identical block IDs:
        // 1. Lookup file for recipeSouth does not exist -> not Ready / Play / Export.
        val wavSouth = File(dir, "book1_ch0_${recipeSouth.cacheKeyHex()}.wav")
        assertNull(OfflineAudioCache.validate(wavSouth, spokenSouth, digestSouth))
        // 2. Even if old wavNorth is passed directly, expectedContentDigest rejects it.
        assertNull(OfflineAudioCache.validate(wavNorth, spokenSouth, digestSouth))

        // Re-rendering for "south" publishes and validates cleanly.
        val tmpSouth = File(wavSouth.path + ".part")
        val dataBytesSouth = writePcm16Wav(tmpSouth)
        assertTrue(
            OfflineAudioCache.publishAtomically(
                tmpWav = tmpSouth,
                entries = entries,
                sampleRate = 24000,
                dataBytes = dataBytesSouth,
                targetWav = wavSouth,
                contentDigest = digestSouth,
            ),
        )
        assertNotNull(OfflineAudioCache.validate(wavSouth, spokenSouth, digestSouth))
    }

    @Test
    fun r643LateWriterFromSupersededGenerationRejectedWithoutOverwritingCurrentCache() {
        val dir = tmp.newFolder("offline-race")
        val blocksNorth = listOf(
            ReaderBlock(index = 0, type = BlockType.PARAGRAPH, text = "North version."),
        )
        val blocksSouth = listOf(
            ReaderBlock(index = 0, type = BlockType.PARAGRAPH, text = "South version."),
        )
        val digestNorth = AudioCacheRecipe.chapterContentDigest(blocksNorth)
        val digestSouth = AudioCacheRecipe.chapterContentDigest(blocksSouth)

        // Simulate active book generation moving from "gen-north" to "gen-south" while old render finishes.
        var confirmedBookGeneration = "gen-north"
        val renderStartedForGen = confirmedBookGeneration

        val targetWav = File(dir, "book1_ch0_shared.wav")
        val tmpLate = File(targetWav.path + ".part")
        val lateBytes = writePcm16Wav(tmpLate)
        val entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 2400L))

        // Meanwhile, chapter replacement commits "gen-south".
        confirmedBookGeneration = "gen-south"

        // Late writer from "gen-north" attempts to publish -> rejected by publishEligibility.
        val publishedLate = OfflineAudioCache.publishAtomically(
            tmpWav = tmpLate,
            entries = entries,
            sampleRate = 24000,
            dataBytes = lateBytes,
            targetWav = targetWav,
            contentDigest = digestNorth,
            publishEligibility = { confirmedBookGeneration == renderStartedForGen },
        )
        assertFalse(publishedLate)
        assertFalse(tmpLate.exists())
        assertFalse(targetWav.exists())
        assertFalse(OfflineAudioCache.readyFileFor(targetWav).exists())

        // Current generation ("gen-south") publishes cleanly.
        val tmpCurrent = File(targetWav.path + ".part")
        val currentBytes = writePcm16Wav(tmpCurrent)
        val publishedCurrent = OfflineAudioCache.publishAtomically(
            tmpWav = tmpCurrent,
            entries = entries,
            sampleRate = 24000,
            dataBytes = currentBytes,
            targetWav = targetWav,
            contentDigest = digestSouth,
            publishEligibility = { confirmedBookGeneration == "gen-south" },
        )
        assertTrue(publishedCurrent)
        assertNotNull(OfflineAudioCache.validate(targetWav, listOf(0), digestSouth))

        // Another late writer from "gen-north" trying to overwrite targetWav is rejected without touching "gen-south".
        val tmpLate2 = File(targetWav.path + ".part")
        val lateBytes2 = writePcm16Wav(tmpLate2, samples = 1200)
        val publishedLate2 = OfflineAudioCache.publishAtomically(
            tmpWav = tmpLate2,
            entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 1200L)),
            sampleRate = 24000,
            dataBytes = lateBytes2,
            targetWav = targetWav,
            contentDigest = digestNorth,
            publishEligibility = { confirmedBookGeneration == renderStartedForGen },
        )
        assertFalse(publishedLate2)
        assertFalse(tmpLate2.exists())
        // "gen-south" cache remains intact and valid.
        val validated = OfflineAudioCache.validate(targetWav, listOf(0), digestSouth)
        assertNotNull(validated)
        assertEquals(2400L, validated!!.totalSamples)
    }

    @Test
    fun r591_failedReplacementPreservesPreviouslyValidLocalChapter() {
        val dir = tmp.newFolder("holos-r591")
        try {
            val targetWav = File(dir, "book1_ch0_recipe.wav")
            val digestV1 = "digest-v1"
            val digestV2 = "digest-v2"

            // Seed valid generation 1 (2400 samples).
            val tmpV1 = File(targetWav.path + ".part")
            val bytesV1 = writePcm16Wav(tmpV1, samples = 2400)
            assertTrue(
                OfflineAudioCache.publishAtomically(
                    tmpWav = tmpV1,
                    entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 2400L)),
                    sampleRate = 24000,
                    dataBytes = bytesV1,
                    targetWav = targetWav,
                    contentDigest = digestV1,
                ),
            )
            assertEquals(2400L, OfflineAudioCache.validate(targetWav, listOf(0), digestV1)!!.totalSamples)

            // 1) Failure during .idx.part write leaves generation 1 intact.
            val tmpFailIdx = File(targetWav.path + ".part")
            val bytesV2 = writePcm16Wav(tmpFailIdx, samples = 4800)
            val errIdx = runCatching {
                OfflineAudioCache.publishAtomicallyInternal(
                    tmpWav = tmpFailIdx,
                    entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 4800L)),
                    sampleRate = 24000,
                    dataBytes = bytesV2,
                    targetWav = targetWav,
                    contentDigest = digestV2,
                    writeTextFile = { file, text ->
                        if (file.name.endsWith(".idx.part")) throw java.io.IOException("disk full on idx")
                        file.writeText(text, Charsets.UTF_8)
                    },
                )
            }.exceptionOrNull()
            assertNotNull(errIdx)
            assertEquals(2400L, OfflineAudioCache.validate(targetWav, listOf(0), digestV1)!!.totalSamples)

            // 2) Failure during .ready.part write leaves generation 1 intact.
            val tmpFailReadyWrite = File(targetWav.path + ".part")
            writePcm16Wav(tmpFailReadyWrite, samples = 4800)
            val errReadyWrite = runCatching {
                OfflineAudioCache.publishAtomicallyInternal(
                    tmpWav = tmpFailReadyWrite,
                    entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 4800L)),
                    sampleRate = 24000,
                    dataBytes = bytesV2,
                    targetWav = targetWav,
                    contentDigest = digestV2,
                    writeTextFile = { file, text ->
                        if (file.name.endsWith(".ready.part")) throw java.io.IOException("disk full on ready")
                        file.writeText(text, Charsets.UTF_8)
                    },
                )
            }.exceptionOrNull()
            assertNotNull(errReadyWrite)
            assertEquals(2400L, OfflineAudioCache.validate(targetWav, listOf(0), digestV1)!!.totalSamples)

            // 3) Failure during .idx.part rename rolls back to generation 1 cleanly.
            val tmpFailRename = File(targetWav.path + ".part")
            writePcm16Wav(tmpFailRename, samples = 4800)
            val errRename = runCatching {
                OfflineAudioCache.publishAtomicallyInternal(
                    tmpWav = tmpFailRename,
                    entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 4800L)),
                    sampleRate = 24000,
                    dataBytes = bytesV2,
                    targetWav = targetWav,
                    contentDigest = digestV2,
                    moveFile = { src, dst ->
                        if (src.name.endsWith(".idx.part")) false else src.renameTo(dst)
                    },
                )
            }.exceptionOrNull()
            assertNotNull(errRename)
            assertEquals(2400L, OfflineAudioCache.validate(targetWav, listOf(0), digestV1)!!.totalSamples)

            // 4) Failure during .ready.part rename rolls back to generation 1 cleanly.
            val tmpFailReadyRename = File(targetWav.path + ".part")
            writePcm16Wav(tmpFailReadyRename, samples = 4800)
            val errReadyRename = runCatching {
                OfflineAudioCache.publishAtomicallyInternal(
                    tmpWav = tmpFailReadyRename,
                    entries = listOf(OfflineAudioCache.BlockEntry(0, 0L, 4800L)),
                    sampleRate = 24000,
                    dataBytes = bytesV2,
                    targetWav = targetWav,
                    contentDigest = digestV2,
                    moveFile = { src, dst ->
                        if (src.name.endsWith(".ready.part")) false else src.renameTo(dst)
                    },
                )
            }.exceptionOrNull()
            assertNotNull(errReadyRename)
            assertEquals(2400L, OfflineAudioCache.validate(targetWav, listOf(0), digestV1)!!.totalSamples)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r595_localSaveOperationBindsRunningOverlayAndCompletionToCapturedChapter() {
        val opA = com.holos.reader.ui.LocalSaveOperation(
            operationId = 7L,
            bookId = "book1",
            chapterIndex = 0,
            chapterLabel = "Chapter 1",
            speed = 1.0f,
            totalBlocks = 10,
            completedBlocks = 4,
        )

        // While viewing A, running overlay shows A's progress and plain Stop.
        val (subA, badgeA) = com.holos.reader.ui.formatLocalSaveRunningOverlay(
            op = opA, visibleBookId = "book1", visibleChapterIndex = 0, english = true,
        )
        assertTrue(subA.contains("40%") && subA.contains("4/10"))
        assertEquals("Stop", badgeA)

        // While viewing unsaved chapter B, running overlay identifies A and labels the Stop target.
        val (subB, badgeB) = com.holos.reader.ui.formatLocalSaveRunningOverlay(
            op = opA, visibleBookId = "book1", visibleChapterIndex = 1, english = true,
        )
        assertTrue(subB.contains("another chapter") && subB.contains("Chapter 1"))
        assertEquals("Stop Ch. 1", badgeB)

        // Completion for A applies ONLY when A is visible with matching speed and local mode.
        assertTrue(
            com.holos.reader.ui.shouldApplyLocalSaveCompletionToVisible(
                op = opA, latestOperationId = 7L,
                visibleBookId = "book1", visibleChapterIndex = 0, visibleSpeed = 1.0f, visibleRemote = false,
            ),
        )
        assertFalse(
            com.holos.reader.ui.shouldApplyLocalSaveCompletionToVisible(
                op = opA, latestOperationId = 7L,
                visibleBookId = "book1", visibleChapterIndex = 1, visibleSpeed = 1.0f, visibleRemote = false,
            ),
        )
        assertFalse(
            com.holos.reader.ui.shouldApplyLocalSaveCompletionToVisible(
                op = opA, latestOperationId = 7L,
                visibleBookId = "book1", visibleChapterIndex = 0, visibleSpeed = 1.5f, visibleRemote = false,
            ),
        )
        assertFalse(
            com.holos.reader.ui.shouldApplyLocalSaveCompletionToVisible(
                op = opA, latestOperationId = 7L,
                visibleBookId = "book1", visibleChapterIndex = 0, visibleSpeed = 1.0f, visibleRemote = true,
            ),
        )
        assertFalse(
            com.holos.reader.ui.shouldApplyLocalSaveCompletionToVisible(
                op = opA, latestOperationId = 8L,
                visibleBookId = "book1", visibleChapterIndex = 0, visibleSpeed = 1.0f, visibleRemote = false,
            ),
        )
    }

    @Test
    fun r587_pinnedPreviousDownloadKeepsFixedRateAndNeverRestartsOnSpeedChange() {
        // Playing a pinned previous download must keep fixed-rate playback without restarting.
        assertEquals(
            TtsSpeedChangeAction.KEEP_FIXED_RATE_PLAYBACK,
            resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = false,
                isTtsPlaying = true,
                isTtsPaused = false,
                isPinnedOfflinePlayback = true,
            ),
        )
        assertEquals(
            TtsSpeedChangeAction.KEEP_FIXED_RATE_PLAYBACK,
            resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = false,
                isTtsPlaying = true,
                isTtsPaused = true,
                isPinnedOfflinePlayback = true,
            ),
        )
        // MediaSession and UI report 1.0x fixed rate for pinned previous downloads, never 2.0x.
        assertEquals(1.0f, resolveEffectivePlaybackSpeed(isPinnedFixedRate = true, preferredSpeed = 2.0f), 0.0001f)
        assertEquals(1.0f, resolveEffectivePlaybackSpeed(isPinnedFixedRate = true, preferredSpeed = 0.8f), 0.0001f)

        // Ordinary live TTS still honors speed changes and advertises the selected speed.
        assertEquals(
            TtsSpeedChangeAction.RESTART_LIVE_AT_ACTIVE_BLOCK,
            resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = false,
                isTtsPlaying = true,
                isTtsPaused = false,
                isPinnedOfflinePlayback = false,
            ),
        )
        assertEquals(
            TtsSpeedChangeAction.STOP_PAUSED_LIVE_TTS,
            resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = false,
                isTtsPlaying = true,
                isTtsPaused = true,
                isPinnedOfflinePlayback = false,
            ),
        )
        assertEquals(2.0f, resolveEffectivePlaybackSpeed(isPinnedFixedRate = false, preferredSpeed = 2.0f), 0.0001f)

        // Media overlay still routes speed changes directly to the overlay player.
        assertEquals(
            TtsSpeedChangeAction.APPLY_MEDIA_OVERLAY_SPEED,
            resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = true,
                isTtsPlaying = false,
                isTtsPaused = false,
                isPinnedOfflinePlayback = false,
            ),
        )
        // Idle state does not trigger playback.
        assertEquals(
            TtsSpeedChangeAction.IDLE_NO_PLAYBACK,
            resolveTtsSpeedChangeAction(
                isMediaOverlayPlaying = false,
                isTtsPlaying = false,
                isTtsPaused = false,
                isPinnedOfflinePlayback = false,
            ),
        )
    }

    @Test
    fun r609_idleSpeedChangeClearsStaleReadyAndGuardsDelayedOldLookup() {
        val state = com.holos.reader.ui.OfflineAvailabilityLookupState()

        // Initial 1.0x lookup finds saved audio -> Ready = true.
        val key1x = "book1:0:speed=1.0"
        val gen1 = requireNotNull(state.beginLookup(key1x))
        assertFalse(state.ready)
        assertTrue(state.completeLookup(gen1, key1x, isReady = true, priorOffline = null))
        assertTrue(state.ready)

        // Cancelled drag / same-speed refresh keeps Ready intact without starting a new lookup.
        assertEquals(null, state.beginLookup(key1x))
        assertTrue(state.ready)

        // Committing 2.0x while idle immediately clears stale Ready while 2.0x validation runs.
        val key2x = "book1:0:speed=2.0"
        val gen2 = requireNotNull(state.beginLookup(key2x))
        assertFalse(state.ready)

        // A delayed 1.0x lookup completing after the 2.0x switch is rejected and cannot set Ready.
        assertFalse(state.completeLookup(gen1, key1x, isReady = true, priorOffline = null))
        assertFalse(state.ready)

        // 2.0x lookup completes with miss -> stays not Ready.
        assertTrue(state.completeLookup(gen2, key2x, isReady = false, priorOffline = null))
        assertFalse(state.ready)

        // Switching back to 1.0x starts a fresh generation and restores Ready.
        val gen3 = requireNotNull(state.beginLookup(key1x))
        assertFalse(state.ready)
        // Even an older generation for the same 1.0x key cannot apply to gen3.
        assertFalse(state.completeLookup(gen1, key1x, isReady = false, priorOffline = null))
        assertTrue(state.completeLookup(gen3, key1x, isReady = true, priorOffline = null))
        assertTrue(state.ready)

        // Time estimate recalculates strictly with the selected speed (2.0x halves remaining time vs 1.0x).
        val blocks = listOf(
            ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "One two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen twenty."),
        )
        val timeline = ChapterTimeline(blocks)
        val (_, rem1x) = timeline.estimateElapsedRemainingSec(0, 1.0f)
        val (_, rem2x) = timeline.estimateElapsedRemainingSec(0, 2.0f)
        assertTrue("Expected 2.0x remaining ($rem2x) < 1.0x remaining ($rem1x)", rem2x < rem1x)
    }
}
