package com.holos.reader.tts

/**
 * Common transport control contract shared by [TtsPlaybackController] (synthesized TTS)
 * and [MediaOverlayPlaybackController] (publisher-authored EPUB Media Overlays) so
 * [ReaderAudioService] manages foreground MediaSession, audio focus, wake lock, and
 * background controls identically for both modes (#207).
 */
interface ReaderPlaybackController {
    val isPlaying: Boolean
    val isPaused: Boolean
    val currentSessionGeneration: Long
    fun pauseIfPlaying(immediate: Boolean = false)
    fun resumeIfPaused(): Boolean
    fun togglePause(immediate: Boolean = false): Boolean
    fun stop()
    fun onAudioFocusGranted(generation: Long)
    fun onAudioFocusDenied(generation: Long)
}
