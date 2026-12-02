package com.holos.reader.tts

/**
 * Common media-session & foreground-service playback contract implemented by both
 * [TtsPlaybackController] (generated narration) and
 * `com.holos.reader.audiobook.LocalAudiobookPlaybackController` (local authored audiobooks, #214).
 */
interface MediaPlaybackController {
    val isPlaying: Boolean
    val isPaused: Boolean
    fun pauseIfPlaying(immediate: Boolean = false)
    fun resumeIfPaused(): Boolean
    fun togglePause(immediate: Boolean = false): Boolean
    fun stop()
    fun onAudioFocusGranted(generation: Long)
    fun onAudioFocusDenied(generation: Long)
}
