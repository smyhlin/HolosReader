package com.holos.reader.remote

import android.content.SharedPreferences
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveAudioAndNarrationBatchTest {

    @Test
    fun committedSaveCannotBeRelabeledCancelledByLateStop() {
        val coordinator = RemoteSaveCoordinator()
        val handle = requireNotNull(
            coordinator.start("book-1", 0, "Chapter 1", "Connecting…", emotion = false),
        )
        assertTrue(handle.tryMarkCommitted { true })
        assertTrue(handle.committed.get())

        // Late Stop or FGS timeout after commit must not cancel or override SUCCEEDED.
        assertFalse(handle.requestCancel(byUser = true))
        assertFalse(handle.requestTimeout())
        assertNull(coordinator.cancelActive(handle.operationId, "Cancelling…"))

        val finished = requireNotNull(
            coordinator.finish(handle.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"),
        )
        assertEquals(RemoteSaveTerminal.SUCCEEDED, finished.status.terminal)
        assertEquals(1L, coordinator.completedRevision)
    }

    @Test
    fun r461_timeoutActiveAfterCommitWithDoesNotPublishTimedOutAndFailedPublishLeavesUncommitted() {
        val coordinator = RemoteSaveCoordinator()
        val handle = requireNotNull(
            coordinator.start("book-1", 1, "Chapter 2", "Connecting…", emotion = false),
        )
        // If publishReady throws, committed stays false so cancel/timeout still works.
        var threw = false
        try {
            handle.commitWith({ true }) { throw IllegalStateException("rename failed") }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(handle.committed.get())

        // Once commitWith succeeds, timeoutActive must return null and never publish TIMED_OUT.
        assertTrue(handle.commitWith({ true }) {})
        assertTrue(handle.committed.get())
        assertNull(coordinator.timeoutActive(handle.operationId, "Timed out"))
        val finished = requireNotNull(
            coordinator.finish(handle.operationId, RemoteSaveTerminal.SUCCEEDED, "Saved"),
        )
        assertEquals(RemoteSaveTerminal.SUCCEEDED, finished.status.terminal)
    }

    @Test
    fun multilingualParagraphRespectsContextualStressUtf8ByteLimit() {
        val jpChunk = "京都の古い街並みを歩く"
        val longText = "У місті стояв замок: " + List(150) { jpChunk }.joinToString(" ") + "."
        assertTrue(longText.codePointCount(0, longText.length) < 2000)
        assertTrue(longText.encodeToByteArray().size > MAX_STRESS_SEGMENT_UTF8_BYTES)

        val segments = readerNarrationSegments(
            raw = longText,
            maxPoints = 2000,
            maxUtf8Bytes = MAX_STRESS_SEGMENT_UTF8_BYTES,
        ) { normalized ->
            normalized.replace("замок", "за\u0301мок")
        }

        assertTrue("Expected multi-segment split under 4096 UTF-8 bytes", segments.size >= 2)
        for (segment in segments) {
            assertTrue(segment.codePointCount(0, segment.length) <= 2000)
            assertTrue(
                "Segment exceeded 4096 UTF-8 bytes: ${segment.encodeToByteArray().size}",
                segment.encodeToByteArray().size <= MAX_STRESS_SEGMENT_UTF8_BYTES,
            )
        }
        val rejoined = segments.joinToString(" ")
        assertTrue("Combining acute must stay attached", rejoined.contains("за\u0301мок"))
    }

    @Test
    fun saveAudioPackingPreservesExplicitBreakMsSegments() {
        val controlsCap = ReaderNarrationControlsCapability(
            supportsRate = true,
            supportsBreakMs = true,
        )
        val voice = ReaderVoice(
            "narrator",
            "recipe-1",
            "cpu",
            24_000,
            true,
            narrationControls = controlsCap,
        )
        val offline = ReaderOfflineVoice(voice, 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
        val caps = ReaderCapabilities(2000, voice, offline)
        val block = ReaderBlock(0, BlockType.PARAGRAPH, "Перше речення. Друге речення.")
        val breakCtrl = ReaderNarrationControl(breakMs = 300)

        val contextual = mapOf(
            0 to listOf(
                PreparedStressOutputSegment(0, com.holos.reader.tts.VoiceRole.NARRATOR, "Перше речення."),
                PreparedStressOutputSegment(0, com.holos.reader.tts.VoiceRole.NARRATOR, "Друге речення."),
            ),
        )

        val jobWithBreak = ReaderChapterJob(
            chapterIndex = 0,
            blocks = listOf(block),
            speed = 1.0f,
            capabilities = caps,
            offline = offline,
            contextualBlocks = contextual,
            narrationControl = breakCtrl,
            stressify = { it },
        )
        val bodyWithBreak = jobWithBreak.body.decodeToString()
        assertTrue("Explicit breakMs > 0 must keep segments separate", bodyWithBreak.contains("\"segments\":["))
        assertTrue(bodyWithBreak.contains("\"breakMs\":300"))

        val jobNoBreak = ReaderChapterJob(
            chapterIndex = 0,
            blocks = listOf(block),
            speed = 1.0f,
            capabilities = caps,
            offline = offline,
            contextualBlocks = contextual,
            narrationControl = ReaderNarrationControl(rateMilli = 1100),
            stressify = { it },
        )
        val bodyNoBreak = jobNoBreak.body.decodeToString()
        assertTrue("Segments with breakMs == 0 and matching control still coalesce", bodyNoBreak.contains("\"text\":"))
    }

    @Test
    fun playOnlyServerKeepsAdaptiveNarrationControlsAvailable() {
        val prefs = InMemorySharedPreferences()
        val settings = ReaderServerSettings(prefs)
        val endpoint = ReaderServerSettings.Endpoint(ReaderOrigin.parse("https://play-only.invalid"), "tok")
        val controlsCap = ReaderNarrationControlsCapability(supportsRate = true, supportsBreakMs = true)
        val v1 = ReaderVoice("narrator", "live-n", "cpu", 24_000, true, narrationControls = controlsCap)
        val v2 = ReaderVoice("dialogue", "live-d", "cpu", 24_000, true, narrationControls = controlsCap)
        val adaptive = ReaderAdaptiveCatalog(
            live = mapOf("narrator" to v1, "dialogue" to v2),
            offline = emptyMap(),
            offlineRecipe = READER_LIVE_ONLY_OFFLINE_RECIPE,
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = v1,
            offline = null,
            adaptive = adaptive,
        )

        assertTrue(settings.saveTested(endpoint, caps, null))
        assertTrue(settings.enableNarration(endpoint))
        val plan = requireNotNull(settings.overview()?.voiceCatalog?.plan(listOf("narrator", "dialogue", "dialogue")))
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, plan))

        val available = settings.availableNarrationControlsFor(endpoint)
        assertNotNull("Play-only adaptive voices must retain live narration controls", available)
        assertTrue(available!!.supportsBreakMs)
        assertTrue(settings.setNarrationControl(endpoint, ReaderNarrationControl(breakMs = 300)))
        assertEquals(300, settings.narrationControlFor(endpoint)?.breakMs)
    }

    @Test
    fun preparedBlockEmotionGatesExplicitNarrationControlsWhileParagraphPacingAllowsThem() {
        val prefs = InMemorySharedPreferences()
        val settings = ReaderServerSettings(prefs)
        val endpoint = ReaderServerSettings.Endpoint(ReaderOrigin.parse("https://emo-ctrl.invalid"), "tok")
        val controlsCap = ReaderNarrationControlsCapability(supportsRate = true, supportsBreakMs = true)
        val voice = ReaderVoice("narrator", "live-n", "cpu", EMOTION_LAB_RATE, true, narrationControls = controlsCap)
        val offline = ReaderOfflineVoice(voice, 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
        val preparedEmotion = ReaderEmotionProfile("prepared-emo-v1", mapOf("narrator" to "live-n"))
        val capsPrepared = ReaderCapabilities(2000, voice, offline, emotion = preparedEmotion)

        assertTrue(settings.saveTested(endpoint, capsPrepared, null))
        assertTrue(settings.enableNarration(endpoint))

        // Enable controls first, then enable prepared-block Dynamic Emotions -> must trigger choice gate.
        assertTrue(settings.setNarrationControl(endpoint, ReaderNarrationControl(breakMs = 300)))
        assertEquals(300, settings.narrationControlFor(endpoint)?.breakMs)
        assertTrue(settings.setEmotion(endpoint, preparedEmotion))

        assertNull(settings.availableNarrationControlsFor(endpoint))
        assertNull(settings.narrationControlFor(endpoint))
        assertTrue(settings.needsNarrationControlsChoice(endpoint))

        // Turning off controls resolves the conflict for prepared-block Emotion.
        assertTrue(settings.setNarrationControl(endpoint, null))
        assertFalse(settings.needsNarrationControlsChoice(endpoint))

        // Paragraph-pacing Emotion remains compatible with explicit narration controls.
        val pacingEmotion = ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap())
        val capsPacing = ReaderCapabilities(2000, voice, offline, emotion = pacingEmotion)
        assertTrue(settings.saveTested(endpoint, capsPacing, endpoint))
        assertTrue(settings.setEmotion(endpoint, pacingEmotion))
        assertNotNull(settings.availableNarrationControlsFor(endpoint))
        assertTrue(settings.setNarrationControl(endpoint, ReaderNarrationControl(breakMs = 300)))
        assertEquals(300, settings.narrationControlFor(endpoint)?.breakMs)
        assertFalse(settings.needsNarrationControlsChoice(endpoint))
    }

    @Test
    fun slowSteadyArtifactDownloadSucceedsPastTenMinutesAndStalledDownloadFails() {
        val origin = ReaderOrigin.parse("https://slow-download.invalid")
        val voice = ReaderVoice("v", "r", "cpu", 24_000, true)
        val offline = ReaderOfflineVoice(voice, 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
        val caps = ReaderCapabilities(2000, voice, offline)
        val job = ReaderChapterJob(
            chapterIndex = 0,
            blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Тест.")),
            speed = 1.0f,
            capabilities = caps,
            offline = offline,
            stressify = { it },
        )

        val chunk = ByteArray(1024) { 0x2A }
        val totalChunks = 24 // 24 chunks * 30s simulated = 12 minutes (> 10 min)
        val fullBytes = ByteArray(chunk.size * totalChunks) { 0x2A }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(fullBytes).readerHex()

        var nowNs = 0L
        val slowApi = ReaderApiV1(origin, null, connect = { url ->
            ChunkedHttpsConnection(
                url = url,
                contentLength = fullBytes.size.toLong(),
                contentSha256 = expectedSha,
                body = object : InputStream() {
                    private var sent = 0
                    override fun read(): Int = throw UnsupportedOperationException()
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (sent >= totalChunks) return -1
                        nowNs += 30L * 1_000_000_000L // 30s per chunk (< 90s stall timeout)
                        val n = minOf(len, chunk.size)
                        System.arraycopy(chunk, 0, b, off, n)
                        sent++
                        return n
                    }
                },
            )
        })

        val tempDir = Files.createTempDirectory("r462-test-").toFile()
        try {
            val outFile = File(tempDir, "chapter.wav")
            slowApi.downloadChapterArtifact(
                job = job,
                artifact = ReaderChapterArtifact.WAV,
                target = outFile,
                cancel = ReaderRequestCancellation(),
                nanoTime = { nowNs },
            )
            assertEquals(fullBytes.size.toLong(), outFile.length())

            // Now simulate a 95-second stall on chunk 2 -> must fail with NETWORK.
            var stallNs = 0L
            val stalledApi = ReaderApiV1(origin, null, connect = { url ->
                ChunkedHttpsConnection(
                    url = url,
                    contentLength = fullBytes.size.toLong(),
                    contentSha256 = expectedSha,
                    body = object : InputStream() {
                        private var calls = 0
                        override fun read(): Int = throw UnsupportedOperationException()
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            calls++
                            if (calls == 1) {
                                stallNs += 10L * 1_000_000_000L
                                val n = minOf(len, chunk.size)
                                System.arraycopy(chunk, 0, b, off, n)
                                return n
                            }
                            stallNs += 95L * 1_000_000_000L // exceeds 90s stall threshold
                            val n = minOf(len, chunk.size)
                            System.arraycopy(chunk, 0, b, off, n)
                            return n
                        }
                    },
                )
            })
            val stalledOut = File(tempDir, "stalled.wav")
            val ex = assertThrows(ReaderApiException::class.java) {
                stalledApi.downloadChapterArtifact(
                    job = job,
                    artifact = ReaderChapterArtifact.WAV,
                    target = stalledOut,
                    cancel = ReaderRequestCancellation(),
                    nanoTime = { stallNs },
                )
            }
            assertEquals(ReaderApiProblem.NETWORK, ex.problem)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun liveRoleSwitchPauseCreditsPreviousSegmentBreakMs() {
        val controlsCap = ReaderNarrationControlsCapability(supportsRate = true, supportsBreakMs = true)
        val narrator = ReaderVoice("narrator", "r-n", "cpu", 24_000, true, narrationControls = controlsCap)
        val dialogue = ReaderVoice("dialogue", "r-d", "cpu", 24_000, true, narrationControls = controlsCap)
        val adaptive = ReaderAdaptiveCatalog(
            live = mapOf("narrator" to narrator, "dialogue" to dialogue),
            offline = mapOf("narrator" to narrator, "dialogue" to dialogue),
            offlineRecipe = "agg-1",
        )
        val plan = requireNotNull(adaptive.choices()?.plan(listOf("narrator", "dialogue", "dialogue")))
        val caps = ReaderCapabilities(2000, narrator, null, adaptive)

        val pcmPayload = ByteArray(480) // 240 samples of silence
        val contextual = listOf(
            PreparedStressOutputSegment(0, com.holos.reader.tts.VoiceRole.NARRATOR, "Він сказав."),
            PreparedStressOutputSegment(1, com.holos.reader.tts.VoiceRole.DIALOGUE, "Привіт!"),
        )

        fun runWithBreak(breakMs: Int?): List<Int> {
            val ctrl = breakMs?.let { ReaderNarrationControl(breakMs = it) }
            var callIndex = 0
            val api = ReaderApiV1(ReaderOrigin.parse("https://role-pause.invalid"), null, connect = { url ->
                val voice = if (callIndex++ == 0) narrator else dialogue
                val headers = buildMap {
                    put("X-Holos-Text-Mode", READER_PREPARED_TEXT_MODE)
                    put("X-Holos-Audio-Format", "pcm_s16le")
                    put("X-Holos-Sample-Rate", voice.sampleRate.toString())
                    put("X-Holos-Channels", "1")
                    put("X-Holos-Recipe", voice.recipe)
                    put("X-Holos-Voice", voice.voice)
                    if (ctrl != null) put("X-Holos-Narration-Controls-Recipe", ctrl.expectedLiveRecipe())
                }
                SimpleHttpsConnection(url, 200, "audio/pcm", pcmPayload, headers)
            })
            val pauses = mutableListOf<Int>()
            api.streamBlock(
                capabilities = caps,
                text = "Він сказав. Привіт!",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                adaptivePlan = plan,
                contextualSegments = contextual,
                narrationControl = ctrl,
                onRoleSwitchPauseMs = { pauses += it },
                onPcm = {},
            )
            return pauses
        }

        assertEquals(listOf(135), runWithBreak(null))
        assertEquals(listOf(35), runWithBreak(100))
        assertEquals(emptyList<Int>(), runWithBreak(300))
    }

    @Test
    fun livePreAudioBusyHonorsRetryAfterBeforeSucceeding() {
        val voice = ReaderVoice("narrator", "r-n", "cpu", 24_000, true)
        val caps = ReaderCapabilities(2000, voice, null)
        val pcmPayload = ByteArray(480)
        var attempts = 0
        val sleptMs = mutableListOf<Long>()
        val api = ReaderApiV1(
            origin = ReaderOrigin.parse("https://busy-prestart.invalid"),
            token = null,
            sleepMillis = { sleptMs += it },
            connect = { url ->
                attempts++
                if (attempts == 1) {
                    SimpleHttpsConnection(
                        url = url,
                        code = 503,
                        type = "application/json",
                        payload = """{"error":"synthesis_busy"}""".encodeToByteArray(),
                        extraHeaders = mapOf("Retry-After" to "1"),
                    )
                } else {
                    SimpleHttpsConnection(
                        url = url,
                        code = 200,
                        type = "audio/pcm",
                        payload = pcmPayload,
                        extraHeaders = mapOf(
                            "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                            "X-Holos-Audio-Format" to "pcm_s16le",
                            "X-Holos-Sample-Rate" to voice.sampleRate.toString(),
                            "X-Holos-Channels" to "1",
                            "X-Holos-Recipe" to voice.recipe,
                        ),
                    )
                }
            },
        )

        var frames = 0
        api.streamBlock(
            capabilities = caps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            onPcm = { frames += it.size },
        )
        assertEquals(2, attempts)
        assertEquals(240, frames)
        assertTrue("Expected Retry-After sleep >= 1000ms", sleptMs.sum() >= 1000L)
    }

    private class SimpleHttpsConnection(
        url: URI,
        private val code: Int,
        private val type: String,
        private val payload: ByteArray,
        private val extraHeaders: Map<String, String> = emptyMap(),
    ) : HttpsURLConnection(url.toURL()) {
        private val out = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = code
        override fun getContentType(): String = type
        override fun getHeaderField(name: String?): String? = when {
            "Content-Type".equals(name, ignoreCase = true) -> type
            "Content-Length".equals(name, ignoreCase = true) -> payload.size.toString()
            else -> extraHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }
        override fun getInputStream(): InputStream = ByteArrayInputStream(payload)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(payload)
        override fun getOutputStream() = out
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class ChunkedHttpsConnection(
        url: URI,
        private val contentLength: Long,
        private val contentSha256: String,
        private val body: InputStream,
    ) : HttpsURLConnection(url.toURL()) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = 200
        override fun getContentType(): String = "audio/wav"
        override fun getHeaderField(name: String?): String? = when {
            "Content-Length".equals(name, ignoreCase = true) -> contentLength.toString()
            "X-Holos-Content-SHA256".equals(name, ignoreCase = true) -> contentSha256
            "Content-Encoding".equals(name, ignoreCase = true) -> "identity"
            else -> null
        }
        override fun getInputStream(): InputStream = body
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { updates[key!!] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { updates[key!!] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { updates[key!!] = value }
            override fun putLong(key: String?, value: Long) = apply { updates[key!!] = value }
            override fun putFloat(key: String?, value: Float) = apply { updates[key!!] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { updates[key!!] = value }
            override fun remove(key: String?) = apply { updates[key!!] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in updates) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
