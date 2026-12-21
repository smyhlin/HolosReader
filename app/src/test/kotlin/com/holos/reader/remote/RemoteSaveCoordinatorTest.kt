package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSaveCoordinatorTest {
    private enum class HoldPoint { POLL, DOWNLOAD, PRE_COMMIT }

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

    @Test
    fun r803_deletingBookInvalidatesSaveAtRenderDownloadAndPreReadyWithoutPublishingOrLeakingJob() {
        for (holdPoint in HoldPoint.entries) {
            val tempDir = Files.createTempDirectory("r803-${holdPoint.name.lowercase()}").toFile()
            try {
                val coordinator = RemoteSaveCoordinator()
                val observed = mutableListOf<RemoteSaveStatus?>()
                var terminalPresentations = 0
                coordinator.observe({ observed += it }) {
                    terminalPresentations++
                    true
                }

                val enteredHold = CountDownLatch(1)
                val releaseHold = CountDownLatch(1)
                val deletes = AtomicInteger(0)
                val bookId = "book-a"
                val origin = ReaderOrigin.parse("https://fixture.test:9443")
                val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Тестовий абзац."))
                val cache = ReaderChapterCache(tempDir, bookId, 0, origin, 1.0f, blocks)
                val fixture = R803Fixture(
                    holdOnPoll = holdPoint == HoldPoint.POLL,
                    holdOnWavDownload = holdPoint == HoldPoint.DOWNLOAD,
                    enteredHold = enteredHold,
                    releaseHold = releaseHold,
                    deletes = deletes,
                )
                val handle = requireNotNull(coordinator.start(bookId, 0, "Book A · Ch 1", "Connecting…", false))
                val workerResult = AtomicReference<Result<File>>()
                val worker = Thread {
                    val result = runCatching {
                        ReaderChapterRender(
                            api = fixture.client(),
                            sleepMs = {},
                            deferredReleaseLauncher = { it() },
                            deferredReleaseSleepMs = {},
                            stressify = { it },
                        ).render(
                            cache = cache,
                            cancel = handle.cancellation,
                            maySendText = { handle.canCommit { true } },
                            onCommit = { publishReady ->
                                if (holdPoint == HoldPoint.PRE_COMMIT) {
                                    enteredHold.countDown()
                                    releaseHold.await(5, TimeUnit.SECONDS)
                                }
                                handle.commitWith({ true }, publishReady)
                            },
                            progress = { _, _, _ -> },
                        )
                    }
                    workerResult.set(result)
                }
                worker.start()

                assertTrue("Timed out reaching $holdPoint", enteredHold.await(5, TimeUnit.SECONDS))
                var deletedFiles = 0
                coordinator.withBooksDeleted(listOf(bookId)) { markDeleted ->
                    markDeleted()
                    tempDir.listFiles { f -> f.name.startsWith("${bookId}_") }?.forEach {
                        if (it.delete()) deletedFiles++
                    }
                }
                releaseHold.countDown()
                worker.join(5_000L)
                assertFalse("Worker thread still running after $holdPoint delete", worker.isAlive)

                val result = requireNotNull(workerResult.get())
                assertTrue("Expected failure/cancellation for $holdPoint, got $result", result.isFailure)
                assertTrue(result.exceptionOrNull() is InterruptedIOException)

                val finished = requireNotNull(
                    coordinator.finishWorker(handle, result) { _, _ -> "Chapter audio saved on this device" },
                )
                assertTrue("Expected notification suppressed for $holdPoint", finished.suppressed)
                assertFalse(finished.presentedByUi)
                assertEquals("Unexpected terminal callback for $holdPoint", 0, terminalPresentations)
                assertNull("Expected cleared status after delete for $holdPoint", coordinator.status)
                assertNull(coordinator.activeHandle)
                assertEquals(0L, coordinator.completedRevision)
                assertNull("Expected no published cache for $holdPoint", cache.find())
                assertTrue(
                    "Expected no files left for $bookId after $holdPoint",
                    tempDir.listFiles { f -> f.name.startsWith("${bookId}_") }.orEmpty().isEmpty(),
                )
                assertTrue(
                    "Expected staging dirs removed after $holdPoint",
                    tempDir.listFiles { f -> f.name.startsWith(".reader-audio-") }.orEmpty().isEmpty(),
                )
                assertTrue("Expected server DELETE release after $holdPoint", deletes.get() >= 1)

                // A subsequent save can run immediately after deletion cleanup.
                val next = requireNotNull(coordinator.start("book-b", 0, "Book B · Ch 1", "Connecting…", false))
                assertNotEquals(handle.operationId, next.operationId)
                coordinator.finish(next.operationId, RemoteSaveTerminal.CANCELLED, "Cancelled")
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun r803_reverseOrderMultiBookDeleteOtherBookDeleteNoDeleteAndRollbackAndUserCancel() {
        val tempDir = Files.createTempDirectory("r803-matrix").toFile()
        try {
            val origin = ReaderOrigin.parse("https://fixture.test:9443")
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Тестовий абзац."))

            // 1. Reverse order: commit acquires per-book lock FIRST, delete waits and removes published files + suppresses notice.
            run {
                val coordinator = RemoteSaveCoordinator()
                var terminalCalls = 0
                coordinator.observe({}) { terminalCalls++; true }
                val cache = ReaderChapterCache(tempDir, "book-rev", 0, origin, 1.0f, blocks)
                val insidePublish = CountDownLatch(1)
                val allowPublishFinish = CountDownLatch(1)
                val deleteDone = CountDownLatch(1)
                val handle = requireNotNull(coordinator.start("book-rev", 0, "Rev", "Connecting…", false))
                val fixture = R803Fixture()
                val resultRef = AtomicReference<Result<File>>()
                val worker = Thread {
                    resultRef.set(
                        runCatching {
                            ReaderChapterRender(
                                api = fixture.client(),
                                sleepMs = {},
                                deferredReleaseLauncher = { it() },
                                deferredReleaseSleepMs = {},
                                stressify = { it },
                            ).render(
                                cache = cache,
                                cancel = handle.cancellation,
                                maySendText = { handle.canCommit { true } },
                                onCommit = { publishReady ->
                                    handle.commitWith({ true }) {
                                        insidePublish.countDown()
                                        allowPublishFinish.await(5, TimeUnit.SECONDS)
                                        publishReady()
                                    }
                                },
                                progress = { _, _, _ -> },
                            )
                        },
                    )
                }
                worker.start()
                assertTrue(insidePublish.await(5, TimeUnit.SECONDS))

                val deleter = Thread {
                    coordinator.withBooksDeleted(listOf("book-rev")) { markDeleted ->
                        markDeleted()
                        tempDir.listFiles { f -> f.name.startsWith("book-rev_") }?.forEach { it.delete() }
                    }
                    deleteDone.countDown()
                }
                deleter.start()
                // Delete must block while publish holds per-book lock.
                assertFalse(deleteDone.await(150, TimeUnit.MILLISECONDS))
                allowPublishFinish.countDown()
                worker.join(5_000L)
                assertTrue(deleteDone.await(5, TimeUnit.SECONDS))

                val result = requireNotNull(resultRef.get())
                assertTrue(result.isSuccess)
                assertTrue(tempDir.listFiles { f -> f.name.startsWith("book-rev_") }.orEmpty().isEmpty())
                val finished = requireNotNull(coordinator.finishWorker(handle, result) { _, _ -> "Saved" })
                assertTrue(finished.suppressed)
                assertEquals(0, terminalCalls)
                assertEquals(0L, coordinator.completedRevision)
                assertNull(coordinator.status)
            }

            // 2. Multi-book delete (B, A) while A is saving invalidates A without deadlock.
            run {
                val coordinator = RemoteSaveCoordinator()
                val handle = requireNotNull(coordinator.start("book-a", 0, "A", "Connecting…", false))
                coordinator.withBooksDeleted(listOf("book-b", "book-a")) { markDeleted -> markDeleted() }
                assertTrue(handle.deleted.get())
                assertTrue(handle.cancelled.get())
                assertFalse(handle.canCommit { true })
                assertNull(coordinator.status)
                val finished = requireNotNull(coordinator.finish(handle.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"))
                assertTrue(finished.suppressed)
                assertEquals(0L, coordinator.completedRevision)
            }

            // 3. Deleting only B leaves A's save untouched and able to succeed.
            run {
                val coordinator = RemoteSaveCoordinator()
                var terminal: RemoteSaveTerminal? = null
                coordinator.observe({}) { terminal = it.terminal; true }
                val handleA = requireNotNull(coordinator.start("book-a", 0, "A", "Connecting…", false))
                coordinator.withBooksDeleted(listOf("book-b")) { markDeleted -> markDeleted() }
                assertFalse(handleA.deleted.get())
                assertFalse(handleA.cancelled.get())
                assertTrue(handleA.commitWith({ true }) {})
                val finished = requireNotNull(coordinator.finish(handleA.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"))
                assertFalse(finished.suppressed)
                assertEquals(RemoteSaveTerminal.SUCCEEDED, terminal)
                assertEquals(1L, coordinator.completedRevision)
            }

            // 4. Leaving Library without deleting anything lets A succeed.
            run {
                val coordinator = RemoteSaveCoordinator()
                val observer: (RemoteSaveStatus?) -> Unit = {}
                coordinator.observe(observer) { true }
                val handleA = requireNotNull(coordinator.start("book-a", 0, "A", "Connecting…", false))
                coordinator.removeObserver(observer)
                assertTrue(handleA.commitWith({ true }) {})
                val finished = requireNotNull(coordinator.finish(handleA.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"))
                assertFalse(finished.suppressed)
                assertFalse(finished.presentedByUi)
                assertEquals(RemoteSaveTerminal.SUCCEEDED, finished.status.terminal)
                assertEquals(1L, coordinator.completedRevision)
            }

            // 5. Failed/rolled-back DB delete (throws before markDeleted) leaves A untouched.
            run {
                val coordinator = RemoteSaveCoordinator()
                val handleA = requireNotNull(coordinator.start("book-a", 0, "A", "Connecting…", false))
                assertThrows(IllegalStateException::class.java) {
                    coordinator.withBooksDeleted(listOf("book-a")) { _ ->
                        throw IllegalStateException("SQLite rollback")
                    }
                }
                assertFalse(handleA.deleted.get())
                assertFalse(handleA.cancelled.get())
                assertTrue(handleA.commitWith({ true }) {})
                val finished = requireNotNull(coordinator.finish(handleA.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"))
                assertFalse(finished.suppressed)
                assertEquals(RemoteSaveTerminal.SUCCEEDED, finished.status.terminal)
            }

            // 6. Re-importing same bookId after deletion captures the new epoch and commits cleanly.
            run {
                val coordinator = RemoteSaveCoordinator()
                val oldHandle = requireNotNull(coordinator.start("same-id", 0, "Old", "Connecting…", false))
                coordinator.withBooksDeleted(listOf("same-id")) { markDeleted -> markDeleted() }
                assertFalse(oldHandle.canCommit { true })
                assertNotNull(coordinator.finish(oldHandle.operationId, RemoteSaveTerminal.CANCELLED, "Cancelled"))

                val reimportedHandle = requireNotNull(coordinator.start("same-id", 0, "Reimported", "Connecting…", false))
                assertTrue(reimportedHandle.commitWith({ true }) {})
                val finished = requireNotNull(coordinator.finish(reimportedHandle.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"))
                assertFalse(finished.suppressed)
                assertEquals(RemoteSaveTerminal.SUCCEEDED, finished.status.terminal)
            }

            // 7. Explicit user cancellation releases Server job, removes staging, and allows a subsequent save.
            run {
                val coordinator = RemoteSaveCoordinator()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val deletes = AtomicInteger(0)
                val cache = ReaderChapterCache(tempDir, "book-cancel", 0, origin, 1.0f, blocks)
                val fixture = R803Fixture(holdOnPoll = true, enteredHold = entered, releaseHold = release, deletes = deletes)
                val handle = requireNotNull(coordinator.start("book-cancel", 0, "Cancel", "Connecting…", false))
                val resultRef = AtomicReference<Result<File>>()
                val worker = Thread {
                    resultRef.set(
                        runCatching {
                            ReaderChapterRender(
                                api = fixture.client(),
                                sleepMs = {},
                                deferredReleaseLauncher = { it() },
                                deferredReleaseSleepMs = {},
                                stressify = { it },
                            ).render(cache, handle.cancellation, { true }) { _, _, _ -> }
                        },
                    )
                }
                worker.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertNotNull(coordinator.cancelActive(handle.operationId, "Stopping…"))
                release.countDown()
                worker.interrupt()
                worker.join(5_000L)
                assertFalse(worker.isAlive)
                assertTrue(deletes.get() >= 1)
                assertTrue(tempDir.listFiles { f -> f.name.startsWith(".reader-audio-") }.orEmpty().isEmpty())
                val finished = requireNotNull(coordinator.finishWorker(handle, requireNotNull(resultRef.get())) { _, _ -> "Save cancelled" })
                assertFalse(finished.suppressed)
                assertEquals(RemoteSaveTerminal.CANCELLED, finished.status.terminal)
                assertNotNull(coordinator.start("book-next", 0, "Next", "Connecting…", false))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private class R803Fixture(
        private val holdOnPoll: Boolean = false,
        private val holdOnWavDownload: Boolean = false,
        private val enteredHold: CountDownLatch = CountDownLatch(1),
        private val releaseHold: CountDownLatch = CountDownLatch(0),
        private val deletes: AtomicInteger = AtomicInteger(0),
    ) {
        private val origin = ReaderOrigin.parse("https://fixture.test:9443")
        private var lastJobId = ""
        private var requestHash = ""
        private val modeField = ""","textModes":["$READER_PREPARED_TEXT_MODE"]"""
        private val descriptor = """{"voice":"fixture","recipe":"fixture-recipe","backend":"cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le"}"""
        private val offlineDescriptor = """${descriptor.dropLast(1)},"cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16$modeField}"""
        private val capabilities = """{"apiVersion":1,"maxTextCodePoints":2000,"live":${descriptor.dropLast(1)}$modeField},"offline":$offlineDescriptor}"""

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()

        private fun artifactBytes(artifact: ReaderChapterArtifact): ByteArray = when (artifact) {
            ReaderChapterArtifact.WAV -> {
                val pcmBytes = (24000L * 260L / 1000L + 2L) * 2L
                ByteBuffer.allocate(44 + pcmBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray())
                    putInt(36 + pcmBytes.toInt())
                    put("WAVEfmt ".toByteArray())
                    putInt(16)
                    putShort(1)
                    putShort(1)
                    putInt(24000)
                    putInt(48000)
                    putShort(2)
                    putShort(16)
                    put("data".toByteArray())
                    putInt(pcmBytes.toInt())
                }.array()
            }
            ReaderChapterArtifact.INDEX -> "0\t0\t2\n".toByteArray(Charsets.UTF_8)
            ReaderChapterArtifact.READY -> {
                val pcmBytes = (24000L * 260L / 1000L + 2L) * 2L
                "version=2\nsampleRate=24000\ndataBytes=$pcmBytes\nblockCount=1\n".toByteArray(Charsets.UTF_8)
            }
        }

        fun client() = ReaderApiV1(origin, "fixture-token", connect = { uri -> open(uri) })

        private fun open(uri: URI): HttpsURLConnection {
            val sent = ByteArrayOutputStream()
            return object : HttpsURLConnection(uri.toURL()) {
                private var response = ByteArray(0)
                private var mediaType = "application/json"
                private var expectedLength: Long? = null
                private var digest: String? = null
                private var cachedCode: Int? = null

                override fun getOutputStream() = sent
                override fun getResponseCode(): Int = cachedCode ?: computeCode().also { cachedCode = it }
                private fun computeCode(): Int {
                    val path = uri.path
                    if (requestMethod == "DELETE") {
                        deletes.incrementAndGet()
                        response = "{}".toByteArray()
                        return 202
                    }
                    if (path == "/v1/capabilities") {
                        response = capabilities.toByteArray()
                        return 200
                    }
                    if (requestMethod == "PUT") {
                        val body = sent.toByteArray()
                        lastJobId = path.substringAfterLast('/')
                        requestHash = sha256(body)
                        response = """{"id":"$lastJobId","recipe":"fixture-recipe","requestSha256":"$requestHash","textMode":"$READER_PREPARED_TEXT_MODE"}""".toByteArray()
                        return 202
                    }
                    if (!path.contains("/chapters/")) {
                        if (holdOnPoll) {
                            enteredHold.countDown()
                            releaseHold.await(5, TimeUnit.SECONDS)
                        }
                        response = """{"state":"ready","completedBlocks":1,"totalBlocks":1,"speed":1.0,"recipe":"fixture-recipe","requestSha256":"$requestHash","textMode":"$READER_PREPARED_TEXT_MODE","chapters":[{"id":0,"ready":true}]}""".toByteArray()
                        return 200
                    }
                    val requestedName = path.substringAfterLast('/')
                    if (holdOnWavDownload && requestedName == ReaderChapterArtifact.WAV.nameOnServer) {
                        enteredHold.countDown()
                        releaseHold.await(5, TimeUnit.SECONDS)
                    }
                    val artifact = ReaderChapterArtifact.entries.single { it.nameOnServer == requestedName }
                    val bytes = artifactBytes(artifact)
                    expectedLength = bytes.size.toLong()
                    digest = sha256(bytes)
                    response = bytes
                    mediaType = "application/octet-stream"
                    return 200
                }
                override fun getInputStream(): InputStream = ByteArrayInputStream(response)
                override fun getErrorStream(): InputStream? = null
                override fun getHeaderField(name: String?): String? = when (name?.lowercase()) {
                    "content-type" -> mediaType
                    "content-length" -> expectedLength?.toString()
                    "x-holos-content-sha256" -> digest
                    else -> null
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate>? = null
            }
        }
    }

    @Test
    fun markResultPresentedNotifiesObserversSoSheetRestoresPriorDownload_R690() {
        val coordinator = RemoteSaveCoordinator()
        val seen = mutableListOf<RemoteSaveStatus?>()
        coordinator.observe(listener = { seen.add(it) }, onTerminal = { false })
        val handle = coordinator.start("book-1", 0, "Ch 1", "Connecting", emotion = false)!!
        coordinator.finish(handle.operationId, RemoteSaveTerminal.FAILED, "Network error")
        assertEquals(false, seen.last()?.resultPresented)
        coordinator.markResultPresented(handle.operationId)
        assertEquals(true, seen.last()?.resultPresented)
    }
}
