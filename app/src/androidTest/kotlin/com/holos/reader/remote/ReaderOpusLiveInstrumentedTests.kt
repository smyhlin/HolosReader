package com.holos.reader.remote

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import android.view.View
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.RemoteLiveBlockRunner
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderSettingsActivity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

object ReaderOpusLiveInstrumentedTests {
    private const val TAG = "ReaderOpusLiveTest"

    fun verifiesOpusDecoderAndDataSaverGuard(context: Context) {
        check(OggOpusLiveDecoder.isOpusDecoderAvailable()) {
            "Expected platform MediaCodec audio/opus decoder on AVD"
        }
        val settings = ReaderServerSettings(context)
        val prev = settings.liveTransportPolicy()
        val rawPrefs = context.applicationContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE)
        try {
            // In-place preference upgrade from legacy two-way/PCM values and missing/unknown handling.
            rawPrefs.edit().putString("live_transport_policy", "PREFER_OPUS_FALLBACK_PCM").commit()
            check(settings.liveTransportPolicy() == LiveTransportPolicy.AUTOMATIC)
            check(settings.rawLiveTransportPolicy() == "AUTOMATIC")

            rawPrefs.edit().putString("live_transport_policy", "FORCE_OPUS_DATA_SAVER").commit()
            check(settings.liveTransportPolicy() == LiveTransportPolicy.DATA_SAVER)
            check(settings.rawLiveTransportPolicy() == "DATA_SAVER")

            rawPrefs.edit().putString("live_transport_policy", "PCM_ONLY").commit()
            check(settings.liveTransportPolicy() == LiveTransportPolicy.HIGH_QUALITY)
            check(settings.rawLiveTransportPolicy() == "HIGH_QUALITY")

            rawPrefs.edit().remove("live_transport_policy").commit()
            check(settings.liveTransportPolicy() == LiveTransportPolicy.AUTOMATIC)

            rawPrefs.edit().putString("live_transport_policy", "UNKNOWN_CORRUPT_VALUE").commit()
            check(settings.liveTransportPolicy() == LiveTransportPolicy.AUTOMATIC)

            // All three canonical modes persist cleanly.
            for (mode in LiveTransportPolicy.entries) {
                settings.setLiveTransportPolicy(mode)
                check(settings.liveTransportPolicy() == mode)
                check(settings.rawLiveTransportPolicy() == mode.name)
            }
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
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                isMeteredNetwork = { true },
                deviceHasOpusDecoder = { true },
                onPcm = {},
            )
        } catch (e: ReaderApiException) {
            blocked = (e.problem == ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
        }
        check(blocked) { "Expected OPUS_DATA_SAVER_BLOCKED on metered network when server lacks Opus" }
    }

    fun verifiesLiveOggOpusEndToEndAgainstServer(context: Context, originUrl: String, token: String?, expectFlash: Boolean) {
        val api = ReaderApiV1(ReaderOrigin.parse(originUrl), token, context)
        val caps = api.discover()
        check(caps.live.supportsOggOpus) { "Expected server /v1/capabilities live.audioFormats to include ogg_opus" }
        val sampleText = "Привіт, це синтетичний тест потокового декодування Ogg Opus на Android."
        compareTransport(api, caps, "base24", sampleText)
        if (expectFlash) {
            val standalone = checkNotNull(caps.flashSr)
            val advertised = standalone.liveDescriptor(caps)
            check(advertised.supportsOggOpus && advertised.opusProfile?.inputSampleRate == 48000)
            compareTransport(api, caps, "flash48", sampleText, standalone)

            val catalog = checkNotNull(caps.adaptiveFlashSr)
            val choices = checkNotNull(catalog.choices())
            val alternate = choices.voices.first { it.id != standalone.voice }.id
            val plan = checkNotNull(choices.plan(listOf(standalone.voice, alternate, standalone.voice)))
            check(plan.liveRate == 48000 && plan.voiceIds.all { id ->
                val voice = catalog.live.getValue(id)
                voice.supportsOggOpus && voice.opusProfile?.inputSampleRate == 48000
            })
            compareTransport(api, caps, "adaptiveFlash48", "Марко: «Це синтетичний тест іншого голосу».",
                ReaderFlashSrProfile.fromCombined(plan))
        }
    }

    private fun compareTransport(
        api: ReaderApiV1,
        caps: ReaderCapabilities,
        profile: String,
        sampleText: String,
        flash: ReaderFlashSrProfile? = null,
    ) {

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
            flashSr = flash,
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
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
            flashSr = flash,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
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
            "AVD_LIVE_OPUS_E2E profile=$profile pcmBytes=$pcmWireBytes opusBytes=$opusWireBytes ratio=${"%.2f".format(ratio)} " +
                "pcmFrames=$pcmFrames opusFrames=$opusFrames pcmFirstMs=$pcmFirstMs opusFirstMs=$opusFirstMs rms=${"%.4f".format(rms)}",
        )
        check(rms > 0.005) { "Decoded Ogg Opus audio is silent (rms=$rms)" }
        check(opusWireBytes * 3 < pcmWireBytes) { "Expected >=3x bandwidth savings (pcm=$pcmWireBytes opus=$opusWireBytes)" }
        check(abs(opusFrames - pcmFrames) <= 1L) {
            "Expected exact frame preservation without tail truncation (pcmFrames=$pcmFrames opusFrames=$opusFrames)"
        }
    }

    /**
     * End-to-end AVD instrumentation test for #152:
     * 1. Normal ReaderSettingsActivity 3-way Server streaming quality picker at 100% & 200% font scale.
     * 2. Independence of ReaderPreferences download settings from streaming quality changes.
     * 3. Metered PCM-only under forced Data saver: deny -> 0 synth POSTs, accept -> 1 PCM POST.
     * 4. Passage-boundary network cost switch (UNMETERED_WIFI -> METERED -> UNMETERED_WIFI) with zero replay/omitted frames.
     * 5. Bounded Opus-only recovery AFTER positive AudioTrack playbackHeadPosition (> 0).
     */
    fun verifiesThreeQualityModesUiConsentHandoffAndRecovery(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val settings = ReaderServerSettings(target)
        val prefs = ReaderPreferences(target)
        val prevPolicy = settings.liveTransportPolicy()
        val prevLang = prefs.appLanguage
        val prevPopup = prefs.showModelDownloadPopup
        val prevConcurrency = prefs.downloadConcurrency

        var settingsActivity: ReaderSettingsActivity? = null
        try {
            prefs.appLanguage = AppStrings.LANG_EN
            settings.setLiveTransportPolicy(LiveTransportPolicy.AUTOMATIC)

            // 1. Open normal ReaderSettingsActivity Narration tab and exercise 3-way streaming quality picker.
            val intent = Intent(target, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 4)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            settingsActivity = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            val act = checkNotNull(settingsActivity)

            waitUntilMs(8_000L) {
                var ready = false
                runOnMain(instrumentation) {
                    val row = act.window.decorView.findViewWithTag<View>("settings_picker_streaming_quality")
                    ready = row != null && row.height > 0
                }
                ready
            }

            runOnMain(instrumentation) {
                val density = act.resources.displayMetrics.density
                val screenWidth = act.resources.displayMetrics.widthPixels
                val row = checkNotNull(act.window.decorView.findViewWithTag<View>("settings_picker_streaming_quality"))
                val minTouchPx = (48f * density).toInt() - 2
                check(row.height >= minTouchPx) {
                    "Streaming quality row height ${row.height}px < 48dp ($minTouchPx) at fontScale=${act.resources.configuration.fontScale}"
                }
                val loc = IntArray(2)
                row.getLocationOnScreen(loc)
                check(loc[0] >= 0 && loc[0] + row.width <= screenWidth + 2) {
                    "Streaming quality row overflows horizontally: x=${loc[0]}, w=${row.width}, screenW=$screenWidth"
                }
                val desc = row.contentDescription?.toString().orEmpty()
                check(desc.contains("Server streaming quality") && desc.contains("Automatic")) {
                    "Unexpected contentDescription: $desc"
                }
            }

            // Exercise policy changes & confirm ReaderPreferences download settings stay independent.
            settings.setLiveTransportPolicy(LiveTransportPolicy.DATA_SAVER)
            check(settings.liveTransportPolicy() == LiveTransportPolicy.DATA_SAVER)
            settings.setLiveTransportPolicy(LiveTransportPolicy.HIGH_QUALITY)
            check(settings.liveTransportPolicy() == LiveTransportPolicy.HIGH_QUALITY)
            settings.setLiveTransportPolicy(LiveTransportPolicy.AUTOMATIC)
            check(settings.liveTransportPolicy() == LiveTransportPolicy.AUTOMATIC)
            check(prefs.showModelDownloadPopup == prevPopup && prefs.downloadConcurrency == prevConcurrency) {
                "Download preferences must remain independent of streaming quality"
            }

            // 2. Metered PCM-only under forced Data saver: deny -> 0 synth POSTs, accept -> 1 PCM POST.
            val origin = ReaderOrigin.parse("https://reader.avd.test:443/")
            val pcmOnlyVoice = ReaderVoice("v-pcm", "r-pcm", "ort-cpu", 24000, acceptsPreparedText = true, supportsOggOpus = false)
            val pcmOnlyCaps = ReaderCapabilities(2000, pcmOnlyVoice, null)
            val pcmPayload = ByteArray(480 * 2) { i -> if (i % 2 == 0) 0x10 else 0x01 }
            val pcmFixture = AvdCountedFixture(listOf(AvdReply.pcm(pcmPayload, recipe = "r-pcm")))
            val pcmApi = ReaderApiV1(origin, null, target, connect = pcmFixture::open)
            ReaderNetworkCostProvider.override = { NetworkCost.METERED }

            var blockedPlay = false
            try {
                pcmApi.streamBlock(
                    pcmOnlyCaps, "Перший абзац.", 1.0f, ReaderRequestCancellation(),
                    { it }, { true }, { true },
                    liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                    deviceHasOpusDecoder = { true },
                    allowMeteredPcmFallback = false,
                    onPcm = {},
                )
            } catch (e: ReaderApiException) {
                blockedPlay = e.problem == ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED
            }
            check(blockedPlay && pcmFixture.opusRequests == 0 && pcmFixture.pcmRequests == 0) {
                "Expected 0 synth POSTs when metered PCM fallback is denied (opus=${pcmFixture.opusRequests}, pcm=${pcmFixture.pcmRequests})"
            }

            var approvedTransport: EffectiveLiveTransport? = null
            val deliveredApproved = pcmApi.streamBlock(
                pcmOnlyCaps, "Перший абзац.", 1.0f, ReaderRequestCancellation(),
                { it }, { true }, { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                deviceHasOpusDecoder = { true },
                allowMeteredPcmFallback = true,
                onEffectiveTransport = { approvedTransport = it },
                onPcm = {},
            )
            check(deliveredApproved && pcmFixture.pcmRequests == 1 && pcmFixture.opusRequests == 0) {
                "Expected exactly 1 PCM POST after explicit metered consent"
            }
            val approved = checkNotNull(approvedTransport)
            check(approved.userApprovedMeteredFallback &&
                approved.shortLabel(en = true).contains("metered fallback")) {
                "Expected approved metered fallback disclosure, got ${approved.shortLabel(en = true)}"
            }

            // 3. Passage-boundary network switch during playback: UNMETERED_WIFI -> METERED -> UNMETERED_WIFI.
            val opusVoice = ReaderVoice(
                "v-opus", "r-opus", "ort-cpu", 24000,
                acceptsPreparedText = true, supportsOggOpus = true, opusProfile = ReaderOpusProfile(),
            )
            val opusCaps = ReaderCapabilities(2000, opusVoice, null)
            val preSkip = 312
            val packetFrames48k = 960
            val block1Opus = buildSyntheticOggOpus(preSkip, packetFrames48k, listOf(1, 2, 3, 4))
            val expectedBlock1Frames = ((4 * packetFrames48k) - preSkip) / 2
            val switchFixture = AvdCountedFixture(
                listOf(
                    AvdReply.pcm(pcmPayload, recipe = "r-opus"),
                    AvdReply.opus(block1Opus, recipe = "r-opus"),
                    AvdReply.pcm(pcmPayload, recipe = "r-opus"),
                ),
            )
            val switchApi = ReaderApiV1(
                origin, null, target,
                createOpusPacketDecoder = { AvdDeterministicOpusDecoder(packetFrames48k) },
                connect = switchFixture::open,
            )
            val blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Абзац нуль."),
                ReaderBlock(1, BlockType.PARAGRAPH, "Абзац один."),
                ReaderBlock(2, BlockType.PARAGRAPH, "Абзац два."),
            )
            val switchTransports = mutableListOf<LiveAudioFormat>()
            val completedFrames = mutableListOf<Pair<Int, Long>>()
            ReaderNetworkCostProvider.override = { NetworkCost.UNMETERED_WIFI }
            RemoteLiveBlockRunner.run(
                generation = 1L,
                isCurrent = { true },
                consentStillCurrent = { true },
                cancel = ReaderRequestCancellation(),
                blocks = blocks,
                startIdx = 0,
                sampleRate = 24_000,
                abLoopBounds = { -1 to -1 },
                streamBlock = { _, block, feed, setPauseMs ->
                    switchApi.streamBlock(
                        opusCaps, block.text, 1.0f, ReaderRequestCancellation(),
                        { it }, { true }, { true },
                        onPacedPause = setPauseMs,
                        liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                        deviceHasOpusDecoder = { true },
                        onEffectiveTransport = { switchTransports.add(it.format) },
                        onPcm = { chunk ->
                            feed(chunk)
                            if (block.index == 0) ReaderNetworkCostProvider.override = { NetworkCost.METERED }
                            if (block.index == 1) ReaderNetworkCostProvider.override = { NetworkCost.UNMETERED_WIFI }
                        },
                    )
                },
                onAudio = { _, _ -> },
                onBlockComplete = { idx, speechFrames, _ -> completedFrames.add(idx to speechFrames) },
                onChapterEnd = {},
            )
            check(switchTransports == listOf(LiveAudioFormat.PCM_S16LE, LiveAudioFormat.OGG_OPUS, LiveAudioFormat.PCM_S16LE)) {
                "Expected passage-boundary handoff PCM->OPUS->PCM, got $switchTransports"
            }
            check(completedFrames == listOf(0 to 480L, 1 to expectedBlock1Frames.toLong(), 2 to 480L)) {
                "Unexpected frame counts across network switch: $completedFrames"
            }

            // 4. Bounded Opus-only recovery AFTER positive AudioTrack playbackHeadPosition (> 0).
            val fullPackets = (1..40).toList() // ~800 ms at 24 kHz so AudioTrack fills buffer and advances head > 0
            val fullOpusStream = buildSyntheticOggOpus(preSkip, packetFrames48k, fullPackets, includeEos = true)
            val headBytesBeforeFault = buildSyntheticOggOpus(preSkip, packetFrames48k, fullPackets.take(30), includeEos = false)
            val expectedFullFrames = ((fullPackets.size * packetFrames48k) - preSkip) / 2
            val headObservedLatch = CountDownLatch(1)
            val observedHeadBeforeFault = AtomicLong(0L)
            val recoveryFixture = AvdCountedFixture(
                listOf(
                    AvdReply.opusPausedThenTruncated(headBytesBeforeFault, headObservedLatch, recipe = "r-opus"),
                    AvdReply.opus(fullOpusStream, recipe = "r-opus"),
                ),
            )
            val recoveryApi = ReaderApiV1(
                origin, null, target,
                createOpusPacketDecoder = { AvdDeterministicOpusDecoder(packetFrames48k) },
                connect = recoveryFixture::open,
            )
            val minBuf = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            val bufBytes = maxOf(minBuf, 4096 * 4)
            val minFramesToStartHead = (bufBytes / 4).toLong().coerceAtLeast(4800L)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(24_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            val trackStarted = AtomicBoolean(false)
            val totalWrittenToTrack = AtomicLong(0L)
            try {
                ReaderNetworkCostProvider.override = { NetworkCost.METERED }
                val recovered = recoveryApi.streamBlock(
                    opusCaps, "Тест відновлення потоку після запуску аудіотреку.", 1.0f, ReaderRequestCancellation(),
                    { it }, { true }, { true },
                    liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                    deviceHasOpusDecoder = { true },
                    onPcm = { chunk ->
                        if (trackStarted.compareAndSet(false, true)) {
                            track.play()
                        }
                        var off = 0
                        while (off < chunk.size) {
                            val w = track.write(chunk, off, chunk.size - off, AudioTrack.WRITE_BLOCKING)
                            check(w > 0) { "AudioTrack.write failed: $w" }
                            off += w
                            totalWrittenToTrack.addAndGet(w.toLong())
                        }
                        if (headObservedLatch.count > 0L && totalWrittenToTrack.get() >= minFramesToStartHead) {
                            val deadline = SystemClock.elapsedRealtime() + 3000L
                            while (SystemClock.elapsedRealtime() < deadline) {
                                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                if (head > 0L) {
                                    observedHeadBeforeFault.set(head)
                                    headObservedLatch.countDown()
                                    break
                                }
                                Thread.sleep(15)
                            }
                            if (headObservedLatch.count > 0L) headObservedLatch.countDown()
                        }
                    },
                )
                check(recovered) { "Expected bounded Opus recovery to succeed" }
                check(observedHeadBeforeFault.get() > 0L) {
                    "Expected positive AudioTrack playbackHeadPosition before fault (got ${observedHeadBeforeFault.get()})"
                }
                check(recoveryFixture.opusRequests == 2 && recoveryFixture.pcmRequests == 0) {
                    "Expected 2 Opus requests and 0 PCM retries (opus=${recoveryFixture.opusRequests}, pcm=${recoveryFixture.pcmRequests})"
                }
                check(totalWrittenToTrack.get() == expectedFullFrames.toLong()) {
                    "Expected exact canonical frame count $expectedFullFrames, got ${totalWrittenToTrack.get()}"
                }
                Log.i(
                    TAG,
                    "AVD_B02_VERIFIED fontScale=${act.resources.configuration.fontScale} " +
                        "audioTrackHeadBeforeFault=${observedHeadBeforeFault.get()} " +
                        "recoveredFrames=${totalWrittenToTrack.get()} opusReq=${recoveryFixture.opusRequests} pcmReq=${recoveryFixture.pcmRequests}",
                )
            } finally {
                runCatching { track.pause(); track.flush(); track.release() }
            }
        } finally {
            ReaderNetworkCostProvider.override = null
            settings.setLiveTransportPolicy(prevPolicy)
            prefs.appLanguage = prevLang
            settingsActivity?.let { act -> runOnMain(instrumentation) { act.finish() } }
        }
    }

    private fun runOnMain(instrumentation: Instrumentation, block: () -> Unit) {
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        instrumentation.runOnMainSync {
            try {
                block()
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        error.get()?.let { throw it }
    }

    private fun waitUntilMs(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
        error("Timed out after ${timeoutMs}ms waiting for UI condition")
    }

    private fun buildSyntheticOggOpus(
        preSkip48k: Int,
        packetFrames48k: Int,
        packetIds: List<Int>,
        includeEos: Boolean = true,
    ): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1; head[9] = 1
        head[10] = (preSkip48k and 0xFF).toByte(); head[11] = ((preSkip48k ushr 8) and 0xFF).toByte()
        head[12] = (24_000 and 0xFF).toByte(); head[13] = ((24_000 ushr 8) and 0xFF).toByte()
        val out = ByteArrayOutputStream()
        out.write(oggPage(0x02, 0L, head))
        out.write(oggPage(0x00, 0L, "OpusTags\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        var granule = 0L
        for ((idx, id) in packetIds.withIndex()) {
            granule += packetFrames48k
            val headerType = if (includeEos && idx == packetIds.lastIndex) 0x04 else 0x00
            val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(id).array()
            out.write(oggPage(headerType, granule, payload))
        }
        return out.toByteArray()
    }

    private fun oggPage(headerType: Int, granule: Long, payload: ByteArray): ByteArray {
        val out = ByteArray(27 + 1 + payload.size)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[4] = 0; out[5] = headerType.toByte()
        for (i in 0 until 8) out[6 + i] = ((granule ushr (8 * i)) and 0xFFL).toByte()
        out[26] = 1; out[27] = payload.size.toByte()
        payload.copyInto(out, 28)
        return out
    }

    private class AvdDeterministicOpusDecoder(private val framesPerPacket48k: Int) : OpusPacketDecoder {
        private var configured = false

        override fun configureAndStart(opusHead: ByteArray) {
            configured = true
        }

        override fun decodePacket(
            packet: ByteArray,
            cancel: ReaderRequestCancellation,
            onPcm48kBytes: (ByteArray, Int) -> Unit,
        ) {
            if (!configured) throw IOException("Decoder not configured")
            cancel.check()
            val id = if (packet.size >= 4) ByteBuffer.wrap(packet, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int else 1
            val pcmBytes = ByteArray(framesPerPacket48k * 2)
            for (i in 0 until framesPerPacket48k) {
                val sample = (sin((id * 31 + i) * 0.05) * 4000.0).toInt().toShort()
                pcmBytes[i * 2] = (sample.toInt() and 0xFF).toByte()
                pcmBytes[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
            }
            onPcm48kBytes(pcmBytes, pcmBytes.size)
        }

        override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
            cancel.check()
        }

        override fun close() = Unit
    }

    private class AvdReply(
        val mime: String,
        val format: String,
        val recipe: String,
        val bytes: ByteArray,
        val pauseBeforeTruncateLatch: CountDownLatch? = null,
    ) {
        companion object {
            fun pcm(bytes: ByteArray, recipe: String) = AvdReply("audio/pcm", "pcm_s16le", recipe, bytes)
            fun opus(bytes: ByteArray, recipe: String) = AvdReply("audio/ogg; codecs=opus", "ogg_opus", recipe, bytes)
            fun opusPausedThenTruncated(bytes: ByteArray, latch: CountDownLatch, recipe: String) =
                AvdReply("audio/ogg; codecs=opus", "ogg_opus", recipe, bytes, latch)
        }
    }

    private class AvdCountedFixture(private val replies: List<AvdReply>) {
        private val idx = AtomicInteger(0)
        var opusRequests = 0; private set
        var pcmRequests = 0; private set

        fun open(uri: URI): HttpsURLConnection {
            val reply = replies[idx.getAndIncrement()]
            val sent = ByteArrayOutputStream()
            return object : HttpsURLConnection(uri.toURL()) {
                private var counted = false
                private fun countOnce() {
                    if (counted) return
                    counted = true
                    if (sent.toString("UTF-8").contains(""""audioFormat":"ogg_opus"""")) opusRequests++ else pcmRequests++
                }
                override fun getOutputStream() = sent
                override fun getResponseCode(): Int { countOnce(); return 200 }
                override fun getInputStream(): InputStream {
                    countOnce()
                    val latch = reply.pauseBeforeTruncateLatch
                    return if (latch == null) ByteArrayInputStream(reply.bytes)
                    else object : InputStream() {
                        private val inner = ByteArrayInputStream(reply.bytes)
                        private var faulted = false
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n <= 0) -1 else b[0].toInt() and 0xFF
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = inner.read(b, off, len)
                            if (n >= 0) return n
                            if (!faulted) {
                                faulted = true
                                latch.await(4, TimeUnit.SECONDS)
                                throw IOException("Simulated mid-stream Ogg truncation after positive AudioTrack head")
                            }
                            return -1
                        }
                    }
                }
                override fun getHeaderField(name: String?): String? = when (name?.lowercase()) {
                    "content-type" -> reply.mime
                    "content-length" -> if (reply.pauseBeforeTruncateLatch == null) reply.bytes.size.toString() else null
                    "x-holos-text-mode" -> READER_PREPARED_TEXT_MODE
                    "x-holos-audio-format" -> reply.format
                    "x-holos-sample-rate" -> "24000"
                    "x-holos-channels" -> "1"
                    "x-holos-recipe" -> reply.recipe
                    else -> null
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "avd-fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate>? = null
            }
        }
    }
}
