package com.holos.reader.tts

import android.content.Context
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderJobFailure
import com.holos.reader.remote.ReaderSaveOutcome
import com.holos.reader.remote.ReaderSaveProblem
import com.holos.reader.remote.ReaderSaveStage

/** Neither the logger nor its state exists in ordinary debug and release builds. */
@Suppress("UNUSED_PARAMETER")
internal object TtsDiagnostics {
    const val ENABLED = false
    fun now(): Long = 0L
    fun newTraceId(): String = ""
    fun enter(session: Long, job: Long = 0L, traceId: String = "") = Unit
    fun leave() = Unit
    fun startSystemSampler(context: Context, session: Long, active: () -> Boolean) = Unit
    fun stopSystemSampler(session: Long) = Unit
    fun beginBlock(block: Int) = Unit
    fun endBlock(audioFrames: Long, sampleRate: Int) = Unit
    fun finish(stage: Int, started: Long, excludeNs: Long = 0L) = Unit
    fun trackSample(
        block: Int, sampleRate: Int, writtenFrames: Long, playbackHeadU32: Long,
        trackQueuedFramesEstimate: Long, packetDepth: Int, packetPcmFrames: Long, consumerPendingPcmFrames: Int,
    ) = Unit
    fun event(stage: Int, block: Int = -1, a: Long = 0L, b: Long = 0L, c: Long = 0L) = Unit
    fun readerSave(
        stage: ReaderSaveStage, outcome: ReaderSaveOutcome, problem: ReaderSaveProblem?,
        api: ReaderApiProblem?, status: Int, blocks: Int, limit: Int, jobFailure: ReaderJobFailure?,
    ) = Unit
}
