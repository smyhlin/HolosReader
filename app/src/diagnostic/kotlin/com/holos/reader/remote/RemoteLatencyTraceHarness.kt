package com.holos.reader.remote

import android.content.SharedPreferences
import com.holos.reader.tts.TtsDiagnostics
import com.holos.reader.tts.TtsTraceStage
import java.util.UUID

/**
 * Shared diagnostic harness utilities for [RemoteLatencyTraceInstrumentedTest] and JVM unit tests:
 * - H02: Unique per-run fixture identity so the latency trace never collides with pre-existing books.
 * - H03: Scoped SharedPreferences snapshot/restore covering only touched keys.
 * - H05: Sample-rate-derived sustained playback-head threshold and stage-level trace summary.
 */
internal object RemoteLatencyTraceHarness {

    const val MIN_SUSTAINED_PLAYBACK_MS: Long = 1_000L

    /** Keys in `holos_reader_prefs` mutated by `runLiveLatencyTrace`. */
    val HOLOS_READER_PREFS_KEYS: List<String> = listOf(
        "app_language",
        "speed",
    )

    /**
     * Complete inventory of keys in `reader_server` written or removed by
     * `ReaderServerSettings.saveTested`, `enableNarration`, and `setFlashSr`.
     * Intentionally excludes unrelated keys such as `sync_device_id`.
     */
    val READER_SERVER_PREFS_KEYS: List<String> = listOf(
        "origin",
        "token",
        "plaintext_lan_origin",
        "verified_voice",
        "verified_sample_rate",
        "verified_adaptive",
        "verified_flashsr",
        "verified_adaptive_flashsr",
        "verified_emotion",
        "verified_emotion_primary",
        "verified_contextual_stress",
        "verified_mixed_adaptive",
        "verified_mixed_flash",
        "verified_voice_enrollment",
        "verified_sync",
        "verified_narration_controls",
        "verified_narration_controls_by_voice",
        "narration_origin",
        "single_remote_voice",
        "adaptive_remote_requested",
        "adaptive_remote_approved_plan",
        "flashsr_remote_approved",
        "emotion_remote_approved",
        "contextual_stress_remote_approved",
        "sync_origin",
        "narration_controls_remote_approved",
    )

    data class FixtureIdentity(
        val safeTag: String,
        val nonce: String,
        val fileName: String,
        val title: String,
        val identifierUrn: String,
    )

    fun sanitizeTag(tag: String): String =
        tag.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "trace" }

    fun buildFixtureIdentity(tag: String, nonce: String = UUID.randomUUID().toString()): FixtureIdentity {
        val safe = sanitizeTag(tag)
        val cleanNonce = nonce.trim().replace(Regex("[^A-Za-z0-9-]"), "").ifEmpty { UUID.randomUUID().toString() }
        return FixtureIdentity(
            safeTag = safe,
            nonce = cleanNonce,
            fileName = "d16_latency_${safe}_${cleanNonce}.epub",
            title = "Holos D16 Latency Fixture ($safe $cleanNonce)",
            identifierUrn = "urn:uuid:$cleanNonce",
        )
    }

    /**
     * Scoped snapshot of an explicit key allowlist in a [SharedPreferences] file.
     * Keys absent before capture are removed on restore; untouched keys are never modified.
     */
    class ScopedPrefsSnapshot private constructor(
        private val entries: Map<String, PrefValue>,
    ) {
        private sealed class PrefValue {
            object Absent : PrefValue()
            data class Str(val value: String) : PrefValue()
            data class IntVal(val value: Int) : PrefValue()
            data class FloatVal(val value: Float) : PrefValue()
            data class BoolVal(val value: Boolean) : PrefValue()
            data class LongVal(val value: Long) : PrefValue()
            data class StrSet(val value: Set<String>) : PrefValue()
        }

        fun restore(prefs: SharedPreferences): Boolean {
            val editor = prefs.edit()
            for ((key, state) in entries) {
                when (state) {
                    PrefValue.Absent -> editor.remove(key)
                    is PrefValue.Str -> editor.putString(key, state.value)
                    is PrefValue.IntVal -> editor.putInt(key, state.value)
                    is PrefValue.FloatVal -> editor.putFloat(key, state.value)
                    is PrefValue.BoolVal -> editor.putBoolean(key, state.value)
                    is PrefValue.LongVal -> editor.putLong(key, state.value)
                    is PrefValue.StrSet -> editor.putStringSet(key, LinkedHashSet(state.value))
                }
            }
            return editor.commit()
        }

        companion object {
            fun capture(prefs: SharedPreferences, keys: Collection<String>): ScopedPrefsSnapshot {
                val all = prefs.all
                val captured = LinkedHashMap<String, PrefValue>(keys.size)
                for (key in keys) {
                    if (!all.containsKey(key)) {
                        captured[key] = PrefValue.Absent
                    } else {
                        captured[key] = when (val v = all[key]) {
                            null -> PrefValue.Absent
                            is String -> PrefValue.Str(v)
                            is Int -> PrefValue.IntVal(v)
                            is Float -> PrefValue.FloatVal(v)
                            is Boolean -> PrefValue.BoolVal(v)
                            is Long -> PrefValue.LongVal(v)
                            is Set<*> -> PrefValue.StrSet(v.filterIsInstance<String>().toSet())
                            else -> error("Unsupported SharedPreferences value type for key '$key': ${v.javaClass.name}")
                        }
                    }
                }
                return ScopedPrefsSnapshot(captured)
            }
        }
    }

    /**
     * Computes the minimum AudioTrack playback-head frames required to confirm [minDurationMs]
     * of sustained playback at the negotiated [sampleRateHz] (ceil division).
     */
    fun minSustainedPlaybackFrames(
        sampleRateHz: Int,
        minDurationMs: Long = MIN_SUSTAINED_PLAYBACK_MS,
    ): Long {
        require(sampleRateHz > 0) { "Negotiated sampleRateHz must be > 0, got $sampleRateHz" }
        require(minDurationMs > 0L) { "minDurationMs must be > 0, got $minDurationMs" }
        return ((sampleRateHz.toLong() * minDurationMs) + 999L) / 1_000L
    }

    fun playedDurationMs(frames: Long, sampleRateHz: Int): Long {
        require(sampleRateHz > 0) { "Negotiated sampleRateHz must be > 0, got $sampleRateHz" }
        if (frames <= 0L) return 0L
        return (frames * 1_000L) / sampleRateHz.toLong()
    }

    /**
     * Tracks AudioTrack playback-head progression, preserving the first positive head timestamp
     * separately from the sustained playback threshold derived from [sampleRateHz].
     */
    class PlaybackHeadTracker(
        val sampleRateHz: Int,
        val minDurationMs: Long = MIN_SUSTAINED_PLAYBACK_MS,
    ) {
        val requiredFrames: Long = minSustainedPlaybackFrames(sampleRateHz, minDurationMs)
        var firstPositiveHeadMs: Long = -1L
            private set
        var firstPositiveHeadFrames: Long = 0L
            private set
        var maxPlayedFrames: Long = 0L
            private set
        var sustainedReachedMs: Long = -1L
            private set

        val sustainedMet: Boolean
            get() = maxPlayedFrames >= requiredFrames

        val maxPlayedDurationMs: Long
            get() = playedDurationMs(maxPlayedFrames, sampleRateHz)

        /** Records a playback-head sample and returns true once the sustained threshold is reached. */
        fun recordSample(playedFrames: Long, elapsedSinceStartMs: Long): Boolean {
            if (playedFrames > 0L) {
                if (firstPositiveHeadMs < 0L) {
                    firstPositiveHeadMs = elapsedSinceStartMs
                    firstPositiveHeadFrames = playedFrames
                }
                if (playedFrames > maxPlayedFrames) {
                    maxPlayedFrames = playedFrames
                }
                if (maxPlayedFrames >= requiredFrames) {
                    if (sustainedReachedMs < 0L) {
                        sustainedReachedMs = elapsedSinceStartMs
                    }
                    return true
                }
            }
            return false
        }

        fun requireSustained() {
            check(sustainedMet) {
                "Sustained AudioTrack playback threshold not met: " +
                    "maxPlayedFrames=$maxPlayedFrames (< requiredFrames=$requiredFrames for ${minDurationMs}ms @ ${sampleRateHz}Hz, " +
                    "achieved=${maxPlayedDurationMs}ms, firstPositiveHeadMs=$firstPositiveHeadMs, firstPositiveHeadFrames=$firstPositiveHeadFrames)"
            }
        }
    }

    /**
     * Captures single-trace-ID (`X-Holos-Trace-Id`) diagnostic stage timestamps emitted by
     * [TtsDiagnostics], explicitly distinguishing HTTP header receipt (`remote_headers`),
     * first decoded PCM (`remote_first_pcm`), first AudioTrack write (`first_write`), and
     * first positive AudioTrack playback-head advance (`first_audio_frame`, distinct from
     * human audible onset).
     */
    class LatencyTraceStageSummary {
        @Volatile var traceId: String = ""
            private set
        @Volatile var negotiatedSampleRateHz: Int = 0
            private set
        @Volatile var remoteRequestUs: Long = -1L
            private set
        @Volatile var remoteHeadersUs: Long = -1L
            private set
        @Volatile var remoteHeadersHttpStatus: Int = 0
            private set
        @Volatile var remoteFirstPcmUs: Long = -1L
            private set
        @Volatile var remoteFirstPcmFrames: Long = 0L
            private set
        @Volatile var firstWriteUs: Long = -1L
            private set
        @Volatile var firstWriteFrames: Long = 0L
            private set
        @Volatile var firstAudioFrameHeadUs: Long = -1L
            private set
        @Volatile var firstAudioFrameHeadFrames: Long = 0L
            private set

        @Synchronized
        fun record(event: TtsDiagnostics.TraceEvent) {
            if (event.traceId.isBlank()) return
            if (traceId.isEmpty()) {
                if (event.stage == TtsTraceStage.REMOTE_REQUEST ||
                    event.stage == TtsTraceStage.REMOTE_HEADERS ||
                    event.stage == TtsTraceStage.REMOTE_FIRST_PCM ||
                    event.stage == TtsTraceStage.FIRST_WRITE ||
                    event.stage == TtsTraceStage.FIRST_AUDIO_FRAME
                ) {
                    traceId = event.traceId
                } else {
                    return
                }
            } else if (event.traceId != traceId) {
                return
            }

            when (event.stage) {
                TtsTraceStage.REMOTE_REQUEST -> {
                    if (remoteRequestUs < 0L) remoteRequestUs = event.sinceStartUs
                    if (negotiatedSampleRateHz == 0 && event.b > 0L) negotiatedSampleRateHz = event.b.toInt()
                }
                TtsTraceStage.REMOTE_HEADERS -> {
                    if (remoteHeadersUs < 0L) {
                        remoteHeadersUs = event.sinceStartUs
                        remoteHeadersHttpStatus = event.b.toInt()
                    }
                    if (event.c > 0L) negotiatedSampleRateHz = event.c.toInt()
                }
                TtsTraceStage.REMOTE_FIRST_PCM -> {
                    if (remoteFirstPcmUs < 0L) {
                        remoteFirstPcmUs = event.sinceStartUs
                        remoteFirstPcmFrames = event.b
                    }
                    if (event.c > 0L) negotiatedSampleRateHz = event.c.toInt()
                }
                TtsTraceStage.FIRST_WRITE -> {
                    if (firstWriteUs < 0L) {
                        firstWriteUs = event.sinceStartUs
                        firstWriteFrames = event.a
                    }
                    if (negotiatedSampleRateHz == 0 && event.b > 0L) negotiatedSampleRateHz = event.b.toInt()
                }
                TtsTraceStage.FIRST_AUDIO_FRAME -> {
                    if (firstAudioFrameHeadUs < 0L) {
                        firstAudioFrameHeadUs = event.sinceStartUs
                        firstAudioFrameHeadFrames = event.a
                    }
                    if (negotiatedSampleRateHz == 0 && event.b > 0L) negotiatedSampleRateHz = event.b.toInt()
                }
            }
        }

        fun requireObservedStages() {
            check(sanitizeTraceId(traceId) != null) {
                "Missing or invalid X-Holos-Trace-Id in diagnostic trace (got '$traceId')"
            }
            check(remoteHeadersUs >= 0L) { "Missing remote_headers stage for traceId=$traceId" }
            check(remoteHeadersHttpStatus == 200) {
                "Expected HTTP 200 at remote_headers for traceId=$traceId, got $remoteHeadersHttpStatus"
            }
            check(remoteFirstPcmUs >= remoteHeadersUs) {
                "Expected remote_first_pcm ($remoteFirstPcmUs us) >= remote_headers ($remoteHeadersUs us) for traceId=$traceId"
            }
            check(firstWriteUs >= 0L) { "Missing first_write stage for traceId=$traceId" }
            check(firstAudioFrameHeadUs >= 0L) {
                "Missing first_audio_frame (playback-head > 0) stage for traceId=$traceId"
            }
            check(firstAudioFrameHeadUs >= firstWriteUs) {
                "Expected first_audio_frame ($firstAudioFrameHeadUs us) >= first_write ($firstWriteUs us) for traceId=$traceId"
            }
        }
    }
}
