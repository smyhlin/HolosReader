package com.holos.reader.tts

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderJobFailure
import com.holos.reader.remote.ReaderSaveOutcome
import com.holos.reader.remote.ReaderSaveProblem
import com.holos.reader.remote.ReaderSaveStage
import java.security.SecureRandom

/** Process-local monotonic timings: never accepts user content, paths, or exception strings. */
internal object TtsDiagnostics {
    const val ENABLED = true
    private const val TAG = "HolosTtsDiag"
    private const val SAMPLE_NS = 250_000_000L
    private const val SLOW_NS = 20_000_000L
    private const val WAIT_LOG_NS = 500_000_000L
    private val traceRandom = SecureRandom()
    private val names = arrayOf(
        "engine_acquire", "engine_init", "stress_init", "adaptive_acquire", "flashsr_acquire",
        "flashsr_init", "emotion_acquire", "emotion_init", "contextual_acquire", "contextual_init",
        "text", "stress", "contextual", "core_encode", "core_stream", "flashsr", "emotion_classify",
        "emotion_async", "queue_put", "queue_take", "track_init", "track_write",
        "track_sample", "track_underrun", "queue_empty", "first_write", "first_buffer", "run_config", "block", "engine_config", "system_sample", "track_refill",
        "emotion_pacing", "remote_request", "remote_headers", "remote_first_pcm", "first_audio_frame",
    )

    internal data class TraceEvent(
        val traceId: String,
        val stage: Int,
        val stageName: String,
        val block: Int,
        val sinceStartUs: Long,
        val a: Long,
        val b: Long,
        val c: Long,
    )

    @Volatile
    var observer: ((TraceEvent) -> Unit)? = null

    private class Trace(val session: Long, val job: Long, val traceId: String) {
        val last = LongArray(TtsTraceStage.STAGE_COUNT)
        val durations = LongArray(TtsTraceStage.STAGE_COUNT)
        val counts = IntArray(TtsTraceStage.STAGE_COUNT)
        var block = -1
        var begin = 0L
    }

    private val scope = ThreadLocal<Trace>()

    fun readerSave(
        stage: ReaderSaveStage, outcome: ReaderSaveOutcome, problem: ReaderSaveProblem?,
        api: ReaderApiProblem?, status: Int, blocks: Int, limit: Int, jobFailure: ReaderJobFailure?,
    ) {
        Log.i(TAG, "v=1 event=reader_save stage=$stage outcome=$outcome problem=$problem api=$api http_status=$status blocks=$blocks limit=$limit job_failure=$jobFailure")
    }

    fun now(): Long = try {
        SystemClock.elapsedRealtimeNanos()
    } catch (_: RuntimeException) {
        System.nanoTime()
    }

    fun newTraceId(): String {
        val bytes = ByteArray(8)
        traceRandom.nextBytes(bytes)
        val hex = CharArray(bytes.size * 2)
        val alphabet = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            hex[i * 2] = alphabet[v ushr 4]
            hex[i * 2 + 1] = alphabet[v and 0x0f]
        }
        return "hr-${String(hex)}"
    }

    fun enter(session: Long, job: Long = 0L, traceId: String = "") {
        scope.set(Trace(session, job, traceId))
    }

    fun leave() {
        scope.remove()
    }

    fun startSystemSampler(context: Context, session: Long, active: () -> Boolean) =
        DiagnosticSystemSampler.start(context, session, active)

    fun stopSystemSampler(session: Long) = DiagnosticSystemSampler.stop(session)

    fun systemSample(
        thermalStatus: Int, cpuMilli: Long, headroomMilli: Long?, cpuWindowMs: Long,
        nativeHeapAllocatedBytes: Long, processPssKiB: Long,
    ) {
        val trace = scope.get() ?: return
        val fields = " thermal_status=$thermalStatus process_cpu_core_equiv_milli=$cpuMilli cpu_window_ms=$cpuWindowMs"
        val headroom = headroomMilli?.let { " thermal_headroom_milli=$it" } ?: ""
        log(trace, TtsTraceStage.SYSTEM_SAMPLE, -1, now(), fields + headroom +
            " native_heap_allocated_bytes=$nativeHeapAllocatedBytes process_pss_kib=$processPssKiB")
    }

    fun beginBlock(block: Int) {
        val trace = scope.get() ?: return
        trace.block = block
        trace.begin = now()
        trace.durations.fill(0)
        trace.counts.fill(0)
    }

    fun endBlock(audioFrames: Long, sampleRate: Int) {
        val trace = scope.get() ?: return
        val end = now()
        if (trace.block < 0) return
        if (allowed(trace, TtsTraceStage.BLOCK, end, SAMPLE_NS)) {
            val totals = buildString {
                for (i in names.indices) {
                    if (trace.counts[i] > 0) {
                        append(' ').append(names[i]).append("_us=").append(trace.durations[i] / 1_000)
                        append(' ').append(names[i]).append("_n=").append(trace.counts[i])
                    }
                }
            }
            log(trace, TtsTraceStage.BLOCK, trace.block, end,
                " wall_us=${(end - trace.begin) / 1_000} audio_frames=$audioFrames sample_rate=$sampleRate$totals")
        }
        trace.block = -1
    }

    fun finish(stage: Int, started: Long, excludeNs: Long = 0L) {
        val trace = scope.get() ?: return
        val end = now()
        val elapsed = (end - started - excludeNs).coerceAtLeast(0)
        if (trace.block >= 0) {
            trace.durations[stage] += elapsed
            trace.counts[stage]++
            return
        }
        val hot = stage == TtsTraceStage.QUEUE_TAKE || stage == TtsTraceStage.QUEUE_PUT || stage == TtsTraceStage.TRACK_WRITE
        if (hot && (elapsed < SLOW_NS || !allowed(trace, stage, end, WAIT_LOG_NS))) return
        log(trace, stage, -1, end, " elapsed_us=${elapsed / 1_000}")
    }

    fun trackSample(
        block: Int, sampleRate: Int, writtenFrames: Long, playbackHeadU32: Long,
        trackQueuedFramesEstimate: Long, packetDepth: Int, packetPcmFrames: Long, consumerPendingPcmFrames: Int,
    ) {
        val trace = scope.get() ?: return
        log(
            trace, TtsTraceStage.TRACK_SAMPLE, block, now(),
            " hardware_queued_frames_est=$trackQueuedFramesEstimate sample_rate=$sampleRate packet_queue_depth=$packetDepth" +
                " packet_pcm_frames=$packetPcmFrames consumer_pending_pcm_frames=$consumerPendingPcmFrames" +
                " frames_written=$writtenFrames playback_head_u32=$playbackHeadU32",
        )
    }

    fun event(stage: Int, block: Int = -1, a: Long = 0L, b: Long = 0L, c: Long = 0L) {
        val trace = scope.get() ?: return
        val end = now()
        val period = when (stage) {
            TtsTraceStage.QUEUE_EMPTY -> WAIT_LOG_NS
            else -> 0L
        }
        if (period > 0 && !allowed(trace, stage, end, period)) return
        val fields = when (stage) {
            TtsTraceStage.TRACK_UNDERRUN -> " underrun_total=$a underrun_delta=$b hardware_queued_frames_est=$c"
            TtsTraceStage.QUEUE_EMPTY -> " consecutive_wait_us=$a hardware_queued_frames_est=$b playback_started=$c"
            TtsTraceStage.FIRST_WRITE, TtsTraceStage.FIRST_BUFFER -> " since_start_us=${(end - trace.session) / 1_000} frames_written=$a sample_rate=$b"
            TtsTraceStage.RUN_CONFIG -> " mode=$a flags=$b sample_rate=$c"
            TtsTraceStage.ENGINE_CONFIG -> " model=$a provider=$b configured_threads=$c"
            TtsTraceStage.TRACK_REFILL -> " waiting=$a frames_written=$b sample_rate=$c"
            TtsTraceStage.EMOTION_PACING -> {
                val decision = when (a) {
                    -2L -> "unavailable"
                    -1L -> "pending"
                    else -> a.toString()
                }
                " decision=$decision speed_milli=$b sentence_pause_ms=$c"
            }
            TtsTraceStage.REMOTE_REQUEST -> " since_start_us=${(end - trace.session) / 1_000} transport=${if (a != 0L) "opus" else "pcm"} sample_rate=$b"
            TtsTraceStage.REMOTE_HEADERS -> " since_start_us=${(end - trace.session) / 1_000} since_req_us=$a http_status=$b sample_rate=$c"
            TtsTraceStage.REMOTE_FIRST_PCM -> " since_start_us=${(end - trace.session) / 1_000} since_req_us=$a frames=$b sample_rate=$c"
            TtsTraceStage.FIRST_AUDIO_FRAME -> " since_start_us=${(end - trace.session) / 1_000} playback_head_u32=$a sample_rate=$b signal=playback_head_gt_zero"
            else -> " a=$a b=$b c=$c"
        }
        log(trace, stage, block, end, fields)
        observer?.invoke(
            TraceEvent(
                traceId = trace.traceId,
                stage = stage,
                stageName = names[stage],
                block = block,
                sinceStartUs = (end - trace.session) / 1_000,
                a = a,
                b = b,
                c = c,
            ),
        )
    }

    private fun allowed(trace: Trace, stage: Int, now: Long, minimum: Long): Boolean {
        val previous = trace.last[stage]
        if (previous != 0L && now - previous < minimum) return false
        trace.last[stage] = now
        return true
    }

    private fun log(trace: Trace, stage: Int, block: Int, now: Long, fields: String) {
        val tracePart = if (trace.traceId.isNotEmpty()) " trace_id=${trace.traceId}" else ""
        Log.i(TAG, "v=1 session=${trace.session}$tracePart t_us=${(now - trace.session) / 1_000} job=${trace.job} block=$block event=${names[stage]}$fields")
    }
}
