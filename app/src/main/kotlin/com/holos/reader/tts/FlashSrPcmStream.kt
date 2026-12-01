package com.holos.reader.tts

import com.holos.tts.FlashSrOnnx

/** Emits bounded live Holos windows with neighboring input and a dry blend at each join. */
internal class FlashSrPcmStream(
    private val inputRate: Int,
    private val isCancelled: () -> Boolean,
    private val enhanceWithDry: (FloatArray, FloatArray) -> FloatArray,
    private val onOutput: (FloatArray, Boolean) -> Unit,
) {
    constructor(
        inputRate: Int,
        isCancelled: () -> Boolean,
        enhance: (FloatArray) -> FloatArray,
        onOutput: (FloatArray, Boolean) -> Unit,
    ) : this(inputRate, isCancelled, { samples, _ -> enhance(samples) }, onOutput)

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
        val offset = contextSize * rateRatio
        val outLen = windowSize * rateRatio
        val wet = try {
            enhanceWithDry(extended, dry).takeIf {
                it.size == dry.size && isSliceFinite(it, offset, offset + outLen)
            }
        } catch (_: Exception) {
            null
        }
        if (isCancelled()) return
        val output = FloatArray(outLen)
        if (wet == null) {
            dry.copyInto(output, 0, offset, offset + outLen)
        } else if (outLen <= 1) {
            if (outLen == 1) output[0] = dry[offset]
        } else {
            // Join at the original signal to avoid jumps between independently leveled windows.
            val blendFrames = (outputRate * 8 / 1000).coerceAtMost(outLen / 2).coerceAtLeast(1)
            val invBlend = 1f / blendFrames
            for (i in 0 until blendFrames) {
                val d = dry[offset + i]
                output[i] = d + (i * invBlend) * (wet[offset + i] - d)
            }
            val rightStart = outLen - blendFrames
            if (rightStart > blendFrames) {
                wet.copyInto(output, blendFrames, offset + blendFrames, offset + rightStart)
            }
            val lastIdx = outLen - 1
            for (i in rightStart until outLen) {
                val d = dry[offset + i]
                output[i] = d + ((lastIdx - i) * invBlend) * (wet[offset + i] - d)
            }
        }
        onOutput(output, final)
    }

    private fun isSliceFinite(samples: FloatArray, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (!samples[i].isFinite()) return false
        }
        return true
    }
}
