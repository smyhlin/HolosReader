package com.holos.reader.remote

import com.holos.reader.g2p.ContextualHomographResolver
import com.holos.reader.g2p.StressDictionaryLookup
import com.holos.reader.g2p.StressLookupResult
import com.holos.reader.g2p.StressVariant
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.VoiceRole
import com.holos.reader.util.BoundedJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
            "великого" -> StressLookupResult.Unambiguous(intArrayOf(4))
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

    private fun DataOutputStream.stressField(text: String) {
        val bytes = text.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataOutputStream.stressAddress(slot: PreparedStressSlot) {
        writeInt(slot.segment)
        writeInt(slot.byteStart)
        writeInt(slot.byteEnd)
    }

    /** Signs exact wire coordinates and choices, including deliberately invalid decisions for rejection tests. */
    private fun signStressResponse(
        requestBytes: ByteArray,
        choiceIndex: Int? = null,
        change: (PreparedStressSlot, String) -> Pair<PreparedStressSlot, String> = { address, word -> address to word },
    ): ByteArray {
        val req = BoundedJson(requestBytes.decodeToString()).read()
        val snapshotSha = req["snapshotSha256"] as String
        val projectionSha = req["projectionSha256"] as String
        val profile = req["profile"] as String
        val requestSha = sha256Hex(requestBytes)
        val segments = segmentsIn(req)
        val slots = req["slots"] as List<*>

        val candidates = slots.map { raw ->
            val m = raw as Map<*, *>
            val segment = (m["segmentIndex"] as BigDecimal).intValueExact()
            val start = (m["byteStart"] as BigDecimal).intValueExact()
            val end = (m["byteEnd"] as BigDecimal).intValueExact()
            PreparedStressSlot(segment, start, end) to (m["allowed"] as List<*>).map { it as String }
        }
        val actualProjectionSha = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { d ->
                d.stressField("holos-reader-prepared-stress-projection-v1")
                d.writeInt(1)
                d.stressField(profile)
                d.stressField(READER_PREPARED_TEXT_MODE)
                d.write(hexToBytes(snapshotSha))
                d.writeInt(segments.size)
                for ((index, text) in segments) {
                    d.writeInt(index)
                    d.stressField(text)
                }
                d.writeInt(candidates.size)
                for ((position, allowed) in candidates) {
                    d.stressAddress(position)
                    d.writeInt(allowed.size)
                    allowed.forEach { d.stressField(it) }
                }
            }
        }.toByteArray().let(::sha256Hex)
        assertEquals("Projection digest must bind exactly the text and offsets on the wire", actualProjectionSha, projectionSha)

        val chosen = candidates.map { (position, allowed) ->
            val (segment, start, end) = position
            val source = segments.getValue(segment).encodeToByteArray().decodeToString(start, end, throwOnInvalidSequence = true)
            assertTrue("Wire offsets must reference the exact stressed word", source in allowed)
            val replacement = if (choiceIndex == null) allowed.single { it != source } else allowed[choiceIndex]
            change(position, replacement)
        }

        val decisionsSha = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { d ->
                d.stressField("holos-reader-prepared-stress-decisions-v1")
                d.writeInt(1)
                d.stressField(profile)
                d.stressField(READER_PREPARED_TEXT_MODE)
                d.write(hexToBytes(snapshotSha))
                d.write(hexToBytes(projectionSha))
                d.write(hexToBytes(requestSha))
                d.writeInt(chosen.size)
                for ((pos, rep) in chosen) {
                    d.stressAddress(pos)
                    d.writeByte(1)
                    d.stressField(rep)
                }
            }
        }.toByteArray().let(::sha256Hex)

        val decisionsJson = chosen.joinToString(",") { (pos, rep) ->
            """{"segmentIndex":${pos.segment},"byteStart":${pos.byteStart},"byteEnd":${pos.byteEnd},"replacement":${readerJsonQuote(rep)}}"""
        }
        return """{"version":1,"profile":${readerJsonQuote(profile)},"textMode":"$READER_PREPARED_TEXT_MODE","snapshotSha256":"$snapshotSha","projectionSha256":"$projectionSha","requestSha256":"$requestSha","decisionsSha256":"$decisionsSha","decisions":[$decisionsJson]}"""
            .encodeToByteArray()
    }

    private fun segmentsIn(request: Map<String, Any?>): Map<Int, String> =
        (request["segments"] as List<*>).associate { raw ->
            val segment = raw as Map<*, *>
            (segment["segmentIndex"] as BigDecimal).intValueExact() to (segment["text"] as String)
        }

    private fun stressSession(reply: (ByteArray) -> ByteArray): ReaderContextualStressSession {
        val api = ReaderApiV1(
            origin = origin,
            token = token,
            connect = { uri ->
                FakeHttpsConnection(uri) { method, path, body ->
                    assertEquals("POST", method)
                    assertEquals("/v1/contextual-stress-prepared", path)
                    FakeResponse(200, mapOf(
                        "Content-Type" to "application/json",
                        "X-Holos-Stress-Recipe" to stressRecipe,
                    ), reply(body))
                }
            },
        )
        return ReaderContextualStressSession(api, stressProfile) { stressifier() }
    }

    private fun ordinaryText(raw: String): String =
        readerNarrationSegments(raw, 2000, stressifier()::stressify).single()

    private fun alternateCastleStress(text: String): String =
        Regex("за́мок|замо́к").replace(text) { if (it.value == "за́мок") "замо́к" else "за́мок" }

    @Test
    fun mixedParagraphsKeepTheOrdinarySynthesisSegmentAcrossTheStressLimit() {
        for (count in listOf(110, 150)) {
            val quote = List(count) { "京都の古い街並みを歩く" }.joinToString(" ")
            val raw = "У місті стояв замок: $quote."
            val before = ordinaryText(raw)
            val bytes = before.encodeToByteArray().size
            assertEquals(count == 150, bytes > 4096)

            val requests = mutableListOf<String>()
            val session = stressSession { body ->
                val wire = segmentsIn(BoundedJson(body.decodeToString()).read()).values.single()
                requests.add(wire)
                signStressResponse(body)
            }
            val result = session.resolve(11, raw, 2000, null, ReaderRequestCancellation()) { true }
            assertEquals(listOf(PreparedStressOutputSegment(0, VoiceRole.NARRATOR, alternateCastleStress(before))), result)
            val wire = requests.single()
            assertTrue(wire.encodeToByteArray().size <= 4096)
            if (count == 110) {
                assertEquals(before, wire)
            } else {
                assertTrue(before.startsWith(wire))
                assertTrue(wire.removeSuffix(" ").endsWith("京都の古い街並みを歩く"))
            }
        }
    }

    @Test
    fun keeps4096BytesIntactAndBoundsA4097ByteProjection() {
        for (size in listOf(4095, 4096, 4097)) {
            // Each CJK pair with a space occupies seven bytes; finish with whole three-byte characters.
            val budget = size - "за́мок .".encodeToByteArray().size
            val pairs = ((budget - 3) / 7 downTo 0).first { (budget - it * 7) % 3 == 0 }
            val tail = (budget - pairs * 7) / 3
            val raw = "замок " + "京都 ".repeat(pairs) + "京".repeat(tail) + "."
            val before = ordinaryText(raw)
            assertEquals(size, before.encodeToByteArray().size)
            val requests = mutableListOf<String>()
            val session = stressSession { body ->
                requests.add(segmentsIn(BoundedJson(body.decodeToString()).read()).values.single())
                signStressResponse(body)
            }
            val result = session.resolve(12, raw, 2000, null, ReaderRequestCancellation()) { true }
            assertEquals(alternateCastleStress(before), result.single().text)
            val wire = requests.single()
            if (size <= 4096) {
                assertEquals(before, wire)
            } else {
                assertTrue(wire.encodeToByteArray().size <= 4096)
                assertTrue(before.startsWith(wire))
                assertTrue(wire.removeSuffix(" ").endsWith("京都"))
            }
        }
    }

    @Test
    fun separateWindowsApplyEverySlotAtItsOriginalOffsetAndKeepRoleOrder() {
        val cjk = "京".repeat(1400)
        val parts = listOf(
            PreparedStressPart(VoiceRole.SYSTEM, "$cjk великого."),
            PreparedStressPart(VoiceRole.DIALOGUE, "замок і замок ве́жливо $cjk 𠮷 знову замок."),
            PreparedStressPart(VoiceRole.NARRATOR, "Тут за́мок."),
        )
        val before = parts.map { ordinaryText(it.raw) }
        val frozen = PreparedStressSnapshot.prepare(13, parts, 2000, stressifier())
        val seenDigests = mutableListOf<String>()
        val windows = mutableListOf<String>()
        val slotCounts = mutableListOf<Int>()
        val session = stressSession { body ->
            val request = BoundedJson(body.decodeToString()).read()
            seenDigests.add(request["snapshotSha256"] as String)
            val segments = segmentsIn(request)
            assertEquals(setOf(1), segments.keys)
            windows.add(segments.getValue(1))
            slotCounts.add((request["slots"] as List<*>).size)
            signStressResponse(body)
        }

        val result = session.resolveParts(13, parts, 2000, ReaderRequestCancellation()) { true }

        assertEquals(listOf(2, 1), slotCounts)
        assertEquals(listOf(frozen.digest, frozen.digest), seenDigests)
        assertTrue(windows.first().contains("ве́жливо"))
        assertTrue(windows.last().contains("𠮷"))
        assertTrue(windows.none { it.contains('京') })
        assertEquals(listOf(
            PreparedStressOutputSegment(0, VoiceRole.SYSTEM, before[0]),
            PreparedStressOutputSegment(1, VoiceRole.DIALOGUE, alternateCastleStress(before[1])),
            PreparedStressOutputSegment(2, VoiceRole.NARRATOR, before[2]),
        ), result)
    }

    @Test
    fun largeCjkWithOrWithoutAnUnambiguousWordDoesNotNeedAStressRequest() {
        val cjk = "京".repeat(1400)
        val parts = listOf(
            PreparedStressPart(VoiceRole.SYSTEM, "$cjk."),
            PreparedStressPart(VoiceRole.NARRATOR, "$cjk великого."),
        )
        val session = stressSession { throw AssertionError("No eligible stress slot") }
        val result = session.resolveParts(14, parts, 2000, ReaderRequestCancellation()) { true }
        assertEquals(parts.mapIndexed { index, part ->
            PreparedStressOutputSegment(index, part.role, ordinaryText(part.raw))
        }, result)
    }

    @Test
    fun adjacentOversizedCjkDoesNotForceDroppingTheUkrainianSlot() {
        val raw = "${"京".repeat(1400)}замок."
        val before = ordinaryText(raw)
        val session = stressSession { body ->
            val wire = segmentsIn(BoundedJson(body.decodeToString()).read()).values.single()
            assertTrue(wire == "за́мок" || wire == "замо́к")
            signStressResponse(body)
        }
        val result = session.resolve(15, raw, 2000, null, ReaderRequestCancellation()) { true }
        assertEquals(alternateCastleStress(before), result.single().text)
    }

    @Test
    fun croppedStressReplyRejectsOriginalCoordinatesAndUnauthorizedSpelling() {
        val raw = "${"京".repeat(1400)} замок."
        val parts = listOf(PreparedStressPart(VoiceRole.NARRATOR, raw))
        val frozen = PreparedStressSnapshot.prepare(15, parts, 2000, stressifier())
        val original = frozen.eligibleSlots.single()
        val invalidDecisions: List<(PreparedStressSlot, String) -> Pair<PreparedStressSlot, String>> = listOf(
            { _, replacement -> original to replacement },
            { slot, replacement -> slot.copy(byteStart = slot.byteStart + 1) to replacement },
            { slot, _ -> slot to "замо́к!" },
        )
        for (invalid in invalidDecisions) {
            val session = stressSession { body ->
                signStressResponse(body) { coordinate, replacement ->
                    assertFalse(coordinate == original)
                    invalid(coordinate, replacement)
                }
            }
            val error = assertThrows(ReaderApiException::class.java) {
                session.resolveParts(15, parts, 2000, ReaderRequestCancellation()) { true }
            }
            assertEquals(ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED, error.problem)
        }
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
