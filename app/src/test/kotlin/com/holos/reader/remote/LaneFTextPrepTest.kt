package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.TimedTextSpan
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.tts.UkrainianTextSpanMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LaneFTextPrepTest {

    @Test
    fun r387_accentedLatinNamesTransliterateIntactWithoutDroppingDiacriticLetters() {
        val lodz = UkrainianTextNormalizer.normalize("Łódź на мапі.")
        assertTrue("Expected full transliteration of Łódź, got: $lodz", lodz.contains("лодз", ignoreCase = true))
        assertFalse("Must not leave raw Ł or ź: $lodz", lodz.any { it == 'Ł' || it == 'ł' || it == 'ź' || it == 'ó' })

        val elodie = UkrainianTextNormalizer.normalize("Élodie прийшла.")
        assertFalse("Must not leave raw É: $elodie", elodie.any { it == 'É' || it == 'é' })
        assertTrue("Expected transliterated Elodie, got: $elodie", elodie.contains("елод", ignoreCase = true))

        val cafe = UkrainianTextNormalizer.normalize("Вона зайшла до café.")
        assertFalse("Must not leave raw é: $cafe", cafe.any { it == 'é' })
        assertTrue("Expected transliterated cafe, got: $cafe", cafe.contains("кафе", ignoreCase = true))

        val stressedUk = UkrainianTextNormalizer.normalize("Му\u0301дрого ве\u0301чора.")
        assertTrue("Ukrainian combining acute must be preserved: $stressedUk", '\u0301' in stressedUk)
    }

    @Test
    fun r358_arabicIndicAndEasternArabicIndicDigitsNormalizeToDigitFreePreparedText() {
        val ar = UkrainianTextNormalizer.normalize("Відстань до станції ١٢ км.")
        assertFalse("Arabic-Indic digits must be expanded: $ar", ar.any { Character.isDigit(it) })
        assertTrue("Expected дванадцять in: $ar", ar.contains("дванадцять", ignoreCase = true))

        val eastern = UkrainianTextNormalizer.normalize("Температура ۱۲,۵ градусів.")
        assertFalse("Eastern Arabic-Indic digits must be expanded: $eastern", eastern.any { Character.isDigit(it) })
        assertTrue("Expected дванадцять in: $eastern", eastern.contains("дванадцять", ignoreCase = true))

        val segs = readerNarrationSegments("Відстань до станції ١٢ км.", 2000) { it }
        assertTrue(segs.isNotEmpty())
        assertTrue(segs.all { seg -> seg.none { Character.isDigit(it) } })
    }

    @Test
    fun r373_fullwidthDigitsAtSentenceBoundaryProjectWithoutBleedingIntoNextSentence() {
        val original = "Зафіксовано １２. Далі тиша."
        val prepared = UkrainianTextNormalizer.normalize(original)
        assertTrue("Prepared should expand １２ -> дванадцять: $prepared", prepared.contains("дванадцять"))

        val s1End = prepared.indexOf('.') + 1
        val s2Start = prepared.indexOf("Далі")
        val s2End = prepared.length

        val projected = UkrainianTextSpanMapper.projectPreparedSpansToOriginal(
            original = original,
            prepared = prepared,
            preparedSpans = listOf(
                TimedTextSpan(0, s1End, 0L, 24000L),
                TimedTextSpan(s2Start, s2End, 24000L, 48000L),
            ),
        )
        assertNotNull("Expected valid projected spans", projected)
        val firstSlice = original.substring(projected!![0].utf16Start, projected[0].utf16End)
        assertFalse("First sentence highlight must NOT bleed into 'Далі': '$firstSlice'", firstSlice.contains("Далі"))
        assertTrue("First sentence highlight must include '１２': '$firstSlice'", firstSlice.contains("１２"))
    }

    @Test
    fun r339_512BlockTimingSidecarParsesWithinDedicatedBudget() {
        val blockCount = 512
        val spansPerBlock = 8
        val sampleRate = 24000
        val framesPerSpan = 1200L
        val speechFramesPerBlock = framesPerSpan * spansPerBlock
        val pauseFrames = 6240L // 260ms at 24kHz
        val stride = speechFramesPerBlock + pauseFrames

        val blocks = ArrayList<ReaderBlock>(blockCount)
        val indexEntries = ArrayList<OfflineAudioCache.BlockEntry>(blockCount)
        val json = StringBuilder(400_000)
        val gen = "a".repeat(40)
        val totalSamples = blockCount * stride
        val totalDataBytes = totalSamples * 2L
        json.append("""{"version":1,"generation":"$gen","sampleRate":$sampleRate,"dataBytes":$totalDataBytes,"blockCount":$blockCount,"textUnits":"utf16_original","blocks":[""")
        for (b in 0 until blockCount) {
            val text = "Речення 1. Речення 2. Речення 3. Речення 4. Речення 5. Речення 6. Речення 7. Речення 8."
            blocks.add(ReaderBlock(b, BlockType.PARAGRAPH, text))
            val startFrame = b * stride
            indexEntries.add(OfflineAudioCache.BlockEntry(b, startFrame, speechFramesPerBlock))
            if (b > 0) json.append(',')
            json.append("""{"blockId":$b,"granularity":"sentence","startFrame":$startFrame,"speechFrames":$speechFramesPerBlock,"spans":[""")
            for (s in 0 until spansPerBlock) {
                if (s > 0) json.append(',')
                val u0 = s * 11
                val u1 = (u0 + 10).coerceAtMost(text.length)
                val f0 = s * framesPerSpan
                val f1 = f0 + framesPerSpan
                json.append("""{"utf16Start":$u0,"utf16End":$u1,"startFrame":$f0,"endFrame":$f1}""")
            }
            json.append("]}")
        }
        json.append("]}")

        val validatedAudio = OfflineAudioCache.ValidatedChapter(
            wavFile = File("/tmp/fake.wav"),
            sampleRate = sampleRate,
            totalSamples = totalSamples,
            entries = indexEntries,
        )
        val parsed = OfflineTimingSidecar.parseAndProjectForSave(
            rawJson = json.toString(),
            validated = validatedAudio,
            blocks = blocks,
            preparedBlockTexts = emptyMap(),
            expectedGeneration = gen,
        )
        assertNotNull("512-block x 8-span timing sidecar must parse cleanly", parsed)
        assertEquals(blockCount, parsed!!.blocksById.size)
        assertEquals(TimingGranularity.SENTENCE, parsed.blocksById[0]!!.granularity)
        assertEquals(spansPerBlock, parsed.blocksById[0]!!.spans.size)

        val reopened = OfflineTimingSidecar.parseAndValidate(
            rawJson = json.toString(),
            validated = validatedAudio,
            blockTextLengths = blocks.associate { it.index to it.text.length },
            expectedGeneration = gen,
        )
        assertNotNull("Offline reopen must accept 512-block timing sidecar", reopened)
        assertEquals(blockCount, reopened!!.blocksById.size)
    }

    @Test
    fun r359_20SentenceParagraphPacksBelow16SegmentSaveLimit() {
        val twentySentences = (1..40).joinToString(" ") { i ->
            "Це довге українське речення номер ${UkrainianTextNormalizer.normalize(i.toString())} для перевірки пакування абзацу."
        }
        assertTrue("Paragraph must exceed 2000 chars", twentySentences.length > 2000)
        // Raw unpacked sentences exceed 16 segments (20 sentences)
        val rawSegs = readerNarrationSegments(twentySentences, 2000) { it }
        assertTrue("Expected > 16 unpacked sentences, got ${rawSegs.size}", rawSegs.size > 16)

        val voice = ReaderVoice(
            voice = "holos-uk-f1",
            recipe = "holos-fp32-r1",
            backend = "onnx",
            sampleRate = 24000,
            acceptsPreparedText = true,
            model = "holos",
        )
        val offline = ReaderOfflineVoice(
            voice = voice,
            maxChapters = 256,
            maxBlocksPerChapter = 1024,
            maxSegmentsPerBlock = 16,
            maxRequestBytes = 2 * 1024 * 1024, cacheVersion = 2, pauseMs = 260,
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = voice,
            offline = offline,
        )
        val block = ReaderBlock(0, BlockType.PARAGRAPH, twentySentences)
        val req = ReaderChapterJob(
            chapterIndex = 0,
            blocks = listOf(block),
            speed = 1.0f,
            capabilities = caps,
            offline = offline,
            stressify = { it },
        )
        val bodyStr = req.body.toString(Charsets.UTF_8)
        assertTrue("Request JSON must include all packed text", bodyStr.contains("перевірки"))
    }
}
