package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.BlockTimingTrack
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.tts.resolveEmotionPcmLiveTransport
import com.holos.reader.ui.resolveRemotePreviewPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

class LaneELivePlayTest {

    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")
    private val token = "test-bearer-token-123456"

    private class FakeHttpsConnection(
        uri: URI,
        private val onExecute: (method: String, path: String, body: ByteArray, headers: Map<String, String>) -> FakeResponse,
    ) : HttpsURLConnection(URL(uri.toString())) {
        private val reqBody = ByteArrayOutputStream()
        private val reqHeaders = LinkedHashMap<String, String>()
        private var executed: FakeResponse? = null

        private fun ensureExecuted(): FakeResponse {
            executed?.let { return it }
            val resp = onExecute(requestMethod ?: "GET", url.path, reqBody.toByteArray(), reqHeaders)
            executed = resp
            return resp
        }

        override fun setRequestProperty(key: String, value: String) {
            reqHeaders[key] = value
        }

        override fun getOutputStream(): OutputStream = reqBody
        override fun getResponseCode(): Int = ensureExecuted().status
        override fun getContentType(): String? = ensureExecuted().headers["Content-Type"]
        override fun getContentLengthLong(): Long = ensureExecuted().body.size.toLong()
        override fun getHeaderField(name: String?): String? =
            ensureExecuted().headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override fun getInputStream(): InputStream = ensureExecuted().inputStream()
        override fun getErrorStream(): InputStream? = ByteArrayInputStream(ensureExecuted().body)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    private data class FakeResponse(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = byteArrayOf(),
        val streamFactory: (() -> InputStream)? = null,
    ) {
        fun inputStream(): InputStream = streamFactory?.invoke() ?: ByteArrayInputStream(body)
    }

    private fun pcmBytes(frames: Int): ByteArray {
        val out = ByteArray(frames * 2)
        for (i in 0 until frames) {
            val s = ((i % 32) * 100).toShort()
            out[2 * i] = (s.toInt() and 0xff).toByte()
            out[2 * i + 1] = ((s.toInt() shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun frameBytes(type: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(type.toByte())
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    private fun buildMinimalOggOpus(packetCount: Int, sampleRate: Int = 24000, preSkip: Int = 0): ByteArray {
        fun crc32Ogg(data: ByteArray): Int {
            var crc = 0
            for (b in data) {
                crc = crc xor ((b.toInt() and 0xff) shl 24)
                repeat(8) {
                    crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
                }
            }
            return crc
        }

        fun oggPage(headerType: Int, granule: Long, seq: Int, packets: List<ByteArray>): ByteArray {
            val segs = ByteArrayOutputStream()
            val body = ByteArrayOutputStream()
            for (pkt in packets) {
                var rem = pkt.size
                while (rem >= 255) {
                    segs.write(255)
                    rem -= 255
                }
                segs.write(rem)
                body.write(pkt)
            }
            val segBytes = segs.toByteArray()
            val bodyBytes = body.toByteArray()
            val page = ByteBuffer.allocate(27 + segBytes.size + bodyBytes.size).order(ByteOrder.LITTLE_ENDIAN)
            page.put("OggS".toByteArray())
            page.put(0) // version
            page.put(headerType.toByte())
            page.putLong(granule)
            page.putInt(1) // serial
            page.putInt(seq)
            page.putInt(0) // crc placeholder
            page.put(segBytes.size.toByte())
            page.put(segBytes)
            page.put(bodyBytes)
            val arr = page.array()
            val crc = crc32Ogg(arr)
            ByteBuffer.wrap(arr, 22, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc)
            return arr
        }

        val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray())
            put(1) // version
            put(1) // channels
            putShort(preSkip.toShort())
            putInt(sampleRate)
            putShort(0) // gain
            put(0) // mapping
        }.array()
        val opusTags = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray())
            putInt(0)
            putInt(0)
        }.array()

        val out = ByteArrayOutputStream()
        out.write(oggPage(0x02, 0L, 0, listOf(opusHead)))
        out.write(oggPage(0x00, 0L, 1, listOf(opusTags)))
        for (i in 0 until packetCount) {
            val isLast = i == packetCount - 1
            val granule = ((i + 1) * 960L) + preSkip
            out.write(oggPage(if (isLast) 0x04 else 0x00, granule, 2 + i, listOf(byteArrayOf(0x01, i.toByte()))))
        }
        return out.toByteArray()
    }

    @Test
    fun r348_emotionPcmLiveTransportBlocksOnMeteredDataSaverUnlessApproved() {
        try {
            resolveEmotionPcmLiveTransport(
                policy = LiveTransportPolicy.DATA_SAVER,
                networkCost = NetworkCost.METERED,
                allowMeteredPcmFallback = false,
            )
            fail("Expected OPUS_DATA_SAVER_BLOCKED for PCM-only emotion Play under metered Data Saver")
        } catch (e: ReaderApiException) {
            assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, e.problem)
        }

        val wifi = resolveEmotionPcmLiveTransport(
            policy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.UNMETERED_WIFI,
            allowMeteredPcmFallback = false,
        )
        assertEquals(LiveAudioFormat.PCM_S16LE, wifi.format)
        assertEquals(EMOTION_LAB_RATE, wifi.sampleRate)

        val approved = resolveEmotionPcmLiveTransport(
            policy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.METERED,
            allowMeteredPcmFallback = true,
        )
        assertEquals(LiveAudioFormat.PCM_S16LE, approved.format)
        assertTrue(approved.userApprovedMeteredFallback)
    }

    @Test
    fun r352_postStartOpusBusyHonorsRetryAfterWithoutPcmFallback() {
        val oggFull = buildMinimalOggOpus(packetCount = 3, sampleRate = 24000, preSkip = 0)
        val oggTruncated = oggFull.copyOf(oggFull.size - 15)
        val attempts = AtomicInteger(0)
        val pcmRequests = AtomicInteger(0)
        var sleptMs = 0L

        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-r1",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 24000),
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = voice, offline = null)

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            createOpusPacketDecoder = {
                object : OpusPacketDecoder {
                    override fun configureAndStart(opusHead: ByteArray) {}
                    override fun decodePacket(
                        packet: ByteArray,
                        cancel: ReaderRequestCancellation,
                        onPcm48kBytes: (ByteArray, Int) -> Unit,
                    ) {
                        val bytes = pcmBytes(960)
                        onPcm48kBytes(bytes, bytes.size)
                    }
                    override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {}
                    override fun close() {}
                }
            },
            sleepMillis = { ms -> sleptMs += ms },
            connect = { uri ->
                FakeHttpsConnection(uri) { _, _, body, _ ->
                    val reqStr = body.decodeToString()
                    if (!reqStr.contains("ogg_opus")) pcmRequests.incrementAndGet()
                    when (attempts.incrementAndGet()) {
                        1 -> FakeResponse(
                            status = 200,
                            headers = mapOf(
                                "Content-Type" to "audio/ogg; codecs=opus",
                                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                                "X-Holos-Audio-Format" to "ogg_opus",
                                "X-Holos-Sample-Rate" to "24000",
                                "X-Holos-Channels" to "1",
                                "X-Holos-Recipe" to "holos-r1",
                            ),
                            streamFactory = {
                                object : InputStream() {
                                    private var pos = 0
                                    override fun read(): Int {
                                        if (pos >= oggTruncated.size) throw IOException("simulated mid-stream drop")
                                        return oggTruncated[pos++].toInt() and 0xff
                                    }
                                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                                        if (pos >= oggTruncated.size) throw IOException("simulated mid-stream drop")
                                        val n = minOf(len, oggTruncated.size - pos)
                                        System.arraycopy(oggTruncated, pos, b, off, n)
                                        pos += n
                                        return n
                                    }
                                }
                            },
                        )
                        2 -> FakeResponse(
                            status = 503,
                            headers = mapOf(
                                "Content-Type" to "application/json",
                                "Retry-After" to "2",
                            ),
                            body = """{"error":"synthesis_busy"}""".toByteArray(),
                        )
                        else -> FakeResponse(
                            status = 200,
                            headers = mapOf(
                                "Content-Type" to "audio/ogg; codecs=opus",
                                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                                "X-Holos-Audio-Format" to "ogg_opus",
                                "X-Holos-Sample-Rate" to "24000",
                                "X-Holos-Channels" to "1",
                                "X-Holos-Recipe" to "holos-r1",
                            ),
                            body = oggFull,
                        )
                    }
                }
            },
        )

        var totalFrames = 0
        val ok = api.streamBlock(
            capabilities = caps,
            text = "Привіт світе.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = { NetworkCost.METERED },
            deviceHasOpusDecoder = { true },
            onPcm = { chunk -> totalFrames += chunk.size },
        )

        assertTrue(ok)
        assertEquals(3, attempts.get())
        assertEquals(0, pcmRequests.get())
        assertEquals(2000L, sleptMs)
        // 3 packets * 480 frames at 24kHz (960 @ 48kHz decimated 2:1) = 1440 frames without duplication
        assertEquals(1440, totalFrames)
    }

    @Test
    fun r353_liveTimingMismatchedTextUnitsOrGranularityDowngradesToBlockWhileAudioPlays() {
        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-r1",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = false,
            timing = TimingCapability(
                version = 1,
                granularity = TimingGranularity.SENTENCE,
                wireFormat = TimingCapability.LIVE_WIRE_FORMAT_FRAMED_V1,
            ),
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = voice, offline = null)
        val text = "Перше речення."
        val streamBytes = ByteArrayOutputStream().apply {
            write(frameBytes(TimingCapability.LIVE_FRAME_AUDIO, pcmBytes(1200)))
            // Wrong textUnits: utf16_original instead of utf16_prepared
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_SPAN,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_original","sampleRate":24000,"utf16Start":0,"utf16End":${text.length},"startFrame":0,"endFrame":1200}""".toByteArray(),
                ),
            )
            write(
                frameBytes(
                    TimingCapability.LIVE_FRAME_TIMING_END,
                    """{"version":1,"granularity":"sentence","textUnits":"utf16_original","sampleRate":24000,"speechFrames":1200,"breakFrames":0,"totalFrames":1200,"spanCount":1}""".toByteArray(),
                ),
            )
        }.toByteArray()

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { _, _, _, _ ->
                    FakeResponse(
                        status = 200,
                        headers = mapOf(
                            "Content-Type" to TimingCapability.LIVE_TIMED_MEDIA_TYPE,
                            "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                            "X-Holos-Audio-Format" to "pcm_s16le",
                            "X-Holos-Sample-Rate" to "24000",
                            "X-Holos-Channels" to "1",
                            "X-Holos-Recipe" to "holos-r1",
                            "X-Holos-Timing-Version" to "1",
                            "X-Holos-Timing-Granularity" to "sentence",
                        ),
                        body = streamBytes,
                    )
                }
            },
        )

        var frames = 0
        val tracks = mutableListOf<BlockTimingTrack>()
        val ok = api.streamBlock(
            capabilities = caps,
            text = text,
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            onLiveBlockTiming = { tracks.add(it) },
            onPcm = { frames += it.size },
        )

        assertTrue(ok)
        assertEquals(1200, frames)
        assertTrue(tracks.isNotEmpty())
        assertEquals(TimingGranularity.BLOCK, tracks.last().granularity)
        assertTrue(tracks.last().spans.isEmpty())
    }

    @Test
    fun r364_supertonicPreviewSelectsMixed48kOpusRecipeInDataSaver() {
        val supertonic44k = ReaderVoice(
            voice = "supertonic-en",
            recipe = "supertonic-44k-r1",
            backend = "ort-cpu",
            sampleRate = 44100,
            acceptsPreparedText = true,
            supportsOggOpus = false,
        )
        val supertonicMixed48k = ReaderVoice(
            voice = "supertonic-en",
            recipe = "supertonic-mixed-48k-r1",
            backend = "ort-cpu",
            sampleRate = 48000,
            acceptsPreparedText = true,
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 48000),
        )
        val holos24k = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-24k-r1",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 24000),
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = holos24k,
            offline = null,
            adaptive = ReaderAdaptiveCatalog(
                live = mapOf("holos-uk" to holos24k, "supertonic-en" to supertonic44k),
                offline = mapOf("holos-uk" to holos24k, "supertonic-en" to supertonic44k),
                offlineRecipe = "adaptive-offline-r1",
            ),
            mixedVoices = ReaderAdaptiveCatalog(
                live = mapOf("holos-uk" to holos24k.copy(sampleRate = 48000), "supertonic-en" to supertonicMixed48k),
                offline = mapOf("holos-uk" to holos24k.copy(sampleRate = 48000), "supertonic-en" to supertonicMixed48k),
                offlineRecipe = "mixed-offline-r1",
            ),
        )

        val (dataSaverPlan, dataSaverFlash) = resolveRemotePreviewPlan(
            caps = caps,
            voice = "supertonic-en",
            flashRequested = false,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
        )
        assertNull(dataSaverFlash)
        assertNotNull(dataSaverPlan)
        assertEquals(48000, dataSaverPlan!!.liveRate)
        assertEquals("supertonic-mixed-48k-r1", dataSaverPlan.liveRecipes[0])

        val (autoPlan, _) = resolveRemotePreviewPlan(
            caps = caps,
            voice = "supertonic-en",
            flashRequested = false,
            liveTransportPolicy = LiveTransportPolicy.AUTOMATIC,
        )
        assertNotNull(autoPlan)
        assertEquals(44100, autoPlan!!.liveRate)
    }

    @Test
    fun r381_emotionSaveBlocksPcmOnlyJobUnderMeteredDataSaverBeforeSubmit() {
        val emotionProfile = ReaderEmotionProfile.research
        val primaryVoice = emotionProfile.voices.keys.first()
        val primaryRecipe = emotionProfile.voices.getValue(primaryVoice)
        val voicesJson = emotionProfile.voices.entries.joinToString(",") { (v, r) ->
            """{"voice":"$v","recipe":"$r","backend":"ort-cpu"}"""
        }
        val submitCalls = AtomicInteger(0)
        val capsJson = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": {
                "voice": "$primaryVoice",
                "recipe": "$primaryRecipe",
                "backend": "ort-cpu",
                "sampleRate": $EMOTION_LAB_RATE,
                "channels": 1,
                "format": "pcm_s16le",
                "textModes": ["$READER_PREPARED_TEXT_MODE"]
              },
              "offline": {
                "voice": "$primaryVoice",
                "recipe": "$primaryRecipe",
                "backend": "ort-cpu",
                "sampleRate": $EMOTION_LAB_RATE,
                "channels": 1,
                "format": "pcm_s16le",
                "cacheVersion": 2,
                "pauseMs": 260,
                "maxRequestBytes": 2097152,
                "maxChapters": 256,
                "maxBlocksPerChapter": 64,
                "maxSegmentsPerBlock": 16,
                "textModes": ["$READER_PREPARED_TEXT_MODE"]
              },
              "emotionPreparedBlock": {
                "profile": "operator-local-f16-v1",
                "scope": "reader-prepared-block",
                "modelPrecision": "float16",
                "qualityLimitations": ["anger", "disgust", "surprise"],
                "option": "emotion-pacing-f16-block-v1",
                "emotionRecipe": "${emotionProfile.recipe}",
                "textMode": "$READER_PREPARED_TEXT_MODE",
                "format": "pcm_s16le",
                "emotionPreparedBlockVersion": 1,
                "sampleRate": $EMOTION_LAB_RATE,
                "channels": 1,
                "maxTokensIncludingSpecials": 128,
                "maxSegmentsPerBlock": 8,
                "maxLiveRequestBytes": 16384,
                "maxJobBlocks": 64,
                "maxJobChapters": 16,
                "maxJobRequestBytes": 2097152,
                "maxReadyReceiptBytes": 65536,
                "voices": [$voicesJson]
              }
            }
        """.trimIndent().toByteArray()

        val client = ReaderEmotionClient(origin, token, emotionProfile) { uri ->
            FakeHttpsConnection(uri) { method, path, _, _ ->
                if (path == "/v1/capabilities") {
                    FakeResponse(200, mapOf("Content-Type" to "application/json"), capsJson)
                } else {
                    if (method == "PUT") submitCalls.incrementAndGet()
                    FakeResponse(500)
                }
            }
        }
        val tmpDir = Files.createTempDirectory("r381-emotion-save").toFile()
        try {
            val cache = ReaderEmotionCache(
                directory = tmpDir,
                bookId = "book1",
                chapterIndex = 0,
                origin = origin,
                baseSpeedMilli = 1000,
                blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт світе.")),
                profile = emotionProfile,
                adaptivePlan = null,
                primary = primaryVoice,
                pronunciationRevision = null,
            )
            val save = ReaderEmotionSave(
                client = client,
                transportPolicy = { LiveTransportPolicy.DATA_SAVER },
                networkCost = { NetworkCost.METERED },
            ) { error("stressifier should not run when Data Saver blocks admission") }

            try {
                save.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                fail("Expected ReaderSaveException with OPUS_DATA_SAVER_BLOCKED")
            } catch (e: ReaderSaveException) {
                assertEquals(ReaderSaveProblem.API, e.problem)
                assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, e.api?.problem)
                assertEquals(0, submitCalls.get())
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun r393_rechecksDataSaverBeforeEachNewPcmPost() {
        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-r1",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = false,
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 40, live = voice, offline = null)
        val currentCost = AtomicReference(NetworkCost.UNMETERED_WIFI)
        val postCalls = AtomicInteger(0)

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { _, _, _, _ ->
                    postCalls.incrementAndGet()
                    // Switch network to metered after the first segment POST completes
                    currentCost.set(NetworkCost.METERED)
                    FakeResponse(
                        status = 200,
                        headers = mapOf(
                            "Content-Type" to "audio/pcm",
                            "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                            "X-Holos-Audio-Format" to "pcm_s16le",
                            "X-Holos-Sample-Rate" to "24000",
                            "X-Holos-Channels" to "1",
                            "X-Holos-Recipe" to "holos-r1",
                        ),
                        body = pcmBytes(200),
                    )
                }
            },
        )

        val longTwoSentenceBlock = "Перше речення довжиною двадцять п'ять. Друге речення також довге."
        try {
            api.streamBlock(
                capabilities = caps,
                text = longTwoSentenceBlock,
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { currentCost.get() },
                allowMeteredPcmFallback = false,
                onPcm = {},
            )
            fail("Expected OPUS_DATA_SAVER_BLOCKED before opening second PCM POST on metered network")
        } catch (e: ReaderApiException) {
            assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, e.problem)
            assertEquals(1, postCalls.get())
        }
    }

    @Test
    fun r341_slowCancellingChapterJobRunsBoundedDeferredCleanupUntilTerminal() {
        val pollCount = AtomicInteger(0)
        val deleteCount = AtomicInteger(0)
        val deferredTasks = mutableListOf<() -> Unit>()
        val cancelFlag = AtomicReference(false)

        val capsJson = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": {
                "voice": "holos-uk",
                "recipe": "holos-r1",
                "backend": "ort-cpu",
                "sampleRate": 24000,
                "channels": 1,
                "format": "pcm_s16le",
                "textModes": ["$READER_PREPARED_TEXT_MODE"]
              },
              "offline": {
                "voice": "holos-uk",
                "recipe": "holos-r1",
                "backend": "ort-cpu",
                "sampleRate": 24000,
                "channels": 1,
                "format": "pcm_s16le",
                "cacheVersion": 2,
                "pauseMs": 260,
                "maxRequestBytes": 2097152,
                "maxChapters": 256,
                "maxBlocksPerChapter": 64,
                "maxSegmentsPerBlock": 16,
                "textModes": ["$READER_PREPARED_TEXT_MODE"]
              }
            }
        """.trimIndent().toByteArray()

        var requestSha256 = ""
        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, body, _ ->
                    val jobId = path.substringAfterLast("/").substringBefore("?")
                    when {
                        path == "/v1/capabilities" -> FakeResponse(200, mapOf("Content-Type" to "application/json"), capsJson)
                        method == "PUT" -> {
                            requestSha256 = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(body).joinToString("") { "%02x".format(it) }
                            FakeResponse(
                                202,
                                mapOf("Content-Type" to "application/json"),
                                """{"id":"$jobId","recipe":"holos-r1","requestSha256":"$requestSha256","textMode":"$READER_PREPARED_TEXT_MODE"}""".toByteArray(),
                            )
                        }
                        method == "DELETE" -> {
                            deleteCount.incrementAndGet()
                            FakeResponse(202, mapOf("Content-Type" to "application/json"), "{}".toByteArray())
                        }
                        method == "GET" && path.contains("/v1/jobs/") -> {
                            val n = pollCount.incrementAndGet()
                            if (n == 1) {
                                // Cancel during active rendering poll
                                cancelFlag.set(true)
                            }
                            // Foreground release polls are n=2,3,4 (still rendering); deferred poll n=6 becomes cancelled (terminal)
                            val state = if (n >= 6) "cancelled" else "rendering"
                            FakeResponse(
                                200,
                                mapOf("Content-Type" to "application/json"),
                                """{"state":"$state","completedBlocks":0,"totalBlocks":1,"speed":1.0,"recipe":"holos-r1","requestSha256":"$requestSha256","chapters":[{"id":0,"ready":false}],"textMode":"$READER_PREPARED_TEXT_MODE"}""".toByteArray(),
                            )
                        }
                        else -> FakeResponse(404)
                    }
                }
            },
        )

        val tmpDir = Files.createTempDirectory("r341-deferred-release").toFile()
        try {
            val cache = ReaderChapterCache(
                directory = tmpDir,
                bookId = "book1",
                chapterIndex = 0,
                origin = origin,
                speed = 1.0f,
                blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт світе.")),
                adaptivePlan = null,
                flashSr = null,
                pronunciationRevision = null,
            )
            val render = ReaderChapterRender(
                api = api,
                deferredReleaseLauncher = { task -> deferredTasks.add(task) },
                deferredReleaseSleepMs = {},
            ) { it }

            try {
                render.render(cache, ReaderRequestCancellation { cancelFlag.get() }, { true }) { _, _, _ -> }
                fail("Expected InterruptedIOException on cancellation")
            } catch (_: java.io.InterruptedIOException) {
                // expected
            }

            // Initial DELETE ran, foreground 3 polls saw non-terminal, deferred cleanup scheduled
            assertEquals(1, deleteCount.get())
            assertEquals(1, deferredTasks.size)

            // Execute deferred cleanup synchronously
            deferredTasks.single().invoke()

            // Final DELETE sent once server transitioned to terminal
            assertEquals(2, deleteCount.get())
            assertTrue(pollCount.get() >= 6)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun singleVoiceLiveSendsRecipePreconditionAndMaps412ToRecipeChanged() {
        val origin = ReaderOrigin.parse("https://reader.example")
        val seenBodies = mutableListOf<String>()
        val api = ReaderApiV1(
            origin = origin,
            token = "tok",
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, body, _ ->
                    if (method == "POST" && path == "/v1/synthesize") {
                        seenBodies += String(body, Charsets.UTF_8)
                        FakeResponse(
                            412,
                            mapOf("Content-Type" to "application/json"),
                            """{"error":"recipe_changed"}""".toByteArray(),
                        )
                    } else {
                        FakeResponse(404)
                    }
                }
            },
        )
        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-fp32-speaker84-r4",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            recipePrecondition = true,
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = voice, offline = null)
        val ex = runCatching {
            api.streamBlock(
                capabilities = caps,
                text = "Привіт.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation { false },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                onPcm = { _ -> },
            )
        }.exceptionOrNull() as? ReaderApiException
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, ex?.problem)
        assertEquals(412, ex?.httpStatus)
        assertEquals(1, seenBodies.size)
        assertTrue(seenBodies.single().contains(""""recipe":"holos-fp32-speaker84-r4""""))
    }

    @Test
    fun r545_singleVoiceSaveRejectsDriftedOfflineProfileBeforeSubmittingText() {
        val jobSubmissions = AtomicInteger(0)
        val capsJson = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": {
                "voice": "holos-uk",
                "recipe": "holos-fp32-speaker84-r4",
                "backend": "ort-cpu",
                "sampleRate": 24000,
                "channels": 1,
                "format": "pcm_s16le",
                "textModes": ["$READER_PREPARED_TEXT_MODE"]
              },
              "offline": {
                "voice": "holos-uk",
                "recipe": "holos-fp32-speaker84-r5",
                "backend": "ort-cpu",
                "sampleRate": 24000,
                "channels": 1,
                "format": "pcm_s16le",
                "textModes": ["$READER_PREPARED_TEXT_MODE"],
                "cacheVersion": 2,
                "pauseMs": 260,
                "maxRequestBytes": 2097152,
                "maxChapters": 16,
                "maxBlocksPerChapter": 64,
                "maxSegmentsPerBlock": 8
              }
            }
        """.trimIndent()
        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, _, _ ->
                    when {
                        method == "GET" && path == "/v1/capabilities" ->
                            FakeResponse(200, mapOf("Content-Type" to "application/json"), capsJson.toByteArray())
                        path.startsWith("/v1/jobs/") -> {
                            jobSubmissions.incrementAndGet()
                            FakeResponse(500)
                        }
                        else -> FakeResponse(404)
                    }
                }
            },
        )
        val tmpDir = Files.createTempDirectory("r545-single-voice-drift").toFile()
        try {
            val testedProfile = ReaderSingleVoiceProfile("holos-uk", "holos-fp32-speaker84-r4", 24000)
            val cache = ReaderChapterCache(
                directory = tmpDir,
                bookId = "book1",
                chapterIndex = 0,
                origin = origin,
                speed = 1.0f,
                blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт світе.")),
                singleVoiceProfile = testedProfile,
            )
            val ex = runCatching {
                ReaderChapterRender(api) { it }.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            }.exceptionOrNull() as? ReaderSaveException
            assertNotNull(ex)
            assertEquals(ReaderSaveStage.DISCOVER, ex?.stage)
            assertEquals(ReaderSaveProblem.API, ex?.problem)
            assertEquals(ReaderApiProblem.RECIPE_CHANGED, ex?.api?.problem)
            assertEquals(0, jobSubmissions.get())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun r622_meteredDataSaverUpgrades44kSupertonicToOpusCapable48kMixedProfile() {
        val nativeSupertonic = ReaderVoice(
            voice = "supertonic-uk",
            recipe = "supertonic-44k-r1",
            backend = "ort-cpu",
            sampleRate = 44100,
            acceptsPreparedText = true,
            model = "supertonic",
            supportsOggOpus = false,
        )
        val mixedSupertonic = ReaderVoice(
            voice = "supertonic-uk",
            recipe = "supertonic-48k-r1",
            backend = "ort-cpu",
            sampleRate = 48000,
            acceptsPreparedText = true,
            model = "supertonic",
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 48000),
        )
        val adaptiveCat = ReaderAdaptiveCatalog(
            live = mapOf("supertonic-uk" to nativeSupertonic),
            offline = mapOf("supertonic-uk" to nativeSupertonic),
            offlineRecipe = "adaptive-44k",
        )
        val mixedCat = ReaderAdaptiveCatalog(
            live = mapOf("supertonic-uk" to mixedSupertonic),
            offline = mapOf("supertonic-uk" to mixedSupertonic),
            offlineRecipe = "mixed-48k",
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = nativeSupertonic,
            offline = null,
            adaptive = adaptiveCat,
            mixedVoices = mixedCat,
        )
        val nativePlan = adaptiveCat.choices()!!.plan(listOf("supertonic-uk", "supertonic-uk", "supertonic-uk"))!!
        assertEquals(44100, nativePlan.liveRate)

        val upgraded = com.holos.reader.tts.resolveLiveAdaptivePlanForTransport(
            capabilities = caps,
            adaptivePlan = nativePlan,
            flashSr = null,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.METERED,
            deviceHasOpusDecoder = true,
            allowMeteredPcmFallback = false,
        )
        assertNotNull(upgraded)
        assertEquals(48000, upgraded!!.liveRate)
        assertEquals("supertonic-48k-r1", upgraded.liveRecipes.first())

        // Unmetered Wi-Fi keeps native 44.1 kHz plan unchanged.
        val wifiPlan = com.holos.reader.tts.resolveLiveAdaptivePlanForTransport(
            capabilities = caps,
            adaptivePlan = nativePlan,
            flashSr = null,
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = NetworkCost.UNMETERED_WIFI,
            deviceHasOpusDecoder = true,
            allowMeteredPcmFallback = false,
        )
        assertEquals(nativePlan, wifiPlan)
    }

    @Test
    fun r654_singleVoiceRecipePreconditionOmittedOnLegacyServerAndPinnedAcrossRetriesAndOpus() {
        // 1. Legacy server without live.recipePrecondition omits "recipe" from single-voice Live Play.
        val legacyBodies = mutableListOf<String>()
        val legacyPcm = ByteArray(480)
        val legacyApi = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, body, _ ->
                    if (method == "GET" && path == "/v1/capabilities") {
                        FakeResponse(
                            200,
                            mapOf("Content-Type" to "application/json"),
                            """{"apiVersion":1,"maxTextCodePoints":2000,"offline":null,"live":{"voice":"holos-uk","recipe":"recipe-A","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]}}""".toByteArray(),
                        )
                    } else if (method == "POST" && path == "/v1/synthesize") {
                        legacyBodies += String(body, Charsets.UTF_8)
                        FakeResponse(
                            200,
                            mapOf(
                                "Content-Type" to "audio/pcm",
                                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                                "X-Holos-Audio-Format" to "pcm_s16le",
                                "X-Holos-Sample-Rate" to "24000",
                                "X-Holos-Channels" to "1",
                                "X-Holos-Voice" to "holos-uk",
                                "X-Holos-Recipe" to "recipe-A",
                            ),
                            legacyPcm,
                        )
                    } else {
                        FakeResponse(404)
                    }
                }
            },
        )
        val legacyCaps = legacyApi.discover(ReaderRequestCancellation { false })
        assertFalse(legacyCaps.live.recipePrecondition)
        legacyApi.streamBlock(
            capabilities = legacyCaps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation { false },
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            onPcm = { _ -> },
        )
        assertEquals(1, legacyBodies.size)
        assertFalse("Legacy server must not receive recipe precondition", legacyBodies.single().contains(""""recipe":"""))

        // 2. Retry on 503 BUSY keeps the same pinned recipe, and subsequent 412 surfaces RECIPE_CHANGED
        //    without silently retrying without precondition.
        val retryBodies = mutableListOf<String>()
        var attempts = 0
        val retryApi = ReaderApiV1(
            origin = origin,
            token = token,
            sleepMillis = {},
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, body, _ ->
                    if (method == "POST" && path == "/v1/synthesize") {
                        retryBodies += String(body, Charsets.UTF_8)
                        attempts++
                        if (attempts == 1) {
                            FakeResponse(
                                503,
                                mapOf("Content-Type" to "application/json", "Retry-After" to "1"),
                                """{"error":"synthesis_busy"}""".toByteArray(),
                            )
                        } else {
                            FakeResponse(
                                412,
                                mapOf("Content-Type" to "application/json"),
                                """{"error":"recipe_changed"}""".toByteArray(),
                            )
                        }
                    } else {
                        FakeResponse(404)
                    }
                }
            },
        )
        val pinnedVoice = ReaderVoice(
            voice = "holos-uk",
            recipe = "recipe-A",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 24000),
            recipePrecondition = true,
        )
        val pinnedCaps = ReaderCapabilities(maxTextCodePoints = 2000, live = pinnedVoice, offline = null)
        val retryEx = runCatching {
            retryApi.streamBlock(
                capabilities = pinnedCaps,
                text = "Привіт.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation { false },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                onPcm = { _ -> },
            )
        }.exceptionOrNull() as? ReaderApiException
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, retryEx?.problem)
        assertEquals(412, retryEx?.httpStatus)
        assertEquals(2, retryBodies.size)
        assertTrue(retryBodies.all { it.contains(""""recipe":"recipe-A"""") })

        // 3. Negotiated Opus also includes the pinned recipe and fails fast on 412 without fallback to PCM.
        val opusBodies = mutableListOf<String>()
        val opusApi = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, body, _ ->
                    if (method == "POST" && path == "/v1/synthesize") {
                        opusBodies += String(body, Charsets.UTF_8)
                        FakeResponse(
                            412,
                            mapOf("Content-Type" to "application/json"),
                            """{"error":"recipe_changed"}""".toByteArray(),
                        )
                    } else {
                        FakeResponse(404)
                    }
                }
            },
        )
        val opusEx = runCatching {
            opusApi.streamBlock(
                capabilities = pinnedCaps,
                text = "Привіт.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation { false },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                networkCost = { NetworkCost.METERED },
                deviceHasOpusDecoder = { true },
                onPcm = { _ -> },
            )
        }.exceptionOrNull() as? ReaderApiException
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, opusEx?.problem)
        assertEquals(1, opusBodies.size)
        assertTrue(opusBodies.single().contains(""""audioFormat":"ogg_opus""""))
        assertTrue(opusBodies.single().contains(""""recipe":"recipe-A""""))
    }
}
