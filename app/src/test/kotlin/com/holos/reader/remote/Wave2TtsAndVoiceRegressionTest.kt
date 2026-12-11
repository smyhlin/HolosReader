package com.holos.reader.remote

import android.content.SharedPreferences
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.resolveRemoteOfflineChapterFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

/**
 * Wave 2 regressions (#487, #489, #496):
 * - #487: Ordinary single-voice saved audio matches the verified offline recipe (FP32 vs INT8
 *   switch & rollback for Play + M4B, airplane-mode reuse, legacy unknown-identity separation).
 * - #489: Typed `private_voice_unavailable` / `emotion_unavailable` errors take precedence over
 *   generic Emotion Pacing limit guidance in Save Audio.
 * - #496: Controlled private-voice downloads remain playable offline after the Server voice is
 *   removed and the catalog is refreshed.
 */
class Wave2TtsAndVoiceRegressionTest {

    @Test
    fun r487_singleVoiceCacheTracksVerifiedOfflineRecipeThroughSwitchRollbackAndLegacy() {
        val dir = Files.createTempDirectory("r487-single-voice").toFile()
        try {
            val prefs = InMemoryPrefs()
            val settings = ReaderServerSettings(prefs)
            val origin = ReaderOrigin.parse("https://single-voice.test/")
            val endpoint = ReaderServerSettings.Endpoint(origin, "tok")
            val blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Перший абзац перевірки."),
                ReaderBlock(1, BlockType.PARAGRAPH, "Другий абзац перевірки."),
            )

            fun caps(recipe: String) = ReaderCapabilities(
                maxTextCodePoints = 2000,
                live = ReaderVoice("speaker84", recipe, "ort-cpu", 24_000, true),
                offline = ReaderOfflineVoice(
                    voice = ReaderVoice("speaker84", recipe, "ort-cpu", 24_000, true),
                    cacheVersion = 2,
                    pauseMs = 260,
                    maxRequestBytes = 2 * 1024 * 1024,
                    maxChapters = 16,
                    maxBlocksPerChapter = 64,
                    maxSegmentsPerBlock = 16,
                ),
            )

            fun publishSample(recipe: String, sampleValue: Short, readyLastModified: Long): File {
                val cap = caps(recipe)
                val cache = ReaderChapterCache(dir, "book", 0, origin, 1f, blocks,
                    singleVoiceProfile = ReaderSingleVoiceProfile("speaker84", recipe, 24_000))
                val wav = buildSampleWav(blocks, sampleValue)
                val job = ReaderChapterJob(0, blocks, 1f, cap, checkNotNull(cap.offline)) { it }
                val stageDir = Files.createTempDirectory(dir.toPath(), ".stage").toFile()
                return try {
                    val stagedWav = File(stageDir, "chapter.wav").apply { writeBytes(wav.wavBytes) }
                    OfflineAudioCache.indexFileFor(stagedWav).writeText(wav.idxText, Charsets.UTF_8)
                    OfflineAudioCache.readyFileFor(stagedWav).writeText(wav.readyText, Charsets.UTF_8)
                    val published = cache.publish(stagedWav, job) {}
                    assertTrue(OfflineAudioCache.readyFileFor(published).setLastModified(readyLastModified))
                    published
                } finally {
                    stageDir.deleteRecursively()
                }
            }

            // 1. Seed a legacy unknown-identity download (pre-#487, no offlineRecipe in .ready).
            val legacyWav = run {
                val legacyCache = ReaderChapterCache(dir, "book", 0, origin, 1f, blocks)
                val wav = buildSampleWav(blocks, 111)
                val tmp = File(dir, "book_ch0_legacy_seed.wav").apply { writeBytes(wav.wavBytes) }
                val legacyTarget = File(dir, "${legacyCache.let {
                    // Use the exact prefix via publish, then strip offline* metadata lines to simulate pre-#487 WAV.
                    val cap = caps("legacy-fp32")
                    val job = ReaderChapterJob(0, blocks, 1f, cap, checkNotNull(cap.offline)) { it }
                    val st = Files.createTempDirectory(dir.toPath(), ".stage").toFile()
                    val sw = File(st, "chapter.wav").apply { writeBytes(wav.wavBytes) }
                    OfflineAudioCache.indexFileFor(sw).writeText(wav.idxText, Charsets.UTF_8)
                    OfflineAudioCache.readyFileFor(sw).writeText(wav.readyText, Charsets.UTF_8)
                    val p = it.publish(sw, job) {}
                    st.deleteRecursively()
                    p.name
                }}")
                tmp.delete()
                OfflineAudioCache.readyFileFor(legacyTarget).writeText(wav.readyText, Charsets.UTF_8)
                assertTrue(OfflineAudioCache.readyFileFor(legacyTarget).setLastModified(500L))
                legacyTarget
            }

            // 2. Verify FP32 capabilities and save FP32 WAV.
            assertTrue(settings.saveTested(endpoint, caps("speaker84-holos-fp32"), null))
            assertTrue(settings.enableNarration(endpoint))
            assertEquals("speaker84-holos-fp32", settings.verifiedSingleVoiceProfile(endpoint)?.recipe)
            val fp32Wav = publishSample("speaker84-holos-fp32", 222, readyLastModified = 1_000L)

            // Current-profile Play & M4B resolver selects FP32 (NOT legacy).
            assertEquals(
                fp32Wav,
                resolveRemoteOfflineChapterFile(
                    dir, "book", 0, origin, 1f, blocks, null, null, null, null, null, null,
                    singleVoiceProfile = settings.verifiedSingleVoiceProfile(endpoint),
                ),
            )

            // 3. Switch same-origin Server to INT8 and retest -> FP32 must NOT be selected as current INT8!
            assertTrue(settings.saveTested(endpoint, caps("speaker84-holos-int8"), endpoint))
            assertEquals("speaker84-holos-int8", settings.verifiedSingleVoiceProfile(endpoint)?.recipe)
            assertNull(
                resolveRemoteOfflineChapterFile(
                    dir, "book", 0, origin, 1f, blocks, null, null, null, null, null, null,
                    singleVoiceProfile = settings.verifiedSingleVoiceProfile(endpoint),
                ),
            )
            // FP32 remains accessible as a prior download (and legacy remains intact).
            val priorOnInt8 = ReaderChapterCache(
                dir, "book", 0, origin, 1f, blocks,
                singleVoiceProfile = settings.verifiedSingleVoiceProfile(endpoint),
            ).findPreviousOrLegacy()
            assertNotNull(priorOnInt8)
            assertEquals(fp32Wav, priorOnInt8!!.wavFile)
            assertEquals("speaker84-holos-fp32", priorOnInt8.recordedProfile?.recipe)
            assertFalse(priorOnInt8.isLegacyUnknown)

            // 4. Save INT8 WAV (with newer timestamp) and verify INT8 is selected.
            val int8Wav = publishSample("speaker84-holos-int8", 333, readyLastModified = 2_000L)
            assertEquals(
                int8Wav,
                resolveRemoteOfflineChapterFile(
                    dir, "book", 0, origin, 1f, blocks, null, null, null, null, null, null,
                    singleVoiceProfile = settings.verifiedSingleVoiceProfile(endpoint),
                ),
            )

            // 5. Rollback same-origin Server to FP32 and retest: even though INT8 is newer, FP32 MUST win!
            assertTrue(settings.saveTested(endpoint, caps("speaker84-holos-fp32"), endpoint))
            val resolvedAfterRollback = resolveRemoteOfflineChapterFile(
                dir, "book", 0, origin, 1f, blocks, null, null, null, null, null, null,
                singleVoiceProfile = settings.verifiedSingleVoiceProfile(endpoint),
            )
            assertEquals(fp32Wav, resolvedAfterRollback)
            assertArrayEquals(buildSampleWav(blocks, 222).wavBytes, resolvedAfterRollback!!.readBytes())

            // 6. Airplane mode cold start (new ReaderServerSettings instance over persisted prefs, 0 network):
            //    same recipe still resolves FP32 and validates both blocks for seeking.
            val coldSettings = ReaderServerSettings(prefs)
            val coldEndpoint = checkNotNull(coldSettings.forNarration())
            val coldFile = resolveRemoteOfflineChapterFile(
                dir, "book", 0, coldEndpoint.origin, 1f, blocks, null, null, null, null, null, null,
                singleVoiceProfile = coldSettings.verifiedSingleVoiceProfile(coldEndpoint),
            )
            assertEquals(fp32Wav, coldFile)
            val validated = requireNotNull(OfflineAudioCache.validate(coldFile!!, listOf(0, 1)))
            assertEquals(2, validated.entries.size)

            // 7. Legacy download with unknown identity is never represented as a verified match for any recipe.
            assertTrue(fp32Wav.delete() && OfflineAudioCache.indexFileFor(fp32Wav).delete() && OfflineAudioCache.readyFileFor(fp32Wav).delete())
            assertTrue(int8Wav.delete() && OfflineAudioCache.indexFileFor(int8Wav).delete() && OfflineAudioCache.readyFileFor(int8Wav).delete())
            assertNull(
                resolveRemoteOfflineChapterFile(
                    dir, "book", 0, origin, 1f, blocks, null, null, null, null, null, null,
                    singleVoiceProfile = coldSettings.verifiedSingleVoiceProfile(coldEndpoint),
                ),
            )
            val legacyFallback = ReaderChapterCache(
                dir, "book", 0, origin, 1f, blocks,
                singleVoiceProfile = coldSettings.verifiedSingleVoiceProfile(coldEndpoint),
            ).findPreviousOrLegacy()
            assertNotNull(legacyFallback)
            assertEquals(legacyWav, legacyFallback!!.wavFile)
            assertNull(legacyFallback.recordedProfile)
            assertTrue(legacyFallback.isLegacyUnknown)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r489_pacedSaveErrorMessagePrioritizesTypedAvailabilityErrorsOverPacingLimits() {
        val origin = ReaderOrigin.parse("https://voice-489.test/")
        val voice = ReaderVoice("private-v1", "priv-r1", "ort-cpu", 24_000, true)
        val offline = ReaderOfflineVoice(voice, 2, 260, 2 * 1024 * 1024, 16, 64, 16)
        val capsJson = """{"apiVersion":1,"maxTextCodePoints":2000,"live":{"voice":"private-v1","recipe":"priv-r1","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]},"offline":{"voice":"private-v1","recipe":"priv-r1","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"],"cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":16,"maxBlocksPerChapter":64,"maxSegmentsPerBlock":16}}"""

        for ((errorCode, expectedProblem) in listOf(
            "private_voice_unavailable" to ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE,
            "emotion_unavailable" to ReaderApiProblem.EMOTION_UNAVAILABLE,
        )) {
            var putCalls = 0
            val api = ReaderApiV1(origin, "tok") { uri ->
                if (uri.path == "/v1/capabilities") {
                    jsonConn(uri, 200, capsJson)
                } else {
                    putCalls++
                    jsonConn(uri, 422, """{"error":"$errorCode"}""")
                }
            }
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Короткий текст."))
            val dir = Files.createTempDirectory("r489-msg").toFile()
            try {
                val cap = api.discover(ReaderRequestCancellation())
                val job = ReaderChapterJob(0, blocks, 1f, cap, offline) { it }
                val thrown = org.junit.Assert.assertThrows(ReaderApiException::class.java) {
                    api.submit(job, ReaderRequestCancellation()) { true }
                }
                assertEquals(1, putCalls)
                assertEquals(expectedProblem, thrown.problem)
                assertEquals(422, thrown.httpStatus)

                val saveErr = ReaderSaveException(ReaderSaveStage.SUBMIT, ReaderSaveProblem.API, api = thrown)
                val pacedMsg = formatRemoteSaveErrorMessage(english = true, saveErr, emotion = true)
                val unpacedMsg = formatRemoteSaveErrorMessage(english = true, saveErr, emotion = false)
                assertEquals(unpacedMsg, pacedMsg)
                if (expectedProblem == ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE) {
                    assertTrue(pacedMsg.contains("private voice is no longer available", ignoreCase = true))
                    assertTrue(pacedMsg.contains("Refresh the server catalog", ignoreCase = true))
                } else {
                    assertTrue(pacedMsg.contains("Dynamic Emotions is unavailable", ignoreCase = true))
                }
            } finally {
                dir.deleteRecursively()
            }
        }

        // Control: HTTP 413 (oversized input) and untyped 422 still surface Emotion Pacing limits when emotion = true.
        for (status in listOf(413, 422)) {
            val apiErr = ReaderApiException(ReaderApiProblem.SERVER, status)
            val saveErr = ReaderSaveException(ReaderSaveStage.SUBMIT, ReaderSaveProblem.API, api = apiErr)
            val msg = formatRemoteSaveErrorMessage(english = true, saveErr, emotion = true)
            assertTrue("HTTP $status should keep Emotion Pacing limits message", msg.contains("Emotion Pacing’s limits"))
        }
    }

    @Test
    fun r496_controlledPrivateVoiceDownloadRemainsPlayableAfterVoiceRemovalAndCatalogRefresh() {
        val dir = Files.createTempDirectory("r496-private-control").toFile()
        try {
            val prefs = InMemoryPrefs()
            val settings = ReaderServerSettings(prefs)
            val origin = ReaderOrigin.parse("https://private-voice.test/")
            val endpoint = ReaderServerSettings.Endpoint(origin, "tok")
            val blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, "Абзац один із власним голосом."),
                ReaderBlock(1, BlockType.PARAGRAPH, "Абзац два для перевірки перемотування."),
            )

            val controlsCap = ReaderNarrationControlsCapability(
                recipe = "ctrl-r1",
                supportsRate = false,
                supportsBreakMs = true,
                breakMinMs = 0,
                breakMaxMs = 1000,
            )
            val narrator = ReaderVoice("narrator", "nar-r1", "ort-cpu", 24_000, true,
                narrationControls = controlsCap)
            val privId = "holos-private-0123456789abcdef0123456789abcdef"
            val privVoice = ReaderVoice(privId, "priv-r1", "ort-cpu", 24_000, true,
                narrationControls = controlsCap)
            val offlineVoice = ReaderOfflineVoice(narrator, 2, 260, 2 * 1024 * 1024, 16, 64, 16)

            val catalogWithPrivate = ReaderAdaptiveCatalog(
                live = mapOf("narrator" to narrator, privId to privVoice),
                offline = mapOf("narrator" to narrator, privId to privVoice),
                offlineRecipe = "agg-v1",
            )
            val capsWithPrivate = ReaderCapabilities(
                maxTextCodePoints = 2000,
                live = narrator,
                offline = offlineVoice,
                adaptive = catalogWithPrivate,
            )

            assertTrue(settings.saveTested(endpoint, capsWithPrivate, null))
            assertTrue(settings.enableNarration(endpoint))
            val plan = requireNotNull(settings.overview()?.voiceCatalog?.plan(listOf("narrator", "narrator", privId)))
            assertTrue(settings.chooseRemoteVoicePlan(endpoint, plan))
            val control = ReaderNarrationControl(recipe = "ctrl-r1", breakMs = 300)
            assertTrue(settings.setNarrationControl(endpoint, control))

            // Publish a controlled WAV using the private voice plan + 300ms break.
            val cache = ReaderChapterCache(dir, "book", 0, origin, 1f, blocks,
                adaptivePlan = plan, narrationControl = control)
            val wav = buildSampleWav(blocks, 444)
            val job = ReaderChapterJob(0, blocks, 1f, capsWithPrivate, offlineVoice, adaptivePlan = plan, narrationControl = control) { it }
            val stageDir = Files.createTempDirectory(dir.toPath(), ".stage").toFile()
            val controlledWav = try {
                val sw = File(stageDir, "chapter.wav").apply { writeBytes(wav.wavBytes) }
                OfflineAudioCache.indexFileFor(sw).writeText(wav.idxText, Charsets.UTF_8)
                OfflineAudioCache.readyFileFor(sw).writeText(wav.readyText, Charsets.UTF_8)
                cache.publish(sw, job) {}
            } finally {
                stageDir.deleteRecursively()
            }

            // Delete the private voice on the Server and refresh capabilities on the same endpoint.
            val catalogWithoutPrivate = ReaderAdaptiveCatalog(
                live = mapOf("narrator" to narrator),
                offline = mapOf("narrator" to narrator),
                offlineRecipe = "agg-v2",
            )
            assertTrue(settings.saveTested(endpoint, capsWithPrivate.copy(adaptive = catalogWithoutPrivate), endpoint))
            assertNull(settings.remoteVoicePlan(endpoint))
            assertNull(settings.narrationControlFor(endpoint))
            assertEquals(control, settings.requestedNarrationControl(endpoint))

            // Cold offline start: privateCacheSelection retains both the private plan AND the approved control.
            val coldSettings = ReaderServerSettings(prefs)
            val coldEndpoint = checkNotNull(coldSettings.forNarration())
            val privateCache = checkNotNull(coldSettings.privateCacheSelection(coldEndpoint))
            assertEquals(plan, privateCache.plan)
            assertEquals(control, privateCache.narrationControl)

            val resolved = resolveRemoteOfflineChapterFile(
                offlineDir = dir,
                bookId = "book",
                chapterIndex = 0,
                origin = coldEndpoint.origin,
                speed = 1f,
                blocks = blocks,
                adaptivePlan = privateCache.plan,
                flashSr = privateCache.flash,
                emotion = privateCache.emotion,
                contextualStress = privateCache.stress,
                primaryVoice = null,
                pronunciationRevision = null,
                narrationControl = privateCache.narrationControl,
            )
            assertEquals(controlledWav, resolved)
            val validated = requireNotNull(OfflineAudioCache.validate(resolved!!, listOf(0, 1)))
            assertEquals(2, validated.entries.size)

            // Mismatched control, speed, text, or different origin/credential must miss cleanly.
            assertNull(resolveRemoteOfflineChapterFile(
                dir, "book", 0, coldEndpoint.origin, 1f, blocks, privateCache.plan, null, null, null, null, null,
                narrationControl = ReaderNarrationControl(recipe = "ctrl-r1", breakMs = 500),
            ))
            assertNull(resolveRemoteOfflineChapterFile(
                dir, "book", 0, coldEndpoint.origin, 1.25f, blocks, privateCache.plan, null, null, null, null, null,
                narrationControl = privateCache.narrationControl,
            ))
            assertNull(resolveRemoteOfflineChapterFile(
                dir, "book", 0, ReaderOrigin.parse("https://other.test/"), 1f, blocks, privateCache.plan, null, null, null, null, null,
                narrationControl = privateCache.narrationControl,
            ))
            assertNull(coldSettings.privateCacheSelection(ReaderServerSettings.Endpoint(coldEndpoint.origin, "wrong-tok")))
        } finally {
            dir.deleteRecursively()
        }
    }

    private data class SampleWavData(val wavBytes: ByteArray, val idxText: String, val readyText: String)

    private fun buildSampleWav(blocks: List<ReaderBlock>, sampleValue: Short): SampleWavData {
        val sampleRate = 24_000
        val speechFrames = 1200
        val pauseFrames = sampleRate * 260 / 1000 // 6240
        val totalFrames = blocks.size * (speechFrames + pauseFrames)
        val dataBytes = totalFrames * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".encodeToByteArray()); buf.putInt(36 + dataBytes)
        buf.put("WAVEfmt ".encodeToByteArray()); buf.putInt(16)
        buf.putShort(1); buf.putShort(1); buf.putInt(sampleRate); buf.putInt(sampleRate * 2)
        buf.putShort(2); buf.putShort(16); buf.put("data".encodeToByteArray()); buf.putInt(dataBytes)
        val idx = StringBuilder()
        var pos = 0L
        for (b in blocks) {
            idx.append(b.index).append('\t').append(pos).append('\t').append(speechFrames).append('\n')
            repeat(speechFrames) { buf.putShort(sampleValue) }
            repeat(pauseFrames) { buf.putShort(0) }
            pos += speechFrames + pauseFrames
        }
        val ready = "version=2\nsampleRate=$sampleRate\ndataBytes=$dataBytes\nblockCount=${blocks.size}\n"
        return SampleWavData(buf.array(), idx.toString(), ready)
    }

    private fun jsonConn(uri: URI, code: Int, json: String): HttpsURLConnection =
        object : HttpsURLConnection(uri.toURL()) {
            private val out = ByteArrayOutputStream()
            private val body = json.encodeToByteArray()
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun getOutputStream() = out
            override fun getResponseCode() = code
            override fun getHeaderField(name: String?): String? = when {
                "Content-Type".equals(name, true) -> "application/json"
                "Content-Length".equals(name, true) -> body.size.toString()
                else -> null
            }
            override fun getInputStream(): InputStream = ByteArrayInputStream(body)
            override fun getErrorStream(): InputStream = ByteArrayInputStream(body)
            override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getServerCertificates(): Array<Certificate> = emptyArray()
        }

    private class InMemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?) = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int) = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = data[key] as? Boolean ?: defValue
        override fun contains(key: String?) = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in updates) if (v == null) data.remove(k) else data[k] = v
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
