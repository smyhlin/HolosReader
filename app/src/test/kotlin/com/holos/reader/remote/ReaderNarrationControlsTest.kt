package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.util.BoundedJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderNarrationControlsTest {
    private val origin = ReaderOrigin.parse("https://controls.example.test")

    private fun ncJson(
        version: Int = 1,
        recipe: String = READER_NARRATION_CONTROLS_RECIPE,
        operation: String = "live",
        supported: List<String> = listOf("rate", "breakMs"),
        rateMin: Double = 0.5,
        rateMax: Double = 2.0,
        breakMin: Int = 0,
        breakMax: Int = 2000,
        optIn: Boolean = true,
    ): String {
        val supJson = supported.joinToString(",", "[", "]") { "\"$it\"" }
        val boundsParts = buildList {
            if ("rate" in supported) {
                add(""""rate":{"min":$rateMin,"max":$rateMax,"mode":"relative_multiplier","effectiveSpeedMin":0.5,"effectiveSpeedMax":2.5}""")
            }
            if ("breakMs" in supported) {
                add(""""breakMs":{"min":$breakMin,"max":$breakMax,"position":"after"}""")
            }
        }.joinToString(",", "{", "}")
        return """{"version":$version,"recipe":"$recipe","optIn":$optIn,"representation":"structured_json","source":"explicit_authored","distinctFromAutomaticEmotion":true,"precedence":"explicit_over_automatic","operation":"$operation","supported":$supJson,"bounds":$boundsParts}"""
    }

    private fun voiceJson(
        voice: String,
        recipe: String,
        model: String? = null,
        sampleRate: Int = 24000,
        supportsOpus: Boolean = true,
        nc: String? = null,
    ): String = buildString {
        append("""{"voice":"$voice","recipe":"$recipe","backend":"ort-cpu","sampleRate":$sampleRate,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]""")
        if (model != null) append(""","model":"$model"""")
        if (supportsOpus && (sampleRate == 24000 || sampleRate == 48000)) {
            append(""","audioFormats":["pcm_s16le","ogg_opus"],"opusProfile":{"codec":"opus","container":"ogg","channels":1,"inputSampleRate":$sampleRate,"outputSampleRate":48000,"bitrateBps":32000,"frameDurationMs":20,"timeline":"ogg_granule_pre_skip_v1"}""")
        }
        if (nc != null) append(""","narrationControls":$nc""")
        append('}')
    }

    private fun capabilitiesJson(
        liveNc: String? = ncJson(operation = "live"),
        offlineNc: String? = ncJson(operation = "offline"),
        mixedLiveHolosNc: String? = ncJson(operation = "live"),
        mixedLiveSuperNc: String? = ncJson(operation = "live"),
        mixedOffHolosNc: String? = ncJson(operation = "offline"),
        mixedOffSuperNc: String? = ncJson(operation = "offline"),
        includeEmotion: Boolean = false,
    ): String {
        val live = voiceJson("holos-uk", "holos-fp32-speaker84-r4", "holos-tts", 24000, true, liveNc)
        val offVoice = voiceJson("holos-uk", "holos-fp32-speaker84-r4", "holos-tts", 24000, true, offlineNc)
        val offline = offVoice.dropLast(1) + ""","cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":32,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16}"""
        val adaptiveLive = listOf(
            voiceJson("holos-uk", "holos-fp32-speaker84-r4", "holos-tts", 24000, true, liveNc),
            voiceJson("supertonic-3-f1", "supertonic-3-f1-r1", "supertonic-3", 44100, false, liveNc),
        ).joinToString(",", "[", "]")
        val adaptiveOff = listOf(
            voiceJson("holos-uk", "holos-fp32-speaker84-r4", "holos-tts", 24000, true, offlineNc),
            voiceJson("supertonic-3-f1", "supertonic-3-f1-r1", "supertonic-3", 44100, false, offlineNc),
        ).joinToString(",", "[", "]")
        val mixedLive = listOf(
            voiceJson("holos-uk", "holos-fp32-speaker84-r4-pcm48-r1", "holos-tts", 48000, true, mixedLiveHolosNc),
            voiceJson("supertonic-3-f1", "supertonic-3-f1-r1-pcm48-r1", "supertonic-3", 48000, true, mixedLiveSuperNc),
        ).joinToString(",", "[", "]")
        val mixedOff = listOf(
            voiceJson("holos-uk", "holos-fp32-speaker84-r4-pcm48-r1", "holos-tts", 48000, true, mixedOffHolosNc),
            voiceJson("supertonic-3-f1", "supertonic-3-f1-r1-pcm48-r1", "supertonic-3", 48000, true, mixedOffSuperNc),
        ).joinToString(",", "[", "]")
        val emotionField = if (includeEmotion) {
            ""","emotionPacing":{"version":1,"scope":"paragraph","textMode":"$READER_PREPARED_TEXT_MODE","precision":"int8","recipe":"$READER_PARAGRAPH_PACING_RECIPE"}"""
        } else ""
        return """{"apiVersion":1,"maxTextCodePoints":800,"live":$live,"offline":$offline,"adaptiveVoices":{"version":1,"offlineRecipe":"adaptive-r1","live":$adaptiveLive,"offline":$adaptiveOff},"mixedVoiceCatalog":{"version":1,"offlineRecipe":"mixed-r1","live":$mixedLive,"offline":$mixedOff}$emotionField}"""
    }

    @Test
    fun parsesCapabilitiesFullPartialDisabledOlderAndRejectedVersion() {
        val fullCaps = ReaderApiV1(origin, "tok") { Reply(200, capabilitiesJson()) }.discover()
        val liveNc = fullCaps.live.narrationControls
        assertNotNull(liveNc)
        assertEquals(1, liveNc!!.version)
        assertEquals(READER_NARRATION_CONTROLS_RECIPE, liveNc.recipe)
        assertTrue(liveNc.supportsRate)
        assertEquals(0.5, liveNc.rateMin, 1e-9)
        assertEquals(2.0, liveNc.rateMax, 1e-9)
        assertTrue(liveNc.supportsBreakMs)
        assertEquals(0, liveNc.breakMinMs)
        assertEquals(2000, liveNc.breakMaxMs)
        assertNotNull(fullCaps.offline?.voice?.narrationControls)
        assertNotNull(fullCaps.mixedVoices?.live?.get("holos-uk")?.narrationControls)
        assertNotNull(fullCaps.mixedVoices?.live?.get("supertonic-3-f1")?.narrationControls)

        val rateOnlyCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = ncJson(operation = "live", supported = listOf("rate"))))
        }.discover()
        assertTrue(rateOnlyCaps.live.narrationControls!!.supportsRate)
        assertFalse(rateOnlyCaps.live.narrationControls!!.supportsBreakMs)

        val breakOnlyCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = ncJson(operation = "live", supported = listOf("breakMs"), breakMax = 1200)))
        }.discover()
        assertFalse(breakOnlyCaps.live.narrationControls!!.supportsRate)
        assertTrue(breakOnlyCaps.live.narrationControls!!.supportsBreakMs)
        assertEquals(1200, breakOnlyCaps.live.narrationControls!!.breakMaxMs)

        val disabledCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = ncJson(operation = "live", supported = emptyList())))
        }.discover()
        assertNull(disabledCaps.live.narrationControls)

        val olderCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = null, offlineNc = null))
        }.discover()
        assertNull(olderCaps.live.narrationControls)
        assertNull(olderCaps.offline?.voice?.narrationControls)

        val v2Caps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = ncJson(version = 2, operation = "live")))
        }.discover()
        assertNull(v2Caps.live.narrationControls)
    }

    @Test
    fun livePlaySendsExplicitControlsPreservesPreparedTextAndAppliesUserSpeedOnce() {
        val requests = ArrayList<Map<String, Any?>>()
        val api = ReaderApiV1(origin, "tok") { uri ->
            when (uri.path) {
                "/v1/capabilities" -> Reply(200, capabilitiesJson())
                "/v1/synthesize" -> Reply(
                    200,
                    ByteArray(960),
                    contentType = "audio/pcm",
                    headers = mapOf(
                        "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "pcm_s16le",
                        "X-Holos-Sample-Rate" to "24000",
                        "X-Holos-Channels" to "1",
                        "X-Holos-Recipe" to "holos-fp32-speaker84-r4",
                        "X-Holos-Narration-Controls-Recipe" to "narration-controls-v1-r850-b300",
                    ),
                    onBody = { raw -> requests.add(BoundedJson(raw.decodeToString()).read()) },
                )
                else -> error("Unexpected path: ${uri.path}")
            }
        }
        val caps = api.discover()
        val control = ReaderNarrationControl(rateMilli = 850, breakMs = 300)
        val text = "Зустріч 22.08.2025 о 14:30. Текст <break time=\"500ms\"/> і му\u0301дрий замок."
        var pcmFrames = 0
        val ok = api.streamBlock(
            capabilities = caps,
            text = text,
            speed = 1.25f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            narrationControl = control,
        ) { pcmFrames += it.size }

        assertTrue(ok)
        assertEquals(480, pcmFrames)
        assertEquals(1, requests.size)
        val req = requests.single()
        assertEquals(READER_PREPARED_TEXT_MODE, req["textMode"])
        assertEquals(1.25f, (req["speed"] as BigDecimal).toFloat(), 1e-6f)
        assertEquals(1, (req["narrationControlsVersion"] as BigDecimal).intValueExact())
        val nc = req["narrationControl"] as Map<*, *>
        assertEquals(0.85, (nc["rate"] as BigDecimal).toDouble(), 1e-9)
        assertEquals(300, (nc["breakMs"] as BigDecimal).intValueExact())
        val sentText = req["text"] as String
        assertFalse(sentText.any { it.isDigit() })
        assertEquals(readerNarrationSegments(text, 800) { it }.single(), sentText)
        assertTrue(sentText.contains("му\u0301дрий"))
    }

    @Test
    fun livePlayDefaultOmitsNarrationControlsAndRejectsUnexpectedServerHeader() {
        val requests = ArrayList<Map<String, Any?>>()
        val api = ReaderApiV1(origin, "tok") { uri ->
            when (uri.path) {
                "/v1/capabilities" -> Reply(200, capabilitiesJson())
                "/v1/synthesize" -> Reply(
                    200,
                    ByteArray(480),
                    contentType = "audio/pcm",
                    headers = mapOf(
                        "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "pcm_s16le",
                        "X-Holos-Sample-Rate" to "24000",
                        "X-Holos-Channels" to "1",
                        "X-Holos-Recipe" to "holos-fp32-speaker84-r4",
                    ),
                    onBody = { raw -> requests.add(BoundedJson(raw.decodeToString()).read()) },
                )
                else -> error("Unexpected path")
            }
        }
        val caps = api.discover()
        assertTrue(
            api.streamBlock(
                capabilities = caps,
                text = "Звичайний текст без керування.",
                speed = 1.1f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            ) {},
        )
        assertEquals(1, requests.size)
        assertFalse(requests.single().containsKey("narrationControlsVersion"))
        assertFalse(requests.single().containsKey("narrationControl"))

        val missingHeader = assertThrows(ReaderApiException::class.java) {
            api.streamBlock(
                capabilities = caps,
                text = "Перевірка заголовка.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                narrationControl = ReaderNarrationControl(rateMilli = 900),
            ) {}
        }
        assertEquals(ReaderApiProblem.INCOMPATIBLE, missingHeader.problem)
    }

    @Test
    fun dynamicEmotionsExplicitPrecedenceAndBreakOnlyCombination() {
        val requests = ArrayList<Map<String, Any?>>()
        val api = ReaderApiV1(origin, "tok") { uri ->
            when (uri.path) {
                "/v1/capabilities" -> Reply(200, capabilitiesJson(includeEmotion = true))
                "/v1/emotion-pacing-prepared" -> Reply(
                    200,
                    """{"recipe":"$READER_PARAGRAPH_PACING_RECIPE","speedMilli":1320,"pauseMs":180}""",
                )
                "/v1/synthesize" -> Reply(
                    200,
                    ByteArray(480),
                    contentType = "audio/pcm",
                    headers = mapOf(
                        "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "pcm_s16le",
                        "X-Holos-Sample-Rate" to "24000",
                        "X-Holos-Channels" to "1",
                        "X-Holos-Recipe" to "holos-fp32-speaker84-r4",
                        "X-Holos-Narration-Controls-Recipe" to "narration-controls-v1-r850-b200",
                    ),
                    onBody = { raw -> requests.add(BoundedJson(raw.decodeToString()).read()) },
                )
                else -> error("Unexpected path: ${uri.path}")
            }
        }
        val caps = api.discover()
        val emotion = checkNotNull(caps.emotion)
        var pacedPause = 0
        api.streamBlock(
            capabilities = caps,
            text = "Яскравий абзац із емоційним темпом.",
            speed = 1.15f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            emotionPacing = emotion,
            onPacedPause = { pacedPause = it },
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            narrationControl = ReaderNarrationControl(rateMilli = 850, breakMs = 200),
        ) {}
        assertEquals(180, pacedPause)
        assertEquals(1.15f, (requests.last()["speed"] as BigDecimal).toFloat(), 1e-6f)

        val breakOnlyRequests = ArrayList<Map<String, Any?>>()
        val breakApi = ReaderApiV1(origin, "tok") { uri ->
            when (uri.path) {
                "/v1/emotion-pacing-prepared" -> Reply(
                    200,
                    """{"recipe":"$READER_PARAGRAPH_PACING_RECIPE","speedMilli":1320,"pauseMs":200}""",
                )
                "/v1/synthesize" -> Reply(
                    200,
                    ByteArray(480),
                    contentType = "audio/pcm",
                    headers = mapOf(
                        "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "pcm_s16le",
                        "X-Holos-Sample-Rate" to "24000",
                        "X-Holos-Channels" to "1",
                        "X-Holos-Recipe" to "holos-fp32-speaker84-r4",
                        "X-Holos-Narration-Controls-Recipe" to "narration-controls-v1-b250",
                    ),
                    onBody = { raw -> breakOnlyRequests.add(BoundedJson(raw.decodeToString()).read()) },
                )
                else -> error("Unexpected path: ${uri.path}")
            }
        }
        breakApi.streamBlock(
            capabilities = caps,
            text = "Пауза без явного темпу.",
            speed = 1.15f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            emotionPacing = emotion,
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            narrationControl = ReaderNarrationControl(breakMs = 250),
        ) {}
        assertEquals(1.32f, (breakOnlyRequests.single()["speed"] as BigDecimal).toFloat(), 1e-6f)
        val sentNc = breakOnlyRequests.single()["narrationControl"] as Map<*, *>
        assertFalse(sentNc.containsKey("rate"))
        assertEquals(250, (sentNc["breakMs"] as BigDecimal).intValueExact())
    }

    @Test
    fun bothAdaptiveRoleAssignmentsAndRepeatedSpeakerBreakSemantics() {
        val sentPayloads = ArrayList<Map<String, Any?>>()
        val caps = ReaderApiV1(origin, "tok") { Reply(200, capabilitiesJson()) }.discover()
        val mixedChoices = checkNotNull(caps.mixedVoices?.choices())
        val planHolosNarrator = checkNotNull(mixedChoices.plan(listOf("holos-uk", "holos-uk", "supertonic-3-f1")))
        val planSuperNarrator = checkNotNull(mixedChoices.plan(listOf("supertonic-3-f1", "supertonic-3-f1", "holos-uk")))

        fun makeApi(expectedRecipe: String) = ReaderApiV1(origin, "tok") { uri ->
            when (uri.path) {
                "/v1/synthesize" -> Reply(
                    200,
                    ByteArray(960),
                    contentType = "audio/pcm",
                    dynamicHeaders = { raw ->
                        val parsed = BoundedJson(raw.decodeToString()).read()
                        sentPayloads.add(parsed)
                        mapOf(
                            "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                            "X-Holos-Audio-Format" to "pcm_s16le",
                            "X-Holos-Sample-Rate" to "48000",
                            "X-Holos-Channels" to "1",
                            "X-Holos-Recipe" to (parsed["recipe"] as String),
                            "X-Holos-Voice" to (parsed["voice"] as String),
                            "X-Holos-Narration-Controls-Recipe" to expectedRecipe,
                        )
                    },
                )
                else -> error("Unexpected path")
            }
        }

        val paragraph = "Оповідач зупинився біля вікна. «Ти чуєш цей дощ?» — спитала вона."
        val control = ReaderNarrationControl(rateMilli = 900, breakMs = 250)

        makeApi("narration-controls-v1-r900-b250").streamBlock(
            capabilities = caps,
            text = paragraph,
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            adaptivePlan = planHolosNarrator,
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            narrationControl = control,
        ) {}
        val voicesA = sentPayloads.map { it["voice"] as String }
        assertTrue(voicesA.contains("holos-uk") && voicesA.contains("supertonic-3-f1"))
        assertEquals("holos-uk", voicesA.first())

        sentPayloads.clear()
        makeApi("narration-controls-v1-r900-b250").streamBlock(
            capabilities = caps,
            text = paragraph,
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            adaptivePlan = planSuperNarrator,
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            narrationControl = control,
        ) {}
        val voicesB = sentPayloads.map { it["voice"] as String }
        assertTrue(voicesB.contains("holos-uk") && voicesB.contains("supertonic-3-f1"))
        assertEquals("supertonic-3-f1", voicesB.first())

        sentPayloads.clear()
        val repeatedSegments = listOf(
            PreparedStressOutputSegment(0, com.holos.reader.tts.VoiceRole.NARRATOR, "Перша репліка оповідача."),
            PreparedStressOutputSegment(1, com.holos.reader.tts.VoiceRole.NARRATOR, "Друга репліка того самого оповідача."),
        )
        makeApi("narration-controls-v1-b300").streamBlock(
            capabilities = caps,
            text = "ignored",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            adaptivePlan = planHolosNarrator,
            contextualSegments = repeatedSegments,
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            narrationControl = ReaderNarrationControl(breakMs = 300),
        ) {}
        assertEquals(2, sentPayloads.size)
        assertEquals("holos-uk", sentPayloads[0]["voice"])
        assertEquals("holos-uk", sentPayloads[1]["voice"])
    }

    @Test
    fun failClosedOnOlderServerPartialSetRejectedVersionAndChangedRecipe() {
        val olderCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = null, offlineNc = null))
        }.discover()
        val olderApi = ReaderApiV1(origin, "tok") { error("Must not send network request on unsupported control") }
        val olderErr = assertThrows(ReaderApiException::class.java) {
            olderApi.streamBlock(
                capabilities = olderCaps,
                text = "Заборона прихованого даунгрейду.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                narrationControl = ReaderNarrationControl(rateMilli = 850),
            ) {}
        }
        assertEquals(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE, olderErr.problem)

        val rateOnlyCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = ncJson(operation = "live", supported = listOf("rate"))))
        }.discover()
        val partialErr = assertThrows(ReaderApiException::class.java) {
            olderApi.streamBlock(
                capabilities = rateOnlyCaps,
                text = "Непідтримувана пауза.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                narrationControl = ReaderNarrationControl(breakMs = 300),
            ) {}
        }
        assertEquals(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE, partialErr.problem)

        val fullCaps = ReaderApiV1(origin, "tok") { Reply(200, capabilitiesJson()) }.discover()
        val rejectedVerApi = ReaderApiV1(origin, "tok") {
            Reply(400, """{"error":"unsupported_narration_controls_version"}""")
        }
        val verErr = assertThrows(ReaderApiException::class.java) {
            rejectedVerApi.streamBlock(
                capabilities = fullCaps,
                text = "Версія відхилена.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                narrationControl = ReaderNarrationControl(rateMilli = 850),
            ) {}
        }
        assertEquals(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE, verErr.problem)
        assertEquals(400, verErr.httpStatus)

        val invalidApi = ReaderApiV1(origin, "tok") {
            Reply(400, """{"error":"invalid_narration_control"}""")
        }
        val invErr = assertThrows(ReaderApiException::class.java) {
            invalidApi.streamBlock(
                capabilities = fullCaps,
                text = "Некоректний параметр.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                narrationControl = ReaderNarrationControl(rateMilli = 850),
            ) {}
        }
        assertEquals(ReaderApiProblem.NARRATION_CONTROLS_INVALID, invErr.problem)

        val changedRecipeCaps = ReaderApiV1(origin, "tok") {
            Reply(200, capabilitiesJson(liveNc = ncJson(recipe = "narration-controls-v1-r2", operation = "live")))
        }.discover()
        val recipeErr = assertThrows(ReaderApiException::class.java) {
            olderApi.streamBlock(
                capabilities = changedRecipeCaps,
                text = "Змінений рецепт.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                narrationControl = ReaderNarrationControl(rateMilli = 850, recipe = READER_NARRATION_CONTROLS_RECIPE),
            ) {}
        }
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, recipeErr.problem)
    }

    @Test
    fun saveAudioJobSerializationIdempotentRetryAndDistinctCacheIdentity() {
        val dir = Files.createTempDirectory("nc-save-test-").toFile()
        try {
            val caps = ReaderApiV1(origin, "tok") { Reply(200, capabilitiesJson()) }.discover()
            val offline = checkNotNull(caps.offline)
            val blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац на 22.08.2025."),
                ReaderBlock(2, BlockType.PARAGRAPH, "Другий абзац для переходу між абзацами."),
            )
            val control = ReaderNarrationControl(rateMilli = 850, breakMs = 300)
            val job = ReaderChapterJob(
                chapterIndex = 1,
                blocks = blocks,
                speed = 1.2f,
                capabilities = caps,
                offline = offline,
                narrationControl = control,
                stressify = { it },
            )
            assertNotNull(job.narrationControlsPlanSha256)
            assertEquals("narration-controls-v1-${job.narrationControlsPlanSha256!!.take(16)}", job.narrationControlsRecipe)
            val parsedBody = BoundedJson(job.body.decodeToString()).read()
            val cfg = parsedBody["config"] as Map<*, *>
            assertEquals(1, (cfg["narrationControlsVersion"] as BigDecimal).intValueExact())
            assertEquals(READER_NARRATION_CONTROLS_RECIPE, cfg["narrationControlsRecipe"])
            assertEquals(1.2f, (cfg["speed"] as BigDecimal).toFloat(), 1e-6f)

            var submitCount = 0
            val retryApi = ReaderApiV1(origin, "tok") { uri ->
                if (uri.path == job.path) {
                    submitCount++
                    Reply(
                        202,
                        """{"id":"${job.id}","requestSha256":"${job.requestSha256}","recipe":"${job.recipe}","textMode":"$READER_PREPARED_TEXT_MODE","narrationControlsVersion":1,"narrationControlsRecipe":"${job.narrationControlsRecipe}","narrationControlsPlanSha256":"${job.narrationControlsPlanSha256}","narrationControlsSource":"$READER_NARRATION_CONTROLS_SOURCE"}""",
                    )
                } else error("Unexpected ${uri.path}")
            }
            retryApi.submit(job, ReaderRequestCancellation()) { true }
            retryApi.submit(job, ReaderRequestCancellation()) { true }
            assertEquals(2, submitCount)

            val controlledCache = ReaderChapterCache(dir, "book_c15", 1, origin, 1.2f, blocks, narrationControl = control)
            val defaultCache = ReaderChapterCache(dir, "book_c15", 1, origin, 1.2f, blocks, narrationControl = null)
            val otherControlCache = ReaderChapterCache(dir, "book_c15", 1, origin, 1.2f, blocks,
                narrationControl = ReaderNarrationControl(rateMilli = 1150, breakMs = 300))

            val rate = 24000
            val pause = rate * 260L / 1000L
            val b0Speech = 24000L + (rate * 300L / 1000L)
            val b1Start = b0Speech + pause
            val b1Speech = 20000L + (rate * 300L / 1000L)
            val totalSamples = b1Start + b1Speech + pause
            val wav = buildSilentWav(rate, (totalSamples * 2L).toInt())
            val idx = "0\t0\t$b0Speech\n2\t$b1Start\t$b1Speech\n".toByteArray(Charsets.UTF_8)
            val ready = "version=2\nsampleRate=$rate\ndataBytes=${totalSamples * 2L}\nblockCount=2\n".toByteArray(Charsets.UTF_8)

            var lastSubmittedJob: Map<String, Any?>? = null
            var lastJobPath: String? = null
            var lastJobSha: String? = null
            val fullSaveApi = ReaderApiV1(origin, "tok") { uri ->
                when {
                    uri.path == "/v1/capabilities" -> Reply(200, capabilitiesJson())
                    uri.path.startsWith("/v1/jobs/") && !uri.path.contains("/chapters/") -> Reply(
                        202,
                        byteArrayOf(),
                        dynamicBody = { method, raw ->
                            if (method == "PUT") {
                                lastJobPath = uri.path
                                lastJobSha = MessageDigest.getInstance("SHA-256").digest(raw).readerHex()
                                lastSubmittedJob = BoundedJson(raw.decodeToString()).read()
                                val jobId = uri.path.removePrefix("/v1/jobs/")
                                val planSha = job.narrationControlsPlanSha256!!
                                val rec = job.narrationControlsRecipe!!
                                202 to """{"id":"$jobId","requestSha256":"$lastJobSha","recipe":"${offline.voice.recipe}","textMode":"$READER_PREPARED_TEXT_MODE","narrationControlsVersion":1,"narrationControlsRecipe":"$rec","narrationControlsPlanSha256":"$planSha","narrationControlsSource":"$READER_NARRATION_CONTROLS_SOURCE"}""".toByteArray()
                            } else if (method == "DELETE") {
                                202 to "{}".toByteArray()
                            } else {
                                val jobId = uri.path.removePrefix("/v1/jobs/")
                                val planSha = job.narrationControlsPlanSha256!!
                                val rec = job.narrationControlsRecipe!!
                                200 to """{"id":"$jobId","state":"ready","requestSha256":"$lastJobSha","recipe":"${offline.voice.recipe}","textMode":"$READER_PREPARED_TEXT_MODE","speed":1.2,"totalBlocks":2,"completedBlocks":2,"chapters":[{"id":1,"ready":true}],"narrationControlsVersion":1,"narrationControlsRecipe":"$rec","narrationControlsPlanSha256":"$planSha","narrationControlsSource":"$READER_NARRATION_CONTROLS_SOURCE"}""".toByteArray()
                            }
                        },
                    )
                    uri.path.endsWith("/chapter.wav") -> Reply(200, wav, "audio/wav", mapOf("Content-Length" to wav.size.toString(), "X-Holos-Content-SHA256" to sha256Hex(wav)))
                    uri.path.endsWith("/chapter.wav.idx") -> Reply(200, idx, "text/plain", mapOf("Content-Length" to idx.size.toString(), "X-Holos-Content-SHA256" to sha256Hex(idx)))
                    uri.path.endsWith("/chapter.wav.ready") -> Reply(200, ready, "text/plain", mapOf("Content-Length" to ready.size.toString(), "X-Holos-Content-SHA256" to sha256Hex(ready)))
                    else -> error("Unexpected ${uri.path}")
                }
            }
            val published = ReaderChapterRender(
                api = fullSaveApi,
                transportPolicy = { LiveTransportPolicy.HIGH_QUALITY },
            ) { it }.render(controlledCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }

            assertNotNull(lastSubmittedJob)
            assertEquals(published, controlledCache.find())
            assertNull(defaultCache.find())
            assertNull(otherControlCache.find())
            assertNotNull(OfflineAudioCache.validate(published, listOf(0, 2)))
            assertNotEquals(lastJobPath, null)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveOpusTransportCarriesNarrationControlsAndValidatesRecipeHeader() {
        val requests = ArrayList<Map<String, Any?>>()
        val fakeOgg = buildMinimalValidOggOpus(24000, preSkip = 312, granulePos = 960L)
        val fakePacketDecoder = object : OpusPacketDecoder {
            override fun configureAndStart(opusHead: ByteArray) {}
            override fun decodePacket(packet: ByteArray, cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
                val pcm = ByteArray(960 * 2) { 1 }
                onPcm48kBytes(pcm, pcm.size)
            }
            override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {}
            override fun close() {}
        }
        val api = ReaderApiV1(
            origin = origin,
            token = "tok",
            createOpusPacketDecoder = { fakePacketDecoder },
        ) { uri ->
            when (uri.path) {
                "/v1/capabilities" -> Reply(200, capabilitiesJson())
                "/v1/synthesize" -> Reply(
                    200,
                    fakeOgg,
                    contentType = "audio/ogg; codecs=opus",
                    headers = mapOf(
                        "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                        "X-Holos-Audio-Format" to "ogg_opus",
                        "X-Holos-Sample-Rate" to "24000",
                        "X-Holos-Channels" to "1",
                        "X-Holos-Recipe" to "holos-fp32-speaker84-r4",
                        "X-Holos-Narration-Controls-Recipe" to "narration-controls-v1-r1100-b150",
                    ),
                    onBody = { raw -> requests.add(BoundedJson(raw.decodeToString()).read()) },
                )
                else -> error("Unexpected ${uri.path}")
            }
        }
        val caps = api.discover()
        var decodedFrames = 0
        val ok = api.streamBlock(
            capabilities = caps,
            text = "Перевірка Ogg Opus з керуванням дикцією.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            networkCost = { NetworkCost.METERED },
            deviceHasOpusDecoder = { true },
            narrationControl = ReaderNarrationControl(rateMilli = 1100, breakMs = 150),
        ) { decodedFrames += it.size }
        assertTrue(ok)
        assertTrue(decodedFrames > 0)
        assertEquals("ogg_opus", requests.single()["audioFormat"])
        assertEquals(1, (requests.single()["narrationControlsVersion"] as BigDecimal).intValueExact())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()

    private fun buildSilentWav(sampleRate: Int, dataBytes: Int): ByteArray {
        val out = ByteArray(44 + dataBytes)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        return out
    }

    private fun buildMinimalValidOggOpus(inputRate: Int, preSkip: Int, granulePos: Long): ByteArray {
        val out = ByteArrayOutputStream()
        fun writePage(headerType: Int, granule: Long, seq: Int, packet: ByteArray) {
            val header = ByteBuffer.allocate(27 + 1).order(ByteOrder.LITTLE_ENDIAN)
            header.put("OggS".toByteArray(Charsets.US_ASCII))
            header.put(0)
            header.put(headerType.toByte())
            header.putLong(granule)
            header.putInt(1)
            header.putInt(seq)
            header.putInt(0)
            header.put(1)
            header.put(packet.size.toByte())
            val page = ByteArray(header.capacity() + packet.size)
            System.arraycopy(header.array(), 0, page, 0, header.capacity())
            System.arraycopy(packet, 0, page, header.capacity(), packet.size)
            out.write(page)
        }
        val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1)
            put(1)
            putShort(preSkip.toShort())
            putInt(inputRate)
            putShort(0)
            put(0)
        }.array()
        val opusTags = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray(Charsets.US_ASCII))
            putInt(0)
            putInt(0)
        }.array()
        writePage(0x02, 0L, 0, opusHead)
        writePage(0x00, 0L, 1, opusTags)
        writePage(0x04, granulePos, 2, byteArrayOf(0x08, 0x01, 0x02))
        return out.toByteArray()
    }

    private class Reply(
        private val status: Int,
        private val payload: ByteArray,
        private val contentType: String = "application/json",
        private val headers: Map<String, String> = emptyMap(),
        private val onBody: ((ByteArray) -> Unit)? = null,
        private val dynamicHeaders: ((ByteArray) -> Map<String, String>)? = null,
        private val dynamicBody: ((String, ByteArray) -> Pair<Int, ByteArray>)? = null,
    ) : HttpsURLConnection(URI("https://controls.example.test").toURL()) {
        constructor(status: Int, text: String) : this(status, text.toByteArray(Charsets.UTF_8))

        private val out = ByteArrayOutputStream()
        private var resolvedStatus = status
        private var resolvedBody = payload
        private var resolvedHeaders = headers
        private var finalized = false

        private fun ensureFinalized() {
            if (finalized) return
            finalized = true
            val sent = out.toByteArray()
            if (doOutput) onBody?.invoke(sent)
            dynamicHeaders?.let { resolvedHeaders = it(sent) }
            dynamicBody?.let {
                val (st, bytes) = it(requestMethod, sent)
                resolvedStatus = st
                resolvedBody = bytes
            }
        }

        override fun getOutputStream() = out
        override fun getResponseCode(): Int {
            ensureFinalized()
            return resolvedStatus
        }

        override fun getInputStream() = ByteArrayInputStream(resolvedBody).also { ensureFinalized() }
        override fun getErrorStream() = ByteArrayInputStream(resolvedBody).also { ensureFinalized() }
        override fun getContentLengthLong(): Long {
            ensureFinalized()
            return resolvedHeaders["Content-Length"]?.toLongOrNull() ?: resolvedBody.size.toLong()
        }

        override fun getHeaderField(name: String?): String? {
            ensureFinalized()
            if (name.equals("Content-Type", ignoreCase = true)) return contentType
            return resolvedHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }

        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
