package com.holos.reader.tts

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadCancellationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun acceptedCancellationPreventsFilePublicationAndActivation() {
        val cancellation = DownloadCancellation()
        val installed = temporary.newFile("model").apply { writeText("installed model") }
        assertTrue(cancellation.cancel())
        assertThrows(InterruptedIOException::class.java) {
            cancellation.publish { installed.writeText("replacement") }
        }
        assertThrows(InterruptedIOException::class.java) {
            cancellation.complete { error("Cancelled request must not enable add-ons") }
        }
        assertEquals("installed model", installed.readText())
    }

    @Test(timeout = 5000)
    fun publicationAlreadyInProgressWinsWithoutBlockingTheCancellingCaller() {
        val cancellation = DownloadCancellation()
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val file = temporary.newFile("publication").apply { writeText("old") }
        val worker = Thread {
            try {
                cancellation.publish {
                    publishing.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    file.writeText("new")
                }
            } catch (error: Throwable) { failure.set(error) }
        }
        worker.start()
        try {
            assertTrue(publishing.await(2, TimeUnit.SECONDS))
            // The I/O is deliberately held; cancellation must report that publication won.
            assertFalse(cancellation.cancel())
            assertFalse(cancellation.token.get())
        } finally {
            release.countDown()
            worker.join(2000)
        }
        assertEquals(null, failure.get())
        assertEquals("new", file.readText())
        assertTrue("Later bundle work remains cancellable", cancellation.cancel())
    }

    @Test
    fun cancellationKeepsEarlierCompletedFilesAndStopsLaterBundleFiles() {
        val cancellation = DownloadCancellation()
        val completed = File(temporary.root, "completed")
        val pending = File(temporary.root, "pending")
        cancellation.publish { completed.writeText("verified") }
        assertTrue(cancellation.cancel())
        assertThrows(InterruptedIOException::class.java) { cancellation.publish { pending.writeText("new") } }
        assertEquals("verified", completed.readText())
        assertFalse(pending.exists())
    }

    @Test(timeout = 5000)
    fun finalActivationAndCompletedRequestsCannotBeRelabelledCancelled() {
        val cancellation = DownloadCancellation()
        val activating = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                cancellation.complete {
                    activating.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
            } catch (error: Throwable) { failure.set(error) }
        }
        worker.start()
        try {
            assertTrue(activating.await(2, TimeUnit.SECONDS))
            assertFalse(cancellation.cancel())
        } finally {
            release.countDown()
            worker.join(2000)
        }
        assertEquals(null, failure.get())
        assertFalse(cancellation.cancel())
        assertFalse(cancellation.token.get())
    }

    @Test
    fun completedActivationRemainsCompletedIfServiceShutdownArrivesBeforeItsUiCallback() {
        val cancellation = DownloadCancellation()
        cancellation.complete { }
        // Lifecycle shutdown may force the raw stop flag while the main result is queued.
        VerifiedHttpDownloader.cancel(cancellation.token)
        cancellation.finish()
        assertTrue(cancellation.completed)
        assertFalse(cancellation.cancel())
    }

    @Test
    fun finishedFailureCannotBeOverwrittenByAQueuedCancelTap() {
        val cancellation = DownloadCancellation()
        cancellation.finish()
        assertFalse(cancellation.cancel())
        assertFalse(cancellation.token.get())
    }

    @Test
    fun verificationHashStopsAtTheNextChunkAfterCancellation() {
        val cancellation = DownloadCancellation()
        var reads = 0
        val input = object : ByteArrayInputStream(ByteArray(256 * 1024) { 7 }) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                reads++
                return super.read(bytes, offset, length).also { cancellation.cancel() }
            }
        }
        assertThrows(InterruptedIOException::class.java) {
            VerifiedHttpDownloader.sha256Hex(input, cancellation.token)
        }
        assertEquals(1, reads)
    }

    @Test
    fun cancelledVerificationCannotWriteEvenAPrecomputedManifestRecord() {
        val cancellation = DownloadCancellation()
        val file = temporary.newFile("verified.onnx").apply { writeBytes(ByteArray(64) { 8 }) }
        assertTrue(cancellation.cancel())
        assertThrows(InterruptedIOException::class.java) {
            ModelIntegrityChecker.recordVerifiedFile(
                temporary.root, file.name, file, "https://example.test/model",
                precomputedSha256 = "a".repeat(64), publication = cancellation,
            )
        }
        assertFalse(ModelIntegrityChecker.manifestFile(temporary.root).exists())
        assertEquals(64L, file.length())
    }
}
