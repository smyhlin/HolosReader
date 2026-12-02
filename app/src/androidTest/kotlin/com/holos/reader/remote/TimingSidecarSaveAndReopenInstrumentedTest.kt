package com.holos.reader.remote

import android.content.Context
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.PlaybackTimingResolver
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.tts.UkrainianTextSpanMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

/**
 * Device-side verification of B15 (#222 / Server #30):
 * Save Audio sidecar download, utf16_prepared -> utf16_original projection, generation binding,
 * atomic publication, cold offline reopen & seek across repeated words, expanded dates/numbers,
 * 260 ms trailing pauses, rate/Opus scaling, and old-server / old-cache honest fallback.
 */
internal object TimingSidecarSaveAndReopenInstrumentedTest {

    private val origin = ReaderOrigin.parse("https://timing-fixture.example.test:8443")

    fun saveDownloadConsumesTimingSidecarAndResolvesColdOfflineSeek(context: Context) {
        val cacheDir = File(context.cacheDir, "b15-timing-inst-${System.nanoTime()}").apply { mkdirs() }
        try {
            val b0Orig = "Крок за кроком, крок у темряву. Зустріч 22.08.2025 о 15:30!"
            val b1Orig = "Ранг S+ — на 3 поверсі, у 2077 році. Му\u0301дрого ве\u0301чора!"
            val b2Orig = "Блок без речень від старого рушія."
            val blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, b0Orig),
                ReaderBlock(2, BlockType.PARAGRAPH, b1Orig),
                ReaderBlock(5, BlockType.PARAGRAPH, b2Orig),
            )
            val cache = ReaderChapterCache(cacheDir, "b15-book", 3, origin, 1.0f, blocks)
            val b0Prep = UkrainianTextNormalizer.normalize(b0Orig, ensureTerminalPunctuation = false)
            val b1Prep = UkrainianTextNormalizer.normalize(b1Orig, ensureTerminalPunctuation = false)
            val b0Split = b0Prep.indexOf(". ") + 1
            val b1Split = b1Prep.indexOf(". ") + 1
            check(b0Split > 0 && b1Split > 0)

            val rate = 24000
            val pauseFrames = rate * 260L / 1000L // 6240
            val b0Speech = 48000L
            val b1Speech = 40000L
            val b2Speech = 18000L
            val b1Start = b0Speech + pauseFrames
            val b2Start = b1Start + b1Speech + pauseFrames
            val totalSamples = b2Start + b2Speech + pauseFrames
            val dataBytes = totalSamples * 2L

            val wavBytes = buildSilentWav(rate, dataBytes.toInt())
            val idxBytes = "0\t0\t$b0Speech\n2\t$b1Start\t$b1Speech\n5\t$b2Start\t$b2Speech\n".toByteArray(Charsets.UTF_8)
            val readyBytes = "version=2\nsampleRate=$rate\ndataBytes=$dataBytes\nblockCount=3\n".toByteArray(Charsets.UTF_8)

            val api = mockTimingApi(
                wavBytes = wavBytes,
                idxBytes = idxBytes,
                readyBytes = readyBytes,
                sidecarBuilder = { gen ->
                    """
                    {
                      "version": 1,
                      "generation": "$gen",
                      "sampleRate": $rate,
                      "dataBytes": $dataBytes,
                      "blockCount": 3,
                      "textUnits": "utf16_prepared",
                      "blocks": [
                        {
                          "blockId": 0,
                          "granularity": "sentence",
                          "startFrame": 0,
                          "speechFrames": $b0Speech,
                          "spans": [
                            {"utf16Start": 0, "utf16End": $b0Split, "startFrame": 0, "endFrame": 22800},
                            {"utf16Start": ${b0Split + 1}, "utf16End": ${b0Prep.length}, "startFrame": 25200, "endFrame": $b0Speech}
                          ]
                        },
                        {
                          "blockId": 2,
                          "granularity": "sentence",
                          "startFrame": $b1Start,
                          "speechFrames": $b1Speech,
                          "spans": [
                            {"utf16Start": 0, "utf16End": $b1Split, "startFrame": 0, "endFrame": 20000},
                            {"utf16Start": ${b1Split + 1}, "utf16End": ${b1Prep.length}, "startFrame": 22400, "endFrame": $b1Speech}
                          ]
                        },
                        {
                          "blockId": 5,
                          "granularity": "block",
                          "startFrame": $b2Start,
                          "speechFrames": $b2Speech,
                          "spans": []
                        }
                      ]
                    }
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                },
            )

            val renderer = ReaderChapterRender(api = api) { it }
            val published = renderer.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            check(published.isFile) { "Published WAV missing" }
            check(OfflineAudioCache.timingSidecarFileFor(published).isFile) { "Published timing sidecar missing" }

            // Cold offline reopen: resolve cache from disk without any network call
            val found = checkNotNull(cache.find()) { "Cache find failed" }
            check(published.absolutePath == found.absolutePath)
            val validated = checkNotNull(OfflineAudioCache.validate(found, listOf(0, 2, 5)))
            val genFromName = checkNotNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(found))
            val timing = checkNotNull(OfflineTimingSidecar.loadForValidatedChapter(validated, cache.spoken, genFromName))
            check(timing.textUnits == TimingCapability.TEXT_UNITS_UTF16_ORIGINAL)

            // Seek checks across all anchored positions (0 ms boundary drift)
            val s0 = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, 12000L))
            check(s0.blockId == 0 && s0.granularity == TimingGranularity.SENTENCE)
            check(b0Orig.substring(s0.wordStart!!, s0.wordEnd!!) == "Крок за кроком, крок у темряву.")

            // Inter-sentence 100 ms silence gap clears highlight
            val gap = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, 24000L))
            check(gap.blockId == 0 && gap.wordStart == null && gap.wordEnd == null)

            // Expanded date/time sentence maps back to original UTF-16
            val s1 = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, 32000L))
            check(s1.blockId == 0 && b0Orig.substring(s1.wordStart!!, s1.wordEnd!!) == "Зустріч 22.08.2025 о 15:30!")

            // 260 ms trailing block pause clears highlight
            val pause = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, b0Speech + 3000L))
            check(pause.blockId == 0 && pause.wordStart == null)

            // Block 2 expanded rank/number/year + combining acute accent
            val b1s0 = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, b1Start + 8000L))
            check(b1s0.blockId == 2 && b1Orig.substring(b1s0.wordStart!!, b1s0.wordEnd!!) == "Ранг S+ — на 3 поверсі, у 2077 році.")

            val b1s1 = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, b1Start + 30000L))
            check(b1s1.blockId == 2 && b1Orig.substring(b1s1.wordStart!!, b1s1.wordEnd!!) == "Му\u0301дрого ве\u0301чора!")

            // Unqualified block stays honest block-only
            val b2h = checkNotNull(PlaybackTimingResolver.resolveAtChapterFrame(validated, timing, b2Start + 5000L))
            check(b2h.blockId == 5 && b2h.granularity == TimingGranularity.BLOCK && b2h.wordStart == null)

            // 48 kHz FlashSR / Opus pre_skip timeline scaling parity
            check(UkrainianTextSpanMapper.opusPresentationFrames(312L + 48000L, 312, 48000) == 48000L)
            check(UkrainianTextSpanMapper.opusPresentationFrames(312L + 48000L, 312, 24000) == 24000L)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    fun oldServer404SidecarFallsBackCleanlyOnDevice(context: Context) {
        val cacheDir = File(context.cacheDir, "b15-timing-404-${System.nanoTime()}").apply { mkdirs() }
        try {
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац."))
            val cache = ReaderChapterCache(cacheDir, "b15-old", 1, origin, 1.0f, blocks)
            val rate = 24000
            val pauseFrames = rate * 260L / 1000L
            val speech = 12000L
            val dataBytes = (speech + pauseFrames) * 2L
            val api = mockTimingApi(
                wavBytes = buildSilentWav(rate, dataBytes.toInt()),
                idxBytes = "0\t0\t$speech\n".toByteArray(Charsets.UTF_8),
                readyBytes = "version=2\nsampleRate=$rate\ndataBytes=$dataBytes\nblockCount=1\n".toByteArray(Charsets.UTF_8),
                sidecarBuilder = { null },
            )
            val published = ReaderChapterRender(api = api) { it }.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            check(published.isFile)
            check(!OfflineAudioCache.timingSidecarFileFor(published).exists())
            val validated = checkNotNull(OfflineAudioCache.validate(published, listOf(0)))
            check(OfflineTimingSidecar.loadForValidatedChapter(validated, blocks) == null)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    private fun buildSilentWav(sampleRate: Int, dataBytes: Int): ByteArray =
        ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(dataBytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(dataBytes)
        }.array()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()

    private fun mockTimingApi(
        wavBytes: ByteArray,
        idxBytes: ByteArray,
        readyBytes: ByteArray,
        sidecarBuilder: (generation: String) -> ByteArray?,
    ): ReaderApiV1 {
        val recipe = "holos-fp32-speaker84-r4"
        val capsJson = """
            {
              "apiVersion": 1,
              "maxTextCodePoints": 2000,
              "live": {
                "voice": "holos-uk",
                "recipe": "$recipe",
                "backend": "cpu",
                "sampleRate": 24000,
                "channels": 1,
                "format": "pcm_s16le",
                "textModes": ["$READER_PREPARED_TEXT_MODE"],
                "timing": {"version": 1, "granularity": "block", "coordinateSpace": "decoded_presentation_frames", "textUnits": "utf16_original"}
              },
              "offline": {
                "voice": "holos-uk",
                "recipe": "$recipe",
                "backend": "cpu",
                "sampleRate": 24000,
                "channels": 1,
                "format": "pcm_s16le",
                "textModes": ["$READER_PREPARED_TEXT_MODE"],
                "cacheVersion": 2,
                "pauseMs": 260,
                "maxRequestBytes": 2097152,
                "maxChapters": 256,
                "maxBlocksPerChapter": 1024,
                "maxSegmentsPerBlock": 16,
                "timing": {"version": 1, "granularity": "sentence", "coordinateSpace": "decoded_presentation_frames", "textUnits": "utf16_original", "sidecar": "chapter.wav.timing.v1.json"}
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        var lastJobId = ""
        var lastReqSha = ""
        var chapterId = 0
        var blockCount = 0

        return ReaderApiV1(origin, "device-test-token") { url: URI ->
            object : HttpsURLConnection(url.toURL()) {
                private val out = ByteArrayOutputStream()
                private var resp = byteArrayOf()
                private var mime = "application/json"
                private var len: Long? = null
                private var sha: String? = null
                private var cachedCode: Int? = null
                override fun getOutputStream() = out
                override fun getResponseCode(): Int = cachedCode ?: computeCode().also { cachedCode = it }
                private fun computeCode(): Int {
                    val path = url.path
                    if (path == "/v1/capabilities") {
                        resp = capsJson
                        return 200
                    }
                    if (requestMethod == "PUT") {
                        val reqBytes = out.toByteArray()
                        lastJobId = path.substringAfterLast('/')
                        lastReqSha = sha256Hex(reqBytes)
                        val txt = reqBytes.toString(Charsets.UTF_8)
                        chapterId = Regex(""""chapters":\[\{"id":(\d+)""").find(txt)!!.groupValues[1].toInt()
                        blockCount = Regex(""""id":\d+,"text":""").findAll(txt).count()
                        resp = """{"id":"$lastJobId","recipe":"$recipe","requestSha256":"$lastReqSha","textMode":"$READER_PREPARED_TEXT_MODE"}"""
                            .toByteArray(Charsets.UTF_8)
                        return 202
                    }
                    if (requestMethod == "DELETE") {
                        resp = "{}".toByteArray(Charsets.UTF_8)
                        return 202
                    }
                    if (!path.contains("/chapters/")) {
                        resp = """{"state":"ready","completedBlocks":$blockCount,"totalBlocks":$blockCount,"speed":1.0,"recipe":"$recipe","requestSha256":"$lastReqSha","textMode":"$READER_PREPARED_TEXT_MODE","chapters":[{"id":$chapterId,"ready":true}]}"""
                            .toByteArray(Charsets.UTF_8)
                        return 200
                    }
                    val fileName = path.substringAfterLast('/')
                    if (fileName == TimingCapability.DEFAULT_SIDECAR_NAME) {
                        val gen = sha256Hex("$recipe:$lastReqSha:$lastJobId".toByteArray(Charsets.UTF_8)).take(40)
                        val bytes = sidecarBuilder(gen) ?: run {
                            resp = """{"error":"not_found"}""".toByteArray(Charsets.UTF_8)
                            return 404
                        }
                        resp = bytes
                        len = bytes.size.toLong()
                        sha = sha256Hex(bytes)
                        mime = "application/json"
                        return 200
                    }
                    val bytes = when (fileName) {
                        "chapter.wav" -> wavBytes
                        "chapter.wav.idx" -> idxBytes
                        "chapter.wav.ready" -> readyBytes
                        else -> return 404
                    }
                    resp = bytes
                    len = bytes.size.toLong()
                    sha = sha256Hex(bytes)
                    mime = "application/octet-stream"
                    return 200
                }
                override fun getInputStream() = ByteArrayInputStream(resp)
                override fun getHeaderField(name: String): String? = when (name) {
                    "Content-Type" -> mime
                    "Content-Length" -> len?.toString()
                    "X-Holos-Content-SHA256" -> sha
                    else -> null
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate>? = null
            }
        }
    }
}
