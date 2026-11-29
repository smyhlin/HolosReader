package com.holos.reader.opds

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsTaskTest {
    @Test
    fun parserInitializationAndUnexpectedErrorsDeliverTheOriginalFailureOnce() {
        val failures = listOf(
            ExceptionInInitializerError(IllegalArgumentException("Parser initialization")),
            NoClassDefFoundError("Parser remains uninitialized"),
            AssertionError("Unexpected parser failure"),
            IOException("Read failed"),
        )
        for (failure in failures) {
            var calls = 0
            var observed: Throwable? = null
            val task = OpdsTask<String>({ throw failure }) { result ->
                calls++
                observed = result.exceptionOrNull()
            }
            task.run()
            task.run()
            assertTrue(task.isDone)
            assertSame(failure, observed)
            assertEquals(1, calls)
        }
    }

    @Test
    fun successfulAndRejectedOperationsBothDeliverTerminalResults() {
        var value: String? = null
        val success = OpdsTask({ "loaded" }) { value = it.getOrThrow() }
        success.run()
        assertEquals("loaded", value)
        val rejected = RejectedExecutionException("Worker is unavailable")
        var failure: Throwable? = null
        val task = OpdsTask({ error("A rejected operation must not start") }) { failure = it.exceptionOrNull() }
        task.reject(rejected)
        task.run()
        assertSame(rejected, failure)
        assertTrue(task.isDone)
    }

    @Test
    fun cancelledImportSettlesAfterItsWorkerAndDoesNotReopenTheDialog() {
        val worker = Executors.newSingleThreadExecutor()
        val committed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val completionCalls = AtomicInteger()
        val committedValue = AtomicReference<String?>()
        val task = OpdsTask(
            action = {
                committedValue.set("book")
                committed.countDown()
                // Model the final cleanup after a successful atomic commit. Interrupting a
                // Future cannot roll back that commit or make its cleanup end sooner.
                var interrupted = false
                while (true) {
                    try {
                        check(release.await(5, TimeUnit.SECONDS))
                        break
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
                "book"
            },
            settled = { settled.countDown() },
        ) { completionCalls.incrementAndGet() }
        try {
            worker.execute(task)
            assertTrue(committed.await(5, TimeUnit.SECONDS))
            assertTrue(task.cancel(true))
            assertEquals("book", committedValue.get())
            assertEquals(1L, settled.count)
            assertEquals(0, completionCalls.get())
            release.countDown()
            assertTrue(settled.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(0, completionCalls.get())
    }

    @Test
    fun cleanupFailureStillSettlesAnAlreadyCommittedImport() {
        var committed = false
        var refreshed = false
        val cleanupError = IOException("Response close failed")
        var failure: Throwable? = null
        val task = OpdsTask<String>(
            action = { committed = true; throw cleanupError },
            settled = { refreshed = committed },
        ) { failure = it.exceptionOrNull() }
        task.run()
        assertTrue(refreshed)
        assertSame(cleanupError, failure)
        assertFalse(task.isCancelled)
    }
}
