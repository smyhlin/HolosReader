package com.holos.reader.remote

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.util.BoundedJson
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ReaderAdaptiveVoiceTest {
    private val lead = ReaderVoice("a", "live-a", "cpu", 24000, true)
    private val other = ReaderVoice("b", "live-b", "cpu", 24000, true)
    private val saveLead = lead.copy(recipe = "save-a")
    private val saveOther = other.copy(recipe = "save-b")
    private val catalog = ReaderAdaptiveCatalog(
        mapOf("a" to lead, "b" to other), mapOf("a" to saveLead, "b" to saveOther), "adaptive-save-r1",
    )
    private val offline = ReaderOfflineVoice(saveLead, 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
    private val caps = ReaderCapabilities(2000, lead, offline, catalog)

    @Test fun alternateSingleAndRolePlanRetainDistinctRecipesAndRejectFreshDrift() {
        val choices = checkNotNull(catalog.choices())
        assertEquals(choices, ReaderVerifiedVoiceCatalog.decode(choices.encode()))
        val single = checkNotNull(choices.plan(listOf("b", "b", "b")))
        val roles = checkNotNull(choices.plan(listOf("a", "b", "b")))
        assertNull(choices.plan(listOf("missing", "b", "b")))
        assertTrue(single.isSingle)
        assertFalse(roles.isSingle)
        assertEquals(roles, ReaderAdaptivePlan.decode(roles.encode()))
        assertNotEquals(single.cacheFingerprint, roles.cacheFingerprint)
        assertEquals(setOf("b"), single.segments("[СИСТЕМА] Нагорода 3.", 2000, false) { it }.map { it.voice }.toSet())
        val text = "Автор пише. [СИСТЕМА] Нагорода 3."
        val live = roles.segments(text, 2000, false) { it }
        val saved = roles.segments(text, 2000, true) { it }
        assertEquals(listOf("a", "b", "a"), live.map { it.voice })
        assertEquals(live.map { it.text to it.voice }, saved.map { it.text to it.voice })
        assertEquals(listOf("live-a", "live-b", "live-a"), live.map { it.recipe })
        assertEquals(listOf("save-a", "save-b", "save-a"), saved.map { it.recipe })
        assertTrue(saved.none { segment -> segment.text.any { it.isDigit() } })
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            roles.verify(caps.copy(adaptive = catalog.copy(offline = mapOf("a" to saveLead))), true)
        }.problem)
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            single.verify(caps.copy(adaptive = catalog.copy(live = mapOf("a" to lead, "b" to other.copy(recipe = "new-b")))), false)
        }.problem)
    }

    @Test fun chapterEncodesExplicitSegmentsAndIndependentVoicePlanDigest() {
        val plan = checkNotNull(catalog.choices()?.plan(listOf("a", "b", "b")))
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Оповідач 12."),
            ReaderBlock(2, BlockType.PARAGRAPH, "[СИСТЕМА] Нагорода 3."),
        )
        val job = ReaderChapterJob(5, blocks, 1.1f, caps, offline, plan) { it }
        val wire = job.body.decodeToString()
        assertTrue(wire.contains(""""adaptiveVoiceVersion":1"""))
        assertTrue(wire.contains(""""recipe":"adaptive-save-r1""""))
        assertTrue(wire.contains("""{"id":0,"segments":[{"text":"""))
        assertTrue(wire.contains(""""voice":"a","recipe":"save-a""""))
        assertTrue(wire.contains(""""voice":"b","recipe":"save-b""""))
        assertFalse(wire.contains("Оповідач 12."))
        val exact = "holos-adaptive-voice-plan-v1\n5\t0\t0\ta\tsave-a\n5\t2\t0\tb\tsave-b\n"
        assertEquals(MessageDigest.getInstance("SHA-256").digest(exact.toByteArray()).readerHex(), job.voicePlanSha256)
        assertNotEquals(job.requestSha256, job.voicePlanSha256)
    }

    @Test fun flashJobPinsThePrimaryRecipeAnd48kWithoutChangingTheRoleProtocol() {
        val flash = ReaderFlashSrProfile("a", "flash-live", "flash-save")
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Було 12 яблук."))
        val job = ReaderChapterJob(5, blocks, 1.15f, caps.copy(flashSr = flash), offline, flashSr = flash) { it }
        val wire = job.body.decodeToString()
        assertEquals(48000, job.outputSampleRate)
        assertNull(job.voicePlanSha256)
        assertEquals("flash-save", job.recipe)
        assertTrue(wire.contains(""""audioAddonVersion":1,"audioAddons":["flashsr"]"""))
        assertFalse(wire.contains(""""voice":"""))
        assertFalse(wire.contains("Було 12 яблук."))
        val primary = checkNotNull(catalog.choices()?.plan(listOf("a", "a", "a")))
        val roles = checkNotNull(catalog.choices()?.plan(listOf("a", "b", "b")))
        val alternate = checkNotNull(catalog.choices()?.plan(listOf("b", "b", "b")))
        assertTrue(readerFlashCompatible(primary, flash))
        assertFalse(readerFlashCompatible(roles, flash))
        assertFalse(readerFlashCompatible(alternate, flash))
        assertThrows(IllegalArgumentException::class.java) {
            ReaderChapterJob(5, blocks, 1f, caps.copy(flashSr = flash), offline, roles, flash) { it }
        }
    }

    @Test fun combinedSaveUses48kPerVoiceRecipesAndBothImmutableReceipts() {
        fun wireVoice(base: ReaderVoice) = base.copy(recipe = "flash-" + base.recipe, sampleRate = 48000)
        val joint = ReaderAdaptiveCatalog(catalog.live.mapValues { wireVoice(it.value) },
            catalog.offline.mapValues { wireVoice(it.value) }, "combined-save-r1")
        val selected = checkNotNull(joint.choices()?.plan(listOf("b", "a", "b")))
        val profile = ReaderFlashSrProfile.fromCombined(selected)
        assertEquals(profile, ReaderFlashSrProfile.decode(profile.encode()))
        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, "Оповідач 12."),
            ReaderBlock(2, BlockType.PARAGRAPH, "[СИСТЕМА] Нагорода 3."),
        )
        val supported = caps.copy(adaptiveFlashSr = joint)
        val job = ReaderChapterJob(5, blocks, 1.15f, supported, offline, flashSr = profile) { it }
        val config = (BoundedJson(job.body.decodeToString()).read()["config"] as Map<*, *>)
        assertEquals("combined-save-r1", config["recipe"])
        assertEquals("1", config["adaptiveVoiceVersion"].toString())
        assertEquals("1", config["audioAddonVersion"].toString())
        assertEquals(listOf("flashsr"), config["audioAddons"])
        assertEquals(48000, job.outputSampleRate)
        assertFalse(job.body.decodeToString().contains("Оповідач 12."))
        val exact = "holos-adaptive-voice-plan-v1\n5\t0\t0\tb\tflash-save-b\n5\t2\t0\ta\tflash-save-a\n"
        assertEquals(MessageDigest.getInstance("SHA-256").digest(exact.toByteArray()).readerHex(), job.voicePlanSha256)
        assertNotEquals(job.requestSha256, job.voicePlanSha256)
        val alternate = ReaderFlashSrProfile.fromCombined(checkNotNull(joint.choices()?.plan(listOf("b", "b", "b"))))
        val alternateJob = ReaderChapterJob(5, blocks, 1.15f, supported, offline, flashSr = alternate) { it }
        assertNotEquals(job.voicePlanSha256, alternateJob.voicePlanSha256)
        assertNotEquals(profile.encode(), alternate.encode())
        assertThrows(ReaderApiException::class.java) { profile.verify(caps) }
        assertEquals(ReaderApiProblem.RECIPE_CHANGED, assertThrows(ReaderApiException::class.java) {
            profile.verify(supported.copy(adaptiveFlashSr = joint.copy(offlineRecipe = "changed")), offline = true)
        }.problem)
    }
    @Test fun mixedFlashSaveBindsEachRoleAndTheParagraphPacingRecipe() {
        val supertonic = other.copy(sampleRate = 44100)
        val native = catalog.copy(live = catalog.live + ("b" to supertonic),
            offline = catalog.offline + ("b" to supertonic.copy(recipe = saveOther.recipe)))
        val roles = listOf("a", "b", "a")
        assertNull(native.choices()?.plan(roles))

        val mixedFlash = ReaderAdaptiveCatalog(
            mapOf("a" to lead.copy(recipe = "a-flashsr", sampleRate = 48000),
                "b" to supertonic.copy(recipe = "b-pcm48", sampleRate = 48000)),
            mapOf("a" to saveLead.copy(recipe = "a-flashsr-save", sampleRate = 48000),
                "b" to saveOther.copy(recipe = "b-pcm48-save", sampleRate = 48000)),
            "mixed-flash-save",
        )
        val pacing = ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap())
        val supported = caps.copy(adaptive = native, mixedFlashVoices = mixedFlash, emotion = pacing)
        val profile = ReaderFlashSrProfile.fromCombined(checkNotNull(mixedFlash.choices()?.plan(roles)))
        val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Оповідач говорить."),
            ReaderBlock(2, BlockType.PARAGRAPH, "[СИСТЕМА] Нагорода."))
        val job = ReaderChapterJob(5, blocks, 1f, supported, offline, flashSr = profile, emotionPacing = pacing) { it }
        val wire = job.body.decodeToString()
        assertEquals(48000, job.outputSampleRate)
        assertTrue(wire.contains(""""emotionPacingRecipe":"${pacing.recipe}""""))
        assertTrue(wire.contains(""""voice":"a","recipe":"a-flashsr-save""""))
        assertTrue(wire.contains(""""voice":"b","recipe":"b-pcm48-save""""))
        assertThrows(ReaderApiException::class.java) {
            ReaderChapterJob(5, blocks, 1f, supported.copy(emotion = null), offline,
                flashSr = profile, emotionPacing = pacing) { it }
        }
    }


    @Test
    fun `cache fingerprint ignores unrelated catalog aggregate changes but invalidates on selected recipe or rate change`() {
        val planCatalogA = ReaderAdaptivePlan(
            voiceIds = listOf("holos-uk", "holos-uk-f1", "holos-uk-m1"),
            liveRecipes = listOf("holos-r4", "holos-f1-r4", "holos-m1-r4"),
            offlineRecipes = listOf("holos-r4", "holos-f1-r4", "holos-m1-r4"),
            offlineRecipe = "holos-adaptive-catalog-a",
            liveRate = 24_000,
            offlineRate = 24_000,
        )
        val planCatalogB = planCatalogA.copy(offlineRecipe = "holos-adaptive-catalog-b-with-extra-family")
        val planChangedRoleRecipe = planCatalogA.copy(offlineRecipes = listOf("holos-r5", "holos-f1-r4", "holos-m1-r4"))
        val planChangedRate = planCatalogA.copy(offlineRate = 48_000)

        assertEquals(planCatalogA.cacheFingerprint, planCatalogB.cacheFingerprint)
        assertNotEquals(planCatalogA.legacyCacheFingerprint, planCatalogB.legacyCacheFingerprint)
        assertNotEquals(planCatalogA.cacheFingerprint, planChangedRoleRecipe.cacheFingerprint)
        assertNotEquals(planCatalogA.cacheFingerprint, planChangedRate.cacheFingerprint)
    }

    private fun writeMinimalWav(target: java.io.File, sampleRate: Int, speechFrames: Int, pauseMs: Int) {
        val pauseFrames = sampleRate * pauseMs / 1000
        val totalFrames = speechFrames + pauseFrames
        val dataBytes = totalFrames * 2
        val bb = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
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
        repeat(speechFrames) { bb.putShort(1000) }
        repeat(pauseFrames) { bb.putShort(0) }
        target.writeBytes(bb.array())
    }

    private fun preUpgradeLegacyPrefix(
        bookId: String,
        chapterIndex: Int,
        origin: ReaderOrigin,
        speed: Float,
        blocks: List<ReaderBlock>,
        legacyAdaptiveFingerprint: String,
    ): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        add("reader-api-v1")
        add(READER_PREPARED_TEXT_MODE)
        add(READER_PREPARATION_REVISION)
        add("adaptive-v1")
        add(legacyAdaptiveFingerprint)
        add(origin.address)
        add(speed.toString())
        for (block in blocks) {
            add(block.index.toString())
            add(block.text)
        }
        return "${bookId}_ch${chapterIndex}_${hash.digest().readerHex().take(40)}"
    }

    @Test
    fun `published on-disk adaptive WAV stays playable after unrelated catalog refresh A to B and rejects recipe or rate or origin change`() {
        val dir = kotlin.io.path.createTempDirectory("holos-r230-pub-").toFile()
        try {
            val origin = ReaderOrigin.parse("https://127.0.0.1:8443")
            val otherOrigin = ReaderOrigin.parse("https://127.0.0.1:9443")
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Синтетичний абзац для кешу."))
            val planA = checkNotNull(catalog.choices()?.plan(listOf("a", "b", "b")))
            val catalogB = catalog.copy(offlineRecipe = "adaptive-save-r2-extra-family")
            val planB = checkNotNull(catalogB.choices()?.plan(listOf("a", "b", "b")))
            val planChangedRecipe = planA.copy(offlineRecipes = listOf("save-a-v2", "save-b", "save-b"))
            val planChangedRate = planA.copy(offlineRate = 48_000)

            val cacheA = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planA)
            val cacheB = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planB)
            val cacheChangedRecipe = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planChangedRecipe)
            val cacheChangedRate = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planChangedRate)
            val cacheOtherOrigin = ReaderChapterCache(dir, "book_r230", 0, otherOrigin, 1.0f, blocks, adaptivePlan = planB)

            // Publish through the real production ReaderChapterCache.publish() path (no reflection).
            val jobA = ReaderChapterJob(0, blocks, 1.0f, caps, offline, planA) { it }
            val stageDir = java.io.File(dir, "stage").apply { mkdirs() }
            val tmpWav = java.io.File(stageDir, "staged.wav.part")
            val stagedWav = java.io.File(stageDir, "staged.wav")
            val speechFrames = 2400
            writeMinimalWav(tmpWav, sampleRate = 24_000, speechFrames = speechFrames, pauseMs = offline.pauseMs)
            val totalFrames = speechFrames + (24_000 * offline.pauseMs / 1000)
            com.holos.reader.tts.OfflineAudioCache.publishAtomically(
                tmpWav = tmpWav,
                entries = listOf(com.holos.reader.tts.OfflineAudioCache.BlockEntry(0, 0L, speechFrames.toLong())),
                sampleRate = 24_000,
                dataBytes = totalFrames * 2L,
                targetWav = stagedWav,
            )
            val published = cacheA.publish(stagedWav, jobA, checkActive = {})

            assertEquals(published, cacheA.find())
            assertEquals("Unrelated catalog B must reuse published WAV from A", published, cacheB.find())
            assertNull("Changed selected role recipe must NOT reuse old WAV", cacheChangedRecipe.find())
            assertNull("Changed output sample rate must NOT reuse old WAV", cacheChangedRate.find())
            assertNull("Different origin must NOT reuse old WAV", cacheOtherOrigin.find())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a private voice used for every role keeps downloads across catalog growth but not a precision change`() {
        val dir = kotlin.io.path.createTempDirectory("private-precision-").toFile()
        try {
            val origin = ReaderOrigin.parse("https://127.0.0.1:8443")
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Перевірка голосу."))
            val id = "private-narrator"
            val base = "holos-custom-" + "a".repeat(64)
            fun voices(precision: String): ReaderAdaptiveCatalog {
                val voice = ReaderVoice(id, "$base-$precision-r4", "ort-cpu", 24000, true)
                return ReaderAdaptiveCatalog(
                    mapOf(id to voice), mapOf(id to voice.copy(recipe = "${voice.recipe}-vt135")), "adaptive-$precision",
                )
            }
            fun plan(voices: ReaderAdaptiveCatalog) = checkNotNull(voices.choices()?.plan(List(3) { id }))
            fun cache(voices: ReaderAdaptiveCatalog) =
                ReaderChapterCache(dir, "private", 0, origin, 1f, blocks, adaptivePlan = plan(voices))

            val fp32 = voices("fp32")
            val job = ReaderChapterJob(0, blocks, 1f, caps.copy(adaptive = fp32), offline, plan(fp32)) { it }
            val temp = java.io.File(dir, "private.wav.part")
            val wav = java.io.File(dir, "private.wav")
            writeMinimalWav(temp, 24000, 2400, offline.pauseMs)
            com.holos.reader.tts.OfflineAudioCache.publishAtomically(
                tmpWav = temp, entries = listOf(com.holos.reader.tts.OfflineAudioCache.BlockEntry(0, 0, 2400)),
                sampleRate = 24000, dataBytes = (2400 + 24 * offline.pauseMs) * 2L, targetWav = wav,
            )
            val published = cache(fp32).publish(wav, job, checkActive = {})
            val expanded = fp32.copy(
                live = fp32.live + ("b" to other), offline = fp32.offline + ("b" to saveOther),
                offlineRecipe = "adaptive-expanded",
            )
            assertEquals(published, cache(expanded).find())
            assertNull(cache(voices("int8")).find())
            assertTrue(published.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pre-upgrade legacy WAV written under Catalog A stays playable after refresh to Catalog B`() {
        val dir = kotlin.io.path.createTempDirectory("holos-r230-legacy-").toFile()
        try {
            val origin = ReaderOrigin.parse("https://127.0.0.1:8443")
            val otherOrigin = ReaderOrigin.parse("https://127.0.0.1:9443")
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Дооновлений кеш розділу."))
            val planA = checkNotNull(catalog.choices()?.plan(listOf("a", "b", "b")))
            val planB = planA.copy(offlineRecipe = "adaptive-save-r2-extra-family")
            val planChangedRecipe = planA.copy(offlineRecipes = listOf("save-a-v2", "save-b", "save-b"))
            val planChangedRate = planA.copy(offlineRate = 48_000)

            // Stage a real validated WAV/idx/ready under the exact pre-#230 Catalog A filename key.
            val legacyPrefixA = preUpgradeLegacyPrefix("book_r230", 0, origin, 1.0f, blocks, planA.legacyCacheFingerprint)
            val stem = "${legacyPrefixA}${"a".repeat(40)}"
            val wav = java.io.File(dir, "$stem.wav")
            val tmpWav = java.io.File(dir, "$stem.wav.part")
            val frames = 2400
            writeMinimalWav(tmpWav, sampleRate = 24_000, speechFrames = frames, pauseMs = 0)
            com.holos.reader.tts.OfflineAudioCache.publishAtomically(
                tmpWav = tmpWav,
                entries = listOf(com.holos.reader.tts.OfflineAudioCache.BlockEntry(0, 0L, frames.toLong())),
                sampleRate = 24_000,
                dataBytes = frames * 2L,
                targetWav = wav,
            )

            // Without approved Catalog A legacy fingerprint, Catalog B alone cannot see pre-upgrade Catalog A WAV.
            assertNull(ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planB).find())

            // ReaderServerSettings derives the approved Catalog A legacy fingerprint ONLY when selected recipes & rate match.
            val approvedLegacyFp = ReaderServerSettings.legacyAdaptiveFingerprintFor(approved = planA, current = planB)
            assertEquals(planA.legacyCacheFingerprint, approvedLegacyFp)
            assertNull(ReaderServerSettings.legacyAdaptiveFingerprintFor(approved = planA, current = planChangedRecipe))
            assertNull(ReaderServerSettings.legacyAdaptiveFingerprintFor(approved = planA, current = planChangedRate))

            // With approved Catalog A legacy fingerprint passed from ReaderServerSettings, Catalog B reuses the pre-upgrade WAV.
            val cacheBWithLegacy = ReaderChapterCache(
                dir, "book_r230", 0, origin, 1.0f, blocks,
                adaptivePlan = planB,
                legacyAdaptiveFingerprint = approvedLegacyFp,
            )
            assertEquals(wav, cacheBWithLegacy.find())

            // Different origin still isolates cache even with the same legacy fingerprint.
            val cacheOtherOrigin = ReaderChapterCache(
                dir, "book_r230", 0, otherOrigin, 1.0f, blocks,
                adaptivePlan = planB,
                legacyAdaptiveFingerprint = approvedLegacyFp,
            )
            assertNull(cacheOtherOrigin.find())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun r552_combinedFlashSrCacheKeyIgnoresAggregateCatalogChurnAndSupportsLegacyLookup() {
        val dir = kotlin.io.path.createTempDirectory("r552-flashsr-cache").toFile()
        try {
            val origin = ReaderOrigin.parse("https://reader.example")
            val blocks = listOf(ReaderBlock(0, BlockType.PARAGRAPH, "Привіт світе."))
            val planA = ReaderAdaptivePlan(
                voiceIds = listOf("holos-uk", "holos-uk-speaker43", "holos-uk"),
                liveRecipes = listOf("r4-84-fsr", "r4-43-fsr", "r4-84-fsr"),
                offlineRecipes = listOf("r4-84-fsr-vt135", "r4-43-fsr-vt135", "r4-84-fsr-vt135"),
                offlineRecipe = "catalog-digest-A",
                liveRate = READER_FLASH_SR_RATE,
                offlineRate = READER_FLASH_SR_RATE,
            )
            val planB = planA.copy(offlineRecipe = "catalog-digest-B")
            val planChangedVoiceRecipe = planA.copy(
                offlineRecipes = listOf("r5-84-fsr-vt135", "r4-43-fsr-vt135", "r5-84-fsr-vt135"),
                offlineRecipe = "catalog-digest-C",
            )
            val flashA = ReaderFlashSrProfile.fromCombined(planA)
            val flashB = ReaderFlashSrProfile.fromCombined(planB)
            val flashChanged = ReaderFlashSrProfile.fromCombined(planChangedVoiceRecipe)

            // New versioned cacheKey is identical across aggregate-only catalog churn, but changes on role recipe change.
            assertEquals(flashA.cacheKey, flashB.cacheKey)
            assertNotEquals(flashA.cacheKey, flashChanged.cacheKey)
            assertNotEquals(flashA.encode(), flashB.encode())

            // 1. Pre-R552 legacy WAV saved under flashA.encode() is found under flashB when approved legacy key is provided.
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            fun add(v: String) {
                val b = v.toByteArray(Charsets.UTF_8)
                hash.update(java.nio.ByteBuffer.allocate(4).putInt(b.size).array())
                hash.update(b)
            }
            add("reader-api-v1")
            add(READER_PREPARED_TEXT_MODE)
            add(READER_PREPARATION_REVISION)
            add("flashsr-v1")
            add(flashA.encode())
            add(origin.address)
            add("1.0")
            add("0")
            add("Привіт світе.")
            val legacyPrefix = "book_r552_ch0_${hash.digest().readerHex().take(40)}"
            val legacyStem = "${legacyPrefix}${"a".repeat(40)}"
            val legacyWav = java.io.File(dir, "$legacyStem.wav")
            val tmpWav = java.io.File(dir, "$legacyStem.wav.part")
            val frames = 4800
            writeMinimalWav(tmpWav, sampleRate = READER_FLASH_SR_RATE, speechFrames = frames, pauseMs = 0)
            com.holos.reader.tts.OfflineAudioCache.publishAtomically(
                tmpWav = tmpWav,
                entries = listOf(com.holos.reader.tts.OfflineAudioCache.BlockEntry(0, 0L, frames.toLong())),
                sampleRate = READER_FLASH_SR_RATE,
                dataBytes = frames * 2L,
                targetWav = legacyWav,
            )

            val approvedLegacyKey = ReaderServerSettings.legacyFlashSrCacheKeyFor(approved = flashA, current = flashB)
            assertEquals(flashA.legacyCacheKey, approvedLegacyKey)
            assertNull(ReaderServerSettings.legacyFlashSrCacheKeyFor(approved = flashA, current = flashChanged))

            assertEquals(
                legacyWav,
                ReaderChapterCache(
                    dir, "book_r552", 0, origin, 1.0f, blocks,
                    flashSr = flashB,
                    legacyFlashSrCacheKey = approvedLegacyKey,
                ).find(),
            )
            assertNull(
                ReaderChapterCache(
                    dir, "book_r552", 0, origin, 1.0f, blocks,
                    flashSr = flashChanged,
                ).find(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r751_twoPresetAdaptiveDefaultsStayPublicWithZeroOneOrMultiplePrivateEnrollments() {
        val privateA = "holos-private-0000000000000000000000000000000a"
        val privateB = "holos-private-0000000000000000000000000000000b"
        val baseIds = listOf("holos-uk", "holos-uk-speaker43")
        val block = ReaderBlock(0, BlockType.PARAGRAPH, "[СИСТЕМА] Навичку відкрито.")

        for (enrollments in listOf(emptyList(), listOf(privateA), listOf(privateA, privateB))) {
            val allIds = baseIds + enrollments
            val liveMap = allIds.associateWith { ReaderVoice(it, "live-$it", "cpu", 24000, true) }
            val offlineMap = allIds.associateWith { ReaderVoice(it, "save-$it", "cpu", 24000, true) }
            val enrolledCatalog = ReaderAdaptiveCatalog(liveMap, offlineMap, "adaptive-save-r751")
            val choices = checkNotNull(enrolledCatalog.choices())
            val sortedGroup = choices.voices.map { it.id }

            // Confirm private IDs actually sort ahead of public presets in the real catalog.
            if (enrollments.isNotEmpty()) {
                assertTrue(isPrivateServerVoice(sortedGroup.first()))
            }

            val selected = checkNotNull(
                com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices("holos-uk", sortedGroup),
            )
            assertEquals(listOf("holos-uk", "holos-uk-speaker43", "holos-uk-speaker43"), selected)

            val plan = checkNotNull(choices.plan(selected))
            assertEquals(listOf("holos-uk-speaker43"), plan.segments(block.text, 2000, offline = false) { it }.map { it.voice })
            assertEquals(listOf("holos-uk-speaker43"), plan.segments(block.text, 2000, offline = true) { it }.map { it.voice })

            val job = ReaderChapterJob(
                chapterIndex = 1,
                blocks = listOf(block),
                speed = 1.0f,
                capabilities = caps.copy(adaptive = enrolledCatalog),
                offline = offline,
                adaptivePlan = plan,
            ) { it }
            val wire = job.body.decodeToString()
            assertTrue(wire.contains(""""voice":"holos-uk-speaker43""""))
            assertFalse(wire.contains("holos-private-"))

            // Also verify toggling on from null narrator selects public defaults.
            assertEquals(
                listOf("holos-uk", "holos-uk-speaker43", "holos-uk-speaker43"),
                com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(null, sortedGroup),
            )
        }
    }

    @Test
    fun r751_explicitPrivateNarratorAndManualAssignmentsArePreserved() {
        val privateA = "holos-private-11111111111111111111111111111111"
        val privateB = "holos-private-22222222222222222222222222222222"
        val allIds = listOf(privateA, privateB, "holos-uk", "holos-uk-speaker43")
        val enrolledCatalog = ReaderAdaptiveCatalog(
            allIds.associateWith { ReaderVoice(it, "live-$it", "cpu", 24000, true) },
            allIds.associateWith { ReaderVoice(it, "save-$it", "cpu", 24000, true) },
            "adaptive-save-r751-manual",
        )
        val choices = checkNotNull(enrolledCatalog.choices())
        val sortedGroup = choices.voices.map { it.id }

        // Explicit private narrator stays selected, while System and Dialogue stay public.
        assertEquals(
            listOf(privateA, "holos-uk", "holos-uk-speaker43"),
            com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(privateA, sortedGroup),
        )
        // Explicit private narrator with a single public preset reuses that public preset.
        assertEquals(
            listOf(privateA, "holos-uk", "holos-uk"),
            com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(privateA, listOf(privateA, "holos-uk")),
        )

        // Full 4-preset public catalog + private enrollment picks speaker78 and speaker3.
        assertEquals(
            listOf("holos-uk", "holos-uk-speaker78", "holos-uk-speaker3"),
            com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(
                null,
                listOf(privateA, "holos-uk-speaker0", "holos-uk", "holos-uk-speaker3", "holos-uk-speaker78"),
            ),
        )

        // Explicit manual assignment of private voice to System still routes in Play and Save.
        val manualPlan = checkNotNull(choices.plan(listOf("holos-uk", privateA, "holos-uk-speaker43")))
        val block = ReaderBlock(0, BlockType.PARAGRAPH, "[СИСТЕМА] Навичку відкрито.")
        assertEquals(listOf(privateA), manualPlan.segments(block.text, 2000, offline = false) { it }.map { it.voice })
        assertEquals(listOf(privateA), manualPlan.segments(block.text, 2000, offline = true) { it }.map { it.voice })
        val job = ReaderChapterJob(
            chapterIndex = 1,
            blocks = listOf(block),
            speed = 1.0f,
            capabilities = caps.copy(adaptive = enrolledCatalog),
            offline = offline,
            adaptivePlan = manualPlan,
        ) { it }
        assertTrue(job.body.decodeToString().contains(""""voice":"$privateA""""))
    }

    @Test
    fun r751_returnsNullWhenAutomaticSelectionWouldRequireUnchosenPrivateVoice() {
        val privateA = "holos-private-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val privateB = "holos-private-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

        // Only 1 public voice + 1 private voice: toggling from public narrator or null must prompt.
        assertNull(com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices("holos-uk", listOf(privateA, "holos-uk")))
        assertNull(com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(null, listOf(privateA, "holos-uk")))

        // Private-only catalog: neither null nor explicit private narrator can auto-pick an unchosen private role.
        assertNull(com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(null, listOf(privateA, privateB)))
        assertNull(com.holos.reader.ui.selectDefaultRemoteAdaptiveVoices(privateA, listOf(privateA, privateB)))
    }
}
