package com.holos.reader.tts

import com.holos.tts.FlashSrOnnx
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded-queue single-worker pipeline feeding [FlashSrPcmStream] for live Holos playback.
 *
 * Preserves exact chunk ordering, utterance finish/flush semantics, 8 ms window joins,
 * passthrough ordering (pauses / Supertonic segments), and block boundaries while overlapping
 * Holos decoding with FlashSR inference.
 */
internal class PipelinedFlashSrStream(
    private val inputRate: Int,
    private val isCancelled: () -> Boolean,
    private val enhanceWithDry: (FloatArray, FloatArray) -> FloatArray,
    private val onOutput: (FloatArray, Boolean) -> Unit,
    private val onPassthrough: (FloatArray) -> Unit = { onOutput(it, false) },
    private val onBlockBegin: (Int, Long) -> Unit = { _, _ -> },
    private val onBlockBoundary: (Int, Long) -> Unit = { _, _ -> },
    private val onWorkerEnter: () -> Unit = {},
    private val onWorkerExit: () -> Unit = {},
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
    private val pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS,
    private val workerName: String = "HolosFlashSrWorker",
) : AutoCloseable {

    private sealed interface Item {
        class BeginBlock(val blockIndex: Int, val startedAtMs: Long) : Item
        class Push(val samples: FloatArray, val sampleRate: Int) : Item
        data object EndUtterance : Item
        class Passthrough(val samples: FloatArray) : Item
        class BlockBoundary(val blockIndex: Int, val startedAtMs: Long) : Item
        data object Finish : Item
    }

    private val queue = ArrayBlockingQueue<Item>(queueCapacity)
    private val lifecycleLock = Any()
    private var workerThread: Thread? = null
    private val abortFlag = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val finishRequested = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val terminalError = AtomicReference<Throwable?>(null)
    private val workerDoneLatch = CountDownLatch(1)

    init {
        require(queueCapacity >= 1) { "queueCapacity must be >= 1" }
        require(FlashSrOnnx.OUTPUT_RATE % inputRate == 0) { "Unsupported inputRate=$inputRate" }
        require(stopTimeoutMs >= 0L) { "stopTimeoutMs must be >= 0" }
        require(pollTimeoutMs >= 1L) { "pollTimeoutMs must be >= 1" }
    }

    fun beginBlock(blockIndex: Int, startedAtMs: Long = 0L) {
        rethrowIfFailed()
        if (shouldAbort()) return
        if (!ensureStarted()) return
        enqueue(Item.BeginBlock(blockIndex, startedAtMs))
    }

    fun push(samples: FloatArray, sampleRate: Int = inputRate) {
        rethrowIfFailed()
        if (samples.isEmpty() || shouldAbort()) return
        require(FlashSrOnnx.OUTPUT_RATE % sampleRate == 0) { "Unsupported sampleRate=$sampleRate" }
        if (!ensureStarted()) return
        enqueue(Item.Push(samples.copyOf(), sampleRate))
    }

    fun endUtterance() {
        rethrowIfFailed()
        if (shouldAbort() || !hasStarted()) return
        enqueue(Item.EndUtterance)
    }

    fun passthrough(samples: FloatArray) {
        rethrowIfFailed()
        if (samples.isEmpty() || shouldAbort()) return
        if (!ensureStarted()) return
        enqueue(Item.Passthrough(samples.copyOf()))
    }

    fun markBlockEnd(blockIndex: Int, startedAtMs: Long = 0L) {
        rethrowIfFailed()
        if (shouldAbort() || !hasStarted()) return
        enqueue(Item.BlockBoundary(blockIndex, startedAtMs))
    }

    fun finish() {
        rethrowIfFailed()
        val firstFinish = finishRequested.compareAndSet(false, true)
        if (!hasStarted()) {
            releaseOnce()
            rethrowIfFailed()
            return
        }
        if (firstFinish && !shouldAbort()) {
            enqueue(Item.Finish)
        }
        awaitDrain()
        rethrowIfFailed()
    }

    fun cancel() {
        abortFlag.set(true)
        queue.clear()
        synchronized(lifecycleLock) { workerThread }?.interrupt()
    }

    override fun close() {
        val threadToWait: Thread?
        synchronized(lifecycleLock) {
            closed.set(true)
            abortFlag.set(true)
            threadToWait = workerThread
        }
        queue.clear()
        threadToWait?.interrupt()
        if (threadToWait == null) {
            releaseOnce()
        } else if (Thread.currentThread() !== threadToWait) {
            try {
                workerDoneLatch.await(stopTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    internal fun hasFailed(): Boolean = terminalError.get() != null

    internal fun awaitWorkerExit(timeoutMs: Long): Boolean {
        if (!hasStarted()) return true
        return workerDoneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun hasStarted(): Boolean = synchronized(lifecycleLock) { workerThread != null }

    private fun ensureStarted(): Boolean {
        synchronized(lifecycleLock) {
            if (closed.get() || shouldAbort()) return false
            if (workerThread == null) {
                val thread = Thread(::runWorker, workerName)
                workerThread = thread
                thread.start()
            }
            return true
        }
    }

    private fun shouldAbort(): Boolean =
        abortFlag.get() || terminalError.get() != null || isCancelled()

    private fun rethrowIfFailed() {
        terminalError.get()?.let { throw it }
    }

    private fun enqueue(item: Item): Boolean {
        while (true) {
            rethrowIfFailed()
            if (shouldAbort()) return false
            try {
                if (queue.offer(item, pollTimeoutMs, TimeUnit.MILLISECONDS)) {
                    if (shouldAbort()) {
                        queue.clear()
                        rethrowIfFailed()
                        return false
                    }
                    return true
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                cancel()
                rethrowIfFailed()
                return false
            }
        }
    }

    private fun awaitDrain() {
        while (true) {
            try {
                if (workerDoneLatch.await(pollTimeoutMs, TimeUnit.MILLISECONDS)) return
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                cancel()
                return
            }
            if (shouldAbort()) {
                cancel()
                try {
                    workerDoneLatch.await(stopTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                return
            }
        }
    }

    private fun runWorker() {
        var activeStream: FlashSrPcmStream? = null
        var activeRate = inputRate

        fun ensureStream(rate: Int): FlashSrPcmStream {
            val current = activeStream
            if (current != null && activeRate == rate) return current
            current?.finish()
            activeRate = rate
            return FlashSrPcmStream(
                inputRate = rate,
                isCancelled = ::shouldAbort,
                enhanceWithDry = enhanceWithDry,
            ) { pcm, final ->
                if (!shouldAbort()) {
                    onOutput(pcm, final)
                }
            }.also { activeStream = it }
        }

        try {
            onWorkerEnter()
            while (!shouldAbort()) {
                val item = try {
                    queue.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                if (shouldAbort()) break
                when (item) {
                    is Item.BeginBlock -> {
                        activeStream?.finish()
                        activeStream = null
                        if (!shouldAbort()) onBlockBegin(item.blockIndex, item.startedAtMs)
                    }
                    is Item.Push -> ensureStream(item.sampleRate).push(item.samples)
                    Item.EndUtterance -> {
                        activeStream?.finish()
                        activeStream = null
                    }
                    is Item.Passthrough -> {
                        activeStream?.finish()
                        activeStream = null
                        if (!shouldAbort()) onPassthrough(item.samples)
                    }
                    is Item.BlockBoundary -> {
                        activeStream?.finish()
                        activeStream = null
                        if (!shouldAbort()) onBlockBoundary(item.blockIndex, item.startedAtMs)
                    }
                    Item.Finish -> {
                        activeStream?.finish()
                        activeStream = null
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            terminalError.compareAndSet(null, t)
            abortFlag.set(true)
            queue.clear()
        } finally {
            queue.clear()
            try {
                releaseOnce()
            } finally {
                workerDoneLatch.countDown()
            }
        }
    }

    private fun releaseOnce() {
        if (released.compareAndSet(false, true)) {
            onWorkerExit()
        }
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 3
        const val DEFAULT_STOP_TIMEOUT_MS = 500L
        const val DEFAULT_POLL_TIMEOUT_MS = 25L
    }
}
