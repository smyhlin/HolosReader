package com.holos.reader.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class LaneGAdaptiveVoicesTest {

    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")
    private val token = "test-bearer-token-123456"

    private class FakeConn(
        uri: URI,
        private val onExec: (String, String, ByteArray) -> Pair<Int, Pair<Map<String, String>, ByteArray>>,
    ) : HttpsURLConnection(URL(uri.toString())) {
        private val out = ByteArrayOutputStream()
        private var res: Pair<Int, Pair<Map<String, String>, ByteArray>>? = null
        private fun exec() = res ?: onExec(requestMethod ?: "GET", url.path, out.toByteArray()).also { res = it }
        override fun getOutputStream(): OutputStream = out
        override fun getResponseCode(): Int = exec().first
        override fun getContentType(): String? = exec().second.first["Content-Type"]
        override fun getContentLengthLong(): Long = exec().second.second.size.toLong()
        override fun getHeaderField(name: String?): String? =
            exec().second.first.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getInputStream(): InputStream = ByteArrayInputStream(exec().second.second)
        override fun getErrorStream(): InputStream? = ByteArrayInputStream(exec().second.second)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    private fun voiceJson(id: String, recipe: String, rate: Int = 24000, model: String = "holos", addons: String? = null): String {
        val addonPart = addons?.let { ""","addons":["$it"]""" } ?: ""
        return """{"voice":"$id","recipe":"$recipe","backend":"ort-cpu","sampleRate":$rate,"channels":1,"format":"pcm_s16le","model":"$model","textModes":["$READER_PREPARED_TEXT_MODE"]$addonPart}"""
    }

    @Test
    fun r346_acceptsCatalogBeyond48EntriesAndRejectsOverBudgetCatalog() {
        // 37 presets + 12 private voices = 49 entries
        val entries49 = (1..37).map { voiceJson("preset-$it", "r-preset-$it") } +
            (1..12).map { voiceJson("private-$it", "r-priv-$it") }
        val json49 = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": ${voiceJson("preset-1", "r-preset-1")},
              "offline": {
                "voice": "preset-1", "recipe": "r-preset-1", "backend": "ort-cpu",
                "sampleRate": 24000, "channels": 1, "format": "pcm_s16le",
                "cacheVersion": 2, "pauseMs": 260, "maxRequestBytes": 2097152,
                "maxChapters": 256, "maxBlocksPerChapter": 64, "maxSegmentsPerBlock": 16,
                "textModes": ["$READER_PREPARED_TEXT_MODE"]
              },
              "preparedVoiceCatalog": {
                "version": 1,
                "live": [${entries49.joinToString(",")}],
                "offline": [${entries49.joinToString(",")}],
                "offlineRecipe": "agg-49"
              }
            }
        """.trimIndent().toByteArray()

        val caps49 = ReaderApiV1(origin, token) { uri ->
            FakeConn(uri) { _, _, _ -> 200 to (mapOf("Content-Type" to "application/json") to json49) }
        }.discover()

        val choices49 = checkNotNull(caps49.adaptive?.choices())
        assertEquals(49, choices49.voices.size)
        assertTrue(choices49.voices.any { it.id == "private-12" })
        // Round-trip persistence preserves all 49 entries
        val decoded = checkNotNull(ReaderVerifiedVoiceCatalog.decode(choices49.encode()))
        assertEquals(49, decoded.voices.size)

        // Negative control: genuinely over-budget (> READER_MAX_CATALOG_VOICES = 128) is rejected
        val entries129 = (1..129).map { voiceJson("v-$it", "r-$it") }
        val json129 = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": ${voiceJson("v-1", "r-1")},
              "offline": null,
              "preparedVoiceCatalog": {
                "version": 1,
                "live": [${entries129.joinToString(",")}],
                "offline": []
              }
            }
        """.trimIndent().toByteArray()
        val caps129 = ReaderApiV1(origin, token) { uri ->
            FakeConn(uri) { _, _, _ -> 200 to (mapOf("Content-Type" to "application/json") to json129) }
        }.discover()
        assertNull(caps129.adaptive)
    }

    @Test
    fun r365_mixedFlashSrPreservesApprovalOnAggregateOnlyCatalogChange() {
        val voiceA = ReaderVoice("holos-a", "live-a-48", "ort-cpu", 48000, true)
        val voiceB = ReaderVoice("super-b", "live-b-48", "ort-cpu", 48000, true)
        val voiceC = ReaderVoice("holos-c", "live-c-48", "ort-cpu", 48000, true)

        val catA = ReaderAdaptiveCatalog(
            live = mapOf("holos-a" to voiceA, "super-b" to voiceB),
            offline = mapOf("holos-a" to voiceA.copy(recipe = "off-a-48"), "super-b" to voiceB.copy(recipe = "off-b-48")),
            offlineRecipe = "agg-v1",
        )
        val catB = ReaderAdaptiveCatalog(
            live = mapOf("holos-a" to voiceA, "super-b" to voiceB, "holos-c" to voiceC),
            offline = mapOf(
                "holos-a" to voiceA.copy(recipe = "off-a-48"),
                "super-b" to voiceB.copy(recipe = "off-b-48"),
                "holos-c" to voiceC.copy(recipe = "off-c-48"),
            ),
            offlineRecipe = "agg-v2",
        )
        val catChangedSelected = catB.copy(
            offline = catB.offline + ("holos-a" to voiceA.copy(recipe = "off-a-48-CHANGED")),
        )

        val approved = ReaderFlashSrProfile.fromCombined(checkNotNull(catA.choices()?.plan(listOf("holos-a", "super-b", "holos-a"))))
        val refreshed = ReaderFlashSrProfile.fromCombined(checkNotNull(catB.choices()?.plan(listOf("holos-a", "super-b", "holos-a"))))
        val changedSelected = ReaderFlashSrProfile.fromCombined(
            checkNotNull(catChangedSelected.choices()?.plan(listOf("holos-a", "super-b", "holos-a"))),
        )

        assertTrue(refreshed.sameEffectiveSelection(approved))
        assertEquals("agg-v2", refreshed.offlineRecipe)
        assertFalse(changedSelected.sameEffectiveSelection(approved))
    }

    @Test
    fun r388_enablesLiveOnlyFlashSrPlayWhenServerOfflineSaveDisabled() {
        val json = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": ${voiceJson("holos-a", "dry-live-a", 24000)},
              "offline": null,
              "audioAddons": {
                "version": 1,
                "live": [${voiceJson("holos-a", "flash-live-a", 48000, addons = "flashsr")}],
                "offline": []
              }
            }
        """.trimIndent().toByteArray()

        val caps = ReaderApiV1(origin, token) { uri ->
            FakeConn(uri) { _, _, _ -> 200 to (mapOf("Content-Type" to "application/json") to json) }
        }.discover()

        val flash = checkNotNull(caps.flashSr)
        assertEquals("holos-a", flash.voice)
        assertEquals("flash-live-a", flash.liveRecipe)
        assertFalse(flash.supportsOffline)
        assertNotNull(caps.flashSrLiveVoice)
        assertNull(caps.flashSrOfflineVoice)

        // Live verification succeeds
        flash.verify(caps, offline = false)

        // Offline Save verification is blocked
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            flash.verify(caps, offline = true)
        }.problem)

        // Changed live recipe still blocks Play
        val changedCaps = caps.copy(flashSr = flash.copy(liveRecipe = "flash-live-v2"))
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            flash.verify(changedCaps, offline = false)
        }.problem)
    }

    @Test
    fun r389_allowsAdaptiveVoiceSelectionOnLiveOnlyServerWithoutOfflineSave() {
        val json = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": ${voiceJson("holos-a", "live-a")},
              "offline": null,
              "adaptiveVoices": {
                "version": 1,
                "live": [${voiceJson("holos-a", "live-a")}, ${voiceJson("holos-b", "live-b")}],
                "offline": []
              }
            }
        """.trimIndent().toByteArray()

        val caps = ReaderApiV1(origin, token) { uri ->
            FakeConn(uri) { _, _, _ -> 200 to (mapOf("Content-Type" to "application/json") to json) }
        }.discover()

        val choices = checkNotNull(caps.adaptive?.choices())
        assertEquals(listOf("holos-a", "holos-b"), choices.voices.map { it.id })
        val planB = checkNotNull(choices.plan(listOf("holos-b", "holos-b", "holos-b")))
        assertFalse(planB.supportsOffline)

        // Live Play verifies cleanly
        planB.verify(caps, offline = false)

        // Offline Save is disabled for live-only plan
        assertEquals(ReaderApiProblem.ADAPTIVE_UNAVAILABLE, assertThrows(ReaderApiException::class.java) {
            planB.verify(caps, offline = true)
        }.problem)
    }

    @Test
    fun r394_keepsAdaptivePlayWorkingWhenServerAddsUnusedPresetWithoutRetest() {
        val voiceA = ReaderVoice("holos-a", "live-a", "ort-cpu", 24000, true)
        val voiceB = ReaderVoice("holos-b", "live-b", "ort-cpu", 24000, true)
        val voiceC = ReaderVoice("holos-c", "live-c", "ort-cpu", 24000, true)

        val catA = ReaderAdaptiveCatalog(
            live = mapOf("holos-a" to voiceA, "holos-b" to voiceB),
            offline = mapOf("holos-a" to voiceA.copy(recipe = "off-a"), "holos-b" to voiceB.copy(recipe = "off-b")),
            offlineRecipe = "agg-A",
        )
        val catB = ReaderAdaptiveCatalog(
            live = mapOf("holos-a" to voiceA, "holos-b" to voiceB, "holos-c" to voiceC),
            offline = mapOf(
                "holos-a" to voiceA.copy(recipe = "off-a"),
                "holos-b" to voiceB.copy(recipe = "off-b"),
                "holos-c" to voiceC.copy(recipe = "off-c"),
            ),
            offlineRecipe = "agg-B",
        )
        val planFromA = checkNotNull(catA.choices()?.plan(listOf("holos-a", "holos-b", "holos-a")))
        val offlineCap = ReaderOfflineVoice(voiceA, 2, 260, 2097152, 256, 64, 16)
        val capsB = ReaderCapabilities(2000, voiceA, offlineCap, adaptive = catB)

        // Live Play with planFromA against server config B succeeds without manual retest
        planFromA.verify(capsB, offline = false)

        // Offline Save still requires exact aggregate recipe
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            planFromA.verify(capsB, offline = true)
        }.problem)

        // Changed selected voice live recipe still blocks live Play before sending text
        val capsChangedSelected = capsB.copy(
            adaptive = catB.copy(live = catB.live + ("holos-b" to voiceB.copy(recipe = "live-b-v2"))),
        )
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            planFromA.verify(capsChangedSelected, offline = false)
        }.problem)
    }
}
