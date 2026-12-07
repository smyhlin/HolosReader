package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.BlockTimingTrack
import com.holos.reader.tts.OfflineStorageManager
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.util.BoundedJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class PostCampaignFixesTest {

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

    private fun pcmBytes(frames: Int): ByteArray = ByteArray(frames * 2)

    private fun wavBytes(sampleRate: Int, frames: Int): ByteArray {
        val dataBytes = frames * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(dataBytes)
        return buf.array()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun r403_mixedVoiceLiveHighlightingIsBlockOnlyRegardlessOfRoleOrder() {
        val holosTimed = ReaderVoice(
            voice = "holos-a",
            recipe = "holos-48-r1",
            backend = "ort-cpu",
            sampleRate = 48000,
            acceptsPreparedText = true,
            supportsOggOpus = false,
            timing = TimingCapability(
                version = 1,
                granularity = TimingGranularity.SENTENCE,
                wireFormat = TimingCapability.LIVE_WIRE_FORMAT_FRAMED_V1,
            ),
        )
        val supertonicBlockOnly = ReaderVoice(
            voice = "supertonic-b",
            recipe = "super-48-r1",
            backend = "ort-cpu",
            sampleRate = 48000,
            acceptsPreparedText = true,
            supportsOggOpus = false,
            timing = TimingCapability.BLOCK_LEGACY,
        )
        val mixed = ReaderAdaptiveCatalog(
            live = mapOf("holos-a" to holosTimed, "supertonic-b" to supertonicBlockOnly),
            offline = mapOf("holos-a" to holosTimed, "supertonic-b" to supertonicBlockOnly),
            offlineRecipe = "mixed-48-agg",
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = holosTimed,
            offline = null,
            mixedVoices = mixed,
        )

        fun runOrder(narrator: String, dialogue: String): Pair<Int, List<BlockTimingTrack>> {
            val plan = checkNotNull(mixed.choices()?.plan(listOf(narrator, narrator, dialogue)))
            val tracks = mutableListOf<BlockTimingTrack>()
            var frames = 0
            val api = ReaderApiV1(origin, token) { uri ->
                FakeConn(uri) { _, path, body ->
                    assertEquals("/v1/synthesize", path)
                    val req = BoundedJson(body.decodeToString()).read()
                    // Because mixed paragraph is block-only, liveTimingVersion must NOT be requested!
                    assertFalse("Mixed timed+block paragraph must not request live timing", req.containsKey("liveTimingVersion"))
                    val reqVoice = req["voice"] as String
                    val reqRecipe = req["recipe"] as String
                    200 to (
                        mapOf(
                            "Content-Type" to "audio/pcm",
                            "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                            "X-Holos-Audio-Format" to "pcm_s16le",
                            "X-Holos-Sample-Rate" to "48000",
                            "X-Holos-Channels" to "1",
                            "X-Holos-Voice" to reqVoice,
                            "X-Holos-Recipe" to reqRecipe,
                        ) to pcmBytes(4800)
                        )
                }
            }
            val ok = api.streamBlock(
                capabilities = caps,
                text = "Він тихо сказав: «Привіт!»",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                adaptivePlan = plan,
                onRoleSwitchPause = { frames += (48000 * 135) / 1000 },
                onLiveBlockTiming = { tracks.add(it) },
                onPcm = { frames += it.size },
            )
            assertTrue(ok)
            return frames to tracks
        }

        val (framesSuperFirst, tracksSuperFirst) = runOrder(narrator = "supertonic-b", dialogue = "holos-a")
        val (framesHolosFirst, tracksHolosFirst) = runOrder(narrator = "holos-a", dialogue = "supertonic-b")

        assertEquals(framesSuperFirst, framesHolosFirst)
        assertEquals(16_080, framesSuperFirst)
        assertTrue(tracksSuperFirst.isNotEmpty())
        assertTrue(tracksHolosFirst.isNotEmpty())
        assertEquals(TimingGranularity.BLOCK, tracksSuperFirst.last().granularity)
        assertEquals(TimingGranularity.BLOCK, tracksHolosFirst.last().granularity)
        assertTrue(tracksSuperFirst.last().spans.isEmpty())
        assertTrue(tracksHolosFirst.last().spans.isEmpty())
    }

    @Test
    fun r407_pruneStalePreservesActiveRemoteSaveStagingWhileRemovingOrphan() {
        val root = Files.createTempDirectory("r407-prune-active").toFile()
        try {
            val orphan = File(root, ".reader-audio-orphaned-old").apply {
                mkdirs()
                File(this, "stale.tmp").writeText("leftover")
            }
            val sampleRate = 24000
            val pauseFrames = (sampleRate * 260) / 1000
            val speechFrames = 1200
            val totalFrames = speechFrames + pauseFrames
            val wav = wavBytes(sampleRate, totalFrames)
            val idx = "0\t0\t$speechFrames\n".toByteArray()
            val ready = "version=2\nsampleRate=$sampleRate\ndataBytes=${totalFrames * 2}\nblockCount=1\n".toByteArray()
            val capsJson = """
                {
                  "apiVersion": 1,
                  "maxTextCodePoints": 2000,
                  "live": {
                    "voice": "holos-uk", "recipe": "holos-r1", "backend": "ort-cpu",
                    "sampleRate": $sampleRate, "channels": 1, "format": "pcm_s16le",
                    "textModes": ["$READER_PREPARED_TEXT_MODE"]
                  },
                  "offline": {
                    "voice": "holos-uk", "recipe": "holos-r1", "backend": "ort-cpu",
                    "sampleRate": $sampleRate, "channels": 1, "format": "pcm_s16le",
                    "cacheVersion": 2, "pauseMs": 260, "maxRequestBytes": 2097152,
                    "maxChapters": 256, "maxBlocksPerChapter": 64, "maxSegmentsPerBlock": 16,
                    "textModes": ["$READER_PREPARED_TEXT_MODE"]
                  }
                }
            """.trimIndent().toByteArray()

            var requestSha = ""
            var pruneResult: OfflineStorageManager.DeletionResult? = null
            val api = ReaderApiV1(origin, token) { uri ->
                FakeConn(uri) { method, path, body ->
                    val id = path.substringAfterLast("/").substringBefore("?")
                    when {
                        path == "/v1/capabilities" ->
                            200 to (mapOf("Content-Type" to "application/json") to capsJson)
                        method == "PUT" -> {
                            requestSha = sha256Hex(body)
                            202 to (
                                mapOf("Content-Type" to "application/json") to
                                    """{"id":"$id","recipe":"holos-r1","requestSha256":"$requestSha","textMode":"$READER_PREPARED_TEXT_MODE"}""".toByteArray()
                                )
                        }
                        method == "DELETE" ->
                            202 to (mapOf("Content-Type" to "application/json") to "{}".toByteArray())
                        method == "GET" && path.endsWith("/chapter.wav.idx") ->
                            200 to (
                                mapOf(
                                    "Content-Type" to "application/json",
                                    "Content-Length" to idx.size.toString(),
                                    "X-Holos-Content-SHA256" to sha256Hex(idx),
                                ) to idx
                                )
                        method == "GET" && path.endsWith("/chapter.wav.ready") ->
                            200 to (
                                mapOf(
                                    "Content-Type" to "application/json",
                                    "Content-Length" to ready.size.toString(),
                                    "X-Holos-Content-SHA256" to sha256Hex(ready),
                                ) to ready
                                )
                        method == "GET" && path.endsWith("/chapter.wav") ->
                            200 to (
                                mapOf(
                                    "Content-Type" to "audio/wav",
                                    "Content-Length" to wav.size.toString(),
                                    "X-Holos-Content-SHA256" to sha256Hex(wav),
                                ) to wav
                                )
                        method == "GET" && path.contains("/v1/jobs/") -> {
                            // Run concurrent Prune Stale while the real ReaderChapterRender holds its staging lease!
                            if (pruneResult == null) {
                                pruneResult = OfflineStorageManager.reclaimAbandonedStaging(listOf(root))
                            }
                            200 to (
                                mapOf("Content-Type" to "application/json") to
                                    """{"state":"ready","completedBlocks":1,"totalBlocks":1,"speed":1.0,"recipe":"holos-r1","requestSha256":"$requestSha","chapters":[{"id":0,"ready":true}],"textMode":"$READER_PREPARED_TEXT_MODE"}""".toByteArray()
                                )
                        }
                        else -> 404 to (emptyMap<String, String>() to byteArrayOf())
                    }
                }
            }

            val cache = ReaderChapterCache(
                directory = root,
                bookId = "book1",
                chapterIndex = 0,
                origin = origin,
                speed = 1.0f,
                blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт світе.")),
                adaptivePlan = null,
                flashSr = null,
                pronunciationRevision = null,
            )
            val published = ReaderChapterRender(api) { it }
                .render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }

            assertTrue(published.exists())
            assertFalse("Orphaned staging directory must be reclaimed", orphan.exists())
            val res = checkNotNull(pruneResult)
            assertEquals("Only orphan should be deleted", 1, res.deletedFiles)
            assertEquals("Active save staging directory must be skipped", 1, res.skippedActiveFiles)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun r417_sharedRemoteOfflineResolverSelectsAdaptiveGenerationOverDefault() {
        val root = Files.createTempDirectory("r417-m4b-adaptive").toFile()
        try {
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт світе."))
            val adaptivePlan = ReaderAdaptivePlan(
                voiceIds = listOf("holos-a", "holos-b", "holos-a"),
                liveRecipes = listOf("live-a", "live-b", "live-a"),
                offlineRecipes = listOf("off-a", "off-b", "off-a"),
                offlineRecipe = "agg-adaptive-r1",
                liveRate = 24000,
                offlineRate = 24000,
            )
            val sampleRate = 24000
            val pauseFrames = (sampleRate * 260) / 1000
            val speechFrames = 1200
            val totalFrames = speechFrames + pauseFrames
            val wav = wavBytes(sampleRate, totalFrames)
            val idx = "0\t0\t$speechFrames\n".toByteArray()
            val ready = "version=2\nsampleRate=$sampleRate\ndataBytes=${totalFrames * 2}\nblockCount=1\n".toByteArray()

            // Seed default server WAV and adaptive server WAV side-by-side
            val defaultCache = ReaderChapterCache(root, "book1", 0, origin, 1.0f, blocks)
            val adaptiveCache = ReaderChapterCache(root, "book1", 0, origin, 1.0f, blocks, adaptivePlan = adaptivePlan)

            fun seed(cache: ReaderChapterCache, tag: String): File {
                val fakeJob = ReaderChapterJob(
                    chapterIndex = 0,
                    blocks = blocks,
                    speed = 1.0f,
                    capabilities = ReaderCapabilities(
                        2000,
                        ReaderVoice("holos-a", "live-a", "ort-cpu", 24000, true),
                        ReaderOfflineVoice(ReaderVoice("holos-a", "off-a", "ort-cpu", 24000, true), 2, 260, 2097152, 256, 64, 16),
                        adaptive = if (cache.adaptivePlan != null) {
                            ReaderAdaptiveCatalog(
                                live = mapOf(
                                    "holos-a" to ReaderVoice("holos-a", "live-a", "ort-cpu", 24000, true),
                                    "holos-b" to ReaderVoice("holos-b", "live-b", "ort-cpu", 24000, true),
                                ),
                                offline = mapOf(
                                    "holos-a" to ReaderVoice("holos-a", "off-a", "ort-cpu", 24000, true),
                                    "holos-b" to ReaderVoice("holos-b", "off-b", "ort-cpu", 24000, true),
                                ),
                                offlineRecipe = "agg-adaptive-r1",
                            )
                        } else null,
                    ),
                    offline = ReaderOfflineVoice(ReaderVoice("holos-a", "off-a", "ort-cpu", 24000, true), 2, 260, 2097152, 256, 64, 16),
                    adaptivePlan = cache.adaptivePlan,
                    stressify = { it },
                )
                val stage = cache.stage()
                val stagedWav = File(stage, "chapter.wav")
                stagedWav.writeBytes(wav)
                File(stage, "chapter.wav.idx").writeBytes(idx)
                File(stage, "chapter.wav.ready").writeBytes(ready)
                return cache.publish(stagedWav, fakeJob) {}
            }

            val defaultFile = seed(defaultCache, "default")
            // Before adaptive generation exists, adaptive export lookup must NOT fall back to default WAV!
            val missingAdaptive = com.holos.reader.tts.resolveRemoteOfflineChapterFile(
                offlineDir = root,
                bookId = "book1",
                chapterIndex = 0,
                origin = origin,
                speed = 1.0f,
                blocks = blocks,
                adaptivePlan = adaptivePlan,
                flashSr = null,
                emotion = null,
                contextualStress = null,
                primaryVoice = null,
                pronunciationRevision = null,
            )
            assertEquals(null, missingAdaptive)

            // Once adaptive generation is published, resolver picks the exact adaptive WAV (distinct from default)
            val adaptiveFile = seed(adaptiveCache, "adaptive")
            assertTrue(adaptiveFile.absolutePath != defaultFile.absolutePath)
            val resolvedAdaptive = com.holos.reader.tts.resolveRemoteOfflineChapterFile(
                offlineDir = root,
                bookId = "book1",
                chapterIndex = 0,
                origin = origin,
                speed = 1.0f,
                blocks = blocks,
                adaptivePlan = adaptivePlan,
                flashSr = null,
                emotion = null,
                contextualStress = null,
                primaryVoice = null,
                pronunciationRevision = null,
            )
            assertEquals(adaptiveFile.absolutePath, resolvedAdaptive?.absolutePath)
        } finally {
            root.deleteRecursively()
        }
    }
}
