package com.holos.reader.tts

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderAudioServiceLifecycleTest {

    private class FakeController : MediaPlaybackController {
        override val isPlaying: Boolean = false
        override val isPaused: Boolean = false
        override fun pauseIfPlaying(immediate: Boolean) = Unit
        override fun resumeIfPaused(): Boolean = false
        override fun togglePause(immediate: Boolean): Boolean = false
        override fun stop() = Unit
        override fun onAudioFocusGranted(generation: Long) = Unit
        override fun onAudioFocusDenied(generation: Long) = Unit
    }

    @After
    fun tearDown() {
        ReaderAudioService.activeController = null
        ReaderAudioService.isServiceRunning = false
        ReaderAudioService.pendingForegroundStart = false
    }

    @Test
    fun staleOwnerCannotStopNewerActiveController() {
        val oldOwner = FakeController()
        val newOwner = FakeController()

        ReaderAudioService.activeController = newOwner

        assertFalse(
            "A destroyed previous activity's controller must not stop a newer owner's foreground service",
            ReaderAudioService.shouldStopForOwner(oldOwner),
        )
        assertTrue(
            "The active owner must be allowed to stop the foreground service",
            ReaderAudioService.shouldStopForOwner(newOwner),
        )
    }

    @Test
    fun nullActiveControllerAllowsOwnerStop() {
        val owner = FakeController()
        ReaderAudioService.activeController = null

        assertTrue(ReaderAudioService.shouldStopForOwner(owner))
        assertTrue(ReaderAudioService.shouldStopForOwner(null))
    }
}
