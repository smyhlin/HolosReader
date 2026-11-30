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
            profile.verify(supported.copy(adaptiveFlashSr = joint.copy(offlineRecipe = "changed")))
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

    @Test
    fun `real on-disk adaptive WAV stays playable after unrelated catalog refresh A to B and rejects selected recipe change`() {
        val dir = kotlin.io.path.createTempDirectory("holos-r230-cache-").toFile()
        try {
            val origin = ReaderOrigin.parse("https://127.0.0.1:8443")
            val blocks = listOf(com.holos.reader.epub.ReaderBlock(0, com.holos.reader.epub.BlockType.PARAGRAPH, "Синтетичний абзац для кешу."))
            val planA = ReaderAdaptivePlan(
                voiceIds = listOf("holos-uk", "holos-uk-f1", "holos-uk-m1"),
                liveRecipes = listOf("holos-r4", "holos-f1-r4", "holos-m1-r4"),
                offlineRecipes = listOf("holos-r4", "holos-f1-r4", "holos-m1-r4"),
                offlineRecipe = "holos-adaptive-catalog-a",
                liveRate = 24_000,
                offlineRate = 24_000,
            )
            val planB = planA.copy(offlineRecipe = "holos-adaptive-catalog-b-extra-family")
            val planChanged = planA.copy(offlineRecipes = listOf("holos-r5", "holos-f1-r4", "holos-m1-r4"))

            val cacheA = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planA)
            val cacheB = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planB)
            val cacheChanged = ReaderChapterCache(dir, "book_r230", 0, origin, 1.0f, blocks, adaptivePlan = planChanged)

            // Write a minimal valid 24kHz mono PCM16 WAV + .idx + .ready under Catalog A's cache prefix
            val prefixField = ReaderChapterCache::class.java.getDeclaredField("prefix").apply { isAccessible = true }
            val prefixA = prefixField.get(cacheA) as String
            val stem = "${prefixA}${"0".repeat(39)}1"
            val wav = java.io.File(dir, "$stem.wav")
            val tmpWav = java.io.File(dir, "$stem.wav.part")
            val frames = 2400
            val dataBytes = frames * 2
            val bb = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray(Charsets.US_ASCII))
            bb.putInt(36 + dataBytes)
            bb.put("WAVE".toByteArray(Charsets.US_ASCII))
            bb.put("fmt ".toByteArray(Charsets.US_ASCII))
            bb.putInt(16)
            bb.putShort(1)
            bb.putShort(1)
            bb.putInt(24_000)
            bb.putInt(48_000)
            bb.putShort(2)
            bb.putShort(16)
            bb.put("data".toByteArray(Charsets.US_ASCII))
            bb.putInt(dataBytes)
            repeat(frames) { bb.putShort(1000) }
            tmpWav.writeBytes(bb.array())
            com.holos.reader.tts.OfflineAudioCache.publishAtomically(
                tmpWav = tmpWav,
                entries = listOf(com.holos.reader.tts.OfflineAudioCache.BlockEntry(0, 0L, frames.toLong())),
                sampleRate = 24_000,
                dataBytes = dataBytes.toLong(),
                targetWav = wav,
            )

            assertEquals(wav, cacheA.find())
            assertEquals("Unrelated catalog B must reuse validated WAV from A", wav, cacheB.find())
            assertEquals("Changed selected role recipe must NOT reuse old WAV", null, cacheChanged.find())
        } finally {
            dir.deleteRecursively()
        }
    }
}
