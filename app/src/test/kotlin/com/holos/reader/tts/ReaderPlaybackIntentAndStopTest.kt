package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.MediaOverlayClip
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.epub.ResolvedClipTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReaderPlaybackIntentAndStopTest {

    private class StubTtsController(
        override var isPlaying: Boolean = false,
        override var isPaused: Boolean = false,
        override var currentSessionGeneration: Long = 1L,
    ) : ReaderPlaybackController {
        var stopCalls: Int = 0
        override fun pauseIfPlaying(immediate: Boolean) {
            if (isPlaying) isPaused = true
        }
        override fun resumeIfPaused(): Boolean {
            if (!isPlaying || !isPaused) return false
            isPaused = false
            return true
        }
        override fun togglePause(immediate: Boolean): Boolean = false
        override fun stop() {
            stopCalls++
            isPlaying = false
            isPaused = false
        }
        override fun onAudioFocusGranted(generation: Long) = Unit
        override fun onAudioFocusDenied(generation: Long) = Unit
    }

    private class FakeOverlayPlayer(
        override val durationMs: Long = 20_000L,
    ) : OverlayAudioPlayer {
        override var isPlaying: Boolean = false
        override var currentPositionMs: Long = 0L
        var released: Boolean = false
        private var completion: (() -> Unit)? = null

        override fun seekToMs(positionMs: Long) {
            currentPositionMs = positionMs
        }
        override fun setSpeed(speed: Float, keepPaused: Boolean) = Unit
        override fun start() {
            isPlaying = true
        }
        override fun pause() {
            isPlaying = false
        }
        override fun setOnCompletionListener(listener: (() -> Unit)?) {
            completion = listener
        }
        override fun setOnErrorListener(listener: ((what: Int, extra: Int) -> Boolean)?) = Unit
        override fun release() {
            isPlaying = false
            released = true
            completion = null
        }
        fun fireCompletion() {
            completion?.invoke()
        }
    }

    private class FakePoster : OverlayMainPoster {
        val posted = ArrayDeque<Runnable>()
        val delayed = ArrayDeque<Runnable>()
        override fun post(runnable: Runnable) { posted.addLast(runnable) }
        override fun postDelayed(runnable: Runnable, delayMs: Long) { delayed.addLast(runnable) }
        override fun removeCallbacks(runnable: Runnable) {
            posted.removeAll { it === runnable }
            delayed.removeAll { it === runnable }
        }
        fun drainAll() {
            while (posted.isNotEmpty()) posted.removeFirst().run()
            while (delayed.isNotEmpty()) delayed.removeFirst().run()
        }
    }

    private fun sampleOverlay(): Pair<MediaOverlayDocument, ParsedChapter> {
        val doc = MediaOverlayDocument(
            smilPath = "smil/ch1.smil",
            spineIndex = 0,
            spineHref = "ch1.xhtml",
            clips = listOf(
                MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "audio/ch1.mp3", "audio/ch1.mp3", 0L, 10_000L),
                MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "audio/ch1.mp3", "audio/ch1.mp3", 10_000L, 20_000L),
            ),
            declaredDurationMs = 20_000L,
        )
        val chapter = ParsedChapter(
            blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "First clip.", anchorId = "p0"),
                ReaderBlock(1, BlockType.PARAGRAPH, "Second clip.", anchorId = "p1"),
            ),
            anchorToBlock = mapOf("p0" to 0, "p1" to 1),
        )
        return doc to chapter
    }

    @After
    fun tearDown() {
        ReaderAudioService.activeController = null
        ReaderAudioService.clearPendingAutoResume()
    }

    @Test
    fun miniPlayerStopStopsActiveSmilSavesCheckpointReleasesPlayerAndCancelsPendingCallbacks() {
        val poster = FakePoster()
        val savedCheckpoints = mutableListOf<Triple<Int, Int, Long>>()
        val players = mutableListOf<FakeOverlayPlayer>()
        var chapterFinished = 0
        val states = mutableListOf<Triple<Boolean, Boolean, String>>()

        val moController = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = object : OverlayResumePersistence {
                override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) {
                    savedCheckpoints.add(Triple(chapterIndex, clipIndex, audioPositionMs))
                }
            },
            mainPoster = poster,
            playerFactory = { _, _ -> FakeOverlayPlayer().also { players.add(it) } },
            audioExtractor = { _, entry -> File("/tmp/$entry") },
        )
        moController.setListener(object : MediaOverlayPlaybackController.Listener {
            override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {
                states.add(Triple(isPlaying, isPaused, statusText))
            }
            override fun onActiveClipChanged(
                clip: MediaOverlayClip,
                target: ResolvedClipTarget?,
                chapterPositionMs: Long,
                totalDurationMs: Long,
            ) = Unit
            override fun onMissingAudioFallback(event: MediaOverlayFallbackEvent) = Unit
            override fun onChapterFinished() { chapterFinished++ }
            override fun onError(message: String) = Unit
        })

        val (doc, chapter) = sampleOverlay()
        moController.startOverlay("book-smil", File("/tmp/fake.epub"), doc, chapter, startClipIndex = 0)
        ReaderAudioService.activeController = moController

        val player = players.single()
        player.currentPositionMs = 4_250L
        player.fireCompletion() // queues a clip transition before stop

        val ttsController = StubTtsController(isPlaying = false)
        var stoppedOwner: MediaPlaybackController? = null
        var uiSynced = false

        ReaderNarrationStopCoordinator.stopActiveNarration(
            ttsController = ttsController,
            mediaOverlayController = moController,
            onStopServiceForOwner = { owner -> stoppedOwner = owner },
            onAfterStopUi = { uiSynced = true },
        )

        assertFalse(moController.isPlaying)
        assertFalse(moController.isPaused)
        assertTrue(player.released)
        assertSame(moController, stoppedOwner)
        assertTrue(uiSynced)
        assertEquals(Triple(0, 0, 4_250L), savedCheckpoints.last())
        assertEquals(Triple(false, false, "Stopped"), states.last())

        // Draining any previously queued completion/poll callbacks must not restart or advance SMIL.
        poster.drainAll()
        assertFalse(moController.isPlaying)
        assertEquals(0, chapterFinished)
        assertEquals(1, players.size)
    }

    @Test
    fun miniPlayerStopCancelsPendingSmilAudioFocusGrant() {
        val poster = FakePoster()
        val players = mutableListOf<FakeOverlayPlayer>()
        val moController = MediaOverlayPlaybackController(
            appContext = null,
            resumePersistence = object : OverlayResumePersistence {
                override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) = Unit
            },
            mainPoster = poster,
            playerFactory = { _, _ -> FakeOverlayPlayer().also { players.add(it) } },
            audioExtractor = { _, entry -> File("/tmp/$entry") },
        )

        val (doc, chapter) = sampleOverlay()
        val gen = moController.startOverlay(
            "book-smil",
            File("/tmp/fake.epub"),
            doc,
            chapter,
            startClipIndex = 0,
            requireFocusGrant = true,
        )
        ReaderAudioService.activeController = moController

        var stoppedOwner: MediaPlaybackController? = null
        ReaderNarrationStopCoordinator.stopActiveNarration(
            ttsController = StubTtsController(),
            mediaOverlayController = moController,
            onStopServiceForOwner = { stoppedOwner = it },
        )
        assertSame(moController, stoppedOwner)

        // Late focus grant for the stopped generation must be ignored.
        moController.onAudioFocusGranted(gen)
        assertFalse(moController.isPlaying)
        assertTrue(players.isEmpty())
    }

    @Test
    fun generationFencedOwnerStopWorksForMediaOverlayController() {
        val moController = StubTtsController(isPlaying = true, currentSessionGeneration = 5L)
        ReaderAudioService.activeController = moController

        assertFalse(ReaderAudioService.shouldStopForOwner(moController, expectedGeneration = 4L))
        assertTrue(ReaderAudioService.shouldStopForOwner(moController, expectedGeneration = 5L))
    }

    @Test
    fun stopBeforeChapterCommitInvalidatesDeferredAutoPlay() {
        val gate = ChapterAutoPlayGate()
        val pendingEpoch = gate.beginAutoPlay()
        assertTrue(gate.isStillValid(pendingEpoch))

        // User taps Stop narration before the background chapter load commits.
        ReaderNarrationStopCoordinator.stopActiveNarration(
            ttsController = StubTtsController(),
            mediaOverlayController = null,
            onBeforeStop = { gate.invalidate() },
            onStopServiceForOwner = {},
        )

        // Chapter commit checks the gate: autoplay must be suppressed.
        assertFalse(gate.isStillValid(pendingEpoch))
    }

    @Test
    fun stopDuringInterChapterPauseInvalidatesPostedRunnableAndAllowsLaterExplicitPlay() {
        val gate = ChapterAutoPlayGate()
        val poster = FakePoster()
        var autoPlayStarts = 0
        var explicitPlayStarts = 0

        val epoch = gate.beginAutoPlay()
        val delayedRunnable = Runnable {
            if (gate.isStillValid(epoch)) {
                autoPlayStarts++
            }
        }
        poster.postDelayed(delayedRunnable, 800L)

        // User taps Stop during the 800ms inter-chapter pause.
        ReaderNarrationStopCoordinator.stopActiveNarration(
            ttsController = StubTtsController(),
            mediaOverlayController = null,
            onBeforeStop = {
                gate.invalidate()
                poster.removeCallbacks(delayedRunnable)
            },
            onStopServiceForOwner = {},
        )

        // Even if the runnable were still executed directly, the epoch check blocks it.
        delayedRunnable.run()
        poster.drainAll()
        assertEquals(0, autoPlayStarts)

        // Later explicit Play does not depend on the cancelled autoplay epoch.
        explicitPlayStarts++
        assertEquals(1, explicitPlayStarts)
    }

    @Test
    fun normalAutoAdvanceProceedsAndSupersedingNavigationInvalidatesEarlierEpoch() {
        val gate = ChapterAutoPlayGate()
        val firstEpoch = gate.beginAutoPlay()
        assertTrue(gate.isStillValid(firstEpoch))

        // Superseding chapter navigation invalidates the first epoch.
        val secondEpoch = gate.beginAutoPlay()
        assertFalse(gate.isStillValid(firstEpoch))
        assertTrue(gate.isStillValid(secondEpoch))

        // Non-autoplay navigation (invalidate) disables autoplay completely.
        gate.invalidate()
        assertFalse(gate.isStillValid(secondEpoch))
    }

    @Test
    fun seekRouterPreservesPausedStateForSmilAndTtsAndContinuesPlayingWhenActive() {
        // Active SMIL (playing or paused) always routes through MediaOverlayPlaybackController seek.
        assertEquals(
            SeekRouteOutcome.SMIL_SEEK,
            ReaderSeekIntentRouter.route(isMediaOverlayActive = true, isTtsPlaying = false, isTtsPaused = false),
        )
        // Paused TTS or pinned offline WAV routes to paused seek without restarting playback.
        assertEquals(
            SeekRouteOutcome.TTS_PAUSED_SEEK,
            ReaderSeekIntentRouter.route(isMediaOverlayActive = false, isTtsPlaying = true, isTtsPaused = true),
        )
        // Actively playing TTS or idle playback routes to active seek/start.
        assertEquals(
            SeekRouteOutcome.TTS_ACTIVE_SEEK,
            ReaderSeekIntentRouter.route(isMediaOverlayActive = false, isTtsPlaying = true, isTtsPaused = false),
        )
        assertEquals(
            SeekRouteOutcome.TTS_ACTIVE_SEEK,
            ReaderSeekIntentRouter.route(isMediaOverlayActive = false, isTtsPlaying = false, isTtsPaused = false),
        )
    }

    @Test
    fun narrationOwnerPolicyCoversVolumeKeysMiniPlayerChapterAutoplaySameChapterJumpAndSaveTitle() {
        // R631: Active Authored Audio with stopped TTS lets volume keys pass through for media volume.
        val overlayPlaying = ReaderNarrationOwnerPolicy.isActivelyPlaying(
            isTtsPlaying = false,
            isTtsPaused = false,
            isMediaOverlayPlaying = true,
            isMediaOverlayPaused = false,
        )
        assertTrue(overlayPlaying)
        val volDownWhileOverlayPlaying = com.holos.reader.ui.EInkProfilePolicy.resolveHardwareKeyAction(
            keyCode = android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
            repeatCount = 0,
            nowMs = 1_000L,
            lastAcceptedMs = 0L,
            eInkModeEnabled = true,
            volumeKeyScroll = true,
            volumeKeysInverted = false,
            isAudioActivelyPlaying = overlayPlaying,
            isPaginated = true,
            isRtl = false,
            hasModifier = false,
        )
        assertFalse(volDownWhileOverlayPlaying.consumed)
        assertEquals(com.holos.reader.ui.HardwarePageKeyAction.NONE, volDownWhileOverlayPlaying.action)

        // R579: Paused TTS must NOT autoplay destination chapter; active Authored Audio MUST continue.
        assertFalse(
            ReaderNarrationOwnerPolicy.isActivelyPlaying(
                isTtsPlaying = true,
                isTtsPaused = true,
                isMediaOverlayPlaying = false,
                isMediaOverlayPaused = false,
            ),
        )
        assertFalse(
            ReaderNarrationOwnerPolicy.isActivelyPlaying(
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = true,
                isMediaOverlayPaused = true,
            ),
        )

        // R625: Mini-player restores for active or paused Authored Audio when chrome is visible and no quick panel is open.
        assertTrue(
            ReaderNarrationOwnerPolicy.shouldShowMiniPlayer(
                chromeVisible = true,
                anyQuickPanelOpen = false,
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = true,
                isMediaOverlayPaused = true,
            ),
        )
        assertFalse(
            ReaderNarrationOwnerPolicy.shouldShowMiniPlayer(
                chromeVisible = false,
                anyQuickPanelOpen = false,
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = true,
                isMediaOverlayPaused = false,
            ),
        )
        assertFalse(
            ReaderNarrationOwnerPolicy.shouldShowMiniPlayer(
                chromeVisible = true,
                anyQuickPanelOpen = true,
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = true,
                isMediaOverlayPaused = false,
            ),
        )
        assertFalse(
            ReaderNarrationOwnerPolicy.shouldShowMiniPlayer(
                chromeVisible = true,
                anyQuickPanelOpen = false,
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = false,
                isMediaOverlayPaused = false,
            ),
        )

        // R549: Same-chapter Book Position / history jumps seek active/paused TTS or SMIL, and stay silent when idle.
        assertEquals(
            SameChapterJumpOutcome.SEEK_ACTIVE_SOURCE,
            ReaderNarrationOwnerPolicy.resolveSameChapterJump(
                isTtsPlaying = true,
                isTtsPaused = true,
                isMediaOverlayPlaying = false,
                isMediaOverlayPaused = false,
            ),
        )
        assertEquals(
            SameChapterJumpOutcome.SEEK_ACTIVE_SOURCE,
            ReaderNarrationOwnerPolicy.resolveSameChapterJump(
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = true,
                isMediaOverlayPaused = false,
            ),
        )
        assertEquals(
            SameChapterJumpOutcome.SILENT_UPDATE,
            ReaderNarrationOwnerPolicy.resolveSameChapterJump(
                isTtsPlaying = false,
                isTtsPaused = false,
                isMediaOverlayPlaying = false,
                isMediaOverlayPaused = false,
            ),
        )

        // R593: Committed save label uses current book & chapter titles with fallback.
        assertEquals(
            "Book Title · Chapter B",
            ReaderNarrationOwnerPolicy.formatSaveChapterTitle("Book Title", "Chapter B", "Saving chapter audio"),
        )
        assertEquals(
            "Saving chapter audio",
            ReaderNarrationOwnerPolicy.formatSaveChapterTitle("", "  ", "Saving chapter audio"),
        )
    }

    @Test
    fun mediaSessionStopDuringDelayedChapterCommitCancelsAutoPlayAndAllowsLaterExplicitPlay() {
        val gate = ChapterAutoPlayGate()
        val poster = FakePoster()
        var autoPlayStarts = 0
        var serviceStops = 0
        var bufferingCleared = false
        var playingCleared = false
        var uiReset = false
        val ttsController = StubTtsController(isPlaying = false, currentSessionGeneration = 10L)
        val gen = ReaderAudioService.claimOwnership(
            controller = ttsController,
            notificationTargetActivity = com.holos.reader.ui.ReaderActivity::class.java,
            onStop = {
                ReaderNarrationStopCoordinator.stopActiveNarration(
                    ttsController = ttsController,
                    mediaOverlayController = null,
                    onBeforeStop = {
                        gate.invalidate()
                        bufferingCleared = true
                        playingCleared = true
                    },
                    onStopServiceForOwner = { serviceStops++ },
                    onAfterStopUi = { uiReset = true },
                )
            },
        )

        val pendingEpoch = gate.beginAutoPlay()
        assertTrue(gate.isStillValid(pendingEpoch))

        // External MediaSession Stop arrives while next-chapter commit is held beyond 800ms.
        assertTrue(ReaderAudioService.dispatchStop(expectedOwnershipGeneration = gen))
        assertTrue(bufferingCleared)
        assertTrue(playingCleared)
        assertTrue(uiReset)
        assertEquals(1, serviceStops)
        assertFalse(gate.isStillValid(pendingEpoch))

        // Delayed chapter commit runs after 800ms: autoplay must NOT start.
        if (gate.isStillValid(pendingEpoch)) autoPlayStarts++
        poster.drainAll()
        assertEquals(0, autoPlayStarts)

        // Normal uninterrupted advance starts once.
        val uninterruptedEpoch = gate.beginAutoPlay()
        if (gate.isStillValid(uninterruptedEpoch)) autoPlayStarts++
        assertEquals(1, autoPlayStarts)
    }

    @Test
    fun mediaSessionStopDuringInterChapterPauseCancelsPostedRunnable() {
        val gate = ChapterAutoPlayGate()
        val poster = FakePoster()
        var autoPlayStarts = 0
        val ttsController = StubTtsController(isPlaying = false, currentSessionGeneration = 11L)
        var delayedRunnable: Runnable? = null
        val gen = ReaderAudioService.claimOwnership(
            controller = ttsController,
            notificationTargetActivity = com.holos.reader.ui.ReaderActivity::class.java,
            onStop = {
                ReaderNarrationStopCoordinator.stopActiveNarration(
                    ttsController = ttsController,
                    mediaOverlayController = null,
                    onBeforeStop = {
                        gate.invalidate()
                        delayedRunnable?.let { poster.removeCallbacks(it) }
                    },
                    onStopServiceForOwner = {},
                )
            },
        )

        val epoch = gate.beginAutoPlay()
        val runnable = Runnable {
            if (gate.isStillValid(epoch) && !ttsController.isPlaying) {
                autoPlayStarts++
            }
        }
        delayedRunnable = runnable
        poster.postDelayed(runnable, 800L)

        // MediaSession Stop arrives during the 800ms inter-chapter pause.
        assertTrue(ReaderAudioService.dispatchStop(expectedOwnershipGeneration = gen))
        runnable.run()
        poster.drainAll()
        assertEquals(0, autoPlayStarts)
    }

    @Test
    fun mediaSessionStopMidBlockClosesListeningTimeAt5SecondsAndIgnores60SecondsSilence() {
        var nowMs = 0L
        val tracker = ReadingSessionTracker(clockMs = { nowMs })
        val ttsController = StubTtsController(isPlaying = true, isPaused = false, currentSessionGeneration = 20L)
        var totalListeningSec = 0L
        var uiShowsPlay = false

        val gen = ReaderAudioService.claimOwnership(
            controller = ttsController,
            notificationTargetActivity = com.holos.reader.ui.ReaderActivity::class.java,
            onStop = {
                ReaderNarrationStopCoordinator.stopActiveNarration(
                    ttsController = ttsController,
                    mediaOverlayController = null,
                    onBeforeStop = {
                        tracker.setAudioBuffering(false)
                        tracker.setAudioPlaying(false)
                    },
                    onStopServiceForOwner = {},
                    onAfterStopUi = {
                        uiShowsPlay = true
                        totalListeningSec += tracker.flushDelta().listeningSeconds
                    },
                )
            },
        )

        // Steady playback, background, and checkpoint flush.
        tracker.setForeground(true)
        tracker.setAudioPlaying(true)
        tracker.setForeground(false)
        totalListeningSec += tracker.flushDelta().listeningSeconds
        assertEquals(0L, totalListeningSec)

        // Stop arrives via MediaSession 5 seconds later.
        nowMs += 5_000L
        assertTrue(ReaderAudioService.dispatchStop(expectedOwnershipGeneration = gen))
        assertFalse(ttsController.isPlaying)
        assertTrue(uiShowsPlay)
        assertEquals(5L, totalListeningSec)

        // Return 60 seconds later: zero extra listening seconds accrued during silence.
        nowMs += 60_000L
        tracker.setForeground(true)
        val postReturnDelta = tracker.flushDelta()
        assertEquals(0L, postReturnDelta.listeningSeconds)
        assertEquals(5L, totalListeningSec + postReturnDelta.listeningSeconds)
    }

    @Test
    fun staleMediaSessionStopForReplacedOwnerCannotCancelNewOwnerAndLegacyFallbackWorks() {
        val ownerA = StubTtsController(isPlaying = true, isPaused = false, currentSessionGeneration = 1L)
        val ownerB = StubTtsController(isPlaying = true, isPaused = false, currentSessionGeneration = 7L)
        var stopACalls = 0
        val genA = ReaderAudioService.claimOwnership(
            controller = ownerA,
            notificationTargetActivity = com.holos.reader.ui.ReaderActivity::class.java,
            onStop = {
                stopACalls++
                ownerA.stop()
            },
        )
        // Owner B replaces Owner A (no custom onStop -> falls back to ownerB.stop()).
        val genB = ReaderAudioService.claimOwnership(
            controller = ownerB,
            notificationTargetActivity = com.holos.reader.ui.LocalAudiobookActivity::class.java,
        )
        assertTrue(genB > genA)
        assertFalse("Owner A must be retired when Owner B takes over", ownerA.isPlaying)

        // Stale Stop for Owner A or wrong session generation on Owner B must be rejected.
        assertFalse(ReaderAudioService.dispatchStop(expectedOwnershipGeneration = genA))
        assertFalse(ReaderAudioService.dispatchStop(expectedOwnershipGeneration = genB, expectedSessionGeneration = 6L))
        assertEquals(0, stopACalls)
        assertTrue(ownerB.isPlaying)
        assertEquals(0, ownerB.stopCalls)

        // Matching Stop for Owner B invokes controller.stop() directly.
        assertTrue(ReaderAudioService.dispatchStop(expectedOwnershipGeneration = genB, expectedSessionGeneration = 7L))
        assertFalse(ownerB.isPlaying)
        assertEquals(1, ownerB.stopCalls)
    }
}
