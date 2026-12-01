package com.holos.reader.tts

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sin

/**
 * On-device (AVD) verification of verified narration M4B export (#224):
 * - Real Android MediaCodec (AAC-LC) + MediaMuxer encoding of synthetic multi-chapter WAV caches
 * - Repeated chapter titles, distinct chapter vs full-book export metadata & filenames
 * - Independent Android playback (MediaPlayer seek + playback progression) vs metadata inspection (MediaExtractor + Mp4M4bMetadata)
 * - Missing/unready chapter, destination cancellation, insufficient space (ENOSPC), repeat export
 * - Byte-for-byte SHA-256 hash preservation of `.wav`/`.wav.idx`/`.wav.ready` and Reader seek verification after failures
 */
object NarrationExportInstrumentedTests {

    private const val SAMPLE_RATE = 24_000
    private const val RECIPE_HEX = "b13cafe0123456789abcdef0"

    fun verifiesM4bBookAndChapterExportPlaybackAndFailureResilience(context: Context) {
        val workRoot = File(context.cacheDir, "b13_narration_export_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val cacheDir = File(workRoot, "offline_cache").apply { mkdirs() }
        val stagingDir = File(workRoot, "staging").apply { mkdirs() }
        val exportOutDir = File(context.filesDir, "b13_export_artifacts").apply {
            deleteRecursively()
            mkdirs()
        }

        try {
            // 1. Build 3 verified chapters with distinct tones & repeated title ("Interlude")
            val ch0 = writeSyntheticReadyChapter(cacheDir, "b13book", 0, 1500L, 440.0)
            val ch1 = writeSyntheticReadyChapter(cacheDir, "b13book", 1, 1200L, 554.37)
            val ch2 = writeSyntheticReadyChapter(cacheDir, "b13book", 2, 1800L, 659.25)
            val allWavs = listOf(ch0, ch1, ch2)
            val expectedIds = listOf(0, 1, 2)
            val sourceTotalWavBytes = allWavs.sumOf { it.length() }

            // Snapshot exact SHA-256 hashes of all 9 source cache files before any export
            val hashesBefore = snapshotCacheHashes(allWavs)
            check(hashesBefore.size == 9) { "Expected 9 source cache files (.wav/.idx/.ready x 3), got ${hashesBefore.size}" }

            val profile = NarrationExporter.ExportProfile(
                engineMode = "on_device",
                modelId = "holos_fp32",
                speechSpeed = 1.0f,
                effectiveVoices = linkedMapOf("narrator" to "lada", "dialogue" to "oleksandr"),
                addons = listOf("flashsr"),
                recipeSummary = RECIPE_HEX,
            )

            // 2. Full Book Export (3 chapters, repeated title "Interlude" at ch 1 and ch 2)
            val bookM4b = File(exportOutDir, "book_export.m4b")
            val bookRequest = NarrationExporter.ExportRequest(
                bookId = "b13book",
                bookTitle = "Atomic Chronicle",
                bookAuthor = "Holos QA",
                scope = NarrationExporter.ExportScope.BOOK,
                chapters = listOf(
                    NarrationExporter.ExportChapterSpec(0, "Prologue", ch0, expectedIds),
                    NarrationExporter.ExportChapterSpec(1, "Interlude", ch1, expectedIds),
                    NarrationExporter.ExportChapterSpec(2, "Interlude", ch2, expectedIds),
                ),
                profile = profile,
            )
            val bookRes = NarrationExporter.export(
                request = bookRequest,
                destination = NarrationExporter.FileExportDestination(bookM4b),
                stagingDir = stagingDir,
            )
            check(bookRes is NarrationExporter.ExportResult.Success) { "Book export failed: $bookRes" }
            check(bookRes.scope == NarrationExporter.ExportScope.BOOK)
            check(bookRes.chapters.size == 3)
            check(bookRes.chapters.map { it.title } == listOf("Prologue", "Interlude", "Interlude"))
            check(bookRes.chapters.map { it.startMs } == listOf(0L, 1500L, 2700L))
            check(bookRes.totalDurationMs == 4500L)
            check(bookM4b.isFile && bookM4b.length() > 1024L)
            check(bookM4b.length() < sourceTotalWavBytes / 3) {
                "Expected M4B (${bookM4b.length()} B) to be much smaller than source WAVs ($sourceTotalWavBytes B)"
            }

            // 2a. Metadata inspection (Mp4M4bMetadata + MediaExtractor)
            val bookMeta = Mp4M4bMetadata.readMetadata(bookM4b)
            check(bookMeta.majorBrand == "M4B ") { "Unexpected brand: ${bookMeta.majorBrand}" }
            check(bookMeta.title == "Atomic Chronicle")
            check(bookMeta.chapters.map { it.title } == listOf("Prologue", "Interlude", "Interlude"))
            check(bookMeta.chapters.map { it.startTime100ns } == listOf(0L, 15_000_000L, 27_000_000L))
            check(bookMeta.freeformTags["holos_export_scope"] == "book")
            check(bookMeta.freeformTags["holos_audio_kind"] == "generated_tts")
            check(bookMeta.freeformTags["holos_timeline_mode"] == "sequential")
            check(bookMeta.freeformTags["holos_effective_voices"] == "narrator=lada;dialogue=oleksandr")
            check(bookMeta.freeformTags["holos_export_profile"]?.contains("model=holos_fp32") == true)

            verifyWithMediaExtractor(bookM4b, expectedDurationMs = 4500L, expectedSampleRate = SAMPLE_RATE)

            // 2b. Actual Android MediaPlayer playback + chapter boundary seek verification
            verifyWithMediaPlayerPlayback(bookM4b, expectedDurationMs = 4500L, seekTargetMs = 2700)

            // 3. Single Chapter Export (marked separately from full book export)
            val chapterM4b = File(exportOutDir, "chapter_export.m4b")
            val chapterRequest = NarrationExporter.ExportRequest(
                bookId = "b13book",
                bookTitle = "Atomic Chronicle",
                bookAuthor = "Holos QA",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(
                    NarrationExporter.ExportChapterSpec(1, "Interlude", ch1, expectedIds),
                ),
                profile = profile,
            )
            val chRes = NarrationExporter.export(
                request = chapterRequest,
                destination = NarrationExporter.FileExportDestination(chapterM4b),
                stagingDir = stagingDir,
            )
            check(chRes is NarrationExporter.ExportResult.Success) { "Chapter export failed: $chRes" }
            check(chRes.scope == NarrationExporter.ExportScope.CHAPTER)
            check(chRes.chapters.size == 1)
            check(chRes.totalDurationMs == 1200L)
            val chMeta = Mp4M4bMetadata.readMetadata(chapterM4b)
            check(chMeta.freeformTags["holos_export_scope"] == "chapter")
            check(chMeta.freeformTags["holos_source_chapters"] == "1")
            check(chMeta.chapters.size == 1 && chMeta.chapters[0].title == "Interlude")
            verifyWithMediaExtractor(chapterM4b, expectedDurationMs = 1200L, expectedSampleRate = SAMPLE_RATE)
            verifyWithMediaPlayerPlayback(chapterM4b, expectedDurationMs = 1200L, seekTargetMs = 400)

            // 4. Missing / unready chapter fails closed with no partial output
            val missingOut = File(workRoot, "missing_ch.m4b")
            val unreadyCh3 = File(cacheDir, "b13book_ch3_${RECIPE_HEX}.wav") // missing
            val missingRes = NarrationExporter.export(
                request = bookRequest.copy(
                    chapters = bookRequest.chapters + NarrationExporter.ExportChapterSpec(3, "Unready", unreadyCh3, expectedIds),
                ),
                destination = NarrationExporter.FileExportDestination(missingOut),
                stagingDir = stagingDir,
            )
            check(missingRes is NarrationExporter.ExportResult.Failed &&
                missingRes.problem == NarrationExporter.ExportProblem.CHAPTER_NOT_READY &&
                missingRes.failedChapterIndex == 3) {
                "Expected CHAPTER_NOT_READY on ch 3, got $missingRes"
            }
            check(!missingOut.exists()) { "Incomplete output must not exist after unready chapter failure" }

            // 5. Destination cancellation mid-write cleans up incomplete output
            val cancelOut = File(workRoot, "cancelled_mid_write.m4b")
            val cancelFlag = AtomicBoolean(false)
            val cancelDest = object : NarrationExporter.ExportDestination {
                override fun openOutputStream(): OutputStream {
                    val raw = cancelOut.outputStream()
                    return object : OutputStream() {
                        override fun write(b: Int) {
                            raw.write(b)
                            cancelFlag.set(true)
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            raw.write(b, off, minOf(len, 64))
                            cancelFlag.set(true)
                        }
                        override fun close() = raw.close()
                    }
                }
                override fun cleanupIncomplete(): Boolean = !cancelOut.exists() || cancelOut.delete()
            }
            val cancelRes = NarrationExporter.export(
                request = bookRequest,
                destination = cancelDest,
                stagingDir = stagingDir,
                cancelled = cancelFlag,
                onProgress = { progress ->
                    if (progress.phase == NarrationExporter.Progress.Phase.ENCODING && progress.completedChapters >= 1) {
                        cancelFlag.set(true)
                    }
                },
            )
            check(cancelRes is NarrationExporter.ExportResult.Cancelled && cancelRes.incompleteOutputCleanedUp) {
                "Expected Cancelled with cleanup, got $cancelRes"
            }
            check(!cancelOut.exists()) { "Cancelled output must be cleaned up" }

            // 6. Insufficient space (runtime ENOSPC) cleans up incomplete output
            val enospcOut = File(workRoot, "enospc_out.m4b")
            val enospcDest = object : NarrationExporter.ExportDestination {
                override fun openOutputStream(): OutputStream {
                    val raw = enospcOut.outputStream()
                    return object : OutputStream() {
                        override fun write(b: Int) {
                            raw.write(b)
                            throw IOException("write failed: ENOSPC (No space left on device)")
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            raw.write(b, off, minOf(len, 64))
                            throw IOException("write failed: ENOSPC (No space left on device)")
                        }
                        override fun close() = raw.close()
                    }
                }
                override fun cleanupIncomplete(): Boolean = !enospcOut.exists() || enospcOut.delete()
            }
            val enospcRes = NarrationExporter.export(
                request = bookRequest,
                destination = enospcDest,
                stagingDir = stagingDir,
            )
            check(enospcRes is NarrationExporter.ExportResult.Failed &&
                enospcRes.problem == NarrationExporter.ExportProblem.INSUFFICIENT_STORAGE &&
                enospcRes.incompleteOutputCleanedUp) {
                "Expected INSUFFICIENT_STORAGE with cleanup, got $enospcRes"
            }
            check(!enospcOut.exists()) { "ENOSPC partial output must be cleaned up" }

            // 7. Repeat export succeeds cleanly after failures
            val repeatOut = File(workRoot, "repeat_book.m4b")
            val repeatRes = NarrationExporter.export(
                request = bookRequest,
                destination = NarrationExporter.FileExportDestination(repeatOut),
                stagingDir = stagingDir,
            )
            check(repeatRes is NarrationExporter.ExportResult.Success) { "Repeat export failed: $repeatRes" }
            check(repeatRes.totalDurationMs == 4500L && repeatRes.chapters.size == 3)
            verifyWithMediaExtractor(repeatOut, expectedDurationMs = 4500L, expectedSampleRate = SAMPLE_RATE)

            // 8. Verify ALL 9 original cache files have exact matching SHA-256 hashes
            val hashesAfter = snapshotCacheHashes(allWavs)
            check(hashesBefore == hashesAfter) {
                "Source cache hashes mutated! before=$hashesBefore after=$hashesAfter"
            }

            // 9. Verify Reader seek behavior on original WAV + .idx + .ready still works cleanly
            for (wav in allWavs) {
                val readLease = OfflineStorageManager.acquireRead(wav)
                check(readLease != null) { "Read lease unavailable after export on ${wav.name}" }
                readLease.use {
                    val validated = OfflineAudioCache.validate(wav, expectedIds)
                    check(validated != null && validated.entries.size == 3) { "Cache validation failed after export on ${wav.name}" }
                    val targetEntry = validated.entries[1] // seek to middle block
                    RandomAccessFile(wav, "r").use { raf ->
                        raf.seek(44L + targetEntry.startSample * 2L)
                        val buf = ByteArray(1024)
                        val n = raf.read(buf)
                        check(n == buf.size) { "Seek read short: $n" }
                        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                        var nonZero = false
                        for (i in 0 until buf.size / 2) {
                            if (bb.getShort(i * 2).toInt() != 0) {
                                nonZero = true
                                break
                            }
                        }
                        check(nonZero) { "Seeked PCM block was unexpectedly silent in ${wav.name}" }
                    }
                }
            }

            // Verify staging dir is completely clean
            check(stagingDir.listFiles().orEmpty().isEmpty()) { "Staging directory not cleaned up" }
        } finally {
            workRoot.deleteRecursively()
        }
    }

    private fun verifyWithMediaExtractor(file: File, expectedDurationMs: Long, expectedSampleRate: Int) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            check(extractor.trackCount >= 1) { "MediaExtractor found 0 tracks in ${file.name}" }
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    check(mime == MediaFormat.MIMETYPE_AUDIO_AAC) { "Unexpected audio MIME: $mime" }
                    check(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) == expectedSampleRate)
                    check(fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
                    val durationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                    check(abs(durationMs - expectedDurationMs) <= 200L) {
                        "MediaExtractor duration ${durationMs}ms differed from expected ${expectedDurationMs}ms"
                    }
                    break
                }
            }
            check(audioTrack >= 0) { "No audio track found in ${file.name}" }
            extractor.selectTrack(audioTrack)
            val buf = ByteBuffer.allocate(65536)
            var frameCount = 0
            while (true) {
                val n = extractor.readSampleData(buf, 0)
                if (n < 0) break
                frameCount++
                extractor.advance()
            }
            check(frameCount > 10) { "Too few AAC frames extracted: $frameCount" }
        } finally {
            extractor.release()
        }
    }

    private fun verifyWithMediaPlayerPlayback(file: File, expectedDurationMs: Long, seekTargetMs: Int) {
        val player = MediaPlayer()
        try {
            player.setDataSource(file.absolutePath)
            player.prepare()
            val duration = player.duration.toLong()
            check(abs(duration - expectedDurationMs) <= 200L) {
                "MediaPlayer duration ${duration}ms differed from expected ${expectedDurationMs}ms"
            }
            player.seekTo(seekTargetMs)
            player.start()
            Thread.sleep(250L)
            val posAfterPlay = player.currentPosition
            check(posAfterPlay >= seekTargetMs - 150) {
                "MediaPlayer position $posAfterPlay did not reflect seek to $seekTargetMs"
            }
            player.stop()
        } finally {
            player.release()
        }
    }

    private fun writeSyntheticReadyChapter(
        dir: File,
        bookId: String,
        chapterIndex: Int,
        durationMs: Long,
        freqHz: Double,
    ): File {
        val totalSamples = (SAMPLE_RATE * durationMs) / 1000L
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
            hdr.putInt(SAMPLE_RATE)
            hdr.putInt(SAMPLE_RATE * 2)
            hdr.putShort(2)
            hdr.putShort(16)
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(dataBytes.toInt())
            out.write(hdr.array())

            val pcm = ByteArray(totalSamples.toInt() * 2)
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples.toInt()) {
                val sample = (sin(2.0 * Math.PI * freqHz * i / SAMPLE_RATE) * 14000.0).toInt().toShort()
                bb.putShort(i * 2, sample)
            }
            out.write(pcm)
        }

        val perBlock = totalSamples / 3L
        val entries = listOf(
            OfflineAudioCache.BlockEntry(0, 0L, perBlock),
            OfflineAudioCache.BlockEntry(1, perBlock, perBlock),
            OfflineAudioCache.BlockEntry(2, perBlock * 2L, totalSamples - perBlock * 2L),
        )
        val targetWav = File(dir, "${bookId}_ch${chapterIndex}_${RECIPE_HEX}.wav")
        OfflineAudioCache.publishAtomically(tmpWav, entries, SAMPLE_RATE, dataBytes, targetWav)
        return targetWav
    }

    private fun snapshotCacheHashes(wavs: List<File>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (w in wavs) {
            for (f in listOf(w, OfflineAudioCache.indexFileFor(w), OfflineAudioCache.readyFileFor(w))) {
                val md = MessageDigest.getInstance("SHA-256")
                md.update(f.readBytes())
                out[f.absolutePath] = md.digest().joinToString("") { "%02x".format(it) }
            }
        }
        return out
    }
}
