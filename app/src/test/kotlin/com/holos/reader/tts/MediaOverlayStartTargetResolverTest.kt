package com.holos.reader.tts

import com.holos.reader.epub.AnchorTextRange
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.MediaOverlayClip
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.ResolvedClipTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MediaOverlayStartTargetResolverTest {

    private fun twoSentenceParagraphFixture(): Pair<MediaOverlayDocument, ParsedChapter> {
        val text = "First sentence. Second sentence."
        val clips = listOf(
            MediaOverlayClip(0, "s1", "ch1.xhtml#s1", "ch1.xhtml", "s1", "audio/ch1.mp3", "audio/ch1.mp3", 0L, 600L),
            MediaOverlayClip(1, "s2", "ch1.xhtml#s2", "ch1.xhtml", "s2", "audio/ch1.mp3", "audio/ch1.mp3", 600L, 1_400L),
            MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "audio/ch1.mp3", "audio/ch1.mp3", 1_400L, 2_500L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, text, anchorId = "s1"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Next paragraph.", anchorId = "p2"),
            ),
            anchorToBlock = mapOf("s1" to 0, "s2" to 0, "p2" to 1),
            anchorRanges = mapOf(
                "s1" to AnchorTextRange(0, 0, 15),
                "s2" to AnchorTextRange(0, 16, text.length),
                "p2" to AnchorTextRange(1, 0, 15),
            ),
        )
        return doc to chapter
    }

    @Test
    fun plainIdlePlayResumesSavedClipAndOffsetInsideMultiClipParagraphAndFocusDenialPreservesCheckpoint() {
        val (doc, chapter) = twoSentenceParagraphFixture()
        val saved = MediaOverlayResumeState(
            chapterIndex = 0,
            clipIndex = 1,
            audioPositionMs = 950L,
        )

        val target = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 0,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = saved,
        )
        assertTrue(target is MediaOverlayStartTargetResolver.Resolution.Play)
        target as MediaOverlayStartTargetResolver.Resolution.Play
        assertTrue(target.usedResumeCheckpoint)
        assertEquals(1, target.clipIndex)
        assertEquals(950L, target.audioPositionMs)

        // Wire through MediaOverlayPlaybackController with requireFocusGrant = true:
        // 1) Focus denial emits no audio and does not overwrite the checkpoint.
        val savedCheckpoints = mutableListOf<Triple<Int, Int, Long>>()
        val activatedClips = mutableListOf<Pair<Int, ResolvedClipTarget?>>()
        var startedCount = 0
        var lastSeekMs = -1L

        val fakePlayer = object : OverlayAudioPlayer {
            override var isPlaying: Boolean = false
            override var currentPositionMs: Long = 0L
            override val durationMs: Long = 5_000L
            override fun seekToMs(positionMs: Long) {
                currentPositionMs = positionMs
                lastSeekMs = positionMs
            }
            override fun setSpeed(speed: Float, keepPaused: Boolean) = Unit
            override fun start() {
                isPlaying = true
                startedCount++
            }
            override fun pause() { isPlaying = false }
            override fun setOnCompletionListener(listener: (() -> Unit)?) = Unit
            override fun setOnErrorListener(listener: ((Int, Int) -> Boolean)?) = Unit
            override fun release() { isPlaying = false }
        }
        val inlinePoster = object : OverlayMainPoster {
            override fun post(runnable: Runnable) = runnable.run()
            override fun postDelayed(runnable: Runnable, delayMs: Long) = Unit
            override fun removeCallbacks(runnable: Runnable) = Unit
        }
        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = object : OverlayResumePersistence {
                override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) {
                    savedCheckpoints.add(Triple(chapterIndex, clipIndex, audioPositionMs))
                }
            },
            mainPoster = inlinePoster,
            playerFactory = { _, _ -> fakePlayer },
            audioExtractor = { _, path -> File("/virtual/$path") },
        )
        controller.setListener(object : MediaOverlayPlaybackController.Listener {
            override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) = Unit
            override fun onActiveClipChanged(
                clip: MediaOverlayClip,
                target: ResolvedClipTarget?,
                chapterPositionMs: Long,
                totalDurationMs: Long,
            ) {
                activatedClips.add(clip.index to target)
            }
            override fun onMissingAudioFallback(event: MediaOverlayFallbackEvent) = Unit
            override fun onChapterFinished() = Unit
            override fun onError(message: String) = Unit
        })

        // Denied focus must emit no audio and leave checkpoints untouched.
        val deniedGen = controller.startOverlay(
            bookId = "book-r540",
            epubFile = File("/virtual/book.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = target.clipIndex,
            initialAudioPositionMs = target.audioPositionMs,
            skipNotes = true,
            requireFocusGrant = true,
        )
        controller.onAudioFocusDenied(deniedGen)
        assertEquals(0, startedCount)
        assertTrue(activatedClips.isEmpty())
        assertTrue(savedCheckpoints.all { it == Triple(0, 1, 950L) })

        // Granted focus activates clip 1 at 950 ms and highlights the second sentence.
        val grantedGen = controller.startOverlay(
            bookId = "book-r540",
            epubFile = File("/virtual/book.epub"),
            doc = doc,
            chapter = chapter,
            startClipIndex = target.clipIndex,
            initialAudioPositionMs = target.audioPositionMs,
            skipNotes = true,
            requireFocusGrant = true,
        )
        controller.onAudioFocusGranted(grantedGen)
        assertEquals(1, startedCount)
        assertEquals(950L, lastSeekMs)
        assertEquals(1, activatedClips.first().first)
        assertEquals(16, activatedClips.first().second?.startOffset)
    }

    @Test
    fun explicitNavigationDifferentChapterScrolledBlockAndStaleCheckpointBypassSavedResume() {
        val (doc, chapter) = twoSentenceParagraphFixture()
        val saved = MediaOverlayResumeState(chapterIndex = 0, clipIndex = 1, audioPositionMs = 950L)

        // Explicit "Play from here" on block 0 starts at clip 0, not saved clip 1.
        val explicit = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 0,
            skipNotes = true,
            isPlainIdleResume = false,
            savedResume = saved,
        )
        assertTrue(explicit is MediaOverlayStartTargetResolver.Resolution.Play)
        explicit as MediaOverlayStartTargetResolver.Resolution.Play
        assertFalse(explicit.usedResumeCheckpoint)
        assertEquals(0, explicit.clipIndex)
        assertNull(explicit.audioPositionMs)

        // User scrolled to block 1 before tapping idle Play -> honor block 1 (clip 2).
        val scrolled = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 1,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = saved,
        )
        assertTrue(scrolled is MediaOverlayStartTargetResolver.Resolution.Play)
        scrolled as MediaOverlayStartTargetResolver.Resolution.Play
        assertFalse(scrolled.usedResumeCheckpoint)
        assertEquals(2, scrolled.clipIndex)
        assertNull(scrolled.audioPositionMs)

        // Different chapter checkpoint is ignored.
        val otherChapter = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 1,
            blockIndex = 0,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = saved,
        )
        assertTrue(otherChapter is MediaOverlayStartTargetResolver.Resolution.Play)
        otherChapter as MediaOverlayStartTargetResolver.Resolution.Play
        assertFalse(otherChapter.usedResumeCheckpoint)
        assertEquals(0, otherChapter.clipIndex)

        // Out-of-range / stale checkpoint is ignored.
        val stale = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 0,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = MediaOverlayResumeState(chapterIndex = 0, clipIndex = 99, audioPositionMs = 950L),
        )
        assertTrue(stale is MediaOverlayStartTargetResolver.Resolution.Play)
        stale as MediaOverlayStartTargetResolver.Resolution.Play
        assertFalse(stale.usedResumeCheckpoint)
        assertEquals(0, stale.clipIndex)
    }

    @Test
    fun playFromHereOnUnmappedBridgeOrTrailingParagraphNeverRewindsToClipZero() {
        val clips = listOf(
            MediaOverlayClip(0, "opening", "ch1.xhtml#opening", "ch1.xhtml", "opening", "audio/ch1.mp3", "audio/ch1.mp3", 0L, 1_000L),
            MediaOverlayClip(1, "note", "ch1.xhtml#note", "ch1.xhtml", "note", "audio/ch1.mp3", "audio/ch1.mp3", 1_000L, 2_000L, epubTypes = setOf("footnote"), isSkippable = true),
            MediaOverlayClip(2, "later", "ch1.xhtml#later", "ch1.xhtml", "later", "audio/ch1.mp3", "audio/ch1.mp3", 2_000L, 3_000L),
        )
        val doc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", clips)
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Opening.", anchorId = "opening"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Unmapped bridge.", anchorId = "bridge"),
                ReaderBlock(2, BlockType.FOOTNOTE, "Footnote text.", anchorId = "note"),
                ReaderBlock(3, BlockType.PARAGRAPH, "Later.", anchorId = "later"),
                ReaderBlock(4, BlockType.PARAGRAPH, "Trailing unmapped.", anchorId = "trailing"),
            ),
            anchorToBlock = mapOf("opening" to 0, "bridge" to 1, "note" to 2, "later" to 3, "trailing" to 4),
        )

        // Bridge paragraph with skipNotes=true and skipNotes=false -> Unavailable (never clip 0), nextEligible=later(2).
        for (skip in listOf(true, false)) {
            val bridgeRes = MediaOverlayStartTargetResolver.resolveStartTarget(
                doc = doc,
                chapter = chapter,
                chapterIndex = 0,
                blockIndex = 1,
                skipNotes = skip,
                isPlainIdleResume = false,
                savedResume = null,
            )
            assertTrue(bridgeRes is MediaOverlayStartTargetResolver.Resolution.Unavailable)
            bridgeRes as MediaOverlayStartTargetResolver.Resolution.Unavailable
            assertEquals(MediaOverlayStartTargetResolver.UnavailableReason.UNMAPPED_BLOCK, bridgeRes.reason)
            assertEquals(if (skip) 2 else 1, bridgeRes.nextEligibleClipIndex)
        }

        // Trailing unmapped paragraph -> Unavailable with no next eligible clip (never clip 0).
        val trailingRes = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 4,
            skipNotes = true,
            isPlainIdleResume = false,
            savedResume = null,
        )
        assertTrue(trailingRes is MediaOverlayStartTargetResolver.Resolution.Unavailable)
        trailingRes as MediaOverlayStartTargetResolver.Resolution.Unavailable
        assertEquals(MediaOverlayStartTargetResolver.UnavailableReason.UNMAPPED_BLOCK, trailingRes.reason)
        assertNull(trailingRes.nextEligibleClipIndex)

        // Mapped paragraphs still resolve directly to their own clips.
        val laterRes = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = doc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 3,
            skipNotes = true,
            isPlainIdleResume = false,
            savedResume = null,
        )
        assertTrue(laterRes is MediaOverlayStartTargetResolver.Resolution.Play)
        laterRes as MediaOverlayStartTargetResolver.Resolution.Play
        assertEquals(2, laterRes.clipIndex)
        assertFalse(laterRes.allowSkippableStart)
    }

    @Test
    fun explicitPlayFromHereOnNotePlaysNoteWhileNoteOnlyOverlayWithSkipNotesNeverStartsExcludedClip() {
        val noteClip = MediaOverlayClip(
            0, "note", "ch1.xhtml#note", "ch1.xhtml", "note",
            "audio/ch1.mp3", "audio/ch1.mp3", 0L, 1_000L, epubTypes = setOf("footnote"), isSkippable = true,
        )
        val noteOnlyDoc = MediaOverlayDocument("ch1.smil", 0, "ch1.xhtml", listOf(noteClip))
        val chapter = ParsedChapter(
            blocks = listOf(ReaderBlock(0, BlockType.FOOTNOTE, "Only a footnote.", anchorId = "note")),
            anchorToBlock = mapOf("note" to 0),
        )

        // Explicit "Play from here" on note with skipNotes=true intentionally plays the note.
        val explicitNote = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = noteOnlyDoc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 0,
            skipNotes = true,
            isPlainIdleResume = false,
            savedResume = null,
        )
        assertTrue(explicitNote is MediaOverlayStartTargetResolver.Resolution.Play)
        explicitNote as MediaOverlayStartTargetResolver.Resolution.Play
        assertEquals(0, explicitNote.clipIndex)
        assertTrue(explicitNote.allowSkippableStart)

        // Normal idle Play on note-only overlay with skipNotes=true returns NO_PLAYABLE_CLIPS.
        val idleNoteOnly = MediaOverlayStartTargetResolver.resolveStartTarget(
            doc = noteOnlyDoc,
            chapter = chapter,
            chapterIndex = 0,
            blockIndex = 0,
            skipNotes = true,
            isPlainIdleResume = true,
            savedResume = null,
        )
        assertTrue(idleNoteOnly is MediaOverlayStartTargetResolver.Resolution.Unavailable)
        idleNoteOnly as MediaOverlayStartTargetResolver.Resolution.Unavailable
        assertEquals(MediaOverlayStartTargetResolver.UnavailableReason.NO_PLAYABLE_CLIPS, idleNoteOnly.reason)

        // And MediaOverlayPlaybackController.startOverlay itself refuses to start an excluded clip when allowSkippableStart=false.
        var playerCreated = 0
        val controller = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = object : OverlayResumePersistence {
                override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) = Unit
            },
            mainPoster = object : OverlayMainPoster {
                override fun post(runnable: Runnable) = runnable.run()
                override fun postDelayed(runnable: Runnable, delayMs: Long) = Unit
                override fun removeCallbacks(runnable: Runnable) = Unit
            },
            playerFactory = { _, _ -> playerCreated++; null },
            audioExtractor = { _, path -> File("/virtual/$path") },
        )
        val gen = controller.startOverlay(
            bookId = "book-note-only",
            epubFile = File("/virtual/book.epub"),
            doc = noteOnlyDoc,
            chapter = chapter,
            startClipIndex = 0,
            skipNotes = true,
            allowSkippableStart = false,
        )
        assertEquals(0L, gen)
        assertEquals(0, playerCreated)
        assertFalse(controller.isPlaying)
    }
}
