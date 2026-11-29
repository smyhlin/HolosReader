package com.holos.reader.tts

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

/** Uses only Android public APIs, outside the audio, synthesis and UI threads. */
internal object DiagnosticSystemSampler {
    private const val SAMPLE_MS = 2_500L
    private val headroomGate = ThermalHeadroomGate()
    private val workers = ConcurrentHashMap<Long, Thread>()

    fun start(context: Context, session: Long, active: () -> Boolean) {
        if (session == 0L || !active()) return
        val worker = Thread({
            TtsDiagnostics.enter(session)
            try {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: SecurityException) {
                    // A device may restrict changing thread priority.
                }
                sample(context, active)
            } catch (_: InterruptedException) {
                // Stop and generation changes wake the worker without waiting for another sample.
            } finally {
                TtsDiagnostics.leave()
                workers.remove(session, Thread.currentThread())
            }
        }, "HolosDiagSystem")
        if (workers.putIfAbsent(session, worker) == null) worker.start()
    }

    fun stop(session: Long) {
        workers.remove(session)?.interrupt()
    }

    private fun sample(context: Context, active: () -> Boolean) {
        val power = try { context.getSystemService(PowerManager::class.java) } catch (_: RuntimeException) { null }
        var previousElapsed = TtsDiagnostics.now()
        var previousCpu = processCpuMs()
        var first = true
        while (active() && !Thread.currentThread().isInterrupted) {
            val now = TtsDiagnostics.now()
            val cpu = processCpuMs()
            val windowNs = now - previousElapsed
            val coresMilli = if (first) -1L else cpuCoreEquivalentsMilli(previousCpu, cpu, windowNs)
            val thermal = try { power?.currentThermalStatus ?: -1 } catch (_: RuntimeException) { -1 }
            val headroom = if (Build.VERSION.SDK_INT >= 30 && power != null && headroomGate.claim(now)) {
                try { thermalHeadroomMilli(power.getThermalHeadroom(0)) } catch (_: RuntimeException) { -1L }
            } else null
            if (!active() || Thread.currentThread().isInterrupted) return
            val nativeHeap = try { Debug.getNativeHeapAllocatedSize() } catch (_: RuntimeException) { -1L }
            val processPss = try { Debug.getPss() } catch (_: RuntimeException) { -1L }
            if (!active() || Thread.currentThread().isInterrupted) return
            TtsDiagnostics.systemSample(
                thermal, coresMilli, headroom, if (first) 0L else windowNs / 1_000_000L, nativeHeap, processPss,
            )
            previousElapsed = now
            previousCpu = cpu
            first = false
            Thread.sleep(SAMPLE_MS)
        }
    }

    private fun processCpuMs(): Long = try { Process.getElapsedCpuTime() } catch (_: RuntimeException) { -1L }
}

/** One proc-wide call at most every ten seconds, even after seeks or playback restarts. */
internal class ThermalHeadroomGate {
    private val lastSample = AtomicLong(Long.MIN_VALUE)

    fun claim(now: Long): Boolean {
        while (true) {
            val previous = lastSample.get()
            if (previous != Long.MIN_VALUE && now - previous < 10_000_000_000L) return false
            if (lastSample.compareAndSet(previous, now)) return true
        }
    }
}

/** Android process CPU milliseconds include all its threads, so results can exceed one core. */
internal fun cpuCoreEquivalentsMilli(previousCpuMs: Long, cpuMs: Long, wallNs: Long): Long {
    if (previousCpuMs < 0 || cpuMs < previousCpuMs || wallNs <= 0) return -1L
    return ((cpuMs - previousCpuMs) * 1_000_000_000.0 / wallNs).roundToLong()
}

internal fun thermalHeadroomMilli(value: Float): Long =
    if (value.isFinite() && value >= 0f) (value.toDouble() * 1_000).roundToLong() else -1L
