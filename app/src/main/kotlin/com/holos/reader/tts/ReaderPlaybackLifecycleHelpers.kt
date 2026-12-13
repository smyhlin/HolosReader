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
