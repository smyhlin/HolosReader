package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import java.io.File
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSaveCoordinatorTest {

    @Test
    fun cancelActiveIsScopedToOperationIdAndIgnoresStaleIds() {
        val coordinator = RemoteSaveCoordinator()
        val first = requireNotNull(
            coordinator.start("book-1", 0, "Book · Ch 1", "Connecting…", emotion = false),
        )
        assertNull(coordinator.start("book-1", 1, "Book · Ch 2", "Connecting…", emotion = false))

        assertNull(coordinator.cancelActive("wrong-op-id", "Stopping…"))
        assertFalse(first.cancelled.get())
        assertTrue(coordinator.status?.running == true)
        assertFalse(coordinator.status?.cancelling == true)

        val cancelled = coordinator.cancelActive(first.operationId, "Stopping…")
        assertEquals(first, cancelled)
        assertTrue(first.cancelled.get())
        assertTrue(first.cancelledByUser.get())
        assertTrue(coordinator.status?.cancelling == true)
        assertEquals(RemoteSavePhase.CANCELLING, coordinator.status?.phase)

        // Duplicate cancel for the same operation is a no-op.
        assertNull(coordinator.cancelActive(first.operationId, "Stopping…"))

        val finished = requireNotNull(
            coordinator.finish(first.operationId, RemoteSaveTerminal.CANCELLED, "Save cancelled"),
        )
        assertEquals(RemoteSaveTerminal.CANCELLED, finished.status.terminal)
        assertEquals(0L, coordinator.completedRevision)

        // Next operation gets a distinct ID; stale notification Stop for the first cannot cancel it.
        val second = requireNotNull(
            coordinator.start("book-1", 1, "Book · Ch 2", "Connecting…", emotion = false),
        )
        assertNotEquals(first.operationId, second.operationId)
        assertNull(coordinator.cancelActive(first.operationId, "Stopping…"))
        assertFalse(second.cancelled.get())
        assertTrue(coordinator.status?.running == true)
    }

    @Test
    fun cancellationRevocationAndTimeoutBlockCommitBeforePublish() {
        val tempDir = Files.createTempDirectory("remote-save-commit-test").toFile()
        try {
            val origin = ReaderOrigin.parse("https://fixture.test:9443")
            val voice = ReaderVoice("fixture", "fixture-recipe", "cpu", 24000, true)
            val offline = ReaderOfflineVoice(voice, 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
            val caps = ReaderCapabilities(2000, voice, offline)
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац."))
            val cache = ReaderChapterCache(tempDir, "book-commit", 0, origin, 1.0f, blocks)
            val job = ReaderChapterJob(0, cache.spoken, 1.0f, caps, offline) { it }

            fun stageValidArtifacts(): File {
                val stage = cache.stage()
                val speechSamples = 4800L
                val pauseSamples = 24000L * 260L / 1000L
                val totalSamples = speechSamples + pauseSamples
                val pcmBytes = (totalSamples * 2L).toInt()
                val wav = ByteBuffer.allocate(44 + pcmBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray())
                    putInt(36 + pcmBytes)
                    put("WAVEfmt ".toByteArray())
                    putInt(16)
                    putShort(1)
                    putShort(1)
                    putInt(24000)
                    putInt(24000 * 2)
                    putShort(2)
                    putShort(16)
                    put("data".toByteArray())
                    putInt(pcmBytes)
                }.array()
                val idx = "0\t0\t$speechSamples\n".toByteArray(Charsets.UTF_8)
                val ready = "version=2\nsampleRate=24000\ndataBytes=$pcmBytes\nblockCount=1\n".toByteArray(Charsets.UTF_8)
                File(stage, ReaderChapterArtifact.WAV.nameOnServer).writeBytes(wav)
                File(stage, ReaderChapterArtifact.INDEX.nameOnServer).writeBytes(idx)
                File(stage, ReaderChapterArtifact.READY.nameOnServer).writeBytes(ready)
                return stage
            }

            // 1. Consent revocation right before commit blocks publish.
            val coordinator = RemoteSaveCoordinator()
            val handle1 = requireNotNull(coordinator.start("book-commit", 0, "Title", "Connecting…", false))
            var consentAllowed = true
            assertTrue(handle1.canCommit { consentAllowed })
            consentAllowed = false
            assertFalse(handle1.canCommit { consentAllowed })
            val stage1 = stageValidArtifacts()
            try {
                val ex = assertThrows(ReaderSaveException::class.java) {
                    cache.publish(File(stage1, ReaderChapterArtifact.WAV.nameOnServer), job) {
                        handle1.cancellation.check()
                        if (!handle1.canCommit { consentAllowed }) {
                            throw ReaderSaveException(ReaderSaveStage.PUBLISH, ReaderSaveProblem.CONSENT)
                        }
                    }
                }
                assertEquals(ReaderSaveStage.PUBLISH, ex.stage)
                assertEquals(ReaderSaveProblem.CONSENT, ex.problem)
                assertNull(cache.find())
            } finally {
                stage1.deleteRecursively()
                coordinator.finish(handle1.operationId, RemoteSaveTerminal.FAILED, "Consent revoked", null)
            }

            // 2. User cancellation right before commit blocks publish.
            val handle2 = requireNotNull(coordinator.start("book-commit", 0, "Title", "Connecting…", false))
            assertNotNull(coordinator.cancelActive(handle2.operationId, "Stopping…"))
            assertFalse(handle2.canCommit { true })
            val stage2 = stageValidArtifacts()
            try {
                assertThrows(InterruptedIOException::class.java) {
                    cache.publish(File(stage2, ReaderChapterArtifact.WAV.nameOnServer), job) {
                        handle2.cancellation.check()
                        if (!handle2.canCommit { true }) {
                            throw ReaderSaveException(ReaderSaveStage.PUBLISH, ReaderSaveProblem.CONSENT)
                        }
                    }
                }
                assertNull(cache.find())
            } finally {
                stage2.deleteRecursively()
                coordinator.finish(handle2.operationId, RemoteSaveTerminal.CANCELLED, "Save cancelled")
            }

            // 3. API 35 timeout right before commit blocks publish.
            val handle3 = requireNotNull(coordinator.start("book-commit", 0, "Title", "Connecting…", false))
            assertNotNull(coordinator.timeoutActive(handle3.operationId, "Timed out"))
            assertFalse(handle3.canCommit { true })
            val stage3 = stageValidArtifacts()
            try {
                assertThrows(InterruptedIOException::class.java) {
                    cache.publish(File(stage3, ReaderChapterArtifact.WAV.nameOnServer), job) {
                        handle3.cancellation.check()
                    }
                }
                assertNull(cache.find())
            } finally {
                stage3.deleteRecursively()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stateRestorationReplaysLiveProgressAndTerminalOutcomeAcrossActivityRecreation() {
        val coordinator = RemoteSaveCoordinator()
        val firstActivitySeen = mutableListOf<RemoteSaveStatus?>()
        val firstObserver: (RemoteSaveStatus?) -> Unit = { firstActivitySeen += it }
        coordinator.observe(firstObserver) { true }

        val handle = requireNotNull(
            coordinator.start("book-restore", 3, "Dune · Ch 4", "Connecting…", emotion = false),
        )
        coordinator.updateProgress(handle.operationId, RemoteSavePhase.RENDERING, 4, 10, "Server rendering (4/10)…")

        // Simulate Activity destruction (onDestroy unregisters observer; service keeps running).
        coordinator.removeObserver(firstObserver)
        coordinator.updateProgress(handle.operationId, RemoteSavePhase.DOWNLOADING, 1, 3, "Downloading audio (1/3)…")

        // Simulate recreated Activity (onCreate registers a new observer) while still running.
        val recreatedSeen = mutableListOf<RemoteSaveStatus?>()
        val recreatedObserver: (RemoteSaveStatus?) -> Unit = { recreatedSeen += it }
        coordinator.observe(recreatedObserver) { true }

        val restored = requireNotNull(recreatedSeen.last())
        assertEquals(handle.operationId, restored.operationId)
        assertEquals("book-restore", restored.bookId)
        assertEquals(3, restored.chapterIndex)
        assertTrue(restored.running)
        assertEquals(RemoteSavePhase.DOWNLOADING, restored.phase)
        assertEquals(1, restored.done)
        assertEquals(3, restored.total)
        assertEquals(33, restored.percent)
        assertEquals("Downloading audio (1/3)…", restored.message)

        // Detach again, finish in background, and verify terminal outcome replays on next Activity creation.
        coordinator.removeObserver(recreatedObserver)
        val backgroundFailure = ReaderSaveException(ReaderSaveStage.POLL, ReaderSaveProblem.TIMED_OUT)
        val finished = requireNotNull(
            coordinator.finish(handle.operationId, RemoteSaveTerminal.FAILED, "Server timed out", backgroundFailure),
        )
        assertFalse(finished.presentedByUi)
        assertFalse(finished.status.resultPresented)

        var thirdActivityStatus: RemoteSaveStatus? = null
        coordinator.observe({ thirdActivityStatus = it }) { true }
        val restoredFailure = requireNotNull(thirdActivityStatus)
        assertFalse(restoredFailure.running)
        assertEquals(RemoteSaveTerminal.FAILED, restoredFailure.terminal)
        assertEquals("Server timed out", restoredFailure.message)
        assertFalse(restoredFailure.resultPresented)

        coordinator.markResultPresented(handle.operationId)
        var fourthActivityStatus: RemoteSaveStatus? = null
        coordinator.observe({ fourthActivityStatus = it }) { true }
        assertTrue(requireNotNull(fourthActivityStatus).resultPresented)
    }

    @Test
    fun api35TimeoutCancelsGracefullyTransitionsToTimedOutAndPreventsDoubleFinish() {
        val coordinator = RemoteSaveCoordinator()
        val observed = mutableListOf<RemoteSaveStatus?>()
        var terminalPresentations = 0
        coordinator.observe({ observed += it }) {
            terminalPresentations++
            true
        }

        val handle = requireNotNull(
            coordinator.start("book-timeout", 2, "Book · Ch 3", "Connecting…", emotion = true),
        )
        coordinator.updateProgress(handle.operationId, RemoteSavePhase.RENDERING, 2, 8, "Server rendering (2/8)…")

        val timedOut = requireNotNull(
            coordinator.timeoutActive(handle.operationId, "Background save timed out. Try again."),
        )
        assertTrue(handle.timedOut.get())
        assertTrue(handle.cancelled.get())
        assertTrue(handle.terminated.get())
        assertNull(coordinator.activeHandle)
        assertEquals(RemoteSaveTerminal.TIMED_OUT, timedOut.status.terminal)
        assertEquals(ReaderSaveProblem.TIMED_OUT, timedOut.status.failure?.problem)
        assertTrue(timedOut.presentedByUi)
        assertEquals(1, terminalPresentations)
        assertEquals(0L, coordinator.completedRevision)

        // Worker thread unwinding after interrupt must not overwrite TIMED_OUT or double-notify.
        assertNull(coordinator.finish(handle.operationId, RemoteSaveTerminal.CANCELLED, "Save cancelled"))
        assertNull(coordinator.finish(handle.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"))
        assertEquals(RemoteSaveTerminal.TIMED_OUT, coordinator.status?.terminal)
        assertEquals(1, terminalPresentations)
        assertEquals(0L, coordinator.completedRevision)

        // A new remote save can start cleanly after timeout cleanup.
        val next = coordinator.start("book-timeout", 2, "Book · Ch 3", "Connecting…", emotion = false)
        assertNotNull(next)
        assertNotEquals(handle.operationId, next?.operationId)
    }

    @Test
    fun r592_presentedTerminalFailureOrCancelDoesNotHideCurrentCacheAvailability() {
        val coordinator = RemoteSaveCoordinator()
        val handle = requireNotNull(
            coordinator.start("book-1", 4, "Book · Ch 5", "Connecting…", emotion = false),
        )
        // Running save overlays any visible chapter.
        assertTrue(
            com.holos.reader.ui.shouldOverlayRemoteSaveStatus(
                status = requireNotNull(coordinator.status),
                visibleBookId = "book-1",
                visibleChapterIndex = 4,
                lastHandledCompletedRevision = -1L,
                completedRevision = coordinator.completedRevision,
            ),
        )

        // Unpresented failure overlays matching chapter once so the user sees the outcome.
        val failed = requireNotNull(
            coordinator.finish(handle.operationId, RemoteSaveTerminal.FAILED, "Network error"),
        ).status
        assertFalse(failed.resultPresented)
        assertTrue(
            com.holos.reader.ui.shouldOverlayRemoteSaveStatus(
                status = failed,
                visibleBookId = "book-1",
                visibleChapterIndex = 4,
                lastHandledCompletedRevision = -1L,
                completedRevision = coordinator.completedRevision,
            ),
        )

        // Once presented, the retained terminal failure must NOT overlay or hide valid Ready/local/prior cache.
        coordinator.markResultPresented(handle.operationId)
        val presented = requireNotNull(coordinator.status)
        assertTrue(presented.resultPresented)
        assertFalse(
            com.holos.reader.ui.shouldOverlayRemoteSaveStatus(
                status = presented,
                visibleBookId = "book-1",
                visibleChapterIndex = 4,
                lastHandledCompletedRevision = -1L,
                completedRevision = coordinator.completedRevision,
            ),
        )

        // Cancelled and timed-out results follow the exact same one-time presentation rule.
        val h2 = requireNotNull(coordinator.start("book-1", 4, "Book · Ch 5", "Connecting…", emotion = false))
        coordinator.cancelActive(h2.operationId, "Stopping…")
        val cancelled = requireNotNull(coordinator.finish(h2.operationId, RemoteSaveTerminal.CANCELLED, "Cancelled")).status
        assertTrue(
            com.holos.reader.ui.shouldOverlayRemoteSaveStatus(
                cancelled, "book-1", 4, -1L, coordinator.completedRevision,
            ),
        )
        coordinator.markResultPresented(h2.operationId)
        val cancelledPresented = requireNotNull(coordinator.status)
        assertFalse(
            com.holos.reader.ui.shouldOverlayRemoteSaveStatus(
                cancelledPresented, "book-1", 4, -1L, coordinator.completedRevision,
            ),
        )
    }

    @Test
    fun r598_newIntentSwitchesBookOverAnotherReaderAndDropsStaleBookSavedState() {
        // Tapping Book A's Remote Save notification while Book B is open switches to Book A.
        assertEquals(
            com.holos.reader.ui.NewIntentBookAction.SWITCH_BOOK,
            com.holos.reader.ui.resolveReaderNewIntentAction(
                currentBookId = "book-b",
                incomingBookId = "book-a",
            ),
        )
        // Tapping Book A's notification while Book A is already open keeps the current session.
        assertEquals(
            com.holos.reader.ui.NewIntentBookAction.KEEP_CURRENT,
            com.holos.reader.ui.resolveReaderNewIntentAction(
                currentBookId = "book-a",
                incomingBookId = "book-a",
            ),
        )
        // Blank or missing EXTRA_BOOK_ID keeps the current session.
        assertEquals(
            com.holos.reader.ui.NewIntentBookAction.KEEP_CURRENT,
            com.holos.reader.ui.resolveReaderNewIntentAction(
                currentBookId = "book-b",
                incomingBookId = "   ",
            ),
        )
        assertEquals(
            com.holos.reader.ui.NewIntentBookAction.KEEP_CURRENT,
            com.holos.reader.ui.resolveReaderNewIntentAction(
                currentBookId = "book-b",
                incomingBookId = null,
            ),
        )

        // When recreate() switches from Book B to Book A, Book B's saved chapter/block/nav state is NOT restored onto Book A.
        assertFalse(
            com.holos.reader.ui.shouldRestoreSavedReaderState(
                hasSavedState = true,
                savedBookId = "book-b",
                loadedBookId = "book-a",
            ),
        )
        // Same-book recreation (e.g. configuration change) still restores saved state.
        assertTrue(
            com.holos.reader.ui.shouldRestoreSavedReaderState(
                hasSavedState = true,
                savedBookId = "book-a",
                loadedBookId = "book-a",
            ),
        )
        // Cold launch (no savedInstanceState) never restores.
        assertFalse(
            com.holos.reader.ui.shouldRestoreSavedReaderState(
                hasSavedState = false,
                savedBookId = null,
                loadedBookId = "book-a",
            ),
        )
    }
}
