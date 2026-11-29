package com.holos.reader.tts

import com.holos.tts.FlashSrOnnx

/** Emits bounded live Holos windows with neighboring input and a dry blend at each join. */
internal class FlashSrPcmStream(
    private val inputRate: Int,
    private val isCancelled: () -> Boolean,
    private val enhance: (FloatArray) -> FloatArray,
    private val onOutput: (FloatArray, Boolean) -> Unit,
) {
    private val outputRate = FlashSrOnnx.OUTPUT_RATE
    private val rateRatio = outputRate / inputRate
    private val windowFrames = inputRate
    private val contextFrames = inputRate * 32 / 1000
    private val pending = FloatArray(windowFrames + contextFrames)
    private var pendingFrames = 0
    private var previousContext = FloatArray(0)

    init {
        require(outputRate % inputRate == 0)
    }

    fun push(samples: FloatArray) {
        var read = 0
        while (read < samples.size && !isCancelled()) {
            val count = minOf(pending.size - pendingFrames, samples.size - read)
            samples.copyInto(pending, pendingFrames, read, read + count)
            pendingFrames += count
            read += count
            if (pendingFrames == pending.size) {
                emit(windowFrames, final = false)
                previousContext = pending.copyOfRange(windowFrames - contextFrames, windowFrames)
                pending.copyInto(pending, 0, windowFrames, pendingFrames)
                pendingFrames -= windowFrames
            }
        }
    }

    fun finish() {
        if (pendingFrames > 0 && !isCancelled()) emit(pendingFrames, final = true)
        pendingFrames = 0
    }

    private fun emit(windowSize: Int, final: Boolean) {
        val contextSize = previousContext.size
        val extended = FloatArray(contextSize + pendingFrames)
        previousContext.copyInto(extended)
        pending.copyInto(extended, contextSize, endIndex = pendingFrames)

        val dry = FlashSrOnnx.resampleLinear(extended, inputRate, outputRate)
        val wet = try {
            enhance(extended).takeIf { it.size == dry.size && it.all(Float::isFinite) }
        } catch (_: Exception) {
            null
        }
        if (isCancelled()) return
        val offset = contextSize * rateRatio
        val output = dry.copyOfRange(offset, offset + windowSize * rateRatio)
        if (wet != null) {
            // Join at the original signal to avoid jumps between independently leveled windows.
            val blendFrames = (outputRate * 8 / 1000).coerceAtMost(output.size / 2).coerceAtLeast(1)
            for (i in output.indices) {
                val weight = minOf(i, output.lastIndex - i, blendFrames).toFloat() / blendFrames
                output[i] += weight * (wet[offset + i] - output[i])
            }
        }
        onOutput(output, final)
    }
}
