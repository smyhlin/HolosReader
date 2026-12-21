package com.holos.reader.audiobook

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.media.MediaPlayer
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.Mp4M4bMetadata
import com.holos.reader.tts.NarrationExporter
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.LocalAudiobookActivity
import com.holos.reader.ui.LocalAudiobookTools
import com.holos.reader.ui.UiTheme
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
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
                    check(act1.addBookmarkAtCurrentPosition() == BookDatabase.AudiobookBookmarkInsertResult.SAVED) { "Failed to add bookmark" }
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

    private fun <T> Instrumentation.onMain(block: () -> T): T {
        val task = FutureTask { block() }
        runOnMainSync(task)
        return task.get()
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    fun pausedRateChangesAndTimelineInput(inst: Instrumentation) {
        val ctx = inst.targetContext
        val prefs = ReaderPreferences(ctx)
        val oldLastBook = prefs.lastBookId
        val db = BookDatabase(ctx)
        val store = LocalAudiobookStateStore(ctx)
        val work = File(ctx.cacheDir, "local_controls_${System.nanoTime()}").apply { mkdirs() }
        var bookId: String? = null
        fun close(activity: LocalAudiobookActivity) {
            inst.onMain { activity.finish() }
            waitUntil(5_000) { inst.onMain { activity.isDestroyed } }
        }
        try {
            val source = encodeRawAacMp4(
                work, work, work.name, listOf(12_000L to 330.0, 12_000L to 440.0),
            )
            val book = db.importFromUri(Uri.fromFile(source), source.name, mimeType = "audio/mp4")
            bookId = book.id
            val intent = Intent(ctx, LocalAudiobookActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(LocalAudiobookActivity.EXTRA_BOOK_ID, book.id)
            }
            val activity = inst.startActivitySync(intent) as LocalAudiobookActivity
            try {
                val ctrl = checkNotNull(activity.controller)
                inst.onMain { ctrl.seekToGlobalMs(6_000, autoPlay = true) }
                // Inspect the actual decoder, not the controller's frozen paused snapshot.
                val player = inst.onMain {
                    val raw = checkNotNull(ctrl.javaClass.getDeclaredField("player").apply { isAccessible = true }.get(ctrl))
                    if (raw is MediaPlayer) raw else raw.javaClass.getDeclaredField("mp").apply { isAccessible = true }.get(raw) as MediaPlayer
                }
                waitUntil(5_000) {
                    ReaderAudioService.activeSessionToken != null &&
                        inst.onMain { player.isPlaying && player.currentPosition >= 6_400 }
                }
                val media = MediaController(ctx, checkNotNull(ReaderAudioService.activeSessionToken))
                fun pause() {
                    media.transportControls.pause()
                    waitUntil(5_000) {
                        ctrl.isPaused && media.playbackState?.state == PlaybackState.STATE_PAUSED &&
                            inst.onMain { !player.isPlaying }
                    }
                    inst.waitForIdleSync()
                }
                pause()
                val pausedMs = inst.onMain { player.currentPosition }
                val savedMs = ctrl.snapshot().globalPositionMs
                val views = inst.onMain { activity.window.decorView.descendants().toList() }
                val chip = views.filterIsInstance<TextView>().single { it.text == "1.0x" }
                val play = views.filterIsInstance<TextView>().single { it.text.startsWith("▶") }
                fun selectRate(label: String) {
                    inst.onMain { check(chip.performClick()) }
                    inst.waitForIdleSync()
                    inst.onMain {
                        val picker = WindowInspector.getGlobalWindowViews().asSequence()
                            .flatMap { it.descendants() }.filterIsInstance<ListView>()
                            .single { it.count == 6 && it.adapter.getItem(0) == "0.75x" }
                        val index = (0 until picker.count).single { picker.adapter.getItem(it) == label }
                        check(picker.performItemClick(picker.getChildAt(index - picker.firstVisiblePosition), index, picker.getItemIdAtPosition(index)))
                    }
                    inst.waitForIdleSync()
                    inst.onMain { check(chip.text == label) }
                    check(store.load(book.id)?.playbackSpeed == label.removeSuffix("x").toFloat())
                }
                selectRate("1.25x")
                inst.onMain { check(!player.isPlaying) }
                selectRate("1.75x")
                val start = SystemClock.elapsedRealtime()
                do {
                    inst.onMain {
                        check(!player.isPlaying && abs(player.currentPosition - pausedMs) < 100)
                        check(ctrl.isPaused && ctrl.snapshot().globalPositionMs == savedMs)
                        check(play.text.startsWith("▶"))
                    }
                    check(media.playbackState?.state == PlaybackState.STATE_PAUSED)
                    SystemClock.sleep(200)
                } while (SystemClock.elapsedRealtime() - start < 5_000)
                inst.onMain { check(!player.isPlaying && abs(player.currentPosition - pausedMs) < 100) }

                fun resume(expectedMs: Long) {
                    val requestedAt = SystemClock.elapsedRealtime()
                    media.transportControls.play()
                    waitUntil(5_000) {
                        media.playbackState?.state == PlaybackState.STATE_PLAYING &&
                            media.playbackState?.playbackSpeed == ctrl.getCurrentSpeed() && inst.onMain {
                                player.isPlaying && player.playbackParams.speed == ctrl.getCurrentSpeed() &&
                                    player.currentPosition > expectedMs + 100 && play.text.startsWith("⏸")
                            }
                    }
                    val actual = inst.onMain { player.currentPosition }
                    val elapsed = SystemClock.elapsedRealtime() - requestedAt
                    check(actual <= expectedMs + elapsed * ctrl.getCurrentSpeed() + 400) {
                        "Resume jumped from $expectedMs to $actual in $elapsed ms"
                    }
                }
                resume(savedMs)
                selectRate("1.25x")
                waitUntil(3_000) {
                    inst.onMain { player.isPlaying && player.playbackParams.speed == 1.25f } &&
                        media.playbackState?.playbackSpeed == 1.25f
                }
                pause()
                val seek = views.filterIsInstance<SeekBar>().single()
                val updates = mutableListOf<Long>()
                val target = inst.onMain {
                    ctrl.listener = object : LocalAudiobookPlaybackController.Listener by activity {
                        override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {
                            updates.add(snapshot.globalPositionMs)
                            activity.onStateChanged(snapshot)
                        }
                    }
                    exerciseSeekInput(activity, seek, ctrl)
                }
                inst.waitForIdleSync()
                inst.onMain {
                    ctrl.listener = activity
                    check(updates.count { it == target } == 1) { "Expected one drag commit to $target, got $updates" }
                }
                waitUntil(3_000) { inst.onMain { !player.isPlaying && abs(player.currentPosition - target) < 200 } }
                check(store.load(book.id)?.globalPositionMs == target)
                resume(target)
                pause()
            } finally {
                close(activity)
            }

            waitUntil(5_000) { ReaderAudioService.activeSessionToken == null }
            val reopened = inst.startActivitySync(intent) as LocalAudiobookActivity
            try {
                inst.onMain {
                    check(reopened.controller?.getCurrentSpeed() == 1.25f)
                    check(reopened.window.decorView.descendants().filterIsInstance<TextView>().any { it.text == "1.25x" })
                }
                val list = inst.onMain { reopened.window.decorView.descendants().filterIsInstance<ListView>().single() }
                inst.onMain { list.setSelection(list.count - 1) }
                inst.waitForIdleSync()
                inst.onMain {
                    val last = list.count - 1
                    val chapter = checkNotNull(list.getChildAt(last - list.firstVisiblePosition))
                    check(chapter.getLocalVisibleRect(Rect()))
                    check(list.performItemClick(chapter, last, list.getItemIdAtPosition(last)))
                    check(reopened.controller?.getCurrentChapterIndex() == 1)
                }
            } finally {
                close(reopened)
            }
        } finally {
            prefs.lastBookId = oldLastBook
            bookId?.let { store.clear(it); db.deleteBooks(listOf(it)) }
            db.close()
            work.deleteRecursively()
        }
    }

    private fun exerciseSeekInput(
        activity: LocalAudiobookActivity,
        bar: SeekBar,
        controller: LocalAudiobookPlaybackController,
    ): Long {
        val total = controller.snapshot().totalDurationMs
        fun position() = total * bar.progress / bar.max
        fun commit(action: () -> Boolean) {
            val before = controller.snapshot().globalPositionMs
            check(action())
            check(controller.isPaused && controller.snapshot().globalPositionMs == position() && before != position())
        }
        bar.progress = 100
        check(controller.snapshot().globalPositionMs != position())
        commit {
            bar.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 600f)
            })
        }
        check(bar.progress == 600)
        commit { bar.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) }
        commit { bar.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null) }
        for (key in listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT)) {
            commit { bar.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)) }
            bar.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        }
        val before = controller.snapshot()
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, fraction: Float) {
            val x = bar.paddingLeft + fraction * (bar.width - bar.paddingLeft - bar.paddingRight)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, bar.height / 2f, 0)
            try { check(bar.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 0.6f)
        touch(MotionEvent.ACTION_MOVE, 0.35f)
        touch(MotionEvent.ACTION_MOVE, 0.2f)
        val preview = position()
        check(controller.snapshot().globalPositionMs == before.globalPositionMs && preview != before.globalPositionMs)
        activity.onStateChanged(before)
        check(position() == preview)
        check(activity.window.decorView.descendants().filterIsInstance<TextView>()
            .any { it.text == AudiobookTimeline.formatDurationMs(preview) })
        touch(MotionEvent.ACTION_UP, 0.2f)
        check(controller.isPaused && controller.snapshot().globalPositionMs == preview)
        return preview
    }

    fun narrowToolsRemainTappable(inst: Instrumentation) {
        val ctx = inst.targetContext
        val prefs = ReaderPreferences(ctx)
        val language = prefs.appLanguage
        try {
            for (lang in listOf(AppStrings.LANG_EN, AppStrings.LANG_UK)) {
                prefs.appLanguage = lang
                for (scale in listOf(1f, 1.35f, 2f)) {
                    val scaled = ctx.createConfigurationContext(Configuration().apply { fontScale = scale })
                    inst.onMain {
                        val taps = mutableListOf<String>()
                        val tools = LocalAudiobookTools(
                            scaled, UiTheme.palette(prefs.theme),
                            { taps.add("speed") }, { taps.add("sleep") }, { taps.add("add") }, { taps.add("list") },
                        )
                        val buttons = tools.descendants().filterIsInstance<TextView>().toList()
                        val density = scaled.resources.displayMetrics.density
                        val off = LocalAudiobookPlaybackController.Snapshot(
                            false, false, 0, 60_000, 0, "Test", 0, 1.75f, 0, false,
                        )
                        for (widthDp in listOf(320, 360)) {
                            val width = ((widthDp - 32) * density).toInt()
                            var countdownHeight = 0
                            for (snapshot in listOf(
                                off, off.copy(sleepRemainingMs = 3_600_000), off.copy(sleepRemainingMs = 3_599_000),
                                off.copy(sleepRemainingMs = 1_000), off.copy(sleepEndOfChapter = true),
                            )) {
                                tools.render(snapshot)
                                tools.measure(
                                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                                )
                                tools.layout(0, 0, width, tools.measuredHeight)
                                if (snapshot.sleepRemainingMs > 0) {
                                    if (countdownHeight == 0) countdownHeight = tools.height
                                    check(tools.height == countdownHeight) { "Tick resized $lang/$scale/$widthDp" }
                                }
                                val sleep = AppStrings.t(scaled, "Сон", "Sleep")
                                val sleepText = when {
                                    snapshot.sleepEndOfChapter -> "$sleep\n" + AppStrings.t(scaled, "Розділ", "Chapter")
                                    snapshot.sleepRemainingMs > 0 -> "$sleep\n" + AudiobookTimeline.formatDurationMs(snapshot.sleepRemainingMs)
                                    else -> sleep
                                }
                                check(buttons.map { it.text.toString() } == listOf(
                                    "1.75x", sleepText, AppStrings.t(scaled, "+ Закладка", "+ Bookmark"),
                                    AppStrings.t(scaled, "Закладки", "Bookmarks"),
                                ))
                                val rects = mutableListOf<Rect>()
                                taps.clear()
                                for (button in buttons) {
                                    val bounds = Rect().also(button::getDrawingRect)
                                    tools.offsetDescendantRectToMyCoords(button, bounds)
                                    check(Rect(0, 0, width, tools.height).contains(bounds)) { "${button.text}: $bounds outside ${width}x${tools.height}" }
                                    check(rects.none { Rect.intersects(it, bounds) }) {
                                        "${button.text} at $lang/$scale/$widthDp: $bounds overlaps $rects"
                                    }
                                    rects.add(bounds)
                                    check(button.width >= (48 * density).roundToInt() && button.height >= (48 * density).roundToInt())
                                    check(button.lineCount == 1 + button.text.count { it == '\n' }) {
                                        "Wrapped '${button.text}' at $lang/$scale/$widthDp"
                                    }
                                    check(button.performClick())
                                }
                                check(taps == listOf("speed", "sleep", "add", "list"))
                            }
                        }
                    }
                }
            }
        } finally {
            prefs.appLanguage = language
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
