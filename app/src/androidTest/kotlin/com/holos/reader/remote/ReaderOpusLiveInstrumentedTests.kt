package com.holos.reader.remote

import android.content.Context
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt

object ReaderOpusLiveInstrumentedTests {
    private const val TAG = "ReaderOpusLiveTest"

    fun verifiesOpusDecoderAndDataSaverGuard(context: Context) {
        check(OggOpusLiveDecoder.isOpusDecoderAvailable()) {
            "Expected platform MediaCodec audio/opus decoder on AVD"
        }
        val settings = ReaderServerSettings(context)
        val prev = settings.liveTransportPolicy()
        try {
            settings.setLiveTransportPolicy(LiveTransportPolicy.FORCE_OPUS_DATA_SAVER)
            check(settings.liveTransportPolicy() == LiveTransportPolicy.FORCE_OPUS_DATA_SAVER)
            settings.setLiveTransportPolicy(LiveTransportPolicy.PREFER_OPUS_FALLBACK_PCM)
            check(settings.liveTransportPolicy() == LiveTransportPolicy.PREFER_OPUS_FALLBACK_PCM)
        } finally {
            settings.setLiveTransportPolicy(prev)
        }

        val api = ReaderApiV1(ReaderOrigin.parse("https://127.0.0.1:1"), null, context)
        val noOpusVoice = ReaderVoice("v", "r", "ort-cpu", 24000, acceptsPreparedText = true, supportsOggOpus = false)
        val caps = ReaderCapabilities(500, noOpusVoice, null)
        var blocked = false
        try {
            api.streamBlock(
                capabilities = caps,
                text = "Тестове речення.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.FORCE_OPUS_DATA_SAVER,
                isMeteredNetwork = { true },
                deviceHasOpusDecoder = { true },
                onPcm = {},
            )
        } catch (e: ReaderApiException) {
            blocked = (e.problem == ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
        }
        check(blocked) { "Expected OPUS_DATA_SAVER_BLOCKED on metered network when server lacks Opus" }
    }

    fun verifiesLiveOggOpusEndToEndAgainstServer(context: Context, originUrl: String, token: String?) {
        val api = ReaderApiV1(ReaderOrigin.parse(originUrl), token, context)
        val caps = api.discover()
        check(caps.live.supportsOggOpus) { "Expected server /v1/capabilities live.audioFormats to include ogg_opus" }
        val sampleText = "Привіт, це синтетичний тест потокового декодування Ogg Opus на Android."

        var pcmWireBytes = 0L
        var pcmFrames = 0L
        var pcmFirstMs = -1L
        val pcmStart = System.nanoTime()
        val pcmDelivered = api.streamBlock(
            capabilities = caps,
            text = sampleText,
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.PCM_ONLY,
            onTransportStats = { fmt, bytes ->
                check(fmt == LiveAudioFormat.PCM_S16LE)
                pcmWireBytes += bytes
            },
            onPcm = { chunk ->
                if (pcmFirstMs < 0) pcmFirstMs = (System.nanoTime() - pcmStart) / 1_000_000L
                pcmFrames += chunk.size
            },
        )
        check(pcmDelivered && pcmFrames > 2400 && pcmWireBytes > 0)

        var opusWireBytes = 0L
        var opusFrames = 0L
        var opusFirstMs = -1L
        var sumSq = 0.0
        var selectedFormat: LiveAudioFormat? = null
        val opusStart = System.nanoTime()
        val opusDelivered = api.streamBlock(
            capabilities = caps,
            text = sampleText,
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.FORCE_OPUS_DATA_SAVER,
            isMeteredNetwork = { true },
            onTransportStats = { fmt, bytes ->
                selectedFormat = fmt
                opusWireBytes += bytes
            },
            onPcm = { chunk ->
                if (opusFirstMs < 0) opusFirstMs = (System.nanoTime() - opusStart) / 1_000_000L
                for (s in chunk) {
                    check(s.isFinite())
                    sumSq += s.toDouble() * s.toDouble()
                }
                opusFrames += chunk.size
            },
        )
        check(opusDelivered && selectedFormat == LiveAudioFormat.OGG_OPUS) { "Expected OGG_OPUS wire transport" }
        val rms = sqrt(sumSq / opusFrames.coerceAtLeast(1L))
        val ratio = pcmWireBytes.toDouble() / opusWireBytes.coerceAtLeast(1L).toDouble()
        Log.i(
            TAG,
            "AVD_LIVE_OPUS_E2E pcmBytes=$pcmWireBytes opusBytes=$opusWireBytes ratio=${"%.2f".format(ratio)} " +
                "pcmFrames=$pcmFrames opusFrames=$opusFrames pcmFirstMs=$pcmFirstMs opusFirstMs=$opusFirstMs rms=${"%.4f".format(rms)}",
        )
        check(rms > 0.005) { "Decoded Ogg Opus audio is silent (rms=$rms)" }
        check(opusWireBytes * 3 < pcmWireBytes) { "Expected >=3x bandwidth savings (pcm=$pcmWireBytes opus=$opusWireBytes)" }
        check(abs(opusFrames - pcmFrames) <= 1L) {
            "Expected exact frame preservation without tail truncation (pcmFrames=$pcmFrames opusFrames=$opusFrames)"
        }
    }
}
