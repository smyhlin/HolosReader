package com.holos.reader.remote

import com.holos.reader.tts.BlockTimingTrack
import com.holos.reader.tts.LiveTimedFrameDemuxInputStream
import com.holos.reader.tts.LiveTimingFrameParser
import com.holos.reader.tts.PlaybackTimingResolver
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.tts.TimingSource
import com.holos.reader.tts.UkrainianTextSpanMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Live Narration Timestamps & Word Alignment Audit (#222, HolosReaderServer #30).
 *
 * Covers PCM & Opus, 24/48 kHz, repeated words, expanded numbers, Ukrainian dates, combining accents,
 * mixed voices, explicit pauses, late seeks, cancel, post-start retry, wrong generation,
 * invalid/out-of-order timing, and old peer combinations with documented fallback.
 */
class LiveNarrationTimingTest {
    private val origin = ReaderOrigin.parse("https://live-timing.example.test:443/")

    private fun frameBytes(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = type.toByte()
        out[1] = ((payload.size ushr 24) and 0xFF).toByte()
        out[2] = ((payload.size ushr 16) and 0xFF).toByte()
        out[3] = ((payload.size ushr 8) and 0xFF).toByte()
        out[4] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }

    private fun pcmBytes(frames: Int, value: Short = 1000): ByteArray {
        val bb = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { bb.putShort(value) }
        return bb.array()
    }

    private fun oggPage(granulePos: Long, seqNo: Int, headerType: Int, packet: ByteArray): ByteArray {
        val segs = ArrayList<Int>()
        var rem = packet.size
        while (rem >= 255) {
            segs.add(255)
            rem -= 255
        }
        segs.add(rem)
        val hdr = ByteArray(27 + segs.size)
        hdr[0] = 'O'.code.toByte(); hdr[1] = 'g'.code.toByte(); hdr[2] = 'g'.code.toByte(); hdr[3] = 'S'.code.toByte()
        hdr[4] = 0
        hdr[5] = headerType.toByte()
        for (i in 0 until 8) hdr[6 + i] = ((granulePos ushr (i * 8)) and 0xFFL).toByte()
        // serial = 1
        hdr[14] = 1
        for (i in 0 until 4) hdr[18 + i] = ((seqNo ushr (i * 8)) and 0xFF).toByte()
        hdr[26] = segs.size.toByte()
        for (i in segs.indices) hdr[27 + i] = segs[i].toByte()
        val page = hdr + packet
        // Ogg CRC32 (poly 0x04c11db7, unreflected)
        var crc = 0
        for (b in page) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
            }
        }
        for (i in 0 until 4) page[22 + i] = ((crc ushr (i * 8)) and 0xFF).toByte()
        return page
    }

    private fun buildSyntheticOggOpus(preSkip48k: Int, inputRate: Int, totalTargetFrames: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = 1
        head[10] = (preSkip48k and 0xFF).toByte()
        head[11] = ((preSkip48k ushr 8) and 0xFF).toByte()
        head[12] = (inputRate and 0xFF).toByte()
        head[13] = ((inputRate ushr 8) and 0xFF).toByte()
        head[14] = ((inputRate ushr 16) and 0xFF).toByte()
        head[15] = ((inputRate ushr 24) and 0xFF).toByte()
        out.write(oggPage(0L, 0, 0x02, head))

        val tags = "OpusTags".toByteArray(Charsets.US_ASCII) + ByteArray(12)
        out.write(oggPage(0L, 1, 0x00, tags))

        val scale = 48000 / inputRate
        val target48k = preSkip48k.toLong() + totalTargetFrames.toLong() * scale
        val pktFrames48k = 960L // 20 ms
        val packetCount = ((target48k + pktFrames48k - 1L) / pktFrames48k).toInt().coerceAtLeast(1)
        for (i in 0 until packetCount) {
            val isLast = i == packetCount - 1
            val gpos = if (isLast) target48k else (i + 1) * pktFrames48k
            val payload = byteArrayOf(0xFC.toByte(), (i and 0xFF).toByte())
            out.write(oggPage(gpos, 2 + i, if (isLast) 0x04 else 0x00, payload))
        }
        return out.toByteArray()
    }

    private fun syntheticOpusPacketDecoder(): OpusPacketDecoder = object : OpusPacketDecoder {
        override fun configureAndStart(opusHead: ByteArray) {}
        override fun decodePacket(
            packet: ByteArray,
            cancel: ReaderRequestCancellation,
            onDecoded48k: (ByteArray, Int) -> Unit,
        ) {
            cancel.check()
            // Each 20ms packet emits 960 16-bit samples at 48 kHz
            val pcm48k = pcmBytes(960, 1200)
            onDecoded48k(pcm48k, pcm48k.size)
        }
        override fun finish(cancel: ReaderRequestCancellation, onDecoded48k: (ByteArray, Int) -> Unit) {}
        override fun close() {}
    }

    private fun timedVoice(
        voice: String = "holos-uk",
        recipe: String = "holos-fp32-speaker84-r4",
        rate: Int = 24000,
        granularity: TimingGranularity = TimingGranularity.SENTENCE,
        wireFormat: String? = TimingCapability.LIVE_WIRE_FORMAT_FRAMED_V1,
        supportsOpus: Boolean = true,
    ) = ReaderVoice(
        voice = voice,
        recipe = recipe,
        backend = "ort-cpu",
        sampleRate = rate,
        acceptsPreparedText = true,
        supportsOggOpus = supportsOpus,
        opusProfile = if (supportsOpus) ReaderOpusProfile(inputSampleRate = rate) else null,
        timing = TimingCapability(
            version = if (wireFormat != null || granularity != TimingGranularity.BLOCK) 1 else 0,
            granularity = granularity,
            wireFormat = wireFormat,
        ),
        narrationControls = ReaderNarrationControlsCapability(
            version = 1,
            recipe = READER_NARRATION_CONTROLS_RECIPE,
            supportsRate = true,
            supportsBreakMs = true,
        ),
    )

    private fun capsFor(
        live: ReaderVoice,
        adaptiveLive: List<ReaderVoice> = emptyList(),
        flashLive: ReaderVoice? = null,
    ) = ReaderCapabilities(
        maxTextCodePoints = 2000,
        live = live,
        offline = ReaderOfflineVoice(
            voice = live,
            cacheVersion = 2,
            pauseMs = 260,
            maxRequestBytes = 2 * 1024 * 1024,
            maxChapters = 256,
            maxBlocksPerChapter = 1024,
            maxSegmentsPerBlock = 16,
        ),
        adaptive = if (adaptiveLive.isNotEmpty()) {
            val byVoice = adaptiveLive.associateBy { it.voice }
            ReaderAdaptiveCatalog(byVoice, byVoice, "holos-adaptive-r4")
        } else {
            null
        },
        flashSr = flashLive?.let { ReaderFlashSrProfile(it.voice, it.recipe, it.recipe) },
        flashSrLiveVoice = flashLive,
        flashSrOfflineVoice = flashLive,
    )

    private fun mockTimedReply(
        body: ByteArray,
        voice: ReaderVoice,
        isOpus: Boolean,
        timed: Boolean = true,
        granularity: String = "sentence",
        textUnits: String = "utf16_prepared",
        flash: Boolean = false,
        controlRecipe: String? = null,
    ): MockHttpsReply {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = when {
            timed -> TimingCapability.LIVE_TIMED_MEDIA_TYPE
            isOpus -> "audio/ogg; codecs=opus"
            else -> "audio/pcm"
        }
        headers["X-Holos-Audio-Format"] = if (isOpus) "ogg_opus" else "pcm_s16le"
        headers["X-Holos-Sample-Rate"] = voice.sampleRate.toString()
        headers["X-Holos-Channels"] = "1"
        headers["X-Holos-Recipe"] = voice.recipe
        headers["X-Holos-Voice"] = voice.voice
        headers["X-Holos-Text-Mode"] = READER_PREPARED_TEXT_MODE
        if (flash) headers["X-Holos-Audio-Addons"] = READER_FLASH_SR
        if (controlRecipe != null) headers["X-Holos-Narration-Controls-Recipe"] = controlRecipe
        if (timed) {
            headers["X-Holos-Timing-Version"] = "1"
            headers["X-Holos-Timing-Granularity"] = granularity
            headers["X-Holos-Timing-Text-Units"] = textUnits
        }
        return MockHttpsReply(200, body, headers)
    }

    @Test
    fun pcm24kAnd48kFlashSrProjectRepeatedWordsDatesNumbersAccentsAndExplicitPause() {
        val original = "Крок за кроком, крок 22.08.2025 за 120₴! Сві\u0301тло веде нас."
        val prepared = readerNarrationSegments(original, 2000) { it }.single()
        val splitIdx = prepared.indexOf('!') + 1
        val sent1End = splitIdx
        val sent2Start = prepared.indexOf("Сві", splitIdx)
        val sent2End = prepared.length

        for (rate in listOf(24000, 48000)) {
            val scale = rate / 24000
            val s1End = 12000L * scale
            val s2Start = 14400L * scale // 100 ms inter-sentence gap
            val s2End = 24000L * scale
            val breakFrames = (rate * 300L) / 1000L // explicit 300 ms break

            val streamBytes = ByteArrayOutputStream().apply {
                write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes(s1End.toInt())))
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_SPAN,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":$rate,"utf16Start":0,"utf16End":$sent1End,"startFrame":0,"endFrame":$s1End}""".toByteArray(),
                    )
                )
                write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes((s2End - s1End + breakFrames).toInt())))
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_SPAN,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":$rate,"utf16Start":$sent2Start,"utf16End":$sent2End,"startFrame":$s2Start,"endFrame":$s2End}""".toByteArray(),
                    )
                )
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_END,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":$rate,"speechFrames":$s2End,"breakFrames":$breakFrames,"totalFrames":${s2End + breakFrames},"spanCount":2}""".toByteArray(),
                    )
                )
            }.toByteArray()

            val voice = timedVoice(
                recipe = if (rate == 48000) "holos-fp32-speaker84-flashsr-pcm16-r3" else "holos-fp32-speaker84-r4",
                rate = rate,
                supportsOpus = false,
            )
            val ctrl = ReaderNarrationControl(breakMs = 300)
            val reply = mockTimedReply(
                streamBytes, voice, isOpus = false, flash = (rate == 48000),
                controlRecipe = ctrl.expectedLiveRecipe(),
            )
            val api = ReaderApiV1(origin, "tok") { reply }
            val tracks = ArrayList<BlockTimingTrack>()
            var totalPcm = 0L
            val flashProfile = if (rate == 48000) ReaderFlashSrProfile(voice.voice, voice.recipe, voice.recipe) else null
            val caps = if (rate == 48000) capsFor(timedVoice(rate = 24000, supportsOpus = false), flashLive = voice) else capsFor(voice)

            api.streamBlock(
                capabilities = caps,
                text = original,
                speed = 1.0f,
                cancel = ReaderRequestCancellation { false },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                flashSr = flashProfile,
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                narrationControl = ctrl,
                onLiveBlockTiming = { tracks.add(it) },
                onPcm = { totalPcm += it.size },
            )

            assertTrue("sent liveTimingVersion:1", reply.sentBody().contains(""""liveTimingVersion":1"""))
            assertEquals(s2End + breakFrames, totalPcm)
            // Real-time incremental updates: first after span 1, then span 2, then final TIMING_END
            assertTrue("expected incremental real-time timing updates", tracks.size >= 3)
            assertEquals(TimingGranularity.BLOCK, tracks.first().granularity)
            assertEquals(1, tracks.first { it.spans.isNotEmpty() }.spans.size)

            val finalTrack = tracks.last()
            assertEquals(TimingGranularity.SENTENCE, finalTrack.granularity)
            assertEquals(TimingSource.VALIDATED_SENTENCE, TimingSource.forTrack(finalTrack, true))
            assertEquals(s2End, finalTrack.speechFrames) // excludes explicit 300 ms break
            assertEquals(2, finalTrack.spans.size)

            // Verify projected utf16_original ranges match authored text (date + number + combining accent!)
            val origS1 = original.substring(finalTrack.spans[0].utf16Start, finalTrack.spans[0].utf16End)
            val origS2 = original.substring(finalTrack.spans[1].utf16Start, finalTrack.spans[1].utf16End)
            assertEquals("Крок за кроком, крок 22.08.2025 за 120₴!", origS1)
            assertEquals("Сві\u0301тло веде нас.", origS2)

            // Late seek checks: sentence 1, inter-sentence gap, sentence 2, and explicit break silence
            val h1 = PlaybackTimingResolver.resolveAtBlockElapsed(finalTrack, 0, 0L)
            assertEquals(finalTrack.spans[0].utf16Start, h1.wordStart)
            val hGap = PlaybackTimingResolver.resolveAtBlockElapsed(finalTrack, 0, s1End + 10)
            assertNull(hGap.wordStart)
            val h2 = PlaybackTimingResolver.resolveAtBlockElapsed(finalTrack, 0, s2Start)
            assertEquals(finalTrack.spans[1].utf16Start, h2.wordStart)
            val hBreak = PlaybackTimingResolver.resolveAtBlockElapsed(finalTrack, 0, s2End + 100)
            assertNull("highlight clears during explicit breakMs pause", hBreak.wordStart)
        }
    }

    @Test
    fun opus24kAnd48kTrimPreSkipAndEndPaddingToExactFrameZero() {
        val original = "Перше речення. Друге речення."
        val prepared = readerNarrationSegments(original, 2000) { it }.single()
        val s1EndU16 = prepared.indexOf('.') + 1
        val s2StartU16 = prepared.indexOf("Друге")
        val preSkip48k = 312

        for (rate in listOf(24000, 48000)) {
            val scale = rate / 24000
            val speechFrames = 14400 * scale
            val ogg = buildSyntheticOggOpus(preSkip48k, rate, speechFrames)
            val split1 = ogg.size / 2

            val framed = ByteArrayOutputStream().apply {
                write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, ogg.copyOfRange(0, split1)))
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_SPAN,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":$rate,"utf16Start":0,"utf16End":$s1EndU16,"startFrame":0,"endFrame":${6000 * scale}}""".toByteArray(),
                    )
                )
                write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, ogg.copyOfRange(split1, ogg.size)))
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_SPAN,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":$rate,"utf16Start":$s2StartU16,"utf16End":${prepared.length},"startFrame":${8400 * scale},"endFrame":$speechFrames}""".toByteArray(),
                    )
                )
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_END,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":$rate,"speechFrames":$speechFrames,"breakFrames":0,"totalFrames":$speechFrames,"spanCount":2,"preSkip48k":$preSkip48k,"opusOutputSampleRate":48000}""".toByteArray(),
                    )
                )
            }.toByteArray()

            val voice = timedVoice(rate = rate, supportsOpus = true)
            val reply = mockTimedReply(framed, voice, isOpus = true)
            val api = ReaderApiV1(origin, "tok", createOpusPacketDecoder = { syntheticOpusPacketDecoder() }) { reply }
            var lastTrack: BlockTimingTrack? = null
            var decodedFrames = 0L

            api.streamBlock(
                capabilities = capsFor(voice),
                text = original,
                speed = 1.0f,
                cancel = ReaderRequestCancellation { false },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                onLiveBlockTiming = { lastTrack = it },
                onPcm = { decodedFrames += it.size },
            )

            assertEquals("Opus pre-skip & end-padding trimmed to exact presentation frames", speechFrames.toLong(), decodedFrames)
            val tr = requireNotNull(lastTrack)
            assertEquals(TimingGranularity.SENTENCE, tr.granularity)
            assertEquals(0L, tr.spans[0].startFrame)
            assertEquals(speechFrames.toLong(), tr.spans[1].endFrame)
            assertEquals(speechFrames.toLong(), tr.speechFrames)
        }
    }

    @Test
    fun opusPostStartRetryDeduplicatesSpansAndPreservesExactTimeline() {
        val original = "Перше речення. Друге речення."
        val prepared = readerNarrationSegments(original, 2000) { it }.single()
        val s1EndU16 = prepared.indexOf('.') + 1
        val s2StartU16 = prepared.indexOf("Друге")
        val preSkip48k = 312
        val speechFrames = 14400
        val fullOgg = buildSyntheticOggOpus(preSkip48k, 24000, speechFrames)

        // Attempt 1: truncated mid-stream after emitting first audio chunk + span 1 (triggers post-start Opus retry)
        val truncatedFramed = ByteArrayOutputStream().apply {
            write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, fullOgg.copyOfRange(0, (fullOgg.size * 2) / 3)))
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":0,"utf16End":$s1EndU16,"startFrame":0,"endFrame":6000}""".toByteArray(),
                )
            )
        }.toByteArray()

        // Attempt 2: full stream succeeds
        val fullFramed = ByteArrayOutputStream().apply {
            write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, fullOgg))
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":0,"utf16End":$s1EndU16,"startFrame":0,"endFrame":6000}""".toByteArray(),
                )
            )
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":$s2StartU16,"utf16End":${prepared.length},"startFrame":8400,"endFrame":14400}""".toByteArray(),
                )
            )
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_END,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"speechFrames":14400,"breakFrames":0,"totalFrames":14400,"spanCount":2,"preSkip48k":$preSkip48k,"opusOutputSampleRate":48000}""".toByteArray(),
                )
            )
        }.toByteArray()

        val voice = timedVoice(rate = 24000, supportsOpus = true)
        var attempts = 0
        val api = ReaderApiV1(origin, "tok", createOpusPacketDecoder = { syntheticOpusPacketDecoder() }) {
            attempts++
            if (attempts == 1) mockTimedReply(truncatedFramed, voice, isOpus = true)
            else mockTimedReply(fullFramed, voice, isOpus = true)
        }
        var lastTrack: BlockTimingTrack? = null
        var decodedFrames = 0L

        api.streamBlock(
            capabilities = capsFor(voice),
            text = original,
            speed = 1.0f,
            cancel = ReaderRequestCancellation { false },
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
            networkCost = { NetworkCost.METERED },
            deviceHasOpusDecoder = { true },
            onLiveBlockTiming = { lastTrack = it },
            onPcm = { decodedFrames += it.size },
        )

        assertEquals(2, attempts)
        assertEquals(speechFrames.toLong(), decodedFrames)
        val tr = requireNotNull(lastTrack)
        assertEquals(TimingGranularity.SENTENCE, tr.granularity)
        assertEquals("retry must not duplicate spans", 2, tr.spans.size)
        assertEquals(0L, tr.spans[0].startFrame)
        assertEquals(6000L, tr.spans[0].endFrame)
        assertEquals(8400L, tr.spans[1].startFrame)
        assertEquals(14400L, tr.spans[1].endFrame)
    }

    @Test
    fun mixedVoicesAccountForRoleSwitchPauseAcrossSegments() {
        val original = "Автор пише. [СИСТЕМА] Нагорода 3."
        val narrator = timedVoice(voice = "holos-uk", recipe = "holos-fp32-speaker84-r4", supportsOpus = false)
        val dialogue = timedVoice(voice = "holos-uk-speaker43", recipe = "holos-fp32-speaker43-r4", supportsOpus = false)
        val caps = capsFor(narrator, adaptiveLive = listOf(narrator, dialogue))
        val plan = ReaderAdaptivePlan(
            voiceIds = listOf(narrator.voice, dialogue.voice, dialogue.voice),
            liveRecipes = listOf(narrator.recipe, dialogue.recipe, dialogue.recipe),
            offlineRecipes = listOf(narrator.recipe, dialogue.recipe, dialogue.recipe),
            offlineRecipe = "holos-adaptive-r4",
            liveRate = 24000,
            offlineRate = 24000,
        )
        val segs = plan.segments(original, 2000, offline = false) { it }
        assertTrue("expected mixed voice segments with distinct voices", segs.map { it.voice }.distinct().size >= 2)

        val rolePauseFrames = (24000 * 135) / 1000 // 3240 frames
        var callIdx = 0
        val api = ReaderApiV1(origin, "tok") {
            val seg = segs[callIdx++]
            val v = if (seg.voice == narrator.voice) narrator else dialogue
            val segFrames = 7200
            val body = ByteArrayOutputStream().apply {
                write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes(segFrames)))
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_SPAN,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":0,"utf16End":${seg.text.length},"startFrame":0,"endFrame":$segFrames}""".toByteArray(),
                    )
                )
                write(
                    frameBytes(
                        TimingCapability.LIVE_FRAME_TIMING_END,
                        """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"speechFrames":$segFrames,"breakFrames":0,"totalFrames":$segFrames,"spanCount":1}""".toByteArray(),
                    )
                )
            }.toByteArray()
            mockTimedReply(body, v, isOpus = false)
        }

        var lastTrack: BlockTimingTrack? = null
        var emittedFrames = 0L
        api.streamBlock(
            capabilities = caps,
            text = original,
            speed = 1.0f,
            cancel = ReaderRequestCancellation { false },
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            adaptivePlan = plan,
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            onRoleSwitchPause = { emittedFrames += rolePauseFrames },
            onLiveBlockTiming = { lastTrack = it },
            onPcm = { emittedFrames += it.size },
        )

        val tr = requireNotNull(lastTrack)
        assertEquals(TimingGranularity.SENTENCE, tr.granularity)
        assertEquals(segs.size, tr.spans.size)
        assertEquals(0L, tr.spans[0].startFrame)
        assertEquals(7200L, tr.spans[0].endFrame)
        assertEquals(7200L + rolePauseFrames, tr.spans[1].startFrame)
        assertEquals(7200L + rolePauseFrames + 7200L, tr.spans[1].endFrame)
    }

    @Test
    fun invalidOutOfOrderOrMismatchedTimingDowngradesToBlockOnlyWithoutDroppingAudio() {
        val original = "Перше речення. Друге речення."
        val prepared = readerNarrationSegments(original, 2000) { it }.single()
        val s1End = prepared.indexOf('.') + 1
        val s2Start = prepared.indexOf("Друге")

        // Out-of-order second span (startFrame 4000 < previous endFrame 6000)
        val outOfOrder = ByteArrayOutputStream().apply {
            write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes(12000)))
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":0,"utf16End":$s1End,"startFrame":0,"endFrame":6000}""".toByteArray(),
                )
            )
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":$s2Start,"utf16End":${prepared.length},"startFrame":4000,"endFrame":12000}""".toByteArray(),
                )
            )
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_END,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"speechFrames":12000,"breakFrames":0,"totalFrames":12000,"spanCount":2}""".toByteArray(),
                )
            )
        }.toByteArray()

        val voice = timedVoice(supportsOpus = false)
        val api = ReaderApiV1(origin, "tok") { mockTimedReply(outOfOrder, voice, isOpus = false) }
        var lastTrack: BlockTimingTrack? = null
        var pcmFrames = 0L

        api.streamBlock(
            capabilities = capsFor(voice),
            text = original,
            speed = 1.0f,
            cancel = ReaderRequestCancellation { false },
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            onLiveBlockTiming = { lastTrack = it },
            onPcm = { pcmFrames += it.size },
        )

        assertEquals("audio must still complete cleanly", 12000L, pcmFrames)
        val tr = requireNotNull(lastTrack)
        assertEquals(TimingGranularity.BLOCK, tr.granularity)
        assertTrue(tr.spans.isEmpty())
        assertEquals(TimingSource.BLOCK_ONLY, TimingSource.forTrack(tr, hasEstimatedTimeline = true))
    }

    @Test
    fun oldServerAndBlockOnlyServerFallBackCleanlyWithoutLiveTimingOptIn() {
        val original = "Старий сервер без живих міток."
        val legacyVoice = timedVoice(
            granularity = TimingGranularity.BLOCK,
            wireFormat = null,
            supportsOpus = false,
        )
        val supertonicVoice = timedVoice(
            voice = "supertonic-f1",
            recipe = "supertonic-3-f1-r1",
            rate = 44100,
            granularity = TimingGranularity.BLOCK,
            wireFormat = TimingCapability.LIVE_WIRE_FORMAT_FRAMED_V1,
            supportsOpus = false,
        )
        assertFalse(legacyVoice.timing.supportsLiveFramedTiming)
        assertFalse(supertonicVoice.timing.supportsLiveFramedTiming)

        for (v in listOf(legacyVoice, supertonicVoice)) {
            val reply = mockTimedReply(pcmBytes(4800), v, isOpus = false, timed = false)
            val api = ReaderApiV1(origin, "tok") { reply }
            var callbackInvoked = false
            var frames = 0L
            api.streamBlock(
                capabilities = capsFor(v),
                text = original,
                speed = 1.0f,
                cancel = ReaderRequestCancellation { false },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                onLiveBlockTiming = { callbackInvoked = true },
                onPcm = { frames += it.size },
            )
            assertFalse("must not send liveTimingVersion to legacy/block-only peer", reply.sentBody().contains("liveTimingVersion"))
            assertFalse("no live track emitted -> falls back to ESTIMATED_FALLBACK", callbackInvoked)
            assertEquals(4800L, frames)
            assertEquals(TimingSource.ESTIMATED_FALLBACK, TimingSource.forTrack(null, hasEstimatedTimeline = true))
        }
    }

    @Test
    fun cancelAndWrongGenerationNeverPublishStaleLiveTiming() {
        val original = "Перше речення. Друге речення."
        val activeGen = AtomicLong(1L)
        val cancelled = AtomicBoolean(false)
        val publishedForGen1 = ArrayList<BlockTimingTrack>()

        val body = ByteArrayOutputStream().apply {
            write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes(4800)))
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":0,"utf16End":14,"startFrame":0,"endFrame":4800}""".toByteArray(),
                )
            )
            write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes(4800)))
        }.toByteArray()

        val voice = timedVoice(supportsOpus = false)
        val api = ReaderApiV1(origin, "tok") { mockTimedReply(body, voice, isOpus = false) }
        val staleGen = 1L

        assertThrows(InterruptedIOException::class.java) {
            api.streamBlock(
                capabilities = capsFor(voice),
                text = original,
                speed = 1.0f,
                cancel = ReaderRequestCancellation { cancelled.get() },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                onLiveBlockTiming = { tr ->
                    if (activeGen.get() == staleGen) publishedForGen1.add(tr)
                },
                onPcm = {
                    // Simulate generation advance + cancel mid-stream
                    activeGen.set(2L)
                    cancelled.set(true)
                },
            )
        }
        assertTrue("wrong generation must not publish stale live spans", publishedForGen1.all { it.spans.isEmpty() })
    }

    @Test
    fun timingCapabilityParsesWireFormatAndParserRejectsMalformedFrames() {
        val cap = TimingCapability.fromMap(
            mapOf(
                "version" to java.math.BigDecimal(1),
                "granularity" to "sentence",
                "wireFormat" to "framed-v1",
            )
        )
        assertTrue(cap.supportsLiveFramedTiming)
        assertEquals("framed-v1", cap.wireFormat)

        assertNull(LiveTimingFrameParser.parseSpan("{not json"))
        assertNull(LiveTimingFrameParser.parseSpan("""{"version":2,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"utf16Start":0,"utf16End":5,"startFrame":0,"endFrame":100}"""))
        assertNull(LiveTimingFrameParser.parseEnd("""{"version":1,"granularity":"sentence","textUnits":"utf16_prepared","sampleRate":24000,"speechFrames":100,"breakFrames":50,"totalFrames":999,"spanCount":1}"""))

        // Unknown frame type fails demux cleanly
        val badStream = LiveTimedFrameDemuxInputStream(
            raw = ByteArrayInputStream(frameBytes(0x7F, byteArrayOf(1, 2))),
            onSpanFrame = {},
            onEndFrame = {},
        )
        assertThrows(IOException::class.java) { badStream.read() }
    }

    private class MockHttpsReply(
        private val code: Int,
        private val body: ByteArray,
        private val headers: Map<String, String>,
    ) : HttpsURLConnection(URI("https://live-timing.example.test/v1/synthesize").toURL()) {
        private val sent = ByteArrayOutputStream()
        fun sentBody(): String = sent.toString("UTF-8")
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = code
        override fun getOutputStream() = sent
        override fun getInputStream() = ByteArrayInputStream(body)
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun getContentLengthLong(): Long = -1L
        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
