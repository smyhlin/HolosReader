package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.TimingCapability
import com.holos.reader.util.BoundedJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest

class SaveNarrationBoundaryTest {
    private val origin = ReaderOrigin.parse("https://save-narration.test/")
    private val narrator = "holos-uk"
    private val dialogue = "holos-uk-speaker43"
    private val narratorRecipe = "holos-narrator-r1"
    private val dialogueRecipe = "holos-dialogue-r1"
    private val aggregate = "holos-adaptive-r1"
    private val plan = ReaderAdaptivePlan(
        listOf(narrator, narrator, dialogue), List(3) { if (it == 2) dialogueRecipe else narratorRecipe },
        List(3) { if (it == 2) dialogueRecipe else narratorRecipe }, aggregate, 24_000, 24_000,
    )
    private val sentence = List(12) { "Оповідач уважно слухав дощ" }.joinToString(", ", postfix = ".")
    private val paragraph = List(8) { sentence }.joinToString(" ")
    private val blocks = listOf(ReaderBlock(7, BlockType.PARAGRAPH, paragraph))
    private val control = ReaderNarrationControl(breakMs = 300)
    private val sidecarName = "chapter.wav.timing.v1.json"

    @Test
    fun r453_eightExplicitBoundariesAndTwoPackedSegmentsForPlainAndAdaptiveSave() {
        val caps = capabilitiesApi().discover(ReaderRequestCancellation())
        for (adaptive in listOf(null, plan)) {
            fun job(ctrl: ReaderNarrationControl?, resolve: ((Int, Int, String, ReaderVoice) -> ReaderNarrationControl?)? = null) =
                ReaderChapterJob(0, blocks, 1f, caps, requireNotNull(caps.offline), adaptive,
                    narrationControl = ctrl, segmentControlResolver = resolve) { it }
            val withBreak = job(control).body.postedSegments()
            val packed = job(null).body.postedSegments()
            assertEquals(List(8) { sentence }, withBreak.map { it.text })
            assertEquals(List(8) { 300 }, withBreak.map { it.breakMs })
            assertEquals(2, packed.size)
            assertTrue(packed.all { it.breakMs == 0 && it.text.codePointCount(0, it.text.length) <= 2000 })
            assertEquals(paragraph, packed.joinToString(" ") { it.text })
            if (adaptive != null) assertTrue(withBreak.all { it.voice == narrator && it.recipe == narratorRecipe })

            // A single positive break cannot be packed away, but matching control-free chunks around it can be.
            val oneBreak = job(null) { _, i, _, _ -> if (i == 2) control else null }.body.postedSegments()
            assertEquals(listOf(0, 300, 0), oneBreak.map { it.breakMs })
            assertEquals(sentence, oneBreak[1].text)
            assertEquals(paragraph, oneBreak.joinToString(" ") { it.text })
        }
    }

    @Test
    fun r448_r453_offlineIncompatibilityAndSegmentLimitFailBeforeAnyTextIsSent() {
        for (adaptive in listOf(null, plan)) for (incompatible in listOf(false, true)) withDirectory { directory ->
            val requests = mutableListOf<SaveRequest>()
            val api = capabilitiesApi(cap = if (incompatible) 16 else 7, offlineBreak = !incompatible) { requests += it }
            var prepared = false
            val error = assertThrows(ReaderSaveException::class.java) {
                ReaderChapterRender(api, networkCost = { NetworkCost.UNMETERED_WIFI }, deviceHasOpusDecoder = { false }) {
                    prepared = true
                    it
                }.render(cache(directory, adaptive), ReaderRequestCancellation(), { true }) { _, _, _ -> }
            }
            assertEquals(ReaderSaveStage.PREPARE, error.stage)
            if (incompatible) {
                assertEquals(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE, error.api?.problem)
                assertFalse(prepared)
            } else {
                assertEquals(ReaderSaveProblem.SEGMENT_LIMIT, error.problem)
                assertEquals(7, error.limit)
            }
            assertEquals(listOf("GET" to "/v1/capabilities"), requests.map { it.method to it.path })
        }
    }

    @Test
    fun r453_publishedSidecarKeepsEveryBreakAndPositiveBreakMissesOldCacheKeys() {
        for (adaptive in listOf(null, plan)) withDirectory { directory ->
            val cache = cache(directory, adaptive)
            lateinit var identity: String
            lateinit var wav: SaveWav
            lateinit var sidecar: ByteArray
            var timingRequests = 0
            val api = ReaderApiV1(origin, "token") { uri -> saveConnection(uri) { request ->
                val id = request.path.substringAfterLast('/')
                when {
                    request.path == "/v1/capabilities" -> SaveReply.json(200, capsJson())
                    request.method == "PUT" -> {
                        val segments = request.body.postedSegments()
                        val jobRecipe = adaptive?.offlineRecipe ?: narratorRecipe
                        val requestHash = request.body.saveSha()
                        val controls = segments.map { it.breakMs.takeIf { ms -> ms > 0 }?.let { ms -> ReaderNarrationControl(breakMs = ms) } }
                        val controlSha = readerNarrationControlsPlanSha(0, listOf(7 to controls))
                        val voiceReceipt = if (adaptive == null) "" else {
                            val voices = segments.map { ReaderAdaptiveSegment(it.text, requireNotNull(it.voice), requireNotNull(it.recipe)) }
                            ""","adaptiveVoiceVersion":1,"voicePlanSha256":"${readerVoicePlanSha(0, listOf(7 to voices))}""""
                        }
                        identity = """"id":"$id","recipe":"$jobRecipe","requestSha256":"$requestHash","textMode":"$READER_PREPARED_TEXT_MODE",
                            "narrationControlsVersion":1,"narrationControlsSource":"$READER_NARRATION_CONTROLS_SOURCE",
                            "narrationControlsPlanSha256":"$controlSha","narrationControlsRecipe":"${control.recipe}-${controlSha.take(16)}"$voiceReceipt"""
                        val generation = "$jobRecipe:$requestHash:$id".encodeToByteArray().saveSha().take(40)
                        var frames = 0L
                        var utf16 = 0
                        val spans = segments.map { segment ->
                            val span = """{"utf16Start":$utf16,"utf16End":${utf16 + segment.text.length},"startFrame":$frames,"endFrame":${frames + 2400}}"""
                            frames += 2400 + 24L * segment.breakMs
                            utf16 += segment.text.length + 1
                            span
                        }
                        val dataBytes = ((frames + 6240) * 2).toInt()
                        wav = SaveWav(44 + dataBytes)
                        sidecar = """{"version":1,"generation":"$generation","sampleRate":24000,"dataBytes":$dataBytes,"blockCount":1,
                            "textUnits":"utf16_prepared","blocks":[{"blockId":7,"granularity":"sentence","startFrame":0,
                            "speechFrames":$frames,"spans":[${spans.joinToString(",")}]}]}""".encodeToByteArray()
                        SaveReply.json(202, "{$identity}")
                    }
                    request.method == "DELETE" -> SaveReply.json(202, "{}")
                    request.jobStatus -> SaveReply.json(200, """{$identity,"state":"ready","speed":1.0,"completedBlocks":1,"totalBlocks":1,"chapters":[{"id":0,"ready":true}]}""")
                    id == "chapter.wav.idx" -> SaveReply.artifact("text/plain", wav.index)
                    id == "chapter.wav.ready" -> SaveReply.artifact("text/plain", wav.ready)
                    id == "chapter.wav" -> wav.reply()
                    id == sidecarName -> {
                        timingRequests++
                        SaveReply.artifact("application/json", sidecar)
                    }
                    else -> error("Unexpected request: $request")
                }
            } }
            val downloaded = ReaderChapterRender(api, networkCost = { NetworkCost.UNMETERED_WIFI }, deviceHasOpusDecoder = { false }) { it }
                .render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            val published = requireNotNull(cache.find())
            assertEquals(downloaded, published)
            assertEquals(1, timingRequests)
            val verified = requireNotNull(OfflineAudioCache.validate(published, listOf(7)))
            val generation = requireNotNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(published))
            val reopened = requireNotNull(OfflineTimingSidecar.loadForValidatedChapter(verified, blocks, generation))
            assertEquals(TimingCapability.TEXT_UNITS_UTF16_ORIGINAL, reopened.textUnits)
            val track = reopened.blocks.single()
            assertEquals(7, track.blockId)
            assertEquals(List(8) { 9600L * it }, track.spans.map { it.startFrame })
            assertEquals(List(8) { sentence }, track.spans.map { paragraph.substring(it.utf16Start, it.utf16End) })
            assertEquals(List(7) { 7200L }, track.spans.zipWithNext { a, b -> b.startFrame - a.endFrame })
            assertEquals(7200L, track.speechFrames - track.spans.last().endFrame)

            // The only generation now present simulates a pre-fix file without all the breaks.
            listOf(published, OfflineAudioCache.indexFileFor(published), OfflineAudioCache.readyFileFor(published),
                OfflineTimingSidecar.sidecarFileFor(published)).forEach { assertTrue(it.delete()) }
            val stale = SaveWav()
            for (fingerprint in listOf(adaptive?.cacheFingerprint, adaptive?.legacyCacheFingerprint).distinct()) {
                val old = File(directory, "${historicalPrefix("narration-controls-v1", fingerprint)}$generation.wav")
                stale.stream().use { input -> old.outputStream().use { input.copyTo(it) } }
                OfflineAudioCache.indexFileFor(old).writeBytes(stale.index)
                OfflineAudioCache.readyFileFor(old).writeBytes(stale.ready)
                assertNull(cache.find())
            }
            if (adaptive != null) {
                val compatible = File(directory, "${historicalPrefix("narration-controls-v2", adaptive.legacyCacheFingerprint)}$generation.wav")
                wav.stream().use { input -> compatible.outputStream().use { input.copyTo(it) } }
                OfflineAudioCache.indexFileFor(compatible).writeBytes(wav.index)
                OfflineAudioCache.readyFileFor(compatible).writeBytes(wav.ready)
                assertEquals(compatible, cache.find())
            }
        }
    }

    private fun cache(directory: File, adaptive: ReaderAdaptivePlan?) =
        ReaderChapterCache(directory, "book", 0, origin, 1f, blocks, adaptivePlan = adaptive, narrationControl = control)

    private fun capabilitiesApi(cap: Int = 16, offlineBreak: Boolean = true, observe: (SaveRequest) -> Unit = {}): ReaderApiV1 =
        ReaderApiV1(origin, "token") { uri -> saveConnection(uri) { request ->
            observe(request)
            check(request.path == "/v1/capabilities") { "Unexpected request: $request" }
            SaveReply.json(200, capsJson(cap, offlineBreak))
        } }

    private fun capsJson(cap: Int = 16, offlineBreak: Boolean = true): String {
        fun voice(id: String, recipe: String, supported: Boolean): String {
            val controls = if (!supported) "" else ""","narrationControls":{"version":1,"recipe":"$READER_NARRATION_CONTROLS_RECIPE",
                "representation":"structured_json","source":"$READER_NARRATION_CONTROLS_SOURCE","optIn":true,
                "supported":["breakMs"],"bounds":{"breakMs":{"min":0,"max":2000}}}"""
            return """{"voice":"$id","recipe":"$recipe","backend":"ort-cpu","model":"holos-tts","sampleRate":24000,
                "channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]$controls}"""
        }
        val live = voice(narrator, narratorRecipe, true)
        val offline = voice(narrator, narratorRecipe, offlineBreak).dropLast(1) + ""","cacheVersion":2,"pauseMs":260,
            "maxRequestBytes":2097152,"maxChapters":16,"maxBlocksPerChapter":64,"maxSegmentsPerBlock":$cap,
            "timing":{"version":1,"granularity":"sentence","coordinateSpace":"decoded_presentation_frames",
            "textUnits":"utf16_prepared","sidecar":"$sidecarName"}}"""
        val liveCatalog = "$live,${voice(dialogue, dialogueRecipe, true)}"
        // Only the unused chosen dialogue voice lacks the control in the adaptive mismatch case.
        val offlineCatalog = "$live,${voice(dialogue, dialogueRecipe, offlineBreak)}"
        return """{"apiVersion":1,"maxTextCodePoints":2000,"live":$live,"offline":$offline,
            "adaptiveVoices":{"version":1,"offlineRecipe":"$aggregate","live":[$liveCatalog],"offline":[$offlineCatalog]}}"""
    }

    private data class PostedSegment(val text: String, val voice: String? = null, val recipe: String? = null, val breakMs: Int = 0)

    private fun ByteArray.postedSegments(): List<PostedSegment> {
        val block = BoundedJson(decodeToString()).read().records("chapters").single().records("blocks").single()
        assertEquals(7, block.intField("id"))
        return (block["segments"] as List<*>).map { segment ->
            if (segment is String) PostedSegment(segment) else {
                val item = segment as Map<*, *>
                PostedSegment(item["text"] as String, item["voice"] as? String, item["recipe"] as? String,
                    (item["narrationControl"] as? Map<*, *>)?.intField("breakMs") ?: 0)
            }
        }
    }

    private fun historicalPrefix(version: String, adaptiveFingerprint: String?): String {
        val fields = buildList {
            add("reader-api-v1")
            add(READER_PREPARED_TEXT_MODE)
            add(READER_PREPARATION_REVISION)
            if (adaptiveFingerprint != null) {
                add("adaptive-v1")
                add(adaptiveFingerprint)
            }
            add(version)
            add(control.cacheKey())
            add(origin.address)
            add("1.0")
            add("7")
            add(paragraph)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val bytes = field.encodeToByteArray()
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return "book_ch0_${digest.digest().readerHex().take(40)}"
    }

    private fun withDirectory(test: (File) -> Unit) {
        val directory = Files.createTempDirectory("narration-save").toFile()
        try { test(directory) } finally { directory.deleteRecursively() }
    }
}
