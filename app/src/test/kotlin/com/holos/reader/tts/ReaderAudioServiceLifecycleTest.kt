package com.holos.reader.tts

import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderAudioServiceLifecycleTest {

    private class FakeController(
        initialPlaying: Boolean = false,
        initialPaused: Boolean = false,
        initialGen: Long = 1L,
    ) : ReaderPlaybackController {
        override var isPlaying: Boolean = initialPlaying
        override var isPaused: Boolean = initialPaused
        override var currentSessionGeneration: Long = initialGen
        var pauseCalls: Int = 0
        var resumeCalls: Int = 0
        var stopCalls: Int = 0

        override fun pauseIfPlaying(immediate: Boolean) {
            pauseCalls++
            if (isPlaying && !isPaused) {
                isPaused = true
            }
        }

        override fun resumeIfPaused(): Boolean {
            resumeCalls++
            if (!isPlaying || !isPaused) return false
            isPaused = false
            return true
        }

        override fun togglePause(immediate: Boolean): Boolean {
            if (!isPlaying) return false
            if (isPaused) {
                resumeIfPaused()
                return false
            }
            pauseIfPlaying(immediate)
            return true
        }

        override fun stop() {
            stopCalls++
            isPlaying = false
            isPaused = false
        }

        override fun onAudioFocusGranted(generation: Long) = Unit
        override fun onAudioFocusDenied(generation: Long) = Unit
    }

    @After
    fun tearDown() {
        ReaderAudioService.activeController = null
        ReaderAudioService.isServiceRunning = false
        ReaderAudioService.pendingForegroundStart = false
        ReaderAudioService.clearPendingAutoResume()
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

    @Test
    fun explicitPauseCancelsDeferredAutoResumeOnSubsequentFocusGain() {
        val controller = FakeController(initialPlaying = true, initialPaused = false, initialGen = 10L)
        val autoResume = AudioFocusAutoResumeState()
        var wakeLockAcquires = 0
        var wakeLockReleases = 0

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(controller.isPaused)
        assertTrue(autoResume.hasPendingAutoResume)
        assertEquals(1, wakeLockReleases)

        // User explicitly presses Pause while already paused by transient focus loss.
        ReaderAudioService.handleExplicitPause(
            controller = controller,
            autoResume = autoResume,
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertFalse(autoResume.hasPendingAutoResume)

        // Later AUDIOFOCUS_GAIN must NOT auto-resume or re-acquire wake lock.
        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(controller.isPaused)
        assertEquals(0, controller.resumeCalls)
        assertEquals(0, wakeLockAcquires)
    }

    @Test
    fun transientFocusLossAutoResumesSameEligibleSessionOnce() {
        val controller = FakeController(initialPlaying = true, initialPaused = false, initialGen = 42L)
        val autoResume = AudioFocusAutoResumeState()
        var wakeLockAcquires = 0
        var wakeLockReleases = 0

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(controller.isPaused)
        assertEquals(1, wakeLockReleases)

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertFalse(controller.isPaused)
        assertEquals(1, controller.resumeCalls)
        assertEquals(1, wakeLockAcquires)
        assertFalse(autoResume.hasPendingAutoResume)

        // Subsequent manual pause + duplicate AUDIOFOCUS_GAIN must NOT auto-resume again.
        controller.pauseIfPlaying()
        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(controller.isPaused)
        assertEquals(1, controller.resumeCalls)
        assertEquals(1, wakeLockAcquires)
    }

    @Test
    fun permanentLossAndBecomingNoisyClearPendingAutoResume() {
        val controller = FakeController(initialPlaying = true, initialPaused = false, initialGen = 5L)
        val autoResume = AudioFocusAutoResumeState()
        var wakeLockAcquires = 0
        var wakeLockReleases = 0

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(autoResume.hasPendingAutoResume)

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertFalse(autoResume.hasPendingAutoResume)

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertEquals(0, controller.resumeCalls)

        // Resume manually, lose focus transiently, then unplug headphones (becoming noisy).
        controller.resumeIfPaused()
        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(autoResume.hasPendingAutoResume)

        ReaderAudioService.handleBecomingNoisy(
            controller = controller,
            autoResume = autoResume,
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertFalse(autoResume.hasPendingAutoResume)

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = controller,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertEquals(1, controller.resumeCalls)
        assertEquals(0, wakeLockAcquires)
    }

    @Test
    fun focusGainDoesNotResumeReplacedControllerOrNewerGeneration() {
        val original = FakeController(initialPlaying = true, initialPaused = false, initialGen = 7L)
        val autoResume = AudioFocusAutoResumeState()
        var wakeLockAcquires = 0

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            controller = original,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = {},
        )
        // Generation changes before focus returns.
        original.currentSessionGeneration = 8L

        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = original,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = {},
        )
        assertTrue(original.isPaused)
        assertEquals(0, original.resumeCalls)
        assertEquals(0, wakeLockAcquires)

        // Now test controller replacement.
        original.isPaused = false
        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            controller = original,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = {},
        )
        val replacement = FakeController(initialPlaying = true, initialPaused = true, initialGen = 8L)
        ReaderAudioService.handleAudioFocusChange(
            focusChange = AudioManager.AUDIOFOCUS_GAIN,
            controller = replacement,
            autoResume = autoResume,
            onAcquireWakeLock = { wakeLockAcquires++ },
            onReleaseWakeLock = {},
        )
        assertTrue(replacement.isPaused)
        assertEquals(0, replacement.resumeCalls)
        assertEquals(0, wakeLockAcquires)
    }
}
