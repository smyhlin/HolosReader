package com.holos.reader.remote

import android.content.SharedPreferences
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.resolveRemoteOfflineChapterFile
import com.holos.reader.util.BoundedJson
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
        assertTrue(handle.commitWith({ true }) {})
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
        fun serializedBlock(job: ReaderChapterJob): Map<*, *> {
            val chapters = BoundedJson(job.body.decodeToString()).read()["chapters"] as List<*>
            return (((chapters.single() as Map<*, *>)["blocks"] as List<*>).single() as Map<*, *>)
        }

        val segments = (serializedBlock(jobWithBreak)["segments"] as List<*>).map { it as Map<*, *> }
        assertEquals(listOf("Перше речення.", "Друге речення."), segments.map { it["text"] })
        assertEquals(listOf("300", "300"), segments.map {
            (it["narrationControl"] as Map<*, *>)["breakMs"].toString()
        })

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
        val coalesced = serializedBlock(jobNoBreak)
        assertNull(coalesced["segments"])
        assertEquals(block.text, coalesced["text"])
        assertEquals("1.1", (coalesced["narrationControl"] as Map<*, *>)["rate"].toString())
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
        val control = ReaderNarrationControl(breakMs = 300)
        assertTrue(settings.setNarrationControl(endpoint, control))
        val plan = requireNotNull(settings.overview()?.voiceCatalog?.plan(listOf("narrator", "dialogue", "dialogue")))
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, plan))

        val available = settings.availableNarrationControlsFor(endpoint)
        assertNotNull("Play-only adaptive voices must retain live narration controls", available)
        assertTrue(available!!.supportsBreakMs)
        assertFalse(plan.supportsOffline)
        assertEquals(control, settings.narrationControlFor(endpoint))
    }

    @Test
    fun pairedEndpointKeepsLiveApprovalAcrossCompatibleVoicesButNotIncompatibleProfiles() {
        val settings = ReaderServerSettings(InMemorySharedPreferences())
        val endpoint = ReaderServerSettings.Endpoint(ReaderOrigin.parse("https://paired.invalid"), "tok")
        val supportsBoth = ReaderNarrationControlsCapability(supportsRate = true, supportsBreakMs = true)
        val rateOnly = supportsBoth.copy(supportsBreakMs = false)
        val narrator = ReaderVoice("narrator", "dry-n", "cpu", 24_000, true, narrationControls = supportsBoth)
        val dialogue = narrator.copy(voice = "dialogue", recipe = "dry-d",
            narrationControls = supportsBoth.copy(breakMaxMs = 400))
        val incompatible = narrator.copy(voice = "different", recipe = "dry-different",
            narrationControls = supportsBoth.copy(recipe = "other-controls"))
        val liveVoices = listOf(narrator, dialogue, incompatible).associateBy { it.voice }
        val offlineVoices = liveVoices.mapValues { (_, voice) ->
            voice.copy(recipe = "save-${voice.voice}", narrationControls = rateOnly)
        }
        val offline = ReaderOfflineVoice(offlineVoices.getValue(narrator.voice), 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
        val flashVoice = narrator.copy(recipe = "flash-live-n", sampleRate = READER_FLASH_SR_RATE, narrationControls = rateOnly)
        val flashOffline = flashVoice.copy(recipe = "flash-save-n")
        val flashDialogue = dialogue.copy(recipe = "flash-live-d", sampleRate = READER_FLASH_SR_RATE)
        val combined = ReaderAdaptiveCatalog(
            listOf(flashVoice, flashDialogue).associateBy { it.voice },
            listOf(flashOffline, flashDialogue.copy(recipe = "flash-save-d")).associateBy { it.voice },
            "adaptive-flash-agg",
        )
        // The same voice ID is also advertised in a different catalog. Its limits must not
        // hide a control on the dry adaptive route or make it available under FlashSR.
        val mixed = ReaderAdaptiveCatalog(
            liveVoices + (narrator.voice to narrator.copy(narrationControls = rateOnly)),
            offlineVoices, "mixed-agg",
        )
        val capabilities = ReaderCapabilities(
            2000, narrator, offline, adaptive = ReaderAdaptiveCatalog(liveVoices, offlineVoices, "adaptive-agg"),
            flashSr = ReaderFlashSrProfile(narrator.voice, flashVoice.recipe, flashOffline.recipe),
            flashSrLiveVoice = flashVoice, flashSrOfflineVoice = flashOffline, mixedVoices = mixed,
            adaptiveFlashSr = combined,
        )

        assertTrue(settings.saveTested(endpoint, capabilities, null))
        assertTrue(settings.enableNarration(endpoint))
        val control = ReaderNarrationControl(breakMs = 300)
        assertTrue(settings.setNarrationControl(endpoint, control))
        assertEquals(control, settings.narrationControlFor(endpoint))
        assertTrue(settings.setFlashSr(endpoint, requireNotNull(settings.availableFlashSrFor(endpoint))))
        assertTrue(settings.needsNarrationControlsChoice(endpoint))
        assertEquals(control, settings.requestedNarrationControl(endpoint))
        assertTrue(settings.setFlashSr(endpoint, null))

        val pairedPlan = requireNotNull(settings.remotePlanFor(listOf("narrator", "dialogue", "dialogue")))
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, pairedPlan))
        assertTrue(pairedPlan.supportsOffline)
        assertEquals(400, settings.availableNarrationControlsFor(endpoint)?.breakMaxMs)
        assertEquals(control, settings.narrationControlFor(endpoint))
        val combinedFlash = requireNotNull(settings.availableFlashSrFor(endpoint))
        assertEquals(pairedPlan.voiceIds, combinedFlash.combinedPlan?.voiceIds)
        assertTrue(settings.setFlashSr(endpoint, combinedFlash))
        assertTrue(settings.needsNarrationControlsChoice(endpoint))
        assertTrue(settings.setFlashSr(endpoint, null))
        assertEquals(control, settings.narrationControlFor(endpoint))

        val incompatiblePlan = requireNotNull(settings.remotePlanFor(listOf("different", "different", "different")))
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, incompatiblePlan))
        assertTrue(settings.needsNarrationControlsChoice(endpoint))
        assertNull(settings.narrationControlFor(endpoint))
        assertEquals(control, settings.requestedNarrationControl(endpoint))
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, pairedPlan))
        assertEquals(control, settings.narrationControlFor(endpoint))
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

        val control = ReaderNarrationControl(breakMs = 300)
        // Emotion first: the unsupported control cannot become active before an explicit switch.
        assertTrue(settings.setEmotion(endpoint, preparedEmotion))
        assertFalse(settings.setNarrationControl(endpoint, control))
        assertFalse(settings.hasPreparedBlockNarrationConflict(endpoint))
        assertTrue(settings.setEmotion(endpoint, null))

        // Controls first: keep the approval but require a choice before using the prepared route.
        assertTrue(settings.setNarrationControl(endpoint, control))
        assertEquals(300, settings.narrationControlFor(endpoint)?.breakMs)
        assertTrue(settings.setEmotion(endpoint, preparedEmotion))

        assertNull(settings.availableNarrationControlsFor(endpoint))
        assertNull(settings.narrationControlFor(endpoint))
        assertTrue(settings.needsNarrationControlsChoice(endpoint))
        assertTrue(settings.hasPreparedBlockNarrationConflict(endpoint))
        assertEquals(control, settings.requestedNarrationControl(endpoint))

        assertTrue(settings.setEmotion(endpoint, null))
        assertEquals(control, settings.narrationControlFor(endpoint))
        assertTrue(settings.setEmotion(endpoint, preparedEmotion))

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
    fun preparedBlockCacheCannotSatisfyAnExplicitControl() {
        val origin = ReaderOrigin.parse("https://cached-emotion.invalid")
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Кешоване мовлення."))
        val profile = ReaderEmotionProfile("prepared-emo-v1", mapOf("narrator" to "live-n"))
        val directory = Files.createTempDirectory("controlled-emotion-cache").toFile()
        try {
            val cache = ReaderEmotionCache(directory, "book", 0, origin, 1000, blocks, profile, null, "narrator", null)
            val stage = cache.stage()
            val frames = 1 + EMOTION_LAB_BLOCK_PAUSE_FRAMES
            val data = ByteBuffer.allocate(44 + 2 * frames).order(ByteOrder.LITTLE_ENDIAN)
            data.put("RIFF".encodeToByteArray()).putInt(36 + 2 * frames)
            data.put("WAVEfmt ".encodeToByteArray()).putInt(16)
            data.putShort(1).putShort(1).putInt(EMOTION_LAB_RATE).putInt(EMOTION_LAB_RATE * 2)
            data.putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(2 * frames)
            val raw = File(stage, "draft.wav").apply { writeBytes(data.array()) }
            val staged = File(stage, "chapter.wav")
            OfflineAudioCache.publishAtomically(raw, listOf(OfflineAudioCache.BlockEntry(0, 0, 1)),
                EMOTION_LAB_RATE, 2L * frames, staged)
            val ready = cache.publish(staged, "a".repeat(64)) {}

            fun find(control: ReaderNarrationControl?) = resolveRemoteOfflineChapterFile(
                offlineDir = directory, bookId = "book", chapterIndex = 0, origin = origin, speed = 1f, blocks = blocks,
                adaptivePlan = null, flashSr = null, emotion = profile, contextualStress = null, primaryVoice = "narrator",
                pronunciationRevision = null, narrationControl = control,
            )
            assertEquals(ready, find(null))
            assertNull(find(ReaderNarrationControl(breakMs = 300)))
        } finally {
            directory.deleteRecursively()
        }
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
