package com.holos.reader.remote

import com.holos.reader.g2p.ContextualHomographResolver
import com.holos.reader.g2p.StressDictionaryLookup
import com.holos.reader.g2p.StressLookupResult
import com.holos.reader.g2p.StressVariant
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.util.BoundedJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.math.BigDecimal
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

class LaneFStressPacingTest {

    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")
    private val token = "test-bearer-token-123456"
    private val stressRecipe = "a".repeat(64)
    private val stressProfile = ReaderContextualStressProfile(CONTEXTUAL_STRESS_FP32_PROFILE, stressRecipe)
    private val pacingProfile = ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap())

    private val dictionary = StressDictionaryLookup {
        when (it) {
            "замок" -> StressLookupResult.Ambiguous(
                listOf(StressVariant(intArrayOf(2), intArrayOf()), StressVariant(intArrayOf(4), intArrayOf())),
            )
            else -> null
        }
    }

    private fun stressifier() = UkrainianStressifier(
        dictionary,
        null,
        contextualResolver = ContextualHomographResolver { _, _, _, _ -> null },
    )

    private class FakeHttpsConnection(
        uri: URI,
        private val onExecute: (method: String, path: String, body: ByteArray) -> FakeResponse,
    ) : HttpsURLConnection(URL(uri.toString())) {
        private val reqBody = ByteArrayOutputStream()
        private var executed: FakeResponse? = null

        private fun ensureExecuted(): FakeResponse =
            executed ?: onExecute(requestMethod ?: "GET", url.path, reqBody.toByteArray()).also { executed = it }

        override fun getOutputStream(): OutputStream = reqBody
        override fun getResponseCode(): Int = ensureExecuted().status
        override fun getContentType(): String? = ensureExecuted().headers["Content-Type"]
        override fun getContentLengthLong(): Long = ensureExecuted().body.size.toLong()
        override fun getHeaderField(name: String?): String? =
            ensureExecuted().headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override fun getInputStream(): InputStream = ByteArrayInputStream(ensureExecuted().body)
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
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** Signs a valid server `/v1/contextual-stress-prepared` response choosing `choiceIndex` for every slot. */
    private fun signStressResponse(requestBytes: ByteArray, choiceIndex: Int = 1): ByteArray {
        val req = BoundedJson(requestBytes.decodeToString()).read()
        val snapshotSha = req["snapshotSha256"] as String
        val projectionSha = req["projectionSha256"] as String
        val profile = req["profile"] as String
        val requestSha = sha256Hex(requestBytes)
        val slots = req["slots"] as List<*>

        val chosen = slots.map { raw ->
            val m = raw as Map<*, *>
            val seg = (m["segmentIndex"] as BigDecimal).intValueExact()
            val start = (m["byteStart"] as BigDecimal).intValueExact()
            val end = (m["byteEnd"] as BigDecimal).intValueExact()
            val allowed = (m["allowed"] as List<*>).map { it as String }
            val replacement = allowed[choiceIndex.coerceIn(0, allowed.lastIndex)]
            Triple(Triple(seg, start, end), replacement, allowed)
        }

        val decisionsSha = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { d ->
                fun frame(s: String) {
                    val b = s.encodeToByteArray()
                    d.writeInt(b.size)
                    d.write(b)
                }
                frame("holos-reader-prepared-stress-decisions-v1")
                d.writeInt(1)
                frame(profile)
                frame(READER_PREPARED_TEXT_MODE)
                d.write(hexToBytes(snapshotSha))
                d.write(hexToBytes(projectionSha))
                d.write(hexToBytes(requestSha))
                d.writeInt(chosen.size)
                for ((pos, rep, _) in chosen) {
                    d.writeInt(pos.first)
                    d.writeInt(pos.second)
                    d.writeInt(pos.third)
                    d.writeByte(1)
                    frame(rep)
                }
            }
        }.toByteArray().let(::sha256Hex)

        val decisionsJson = chosen.joinToString(",") { (pos, rep, _) ->
            """{"segmentIndex":${pos.first},"byteStart":${pos.second},"byteEnd":${pos.third},"replacement":${readerJsonQuote(rep)}}"""
        }
        return """{"version":1,"profile":${readerJsonQuote(profile)},"textMode":"$READER_PREPARED_TEXT_MODE","snapshotSha256":"$snapshotSha","projectionSha256":"$projectionSha","requestSha256":"$requestSha","decisionsSha256":"$decisionsSha","decisions":[$decisionsJson]}"""
            .encodeToByteArray()
    }

    private fun pcmBytes(frames: Int): ByteArray = ByteArray(frames * 2)

    @Test
    fun r349_chunksMoreThan32ContextualStressCandidatesAtomically() {
        val text33 = List(33) { "замок" }.joinToString(" ") + "."
        val slotCounts = mutableListOf<Int>()
        val snapshots = mutableSetOf<String>()

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { _, path, body ->
                    assertEquals("/v1/contextual-stress-prepared", path)
                    val parsed = BoundedJson(body.decodeToString()).read()
                    val slots = parsed["slots"] as List<*>
                    slotCounts.add(slots.size)
                    snapshots.add(parsed["snapshotSha256"] as String)
                    FakeResponse(
                        status = 200,
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "X-Holos-Stress-Recipe" to stressRecipe,
                        ),
                        body = signStressResponse(body, choiceIndex = 1),
                    )
                }
            },
        )

        val session = ReaderContextualStressSession(api, stressProfile) { stressifier() }
        val resolved = session.resolve(
            block = 1,
            raw = text33,
            maxPoints = 2000,
            plan = null,
            cancel = ReaderRequestCancellation(),
            maySendText = { true },
        )

        assertEquals(listOf(32, 1), slotCounts)
        assertEquals(1, snapshots.size)
        assertEquals(1, resolved.size)
        // Every single one of the 33 words should have received the chosen accent (no unapplied slots)
        val accentedCount = resolved.single().text.split(" ").count { it.contains('\u0301') }
        assertEquals(33, accentedCount)

        // Verify failure on second batch fails the entire block atomically without partial return
        val failOnSecondCalls = AtomicInteger(0)
        val failingApi = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { _, _, body ->
                    if (failOnSecondCalls.incrementAndGet() == 1) {
                        FakeResponse(
                            200,
                            mapOf("Content-Type" to "application/json", "X-Holos-Stress-Recipe" to stressRecipe),
                            signStressResponse(body, choiceIndex = 1),
                        )
                    } else {
                        FakeResponse(500, mapOf("Content-Type" to "application/json"), """{"error":"internal"}""".toByteArray())
                    }
                }
            },
        )
        val failingSession = ReaderContextualStressSession(failingApi, stressProfile) { stressifier() }
        try {
            failingSession.resolve(1, text33, 2000, null, ReaderRequestCancellation()) { true }
            fail("Expected failure when second contextual stress batch fails")
        } catch (e: ReaderApiException) {
            assertEquals(ReaderApiProblem.SERVER, e.problem)
            assertEquals(2, failOnSecondCalls.get())
        }
    }

    @Test
    fun r350_retriesTransientContextualStressBusyWithSameImmutableProjection() {
        val requests = mutableListOf<ByteArray>()
        var sleptMs = 0L

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            sleepMillis = { sleptMs += it },
            connect = { uri ->
                FakeHttpsConnection(uri) { _, path, body ->
                    assertEquals("/v1/contextual-stress-prepared", path)
                    requests.add(body.copyOf())
                    if (requests.size == 1) {
                        FakeResponse(
                            status = 503,
                            headers = mapOf("Content-Type" to "application/json", "Retry-After" to "1"),
                            body = """{"error":"contextual_busy"}""".toByteArray(),
                        )
                    } else {
                        FakeResponse(
                            status = 200,
                            headers = mapOf("Content-Type" to "application/json", "X-Holos-Stress-Recipe" to stressRecipe),
                            body = signStressResponse(body, choiceIndex = 1),
                        )
                    }
                }
            },
        )

        val session = ReaderContextualStressSession(api, stressProfile) { stressifier() }
        val resolved = session.resolve(
            block = 2,
            raw = "Старий замок на горі.",
            maxPoints = 2000,
            plan = null,
            cancel = ReaderRequestCancellation(),
            maySendText = { true },
        )

        assertEquals(2, requests.size)
        assertArrayEquals(requests[0], requests[1])
        assertEquals(1000L, sleptMs)
        assertTrue(resolved.single().text.contains('\u0301'))

        // Verify cancellation during busy wait stops without resending
        val cancelled = AtomicBoolean(false)
        val cancelCalls = AtomicInteger(0)
        val cancelApi = ReaderApiV1(
            origin = origin,
            token = token,
            sleepMillis = { cancelled.set(true) },
            connect = { uri ->
                FakeHttpsConnection(uri) { _, _, _ ->
                    cancelCalls.incrementAndGet()
                    FakeResponse(503, mapOf("Content-Type" to "application/json", "Retry-After" to "2"))
                }
            },
        )
        try {
            ReaderContextualStressSession(cancelApi, stressProfile) { stressifier() }
                .resolve(2, "Старий замок.", 2000, null, ReaderRequestCancellation { cancelled.get() }) { true }
            fail("Expected InterruptedIOException when cancelled during busy wait")
        } catch (_: InterruptedIOException) {
            assertEquals(1, cancelCalls.get())
        }
    }

    @Test
    fun r351_partitionsEmotionPacingBeyond16SegmentsWithoutDroppingText() {
        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-r1",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = false,
        )
        // Small maxTextCodePoints = 30 so 17 short sentences produce 17 prepared segments
        val caps = ReaderCapabilities(
            maxTextCodePoints = 30,
            live = voice,
            offline = null,
            emotion = pacingProfile,
        )
        val markers = "абвгдежзиклмнопрс"
        val sentences = (0 until 17).map { "Речення літера ${markers[it]} тут." }
        val fullBlock = sentences.joinToString(" ")

        val pacingCounts = mutableListOf<Int>()
        val synthTexts = mutableListOf<String>()

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { _, path, body ->
                    val json = BoundedJson(body.decodeToString()).read()
                    when (path) {
                        "/v1/emotion-pacing-prepared" -> {
                            val segs = json["segments"] as List<*>
                            assertTrue("Pacing request must not exceed 16 segments", segs.size <= 16)
                            pacingCounts.add(segs.size)
                            val speedMilli = if (pacingCounts.size == 1) 1000 else 1200
                            val pauseMs = if (pacingCounts.size == 1) 160 else 200
                            FakeResponse(
                                200,
                                mapOf("Content-Type" to "application/json"),
                                """{"recipe":"${pacingProfile.recipe}","speedMilli":$speedMilli,"pauseMs":$pauseMs}""".toByteArray(),
                            )
                        }
                        "/v1/synthesize" -> {
                            synthTexts.add(json["text"] as String)
                            FakeResponse(
                                200,
                                mapOf(
                                    "Content-Type" to "audio/pcm",
                                    "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                                    "X-Holos-Audio-Format" to "pcm_s16le",
                                    "X-Holos-Sample-Rate" to "24000",
                                    "X-Holos-Channels" to "1",
                                    "X-Holos-Recipe" to "holos-r1",
                                ),
                                pcmBytes(120),
                            )
                        }
                        else -> FakeResponse(404)
                    }
                }
            },
        )

        var observedPause = -1
        var totalFrames = 0
        val ok = api.streamBlock(
            capabilities = caps,
            text = fullBlock,
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            emotionPacing = pacingProfile,
            onPacedPause = { observedPause = it },
            onPcm = { totalFrames += it.size },
        )

        assertTrue(ok)
        assertEquals(listOf(16, 1), pacingCounts)
        assertEquals(200, observedPause)
        assertEquals(17, synthTexts.size)
        assertEquals(17 * 120, totalFrames)
        // Verify all 17 sentences played in exact order with none dropped
        for ((idx, expected) in sentences.withIndex()) {
            assertEquals(expected, synthTexts[idx])
        }

        // Also verify byte-budget partitioning splits cleanly under a tight byte cap
        val byteBatches = api.partitionPacingRequests(
            segments = List(5) { "А".repeat(40) },
            speed = 1.0f,
            profile = pacingProfile,
            maxSegments = 16,
            maxBytes = 300,
        )
        assertTrue(byteBatches.size >= 2)
        assertTrue(byteBatches.all { it.size <= 300 })
    }

    @Test
    fun r376_retriesTransientEmotionPacingBusyAndCancelsCleanly() {
        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-r1",
            backend = "ort-cpu",
            sampleRate = 24000,
            acceptsPreparedText = true,
            supportsOggOpus = false,
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = voice, offline = null, emotion = pacingProfile)

        val pacingCalls = AtomicInteger(0)
        val synthCalls = AtomicInteger(0)
        var observedSpeed = 0.0
        var observedPause = -1
        var sleptMs = 0L

        val api = ReaderApiV1(
            origin = origin,
            token = token,
            sleepMillis = { sleptMs += it },
            connect = { uri ->
                FakeHttpsConnection(uri) { _, path, body ->
                    when (path) {
                        "/v1/emotion-pacing-prepared" -> {
                            if (pacingCalls.incrementAndGet() == 1) {
                                FakeResponse(
                                    503,
                                    mapOf("Content-Type" to "application/json", "Retry-After" to "1"),
                                    """{"error":"emotion_busy"}""".toByteArray(),
                                )
                            } else {
                                FakeResponse(
                                    200,
                                    mapOf("Content-Type" to "application/json"),
                                    """{"recipe":"${pacingProfile.recipe}","speedMilli":1100,"pauseMs":180}""".toByteArray(),
                                )
                            }
                        }
                        "/v1/synthesize" -> {
                            synthCalls.incrementAndGet()
                            val json = BoundedJson(body.decodeToString()).read()
                            observedSpeed = (json["speed"] as BigDecimal).toDouble()
                            FakeResponse(
                                200,
                                mapOf(
                                    "Content-Type" to "audio/pcm",
                                    "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                                    "X-Holos-Audio-Format" to "pcm_s16le",
                                    "X-Holos-Sample-Rate" to "24000",
                                    "X-Holos-Channels" to "1",
                                    "X-Holos-Recipe" to "holos-r1",
                                ),
                                pcmBytes(480),
                            )
                        }
                        else -> FakeResponse(404)
                    }
                }
            },
        )

        var frames = 0
        val ok = api.streamBlock(
            capabilities = caps,
            text = "Привіт світе.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            emotionPacing = pacingProfile,
            onPacedPause = { observedPause = it },
            onPcm = { frames += it.size },
        )

        assertTrue(ok)
        assertEquals(2, pacingCalls.get())
        assertEquals(1, synthCalls.get())
        assertEquals(1000L, sleptMs)
        assertEquals(1.1, observedSpeed, 0.001)
        assertEquals(180, observedPause)
        assertEquals(480, frames)

        // Exhausted retries surface BUSY without substituting neutral pacing
        val alwaysBusyCalls = AtomicInteger(0)
        val alwaysBusyApi = ReaderApiV1(
            origin = origin,
            token = token,
            sleepMillis = {},
            connect = { uri ->
                FakeHttpsConnection(uri) { _, _, _ ->
                    alwaysBusyCalls.incrementAndGet()
                    FakeResponse(503, mapOf("Content-Type" to "application/json", "Retry-After" to "1"))
                }
            },
        )
        try {
            alwaysBusyApi.streamBlock(
                capabilities = caps,
                text = "Привіт світе.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                emotionPacing = pacingProfile,
                onPcm = {},
            )
            fail("Expected BUSY when pacing retries are exhausted")
        } catch (e: ReaderApiException) {
            assertEquals(ReaderApiProblem.BUSY, e.problem)
            assertEquals(1 + ReaderApiV1.MAX_PREFLIGHT_BUSY_RETRIES, alwaysBusyCalls.get())
        }
    }
}
