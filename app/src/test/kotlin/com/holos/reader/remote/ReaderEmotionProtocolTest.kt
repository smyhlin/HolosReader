package com.holos.reader.remote

import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.util.BoundedJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.*
import org.junit.Test

class ReaderEmotionProtocolTest {
    private val profile = ReaderEmotionProfile.research
    private val vector = BoundedJson(checkNotNull(javaClass.getResourceAsStream("/emotion-native-canonical-vector.json")).use {
        val bytes = it.readBytes()
        assertEquals("73cbd13dce9f4fb415bc4cb0d0e877bcb374cee1e0710e00ffadd85db6128eda", hashEmotion(bytes))
        bytes.decodeToString()
    }).read()
    private val receipt = vector["receipt"] as Map<*, *>
    private val saveBody = vector["syntheticSaveUtf8"] as String
    private val liveBody = vector["syntheticLiveUtf8"] as String
    private val live = receipt.records("live")
    private val job = run {
        val corpus = BoundedJson(saveBody).read()
        val config = corpus["config"] as Map<*, *>
        ReaderEmotionJob("a".repeat(32), corpus.records("chapters").flatMap { chapter ->
            chapter.records("blocks").map { block ->
                ReaderEmotionBlock(chapter.intField("id"), block.intField("id"), config.intField("baseSpeedMilli"),
                    config["preparationRevision"] as String, profile, block.records("segments").map {
                    ReaderEmotionSegment(it["text"] as String, it["voice"] as String, it["recipe"] as String, it["sentenceEnd"] as Boolean)
                })
            }
        })
    }
    private fun ready() = linkedMapOf<Any?, Any?>().apply {
        putAll(receipt["submit"] as Map<*, *>)
        put("state", "ready"); put("completedBlocks", 2.toBigDecimal()); put("totalBlocks", 2.toBigDecimal())
        put("chapters", job.chapters.map { mapOf("id" to it.toBigDecimal(), "ready" to true) })
        put("emotionBlockDecisions", live.map { it.filterKeys { k -> (k as? String) !in listOf("firstPcmHttpMs", "livePcmSha256", "liveRequestSha256") } })
        put("emotionChapterReceipts", receipt["chapterReceipts"])
        put("pacingPlanSha256", receipt["pacingPlanSha256"])
        put("finalReceiptSha256", receipt["finalReceiptSha256"])
    }

    @Test fun exactCrossLanguageBodiesAndAllTerminalReceipts() {
        val submit = receipt["submit"] as Map<*, *>
        assertEquals(liveBody, job.first.liveBody().decodeToString())
        assertEquals(saveBody, job.body().decodeToString())
        assertEquals(submit["requestSha256"], job.requestHash)
        assertEquals(submit["pacingInputPlanSha256"], job.inputPlan)
        val ready = job.verifyReady(ready())
        assertEquals(receipt["finalReceiptSha256"], ready.sha256)
        assertEquals(listOf(1219,1196), ready.decisions.map { it.speed })
        assertEquals(listOf(130,160), ready.decisions.map { it.pause })
        assertEquals(listOf(0,2), ready.chapters.map { it.chapter })
        job.body().fill(0)
        assertEquals(saveBody, job.body().decodeToString())
        for (key in listOf("requestSha256", "pacingInputPlanSha256", "pacingPlanSha256", "finalReceiptSha256")) {
            assertThrows(ReaderApiException::class.java) { job.verifyReady(ready().apply { put(key, "f".repeat(64)) }) }
        }
        assertThrows(ReaderApiException::class.java) { job.verifyReady(ready().apply { put("emotionChapterReceipts", receipt.records("chapterReceipts").reversed()) }) }
        assertThrows(ReaderApiException::class.java) { job.verifyReady(ready().apply { put("emotionBlockDecisions", live.reversed()) }) }
        profile.confirm(receipt["negotiated"] as Map<*, *>)
        assertThrows(ReaderApiException::class.java) {
            profile.confirm((receipt["negotiated"] as Map<*, *>) + ("emotionRecipe" to "changed"))
        }
    }

    @Test fun noRawTextOrSyntheticSentenceBoundaryFromChunking() {
        val block = ReaderEmotionBlock.prepare(0, 3, 1150, profile, listOf(
            ReaderEmotionRawPart("Я побачив 12 яблук і поклав їх до кошика.", "holos-uk", true),
            ReaderEmotionRawPart("Він сказав за́мок.", "holos-uk-speaker43", false),
        ), UkrainianStressifier(null), 18)
        val parts = block.segments
        assertTrue(parts.size > 2)
        assertEquals(1, parts.count { it.sentenceEnd })
        assertEquals(parts.indexOfLast { it.voice == "holos-uk" }, parts.indexOfFirst { it.sentenceEnd })
        assertTrue(parts.none { it.text.any(Char::isDigit) })
        assertFalse(parts.last().sentenceEnd)
        assertTrue(parts.joinToString(" ") { it.text }.contains("за́мок"))
        assertThrows(IllegalArgumentException::class.java) {
            ReaderEmotionSegment("Дата 2026.", "holos-uk", "holos-fp32-speaker84-r2", false)
        }
    }

    @Test fun verifyHeadersBeforePcmAndDisconnectOnCancellationWithoutFallback() {
        val origin = ReaderOrigin.parse("https://fixture.test")
        val caps = receipt["negotiated"] as Map<*, *>
        val urls = mutableListOf<String>()
        val staged = mutableListOf<Reply>()
        var fakeHash = false
        val client = ReaderEmotionClient(origin, "fixture-test-token", profile) { uri ->
            urls += uri.path
            when (uri.path) {
                "/v1/experiments/emotion" -> Reply(uri, encode(caps).encodeToByteArray(), mapOf("Content-Type" to "application/json"))
                "/v1/synthesize-prepared-block" -> {
                    val headers = mapOf(
                        "Content-Type" to "audio/pcm", "Content-Length" to "4", "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "pcm_s16le", "X-Holos-Sample-Rate" to "24000", "X-Holos-Channels" to "1",
                        "X-Holos-Request-SHA256" to live[0]["liveRequestSha256"].toString(), "X-Holos-Emotion-Recipe" to profile.recipe,
                        "X-Holos-Emotion-Version" to "1", "X-Holos-Emotion-Block-Input-SHA256" to job.first.inputHash,
                        "X-Holos-Emotion-Joined-Text-SHA256" to job.first.joinedHash,
                        "X-Holos-Emotion-Block-Decision-SHA256" to if (fakeHash) "0".repeat(64) else live[0]["blockDecisionSha256"].toString(),
                        "X-Holos-Emotion-Speed-Milli" to "1219", "X-Holos-Emotion-Sentence-Pause-MS" to "130",
                    )
                    Reply(uri, byteArrayOf(4,3,2,1), headers)
                }
                else -> error("unexpected fallback")
            }.also(staged::add)
        }
        assertThrows(ReaderApiException::class.java) { client.play(job.first, ReaderRequestCancellation(), { true }) {} }
        assertTrue(urls.isEmpty())
        client.discover(ReaderRequestCancellation())
        var out = ByteArray(0)
        val decision = client.play(job.first, ReaderRequestCancellation(), { true }) { out += it }
        assertArrayEquals(byteArrayOf(4,3,2,1), out)
        assertEquals(1219, decision.speed)
        assertEquals(liveBody, staged.last().sent.toString("UTF-8"))
        assertEquals("Bearer fixture-test-token", staged.last().authorization)
        assertFalse(staged.last().instanceFollowRedirects)
        fakeHash = true
        assertThrows(ReaderApiException::class.java) {
            client.play(job.first, ReaderRequestCancellation(), { true }) { error("unverified PCM") }
        }
        fakeHash = false
        var stopped = false
        assertThrows(java.io.InterruptedIOException::class.java) {
            client.play(job.first, ReaderRequestCancellation { stopped }, { true }) { stopped = true }
        }
        assertTrue(staged.all { it.closed })
    }

    @Test fun noStagingOrDownloadUntilCompleteReceiptAndBadArtifactLeavesNoGeneration() {
        val origin = ReaderOrigin.parse("https://fixture.test")
        val requests = mutableListOf<String>()
        var pending = true
        var partialReady = false
        val client = ReaderEmotionClient(origin, "fixture-token", profile) { uri ->
            requests += uri.path
            when {
                uri.path == "/v1/experiments/emotion" -> Reply(uri, encode(receipt["negotiated"]).encodeToByteArray(),
                    mapOf("Content-Type" to "application/json"))
                uri.path == job.path -> {
                    val value = ready().apply {
                        if (pending) {
                            put("state", "rendering")
                            put("completedBlocks", 1.toBigDecimal())
                            put("chapters", job.chapters.map { mapOf("id" to it.toBigDecimal(), "ready" to partialReady) })
                            for (key in listOf("emotionBlockDecisions", "emotionChapterReceipts", "pacingPlanSha256", "finalReceiptSha256")) remove(key)
                        }
                    }
                    Reply(uri, encode(value).encodeToByteArray(), mapOf("Content-Type" to "application/json"))
                }
                uri.path.endsWith("/0/chapter.wav.idx") -> {
                    val index = receipt.records("chapterReceipts").first().records("artifacts")
                        .single { it["name"] == "chapter.wav.idx" }
                    val size = index.intField("bytes")
                    Reply(uri, ByteArray(size), mapOf("Content-Type" to "text/plain", "Content-Length" to "$size",
                        "X-Holos-Content-SHA256" to (index["sha256"] as String)))
                }
                else -> error("Artifact requested unexpectedly")
            }
        }
        val dir = java.nio.file.Files.createTempDirectory("emotion-no-publication").toFile()
        try {
            client.discover(ReaderRequestCancellation())
            assertEquals(ReaderEmotionClient.Status.Processing(1), client.progress(job, ReaderRequestCancellation()) { true })
            partialReady = true
            assertThrows(ReaderApiException::class.java) { client.progress(job, ReaderRequestCancellation()) { true } }
            assertTrue(requests.none { "/chapters/" in it })
            pending = false
            val ready = client.progress(job, ReaderRequestCancellation()) { true } as ReaderEmotionClient.Status.Finished
            assertThrows(ReaderApiException::class.java) { client.download(ready, dir, ReaderRequestCancellation()) { true } }
            assertEquals(listOf("${job.path}/chapters/0/chapter.wav.idx"), requests.filter { "/chapters/" in it })
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun playRechecksDataSaverBeforeDispatchAndBeforeBodyWriteWithoutAbortingActiveStream() {
        val origin = ReaderOrigin.parse("https://fixture.test")
        val caps = receipt["negotiated"] as Map<*, *>
        val live = receipt.records("live")
        val synthRequests = mutableListOf<Reply>()
        var currentCost = NetworkCost.UNMETERED_WIFI
        var currentPolicy = LiveTransportPolicy.DATA_SAVER
        var allowMeteredOnce = false
        var switchCostOnConnect: NetworkCost? = null
        val client = ReaderEmotionClient(origin, "fixture-test-token", profile) { uri ->
            when (uri.path) {
                "/v1/experiments/emotion" -> Reply(
                    uri,
                    encode(caps).encodeToByteArray(),
                    mapOf("Content-Type" to "application/json"),
                )
                "/v1/synthesize-prepared-block" -> {
                    switchCostOnConnect?.let { currentCost = it }
                    val headers = mapOf(
                        "Content-Type" to "audio/pcm", "Content-Length" to "4", "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "pcm_s16le", "X-Holos-Sample-Rate" to "24000", "X-Holos-Channels" to "1",
                        "X-Holos-Request-SHA256" to live[0]["liveRequestSha256"].toString(), "X-Holos-Emotion-Recipe" to profile.recipe,
                        "X-Holos-Emotion-Version" to "1", "X-Holos-Emotion-Block-Input-SHA256" to job.first.inputHash,
                        "X-Holos-Emotion-Joined-Text-SHA256" to job.first.joinedHash,
                        "X-Holos-Emotion-Block-Decision-SHA256" to live[0]["blockDecisionSha256"].toString(),
                        "X-Holos-Emotion-Speed-Milli" to "1219", "X-Holos-Emotion-Sentence-Pause-MS" to "130",
                    )
                    Reply(uri, byteArrayOf(4, 3, 2, 1), headers).also(synthRequests::add)
                }
                else -> error("unexpected path ${uri.path}")
            }
        }
        client.discover(ReaderRequestCancellation())

        // 1. Network flips from Wi-Fi to metered after preparation (before play dispatch) -> zero POSTs
        currentCost = NetworkCost.METERED
        val blockedBeforeConnect = assertThrows(ReaderApiException::class.java) {
            client.play(
                block = job.first,
                cancel = ReaderRequestCancellation(),
                mayContinue = { true },
                mayDispatchRequest = {
                    com.holos.reader.tts.resolveEmotionPcmLiveTransport(currentPolicy, currentCost, allowMeteredOnce)
                    true
                },
            ) {}
        }
        assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, blockedBeforeConnect.problem)
        assertTrue("Must not open connection when already metered under Data Saver", synthRequests.isEmpty())

        // 2. Network flips between connect and body write -> zero body bytes written
        currentCost = NetworkCost.UNMETERED_WIFI
        switchCostOnConnect = NetworkCost.UNKNOWN
        val blockedBeforeBody = assertThrows(ReaderApiException::class.java) {
            client.play(
                block = job.first,
                cancel = ReaderRequestCancellation(),
                mayContinue = { true },
                mayDispatchRequest = {
                    com.holos.reader.tts.resolveEmotionPcmLiveTransport(currentPolicy, currentCost, allowMeteredOnce)
                    true
                },
            ) {}
        }
        assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED, blockedBeforeBody.problem)
        assertEquals(1, synthRequests.size)
        assertEquals("Must write 0 request body bytes when cost flips before write", 0, synthRequests.last().sent.size())

        // 3. Steady Wi-Fi succeeds, and switching to metered AFTER headers/during PCM stream does not abort active stream
        currentCost = NetworkCost.UNMETERED_WIFI
        switchCostOnConnect = null
        var received = ByteArray(0)
        client.play(
            block = job.first,
            cancel = ReaderRequestCancellation(),
            mayContinue = { true },
            mayDispatchRequest = {
                com.holos.reader.tts.resolveEmotionPcmLiveTransport(currentPolicy, currentCost, allowMeteredOnce)
                true
            },
        ) { chunk ->
            currentCost = NetworkCost.METERED
            received += chunk
        }
        assertArrayEquals(byteArrayOf(4, 3, 2, 1), received)

        // 4. Approved one-time metered fallback succeeds and updates transport to current metered cost
        currentCost = NetworkCost.METERED
        allowMeteredOnce = true
        var observedTransport: EffectiveLiveTransport? = null
        client.play(
            block = job.first,
            cancel = ReaderRequestCancellation(),
            mayContinue = { true },
            mayDispatchRequest = {
                observedTransport = com.holos.reader.tts.resolveEmotionPcmLiveTransport(currentPolicy, currentCost, allowMeteredOnce)
                true
            },
        ) {}
        assertEquals(NetworkCost.METERED, observedTransport?.networkCost)
        assertTrue(observedTransport?.userApprovedMeteredFallback == true)
    }

    @Test fun progressPreservesFailureCodeForFailedEmotionJobsAndClearsForCancelled() {
        val origin = ReaderOrigin.parse("https://fixture.test")
        var currentState = "failed"
        var currentFailureCode: String? = "emotion_pacing_failed"
        val client = ReaderEmotionClient(origin, "fixture-token", profile) { uri ->
            when (uri.path) {
                "/v1/experiments/emotion" -> Reply(
                    uri,
                    encode(receipt["negotiated"]).encodeToByteArray(),
                    mapOf("Content-Type" to "application/json"),
                )
                job.path -> {
                    val value = ready().apply {
                        put("state", currentState)
                        put("completedBlocks", 1.toBigDecimal())
                        put("chapters", job.chapters.map { mapOf("id" to it.toBigDecimal(), "ready" to false) })
                        if (currentFailureCode != null) put("failureCode", currentFailureCode) else remove("failureCode")
                        for (key in listOf("emotionBlockDecisions", "emotionChapterReceipts", "pacingPlanSha256", "finalReceiptSha256")) remove(key)
                    }
                    Reply(uri, encode(value).encodeToByteArray(), mapOf("Content-Type" to "application/json"))
                }
                else -> error("Unexpected path ${uri.path}")
            }
        }
        client.discover(ReaderRequestCancellation())
        val cases = listOf(
            Triple("failed", "emotion_pacing_failed", ReaderJobFailure.EMOTION_PACING_FAILED),
            Triple("failed", "artifact_write_failed", ReaderJobFailure.ARTIFACT_WRITE_FAILED),
            Triple("failed", "emotion_receipt_failed", ReaderJobFailure.EMOTION_RECEIPT_FAILED),
            Triple("failed", "stage_unavailable", ReaderJobFailure.STAGE_UNAVAILABLE),
            Triple("failed", "unknown_future_code", null),
            Triple("cancelled", "emotion_pacing_failed", null),
        )
        for ((state, code, expectedFailure) in cases) {
            currentState = state
            currentFailureCode = code
            val status = client.progress(job, ReaderRequestCancellation()) { true }
            assertEquals(ReaderEmotionClient.Status.Stopped(state, expectedFailure), status)
        }
    }

    @Test fun ordinaryCapabilityDoesNotProbeLabAndRequiresExactBearerDryProfile() {
        val origin = ReaderOrigin.parse("https://fixture.test")
        val negotiated = (receipt["negotiated"] as Map<*, *>).filterKeys { it != "experimental" } +
            mapOf("profile" to "operator-local-f16-v1", "scope" to "reader-prepared-block",
                "modelPrecision" to "float16", "qualityLimitations" to listOf("anger", "disgust", "surprise"))
        val standardVoice = mapOf("voice" to "holos-uk", "recipe" to "holos-fp32-speaker84-r2",
            "backend" to "ort-cpu", "sampleRate" to 24000.toBigDecimal(), "channels" to 1.toBigDecimal(),
            "format" to "pcm_s16le", "textModes" to listOf(READER_PREPARED_TEXT_MODE))
        val offline = standardVoice + mapOf("cacheVersion" to 2.toBigDecimal(), "pauseMs" to 260.toBigDecimal(),
            "maxRequestBytes" to 2097152.toBigDecimal(), "maxChapters" to 16.toBigDecimal(),
            "maxBlocksPerChapter" to 1024.toBigDecimal(), "maxSegmentsPerBlock" to 8.toBigDecimal())
        val dry = mapOf("apiVersion" to 1.toBigDecimal(), "maxTextCodePoints" to 2000.toBigDecimal(),
            "live" to standardVoice, "offline" to offline)
        var payload: Map<String, Any?> = dry
        var last: Reply? = null
        val paths = mutableListOf<String>()
        val factory: (URI) -> HttpsURLConnection = { uri ->
            paths += uri.path
            assertEquals("/v1/capabilities", uri.path)
            Reply(uri, encode(payload).encodeToByteArray(), mapOf("Content-Type" to "application/json")).also { last = it }
        }
        val client = ReaderEmotionClient(origin, "fixture-token", profile, connect = factory)
        assertThrows(ReaderApiException::class.java) { client.discoverOrdinary(ReaderRequestCancellation()) }
        assertNull(ReaderApiV1(origin, "fixture-token", connect = factory).discover().emotion)
        payload = dry + ("emotionPreparedBlock" to negotiated)
        assertEquals(profile, client.discoverOrdinary(ReaderRequestCancellation()).emotion)
        assertEquals("Bearer fixture-token", last?.authorization)
        assertNull(ReaderApiV1(origin, null, connect = factory).discover().emotion)
        for (wrong in listOf(negotiated + ("experimental" to true), negotiated + ("modelPrecision" to "float32"),
            negotiated + ("qualityLimitations" to emptyList<String>()), negotiated + ("emotionRecipe" to "stale"))) {
            payload = dry + ("emotionPreparedBlock" to wrong)
            assertThrows(ReaderApiException::class.java) { client.discoverOrdinary(ReaderRequestCancellation()) }
            assertNull(ReaderApiV1(origin, "fixture-token", connect = factory).discover().emotion)
        }
        assertTrue(paths.all { it == "/v1/capabilities" })
    }

    @Test fun normalPreparedPlannerPreservesRolesNumbersAndNoAttributionPause() {
        val plan = ReaderAdaptivePlan(listOf("holos-uk", "holos-uk", "holos-uk-speaker43"),
            listOf("holos-fp32-speaker84-r2", "holos-fp32-speaker84-r2", "holos-fp32-speaker43-r2"),
            listOf("holos-fp32-speaker84-r2", "holos-fp32-speaker84-r2", "holos-fp32-speaker43-r2"),
            "aggregate", 24000, 24000)
        val block = ReaderEmotionBlock.prepareReaderBlock(2, 11, 1150, profile,
            "Він сказав: «Стій!» — прошепотів він. Потому минуло 12 днів.", plan, "holos-uk", UkrainianStressifier(null))
        val parts = block.segments
        assertTrue(parts.any { it.voice == "holos-uk-speaker43" && !it.sentenceEnd })
        assertTrue(parts.any { it.sentenceEnd && it.voice == "holos-uk" })
        assertFalse(parts.last().sentenceEnd)
        assertTrue(parts.none { it.text.any(Char::isDigit) })
        assertTrue(parts.joinToString(" ") { it.text }.replace("́", "").contains("дванадцять"))
        val time = ReaderEmotionBlock.prepareReaderBlock(2, 12, 1150, profile,
            "Дата 24. 08. 2026 року. Наступний день.", null, "holos-uk", UkrainianStressifier(null))
        assertTrue(time.segments.all { it.voice == "holos-uk" })
        assertEquals(1, time.segments.count { it.sentenceEnd })
        assertTrue(time.segments.none { it.text.any(Char::isDigit) })
    }

    @Test fun contextualPreparationUsesTheSamePacingCutsAndRejectsReorderedParts() {
        val raw = "Ста́рий замок. Потому минуло 12 днів."
        val accents = UkrainianStressifier(null)
        val plain = ReaderEmotionBlock.prepareReaderBlock(2, 11, 1150, profile, raw, null, "holos-uk", accents)
        fun resolved(parts: List<PreparedStressPart>): List<PreparedStressOutputSegment> =
            PreparedStressSnapshot.prepare(11, parts, 2000, accents).segments.map {
                PreparedStressOutputSegment(it.partIndex, it.role, it.text)
            }

        val combined = ReaderEmotionBlock.prepareReaderBlock(2, 11, 1150, profile, raw,
            null, "holos-uk", accents, resolveStress = ::resolved)
        assertEquals(plain.segments, combined.segments)
        assertEquals(plain.inputHash, combined.inputHash)
        assertTrue(combined.segments.first().text.contains("Ста́рий"))
        assertTrue(combined.segments.none { it.text.any(Char::isDigit) })

        val rejected = runCatching {
            ReaderEmotionBlock.prepareReaderBlock(2, 11, 1150, profile, raw, null, "holos-uk", accents) {
                resolved(it).reversed()
            }
        }.exceptionOrNull() as? ReaderApiException
        assertEquals(ReaderApiProblem.PREPARATION_FAILED, rejected?.problem)
    }

    @Test fun operatorLocalV2DiscoversConfirmsAndUsesAdaptiveOfflineRecipes() {
        val v2 = ReaderEmotionProfile.operatorLocalV2
        assertEquals(2, v2.version)
        assertEquals(EMOTION_LAB_RECIPE_V2, v2.recipe)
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
                "textModes": ["$READER_PREPARED_TEXT_MODE"],
                "recipePrecondition": true
              },
              "offline": {
                "voice": "holos-uk",
                "recipe": "holos-fp32-speaker84-r4",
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
              },
              "emotionPreparedBlock": {
                "profile": "operator-local-f16-v2",
                "scope": "reader-prepared-block",
                "modelPrecision": "float16",
                "qualityLimitations": ["anger", "disgust", "surprise"],
                "emotionPreparedBlockVersion": 2,
                "option": "emotion-pacing-f16-block-v2",
                "emotionRecipe": "$EMOTION_LAB_RECIPE_V2",
                "textMode": "$READER_PREPARED_TEXT_MODE",
                "sampleRate": 24000,
                "format": "pcm_s16le",
                "channels": 1,
                "voiceTransitionPauseMs": 135,
                "maxTokensIncludingSpecials": 128,
                "maxSegmentsPerBlock": 8,
                "maxLiveRequestBytes": 16384,
                "maxJobBlocks": 64,
                "maxJobChapters": 16,
                "maxJobRequestBytes": 2097152,
                "maxReadyReceiptBytes": 65536,
                "voices": [
                  {
                    "voice": "holos-uk",
                    "recipe": "holos-fp32-speaker84-r4",
                    "offlineRecipe": "holos-fp32-speaker84-r4",
                    "adaptiveOfflineRecipe": "holos-fp32-speaker84-r4-vt135",
                    "speaker": 84,
                    "backend": "ort-cpu"
                  },
                  {
                    "voice": "holos-uk-speaker43",
                    "recipe": "holos-fp32-speaker43-r4",
                    "offlineRecipe": "holos-fp32-speaker43-r4",
                    "adaptiveOfflineRecipe": "holos-fp32-speaker43-r4-vt135",
                    "speaker": 43,
                    "backend": "ort-cpu"
                  }
                ]
              }
            }
        """.trimIndent()
        val api = ReaderApiV1(ReaderOrigin.parse("https://reader.example"), "tok") { uri ->
            Reply(uri, capsJson.toByteArray(), mapOf("Content-Type" to "application/json"))
        }
        val caps = api.discover(ReaderRequestCancellation { false })
        assertTrue(caps.live.recipePrecondition)
        assertEquals(v2, caps.emotion)

        val adaptivePlan = ReaderAdaptivePlan(
            voiceIds = listOf("holos-uk", "holos-uk-speaker43", "holos-uk"),
            liveRecipes = listOf("holos-fp32-speaker84-r4", "holos-fp32-speaker43-r4", "holos-fp32-speaker84-r4"),
            offlineRecipes = listOf("holos-fp32-speaker84-r4-vt135", "holos-fp32-speaker43-r4-vt135", "holos-fp32-speaker84-r4-vt135"),
            offlineRecipe = "holos-adaptive-r4-vt135",
            liveRate = 24000,
            offlineRate = 24000,
        )
        assertTrue(v2.acceptsSelection(adaptivePlan, "holos-uk"))
        val accents = UkrainianStressifier(null)
        val liveBlock = ReaderEmotionBlock.prepareReaderBlock(0, 1, 1000, v2, "Він сказав: «Привіт!»", adaptivePlan, "holos-uk", accents, forOffline = false)
        assertTrue(liveBlock.config().contains(""""emotionPreparedBlockVersion":2"""))
        assertTrue(liveBlock.segments.all { it.recipe.endsWith("-r4") })

        val offlineBlock = ReaderEmotionBlock.prepareReaderBlock(0, 1, 1000, v2, "Він сказав: «Привіт!»", adaptivePlan, "holos-uk", accents, forOffline = true)
        assertTrue(offlineBlock.segments.all { it.recipe.endsWith("-r4-vt135") })
    }

    private fun encode(value: Any?): String = when (value) {
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { readerJsonQuote(it.key as String) + ":" + encode(it.value) }
        is List<*> -> value.joinToString(",", "[", "]") { encode(it) }
        is String -> readerJsonQuote(value)
        is Boolean, is BigDecimal -> value.toString()
        null -> "null"
        else -> error("Unexpected fixture type")
    }

    private class Reply(uri: URI, private val bytes: ByteArray, private val metadata: Map<String, String>) : HttpsURLConnection(uri.toURL()) {
        val sent = ByteArrayOutputStream()
        var closed = false
        var authorization: String? = null
        override fun getResponseCode(): Int { authorization = getRequestProperty("Authorization"); return 200 }
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getOutputStream() = sent
        override fun getHeaderField(name: String) = metadata[name]
        override fun connect() {}
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
