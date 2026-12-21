package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.MediaOverlayClip
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.ResolvedClipTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executor

class MediaOverlayPlaybackControllerLifecycleTest {

    private class FakeOverlayAudioPlayer(
        override val durationMs: Long = 30_000L,
    ) : OverlayAudioPlayer {
        override var isPlaying: Boolean = false
        override var currentPositionMs: Long = 0L
        var startCount: Int = 0
        var pauseCount: Int = 0
        var releaseCount: Int = 0
        val seekHistory = mutableListOf<Long>()
        val speedHistory = mutableListOf<Pair<Float, Boolean>>()
        var rejectSpeed: Boolean = false
        private var completionListener: (() -> Unit)? = null
        private var errorListener: ((Int, Int) -> Boolean)? = null

        override fun seekToMs(positionMs: Long) {
            currentPositionMs = positionMs
            seekHistory.add(positionMs)
        }

        override fun setSpeed(speed: Float, keepPaused: Boolean) {
            if (rejectSpeed) throw IllegalStateException("Unsupported playback speed $speed")
            speedHistory.add(speed to keepPaused)
        }

        override fun start() {
            isPlaying = true
            startCount++
        }

        override fun pause() {
            isPlaying = false
            pauseCount++
        }

        override fun setOnCompletionListener(listener: (() -> Unit)?) {
            completionListener = listener
        }

        override fun setOnErrorListener(listener: ((what: Int, extra: Int) -> Boolean)?) {
            errorListener = listener
        }

        override fun release() {
            isPlaying = false
            releaseCount++
            completionListener = null
            errorListener = null
        }

        fun fireCompletion() {
            completionListener?.invoke()
        }

        fun fireError(what: Int = 1, extra: Int = -1004): Boolean =
            errorListener?.invoke(what, extra) ?: false
    }

    private class FakeMainPoster : OverlayMainPoster {
        val postedQueue = ArrayDeque<Runnable>()
        val delayedQueue = ArrayDeque<Runnable>()

        override fun post(runnable: Runnable) {
            postedQueue.addLast(runnable)
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayedQueue.addLast(runnable)
        }

        override fun removeCallbacks(runnable: Runnable) {
            postedQueue.removeAll { it === runnable }
            delayedQueue.removeAll { it === runnable }
        }

        fun drainPosted() {
            while (postedQueue.isNotEmpty()) {
                postedQueue.removeFirst().run()
            }
        }

        fun runNextDelayed(): Boolean {
            val next = delayedQueue.removeFirstOrNull() ?: return false
            next.run()
            return true
        }
    }

    private data class SavedCheckpoint(
        val bookId: String,
        val chapterIndex: Int,
        val clipIndex: Int,
        val audioPositionMs: Long,
    )

    private class FakeResumePersistence : OverlayResumePersistence {
        val saves = mutableListOf<SavedCheckpoint>()
        override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) {
            saves.add(SavedCheckpoint(bookId, chapterIndex, clipIndex, audioPositionMs))
        }
        val last: SavedCheckpoint? get() = saves.lastOrNull()
    }

    private class RecordingListener : MediaOverlayPlaybackController.Listener {
        val stateEvents = mutableListOf<Triple<Boolean, Boolean, String>>()
        val clipEvents = mutableListOf<Pair<Int, Long>>()
        var chapterFinishedCount: Int = 0
        val errors = mutableListOf<String>()

        override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {
            stateEvents.add(Triple(isPlaying, isPaused, statusText))
        }

        override fun onActiveClipChanged(
            clip: MediaOverlayClip,
            target: ResolvedClipTarget?,
            chapterPositionMs: Long,
            totalDurationMs: Long,
        ) {
            clipEvents.add(clip.index to chapterPositionMs)
        }

        override fun onMissingAudioFallback(event: MediaOverlayFallbackEvent) = Unit

        override fun onChapterFinished() {
            chapterFinishedCount++
        }

        override fun onError(message: String) {
            errors.add(message)
        }
    }

    private fun sampleDocument(): Pair<MediaOverlayDocument, ParsedChapter> {
        val clips = listOf(
            MediaOverlayClip(
                index = 0,
                parId = "p0",
                textHref = "ch1.xhtml#p0",
                textPath = "ch1.xhtml",
                textFragment = "p0",
                audioHref = "audio/ch1.mp3",
                audioPath = "audio/ch1.mp3",
                clipBeginMs = 0L,
                clipEndMs = 10_000L,
            ),
            MediaOverlayClip(
                index = 1,
                parId = "p1",
                textHref = "ch1.xhtml#p1",
                textPath = "ch1.xhtml",
                textFragment = "p1",
                audioHref = "audio/ch1.mp3",
                audioPath = "audio/ch1.mp3",
                clipBeginMs = 10_000L,
                clipEndMs = 20_000L,
            ),
            MediaOverlayClip(
                index = 2,
                parId = "p2",
                textHref = "ch1.xhtml#p2",
                textPath = "ch1.xhtml",
                textFragment = "p2",
                audioHref = "audio/ch1.mp3",
                audioPath = "audio/ch1.mp3",
                clipBeginMs = 20_000L,
                clipEndMs = 30_000L,
            ),
        )
        val doc = MediaOverlayDocument(
            smilPath = "smil/ch1.smil",
            spineIndex = 0,
            spineHref = "ch1.xhtml",
            clips = clips,
            declaredDurationMs = 30_000L,
        )
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(index = 0, type = BlockType.PARAGRAPH, text = "Clip zero text.", anchorId = "p0"),
                ReaderBlock(index = 1, type = BlockType.PARAGRAPH, text = "Clip one text.", anchorId = "p1"),
                ReaderBlock(index = 2, type = BlockType.PARAGRAPH, text = "Clip two text.", anchorId = "p2"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1, "p2" to 2),
        )
        return doc to chapter
    }

    private fun createHarness(): QuadHarness {
        val poster = FakeMainPoster()
        val persistence = FakeResumePersistence()
        val createdPlayers = mutableListOf<FakeOverlayAudioPlayer>()
        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = persistence,
            mainPoster = poster,
            playerFactory = { _, _ ->
                FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdPlayers.add(it) }
            },
            audioExtractor = { _, entry -> File("/tmp/fake-$entry") },
        )
        val listener = RecordingListener()
        controller.setListener(listener)
        return QuadHarness(controller, poster, persistence, createdPlayers, listener)
    }

    private data class QuadHarness(
        val controller: MediaOverlayPlaybackController,
        val poster: FakeMainPoster,
        val persistence: FakeResumePersistence,
        val players: MutableList<FakeOverlayAudioPlayer>,
        val listener: RecordingListener,
    )

    @Test
    fun lateCompletionAfterRewindInsideFirstClipDoesNotAdvanceToNextClip() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
        )
        val player = h.players.single()
        assertEquals(0, h.controller.currentClipIndex)
        assertTrue(h.controller.isPlaying)
        assertFalse(h.controller.isPaused)

        // Completion fires on player and queues runnable on mainPoster.
        player.fireCompletion()
        assertEquals(1, h.poster.postedQueue.size)

        // User rewinds inside the same first clip BEFORE the queued completion runs.
        assertTrue(h.controller.seekToChapterPositionMs(2_800L))
        assertEquals(0, h.controller.currentClipIndex)
        assertEquals(2_800L, player.currentPositionMs)

        // Drain the late completion runnable: must be ignored.
        h.poster.drainPosted()

        assertTrue(h.controller.isPlaying)
        assertFalse(h.controller.isPaused)
        assertTrue(player.isPlaying)
        assertEquals(0, h.controller.currentClipIndex)
        assertEquals(2_800L, player.currentPositionMs)
        assertEquals(0 to 2_800L, h.listener.clipEvents.last())
        assertEquals(SavedCheckpoint("book-1", 0, 0, 2_800L), h.persistence.last)
        assertEquals(0, h.listener.chapterFinishedCount)
    }

    @Test
    fun lateCompletionAfterRewindInsideLastClipDoesNotFinishChapter() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 2,
        )
        val player = h.players.single()
        assertEquals(2, h.controller.currentClipIndex)

        player.fireCompletion()
        assertEquals(1, h.poster.postedQueue.size)

        assertTrue(h.controller.seekToChapterPositionMs(23_200L))
        h.poster.drainPosted()

        assertTrue(h.controller.isPlaying)
        assertFalse(h.controller.isPaused)
        assertTrue(player.isPlaying)
        assertEquals(2, h.controller.currentClipIndex)
        assertEquals(23_200L, player.currentPositionMs)
        assertEquals(2 to 23_200L, h.listener.clipEvents.last())
        assertEquals(SavedCheckpoint("book-1", 0, 2, 23_200L), h.persistence.last)
        assertEquals(0, h.listener.chapterFinishedCount)
    }

    @Test
    fun lateCompletionAfterRewindFromLastClipToFirstClipDoesNotFinishChapter() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 2,
        )
        val player = h.players.single()
        assertEquals(2, h.controller.currentClipIndex)

        player.fireCompletion()
        assertEquals(1, h.poster.postedQueue.size)

        assertTrue(h.controller.seekToChapterPositionMs(3_500L))
        h.poster.drainPosted()

        assertTrue(h.controller.isPlaying)
        assertFalse(h.controller.isPaused)
        assertTrue(player.isPlaying)
        assertEquals(0, h.controller.currentClipIndex)
        assertEquals(3_500L, player.currentPositionMs)
        assertEquals(0 to 3_500L, h.listener.clipEvents.last())
        assertEquals(SavedCheckpoint("book-1", 0, 0, 3_500L), h.persistence.last)
        assertEquals(0, h.listener.chapterFinishedCount)
    }

    @Test
    fun coincidingPollAndCompletionAdvancesExactlyOnce() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
        )
        val player = h.players.single()
        player.currentPositionMs = 9_990L

        // Completion queues advance, and poll also detects end-of-clip boundary.
        player.fireCompletion()
        assertTrue(h.poster.runNextDelayed())
        assertEquals(1, h.controller.currentClipIndex)

        // Draining the queued completion for clip 0 must NOT advance a second time to clip 2.
        h.poster.drainPosted()
        assertEquals(1, h.controller.currentClipIndex)
        assertTrue(h.controller.isPlaying)
        assertEquals(0, h.listener.chapterFinishedCount)
    }

    @Test
    fun pauseBeforeFocusGrantRemainsPausedWhenGrantArrives() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        val gen = h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            requireFocusGrant = true,
        )
        assertTrue(h.players.isEmpty())

        h.controller.pauseIfPlaying(immediate = true)
        assertTrue(h.controller.isPlaying)
        assertTrue(h.controller.isPaused)

        // Focus grant arrives after pause: must NOT start MediaPlayer.
        h.controller.onAudioFocusGranted(gen)
        assertTrue(h.controller.isPlaying)
        assertTrue(h.controller.isPaused)
        assertTrue("MediaPlayer must not be created or started while paused", h.players.isEmpty())

        // Explicit resume later starts playback at the requested offset.
        assertTrue(h.controller.resumeIfPaused())
        assertFalse(h.controller.isPaused)
        assertEquals(1, h.players.size)
        assertTrue(h.players.single().isPlaying)
        assertEquals(0L, h.players.single().currentPositionMs)
    }

    @Test
    fun seekBeforeFocusGrantDefersStartAndUsesLatestTargetOnGrant() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        val gen = h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            requireFocusGrant = true,
        )
        assertTrue(h.players.isEmpty())

        // Seek while still waiting for focus grant: must NOT start player early.
        assertTrue(h.controller.seekToChapterPositionMs(14_500L))
        assertTrue("MediaPlayer must not start before audio focus grant", h.players.isEmpty())
        assertEquals(1, h.controller.currentClipIndex)
        assertEquals(14_500L, h.controller.currentAudioPositionMs())

        // Focus grant arrives: starts once at 14,500ms (clip 1), NOT clip 0 / 0ms.
        h.controller.onAudioFocusGranted(gen)
        assertEquals(1, h.players.size)
        val player = h.players.single()
        assertTrue(player.isPlaying)
        assertEquals(1, h.controller.currentClipIndex)
        assertEquals(14_500L, player.currentPositionMs)
        assertEquals(listOf(14_500L), player.seekHistory)
    }

    @Test
    fun seekAndPauseBeforeFocusGrantRemainsSilentAtLatestTargetUntilResume() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        val gen = h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            requireFocusGrant = true,
        )

        assertTrue(h.controller.seekToChapterPositionMs(14_500L))
        h.controller.pauseIfPlaying(immediate = true)
        h.controller.onAudioFocusGranted(gen)

        assertTrue(h.controller.isPlaying)
        assertTrue(h.controller.isPaused)
        assertTrue(h.players.isEmpty())
        assertEquals(SavedCheckpoint("book-1", 0, 1, 14_500L), h.persistence.last)

        assertTrue(h.controller.resumeIfPaused())
        assertEquals(1, h.players.size)
        assertTrue(h.players.single().isPlaying)
        assertEquals(1, h.controller.currentClipIndex)
        assertEquals(14_500L, h.players.single().currentPositionMs)
    }

    @Test
    fun focusDenialNeverInheritsPriorSessionPosition() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        // Session 1 plays and stops at 8,300ms.
        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
        )
        h.players.single().currentPositionMs = 8_300L
        h.controller.stop()
        assertEquals(SavedCheckpoint("book-1", 0, 0, 8_300L), h.persistence.last)

        // Session 2 starts fresh at clip 0 (0ms) waiting for focus, then focus is denied.
        val gen2 = h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            requireFocusGrant = true,
        )
        h.controller.onAudioFocusDenied(gen2)

        assertTrue(h.controller.isPlaying)
        assertTrue(h.controller.isPaused)
        assertEquals(0L, h.controller.currentAudioPositionMs())
        assertEquals(SavedCheckpoint("book-1", 0, 0, 0L), h.persistence.last)
    }

    @Test
    fun seekDuringPausePreservesPausedStateWithoutIntermediatePlayingFrames() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
        )
        val player = h.players.single()
        assertEquals(1, player.startCount)

        h.controller.pauseIfPlaying(immediate = true)
        assertTrue(h.controller.isPlaying)
        assertTrue(h.controller.isPaused)
        assertFalse(player.isPlaying)

        val stateCountBeforeSeek = h.listener.stateEvents.size
        // Seek via clip index (scrubber drag release / TalkBack) and via fraction (MediaSession onSeekTo).
        assertTrue(h.controller.seekToClip(1, allowSkippable = true))
        assertTrue(h.controller.seekToFraction(0.75f))

        val eventsAfterSeek = h.listener.stateEvents.drop(stateCountBeforeSeek)
        assertTrue(eventsAfterSeek.isNotEmpty())
        assertTrue(
            "Seek during pause must never emit an intermediate Playing state",
            eventsAfterSeek.all { (playing, paused, _) -> playing && paused },
        )
        assertTrue(h.controller.isPlaying)
        assertTrue(h.controller.isPaused)
        assertFalse(player.isPlaying)
        assertEquals("Player must not start while paused", 1, player.startCount)
        assertEquals(2, h.controller.currentClipIndex)
        assertEquals(22_500L, player.currentPositionMs)

        // Explicit resume starts from the latest paused seek target.
        assertTrue(h.controller.resumeIfPaused())
        assertFalse(h.controller.isPaused)
        assertTrue(player.isPlaying)
        assertEquals(2, player.startCount)
        assertEquals(22_500L, player.currentPositionMs)
    }

    @Test
    fun seekDuringActivePlaybackContinuesPlaying() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
        )
        val player = h.players.single()
        assertTrue(player.isPlaying)

        assertTrue(h.controller.seekToClip(2, allowSkippable = true))
        assertTrue(h.controller.isPlaying)
        assertFalse(h.controller.isPaused)
        assertTrue(player.isPlaying)
        assertEquals(2, h.controller.currentClipIndex)
        assertEquals(20_000L, player.currentPositionMs)
    }

    @Test
    fun midClipSpeedChangePublishesStateWithoutRestartingAndIgnoresRejectedRate() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay(
            bookId = "book-1",
            epubFile = File("/tmp/fake.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
        )
        val player = h.players.single()
        player.currentPositionMs = 4_200L
        val stateCountBeforeSpeed = h.listener.stateEvents.size

        // 1x -> 2x -> 0.8x mid-clip updates rate and emits state refresh without restarting clip.
        assertTrue(h.controller.setPlaybackSpeed(2.0f))
        assertEquals(2.0f, h.controller.playbackSpeed, 0.001f)
        assertEquals(4_200L to 30_000L, h.controller.currentChapterTimingMs())
        assertEquals(1, player.startCount)
        assertEquals(stateCountBeforeSpeed + 1, h.listener.stateEvents.size)
        assertEquals(Triple(true, false, "Playing Media Overlay"), h.listener.stateEvents.last())

        assertTrue(h.controller.setPlaybackSpeed(0.8f))
        assertEquals(0.8f, h.controller.playbackSpeed, 0.001f)
        assertEquals(stateCountBeforeSpeed + 2, h.listener.stateEvents.size)

        // Rejected rate leaves previous effective rate intact and emits no stale refresh.
        player.rejectSpeed = true
        assertFalse(h.controller.setPlaybackSpeed(2.4f))
        assertEquals(0.8f, h.controller.playbackSpeed, 0.001f)
        assertEquals(stateCountBeforeSpeed + 2, h.listener.stateEvents.size)

        // While paused, speed change keeps playback paused and position fixed; resume keeps selected rate.
        player.rejectSpeed = false
        h.controller.pauseIfPlaying(immediate = true)
        player.currentPositionMs = 6_500L
        val stateCountWhilePaused = h.listener.stateEvents.size
        assertTrue(h.controller.setPlaybackSpeed(1.5f))
        assertEquals(1.5f, h.controller.playbackSpeed, 0.001f)
        assertEquals(true to true, h.controller.isPlaying to h.controller.isPaused)
        assertEquals(6_500L, h.controller.currentAudioPositionMs())
        assertEquals(Triple(true, true, "Paused"), h.listener.stateEvents.last())
        assertEquals(stateCountWhilePaused + 1, h.listener.stateEvents.size)
        assertEquals(1.5f to true, player.speedHistory.last())

        assertTrue(h.controller.resumeIfPaused())
        assertEquals(1.5f to false, player.speedHistory.last())
        assertEquals(Triple(true, false, "Playing Media Overlay"), h.listener.stateEvents.last())
    }

    @Test
    fun extractAudioAllowsConsecutiveDotsInFilenameAndRejectsParentTraversal() {
        val tempDir = java.nio.file.Files.createTempDirectory("holos_r555_").toFile()
        try {
            val epub = File(tempDir, "dots.epub")
            val cacheDir = File(tempDir, "cache")
            val payloadA = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            val payloadB = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)

            java.util.zip.ZipOutputStream(java.io.FileOutputStream(epub)).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("Audio/Part..01.mp3"))
                zos.write(payloadA)
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("Audio/Part.01.mp3"))
                zos.write(payloadB)
                zos.closeEntry()
            }

            assertTrue(MediaOverlayPlaybackController.isSafeEpubAudioEntryPath("Audio/Part..01.mp3"))
            assertTrue(MediaOverlayPlaybackController.isSafeEpubAudioEntryPath("Audio/Part.01.mp3"))
            assertFalse(MediaOverlayPlaybackController.isSafeEpubAudioEntryPath(""))
            assertFalse(MediaOverlayPlaybackController.isSafeEpubAudioEntryPath("../secret.mp3"))
            assertFalse(MediaOverlayPlaybackController.isSafeEpubAudioEntryPath("Audio/../secret.mp3"))
            assertFalse(MediaOverlayPlaybackController.isSafeEpubAudioEntryPath("Audio/./Part.01.mp3"))

            val twoDotFile = MediaOverlayPlaybackController.extractAudioEntryFromZip(epub, "Audio/Part..01.mp3", cacheDir)
            val oneDotFile = MediaOverlayPlaybackController.extractAudioEntryFromZip(epub, "Audio/Part.01.mp3", cacheDir)
            assertTrue(twoDotFile != null && twoDotFile.exists())
            assertTrue(oneDotFile != null && oneDotFile.exists())
            assertTrue(twoDotFile!!.readBytes().contentEquals(payloadA))
            assertTrue(oneDotFile!!.readBytes().contentEquals(payloadB))
            assertTrue(twoDotFile.absolutePath != oneDotFile.absolutePath)

            // Traversal and missing entries remain rejected.
            assertEquals(null, MediaOverlayPlaybackController.extractAudioEntryFromZip(epub, "../Audio/Part.01.mp3", cacheDir))
            assertEquals(null, MediaOverlayPlaybackController.extractAudioEntryFromZip(epub, "Audio/../Part.01.mp3", cacheDir))
            assertEquals(null, MediaOverlayPlaybackController.extractAudioEntryFromZip(epub, "Audio/Missing.mp3", cacheDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun caseDistinctAudioFilesSwitchPlayersAtContiguousDiscontinuousAndNextBoundaries() {
        val poster = FakeMainPoster()
        val persistence = FakeResumePersistence()
        val loadedFiles = mutableListOf<Pair<String, FakeOverlayAudioPlayer>>()
        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = persistence,
            mainPoster = poster,
            playerFactory = { file, _ ->
                FakeOverlayAudioPlayer(durationMs = 6_000L).also { loadedFiles.add(file.absolutePath to it) }
            },
            audioExtractor = { _, entry -> File("/tmp/case-cache/$entry") },
        )
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "First paragraph.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Second paragraph.", anchorId = "p1"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Third paragraph.", anchorId = "p2"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1, "p2" to 2),
        )

        // 1. Discontinuous boundary (both 0-2s) + Next button: Audio/Part.wav -> Audio/part.wav.
        val discDoc = MediaOverlayDocument(
            smilPath = "ch1.smil",
            spineIndex = 0,
            spineHref = "ch1.xhtml",
            clips = listOf(
                MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "Audio/Part.wav", "Audio/Part.wav", 0L, 2_000L),
                MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "Audio/part.wav", "Audio/part.wav", 0L, 2_000L),
                MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "Audio/part.wav", "Audio/part.wav", 2_000L, 4_000L),
            ),
        )
        controller.startOverlay("book-case", File("/tmp/fake.epub"), discDoc, chapter, startClipIndex = 0)
        assertEquals(1, loadedFiles.size)
        assertEquals("/tmp/case-cache/Audio/Part.wav", loadedFiles[0].first)

        // Advance via completion to Audio/part.wav -> must create a new player for the distinct file.
        loadedFiles[0].second.fireCompletion()
        poster.drainPosted()
        assertEquals(2, loadedFiles.size)
        assertEquals("/tmp/case-cache/Audio/part.wav", loadedFiles[1].first)
        assertEquals(1, controller.currentClipIndex)

        // Contiguous same exact file (Audio/part.wav 0-2s -> 2-4s) still reuses the player.
        loadedFiles[1].second.fireCompletion()
        poster.drainPosted()
        assertEquals(2, loadedFiles.size)
        assertEquals(2, controller.currentClipIndex)

        // Next jump from clip 0 to clip 1 also switches player.
        assertTrue(controller.seekToClip(0))
        assertEquals(3, loadedFiles.size)
        assertEquals("/tmp/case-cache/Audio/Part.wav", loadedFiles[2].first)
        assertTrue(controller.jumpClip(+1))
        assertEquals(4, loadedFiles.size)
        assertEquals("/tmp/case-cache/Audio/part.wav", loadedFiles[3].first)

        // 2. Contiguous boundary (0-2s -> 2-4s) across case-distinct files must NOT reuse player.
        val contDoc = MediaOverlayDocument(
            smilPath = "ch1.smil",
            spineIndex = 0,
            spineHref = "ch1.xhtml",
            clips = listOf(
                MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "Audio/Part.wav", "Audio/Part.wav", 0L, 2_000L),
                MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "Audio/part.wav", "Audio/part.wav", 2_000L, 4_000L),
            ),
        )
        loadedFiles.clear()
        controller.startOverlay("book-case", File("/tmp/fake.epub"), contDoc, chapter, startClipIndex = 0)
        assertEquals(1, loadedFiles.size)
        loadedFiles[0].second.fireCompletion()
        poster.drainPosted()
        assertEquals(2, loadedFiles.size)
        assertEquals("/tmp/case-cache/Audio/part.wav", loadedFiles[1].first)
        assertEquals(2_000L, loadedFiles[1].second.currentPositionMs)
    }

    @Test
    fun asyncDecodeErrorRecoversToNextPlayableClipOnceWithoutStalePoller() {
        val h = createHarness()
        val clips = listOf(
            MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "audio/bad.mp3", "audio/bad.mp3", 0L, null),
            MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "audio/good.mp3", "audio/good.mp3", 0L, 10_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Unbounded bad clip.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Good second clip.", anchorId = "p1"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1),
        )

        h.controller.startOverlay("book-err", File("/tmp/fake.epub"), doc, chapter, startClipIndex = 0)
        val failedPlayer = h.players.single()
        assertTrue(failedPlayer.isPlaying)

        // Inject async decode error + stale queued completion; only one recovery should happen.
        assertTrue(failedPlayer.fireError(1, -1004))
        failedPlayer.fireCompletion()
        h.poster.drainPosted()

        assertEquals(1, failedPlayer.releaseCount)
        assertEquals(2, h.players.size)
        assertTrue(h.players[1].isPlaying)
        assertEquals(1, h.controller.currentClipIndex)
        assertEquals(1, h.controller.recordedFallbacks.size)
        assertTrue(h.controller.recordedFallbacks.single().recoveredBySkipping)
        assertEquals(0, h.listener.chapterFinishedCount)
        assertTrue(h.listener.errors.isEmpty())
    }

    @Test
    fun asyncDecodeErrorOnFinalClipStopsWithFallbackErrorWithoutChapterCompletion() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay("book-err", File("/tmp/fake.epub"), doc, chapter, startClipIndex = 2)
        val player = h.players.single()
        assertTrue(player.fireError(1, -1004))
        h.poster.drainPosted()

        assertFalse(h.controller.isPlaying)
        assertFalse(h.controller.isPaused)
        assertEquals(1, player.releaseCount)
        assertEquals(0, h.listener.chapterFinishedCount)
        assertEquals(1, h.listener.errors.size)
        assertEquals(1, h.controller.recordedFallbacks.size)
        assertFalse(h.controller.recordedFallbacks.single().recoveredBySkipping)
    }

    @Test
    fun asyncDecodeErrorWhilePausedNeverResumesAndStalePlayerErrorIsIgnored() {
        val h = createHarness()
        val (doc, chapter) = sampleDocument()

        h.controller.startOverlay("book-err", File("/tmp/fake.epub"), doc, chapter, startClipIndex = 0)
        val firstPlayer = h.players.single()

        // Pause, then inject decode error on active player: must stop cleanly, never resume playing.
        h.controller.pauseIfPlaying(immediate = true)
        assertTrue(firstPlayer.fireError(1, -1004))
        h.poster.drainPosted()
        assertFalse(h.controller.isPlaying)
        assertEquals(1, h.players.size)
        assertEquals(1, h.listener.errors.size)

        // Start a fresh session; a stale error from firstPlayer must not disturb the new player.
        h.controller.startOverlay("book-err", File("/tmp/fake.epub"), doc, chapter, startClipIndex = 0)
        val secondPlayer = h.players[1]
        assertTrue(secondPlayer.isPlaying)
        firstPlayer.fireError(1, -1004)
        h.poster.drainPosted()
        assertTrue(h.controller.isPlaying)
        assertTrue(secondPlayer.isPlaying)
    }

    private class QueuedExecutor : Executor {
        val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
        fun drainAll() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    @Test
    fun asyncExtractionAllowsPauseAndStopBeforeLoadCompletesWithoutStaleStart() {
        val poster = FakeMainPoster()
        val io = QueuedExecutor()
        val persistence = FakeResumePersistence()
        val listener = RecordingListener()
        val createdPlayers = mutableListOf<FakeOverlayAudioPlayer>()

        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = persistence,
            mainPoster = poster,
            playerFactory = { _, _ -> FakeOverlayAudioPlayer(durationMs = 20_000L).also(createdPlayers::add) },
            audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
            ioExecutor = io,
        )
        controller.setListener(listener)

        val (doc, chapter) = sampleDocument()

        // 1. Stop while extraction is queued -> no player created/started, no highlight emitted.
        val gen1 = controller.startOverlay(
            bookId = "book-async",
            epubFile = File("/virtual/book.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            initialAudioPositionMs = 0L,
            skipNotes = true,
            speed = 1.0f,
            requireFocusGrant = false,
        )
        assertTrue(gen1 > 0L)
        assertEquals(1, io.queue.size)
        assertTrue(createdPlayers.isEmpty())

        controller.stop()
        io.drainAll()
        poster.drainPosted()
        assertFalse(controller.isPlaying)
        assertTrue(createdPlayers.isEmpty())
        assertTrue(listener.clipEvents.isEmpty())

        // 2. Pause while extraction is in-flight -> prepared player stays paused until resume().
        val gen2 = controller.startOverlay(
            bookId = "book-async",
            epubFile = File("/virtual/book.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            initialAudioPositionMs = 1_200L,
            skipNotes = true,
            speed = 1.0f,
            requireFocusGrant = false,
        )
        assertTrue(gen2 > gen1)
        assertEquals(1, io.queue.size)

        controller.pauseIfPlaying(immediate = true)
        io.drainAll()
        poster.drainPosted()

        assertEquals(1, createdPlayers.size)
        val player = createdPlayers.single()
        assertEquals(0, player.startCount)
        assertFalse(player.isPlaying)
        assertTrue(controller.isPaused)
        assertEquals(1_200L, player.currentPositionMs)

        controller.resumeIfPaused()
        assertEquals(1, player.startCount)
        assertTrue(player.isPlaying)
        assertFalse(controller.isPaused)
    }

    @Test
    fun asyncExtractionSupersededBySeekReleasesUnusedPlayerWithoutCorruptingHighlight() {
        val poster = FakeMainPoster()
        val io = QueuedExecutor()
        val persistence = FakeResumePersistence()
        val listener = RecordingListener()
        val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()

        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = persistence,
            mainPoster = poster,
            playerFactory = { _, audioPath ->
                FakeOverlayAudioPlayer(durationMs = 20_000L).also { createdByPath[audioPath] = it }
            },
            audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
            ioExecutor = io,
        )
        controller.setListener(listener)

        val clips = listOf(
            MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/a.mp3", "OEBPS/audio/a.mp3", 0L, 5_000L),
            MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/b.mp3", "OEBPS/audio/b.mp3", 0L, 5_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "First paragraph.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Second paragraph.", anchorId = "p1"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1),
        )

        controller.startOverlay(
            bookId = "book-async-seek",
            epubFile = File("/virtual/book.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = 0,
            initialAudioPositionMs = 0L,
            skipNotes = true,
            speed = 1.0f,
            requireFocusGrant = false,
        )
        assertEquals(1, io.queue.size)
        // Run clip 0's IO work (creates player A and posts publication to mainPoster),
        // then before mainPoster drains, seek to clip 1 (audio B).
        io.queue.removeFirst().run()
        val playerA = createdByPath["OEBPS/audio/a.mp3"]!!
        assertEquals(0, playerA.startCount)

        assertTrue(controller.seekToClip(1, audioPositionMs = 500L))
        io.drainAll()
        poster.drainPosted()

        val playerB = createdByPath["OEBPS/audio/b.mp3"]!!
        assertEquals(1, playerA.releaseCount)
        assertEquals(0, playerA.startCount)
        assertEquals(1, playerB.startCount)
        assertTrue(playerB.isPlaying)
        assertEquals(1, controller.currentClipIndex)
        assertEquals(listOf(1), listener.clipEvents.map { it.first })
    }

    @Test
    fun fileChangeAtClipEndSilencesOutgoingPlayerImmediatelyWhileNextFileLoads() {
        val poster = FakeMainPoster()
        val io = QueuedExecutor()
        val persistence = FakeResumePersistence()
        val listener = RecordingListener()
        val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()

        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = persistence,
            mainPoster = poster,
            playerFactory = { _, audioPath ->
                FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdByPath[audioPath] = it }
            },
            audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
            ioExecutor = io,
        )
        controller.setListener(listener)

        // Mirrors stop-at-five.epub: A 0..2500ms, A 2500..5000ms (with forbidden marker at 6000ms), B 0..4000ms.
        val clips = listOf(
            MediaOverlayClip(0, "s1", "ch1.xhtml#s1", "ch1.xhtml", "s1", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 2_500L),
            MediaOverlayClip(1, "s2", "ch1.xhtml#s2", "ch1.xhtml", "s2", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 2_500L, 5_000L),
            MediaOverlayClip(2, "s3", "ch1.xhtml#s3", "ch1.xhtml", "s3", "OEBPS/audio/b.wav", "OEBPS/audio/b.wav", 0L, 4_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "First half of A.", anchorId = "s1"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Second half of A.", anchorId = "s2"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Clip B.", anchorId = "s3"),
            ),
            anchorToBlock = mapOf("s1" to 0, "s2" to 1, "s3" to 2),
        )

        controller.startOverlay("book-r693", File("/virtual/stop-at-five.epub"), doc, chapter, startClipIndex = 0)
        io.drainAll()
        poster.drainPosted()

        val playerA = createdByPath["OEBPS/audio/a.wav"]!!
        assertEquals(0, controller.currentClipIndex)
        assertTrue(playerA.isPlaying)
        assertEquals(1, playerA.startCount)

        // At 2,500ms, contiguous same-file transition keeps A playing uninterrupted.
        playerA.currentPositionMs = 2_500L
        assertTrue(poster.runNextDelayed())
        assertEquals(1, controller.currentClipIndex)
        assertTrue(playerA.isPlaying)
        assertEquals(0, playerA.releaseCount)
        assertEquals(1, playerA.startCount)
        assertTrue(io.queue.isEmpty())

        // At 5,000ms, B's load is queued and held; A must already be silent and retired BEFORE advancing the clock.
        playerA.currentPositionMs = 5_000L
        assertTrue(poster.runNextDelayed())
        assertEquals(1, io.queue.size)
        assertFalse("Outgoing player A must be silent immediately after boundary poll", playerA.isPlaying)
        assertEquals("Outgoing player A must be released immediately on cross-file transition", 1, playerA.releaseCount)
        assertTrue("Active poll must be cancelled while B loads", poster.delayedQueue.isEmpty())
        assertEquals(null, createdByPath["OEBPS/audio/b.wav"])

        // Simulate 1,500ms hold (past the 6,000ms forbidden marker) and stale callbacks on A.
        playerA.currentPositionMs = 6_500L
        assertEquals(5_000L, controller.currentAudioPositionMs())
        playerA.fireCompletion()
        assertFalse(playerA.fireError(1, -1004))
        assertTrue(poster.postedQueue.isEmpty())

        // Release B: exactly one B start, no restart of A.
        io.drainAll()
        poster.drainPosted()

        val playerB = createdByPath["OEBPS/audio/b.wav"]!!
        assertEquals(2, controller.currentClipIndex)
        assertEquals(1, playerB.startCount)
        assertTrue(playerB.isPlaying)
        assertEquals(0L, playerB.currentPositionMs)
        assertEquals(1, playerA.startCount)
        assertEquals(1, playerA.releaseCount)
        assertTrue(listener.errors.isEmpty())
        assertEquals(0, listener.chapterFinishedCount)
    }

    @Test
    fun pauseAndStopDuringCrossFileLoadPreventUnwantedRestartAndKeepOutgoingPlayerSilent() {
        val clips = listOf(
            MediaOverlayClip(0, "s1", "ch1.xhtml#s1", "ch1.xhtml", "s1", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
            MediaOverlayClip(1, "s2", "ch1.xhtml#s2", "ch1.xhtml", "s2", "OEBPS/audio/b.wav", "OEBPS/audio/b.wav", 0L, 4_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Clip A.", anchorId = "s1"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Clip B.", anchorId = "s2"),
            ),
            anchorToBlock = mapOf("s1" to 0, "s2" to 1),
        )

        // 1. Pause during B load keeps A silent and installs B paused until explicit resume.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val listener = RecordingListener()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r693-pause", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!

            playerA.currentPositionMs = 5_000L
            assertTrue(poster.runNextDelayed())
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)

            controller.pauseIfPlaying(immediate = true)
            io.drainAll()
            poster.drainPosted()

            val playerB = createdByPath["OEBPS/audio/b.wav"]!!
            assertTrue(controller.isPlaying)
            assertTrue(controller.isPaused)
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.startCount)
            assertEquals(0, playerB.startCount)
            assertFalse(playerB.isPlaying)
            assertEquals(1, controller.currentClipIndex)

            assertTrue(controller.resumeIfPaused())
            assertFalse(controller.isPaused)
            assertEquals(1, playerB.startCount)
            assertTrue(playerB.isPlaying)
        }

        // 2. Stop during B load keeps A silent and never creates or starts B.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val listener = RecordingListener()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r693-stop", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!

            playerA.currentPositionMs = 5_000L
            assertTrue(poster.runNextDelayed())
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)

            controller.stop()
            io.drainAll()
            poster.drainPosted()

            assertFalse(controller.isPlaying)
            assertFalse(controller.isPaused)
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)
            assertEquals(null, createdByPath["OEBPS/audio/b.wav"])
        }
    }

    @Test
    fun failedNextFileLoadKeepsOutgoingPlayerSilentAndHonorsPauseOnFallback() {
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Clip A.", anchorId = "s1"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Bad clip B.", anchorId = "s2"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Fallback clip C.", anchorId = "s3"),
            ),
            anchorToBlock = mapOf("s1" to 0, "s2" to 1, "s3" to 2),
        )

        // 1. Extraction failure on final clip B stops playback and never lets A continue past clipEnd.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val listener = RecordingListener()
            val doc = MediaOverlayDocument(
                "ch1.smil",
                0,
                "ch1.xhtml",
                listOf(
                    MediaOverlayClip(0, "s1", "ch1.xhtml#s1", "ch1.xhtml", "s1", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
                    MediaOverlayClip(1, "s2", "ch1.xhtml#s2", "ch1.xhtml", "s2", "OEBPS/audio/missing.wav", "OEBPS/audio/missing.wav", 0L, 4_000L),
                ),
            )
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath ->
                    if (audioPath.endsWith("missing.wav")) null else File("/virtual/async/$audioPath")
                },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r693-fail-end", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!

            playerA.currentPositionMs = 5_000L
            assertTrue(poster.runNextDelayed())
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)

            playerA.currentPositionMs = 6_500L
            io.drainAll()
            poster.drainPosted()

            assertFalse(controller.isPlaying)
            assertFalse(controller.isPaused)
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)
            assertEquals(1, listener.errors.size)
            assertEquals(1, controller.recordedFallbacks.size)
            assertFalse(controller.recordedFallbacks.single().recoveredBySkipping)
        }

        // 2. Decode failure on B after Pause during load falls back to C paused (no unwanted auto-start).
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val listener = RecordingListener()
            val doc = MediaOverlayDocument(
                "ch1.smil",
                0,
                "ch1.xhtml",
                listOf(
                    MediaOverlayClip(0, "s1", "ch1.xhtml#s1", "ch1.xhtml", "s1", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
                    MediaOverlayClip(1, "s2", "ch1.xhtml#s2", "ch1.xhtml", "s2", "OEBPS/audio/bad.wav", "OEBPS/audio/bad.wav", 0L, 4_000L),
                    MediaOverlayClip(2, "s3", "ch1.xhtml#s3", "ch1.xhtml", "s3", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 4_000L),
                ),
            )
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    if (audioPath.endsWith("bad.wav")) {
                        throw IllegalStateException("Injected decode failure")
                    }
                    FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r693-fail-pause", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!

            playerA.currentPositionMs = 5_000L
            assertTrue(poster.runNextDelayed())
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)

            controller.pauseIfPlaying(immediate = true)
            // First IO task fails B and posts fallback to mainPoster; draining both queues and runs C.
            while (io.queue.isNotEmpty() || poster.postedQueue.isNotEmpty()) {
                io.drainAll()
                poster.drainPosted()
            }

            val playerC = createdByPath["OEBPS/audio/c.wav"]!!
            assertTrue(controller.isPlaying)
            assertTrue(controller.isPaused)
            assertFalse(playerA.isPlaying)
            assertEquals(0, playerC.startCount)
            assertFalse(playerC.isPlaying)
            assertEquals(2, controller.currentClipIndex)
            assertEquals(1, controller.recordedFallbacks.size)
            assertTrue(controller.recordedFallbacks.single().recoveredBySkipping)

            assertTrue(controller.resumeIfPaused())
            assertEquals(1, playerC.startCount)
            assertTrue(playerC.isPlaying)
        }

        // 3. Control: failed B while playing advances to C once and keeps A silent.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val listener = RecordingListener()
            val doc = MediaOverlayDocument(
                "ch1.smil",
                0,
                "ch1.xhtml",
                listOf(
                    MediaOverlayClip(0, "s1", "ch1.xhtml#s1", "ch1.xhtml", "s1", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
                    MediaOverlayClip(1, "s2", "ch1.xhtml#s2", "ch1.xhtml", "s2", "OEBPS/audio/bad.wav", "OEBPS/audio/bad.wav", 0L, 4_000L),
                    MediaOverlayClip(2, "s3", "ch1.xhtml#s3", "ch1.xhtml", "s3", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 4_000L),
                ),
            )
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    if (audioPath.endsWith("bad.wav")) null
                    else FakeOverlayAudioPlayer(durationMs = 30_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r693-fail-play", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!

            playerA.currentPositionMs = 5_000L
            assertTrue(poster.runNextDelayed())
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)

            while (io.queue.isNotEmpty() || poster.postedQueue.isNotEmpty()) {
                io.drainAll()
                poster.drainPosted()
            }

            val playerC = createdByPath["OEBPS/audio/c.wav"]!!
            assertTrue(controller.isPlaying)
            assertFalse(controller.isPaused)
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerC.startCount)
            assertTrue(playerC.isPlaying)
            assertEquals(2, controller.currentClipIndex)
            assertEquals(1, controller.recordedFallbacks.size)
        }
    }

    @Test
    fun pausedSeekToDifferentFileFollowedByResumePlaysOnlyTargetAtRequestedOffset() {
        val clips = listOf(
            MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
            MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/b.wav", "OEBPS/audio/b.wav", 0L, 5_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Clip A.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Clip B.", anchorId = "p1"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1),
        )

        fun verifyOrdering(mode: String) {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 5_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            // Start A with focus granted, then pause at 1,100ms.
            val gen = controller.startOverlay(
                bookId = "book-r692-$mode",
                epubFile = File("/virtual/book.epub"),
                doc = doc,
                chapter = chapter,
                startClipIndex = 0,
                requireFocusGrant = true,
            )
            controller.onAudioFocusGranted(gen)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            assertTrue(playerA.isPlaying)
            assertEquals(1, playerA.startCount)

            playerA.currentPositionMs = 1_100L
            controller.pauseIfPlaying(immediate = true)
            assertEquals(SavedCheckpoint("book-r692-$mode", 0, 0, 1_100L), persistence.last)

            // Seek while paused to 7,200ms (clip B @ 2,200ms).
            assertTrue(controller.seekToChapterPositionMs(7_200L))
            assertFalse("[$mode] A must be silent while B loads", playerA.isPlaying)
            assertEquals("[$mode] B load must be queued", 1, io.queue.size)

            when (mode) {
                "before-extract" -> {
                    assertTrue(controller.resumeIfPaused())
                    controller.onAudioFocusGranted(gen)
                    assertEquals("[$mode] Preparing timing must reflect pending seek", 7_200L to 10_000L, controller.currentChapterTimingMs())
                    assertEquals("[$mode] Resume must not queue a second load for A", 1, io.queue.size)
                    io.drainAll()
                    poster.drainPosted()
                }
                "before-install" -> {
                    // Run B's IO preparation (posts install to mainPoster), then resume before mainPoster drains.
                    io.queue.removeFirst().run()
                    val preparedB = createdByPath["OEBPS/audio/b.wav"]!!
                    assertEquals(0, preparedB.startCount)
                    assertTrue(controller.resumeIfPaused())
                    controller.onAudioFocusGranted(gen)
                    assertEquals("[$mode] Preparing timing must reflect pending seek", 7_200L to 10_000L, controller.currentChapterTimingMs())
                    assertTrue("[$mode] Resume must not queue a reload for A", io.queue.isEmpty())
                    poster.drainPosted()
                }
                "after-install" -> {
                    io.drainAll()
                    poster.drainPosted()
                    val installedB = createdByPath["OEBPS/audio/b.wav"]!!
                    assertEquals(0, installedB.startCount)
                    assertFalse(installedB.isPlaying)
                    assertTrue(controller.isPaused)
                    assertTrue(controller.resumeIfPaused())
                }
            }

            val playerB = createdByPath["OEBPS/audio/b.wav"]!!
            assertEquals("[$mode] A must never restart", 1, playerA.startCount)
            assertFalse("[$mode] A must remain silent", playerA.isPlaying)
            assertEquals("[$mode] B must start exactly once", 1, playerB.startCount)
            assertTrue("[$mode] B must be playing", playerB.isPlaying)
            assertEquals("[$mode] B offset", 2_200L, playerB.currentPositionMs)
            assertEquals("[$mode] active clip", 1, controller.currentClipIndex)
            assertEquals("[$mode] checkpoint", SavedCheckpoint("book-r692-$mode", 0, 1, 2_200L), persistence.last)
            assertEquals("[$mode] highlight", 1 to 7_200L, listener.clipEvents.last())
            assertEquals("[$mode] lock-screen timing", 7_200L to 10_000L, controller.currentChapterTimingMs())
            assertEquals("[$mode] state", Triple(true, false, "Playing Media Overlay"), listener.stateEvents.last())
        }

        verifyOrdering("before-extract")
        verifyOrdering("before-install")
        verifyOrdering("after-install")
    }

    @Test
    fun pausedSeekRemainsSilentWhenUnresumedAndSecondSeekStopOrFallbackHonorIntent() {
        val clips = listOf(
            MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
            MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/b.wav", "OEBPS/audio/b.wav", 0L, 5_000L),
            MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 5_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Clip A.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Clip B.", anchorId = "p1"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Clip C.", anchorId = "p2"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1, "p2" to 2),
        )

        // 1. Staying paused positions B silently at 2,200ms with matching checkpoint, highlight and timing.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 5_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r692-silent", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            playerA.currentPositionMs = 1_100L
            controller.pauseIfPlaying(immediate = true)

            assertTrue(controller.seekToChapterPositionMs(7_200L))
            io.drainAll()
            poster.drainPosted()

            val playerB = createdByPath["OEBPS/audio/b.wav"]!!
            assertEquals(0, playerB.startCount)
            assertFalse(playerB.isPlaying)
            assertEquals(2_200L, playerB.currentPositionMs)
            assertTrue(controller.isPlaying)
            assertTrue(controller.isPaused)
            assertEquals(1, controller.currentClipIndex)
            assertEquals(SavedCheckpoint("book-r692-silent", 0, 1, 2_200L), persistence.last)
            assertEquals(1 to 7_200L, listener.clipEvents.last())
            assertEquals(7_200L to 15_000L, controller.currentChapterTimingMs())
        }

        // 2. Second seek wins over pending B even when Resume arrived between seek 1 and seek 2.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 5_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r692-supersede", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            playerA.currentPositionMs = 1_100L
            controller.pauseIfPlaying(immediate = true)

            assertTrue(controller.seekToChapterPositionMs(7_200L))
            assertTrue(controller.resumeIfPaused())
            assertTrue(controller.seekToChapterPositionMs(11_500L))
            io.drainAll()
            poster.drainPosted()

            assertEquals(null, createdByPath["OEBPS/audio/b.wav"])
            val playerC = createdByPath["OEBPS/audio/c.wav"]!!
            assertEquals(1, playerC.startCount)
            assertTrue(playerC.isPlaying)
            assertEquals(1_500L, playerC.currentPositionMs)
            assertEquals(2, controller.currentClipIndex)
            assertEquals(SavedCheckpoint("book-r692-supersede", 0, 2, 1_500L), persistence.last)
            assertEquals(2 to 11_500L, listener.clipEvents.last())
        }

        // 3. Stop after Resume during pending B invalidates all pending work.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 5_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r692-stop", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            playerA.currentPositionMs = 1_100L
            controller.pauseIfPlaying(immediate = true)

            assertTrue(controller.seekToChapterPositionMs(7_200L))
            assertTrue(controller.resumeIfPaused())
            controller.stop()
            io.drainAll()
            poster.drainPosted()

            assertFalse(controller.isPlaying)
            assertFalse(controller.isPaused)
            assertEquals(null, createdByPath["OEBPS/audio/b.wav"])
            assertFalse(playerA.isPlaying)
            assertEquals(1, playerA.releaseCount)
        }

        // 4. Failed B after Resume while paused honors the latest play intent on fallback to C.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    if (audioPath.endsWith("b.wav")) null
                    else FakeOverlayAudioPlayer(durationMs = 5_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath -> File("/virtual/async/$audioPath") },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r692-fallback", File("/virtual/book.epub"), doc, chapter, startClipIndex = 0)
            io.drainAll()
            poster.drainPosted()
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            playerA.currentPositionMs = 1_100L
            controller.pauseIfPlaying(immediate = true)

            assertTrue(controller.seekToChapterPositionMs(7_200L))
            assertTrue(controller.resumeIfPaused())
            while (io.queue.isNotEmpty() || poster.postedQueue.isNotEmpty()) {
                io.drainAll()
                poster.drainPosted()
            }

            val playerC = createdByPath["OEBPS/audio/c.wav"]!!
            assertEquals(1, playerC.startCount)
            assertTrue(playerC.isPlaying)
            assertEquals(2, controller.currentClipIndex)
            assertEquals(1, controller.recordedFallbacks.size)
        }
    }

    @Test
    fun previousSkipsMissingUnplayableTextOnlyFootnoteAndDoubleFailuresWhilePreservingPauseState() {
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Clip A.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Clip B.", anchorId = "p1"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Clip C.", anchorId = "p2"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1, "p2" to 2),
        )

        fun drainAllQueues(io: QueuedExecutor, poster: FakeMainPoster) {
            while (io.queue.isNotEmpty() || poster.postedQueue.isNotEmpty()) {
                io.drainAll()
                poster.drainPosted()
            }
        }

        // Table rows: present, footnote-skipped, missing-entry, null-player, text-only (each playing & paused).
        for (startPaused in listOf(false, true)) {
            for (caseName in listOf("present", "footnote", "missing", "null-player", "text-only")) {
                val poster = FakeMainPoster()
                val io = QueuedExecutor()
                val persistence = FakeResumePersistence()
                val listener = RecordingListener()
                val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
                val bAudioPath = if (caseName == "text-only") null else "OEBPS/audio/b.wav"
                val clips = listOf(
                    MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 10_000L),
                    MediaOverlayClip(
                        index = 1,
                        parId = "p1",
                        textHref = "ch1.xhtml#p1",
                        textPath = "ch1.xhtml",
                        textFragment = "p1",
                        audioHref = bAudioPath,
                        audioPath = bAudioPath,
                        clipBeginMs = 0L,
                        clipEndMs = 10_000L,
                        isSkippable = caseName == "footnote",
                    ),
                    MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 10_000L),
                )
                val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
                val controller = MediaOverlayPlaybackController(
                    appContext = null,
                    resumePersistence = persistence,
                    mainPoster = poster,
                    playerFactory = { _, audioPath ->
                        if (caseName == "null-player" && audioPath.endsWith("b.wav")) null
                        else FakeOverlayAudioPlayer(durationMs = 10_000L).also { createdByPath[audioPath] = it }
                    },
                    audioExtractor = { _, audioPath ->
                        if (caseName == "missing" && audioPath.endsWith("b.wav")) null
                        else File("/virtual/async/$audioPath")
                    },
                    ioExecutor = io,
                )
                controller.setListener(listener)

                controller.startOverlay("book-r807-$caseName-$startPaused", File("/virtual/book.epub"), doc, chapter, startClipIndex = 2, skipNotes = true)
                drainAllQueues(io, poster)
                val playerC = createdByPath["OEBPS/audio/c.wav"]!!
                playerC.currentPositionMs = 4_000L
                if (startPaused) controller.pauseIfPlaying(immediate = true)
                val clipsBefore = listener.clipEvents.size
                val savesBefore = persistence.saves.size

                assertTrue("[$caseName/$startPaused] jumpClip(-1)", controller.jumpClip(-1))
                drainAllQueues(io, poster)

                val expectedIdx = if (caseName == "present") 1 else 0
                val expectedKey = if (caseName == "present") "OEBPS/audio/b.wav" else "OEBPS/audio/a.wav"
                val targetPlayer = createdByPath[expectedKey]!!
                assertEquals("[$caseName/$startPaused] target clip", expectedIdx, controller.currentClipIndex)
                assertEquals("[$caseName/$startPaused] single highlight", clipsBefore + 1, listener.clipEvents.size)
                assertEquals("[$caseName/$startPaused] single checkpoint", savesBefore + 1, persistence.saves.size)
                assertEquals("[$caseName/$startPaused] checkpoint value", SavedCheckpoint("book-r807-$caseName-$startPaused", 0, expectedIdx, 0L), persistence.last)
                assertEquals("[$caseName/$startPaused] paused state", startPaused, controller.isPaused)
                assertEquals("[$caseName/$startPaused] target startCount", if (startPaused) 0 else 1, targetPlayer.startCount)
                assertEquals("[$caseName/$startPaused] target playing", !startPaused, targetPlayer.isPlaying)
                assertFalse("[$caseName/$startPaused] C released", playerC.isPlaying)
                assertEquals("[$caseName/$startPaused] C releaseCount", 1, playerC.releaseCount)

                if (caseName == "present") {
                    assertTrue(controller.jumpClip(-1))
                    drainAllQueues(io, poster)
                    val playerA = createdByPath["OEBPS/audio/a.wav"]!!
                    assertEquals(0, controller.currentClipIndex)
                    assertEquals(if (startPaused) 0 else 1, playerA.startCount)
                }
            }
        }

        // Two consecutive failed clips (B1 missing, B2 undecodable) between A and C -> reaches A once.
        val doubleChapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Clip A.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Missing B1.", anchorId = "p1"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Bad B2.", anchorId = "p2"),
                ReaderBlock(3, BlockType.PARAGRAPH, "Clip C.", anchorId = "p3"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1, "p2" to 2, "p3" to 3),
        )
        val doubleDoc = MediaOverlayDocument(
            "ch1.smil",
            0,
            "ch1.xhtml",
            listOf(
                MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 10_000L),
                MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/b1.wav", "OEBPS/audio/b1.wav", 0L, 10_000L),
                MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "OEBPS/audio/b2.wav", "OEBPS/audio/b2.wav", 0L, 10_000L),
                MediaOverlayClip(3, "p3", "ch1.xhtml#p3", "ch1.xhtml", "p3", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 10_000L),
            ),
        )
        for (startPaused in listOf(false, true)) {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    if (audioPath.endsWith("b2.wav")) null
                    else FakeOverlayAudioPlayer(durationMs = 10_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath ->
                    if (audioPath.endsWith("b1.wav")) null
                    else File("/virtual/async/$audioPath")
                },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r807-double-$startPaused", File("/virtual/book.epub"), doubleDoc, doubleChapter, startClipIndex = 3)
            drainAllQueues(io, poster)
            val playerC = createdByPath["OEBPS/audio/c.wav"]!!
            playerC.currentPositionMs = 4_000L
            if (startPaused) controller.pauseIfPlaying(immediate = true)
            val clipsBefore = listener.clipEvents.size
            val savesBefore = persistence.saves.size

            assertTrue(controller.jumpClip(-1))
            drainAllQueues(io, poster)

            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            assertEquals(0, controller.currentClipIndex)
            assertEquals(clipsBefore + 1, listener.clipEvents.size)
            assertEquals(savesBefore + 1, persistence.saves.size)
            assertEquals(SavedCheckpoint("book-r807-double-$startPaused", 0, 0, 0L), persistence.last)
            assertEquals(startPaused, controller.isPaused)
            assertEquals(if (startPaused) 0 else 1, playerA.startCount)
            assertEquals(2, controller.recordedFallbacks.size)
        }
    }

    @Test
    fun previousExhaustionRetainsCurrentClipAndForwardNavigationAndCancellationStillWork() {
        fun drainAllQueues(io: QueuedExecutor, poster: FakeMainPoster) {
            while (io.queue.isNotEmpty() || poster.postedQueue.isNotEmpty()) {
                io.drainAll()
                poster.drainPosted()
            }
        }

        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Missing A.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Clip B.", anchorId = "p1"),
                ReaderBlock(2, BlockType.PARAGRAPH, "Clip C.", anchorId = "p2"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1, "p2" to 2),
        )
        val exhaustedDoc = MediaOverlayDocument(
            "ch1.smil",
            0,
            "ch1.xhtml",
            listOf(
                MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/missing.wav", "OEBPS/audio/missing.wav", 0L, 10_000L),
                MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/b.wav", "OEBPS/audio/b.wav", 0L, 10_000L),
            ),
        )

        // 1. No earlier playable clip: retains current player & position, does not mark recovered, does not overwrite checkpoint.
        for (startPaused in listOf(false, true)) {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val persistence = FakeResumePersistence()
            val listener = RecordingListener()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = persistence,
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 10_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath ->
                    if (audioPath.endsWith("missing.wav")) null
                    else File("/virtual/async/$audioPath")
                },
                ioExecutor = io,
            )
            controller.setListener(listener)

            controller.startOverlay("book-r807-exhaust-$startPaused", File("/virtual/book.epub"), exhaustedDoc, chapter, startClipIndex = 1)
            drainAllQueues(io, poster)
            val playerB = createdByPath["OEBPS/audio/b.wav"]!!
            playerB.currentPositionMs = 4_000L
            if (startPaused) controller.pauseIfPlaying(immediate = true)
            val clipsBefore = listener.clipEvents.size
            val savesBefore = persistence.saves.size

            assertTrue(controller.jumpClip(-1))
            drainAllQueues(io, poster)

            assertEquals(1, controller.currentClipIndex)
            assertEquals(4_000L, playerB.currentPositionMs)
            assertEquals(0, playerB.releaseCount)
            assertEquals(!startPaused, playerB.isPlaying)
            assertEquals(startPaused, controller.isPaused)
            assertEquals(clipsBefore, listener.clipEvents.size)
            assertEquals(savesBefore, persistence.saves.size)
            assertEquals(1, controller.recordedFallbacks.size)
            assertFalse(controller.recordedFallbacks.single().recoveredBySkipping)
            assertEquals(!startPaused, poster.delayedQueue.isNotEmpty())
        }

        // 2. Next and automatic advance still skip forward past missing clips.
        val forwardDoc = MediaOverlayDocument(
            "ch1.smil",
            0,
            "ch1.xhtml",
            listOf(
                MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/a.wav", "OEBPS/audio/a.wav", 0L, 5_000L),
                MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/missing.wav", "OEBPS/audio/missing.wav", 0L, 5_000L),
                MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 5_000L),
            ),
        )
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 5_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath ->
                    if (audioPath.endsWith("missing.wav")) null
                    else File("/virtual/async/$audioPath")
                },
                ioExecutor = io,
            )
            controller.startOverlay("book-r807-fwd", File("/virtual/book.epub"), forwardDoc, chapter, startClipIndex = 0)
            drainAllQueues(io, poster)
            assertTrue(controller.jumpClip(+1))
            drainAllQueues(io, poster)
            assertEquals(2, controller.currentClipIndex)
            assertTrue(createdByPath["OEBPS/audio/c.wav"]!!.isPlaying)

            // Auto-advance from clip 0 skips clip 1 to clip 2.
            controller.startOverlay("book-r807-auto", File("/virtual/book.epub"), forwardDoc, chapter, startClipIndex = 0)
            drainAllQueues(io, poster)
            val playerA = createdByPath["OEBPS/audio/a.wav"]!!
            playerA.currentPositionMs = 5_000L
            assertTrue(poster.runNextDelayed())
            drainAllQueues(io, poster)
            assertEquals(2, controller.currentClipIndex)
        }

        // 3. Newer seek and Stop invalidate pending backward recovery.
        run {
            val poster = FakeMainPoster()
            val io = QueuedExecutor()
            val createdByPath = LinkedHashMap<String, FakeOverlayAudioPlayer>()
            val controller = MediaOverlayPlaybackController(
                appContext = null,
                resumePersistence = FakeResumePersistence(),
                mainPoster = poster,
                playerFactory = { _, audioPath ->
                    FakeOverlayAudioPlayer(durationMs = 10_000L).also { createdByPath[audioPath] = it }
                },
                audioExtractor = { _, audioPath ->
                    if (audioPath.endsWith("missing.wav")) null
                    else File("/virtual/async/$audioPath")
                },
                ioExecutor = io,
            )
            val raceDoc = MediaOverlayDocument(
                "ch1.smil",
                0,
                "ch1.xhtml",
                listOf(
                    MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "OEBPS/audio/missing.wav", "OEBPS/audio/missing.wav", 0L, 10_000L),
                    MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "OEBPS/audio/b.wav", "OEBPS/audio/b.wav", 0L, 10_000L),
                    MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "OEBPS/audio/c.wav", "OEBPS/audio/c.wav", 0L, 10_000L),
                ),
            )
            controller.startOverlay("book-r807-seek", File("/virtual/book.epub"), raceDoc, chapter, startClipIndex = 1)
            drainAllQueues(io, poster)
            assertTrue(controller.jumpClip(-1))
            assertTrue(controller.seekToClip(2, audioPositionMs = 1_200L))
            drainAllQueues(io, poster)
            assertEquals(2, controller.currentClipIndex)
            assertEquals(1_200L, createdByPath["OEBPS/audio/c.wav"]!!.currentPositionMs)
            assertTrue(controller.recordedFallbacks.isEmpty())

            assertTrue(controller.jumpClip(-1))
            controller.stop()
            drainAllQueues(io, poster)
            assertFalse(controller.isPlaying)
            assertTrue(controller.recordedFallbacks.isEmpty())
        }
    }
}
