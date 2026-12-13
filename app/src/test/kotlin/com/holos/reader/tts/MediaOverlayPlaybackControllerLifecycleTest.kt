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
        private var completionListener: (() -> Unit)? = null

        override fun seekToMs(positionMs: Long) {
            currentPositionMs = positionMs
            seekHistory.add(positionMs)
        }

        override fun setSpeed(speed: Float, keepPaused: Boolean) = Unit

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

        override fun release() {
            isPlaying = false
            releaseCount++
            completionListener = null
        }

        fun fireCompletion() {
            completionListener?.invoke()
        }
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
}
