package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.remote.ReaderAdaptivePlan
import com.holos.reader.remote.CONTEXTUAL_STRESS_FP32_PROFILE
import com.holos.reader.remote.ReaderContextualStressProfile
import com.holos.reader.remote.ReaderEmotionProfile
import com.holos.reader.remote.ReaderFlashSrProfile
import com.holos.reader.remote.ReaderSingleVoiceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin

class NarrationExportCoordinatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun spokenBlocks(vararg texts: String): List<ReaderBlock> =
        texts.mapIndexed { idx, text ->
            ReaderBlock(index = idx, type = BlockType.PARAGRAPH, text = text)
        }

    private fun silentBlocks(): List<ReaderBlock> = listOf(
        ReaderBlock(index = 0, type = BlockType.IMAGE, text = "", imageEntryPath = "images/cover.jpg"),
        ReaderBlock(index = 1, type = BlockType.HR, text = ""),
    )

    private fun writeReadyChapter(
        dir: File,
        bookId: String,
        chapterIndex: Int,
        blocks: List<ReaderBlock>,
        isRemote: Boolean = false,
        sampleRate: Int = 24_000,
        durationMs: Long = 1_000L,
    ): File {
        val totalSamples = (sampleRate * durationMs) / 1000L
        val dataBytes = totalSamples * 2L
        val tmpWav = File(dir, "tmp_${bookId}_ch${chapterIndex}.wav.part")
        tmpWav.outputStream().buffered().use { out ->
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt((36L + dataBytes).toInt())
            hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
            hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
            hdr.putInt(16)
            hdr.putShort(1)
            hdr.putShort(1)
            hdr.putInt(sampleRate)
            hdr.putInt(sampleRate * 2)
            hdr.putShort(2)
            hdr.putShort(16)
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(dataBytes.toInt())
            out.write(hdr.array())

            val pcm = ByteArray(totalSamples.toInt() * 2)
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples.toInt()) {
                val v = (sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 10_000.0).toInt().toShort()
                bb.putShort(i * 2, v)
            }
            out.write(pcm)
        }

        val spokenIds = NarrationPlan.spokenBlockIds(blocks)
        val perBlock = totalSamples / spokenIds.size.coerceAtLeast(1)
        val entries = spokenIds.mapIndexed { pos, blockId ->
            val start = pos * perBlock
            val len = if (pos == spokenIds.size - 1) totalSamples - start else perBlock
            OfflineAudioCache.BlockEntry(blockIndex = blockId, startSample = start, speechSamples = len)
        }
        val targetWav = File(dir, "${bookId}_ch${chapterIndex}.wav")
        val contentDigest = if (isRemote) "" else AudioCacheRecipe.chapterContentDigest(blocks)
        OfflineAudioCache.publishAtomically(
            tmpWav = tmpWav,
            entries = entries,
            sampleRate = sampleRate,
            dataBytes = dataBytes,
            targetWav = targetWav,
            contentDigest = contentDigest,
        )
        return targetWav
    }

    private class MinimalMp4Encoder : NarrationExporter.ChapterAudioEncoder {
        override fun encodeToMp4(
            chapters: List<NarrationExporter.ValidatedChapterInput>,
            outputMp4: File,
            bitrateBps: Int,
            cancelled: AtomicBoolean,
            onChapterProgress: (Int, String) -> Unit,
        ): NarrationExporter.EncodedAudioResult {
            var totalSamples = 0L
            val targetRate = chapters.maxOf { it.validated.sampleRate }
            val boundaries = ArrayList<NarrationExporter.ExportedChapterBoundary>()
            for ((idx, ch) in chapters.withIndex()) {
                onChapterProgress(idx, ch.spec.title)
                val startSample = totalSamples
                val scaled = (ch.validated.totalSamples * targetRate) / ch.validated.sampleRate
                totalSamples += scaled
                boundaries.add(
                    NarrationExporter.ExportedChapterBoundary(
                        orderIndex = idx,
                        chapterIndex = ch.spec.chapterIndex,
                        title = ch.spec.title,
                        startMs = startSample * 1000L / targetRate,
                        endMs = totalSamples * 1000L / targetRate,
                        durationMs = (totalSamples - startSample) * 1000L / targetRate,
                        sampleCount = scaled,
                        sampleRate = targetRate,
                    ),
                )
            }
            val bytes = buildMinimalMp4(totalSamples, targetRate)
            outputMp4.writeBytes(bytes)
            return NarrationExporter.EncodedAudioResult(targetRate, totalSamples, boundaries)
        }

        private fun buildMinimalMp4(totalSamples: Long, sampleRate: Int): ByteArray {
            val ftyp = box("ftyp", "M4B ".toByteArray() + ByteArray(4) + "M4B mp42isom".toByteArray())
            val mdat = box("mdat", ByteArray(64))
            val mvhd = fullBox("mvhd", 0, 0, ByteBuffer.allocate(96).apply {
                putInt(0); putInt(0); putInt(sampleRate); putInt(totalSamples.toInt())
                putInt(0x00010000); putShort(0x0100); putShort(0); putInt(0); putInt(0)
                putInt(0x00010000); putInt(0); putInt(0); putInt(0); putInt(0x00010000); putInt(0)
                putInt(0); putInt(0); putInt(0x40000000); repeat(6) { putInt(0) }; putInt(2)
            }.array())
            val tkhd = fullBox("tkhd", 0, 1, ByteBuffer.allocate(80).apply {
                putInt(0); putInt(0); putInt(1); putInt(0); putInt(totalSamples.toInt())
                putInt(0); putInt(0); putShort(0); putShort(0); putShort(0x0100); putShort(0)
                putInt(0x00010000); putInt(0); putInt(0); putInt(0); putInt(0x00010000); putInt(0)
                putInt(0); putInt(0); putInt(0x40000000); putInt(0); putInt(0)
            }.array())
            val mdhd = fullBox("mdhd", 0, 0, ByteBuffer.allocate(20).apply {
                putInt(0); putInt(0); putInt(sampleRate); putInt(totalSamples.toInt()); putShort(0x55C4); putShort(0)
            }.array())
            val hdlr = fullBox("hdlr", 0, 0, ByteArray(4) + "soun".toByteArray() + ByteArray(12) + "SoundHandler\u0000".toByteArray())
            val smhd = fullBox("smhd", 0, 0, ByteArray(4))
            val dref = fullBox("dref", 0, 0, ByteBuffer.allocate(4).putInt(1).array() + fullBox("url ", 0, 1, ByteArray(0)))
            val dinf = box("dinf", dref)
            val stsd = fullBox("stsd", 0, 0, ByteBuffer.allocate(4).putInt(1).array() + box("mp4a", ByteArray(28)))
            val stts = fullBox("stts", 0, 0, ByteBuffer.allocate(12).putInt(1).putInt(1).putInt(totalSamples.toInt()).array())
            val stsc = fullBox("stsc", 0, 0, ByteBuffer.allocate(16).putInt(1).putInt(1).putInt(1).putInt(1).array())
            val stsz = fullBox("stsz", 0, 0, ByteBuffer.allocate(12).putInt(64).putInt(1).putInt(0).array())
            val stco = fullBox("stco", 0, 0, ByteBuffer.allocate(8).putInt(1).putInt(ftyp.size + 8).array())
            val stbl = box("stbl", stsd + stts + stsc + stsz + stco)
            val minf = box("minf", smhd + dinf + stbl)
            val mdia = box("mdia", mdhd + hdlr + minf)
            val trak = box("trak", tkhd + mdia)
            val moov = box("moov", mvhd + trak)
            return ftyp + mdat + moov
        }

        private fun box(type: String, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(8 + payload.size)
            out.write(ByteBuffer.allocate(4).putInt(8 + payload.size).array())
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            out.write(payload)
            return out.toByteArray()
        }

        private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
            val hdr = ByteArray(4)
            hdr[0] = version.toByte()
            hdr[1] = ((flags ushr 16) and 0xFF).toByte()
            hdr[2] = ((flags ushr 8) and 0xFF).toByte()
            hdr[3] = (flags and 0xFF).toByte()
            return box(type, hdr + payload)
        }
    }

    // ---- R558: Silent cover / divider handling & source chapter indices ----

    @Test
    fun r558_silentCoverAndSavedChapter_exportsSingleChapterWithOriginalIndexAndTitle() {
        val cacheDir = tmp.newFolder("r558_cover")
        val stagingDir = tmp.newFolder("r558_staging")
        val outM4b = File(tmp.root, "r558_cover.m4b")

        val ch0Blocks = silentBlocks()
        val ch1Blocks = spokenBlocks("Opening paragraph.", "Second paragraph.")
        val ch1Wav = writeReadyChapter(cacheDir, "book_r558", 1, ch1Blocks, isRemote = false)

        val plan = NarrationExportCoordinator.planFullBook(
            totalChapters = 2,
            currentChapterIndex = 0,
            currentChapterBlocks = ch0Blocks,
            spineHrefsProvider = { listOf("cover.xhtml", "ch01.xhtml") },
            chapterParser = { idx, _ ->
                if (idx == 1) ParsedChapter(ch1Blocks, emptyMap(), missingResource = false)
                else null
            },
            titleForChapter = { idx -> if (idx == 0) "Cover" else "Chapter 1: Dawn" },
            isRemote = false,
            resolveWav = { idx, _ -> if (idx == 1) ch1Wav else File(cacheDir, "unused_$idx.wav") },
        )

        assertTrue(plan.canExportFullBook)
        assertFalse(plan.isAllSilent)
        assertEquals(listOf(0), plan.silentIndices)
        assertTrue(plan.missingAudioIndices.isEmpty())
        assertTrue(plan.unreadableIndices.isEmpty())
        assertEquals(1, plan.readySpecs.size)
        assertEquals(1, plan.readySpecs[0].chapterIndex)
        assertEquals("Chapter 1: Dawn", plan.readySpecs[0].title)

        val result = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book_r558",
                bookTitle = "Cover + Chapter",
                scope = NarrationExporter.ExportScope.BOOK,
                chapters = plan.readySpecs,
                profile = NarrationExporter.ExportProfile("local-onnx", "supertonic", 1.0f, mapOf("narrator" to "F1")),
            ),
            destination = NarrationExporter.FileExportDestination(outM4b),
            stagingDir = stagingDir,
            encoder = MinimalMp4Encoder(),
        )
        assertTrue(result is NarrationExporter.ExportResult.Success)
        val parsed = Mp4M4bMetadata.readMetadata(outM4b)
        assertEquals("1", parsed.freeformTags["holos_source_chapters"])
        assertEquals(1, parsed.chapters.size)
        assertEquals("Chapter 1: Dawn", parsed.chapters[0].title)
    }

    @Test
    fun r558_interleavedSilentDivider_remoteAndLocal_preservesRemainingIndicesAndTitles() {
        val cacheDir = tmp.newFolder("r558_interleaved")
        val ch0Blocks = spokenBlocks("Prologue text.")
        val ch1Blocks = silentBlocks()
        val ch2Blocks = spokenBlocks("Chapter two text.")
        val ch0Wav = writeReadyChapter(cacheDir, "book_rem", 0, ch0Blocks, isRemote = true)
        val ch2Wav = writeReadyChapter(cacheDir, "book_rem", 2, ch2Blocks, isRemote = true)

        val plan = NarrationExportCoordinator.planFullBook(
            totalChapters = 3,
            currentChapterIndex = 0,
            currentChapterBlocks = ch0Blocks,
            spineHrefsProvider = { listOf("p.xhtml", "div.xhtml", "c2.xhtml") },
            chapterParser = { idx, _ ->
                when (idx) {
                    1 -> ParsedChapter(ch1Blocks, emptyMap(), missingResource = false)
                    2 -> ParsedChapter(ch2Blocks, emptyMap(), missingResource = false)
                    else -> null
                }
            },
            titleForChapter = { idx -> listOf("Prologue", "Divider", "Chapter Two")[idx] },
            isRemote = true,
            resolveWav = { idx, _ -> if (idx == 0) ch0Wav else ch2Wav },
        )

        assertTrue(plan.canExportFullBook)
        assertEquals(listOf(1), plan.silentIndices)
        assertEquals(listOf(0, 2), plan.readySpecs.map { it.chapterIndex })
        assertEquals(listOf("Prologue", "Chapter Two"), plan.readySpecs.map { it.title })
        assertTrue(plan.readySpecs.all { it.expectedContentDigest == null })
    }

    @Test
    fun r558_missingResourceOrUnsavedSpokenChapter_blocksExportAndIdentifiesChapter() {
        val cacheDir = tmp.newFolder("r558_block")
        val ch0Blocks = spokenBlocks("Ready.")
        val ch2Blocks = spokenBlocks("Unsaved spoken.")
        val ch0Wav = writeReadyChapter(cacheDir, "book_blk", 0, ch0Blocks, isRemote = false)

        val plan = NarrationExportCoordinator.planFullBook(
            totalChapters = 3,
            currentChapterIndex = 0,
            currentChapterBlocks = ch0Blocks,
            spineHrefsProvider = { listOf("c0.xhtml", "missing.xhtml", "c2.xhtml") },
            chapterParser = { idx, _ ->
                when (idx) {
                    1 -> ParsedChapter(emptyList(), emptyMap(), missingResource = true)
                    2 -> ParsedChapter(ch2Blocks, emptyMap(), missingResource = false)
                    else -> null
                }
            },
            titleForChapter = { "Ch $it" },
            isRemote = false,
            resolveWav = { idx, _ -> if (idx == 0) ch0Wav else File(cacheDir, "missing_$idx.wav") },
        )

        assertFalse(plan.canExportFullBook)
        assertEquals(listOf(1), plan.unreadableIndices)
        assertEquals(listOf(2), plan.missingAudioIndices)
    }

    @Test
    fun r558_allSilentBook_reportsIsAllSilent() {
        val plan = NarrationExportCoordinator.planFullBook(
            totalChapters = 2,
            currentChapterIndex = 0,
            currentChapterBlocks = silentBlocks(),
            spineHrefsProvider = { listOf("cover.xhtml", "title.xhtml") },
            chapterParser = { _, _ -> ParsedChapter(silentBlocks(), emptyMap(), missingResource = false) },
            titleForChapter = { "Silent $it" },
            isRemote = false,
            resolveWav = { idx, _ -> File(tmp.root, "unused_$idx.wav") },
        )

        assertFalse(plan.canExportFullBook)
        assertTrue(plan.isAllSilent)
        assertTrue(plan.readySpecs.isEmpty())
    }

    @Test
    fun r558_chapterLimitAppliedToSpokenChaptersNotSilentCovers() {
        val cacheDir = tmp.newFolder("r558_limit")
        val spoken = spokenBlocks("Line.")
        val silent = silentBlocks()
        val wav = writeReadyChapter(cacheDir, "book_lim", 0, spoken, isRemote = true)

        // 255 spoken + 5 silent = 260 spine items -> must still be within 255 CHPL limit
        val planWithin = NarrationExportCoordinator.planFullBook(
            totalChapters = 260,
            currentChapterIndex = 0,
            currentChapterBlocks = silent,
            spineHrefsProvider = { List(260) { "ch$it.xhtml" } },
            chapterParser = { idx, _ ->
                val blocks = if (idx < 5) silent else spoken
                ParsedChapter(blocks, emptyMap(), missingResource = false)
            },
            titleForChapter = { "Ch $it" },
            isRemote = true,
            resolveWav = { _, _ -> wav },
        )
        assertEquals(255, planWithin.readySpecs.size)
        assertFalse(planWithin.exceedsChapterLimit)
        assertTrue(planWithin.canExportFullBook)

        // 256 spoken -> exceeds 255 CHPL limit
        val planOver = NarrationExportCoordinator.planFullBook(
            totalChapters = 256,
            currentChapterIndex = 0,
            currentChapterBlocks = spoken,
            spineHrefsProvider = { List(256) { "ch$it.xhtml" } },
            chapterParser = { _, _ -> ParsedChapter(spoken, emptyMap(), missingResource = false) },
            titleForChapter = { "Ch $it" },
            isRemote = true,
            resolveWav = { _, _ -> wav },
        )
        assertEquals(256, planOver.readySpecs.size)
        assertTrue(planOver.exceedsChapterLimit)
        assertFalse(planOver.canExportFullBook)
    }

    // ---- R559: Remote export metadata isolation & privacy ----

    @Test
    fun r559_resolveRemoteProfile_isolatesLocalPrefsHidesOriginAndRedactsPrivateVoices() {
        val cacheDir = tmp.newFolder("r559_cache")
        val stagingDir = tmp.newFolder("r559_staging")
        val outM4b = File(tmp.root, "r559_remote.m4b")
        val blocks = spokenBlocks("Remote narration line.")
        val wav = writeReadyChapter(cacheDir, "book_r559", 0, blocks, isRemote = true)

        val privateId = "holos-private-0123456789abcdef0123456789abcdef"
        val adaptivePlan = ReaderAdaptivePlan(
            voiceIds = listOf("aria_en", privateId, "dmytro_uk"),
            liveRecipes = listOf("live_r1", "live_r2", "live_r3"),
            offlineRecipes = listOf("off_r1", "off_r2", "off_r3"),
            offlineRecipe = "adaptive_off_v2",
            liveRate = 48_000,
            offlineRate = 48_000,
        )
        val flashSr = ReaderFlashSrProfile(
            voice = "aria_en",
            liveRecipe = "live_r1",
            offlineRecipe = "adaptive_off_v2",
        )
        val emotion = ReaderEmotionProfile(
            recipe = "emo-v1",
            voices = mapOf("narrator" to "aria-en"),
        )
        val stress = ReaderContextualStressProfile(
            name = CONTEXTUAL_STRESS_FP32_PROFILE,
            recipe = "0".repeat(64),
        )

        val profile = NarrationExportCoordinator.resolveRemoteProfile(
            speechSpeed = 1.15f,
            adaptivePlan = adaptivePlan,
            singleVoice = null,
            overviewVoiceName = "unused_overview",
            flashSr = flashSr,
            emotion = emotion,
            contextualStress = stress,
        )

        assertEquals("remote-server", profile.engineMode)
        assertEquals("holos-server", profile.modelId)
        assertEquals("private-plan", profile.recipeSummary)
        assertEquals(
            mapOf("narrator" to "aria_en", "system" to "private_voice", "dialogue" to "dmytro_uk"),
            profile.effectiveVoices,
        )
        assertEquals(listOf("flashsr", "emotion", "contextual_stress"), profile.addons)

        val result = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book_r559",
                bookTitle = "Remote Book",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(
                    NarrationExporter.ExportChapterSpec(0, "Ch 1", wav, listOf(0)),
                ),
                profile = profile,
            ),
            destination = NarrationExporter.FileExportDestination(outM4b),
            stagingDir = stagingDir,
            encoder = MinimalMp4Encoder(),
        )
        assertTrue(result is NarrationExporter.ExportResult.Success)
        val meta = Mp4M4bMetadata.readMetadata(outM4b)
        val profileTag = meta.freeformTags["holos_export_profile"].orEmpty()
        val voicesTag = meta.freeformTags["holos_effective_voices"].orEmpty()
        val comment = meta.comment.orEmpty()

        assertTrue(profileTag.contains("mode=remote-server"))
        assertTrue(profileTag.contains("model=holos-server"))
        assertTrue(profileTag.contains("addons=contextual_stress,emotion,flashsr"))
        assertTrue(voicesTag.contains("system=private_voice"))
        assertFalse(profileTag.contains(privateId))
        assertFalse(voicesTag.contains(privateId))
        assertFalse(comment.contains(privateId))
        assertFalse(profileTag.contains("http"))
        assertFalse(comment.contains("http"))
    }

    @Test
    fun r559_resolveRemoteProfile_singleVoiceAndUnknownFallback() {
        val single = ReaderSingleVoiceProfile(voiceId = "oleksandra_uk", recipe = "supertone_v2", sampleRate = 24_000)
        val singleProfile = NarrationExportCoordinator.resolveRemoteProfile(
            speechSpeed = 1.0f,
            adaptivePlan = null,
            singleVoice = single,
            overviewVoiceName = null,
            flashSr = null,
            emotion = null,
            contextualStress = null,
        )
        assertEquals("holos-server", singleProfile.modelId)
        assertEquals("supertone_v2", singleProfile.recipeSummary)
        assertEquals(mapOf("narrator" to "oleksandra_uk"), singleProfile.effectiveVoices)
        assertTrue(singleProfile.addons.isEmpty())

        val unknownProfile = NarrationExportCoordinator.resolveRemoteProfile(
            speechSpeed = 1.0f,
            adaptivePlan = null,
            singleVoice = null,
            overviewVoiceName = "",
            flashSr = null,
            emotion = null,
            contextualStress = null,
        )
        assertEquals(mapOf("narrator" to "unknown"), unknownProfile.effectiveVoices)
        assertEquals("unknown", unknownProfile.recipeSummary)
    }

    // ---- R562: PendingExportStore across Activity recreation & fail-closed ----

    @Test
    fun r562_pendingExportStore_roundTripsChapterAndBookAndIsSingleUse() {
        val storeDir = tmp.newFolder("r562_store")
        val store = NarrationExportCoordinator.PendingExportStore(storeDir)

        val request = NarrationExporter.ExportRequest(
            bookId = "book_r562",
            bookTitle = "Persisted Book",
            bookAuthor = "Author Name",
            scope = NarrationExporter.ExportScope.BOOK,
            chapters = listOf(
                NarrationExporter.ExportChapterSpec(1, "Ch 1", File(tmp.root, "c1.wav"), listOf(0, 2), "digest123"),
                NarrationExporter.ExportChapterSpec(3, "Ch 3", File(tmp.root, "c3.wav"), listOf(1), null),
            ),
            profile = NarrationExporter.ExportProfile(
                engineMode = "remote-server",
                modelId = "holos-server",
                speechSpeed = 1.25f,
                effectiveVoices = mapOf("narrator" to "aria_en", "dialogue" to "private_voice"),
                addons = listOf("flashsr"),
                recipeSummary = "private-plan",
            ),
            bitrateBps = 96_000,
        )

        val key = store.save(request)
        // Simulate recreated Activity creating a new store instance pointing to the same dir
        val recreatedStore = NarrationExportCoordinator.PendingExportStore(storeDir)
        val restored = recreatedStore.consume(key)
        assertEquals(request, restored)
        // Single-use: second consume returns null
        assertNull(recreatedStore.consume(key))
    }

    @Test
    fun r562_pendingExportStore_discardAndExpiredReturnNull() {
        val storeDir = tmp.newFolder("r562_discard")
        var now = 1_000_000L
        val store = NarrationExportCoordinator.PendingExportStore(storeDir, maxAgeMs = 5_000L, clockMs = { now })

        val req = NarrationExporter.ExportRequest(
            bookId = "b1",
            bookTitle = "T",
            scope = NarrationExporter.ExportScope.CHAPTER,
            chapters = emptyList(),
            profile = NarrationExporter.ExportProfile("local-onnx", "supertonic", 1.0f, mapOf("narrator" to "F1")),
        )
        val k1 = store.save(req)
        store.discard(k1)
        assertNull(store.consume(k1))

        val k2 = store.save(req)
        File(storeDir, "$k2.bin").setLastModified(now - 10_000L)
        assertNull(store.consume(k2))
        assertNull(store.consume("../escape"))
    }

    @Test
    fun r562_missingWavSourceFailsClosedAndCleansUpDestination() {
        val stagingDir = tmp.newFolder("r562_fail_staging")
        val outFile = File(tmp.root, "r562_partial.m4b")
        val res = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "missing_book",
                bookTitle = "Missing",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(
                    NarrationExporter.ExportChapterSpec(0, "Ch 1", File(tmp.root, "nonexistent.wav"), listOf(0)),
                ),
                profile = NarrationExporter.ExportProfile("local-onnx", "supertonic", 1.0f, mapOf("narrator" to "F1")),
            ),
            destination = NarrationExporter.FileExportDestination(outFile),
            stagingDir = stagingDir,
            encoder = MinimalMp4Encoder(),
        )
        assertTrue(res is NarrationExporter.ExportResult.Failed)
        val failed = res as NarrationExporter.ExportResult.Failed
        assertEquals(NarrationExporter.ExportProblem.CHAPTER_NOT_READY, failed.problem)
        assertTrue(failed.incompleteOutputCleanedUp)
        assertFalse(outFile.exists())
    }

    // ---- R563: Single-query O(N) spine planning & O(1) current chapter assessment ----

    @Test
    fun r563_planFullBook_queriesSpineOnceEvenForLargeBook_andAssessChapterIsO1() {
        val cacheDir = tmp.newFolder("r563_cache")
        val spoken = spokenBlocks("Line.")
        val wav = writeReadyChapter(cacheDir, "book_1000", 0, spoken, isRemote = true)

        val currentAssessment = NarrationExportCoordinator.assessChapter(
            chapterIndex = 0,
            title = "Current",
            parsed = ParsedChapter(spoken, emptyMap(), missingResource = false),
            parseFailed = false,
            isRemote = true,
            resolveWav = { wav },
        )
        assertEquals(NarrationExportCoordinator.ChapterExportReadiness.READY, currentAssessment.readiness)

        val spineQueries = AtomicInteger(0)
        val hrefs = List(1000) { "chapter_$it.xhtml" }
        val plan = NarrationExportCoordinator.planFullBook(
            totalChapters = 1000,
            currentChapterIndex = 0,
            currentChapterBlocks = spoken,
            spineHrefsProvider = {
                spineQueries.incrementAndGet()
                hrefs
            },
            chapterParser = { _, _ -> ParsedChapter(spoken, emptyMap(), missingResource = false) },
            titleForChapter = { "Ch $it" },
            isRemote = true,
            resolveWav = { _, _ -> wav },
        )

        assertEquals(1, spineQueries.get())
        assertEquals(1000, plan.totalSpineItems)
        assertEquals(1000, plan.readySpecs.size)
        assertEquals((0 until 1000).toList(), plan.readySpecs.map { it.chapterIndex })
    }
}
