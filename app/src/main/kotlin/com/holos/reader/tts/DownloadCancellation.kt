package com.holos.reader.tts

import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Linearizes user cancellation against publication without making the UI wait for file I/O.
 *
 * Completed files remain available when later bundle work is cancelled. A publication that
 * has already claimed its phase wins that instant; cancel() returns false and must not be
 * presented as an accepted cancellation. Final activation closes the request permanently.
 */
class DownloadCancellation {
    private enum class Phase { ACTIVE, PUBLISHING, COMPLETING, COMPLETED, FINISHED, CANCELLED }
    private val phase = AtomicReference(Phase.ACTIVE)
    val token = AtomicBoolean(false)
    internal val completed: Boolean get() = phase.get() == Phase.COMPLETED

    fun cancel(): Boolean {
        if (!phase.compareAndSet(Phase.ACTIVE, Phase.CANCELLED)) return false
        token.set(true)
        return true
    }

    internal fun <T> publish(block: () -> T): T {
        begin(Phase.PUBLISHING)
        try {
            return block()
        } finally {
            phase.compareAndSet(Phase.PUBLISHING, Phase.ACTIVE)
        }
    }

    internal fun <T> complete(block: () -> T): T {
        begin(Phase.COMPLETING)
        try {
            return block().also { phase.set(Phase.COMPLETED) }
        } catch (error: Throwable) {
            phase.set(Phase.FINISHED)
            throw error
        }
    }

    /** Also closes failed work before its terminal status reaches Android's main queue. */
    internal fun finish() {
        phase.compareAndSet(Phase.ACTIVE, Phase.FINISHED)
    }

    private fun begin(next: Phase) {
        if (token.get() || Thread.currentThread().isInterrupted ||
            !phase.compareAndSet(Phase.ACTIVE, next)
        ) throw InterruptedIOException("Download request is no longer active")
    }
}
