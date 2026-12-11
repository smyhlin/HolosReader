package com.holos.reader.remote

import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UserStressOverrides
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderApiV1Test {
    private val origin = ReaderOrigin.parse("https://Reader.example.test:443/")
    private val live = """{"voice":"holos-uk","recipe":"holos-fp32-speaker84-r1","backend":"cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]}"""

    @Test
    fun onlyRootHttpsOriginsAreAcceptedAndDefaultPortIsCanonical() {
        assertEquals("https://reader.example.test", origin.address)
        assertEquals("https://reader.example.test:9443", ReaderOrigin.parse("https://reader.example.test:9443").address)
        assertEquals("https://[::1]:9443", ReaderOrigin.parse("https://[::1]:9443/").address)
        for (invalid in listOf(
            "http://reader.example.test", "https://token@reader.example.test", "https://reader.example.test/v1",
            "https://reader.example.test/?token=secret", "https://reader.example.test/#secret",
            "https://reader.example.test:0", "//reader.example.test",
        )) {
            assertThrows(IllegalArgumentException::class.java) { ReaderOrigin.parse(invalid) }
        }
    }

    @Test
    fun serverAddressShorthandPreservesTheExactHttpsOrigin() {
        for ((input, expected) in mapOf(
            "  Reader.example.test  " to "https://reader.example.test",
            "reader.example.test:9443" to "https://reader.example.test:9443",
            "reader:9443/" to "https://reader:9443",
            "192.0.2.12:8443" to "https://192.0.2.12:8443",
            "[2001:DB8::12]" to "https://[2001:db8::12]",
            "[2001:db8::12]:8443" to "https://[2001:db8::12]:8443",
            "HTTPS://Reader.example.test:443/" to "https://reader.example.test",
        )) {
            assertEquals(input, expected, ReaderOrigin.parseUserAddress(input).address)
        }
        assertThrows(IllegalArgumentException::class.java) { ReaderOrigin.parse("reader.example.test:9443") }
    }

    @Test
    fun shorthandRejectsCleartextCredentialsAndNonOriginComponents() {
        for (invalid in listOf(
            "", "//reader.example.test", "http://reader.example.test:8443", "ftp://reader.example.test",
            "token@reader.example.test:443", "reader.example.test/path", "reader.example.test/?token=x",
            "reader.example.test/#fragment", "reader.example.test:", "reader.example.test:65536",
            "https://reader.example.test:/", "2001:db8::12", "[2001:db8::12]:0",
        )) {
            assertThrows(invalid, IllegalArgumentException::class.java) { ReaderOrigin.parseUserAddress(invalid) }
        }
    }

    @Test
    fun discoverySendsExactlyOneTextFreeGetToConfiguredOrigin() {
        val fixture = Reply(200, capabilities())
        val result = ReaderApiV1(origin, "fixture-token") { uri ->
            assertEquals(URI("https://reader.example.test/v1/capabilities"), uri)
            fixture
        }.discover()
        assertEquals("GET", fixture.requestMethod)
        assertFalse(fixture.doOutput)
        assertFalse(fixture.instanceFollowRedirects)
        assertEquals("Bearer fixture-token", fixture.getRequestProperty("Authorization"))
        assertEquals("application/json", fixture.getRequestProperty("Accept"))
        assertEquals("holos-uk", result.live.voice)
        assertEquals(24_000, result.live.sampleRate)
        assertTrue(result.live.acceptsPreparedText)
        assertNull(result.offline)
        assertTrue(fixture.closed)
    }

    @Test
    fun rejectsCrossOriginAndSameOriginRedirectsWithoutSendingAnotherRequest() {
        for (destination in listOf("https://other.test", "https://reader.example.test/another", "http://reader.example.test")) {
            var attempts = 0
            val reply = Reply(307, "", location = destination)
            val error = assertThrows(ReaderApiException::class.java) {
                ReaderApiV1(origin, "fixture-token") {
                    attempts++
                    reply
                }.discover()
            }
            assertEquals(ReaderApiProblem.REDIRECT, error.problem)
            assertEquals(1, attempts)
            assertTrue(reply.closed)
        }
    }

    @Test
    fun syncStorageFullRequiresBoundedJsonOnEventPush() {
        val full = """{"error":"sync_storage_full"}"""
        val reply = Reply(507, full)
        val api = ReaderApiV1(origin, "fixture-token") { uri ->
            assertEquals("/v1/sync/events", uri.path)
            reply
        }
        val blocked = assertThrows(ReaderApiException::class.java) { api.pushSyncEvents("{}") { true } }
        assertEquals("POST", reply.requestMethod)
        assertEquals(ReaderApiProblem.SYNC_STORAGE_FULL, blocked.problem)
        assertEquals(507, blocked.httpStatus)
        assertEquals("sync_storage_full", blocked.errorCode)

        for (unrelated in listOf(
            Reply(507, """{"error":"other_capacity"}"""),
            Reply(507, full, mime = "text/plain"),
            Reply(507, full.dropLast(1)),
            Reply(507, full + " ".repeat(65_536)),
        )) {
            val failure = assertThrows(ReaderApiException::class.java) {
                ReaderApiV1(origin, "fixture-token") { unrelated }.pushSyncEvents("{}") { true }
            }
            assertEquals(ReaderApiProblem.SERVER, failure.problem)
            assertEquals(507, failure.httpStatus)
        }
        val unauthenticated = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { Reply(507, full) }.pushSyncEvents("{}") { true }
        }
        assertEquals(ReaderApiProblem.SERVER, unauthenticated.problem)
        assertEquals(507, unauthenticated.httpStatus)

        val readReply = Reply(507, full)
        val readFailure = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, "fixture-token") { readReply }.pullSyncEvents(0) { true }
        }
        assertEquals("GET", readReply.requestMethod)
        assertEquals(ReaderApiProblem.SERVER, readFailure.problem)
        assertEquals(507, readFailure.httpStatus)
    }

    @Test
    fun syncPushStillDistinguishesBusyAndNetworkFailures() {
        val busy = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, "fixture-token") { Reply(503, """{"error":"sync_storage_full"}""") }
                .pushSyncEvents("{}") { true }
        }
        assertEquals(ReaderApiProblem.BUSY, busy.problem)
        assertEquals(503, busy.httpStatus)

        val network = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, "fixture-token") { throw IOException("connection lost") }.pushSyncEvents("{}") { true }
        }
        assertEquals(ReaderApiProblem.NETWORK, network.problem)
        assertEquals(0, network.httpStatus)
    }

    @Test
    fun distinguishesTrustAuthenticationAndProtocolFailures() {
        val invalidCert = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { throw SSLHandshakeException("fixture") }.discover()
        }
        assertEquals(ReaderApiProblem.TLS, invalidCert.problem)
        val auth = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { Reply(401, "") }.discover()
        }
        assertEquals(ReaderApiProblem.AUTHENTICATION, auth.problem)
        for (response in listOf(
            Reply(404, ""), Reply(200, capabilities(version = 2)),
            Reply(200, capabilities(), mime = "text/html"), Reply(200, " ".repeat(65_537)),
            Reply(200, capabilities().replace("pcm_s16le", "float")),
            Reply(200, capabilities().replace("\"apiVersion\":1", "\"apiVersion\":1,\"apiVersion\":1")),
        )) {
            val wrong = assertThrows(ReaderApiException::class.java) { ReaderApiV1(origin, null) { response }.discover() }
            assertEquals(ReaderApiProblem.INCOMPATIBLE, wrong.problem)
            assertTrue(response.closed)
        }
        assertThrows(IllegalArgumentException::class.java) { ReaderApiV1(origin, "token\r\ninjected") }
    }

    @Test
    fun acceptsFullCatalogMixedCapabilitiesOver128KiBAndRejectsOverLimit() {
        val voiceIds = (listOf("holos-uk", "holos-uk-haska") +
            (1..25).map { "holos-uk-speaker$it" } +
            (1..5).map { "supertonic-3-f$it" } +
            (1..5).map { "supertonic-3-m$it" })
        fun voiceEntry(id: String, sampleRate: Int, suffix: String): String {
            val model = if (id.startsWith("supertonic-")) "supertonic-3" else "holos-tts"
            val gran = if (id.startsWith("supertonic-")) "block" else "sentence"
            return """{"voice":"$id","model":"$model","recipe":"$id-$suffix","backend":"ort-cpu","sampleRate":$sampleRate,"channels":1,"format":"pcm_s16le","textModes":["reader-prepared-v1"],"audioFormats":["pcm_s16le","ogg_opus"],"opusProfile":{"codec":"opus","container":"ogg","bitrateBps":32000,"channels":1,"frameDurationMs":20,"inputSampleRate":$sampleRate,"outputSampleRate":48000},"timing":{"version":1,"granularity":"$gran","coordinateSpace":"decoded_presentation_frames","textUnits":"utf16_original","wireFormat":"framed-v1"},"narrationControls":{"version":1,"optIn":true,"source":"explicit_authored","representation":"structured_json","precedence":"explicit_over_automatic","distinctFromAutomaticEmotion":true,"recipe":"narration-controls-v1","operation":"live","supported":["rate","breakMs"],"bounds":{"rate":{"min":0.5,"max":2.0,"effectiveSpeedMin":0.5,"effectiveSpeedMax":2.5,"mode":"relative_multiplier"},"breakMs":{"min":0,"max":2000,"position":"after"}}}}"""
        }
        val prepLive = voiceIds.joinToString(",") { v ->
            voiceEntry(v, if (v.startsWith("supertonic-")) 44100 else 24000, "prep-live")
        }
        val prepOff = voiceIds.joinToString(",") { v ->
            voiceEntry(v, if (v.startsWith("supertonic-")) 44100 else 24000, "prep-off")
        }
        val mixedLive = voiceIds.joinToString(",") { v -> voiceEntry(v, 48000, "mixed-live") }
        val mixedOff = voiceIds.joinToString(",") { v -> voiceEntry(v, 48000, "mixed-off") }
        val flashLive = voiceIds.joinToString(",") { v -> voiceEntry(v, 48000, "flash-live") }
        val flashOff = voiceIds.joinToString(",") { v -> voiceEntry(v, 48000, "flash-off") }
        val fullBody = """{"apiVersion":1,"maxTextCodePoints":1000,"live":${voiceEntry("holos-uk", 24000, "prep-live")},"offline":{"voice":"holos-uk","model":"holos-tts","recipe":"holos-uk-prep-off","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["reader-prepared-v1"],"cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16},"preparedVoiceCatalog":{"version":1,"offlineRecipe":"prep-cat-r1","live":[$prepLive],"offline":[$prepOff]},"mixedVoiceCatalog":{"version":1,"offlineRecipe":"mixed-cat-r1","live":[$mixedLive],"offline":[$mixedOff]},"mixedFlashVoiceCatalog":{"version":1,"offlineRecipe":"flash-cat-r1","live":[$flashLive],"offline":[$flashOff]}}"""
        assertTrue("Expected realistic full-catalog payload > 128 KiB, got ${fullBody.length}", fullBody.length > 128 * 1024)
        val caps = ReaderApiV1(origin, "fixture-token") { Reply(200, fullBody) }.discover()
        assertEquals(37, caps.adaptive?.live?.size)
        assertEquals(37, caps.mixedVoices?.live?.size)
        assertEquals(37, caps.mixedFlashVoices?.live?.size)

        val oversized = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, "fixture-token") {
                Reply(200, " ".repeat(ReaderApiV1.MAX_CAPABILITIES_BYTES + 1))
            }.discover()
        }
        assertEquals(ReaderApiProblem.INCOMPATIBLE, oversized.problem)
    }

    @Test
    fun offlineCapabilitiesRetainSeparateRecipeAndExactLimits() {
        val offline = live.dropLast(1).replace("holos-fp32-speaker84-r1", "offline-recipe") +
            ""","cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16}"""
        val result = ReaderApiV1(origin, "fixture-token") { Reply(200, capabilities(offline = offline)) }.discover()
        assertEquals("offline-recipe", result.offline?.voice?.recipe)
        assertEquals(16, result.offline?.maxSegmentsPerBlock)
        assertEquals(2, result.offline?.cacheVersion)
        assertEquals(260, result.offline?.pauseMs)
    }

    @Test fun flashRequiresMatchedPlayAndSaveCatalogsAndExactResponseMetadata() {
        val offline = live.dropLast(1) +
            ""","cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16}"""
        val plus = live.dropLast(1).replace("24000", "48000").replace("holos-fp32-speaker84-r1", "flash-live") +
            ""","model":"holos","addons":["flashsr"]}"""
        val opusProfile = ""","audioFormats":["pcm_s16le","ogg_opus"],"opusProfile":{"codec":"opus","container":"ogg","channels":1,"inputSampleRate":48000,"outputSampleRate":48000,"bitrateBps":32000,"frameDurationMs":20,"timeline":"presentation_frames_after_preskip_excluding_end_padding"}"""
        val save = plus.replace("flash-live", "flash-offline")
        fun body(offlineAddons: String) = capabilities(offline = offline).dropLast(1) +
            ""","audioAddons":{"version":1,"live":[${plus.dropLast(1)}$opusProfile}],"offline":$offlineAddons}}"""
        val caps = ReaderApiV1(origin, null) { Reply(200, body("[$save]")) }.discover()
        val flash = checkNotNull(caps.flashSr)
        assertEquals("flash-offline", flash.offlineRecipe)
        assertEquals(flash, ReaderFlashSrProfile.decode(flash.encode()))
        val descriptor = checkNotNull(ReaderFlashSrProfile.decode(flash.encode())).liveDescriptor(caps)
        assertTrue(descriptor.supportsOggOpus)
        assertEquals(48000, descriptor.opusProfile?.inputSampleRate)
        // R388: Live-only FlashSR (empty offline array) is accepted for Play and rejected for offline Save.
        val liveOnlyCaps = ReaderApiV1(origin, null) { Reply(200, body("[]")) }.discover()
        val liveOnlyFlash = checkNotNull(liveOnlyCaps.flashSr)
        assertFalse(liveOnlyFlash.supportsOffline)
        liveOnlyFlash.verify(liveOnlyCaps, offline = false)
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            liveOnlyFlash.verify(liveOnlyCaps, offline = true)
        }.problem)
        val reply = Reply(200, "", mime = "audio/pcm", pcm = byteArrayOf(1, 2), recipe = "flash-live",
            textMode = READER_PREPARED_TEXT_MODE, voice = flash.voice, pcmRate = 48000, addons = "flashsr")
        assertTrue(ReaderApiV1(origin, null) { reply }.streamBlock(caps, "Було 12.", 1f, ReaderRequestCancellation(),
            { it }, { true }, { true }, flashSr = flash, liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY) {})
        val body = reply.sent.toString("UTF-8")
        assertTrue(body.contains(""""audioAddonVersion":1,"audioAddons":["flashsr"],"recipe":"flash-live""""))
        assertFalse(body.contains("Було 12."))
        val missing = Reply(200, "", mime = "audio/pcm", pcm = byteArrayOf(1, 2), recipe = "flash-live",
            textMode = READER_PREPARED_TEXT_MODE, voice = flash.voice, pcmRate = 48000)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { missing }.streamBlock(caps, "Текст.", 1f, ReaderRequestCancellation(),
                { it }, { true }, { true }, flashSr = flash, liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY) { error("Unexpected fallback") }
        }.problem)
    }

    @Test fun codecStartupFailureRetriesPcmOnlyWhenDataSaverAllowsIt() {
        val headPage = ByteArray(47)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(headPage)
        headPage[5] = 2
        headPage[26] = 1
        headPage[27] = 19
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(headPage, 28)
        headPage[36] = 1
        headPage[37] = 1
        val caps = ReaderCapabilities(2000, ReaderVoice("voice", "recipe", "cpu", 24000, true,
            supportsOggOpus = true), null)
        for (error in listOf(IllegalStateException("codec unavailable"), IllegalArgumentException("codec configuration"))) {
            for (metered in listOf(false, true)) {
                val opus = Reply(200, "", "audio/ogg; codecs=opus", pcm = headPage, recipe = "recipe",
                    textMode = READER_PREPARED_TEXT_MODE, audioFormat = "ogg_opus")
                val pcm = pcmReply(byteArrayOf(1, 2))
                val requests = mutableListOf<Reply>()
                var creations = 0
                val api = ReaderApiV1(origin, null, createOpusDecoder = { creations++; throw error }) {
                    val response = when (requests.size) { 0 -> opus; 1 -> pcm; else -> error("Unexpected retry") }
                    response.also { requests.add(it) }
                }
                val output = mutableListOf<Float>()
                fun play() = api.streamBlock(caps, "Тестове речення.", 1f, ReaderRequestCancellation(),
                    { it }, { true }, { true }, liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                    isMeteredNetwork = { metered }, deviceHasOpusDecoder = { true }) { output.addAll(it.toList()) }
                if (metered) {
                    assertEquals(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED,
                        assertThrows(ReaderApiException::class.java) { play() }.problem)
                    assertEquals(listOf(opus), requests)
                    assertTrue(output.isEmpty())
                } else {
                    assertTrue(play())
                    assertEquals(listOf(opus, pcm), requests)
                    assertEquals(listOf(513f / 32768f), output)
                    assertFalse(pcm.sent.toString("UTF-8").contains("audioFormat"))
                }
                assertEquals(1, creations)
                assertTrue(opus.sent.toString("UTF-8").contains(""""audioFormat":"ogg_opus""""))
                assertTrue(requests.all { it.closed })
            }
        }
    }

    @Test fun jointFlashLiveRequiresVersionedVoiceRecipeAnd48kFromBothDirectories() {
        val offline = live.dropLast(1) +
            ""","cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16}"""
        val dry = live.dropLast(1).replace("holos-fp32-speaker84-r1", "dry-live") + ""","model":"holos"}"""
        val wet = dry.replace("24000", "48000").replace("dry-live", "wet-live")
        val dryAlt = dry.replace("holos-uk", "alt").replace("dry-live", "alt-dry")
        val wetAlt = wet.replace("holos-uk", "alt").replace("wet-live", "alt-wet")
        fun response(combined: String) = capabilities(offline = offline).dropLast(1) +
            ""","adaptiveVoices":{"version":1,"live":[$dry,$dryAlt],"offline":[$dry,$dryAlt],"offlineRecipe":"dry-save","audioAddons":$combined}}"""
        val profile = """{"addons":["flashsr"],"live":[$wet,$wetAlt],"offline":[$wet,$wetAlt],"offlineRecipe":"wet-save"}"""
        val caps = ReaderApiV1(origin, null) { Reply(200, response("[$profile]")) }.discover()
        val combo = ReaderFlashSrProfile.fromCombined(checkNotNull(caps.adaptiveFlashSr?.choices()?.plan(List(3) { "alt" })))
        assertNull(caps.flashSr)
        val pcm = Reply(200, "", mime = "audio/pcm", pcm = byteArrayOf(1, 2), recipe = "alt-wet",
            textMode = READER_PREPARED_TEXT_MODE, voice = "alt", pcmRate = 48000, addons = "flashsr")
        assertTrue(ReaderApiV1(origin, null) { pcm }.streamBlock(caps, "Було 12.", 1f, ReaderRequestCancellation(),
            { it }, { true }, { true }, flashSr = combo) {})
        val wire = pcm.sent.toString("UTF-8")
        assertTrue(wire.contains(""""adaptiveVoiceVersion":1,"audioAddonVersion":1,"audioAddons":["flashsr"],"recipe":"alt-wet""""))
        assertTrue(wire.contains(""""voice":"alt""""))
        assertFalse(wire.contains("Було 12."))
        for ((rate, voice, addons) in listOf(Triple(24000, "alt", "flashsr"), Triple(48000, "holos-uk", "flashsr"),
            Triple(48000, "alt", ""))) {
            val wrong = Reply(200, "", mime = "audio/pcm", pcm = byteArrayOf(1, 2), recipe = "alt-wet",
                textMode = READER_PREPARED_TEXT_MODE, voice = voice, pcmRate = rate, addons = addons)
            assertEquals(ReaderApiProblem.INCOMPATIBLE, assertThrows(ReaderApiException::class.java) {
                ReaderApiV1(origin, null) { wrong }.streamBlock(caps, "Тест.", 1f, ReaderRequestCancellation(),
                    { it }, { true }, { true }, flashSr = combo) { error("Unexpected PCM") }
            }.problem)
        }
        for (invalid in listOf("[$profile,$profile]", "[${profile.replace("48000", "24000")}]")) {
            val noJoint = ReaderApiV1(origin, null) { Reply(200, response(invalid)) }.discover()
            assertNotNull(noJoint.adaptive)
            assertNull(noJoint.adaptiveFlashSr)
            assertThrows(ReaderApiException::class.java) {
                ReaderApiV1(origin, null) { error("Unexpected request with unverified combination") }.streamBlock(
                    noJoint, "Тест.", 1f, ReaderRequestCancellation(), { it }, { true }, { true }, flashSr = combo) {}
            }
        }
    }

    @Test
    fun adaptiveSingleAlternateUsesExplicitVoiceAndRecipeAndNeverFallsBackOnBadEcho() {
        val base = ReaderVoice("holos-uk", "base-r1", "ort-cpu", 24000, true)
        val alt = ReaderVoice("alt", "alt-r1", "ort-cpu", 24000, true)
        val voices = listOf(base, alt).associateBy(ReaderVoice::voice)
        val catalog = ReaderAdaptiveCatalog(voices, voices, "offline-r1")
        val caps = ReaderCapabilities(2000, base, null, catalog)
        val plan = checkNotNull(catalog.choices()?.plan(List(3) { "alt" }))
        val response = Reply(200, "", mime = "audio/pcm", pcm = byteArrayOf(1, 2), recipe = alt.recipe,
            textMode = READER_PREPARED_TEXT_MODE, voice = alt.voice)
        var requests = 0
        val client = ReaderApiV1(origin, null) { requests++; response }
        assertTrue(client.streamBlock(caps, "Оповідач 12.", 1f, ReaderRequestCancellation(),
            { it }, { true }, { true }, plan) {})
        val wire = response.sent.toString("UTF-8")
        assertTrue(wire.contains("\"voice\":\"alt\""))
        assertTrue(wire.contains("\"recipe\":\"alt-r1\""))
        assertTrue(wire.contains("\"adaptiveVoiceVersion\":1"))
        assertFalse(wire.contains("Оповідач 12."))
        val mismatched = Reply(200, "", mime = "audio/pcm", pcm = byteArrayOf(1, 2), recipe = alt.recipe,
            textMode = READER_PREPARED_TEXT_MODE, voice = base.voice)
        assertEquals(ReaderApiProblem.INCOMPATIBLE, assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { mismatched }.streamBlock(caps, "Текст.", 1f, ReaderRequestCancellation(),
                { it }, { true }, { true }, plan) { error("No mismatched PCM") }
        }.problem)
        assertEquals(ReaderApiProblem.ADAPTIVE_UNAVAILABLE, assertThrows(ReaderApiException::class.java) {
            client.streamBlock(caps.copy(adaptive = null), "Текст.", 1f, ReaderRequestCancellation(),
                { it }, { true }, { true }, plan) { error("No legacy fallback") }
        }.problem)
        assertEquals(1, requests)
    }

    @Test
    fun postsOnlyWithConsentAndKeepsPcmOrderAcrossOddReadBoundaries() {
        val reply = pcmReply(byteArrayOf(0, -128, 0, 0, -1, 127))
        val voice = ReaderVoice("fixture", "recipe", "cpu", 24_000, acceptsPreparedText = true)
        val caps = ReaderCapabilities(2000, voice, null)
        var calls = 0
        val api = ReaderApiV1(origin, "fixture-token") { url ->
            assertEquals("/v1/synthesize", url.path)
            calls++
            reply
        }
        val samples = mutableListOf<Float>()
        assertThrows(IllegalStateException::class.java) {
            api.streamBlock(caps, "Тест.", 1f, ReaderRequestCancellation(), { it }, { true }, { false }) { error("Unexpected PCM") }
        }
        assertEquals(0, calls)
        api.streamBlock(caps, "Рядок \"цитата\".", 1.25f, ReaderRequestCancellation(), { it }, { true }, { true }) { samples.addAll(it.toList()) }
        assertEquals("POST", reply.requestMethod)
        assertFalse(reply.instanceFollowRedirects)
        assertEquals(listOf(-1f, 0f, 32767 / 32768f), samples)
        assertEquals("""{"text":"Рядок цитата.","voice":"fixture","speed":1.25,"textMode":"$READER_PREPARED_TEXT_MODE"}""", reply.sent.toString("UTF-8"))
    }

    @Test
    fun liveBlockSendsUkrainianNumbersDatesRanksAndLocalStress() {
        val reply = pcmReply(byteArrayOf(1, 2))
        val caps = ReaderCapabilities(2000, ReaderVoice("holos-uk", "recipe", "cpu", 24_000, true), null)
        val overrides = UserStressOverrides().apply { loadFromText("замок=Замо+к") }
        val stressifier = UkrainianStressifier(null, overrides)
        val api = ReaderApiV1(origin, null) { reply }
        var samples = 0
        assertTrue(api.streamBlock(
            caps, "ранг IV, ранг FF. 11% — 21:00. 22.08.2025. За+мок.", 1f,
            ReaderRequestCancellation(), stressifier::stressify, { true }, { true },
        ) { samples += it.size })
        assertEquals(1, samples)
        val normalized = "ранг чотири, ранг е́ф е́ф. одинадцять відсотків: двадцять одна година. " +
            "двадцять другого серпня дві тисячі двадцять п'ятого року. За́мок."
        val expected = stressifier.stressify(normalized)
        assertTrue(expected.contains("Замо́к."))
        assertEquals(
            """{"text":${readerJsonQuote(expected)},"voice":"holos-uk","speed":1.0,"textMode":"$READER_PREPARED_TEXT_MODE"}""",
            reply.sent.toString("UTF-8"),
        )
    }

    @Test
    fun liveBlockSplitsAfterNormalizationAndStopsBeforeNextRequest() {
        val caps = ReaderCapabilities(32, ReaderVoice("holos-uk", "recipe", "cpu", 24_000, true), null)
        val replies = mutableListOf<Reply>()
        val api = ReaderApiV1(origin, null) { pcmReply(byteArrayOf(1, 2)).also(replies::add) }
        assertFalse(api.streamBlock(
            caps, "22.08.2025. Наступне речення.", 1f, ReaderRequestCancellation(), { it },
            { replies.isEmpty() }, { true },
        ) {})
        assertEquals(1, replies.size)
        assertTrue(replies.single().sent.toString("UTF-8").contains("двадцять другого серпня"))
        assertTrue(api.streamBlock(caps, "* * *", 1f, ReaderRequestCancellation(), { it }, { true }, { true }) {})
        assertEquals(1, replies.size)
    }

    @Test
    fun neverPostsOnMissingPreparedCapabilityOrFailedPreparation() {
        val voice = ReaderVoice("holos-uk", "recipe", "cpu", 24_000, true)
        val api = ReaderApiV1(origin, null) { throw AssertionError("No connection expected") }
        fun invoke(mode: Boolean, stressify: (String) -> String) =
            assertThrows(ReaderApiException::class.java) {
                api.streamBlock(
                    ReaderCapabilities(2000, voice.copy(acceptsPreparedText = mode), null),
                    "Ранг A.", 1f, ReaderRequestCancellation(), stressify, { true }, { true },
                ) {}
            }
        assertEquals(ReaderApiProblem.PREPARED_UNAVAILABLE, invoke(false) {
            throw AssertionError("Do not prepare unsupported input")
        }.problem)
        assertEquals(ReaderApiProblem.PREPARATION_FAILED, invoke(true) { error("Dictionary failure") }.problem)
        assertEquals(ReaderApiProblem.PREPARATION_FAILED, invoke(true) { "Лишилася цифра ٢." }.problem)
    }

    @Test
    fun liveReplyWithoutPreparedEchoDeliversNoAudioAndDoesNotRetry() {
        val caps = ReaderCapabilities(2000, ReaderVoice("holos-uk", "recipe", "cpu", 24_000, true), null)
        var requests = 0
        val api = ReaderApiV1(origin, null) { requests++; pcmReply(byteArrayOf(1, 2), textMode = null) }
        val error = assertThrows(ReaderApiException::class.java) {
            api.streamBlock(caps, "Тест.", 1f, ReaderRequestCancellation(), { it }, { true }, { true }) {
                throw AssertionError("No playback before verifying the mode")
            }
        }
        assertEquals(ReaderApiProblem.PREPARED_UNAVAILABLE, error.problem)
        assertEquals(1, requests)
    }

    @Test
    fun truncatedOrIncompatiblePcmCannotCompleteAndCancelledStreamsStopDelivering() {
        val caps = ReaderCapabilities(2000, ReaderVoice("fixture", "recipe", "cpu", 24_000, acceptsPreparedText = true), null)
        val truncated = pcmReply(byteArrayOf(1, 2, 3))
        val incompatible = pcmReply(byteArrayOf(1, 2), recipe = "different")
        for (reply in listOf(truncated, incompatible)) {
            val error = assertThrows(ReaderApiException::class.java) {
                ReaderApiV1(origin, null) { reply }.streamBlock(caps, "Абзац.", 1f, ReaderRequestCancellation(), { it }, { true }, { true }) {}
            }
            assertEquals(ReaderApiProblem.INCOMPATIBLE, error.problem)
        }
        var cancel = false
        var chunks = 0
        assertThrows(InterruptedIOException::class.java) {
            ReaderApiV1(origin, null) { pcmReply(byteArrayOf(1, 2, 3, 4, 5, 6)) }.streamBlock(
                caps, "Абзац.", 1f, ReaderRequestCancellation { cancel }, { it }, { true }, { true },
            ) {
                chunks++
                cancel = true
            }
        }
        assertEquals(1, chunks)
    }

    private fun pcmReply(pcm: ByteArray, recipe: String = "recipe", textMode: String? = READER_PREPARED_TEXT_MODE) = Reply(
        200, "", mime = "audio/pcm", pcm = pcm, recipe = recipe, textMode = textMode,
    )

    @Test
    fun privateVoiceUploadUsesSeparateConsentExactBytesAndSameOrigin() {
        val id = "holos-private-" + "4".repeat(32)
        val key = "5".repeat(32)
        val fixture = Reply(200, """{"id":"$id","model":"holos-tts"}""")
        val sample = ByteArray(36_000) { (it % 127).toByte() }
        val cap = ReaderVoiceEnrollment(50_000, 1, 15, 8_000, 96_000)
        var connections = 0
        val api = ReaderApiV1(origin, "fixture-token") { uri ->
            connections++
            assertEquals(URI("https://reader.example.test/v1/voice-enrollments/$key"), uri)
            fixture
        }
        val progress = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) {
            api.enrollVoice(key, sample, cap, ReaderRequestCancellation(), { false }) { _, _ -> }
        }
        assertEquals(0, connections)
        val returned = api.enrollVoice(key, sample, cap, ReaderRequestCancellation(), { true }) { done, total ->
            assertEquals(sample.size, total)
            progress += done
        }
        assertEquals(id, returned)
        assertEquals(listOf(16_384, 32_768, sample.size), progress)
        assertEquals("PUT", fixture.requestMethod)
        assertEquals("audio/wav", fixture.getRequestProperty("Content-Type"))
        assertEquals("Bearer fixture-token", fixture.getRequestProperty("Authorization"))
        assertTrue(sample.contentEquals(fixture.sent.toByteArray()))
    }

    @Test
    fun voiceEnrollmentAcceptsSingleAndMultiOwnerScopesAndRejectsInvalidScope() {
        val offline = """{"voice":"holos-uk","recipe":"holos-fp32-speaker84-r4","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"],"cacheVersion":2,"pauseMs":260,"maxRequestBytes":1048576,"maxChapters":32,"maxBlocksPerChapter":256,"maxSegmentsPerBlock":8}"""
        val adaptive = """"adaptiveVoices":{"version":1,"live":[{"model":"holos-tts","voice":"holos-uk","recipe":"holos-fp32-speaker84-r4","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]}],"offline":[{"model":"holos-tts","voice":"holos-uk","recipe":"holos-fp32-speaker84-r4","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]}],"offlineRecipe":"holos-adaptive-r4"}"""
        fun capWithEnrollment(extraScope: String): String =
            capabilities(offline = offline).dropLast(1) + """,""" + adaptive + ""","voiceEnrollment":{"version":1,$extraScope,"mediaType":"audio/wav","encoding":"pcm_s16le","channels":1,"maxBytes":16777216,"minSeconds":2,"maxSeconds":20,"minSampleRate":16000,"maxSampleRate":48000,"operations":["enroll","list","delete"]}}"""

        val single = ReaderApiV1(origin, "fixture-token") {
            Reply(200, capWithEnrollment(""""ownerScope":"deployment-owner-v1""""))
        }.discover()
        assertEquals(ReaderVoiceEnrollment(16_777_216, 2, 20, 16_000, 48_000), single.voiceEnrollment)

        val multi = ReaderApiV1(origin, "fixture-token") {
            Reply(200, capWithEnrollment(""""ownerScope":"multi-owner-v1","ownerId":"alice""""))
        }.discover()
        assertEquals(ReaderVoiceEnrollment(16_777_216, 2, 20, 16_000, 48_000), multi.voiceEnrollment)

        val missingOwnerId = ReaderApiV1(origin, "fixture-token") {
            Reply(200, capWithEnrollment(""""ownerScope":"multi-owner-v1""""))
        }.discover()
        assertNull(missingOwnerId.voiceEnrollment)

        val unknownScope = ReaderApiV1(origin, "fixture-token") {
            Reply(200, capWithEnrollment(""""ownerScope":"unknown-scope-v2""""))
        }.discover()
        assertNull(unknownScope.voiceEnrollment)
    }

    @Test
    fun newClientAcceptsMinimalLegacyV1CapabilitiesAndIgnoresUnknownFutureFields() {
        val legacyBody = """{"apiVersion":1,"maxTextCodePoints":1200,"live":{"voice":"holos-uk","recipe":"holos-v1","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]},"offline":null,"opds":{"version":1},"search":{"version":1},"futureCapability":{"enabled":true}}"""
        val caps = ReaderApiV1(origin, "fixture-token") { Reply(200, legacyBody) }.discover()
        assertEquals(1200, caps.maxTextCodePoints)
        assertEquals("holos-uk", caps.live.voice)
        assertFalse(caps.live.supportsOggOpus)
        assertNull(caps.live.narrationControls)
        assertNull(caps.offline)
        assertNull(caps.sync)
        assertNull(caps.voiceEnrollment)
    }
    private fun capabilities(version: Int = 1, offline: String = "null") =
        """{"apiVersion":$version,"maxTextCodePoints":2000,"live":$live,"offline":$offline}"""

    private class Reply(
        private val status: Int,
        private val body: String,
        private val mime: String = "application/json; charset=utf-8",
        private val location: String? = null,
        private val pcm: ByteArray? = null,
        private val recipe: String? = null,
        private val textMode: String? = null,
        private val voice: String? = null,
        private val pcmRate: Int = 24000,
        private val addons: String? = null,
        private val audioFormat: String = "pcm_s16le",
    ) : HttpsURLConnection(URI("https://reader.example.test").toURL()) {
        var closed = false
        override fun getResponseCode() = status
        val sent = ByteArrayOutputStream()
        override fun getOutputStream() = sent
        override fun getErrorStream() = if (status >= 400) ByteArrayInputStream(body.toByteArray()) else null
        override fun getInputStream() = object : ByteArrayInputStream(pcm ?: body.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, if (pcm == null) len else minOf(3, len))
        }
        override fun getHeaderField(name: String) = when (name) {
            "Content-Type" -> mime
            "Location" -> location
            "X-Holos-Audio-Format" -> audioFormat
            "X-Holos-Sample-Rate" -> pcmRate.toString()
            "X-Holos-Channels" -> "1"
            "X-Holos-Recipe" -> recipe
            "X-Holos-Text-Mode" -> textMode
            "X-Holos-Voice" -> voice
            "X-Holos-Audio-Addons" -> addons
            else -> null
        }
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
