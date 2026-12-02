package com.holos.reader.audiobook

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import com.holos.reader.epub.BookDatabase
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.Mp4M4bMetadata
import com.holos.reader.tts.NarrationExporter
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.ui.LocalAudiobookActivity
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.sin

/**
 * On-device (AVD) instrumentation tests for Local Authored Audiobooks (#214):
 * 1. Reader's own #285 exported two-chapter M4B -> SAF import -> UI chapter display -> seek -> speed ->
 *    bookmark -> MediaSession / notification controls -> cold offline reopen & resume with zero TTS consultation.
 * 2. Separately authored synthetic M4B, synthetic MP3 with ID3 CHAP, 65s long M4B, missing chapter metadata,
 *    and W3C audiobook ZIP with manifest gap; verifying source & existing offline TTS cache protection.
 */
object LocalAudiobookInstrumentedTests {

    private const val SAMPLE_RATE = 24_000
    private const val RECIPE_HEX = "c03cafe0123456789abcdef0"

    fun exportedM4bImportSeekSpeedBookmarkMediaSessionAndColdOfflineResume(inst: Instrumentation) {
        val ctx = inst.targetContext
        val workRoot = File(ctx.cacheDir, "c03_exported_m4b_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val cacheDir = File(workRoot, "offline_cache").apply { mkdirs() }
        val stagingDir = File(workRoot, "staging").apply { mkdirs() }
        val offlineDir = File(ctx.filesDir, "offline_chapters").apply { mkdirs() }
        val sentinelCache = File(offlineDir, "c03_existing_tts_sentinel.wav").apply {
            writeBytes(ByteArray(256) { (it * 7).toByte() })
        }
        val sentinelShaBefore = LocalAudiobookImporter.computeSha256(sentinelCache)

        val db = BookDatabase(ctx)
        var importedBookId: String? = null
        try {
            // 1. Export a real two-chapter M4B using Reader's #285 NarrationExporter
            val ch0 = writeSyntheticReadyChapter(cacheDir, "c03src", 0, 2_000L, 440.0)
            val ch1 = writeSyntheticReadyChapter(cacheDir, "c03src", 1, 2_500L, 587.33)
            val m4bFile = File(workRoot, "reader_two_chapter.m4b")
            val exportRes = NarrationExporter.export(
                request = NarrationExporter.ExportRequest(
                    bookId = "c03src",
                    bookTitle = "Two Chapter Export",
                    bookAuthor = "Holos Author",
                    scope = NarrationExporter.ExportScope.BOOK,
                    chapters = listOf(
                        NarrationExporter.ExportChapterSpec(0, "Opening", ch0, listOf(0, 1, 2)),
                        NarrationExporter.ExportChapterSpec(1, "Second Act", ch1, listOf(0, 1, 2)),
                    ),
                    profile = NarrationExporter.ExportProfile(
                        engineMode = "on_device",
                        modelId = "holos_fp32",
                        speechSpeed = 1.0f,
                        effectiveVoices = linkedMapOf("narrator" to "lada"),
                        addons = emptyList(),
                        recipeSummary = RECIPE_HEX,
                    ),
                ),
                destination = NarrationExporter.FileExportDestination(m4bFile),
                stagingDir = stagingDir,
            )
            check(exportRes is NarrationExporter.ExportResult.Success) { "M4B export failed: $exportRes" }
            val sourceShaBefore = LocalAudiobookImporter.computeSha256(m4bFile)

            // 2. Import via ordinary SAF URI path
            val imported = db.importFromUri(Uri.fromFile(m4bFile), "reader_two_chapter.m4b", mimeType = "audio/mp4")
            importedBookId = imported.id
            val bookFile = db.getBookFile(imported)
            check(LocalAudiobookImporter.isAudiobookPackage(bookFile)) { "Expected audiobook package" }
            val manifest = LocalAudiobookImporter.readManifest(bookFile)!!
            check(manifest.originAudioKind == AudiobookOriginKind.EXPORTED_GENERATED_TTS) {
                "Expected EXPORTED_GENERATED_TTS origin, got ${manifest.originAudioKind}"
            }
            check(manifest.chapters.size == 2) { "Expected 2 chapters, got ${manifest.chapters.size}" }
            check(manifest.chapters.map { it.title } == listOf("Opening", "Second Act"))
            check(manifest.chapters[1].globalStartMs == 2_000L)

            // 3. Launch LocalAudiobookActivity, play, seek to ch 2 (2000ms), change speed to 1.5x, bookmark
            val intent = Intent(ctx, LocalAudiobookActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(LocalAudiobookActivity.EXTRA_BOOK_ID, imported.id)
            }
            val act1 = inst.startActivitySync(intent) as LocalAudiobookActivity
            try {
                val ctrl = act1.controller ?: error("Controller not initialized")
                inst.runOnMainSync {
                    ctrl.seekToChapter(1, autoPlay = true)
                    ctrl.setSpeed(1.5f)
                }
                waitUntil(5_000L) { ctrl.isPlaying && !ctrl.isPaused && ctrl.getCurrentGlobalPositionMs() >= 2_000L }
                SystemClock.sleep(500L)
                inst.runOnMainSync {
                    check(act1.addBookmarkAtCurrentPosition()) { "Failed to add bookmark" }
                }

                // 4. Verify ReaderAudioService notification & MediaSession controls on AVD
                waitUntil(5_000L) { ReaderAudioService.activeSessionToken != null }
                val token = ReaderAudioService.activeSessionToken ?: error("MediaSession token missing")
                val mc = MediaController(ctx, token)
                waitUntil(3_000L) { mc.playbackState?.state == PlaybackState.STATE_PLAYING }
                val meta = mc.metadata
                check(meta?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == "Two Chapter Export") {
                    "Unexpected MediaSession title: ${meta?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)}"
                }
                // Dispatch real MediaSession transport pause control
                mc.transportControls.pause()
                waitUntil(4_000L) { ctrl.isPaused && mc.playbackState?.state == PlaybackState.STATE_PAUSED }
            } finally {
                inst.runOnMainSync { act1.finish() }
                SystemClock.sleep(500L)
            }

            // 5. Cold reopen offline (new Activity instance) — verify resume state, speed, bookmark, zero TTS
            val act2 = inst.startActivitySync(intent) as LocalAudiobookActivity
            try {
                val ctrl2 = act2.controller ?: error("Controller not initialized on reopen")
                val snap = ctrl2.snapshot()
                check(snap.chapterIndex == 1) { "Expected resumed chapter 1, got ${snap.chapterIndex}" }
                check(snap.globalPositionMs >= 2_000L) { "Expected resumed pos >= 2000ms, got ${snap.globalPositionMs}" }
                check(kotlin.math.abs(snap.playbackSpeed - 1.5f) < 0.01f) { "Expected speed 1.5x, got ${snap.playbackSpeed}" }

                val bookmarks = db.listBookmarks(imported.id)
                check(bookmarks.isNotEmpty()) { "Expected persisted audiobook bookmark" }
                val bmLoc = AudiobookManifestJson.parseBookmarkLocator(bookmarks.first().locatorJson)
                check(bmLoc != null && bmLoc.chapterIndex == 1 && bmLoc.positionMs >= 2_000L) {
                    "Invalid bookmark locator: ${bookmarks.first().locatorJson}"
                }

                // Resume offline & verify zero TTS consultation + source/cache integrity
                inst.runOnMainSync { ctrl2.startOrResume() }
                waitUntil(4_000L) { ctrl2.isPlaying && !ctrl2.isPaused }
                check(!HolosEngineHolder.hasLoadedEngineForTest()) {
                    "TTS engine must NOT be consulted for local audiobook playback"
                }
                check(LocalAudiobookImporter.computeSha256(m4bFile) == sourceShaBefore) {
                    "Source M4B file was modified!"
                }
                check(LocalAudiobookImporter.computeSha256(sentinelCache) == sentinelShaBefore) {
                    "Existing offline TTS cache file was modified!"
                }
            } finally {
                inst.runOnMainSync { act2.finish() }
                SystemClock.sleep(400L)
            }
        } finally {
            importedBookId?.let { db.deleteBooks(listOf(it)) }
            sentinelCache.delete()
            workRoot.deleteRecursively()
        }
    }

    fun syntheticAuthoredM4bLongFileMissingChaptersMp3AndW3cManifestGap(inst: Instrumentation) {
        val ctx = inst.targetContext
        val workRoot = File(ctx.cacheDir, "c03_authored_variants_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val cacheDir = File(workRoot, "wavs").apply { mkdirs() }
        val stagingDir = File(workRoot, "staging").apply { mkdirs() }
        val db = BookDatabase(ctx)
        val createdBookIds = mutableListOf<String>()

        try {
            // A. Separately authored M4B (2 chapters, NO holos_audio_kind=generated_tts tag)
            val rawAuthoredMp4 = encodeRawAacMp4(cacheDir, stagingDir, "authored", listOf(2_000L to 330.0, 2_000L to 493.88))
            val authoredM4b = File(workRoot, "authored_book.m4b")
            Mp4M4bMetadata.writeMetadata(
                inputMp4 = rawAuthoredMp4,
                outputM4b = authoredM4b,
                spec = Mp4M4bMetadata.MetadataSpec(
                    title = "Independent Authored Book",
                    artist = "Studio Voice",
                    album = "Independent Authored Book",
                    comment = "Authored audiobook",
                    chapters = listOf(
                        Mp4M4bMetadata.ChapterMark(0L, "Act I"),
                        Mp4M4bMetadata.ChapterMark(20_000_000L, "Act II"),
                    ),
                    freeformTags = emptyMap(),
                ),
            )
            val authoredRec = db.importFromUri(Uri.fromFile(authoredM4b), "authored_book.m4b", mimeType = "audio/mp4")
            createdBookIds.add(authoredRec.id)
            val authoredManifest = LocalAudiobookImporter.readManifest(db.getBookFile(authoredRec))!!
            check(authoredManifest.originAudioKind == AudiobookOriginKind.AUTHORED_AUDIOBOOK)
            check(authoredManifest.chapters.map { it.title } == listOf("Act I", "Act II"))

            // B. Missing chapter metadata M4B (valid AAC-LC M4B without chpl box)
            val noChapRaw = encodeRawAacMp4(cacheDir, stagingDir, "nochap", listOf(2_500L to 392.0))
            val noChapM4b = File(workRoot, "missing_chapters.m4b")
            Mp4M4bMetadata.writeMetadata(
                inputMp4 = noChapRaw,
                outputM4b = noChapM4b,
                spec = Mp4M4bMetadata.MetadataSpec(
                    title = "No Chapters Book",
                    artist = "Narrator",
                    album = "No Chapters Book",
                    comment = "",
                    chapters = emptyList(),
                    freeformTags = emptyMap(),
                ),
            )
            val noChapSha = LocalAudiobookImporter.computeSha256(noChapM4b)
            val noChapRec = db.importFromUri(Uri.fromFile(noChapM4b), "missing_chapters.m4b", mimeType = "audio/mp4")
            createdBookIds.add(noChapRec.id)
            val noChapManifest = LocalAudiobookImporter.readManifest(db.getBookFile(noChapRec))!!
            check(!noChapManifest.hasEmbeddedChapters)
            check(noChapManifest.metadataWarnings.contains("missing_chapter_metadata"))
            check(noChapManifest.chapters.size == 1)
            check(LocalAudiobookImporter.computeSha256(noChapM4b) == noChapSha)

            // C. Long M4B file (65 seconds real AAC-LC M4B, 3 chapters at 0s, 25s, 50s) -> seek late to 50s & play
            val longRaw = encodeRawAacMp4(cacheDir, stagingDir, "long", listOf(25_000L to 261.63, 25_000L to 329.63, 15_000L to 392.0))
            val longM4b = File(workRoot, "long_65s.m4b")
            Mp4M4bMetadata.writeMetadata(
                inputMp4 = longRaw,
                outputM4b = longM4b,
                spec = Mp4M4bMetadata.MetadataSpec(
                    title = "Long Audiobook 65s",
                    artist = "Marathon Reader",
                    album = "Long Audiobook 65s",
                    comment = "",
                    chapters = listOf(
                        Mp4M4bMetadata.ChapterMark(0L, "Hour 0"),
                        Mp4M4bMetadata.ChapterMark(250_000_000L, "Midpoint"),
                        Mp4M4bMetadata.ChapterMark(500_000_000L, "Final Stretch"),
                    ),
                    freeformTags = emptyMap(),
                ),
            )
            val longRec = db.importFromUri(Uri.fromFile(longM4b), "long_65s.m4b", mimeType = "audio/mp4")
            createdBookIds.add(longRec.id)
            val longBookFile = db.getBookFile(longRec)
            val longManifest = LocalAudiobookImporter.readManifest(longBookFile)!!
            check(longManifest.totalDurationMs >= 64_000L) { "Expected long duration >= 64s, got ${longManifest.totalDurationMs}" }
            val longCtrl = LocalAudiobookPlaybackController(ctx, longRec.id, longBookFile, longManifest, db = db)
            try {
                longCtrl.restoreSavedState()
                longCtrl.seekToChapter(2, autoPlay = true)
                waitUntil(5_000L) { longCtrl.isPlaying && !longCtrl.isPaused && longCtrl.getCurrentGlobalPositionMs() >= 50_000L }
                SystemClock.sleep(400L)
                check(longCtrl.getCurrentChapterIndex() == 2)
                check(longCtrl.getCurrentGlobalPositionMs() >= 50_200L)
            } finally {
                longCtrl.release(stopService = true)
            }

            // D. Synthetic MP3 with ID3v2 CHAP markers
            val synthMp3 = buildSyntheticMp3WithChapters(File(workRoot, "authored_chapters.mp3"))
            val mp3Rec = db.importFromUri(Uri.fromFile(synthMp3), "authored_chapters.mp3", mimeType = "audio/mpeg")
            createdBookIds.add(mp3Rec.id)
            val mp3Manifest = LocalAudiobookImporter.readManifest(db.getBookFile(mp3Rec))!!
            check(mp3Manifest.sourceFormat == AudiobookSourceFormat.MP3)
            check(mp3Manifest.hasEmbeddedChapters)
            check(mp3Manifest.chapters.map { it.title } == listOf("Part Alpha", "Part Beta"))
            check(mp3Manifest.chapters[1].globalStartMs == 1_000L)

            // E. W3C Audiobook ZIP with manifest gap (track 1 missing; track 0 and track 2 present real M4B)
            val w3cZip = File(workRoot, "w3c_manifest_gap.audiobook")
            val w3cJson = """
                {
                  "name": "W3C Gap Edition",
                  "author": "Manifest Author",
                  "readingOrder": [
                    {"url": "audio/t1.m4b", "name": "Track One", "encodingFormat": "audio/mp4", "duration": "PT2.5S"},
                    {"url": "audio/t2_missing.m4b", "name": "Missing Middle", "encodingFormat": "audio/mp4", "duration": "PT3S"},
                    {"url": "audio/t3.m4b", "name": "Track Three", "encodingFormat": "audio/mp4", "duration": "PT2.5S"}
                  ]
                }
            """.trimIndent()
            ZipOutputStream(w3cZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(w3cJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("audio/t1.m4b"))
                zos.write(noChapM4b.readBytes())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("audio/t3.m4b"))
                zos.write(noChapM4b.readBytes())
                zos.closeEntry()
            }
            val gapRec = db.importFromUri(Uri.fromFile(w3cZip), "w3c_manifest_gap.audiobook", mimeType = "application/audiobook+zip")
            createdBookIds.add(gapRec.id)
            val gapFile = db.getBookFile(gapRec)
            val gapManifest = LocalAudiobookImporter.readManifest(gapFile)!!
            check(gapManifest.sourceFormat == AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP)
            check(gapManifest.tracks[1].missing)
            check(gapManifest.metadataWarnings.any { it.contains("missing_manifest_track:audio/t2_missing.m4b") })

            val gapCtrl = LocalAudiobookPlaybackController(ctx, gapRec.id, gapFile, gapManifest, db = db)
            try {
                gapCtrl.restoreSavedState()
                // Seeking to missing chapter 1 must cleanly advance to playable track 2 and play!
                gapCtrl.seekToChapter(1, autoPlay = true)
                waitUntil(5_000L) { gapCtrl.isPlaying && !gapCtrl.isPaused && gapCtrl.snapshot().trackIndex == 2 }
                check(gapCtrl.snapshot().trackIndex == 2)
            } finally {
                gapCtrl.release(stopService = true)
            }
        } finally {
            if (createdBookIds.isNotEmpty()) db.deleteBooks(createdBookIds)
            workRoot.deleteRecursively()
        }
    }

    private fun encodeRawAacMp4(
        cacheDir: File,
        stagingDir: File,
        prefix: String,
        segments: List<Pair<Long, Double>>,
    ): File {
        val specs = segments.mapIndexed { idx, (durMs, freq) ->
            val wav = writeSyntheticReadyChapter(cacheDir, prefix, idx, durMs, freq)
            NarrationExporter.ExportChapterSpec(idx, "Seg $idx", wav, listOf(0, 1, 2))
        }
        val outM4b = File(stagingDir, "${prefix}_raw.m4b")
        val res = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = prefix,
                bookTitle = prefix,
                bookAuthor = "Test",
                scope = NarrationExporter.ExportScope.BOOK,
                chapters = specs,
                profile = NarrationExporter.ExportProfile("on_device", "holos_fp32", 1.0f, linkedMapOf(), emptyList(), RECIPE_HEX),
            ),
            destination = NarrationExporter.FileExportDestination(outM4b),
            stagingDir = File(stagingDir, "${prefix}_sub").apply { mkdirs() },
        )
        check(res is NarrationExporter.ExportResult.Success) { "Encode helper failed: $res" }
        return outM4b
    }

    private fun writeSyntheticReadyChapter(dir: File, bookId: String, chIdx: Int, durationMs: Long, freqHz: Double): File {
        val wav = File(dir, "${bookId}_ch${chIdx}_${RECIPE_HEX}.wav")
        val numSamples = ((SAMPLE_RATE.toLong() * durationMs) / 1000L).toInt()
        val dataBytes = numSamples * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
        wav.outputStream().buffered(32_768).use { out ->
            out.write(header)
            val chunk = ByteArray(4096)
            var s = 0
            while (s < numSamples) {
                var pos = 0
                while (s < numSamples && pos < chunk.size) {
                    val sample = (sin(2.0 * Math.PI * freqHz * s / SAMPLE_RATE) * 12_000.0).toInt().toShort()
                    chunk[pos] = (sample.toInt() and 0xFF).toByte()
                    chunk[pos + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
                    pos += 2
                    s++
                }
                out.write(chunk, 0, pos)
            }
        }
        val tmpWav = File(dir, "tmp_${bookId}_ch${chIdx}.wav.part")
        wav.renameTo(tmpWav)
        val totalSamples = numSamples.toLong()
        val perBlock = totalSamples / 3L
        val entries = listOf(
            OfflineAudioCache.BlockEntry(0, 0L, perBlock),
            OfflineAudioCache.BlockEntry(1, perBlock, perBlock),
            OfflineAudioCache.BlockEntry(2, perBlock * 2L, totalSamples - perBlock * 2L),
        )
        OfflineAudioCache.publishAtomically(tmpWav, entries, SAMPLE_RATE, dataBytes.toLong(), wav)
        return wav
    }

    private fun buildSyntheticMp3WithChapters(target: File): File {
        fun frame(id: String, payload: ByteArray): ByteArray {
            val out = ByteArray(10 + payload.size)
            System.arraycopy(id.toByteArray(Charsets.ISO_8859_1), 0, out, 0, 4)
            ByteBuffer.wrap(out, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size)
            System.arraycopy(payload, 0, out, 10, payload.size)
            return out
        }
        fun textFrame(id: String, text: String): ByteArray = frame(id, byteArrayOf(3) + text.toByteArray(Charsets.UTF_8))
        fun chapFrame(elemId: String, startMs: Int, endMs: Int, title: String): ByteArray {
            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)
            dos.write(elemId.toByteArray(Charsets.ISO_8859_1))
            dos.writeByte(0)
            dos.writeInt(startMs)
            dos.writeInt(endMs)
            dos.writeInt(-1)
            dos.writeInt(-1)
            dos.write(textFrame("TIT2", title))
            dos.flush()
            return frame("CHAP", baos.toByteArray())
        }
        val frames = textFrame("TIT2", "Synthetic MP3") +
            textFrame("TPE1", "Authored MP3 Narrator") +
            chapFrame("c1", 0, 1_000, "Part Alpha") +
            chapFrame("c2", 1_000, 2_500, "Part Beta")
        val sz = frames.size
        val id3Hdr = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((sz shr 21) and 0x7F).toByte(), ((sz shr 14) and 0x7F).toByte(),
            ((sz shr 7) and 0x7F).toByte(), (sz and 0x7F).toByte(),
        )
        val mpeg = ByteArray(2048).apply {
            this[0] = 0xFF.toByte(); this[1] = 0xFB.toByte(); this[2] = 0x90.toByte(); this[3] = 0x00
        }
        target.writeBytes(id3Hdr + frames + mpeg)
        return target
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(80L)
        }
        check(predicate()) { "Condition not met within ${timeoutMs}ms" }
    }
}
