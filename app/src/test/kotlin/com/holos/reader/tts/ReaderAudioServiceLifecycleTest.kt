package com.holos.reader.tts

import android.media.AudioManager
import com.holos.reader.ui.LocalAudiobookActivity
import com.holos.reader.ui.ReaderActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    @Test
    fun idleReaderOpenAndCloseKeepPlayingAudiobookControlsAndTargetAttached() {
        val audiobookB = FakeController(initialPlaying = true, initialPaused = false, initialGen = 11L)
        val idleEpubA = FakeController(initialPlaying = false, initialPaused = false, initialGen = 0L)
        var bNext = 0
        var bPrev = 0
        val bSeeks = mutableListOf<Float>()
        var bRetireCalls = 0
        var wakeLockReleases = 0

        val genB = ReaderAudioService.claimOwnership(
            controller = audiobookB,
            notificationTargetActivity = LocalAudiobookActivity::class.java,
            onSkipNext = { bNext++ },
            onSkipPrev = { bPrev++ },
            onSeekFraction = { bSeeks.add(it) },
            onRetire = {
                bRetireCalls++
                audiobookB.stop()
            },
        )
        assertTrue(ReaderAudioService.applyRefreshIfAllowed(durationMs = 60_000L, owner = audiobookB, ownershipGen = genB))

        // Opening an idle ReaderActivity does not claim ownership; closing it must not detach or stop B.
        assertFalse(ReaderAudioService.isCurrentOwner(idleEpubA))
        assertFalse(ReaderAudioService.shouldStopForOwner(idleEpubA))
        assertFalse(ReaderAudioService.releaseOwnershipIfOwner(idleEpubA))
        assertSame(audiobookB, ReaderAudioService.activeController)
        assertEquals(LocalAudiobookActivity::class.java, ReaderAudioService.activeNotificationTargetActivity)

        // Pause, skip, seek and noisy disconnect all reach B while A is idle or closed.
        ReaderAudioService.handleExplicitPause(
            controller = ReaderAudioService.snapshotOwnership()?.controller,
            autoResume = ReaderAudioService.focusAutoResume,
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(audiobookB.isPaused)
        assertEquals(1, audiobookB.pauseCalls)
        assertEquals(0, idleEpubA.pauseCalls)

        audiobookB.isPaused = false
        ReaderAudioService.handleBecomingNoisy(
            controller = ReaderAudioService.snapshotOwnership()?.controller,
            autoResume = ReaderAudioService.focusAutoResume,
            onReleaseWakeLock = { wakeLockReleases++ },
        )
        assertTrue(audiobookB.isPaused)
        assertEquals(2, audiobookB.pauseCalls)
        assertEquals(0, idleEpubA.pauseCalls)
        assertEquals(2, wakeLockReleases)

        assertTrue(ReaderAudioService.dispatchSkipNext())
        assertTrue(ReaderAudioService.dispatchSkipPrev())
        assertTrue(ReaderAudioService.dispatchSeekToPosition(15_000L))
        assertEquals(1, bNext)
        assertEquals(1, bPrev)
        assertEquals(listOf(0.25f), bSeeks)
        assertEquals(0, bRetireCalls)

        // Stop reaches B only.
        ReaderAudioService.snapshotOwnership()?.controller?.stop()
        assertFalse(audiobookB.isPlaying)
        assertEquals(1, audiobookB.stopCalls)
        assertEquals(0, idleEpubA.stopCalls)
    }

    @Test
    fun startingEpubARetiresAudiobookBBeforePublishingAtomicallyAndIgnoresStaleTeardown() {
        val audiobookB = FakeController(initialPlaying = true, initialPaused = false, initialGen = 21L)
        val epubA = FakeController(initialPlaying = true, initialPaused = false, initialGen = 1L)
        val events = mutableListOf<String>()
        var bNext = 0
        var bPrev = 0
        val bSeeks = mutableListOf<Float>()
        var aNext = 0
        var aPrev = 0
        val aSeeks = mutableListOf<Float>()
        var bCanStopDuringRetire = true
        var bCanReleaseDuringRetire = true

        val genB = ReaderAudioService.claimOwnership(
            controller = audiobookB,
            notificationTargetActivity = LocalAudiobookActivity::class.java,
            onSkipNext = { bNext++ },
            onSkipPrev = { bPrev++ },
            onSeekFraction = { bSeeks.add(it) },
            onRetire = {
                events.add("retireB")
                bCanStopDuringRetire = ReaderAudioService.shouldStopForOwner(audiobookB)
                bCanReleaseDuringRetire = ReaderAudioService.releaseOwnershipIfOwner(audiobookB)
                audiobookB.stop()
            },
        )
        assertTrue(ReaderAudioService.applyRefreshIfAllowed(durationMs = 120_000L, owner = audiobookB, ownershipGen = genB))
        assertTrue(ReaderAudioService.focusAutoResume.onTransientLoss(audiobookB))
        assertTrue(ReaderAudioService.focusAutoResume.hasPendingAutoResume)

        // Starting narration in A retires B first, clears auto-resume & stale duration, then publishes A atomically.
        val genA = ReaderAudioService.claimOwnership(
            controller = epubA,
            notificationTargetActivity = ReaderActivity::class.java,
            onSkipNext = {
                events.add("skipNextA")
                aNext++
            },
            onSkipPrev = { aPrev++ },
            onSeekFraction = { aSeeks.add(it) },
        )
        assertTrue(genA > genB)
        assertFalse("Displaced B must not stop service during handoff", bCanStopDuringRetire)
        assertFalse("Displaced B must not release ownership during handoff", bCanReleaseDuringRetire)
        assertFalse(ReaderAudioService.focusAutoResume.hasPendingAutoResume)
        assertFalse("Displaced B must be stopped after handoff", audiobookB.isPlaying)
        assertEquals(1, audiobookB.stopCalls)
        assertSame(epubA, ReaderAudioService.activeController)
        assertEquals(ReaderActivity::class.java, ReaderAudioService.activeNotificationTargetActivity)

        // Premature seek before A publishes its duration must not use B's stale 120s duration.
        assertFalse(ReaderAudioService.dispatchSeekToPosition(30_000L))
        assertTrue(bSeeks.isEmpty())
        assertTrue(aSeeks.isEmpty())

        // Stale refresh/stop/release from B are rejected.
        assertFalse(ReaderAudioService.applyRefreshIfAllowed(durationMs = 99_000L, owner = audiobookB, ownershipGen = genB))
        assertFalse(ReaderAudioService.shouldStopForOwner(audiobookB))
        assertFalse(ReaderAudioService.shouldStopForOwner(audiobookB, expectedGeneration = 21L, expectedOwnershipGeneration = genB))
        assertFalse(ReaderAudioService.releaseOwnershipIfOwner(audiobookB, genB))
        assertSame(epubA, ReaderAudioService.activeController)

        // Once A publishes duration, all transport actions go strictly to A.
        assertTrue(ReaderAudioService.applyRefreshIfAllowed(durationMs = 40_000L, owner = epubA, ownershipGen = genA))
        assertTrue(ReaderAudioService.dispatchSkipNext())
        assertTrue(ReaderAudioService.dispatchSkipPrev())
        assertTrue(ReaderAudioService.dispatchSeekToPosition(10_000L))
        assertEquals(listOf("retireB", "skipNextA"), events)
        assertEquals(0, bNext)
        assertEquals(0, bPrev)
        assertEquals(1, aNext)
        assertEquals(1, aPrev)
        assertEquals(listOf(0.25f), aSeeks)

        // Reverse handoff (B takes over from A without custom onRetire) stops A via controller.stop().
        val genB2 = ReaderAudioService.claimOwnership(
            controller = audiobookB,
            notificationTargetActivity = LocalAudiobookActivity::class.java,
            onSkipNext = { bNext++ },
            onSkipPrev = { bPrev++ },
            onSeekFraction = { bSeeks.add(it) },
        )
        assertFalse("A must be stopped when B takes over", epubA.isPlaying)
        assertEquals(1, epubA.stopCalls)
        assertFalse(ReaderAudioService.releaseOwnershipIfOwner(epubA, genA))
        assertSame(audiobookB, ReaderAudioService.activeController)
        assertEquals(LocalAudiobookActivity::class.java, ReaderAudioService.activeNotificationTargetActivity)
        assertTrue(genB2 > genA)
    }

    @Test
    fun sameControllerRebindDoesNotRetireItselfAndFencesPreviousOwnershipGeneration() {
        val controller = FakeController(initialPlaying = true, initialPaused = false, initialGen = 3L)
        val gen1 = ReaderAudioService.claimOwnership(
            controller = controller,
            notificationTargetActivity = ReaderActivity::class.java,
            onSkipNext = {},
            onSkipPrev = {},
            onSeekFraction = {},
        )
        val gen2 = ReaderAudioService.claimOwnership(
            controller = controller,
            notificationTargetActivity = ReaderActivity::class.java,
            onSkipNext = {},
            onSkipPrev = {},
            onSeekFraction = {},
        )

        assertEquals(0, controller.stopCalls)
        assertFalse(ReaderAudioService.isCurrentOwner(controller, gen1))
        assertFalse(ReaderAudioService.releaseOwnershipIfOwner(controller, gen1))
        assertTrue(ReaderAudioService.isCurrentOwner(controller, gen2))
        assertTrue(ReaderAudioService.releaseOwnershipIfOwner(controller, gen2))
        assertNull(ReaderAudioService.activeController)
        assertNull(ReaderAudioService.activeNotificationTargetActivity)
        assertNull(ReaderAudioService.onSkipNextAction)
        assertNull(ReaderAudioService.onSkipPrevAction)
        assertNull(ReaderAudioService.onSeekFractionAction)
    }
}
