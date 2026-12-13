package com.holos.reader.tts

import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates explicit user narration stop across synthesized TTS, offline WAV,
 * EPUB Media Overlays (SMIL), and [ReaderAudioService] so stopping from the mini-player
 * always tears down the active playback owner cleanly.
 */
internal object ReaderNarrationStopCoordinator {
    fun stopActiveNarration(
        ttsController: ReaderPlaybackController?,
        mediaOverlayController: ReaderPlaybackController?,
        onBeforeStop: () -> Unit = {},
        onStopServiceForOwner: (MediaPlaybackController?) -> Unit,
        onAfterStopUi: () -> Unit = {},
    ) {
        onBeforeStop()
        val activeOwner: MediaPlaybackController? = when {
            mediaOverlayController?.isPlaying == true -> mediaOverlayController
            ttsController?.isPlaying == true -> ttsController
            else -> ReaderAudioService.activeController
        }
        ReaderAudioService.clearPendingAutoResume()
        mediaOverlayController?.stop()
        ttsController?.stop()
        onStopServiceForOwner(activeOwner)
        onAfterStopUi()
    }
}

/**
 * Epoch-fenced gate for deferred inter-chapter autoplay (both async chapter load commit
 * and delayed inter-chapter pause runnables). Explicit narration stop invalidates the epoch
 * so an in-flight chapter load or posted pause runnable never restarts audio after Stop.
 */
internal class ChapterAutoPlayGate {
    private val epoch = AtomicLong(0L)

    fun currentEpoch(): Long = epoch.get()

    fun beginAutoPlay(): Long = epoch.incrementAndGet()

    fun invalidate(): Long = epoch.incrementAndGet()

    fun isStillValid(expectedEpoch: Long): Boolean = expectedEpoch > 0L && epoch.get() == expectedEpoch
}

internal enum class SeekRouteOutcome {
    SMIL_SEEK,
    TTS_PAUSED_SEEK,
    TTS_ACTIVE_SEEK,
}

/**
 * Pure routing policy for in-chapter seeks (MediaSession onSeekTo, scrubber drag release,
 * and TalkBack non-drag progress changes) so paused playback always stays paused across
 * Media Overlays (SMIL), live TTS, and pinned offline WAV without emitting Playing frames.
 */
internal object ReaderSeekIntentRouter {
    fun route(
        isMediaOverlayActive: Boolean,
        isTtsPlaying: Boolean,
        isTtsPaused: Boolean,
    ): SeekRouteOutcome = when {
        isMediaOverlayActive -> SeekRouteOutcome.SMIL_SEEK
        isTtsPlaying && isTtsPaused -> SeekRouteOutcome.TTS_PAUSED_SEEK
        else -> SeekRouteOutcome.TTS_ACTIVE_SEEK
    }
}

internal enum class SameChapterJumpOutcome {
    SEEK_ACTIVE_SOURCE,
    SILENT_UPDATE,
}

/**
 * Unified ownership policy across synthesized TTS / offline WAV and EPUB Media Overlays (SMIL)
 * for volume-key passthrough, mini-player visibility, chapter-button autoplay, follow-audio chip,
 * same-chapter Book Position / history seeks, and committed chapter save labels.
 */
internal object ReaderNarrationOwnerPolicy {
    fun isActivelyPlaying(
        isTtsPlaying: Boolean,
        isTtsPaused: Boolean,
        isMediaOverlayPlaying: Boolean,
        isMediaOverlayPaused: Boolean,
    ): Boolean = (isTtsPlaying && !isTtsPaused) || (isMediaOverlayPlaying && !isMediaOverlayPaused)

    fun isSessionActive(
        isTtsPlaying: Boolean,
        isTtsPaused: Boolean,
        isMediaOverlayPlaying: Boolean,
        isMediaOverlayPaused: Boolean,
    ): Boolean = isTtsPlaying || isTtsPaused || isMediaOverlayPlaying || isMediaOverlayPaused

    fun resolveSameChapterJump(
        isTtsPlaying: Boolean,
        isTtsPaused: Boolean,
        isMediaOverlayPlaying: Boolean,
        isMediaOverlayPaused: Boolean,
    ): SameChapterJumpOutcome = if (isSessionActive(isTtsPlaying, isTtsPaused, isMediaOverlayPlaying, isMediaOverlayPaused)) {
        SameChapterJumpOutcome.SEEK_ACTIVE_SOURCE
    } else {
        SameChapterJumpOutcome.SILENT_UPDATE
    }

    fun shouldShowMiniPlayer(
        chromeVisible: Boolean,
        anyQuickPanelOpen: Boolean,
        isTtsPlaying: Boolean,
        isTtsPaused: Boolean,
        isMediaOverlayPlaying: Boolean,
        isMediaOverlayPaused: Boolean,
    ): Boolean = chromeVisible && !anyQuickPanelOpen &&
        isSessionActive(isTtsPlaying, isTtsPaused, isMediaOverlayPlaying, isMediaOverlayPaused)

    fun formatSaveChapterTitle(
        bookTitle: String,
        chapterTitle: String,
        fallback: String,
    ): String = listOf(bookTitle.trim(), chapterTitle.trim())
        .filter { it.isNotEmpty() }
        .joinToString(" · ")
        .ifBlank { fallback }
}
