package com.holos.reader.tts

import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.BlockType
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderOrigin
import com.holos.reader.remote.ReaderRequestCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import javax.net.ssl.HttpsURLConnection

/**
 * W15 versioned timing, Ukrainian text mapping, backward-compatible old/new contract fixture,
 * and cold offline seek verification (#222, HolosReaderServer #30).
 */
class VersionedTimingContractTest {

    private fun writeWav(file: File, sampleRate: Int, totalSamples: Int) {
        val dataBytes = totalSamples * 2
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
        FileOutputStream(file).use { out ->
            out.write(hdr)
            out.write(ByteArray(dataBytes))
        }
    }

    private fun publishFixtureChapter(
        dir: File,
        name: String,
        sampleRate: Int,
        entries: List<OfflineAudioCache.BlockEntry>,
        pauseMs: Int = 260,
    ): OfflineAudioCache.ValidatedChapter {
        val pauseSamples = sampleRate * pauseMs / 1000
        val totalSamples = entries.last().let { (it.startSample + it.speechSamples + pauseSamples).toInt() }
        val tmpWav = File(dir, "$name.wav.part")
        val targetWav = File(dir, "$name.wav")
        writeWav(tmpWav, sampleRate, totalSamples)
        OfflineAudioCache.publishAtomically(
            tmpWav = tmpWav,
            entries = entries,
            sampleRate = sampleRate,
            dataBytes = totalSamples.toLong() * 2L,
            targetWav = targetWav,
        )
        return requireNotNull(OfflineAudioCache.validate(targetWav, entries.map { it.blockIndex }))
    }

    private fun fakeCapabilitiesApi(json: String): ReaderApiV1 {
        val origin = ReaderOrigin.parse("https://reader.example.test")
        return ReaderApiV1(origin, "test-token") { uri ->
            object : HttpsURLConnection(uri.toURL()) {
                override fun getResponseCode(): Int = 200
                override fun getHeaderField(name: String?): String? =
                    if (name.equals("Content-Type", ignoreCase = true)) "application/json" else null
                override fun getInputStream() = ByteArrayInputStream(json.toByteArray(Charsets.UTF_8))
                override fun disconnect() {}
                override fun usingProxy(): Boolean = false
                override fun connect() {}
                override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
                override fun getLocalCertificates() = null
                override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
            }
        }
    }

    @Test
    fun capabilitiesParseLegacyAndSeparatePlayVsSaveTimingGranularity() {
        val legacyJson = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": {"voice":"holos-uk","recipe":"holos-live-r1","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le"},
              "offline": {"voice":"holos-uk","recipe":"holos-off-r1","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16}
            }
        """.trimIndent()
        val legacyCaps = fakeCapabilitiesApi(legacyJson).discover(ReaderRequestCancellation())
        assertEquals(0, legacyCaps.live.timing.version)
        assertEquals(TimingGranularity.BLOCK, legacyCaps.live.timing.granularity)
        assertNull(legacyCaps.live.timing.sidecar)
        val legacyOffline = requireNotNull(legacyCaps.offline)
        assertEquals(0, legacyOffline.voice.timing.version)
        assertEquals(TimingGranularity.BLOCK, legacyOffline.voice.timing.granularity)

        val versionedJson = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": {
                "voice":"holos-uk","recipe":"holos-live-r2","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le",
                "timing":{"version":1,"granularity":"block","coordinateSpace":"decoded_presentation_frames","textUnits":"utf16_original"}
              },
              "offline": {
                "voice":"holos-uk","recipe":"holos-off-r2","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le",
                "cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16,
                "timing":{"version":1,"granularity":"word","coordinateSpace":"decoded_presentation_frames","textUnits":"utf16_original","sidecar":"chapter.wav.timing.v1.json"}
              }
            }
        """.trimIndent()
        val newCaps = fakeCapabilitiesApi(versionedJson).discover(ReaderRequestCancellation())
        assertEquals(1, newCaps.live.timing.version)
        assertEquals(TimingGranularity.BLOCK, newCaps.live.timing.granularity)
        assertNull(newCaps.live.timing.sidecar)

        val newOffline = requireNotNull(newCaps.offline)
        assertEquals(1, newOffline.voice.timing.version)
        assertEquals(TimingGranularity.WORD, newOffline.voice.timing.granularity)
        assertEquals("chapter.wav.timing.v1.json", newOffline.voice.timing.sidecar)
    }

    @Test
    fun ukrainianMapperHandlesDatesRanksPunctuationRepeatedWordsAndCombiningAccents() {
        val original = "22.08.2025 — ранг S+, Му+дрого і Му\u0301дрого; о 15:30!"
        val mapped = UkrainianTextSpanMapper.mapOriginalToNormalized(original)

        // Verify original UTF-16 slices
        val slices = mapped.map { it.originalSlice }
        assertTrue("Date token present", slices.contains("22.08.2025"))
        assertTrue("Rank head present", slices.contains("ранг"))
        assertTrue("Rank code present", slices.contains("S+"))
        assertTrue("Inline plus stress present", slices.contains("Му+дрого"))
        assertTrue("Combining acute present", slices.contains("Му\u0301дрого"))
        assertTrue("Time token present", slices.contains("15:30"))

        val dateTok = mapped.first { it.originalSlice == "22.08.2025" }
        assertEquals(0, dateTok.origUtf16Start)
        assertEquals(10, dateTok.origUtf16End)
        assertTrue("Expanded date produces multiple spoken words", dateTok.normalizedWords.size >= 5)

        val rankTok = mapped.first { it.originalSlice == "S+" }
        assertEquals("S+", original.substring(rankTok.origUtf16Start, rankTok.origUtf16End))
        assertEquals(2, rankTok.normalizedWords.size) // "е́с", "плю́с"

        val repeatedAccented = mapped.filter { it.originalSlice.startsWith("Му") }
        assertEquals(2, repeatedAccented.size)
        assertTrue(repeatedAccented[0].origUtf16End < repeatedAccented[1].origUtf16Start)

        // Project synthetic per-normalized-word frames back onto original UTF-16 ranges
        var cursor = 0L
        val normTimings = mapped.flatMap { tok ->
            tok.normalizedWords.map { w ->
                val start = cursor
                cursor += 1200L
                w to (start..cursor)
            }
        }
        val projected = UkrainianTextSpanMapper.projectNormalizedTimings(original, normTimings)
        assertNotNull(projected)
        assertEquals(mapped.size, projected!!.size)
        // Expanded date collapses into one exact original UTF-16 span [0, 10)
        assertEquals(0, projected[0].utf16Start)
        assertEquals(10, projected[0].utf16End)
        assertEquals(0L, projected[0].startFrame)
        assertEquals(dateTok.normalizedWords.size * 1200L, projected[0].endFrame)
    }

    @Test
    fun oldNewContractFixtureValidatesGenerationRateBoundsTruncationAndCleanBlockFallback() {
        val dir = Files.createTempDirectory("w15-timing-fixture").toFile()
        try {
            val block0Text = "22.08.2025 — ранг S+, Му\u0301дрого!"
            val block1Text = "Абзац без надійного послованого таймінгу."
            val block2Text = "Повтор слово і слово."
            val blocks = listOf(
                ReaderBlock(index = 0, type = BlockType.PARAGRAPH, text = block0Text),
                ReaderBlock(index = 1, type = BlockType.PARAGRAPH, text = block1Text),
                ReaderBlock(index = 2, type = BlockType.PARAGRAPH, text = block2Text),
            )
            val entries = listOf(
                OfflineAudioCache.BlockEntry(blockIndex = 0, startSample = 0L, speechSamples = 24000L),
                OfflineAudioCache.BlockEntry(blockIndex = 1, startSample = 30240L, speechSamples = 12000L),
                OfflineAudioCache.BlockEntry(blockIndex = 2, startSample = 48480L, speechSamples = 18000L),
            )

            // 1. Old v2 WAV cache without sidecar remains fully valid and loads null timing
            val validated = publishFixtureChapter(dir, "gen-v2", 24000, entries)
            assertNull(OfflineTimingSidecar.loadForValidatedChapter(validated, blocks))

            // 2. Write v1 sidecar: block 0 has valid word timing, block 1 declares block-only,
            //    block 2 has corrupted non-monotonic spans -> must cleanly downgrade block 2 only
            val sidecar = ValidatedChapterTiming(
                version = 1,
                generation = "gen-v2-sha",
                sampleRate = 24000,
                dataBytes = validated.totalSamples * 2L,
                blocks = listOf(
                    BlockTimingTrack(
                        blockId = 0,
                        granularity = TimingGranularity.WORD,
                        startFrame = 0L,
                        speechFrames = 24000L,
                        spans = listOf(
                            TimedTextSpan(0, 10, 0L, 12000L),      // "22.08.2025"
                            TimedTextSpan(13, 17, 12600L, 16000L), // "ранг"
                            TimedTextSpan(18, 20, 16000L, 19500L), // "S+"
                            TimedTextSpan(22, 30, 19800L, 24000L), // "Му́дрого"
                        ),
                    ),
                    BlockTimingTrack(
                        blockId = 1,
                        granularity = TimingGranularity.BLOCK,
                        startFrame = 30240L,
                        speechFrames = 12000L,
                        spans = emptyList(),
                    ),
                    BlockTimingTrack(
                        blockId = 2,
                        granularity = TimingGranularity.WORD,
                        startFrame = 48480L,
                        speechFrames = 18000L,
                        spans = listOf(
                            TimedTextSpan(0, 6, 4000L, 9000L),
                            TimedTextSpan(7, 12, 8500L, 12000L), // non-monotonic! 8500 < 9000
                        ),
                    ),
                ),
            )
            val json = OfflineTimingSidecar.serialize(sidecar)
            val sidecarFile = OfflineAudioCache.timingSidecarFileFor(validated.wavFile)
            sidecarFile.writeText(json, Charsets.UTF_8)

            val loaded = OfflineTimingSidecar.loadForValidatedChapter(validated, blocks, expectedGeneration = "gen-v2-sha")
            assertNotNull(loaded)
            assertEquals(TimingGranularity.WORD, loaded!!.blocksById[0]!!.granularity)
            assertEquals(4, loaded.blocksById[0]!!.spans.size)
            assertEquals(TimingGranularity.BLOCK, loaded.blocksById[1]!!.granularity)
            assertTrue(loaded.blocksById[1]!!.spans.isEmpty())
            assertEquals(TimingGranularity.BLOCK, loaded.blocksById[2]!!.granularity)
            assertTrue(loaded.blocksById[2]!!.spans.isEmpty())

            // 3. Reject generation mismatch, sample rate mismatch, and truncated JSON
            assertNull(OfflineTimingSidecar.loadForValidatedChapter(validated, blocks, expectedGeneration = "other-gen"))
            val wrongRate = validated.copy(sampleRate = 48000)
            assertNull(OfflineTimingSidecar.parseAndValidate(json, wrongRate, blocks.associate { it.index to it.text.length }))
            val truncated = json.substring(0, json.length / 2)
            assertNull(OfflineTimingSidecar.parseAndValidate(truncated, validated, blocks.associate { it.index to it.text.length }))

            // 4. Cold offline seek & replay across timed block, untrustworthy block, and silence gap
            val reopened = requireNotNull(OfflineAudioCache.validate(validated.wavFile, listOf(0, 1, 2)))
            val reopenedTiming = requireNotNull(OfflineTimingSidecar.loadForValidatedChapter(reopened, blocks, "gen-v2-sha"))

            // Seek inside "22.08.2025"
            val h0 = PlaybackTimingResolver.resolveAtChapterFrame(reopened, reopenedTiming, 6000L)!!
            assertEquals(0, h0.blockId)
            assertEquals(0, h0.wordStart)
            assertEquals(10, h0.wordEnd)
            assertEquals("22.08.2025", block0Text.substring(h0.wordStart!!, h0.wordEnd!!))

            // Seek inside inter-word pause gap (12000..12600): block stays 0, no premature word jump
            val hGap = PlaybackTimingResolver.resolveAtChapterFrame(reopened, reopenedTiming, 12300L)!!
            assertEquals(0, hGap.blockId)
            assertNull(hGap.wordStart)
            assertNull(hGap.wordEnd)

            // Seek into "Му́дрого" (with combining acute)
            val hAccent = PlaybackTimingResolver.resolveAtChapterFrame(reopened, reopenedTiming, 21000L)!!
            assertEquals(0, hAccent.blockId)
            assertEquals("Му\u0301дрого", block0Text.substring(hAccent.wordStart!!, hAccent.wordEnd!!))

            // Seek into block 1 (untrustworthy -> clean block-only fallback)
            val hBlockOnly = PlaybackTimingResolver.resolveAtChapterFrame(reopened, reopenedTiming, 35000L)!!
            assertEquals(1, hBlockOnly.blockId)
            assertEquals(TimingGranularity.BLOCK, hBlockOnly.granularity)
            assertNull(hBlockOnly.wordStart)
            assertNull(hBlockOnly.wordEnd)

            // Seek into block 2 (corrupted spans -> downgraded to clean block-only fallback)
            val hDowngraded = PlaybackTimingResolver.resolveAtChapterFrame(reopened, reopenedTiming, 52000L)!!
            assertEquals(2, hDowngraded.blockId)
            assertEquals(TimingGranularity.BLOCK, hDowngraded.granularity)
            assertNull(hDowngraded.wordStart)

            // 5. Frame scaling parity across 24 kHz PCM, 48 kHz FlashSR, and RFC 7845 Ogg Opus
            val flashStart = UkrainianTextSpanMapper.scaleFrame(19800L, 24000, 48000)
            assertEquals(39600L, flashStart)
            val opusPreSkip48k = 312
            val opusFinalGranule48k = opusPreSkip48k.toLong() + 48000L // 1.0s audio at 48 kHz
            assertEquals(48000L, UkrainianTextSpanMapper.opusPresentationFrames(opusFinalGranule48k, opusPreSkip48k, 48000))
            assertEquals(24000L, UkrainianTextSpanMapper.opusPresentationFrames(opusFinalGranule48k, opusPreSkip48k, 24000))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ukrainianMapperProjectsCorpusExpandedNumbersGraveAccentsAndAlphanumericRanks() {
        val wordRegex = Regex("""[\p{L}\p{N}\p{M}]+(?:['’ʼ`-][\p{L}\p{N}\p{M}]+)*""")
        val cases = listOf(
            "У залі було 1 000 глядачів." to "1 000",
            "На 3 поверсі кімната 42." to "3",
            "Зустріч 15 жовтня." to "15",
            "У 2077 році почався новий етап." to "2077",
            "Термін дії до 12.2027." to "12.2027",
            "Температура −12,5 °C." to "−12,5 °C",
            "Приріст склав +2% за рік." to "+2%",
            "Таймер зафіксував 12:30:45." to "12:30:45",
            "Баланс змінився на -12,50₴." to "-12,50₴",
            "Різниця -\$100 і +€50." to "-\$100",
            "Бонус +50 до сили." to "+50",
            "Сектор F0 і F3 готові." to "F0",
            "Блок B2 активний." to "B2",
            "Ве\u0300ликого короля." to "Ве\u0300ликого",
        )
        for ((original, expectedSlice) in cases) {
            val normalized = UkrainianTextNormalizer.normalize(original, ensureTerminalPunctuation = false)
            val normWords = wordRegex.findAll(normalized).map { it.value }.toList()
            var cursor = 0L
            val timings = normWords.map { w ->
                val start = cursor
                cursor += 1000L
                w to (start..cursor)
            }
            val projected = UkrainianTextSpanMapper.projectNormalizedTimings(original, timings)
            assertNotNull("Expected projection to succeed for: $original (norm=$normalized)", projected)
            val slices = projected!!.map { original.substring(it.utf16Start, it.utf16End) }
            assertTrue(
                "Expected UTF-16 slice '$expectedSlice' in $slices for '$original'",
                slices.contains(expectedSlice),
            )
            // Verify strict UTF-16 bounds and monotonic frames
            var prevFrame = 0L
            for (sp in projected) {
                assertTrue(sp.utf16Start >= 0 && sp.utf16End > sp.utf16Start && sp.utf16End <= original.length)
                assertTrue(sp.startFrame >= prevFrame && sp.endFrame > sp.startFrame)
                prevFrame = sp.endFrame
            }
        }
    }

    @Test
    fun preparedSentenceSpansProjectAccuratelyThroughSaveAndColdOfflineSeek() {
        val dir = Files.createTempDirectory("b15-anchored-timing").toFile()
        try {
            val b0Orig = "Крок за кроком, крок у темряву. Зустріч 22.08.2025 о 15:30!"
            val b1Orig = "Ранг S+ — на 3 поверсі, у 2077 році. Му\u0301дрого ве\u0301чора!"
            val b2Orig = "Блок без речень від старого рушія."

            val b0Prep = UkrainianTextNormalizer.normalize(b0Orig, ensureTerminalPunctuation = false)
            val b1Prep = UkrainianTextNormalizer.normalize(b1Orig, ensureTerminalPunctuation = false)
            val b2Prep = UkrainianTextNormalizer.normalize(b2Orig, ensureTerminalPunctuation = false)

            val b0Split = b0Prep.indexOf(". ") + 1
            val b1Split = b1Prep.indexOf(". ") + 1
            assertTrue(b0Split > 0 && b1Split > 0)

            val genHex = "a1b2c3d4e5f60718293a4b5c6d7e8f9011223344"
            val prefixHex = "00112233445566778899aabbccddeeff00112233"
            val wavFile = File(dir, "book1_ch3_${prefixHex}${genHex}.wav")
            assertEquals(genHex, OfflineTimingSidecar.extractRemoteGenerationFromFilename(wavFile))
            assertNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(File(dir, "local_ch0.wav")))

            // 24 kHz canonical WAV: 3 blocks with 260 ms (6240 frames) trailing pauses
            val pause24k = 6240L
            val b0Speech = 48000L // sentence0 [0..22800), 100ms gap [22800..25200), sentence1 [25200..48000)
            val b1Speech = 40000L // sentence0 [0..20000), 100ms gap [20000..22400), sentence1 [22400..40000)
            val b2Speech = 18000L // block-only fallback
            val b1Start = b0Speech + pause24k
            val b2Start = b1Start + b1Speech + pause24k
            val totalSamples = b2Start + b2Speech + pause24k
            val dataBytes = totalSamples * 2L

            val entries = listOf(
                OfflineAudioCache.BlockEntry(2, 0L, b0Speech),
                OfflineAudioCache.BlockEntry(5, b1Start, b1Speech),
                OfflineAudioCache.BlockEntry(9, b2Start, b2Speech),
            )
            val validated = OfflineAudioCache.ValidatedChapter(wavFile, 24000, totalSamples, entries)
            val blocks = listOf(
                ReaderBlock(2, BlockType.PARAGRAPH, b0Orig),
                ReaderBlock(5, BlockType.PARAGRAPH, b1Orig),
                ReaderBlock(9, BlockType.PARAGRAPH, b2Orig),
            )
            val preparedMap = mapOf(2 to b0Prep, 5 to b1Prep, 9 to b2Prep)

            // Server-emitted sidecar in utf16_prepared coordinates
            val serverSidecarJson = """
                {
                  "version": 1,
                  "generation": "$genHex",
                  "sampleRate": 24000,
                  "dataBytes": $dataBytes,
                  "blockCount": 3,
                  "textUnits": "utf16_prepared",
                  "blocks": [
                    {
                      "blockId": 2,
                      "granularity": "sentence",
                      "startFrame": 0,
                      "speechFrames": $b0Speech,
                      "spans": [
                        {"utf16Start": 0, "utf16End": $b0Split, "startFrame": 0, "endFrame": 22800},
                        {"utf16Start": ${b0Split + 1}, "utf16End": ${b0Prep.length}, "startFrame": 25200, "endFrame": 48000}
                      ]
                    },
                    {
                      "blockId": 5,
                      "granularity": "sentence",
                      "startFrame": $b1Start,
                      "speechFrames": $b1Speech,
                      "spans": [
                        {"utf16Start": 0, "utf16End": $b1Split, "startFrame": 0, "endFrame": 20000},
                        {"utf16Start": ${b1Split + 1}, "utf16End": ${b1Prep.length}, "startFrame": 22400, "endFrame": 40000}
                      ]
                    },
                    {
                      "blockId": 9,
                      "granularity": "block",
                      "startFrame": $b2Start,
                      "speechFrames": $b2Speech,
                      "spans": []
                    }
                  ]
                }
            """.trimIndent()

            val projected = OfflineTimingSidecar.parseAndProjectForSave(
                rawJson = serverSidecarJson,
                validated = validated,
                blocks = blocks,
                preparedBlockTexts = preparedMap,
                expectedGeneration = genHex,
            )
            assertNotNull(projected)
            assertEquals(TimingCapability.TEXT_UNITS_UTF16_ORIGINAL, projected!!.textUnits)

            // Persist and reopen cold offline
            val sidecarFile = OfflineAudioCache.timingSidecarFileFor(wavFile)
            sidecarFile.writeText(OfflineTimingSidecar.serialize(projected), Charsets.UTF_8)
            val reopened = OfflineTimingSidecar.loadForValidatedChapter(validated, blocks, genHex)
            assertNotNull(reopened)

            // Block 2 sentence 0 & sentence 1 map back to exact original UTF-16 ranges with 0 frame drift
            val s0 = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, 10000L)!!
            assertEquals(2, s0.blockId)
            assertEquals(TimingGranularity.SENTENCE, s0.granularity)
            assertEquals("Крок за кроком, крок у темряву.", b0Orig.substring(s0.wordStart!!, s0.wordEnd!!))

            // 100 ms inter-sentence silence gap returns null highlight (no premature jump)
            val sGap = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, 24000L)!!
            assertEquals(2, sGap.blockId)
            assertNull(sGap.wordStart)
            assertNull(sGap.wordEnd)

            // Block 2 sentence 1 contains expanded date/time mapped back to original "Зустріч 22.08.2025 о 15:30!"
            val s1 = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, 30000L)!!
            assertEquals(2, s1.blockId)
            assertEquals("Зустріч 22.08.2025 о 15:30!", b0Orig.substring(s1.wordStart!!, s1.wordEnd!!))

            // 260 ms trailing block pause returns null highlight
            val trailingPause = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, 50000L)!!
            assertEquals(2, trailingPause.blockId)
            assertNull(trailingPause.wordStart)

            // Block 5 sentence 0 maps expanded rank/numbers/year back to original UTF-16
            val b1s0 = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, b1Start + 5000L)!!
            assertEquals(5, b1s0.blockId)
            assertEquals("Ранг S+ — на 3 поверсі, у 2077 році.", b1Orig.substring(b1s0.wordStart!!, b1s0.wordEnd!!))

            // Block 5 sentence 1 preserves combining acute accents
            val b1s1 = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, b1Start + 30000L)!!
            assertEquals(5, b1s1.blockId)
            assertEquals("Му\u0301дрого ве\u0301чора!", b1Orig.substring(b1s1.wordStart!!, b1s1.wordEnd!!))

            // Block 9 remains honest block-only fallback
            val b2h = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, b2Start + 4000L)!!
            assertEquals(9, b2h.blockId)
            assertEquals(TimingGranularity.BLOCK, b2h.granularity)
            assertNull(b2h.wordStart)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun timingSourceClassifiesValidatedSentenceBlockOnlyAndEstimatedFallback() {
        val sentenceTrack = BlockTimingTrack(
            blockId = 1,
            granularity = TimingGranularity.SENTENCE,
            startFrame = 0L,
            speechFrames = 24000L,
            spans = listOf(TimedTextSpan(0, 10, 0L, 12000L)),
        )
        val wordTrack = sentenceTrack.copy(granularity = TimingGranularity.WORD)
        val blockTrack = sentenceTrack.copy(granularity = TimingGranularity.BLOCK, spans = emptyList())

        assertEquals(TimingSource.VALIDATED_SENTENCE, TimingSource.forTrack(sentenceTrack, hasEstimatedTimeline = true))
        assertEquals(TimingSource.VALIDATED_WORD, TimingSource.forTrack(wordTrack, hasEstimatedTimeline = true))
        assertEquals(TimingSource.BLOCK_ONLY, TimingSource.forTrack(blockTrack, hasEstimatedTimeline = true))
        assertEquals(TimingSource.ESTIMATED_FALLBACK, TimingSource.forTrack(null, hasEstimatedTimeline = true))
        assertEquals(TimingSource.BLOCK_ONLY, TimingSource.forTrack(null, hasEstimatedTimeline = false))
    }

    @Test
    fun spokenSymbolsSuperscriptsAndFullwidthDigitsPreserveSentenceHighlightsAfterOfflineReopen() {
        val dir = java.nio.file.Files.createTempDirectory("holos-r630-symbols").toFile()
        try {
            val cases = listOf(
                Triple(0, "Площа x². Далі тихо.", "Площа x²." to "Далі тихо."),
                Triple(1, "Він зачинив двері. № 7 не відповідає.", "Він зачинив двері." to "№ 7 не відповідає."),
                Triple(2, "Це зміна. ✓ Виконано.", "Це зміна." to "✓ Виконано."),
                Triple(3, "Площа квадрата. Далі тихо.", "Площа квадрата." to "Далі тихо."),
                Triple(4, "Було \uFF11\uFF12 яблук. Далі тихо.", "Було \uFF11\uFF12 яблук." to "Далі тихо."),
            )
            // Block 5 tests honest BLOCK downgrade when a server span splits a single mapped token ambiguously
            val ambiguousOrig = "Площа x². Далі тихо."
            val ambiguousPrep = UkrainianTextNormalizer.normalize(ambiguousOrig, ensureTerminalPunctuation = true)

            val blocks = cases.map { (id, text, _) -> ReaderBlock(id, BlockType.PARAGRAPH, text) } + ReaderBlock(5, BlockType.PARAGRAPH, ambiguousOrig)
            val preparedMap = LinkedHashMap<Int, String>()
            val entryLengths = LongArray(6) { 48_000L }
            val wavFile = File(dir, "book_ch0_${"a".repeat(40)}${"b".repeat(40)}.wav")
            val totalSamples = entryLengths.sum()
            val dataBytes = totalSamples * 2L
            wavFile.outputStream().use { out ->
                val header = ByteArray(44)
                val bb = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
                bb.putInt(4, (36L + dataBytes).toInt())
                header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
                header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
                bb.putInt(16, 16)
                bb.putShort(20, 1)
                bb.putShort(22, 1)
                bb.putInt(24, 24000)
                bb.putInt(28, 48000)
                bb.putShort(32, 2)
                bb.putShort(34, 16)
                header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
                bb.putInt(40, dataBytes.toInt())
                out.write(header)
                out.write(ByteArray(dataBytes.toInt()))
            }

            val entries = mutableListOf<OfflineAudioCache.BlockEntry>()
            val jsonBlocks = mutableListOf<String>()
            var frameCursor = 0L
            for ((id, orig, _) in cases) {
                val prep = UkrainianTextNormalizer.normalize(orig, ensureTerminalPunctuation = true)
                preparedMap[id] = prep
                val dotIdx = prep.indexOf(". ")
                assertTrue("Expected two prepared sentences for '$orig' -> '$prep'", dotIdx > 0)
                val s0End = dotIdx + 1
                val s1Start = dotIdx + 2
                entries.add(OfflineAudioCache.BlockEntry(id, frameCursor, 48_000L))
                jsonBlocks.add(
                    """
                    {
                      "blockId": $id,
                      "granularity": "sentence",
                      "startFrame": $frameCursor,
                      "speechFrames": 48000,
                      "spans": [
                        {"utf16Start": 0, "utf16End": $s0End, "startFrame": 0, "endFrame": 22000},
                        {"utf16Start": $s1Start, "utf16End": ${prep.length}, "startFrame": 24000, "endFrame": 48000}
                      ]
                    }
                    """.trimIndent(),
                )
                frameCursor += 48_000L
            }

            // Block 5: deliberately cut right through "в квадраті" so span 0 and span 1 split token `²`
            preparedMap[5] = ambiguousPrep
            val splitInsideSquare = ambiguousPrep.indexOf("квадраті")
            entries.add(OfflineAudioCache.BlockEntry(5, frameCursor, 48_000L))
            jsonBlocks.add(
                """
                {
                  "blockId": 5,
                  "granularity": "sentence",
                  "startFrame": $frameCursor,
                  "speechFrames": 48000,
                  "spans": [
                    {"utf16Start": 0, "utf16End": $splitInsideSquare, "startFrame": 0, "endFrame": 22000},
                    {"utf16Start": $splitInsideSquare, "utf16End": ${ambiguousPrep.length}, "startFrame": 24000, "endFrame": 48000}
                  ]
                }
                """.trimIndent(),
            )

            val genHex = "b".repeat(40)
            val validated = OfflineAudioCache.ValidatedChapter(
                wavFile = wavFile,
                sampleRate = 24000,
                totalSamples = totalSamples,
                entries = entries,
            )
            val serverSidecarJson = """
                {
                  "version": 1,
                  "generation": "$genHex",
                  "sampleRate": 24000,
                  "dataBytes": $dataBytes,
                  "blockCount": 6,
                  "textUnits": "utf16_prepared",
                  "blocks": [${jsonBlocks.joinToString(",")}]
                }
            """.trimIndent()

            val projected = OfflineTimingSidecar.parseAndProjectForSave(
                rawJson = serverSidecarJson,
                validated = validated,
                blocks = blocks,
                preparedBlockTexts = preparedMap,
                expectedGeneration = genHex,
            )
            assertNotNull(projected)
            assertEquals(TimingCapability.TEXT_UNITS_UTF16_ORIGINAL, projected!!.textUnits)

            // Serialize and reopen cold offline
            val sidecarFile = OfflineAudioCache.timingSidecarFileFor(wavFile)
            sidecarFile.writeText(OfflineTimingSidecar.serialize(projected), Charsets.UTF_8)
            val reopened = OfflineTimingSidecar.loadForValidatedChapter(validated, blocks, genHex)
            assertNotNull(reopened)

            for ((id, orig, expectedPair) in cases) {
                val baseFrame = id * 48_000L
                val h0 = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, baseFrame + 10_000L)!!
                assertEquals("Block $id sentence 0 granularity", TimingGranularity.SENTENCE, h0.granularity)
                assertEquals("Block $id sentence 0 highlight", expectedPair.first, orig.substring(h0.wordStart!!, h0.wordEnd!!))

                val h1 = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, baseFrame + 30_000L)!!
                assertEquals("Block $id sentence 1 granularity", TimingGranularity.SENTENCE, h1.granularity)
                assertEquals("Block $id sentence 1 highlight", expectedPair.second, orig.substring(h1.wordStart!!, h1.wordEnd!!))
            }

            // Block 5 must honestly fall back to BLOCK granularity rather than emitting overlapping/crossed sentence spans
            val ambiguousHighlight = PlaybackTimingResolver.resolveAtChapterFrame(validated, reopened, 5 * 48_000L + 10_000L)!!
            assertEquals(5, ambiguousHighlight.blockId)
            assertEquals(TimingGranularity.BLOCK, ambiguousHighlight.granularity)
            assertNull(ambiguousHighlight.wordStart)
            assertNull(ambiguousHighlight.wordEnd)
        } finally {
            dir.deleteRecursively()
        }
    }
}
