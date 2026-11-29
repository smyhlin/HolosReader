package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineStorageManager
import java.io.File
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ReaderEmotionCacheTest {
    private val profile = ReaderEmotionProfile.research
    private val primary = "holos-uk"
    private val alt = "holos-uk-speaker43"
    private val origin = ReaderOrigin.parse("https://first.test")
    private val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Місто."),
        ReaderBlock(1, BlockType.HR, "* * *"), ReaderBlock(3, BlockType.PARAGRAPH, "Дощ."))

    private fun cache(
        directory: File, endpoint: ReaderOrigin = origin, selection: ReaderAdaptivePlan? = null,
        pronunciation: String? = null, speed: Int = 1150, text: List<ReaderBlock> = blocks,
        selected: ReaderEmotionProfile = profile, voice: String = primary,
    ) = ReaderEmotionCache(directory, "book_alpha", 1, endpoint, speed, text, selected, selection, voice, pronunciation)

    @Test fun publishedEmotionAudioIsDistinctForExactRecipeServerVoiceTextAndSpeed() = temporary { dir ->
        val cache = cache(dir)
        val staged = cache.stage()
        val wav = cache.publish(wave(staged), "a".repeat(64)) {}
        assertEquals(wav, cache.find())
        assertEquals(listOf(0, 3), cache.spoken.map { it.index })
        assertNull(ReaderChapterCache(dir, "book_alpha", 1, origin, 1.15f, blocks).find())
        assertEquals(1, OfflineStorageManager.scan(listOf(dir)).single().validChapterCount)
        for (mutated in listOf(
            cache(dir, endpoint = ReaderOrigin.parse("https://second.test")),
            cache(dir, pronunciation = "f".repeat(64)),
            cache(dir, speed = 1151),
            cache(dir, text = blocks.map { block -> if (block.index == 3) block.copy(text = "Сніг.") else block }),
            cache(dir, selected = ReaderEmotionProfile("different-f16", profile.voices)),
            cache(dir, voice = alt),
            cache(dir, selection = ReaderAdaptivePlan(listOf(primary, alt, primary),
                listOf(primary, alt, primary).map { profile.voices.getValue(it) },
                listOf(primary, alt, primary).map { profile.voices.getValue(it) }, "selection-offline", 24000, 24000)),
        )) assertNull(mutated.find())
    }

    @Test fun interruptedFlatPublicationRollsBackNewSidecarsWithoutTouchingOldAudio() = temporary { dir ->
        val cache = cache(dir)
        val previous = cache.publish(wave(cache.stage()), "1".repeat(64)) {}
        val before = dir.listFiles().orEmpty().filter(File::isFile).map(File::getName).toSet()
        var steps = 0
        assertThrows(InterruptedIOException::class.java) {
            cache.publish(wave(cache.stage()), "2".repeat(64)) {
                if (++steps == 2) throw InterruptedIOException()
            }
        }
        val after = dir.listFiles().orEmpty().filter(File::isFile).map(File::getName).toSet()
        assertEquals(before, after)
        assertEquals(previous, cache.find())
        OfflineAudioCache.readyFileFor(previous).delete()
        assertNull(cache.find())
    }

    @Test fun rejectsOrdinaryOrMalformedRateAndTimingAndNeverUsesItAsPacedCache() = temporary { dir ->
        val cache = cache(dir)
        assertThrows(IllegalArgumentException::class.java) {
            cache.publish(wave(cache.stage(), sampleRate = 48000), "3".repeat(64)) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            cache.publish(wave(cache.stage(), blockPause = 0), "4".repeat(64)) {}
        }
        assertNull(cache.find())
        assertEquals(1150, emotionSpeedMilli(1.15f))
        assertEquals(500, emotionSpeedMilli(0.5f))
        assertEquals(2500, emotionSpeedMilli(2.5f))
    }

    private fun wave(directory: File, sampleRate: Int = 24000, blockPause: Int = EMOTION_LAB_BLOCK_PAUSE_FRAMES): File {
        val frames = (blockPause + 1) * 2
        val payload = frames * 2
        val data = ByteBuffer.allocate(44 + payload).order(ByteOrder.LITTLE_ENDIAN)
        fun field(s: String) { data.put(s.encodeToByteArray()) }
        field("RIFF"); data.putInt(payload + 36); field("WAVE"); field("fmt ")
        data.putInt(16); data.putShort(1); data.putShort(1); data.putInt(sampleRate)
        data.putInt(sampleRate * 2); data.putShort(2); data.putShort(16); field("data"); data.putInt(payload)
        val tmp = File(directory, "draft.wav").apply { writeBytes(data.array()) }
        val wav = File(directory, "chapter.wav")
        OfflineAudioCache.publishAtomically(tmp,
            listOf(OfflineAudioCache.BlockEntry(0, 0, 1), OfflineAudioCache.BlockEntry(3, blockPause + 1L, 1)),
            sampleRate, payload.toLong(), wav)
        return wav
    }

    private fun temporary(body: (File) -> Unit) {
        val folder = Files.createTempDirectory("emotion-jvm-").toFile()
        try { body(folder) } finally { folder.deleteRecursively() }
    }
}
