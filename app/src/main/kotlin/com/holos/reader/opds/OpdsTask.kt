package com.holos.reader.opds

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException

/** Delivers every completed operation, including failures raised during parser initialization. */
internal class OpdsTask<T>(
    action: () -> T,
    settled: () -> Unit = {},
    private val completed: (Result<T>) -> Unit,
) : FutureTask<T>(Callable {
    try {
        action()
    } finally {
        // A cancelled Future can finish before its worker. Observe the actual end of the
        // action separately, including an import that commits before cancellation/cleanup fails.
        settled()
    }
}) {
    override fun done() {
        // Cancellation already returns the dialog to its previous page. It is not an error page.
        if (isCancelled) return
        val result = try {
            // FutureTask calls done only after entering a terminal state, so get cannot block.
            Result.success(get())
        } catch (_: CancellationException) {
            return
        } catch (error: ExecutionException) {
            Result.failure(error.cause ?: error)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            Result.failure(error)
        }
        completed(result)
    }

    fun reject(error: RejectedExecutionException) {
        setException(error)
    }
}
