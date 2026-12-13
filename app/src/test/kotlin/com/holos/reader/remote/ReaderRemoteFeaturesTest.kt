package com.holos.reader.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderRemoteFeaturesTest {
    @Test fun blocksOnlyAnUnresolvedAdaptiveChoiceOnAnActiveServer() {
        assertFalse(blocksRemotePlaybackForAdaptive(false, true, false))
        assertFalse(blocksRemotePlaybackForAdaptive(true, false, false))
        assertTrue(blocksRemotePlaybackForAdaptive(true, true, false))
        assertFalse(blocksRemotePlaybackForAdaptive(true, true, true))
    }

    @Test fun mapsServerVoiceIdsToLocalCatalogKeys() {
        assertEquals("Speaker_84", remoteVoiceLocalKey("holos-uk"))
        assertEquals("Гаська Шиян", remoteVoiceLocalKey("holos-uk-haska"))
        assertEquals("Speaker_43", remoteVoiceLocalKey("holos-uk-speaker43"))
        assertEquals("M1", remoteVoiceLocalKey("supertonic-3-m1"))
        assertEquals("custom-id", remoteVoiceLocalKey("custom-id"))
    }

    @Test fun formatsServerModelInventoryWithCapabilities() {
        val holos = ReaderVoice(
            "holos-uk", "holos-fp32-speaker84-r4", "ort-cpu", 24000, true, "holos-tts", supportsOggOpus = true,
            narrationControls = ReaderNarrationControlsCapability(supportsRate = false, supportsBreakMs = true),
        )
        val supertonic = ReaderVoice("supertonic-3-m1", "supertonic-3-m1-uk-5step-prepared-r2", "supertonic-3-ort-cpu", 44100, true, "supertonic-3")
        val catalog = ReaderAdaptiveCatalog(
            live = mapOf(holos.voice to holos, supertonic.voice to supertonic),
            offline = mapOf(holos.voice to holos, supertonic.voice to supertonic),
            offlineRecipe = "adaptive-v1-test",
        )
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = holos,
            offline = ReaderOfflineVoice(holos.copy(narrationControls = null), 2, 260, 2 * 1024 * 1024, 256, 1024, 16),
            adaptive = catalog,
            mixedVoices = catalog,
            mixedFlashVoices = catalog,
            emotion = ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap()),
            contextualStress = ReaderContextualStressProfile(CONTEXTUAL_STRESS_FP32_PROFILE, "a".repeat(64)),
        )

        val en = formatServerModelInventory(caps, isEnglish = true)
        assertTrue(en.contains("Play"))
        assertTrue(en.contains("Save Audio"))
        assertTrue(en.contains("Holos FP32 · 24000 Hz"))
        assertTrue(en.contains("Supertonic 3 · 44100 Hz"))
        assertTrue(en.contains("Server Capabilities"))
        assertTrue(en.contains("Mixed-engine roles (48 kHz): available"))
        assertTrue(en.contains("FlashSR (48 kHz): available"))
        assertTrue(en.contains("Dynamic Emotions: INT8 (paragraph)"))
        assertTrue(en.contains("Contextual Stress: available"))
        assertTrue(en.contains("Ogg Opus (live stream): available"))
        assertTrue(en.contains("Live narration controls (v1): breakMs"))

        val uk = formatServerModelInventory(caps, isEnglish = false)
        assertTrue(uk.contains("Можливості сервера"))
        assertTrue(uk.contains("Змішані ролі (48 кГц): доступно"))
        assertTrue(uk.contains("Динамічні емоції: INT8 (абзац)"))
    }

    @Test fun formatsMinimalSingleVoiceServerWithoutCapabilitiesSection() {
        val holos = ReaderVoice("holos-uk", "holos-fp32-speaker84-r4", "ort-cpu", 24000, true, "holos-tts", supportsOggOpus = false)
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = holos,
            offline = null,
        )
        val en = formatServerModelInventory(caps, isEnglish = true)
        assertTrue(en.contains("Holos FP32 · 24000 Hz"))
        assertTrue(en.contains("Unavailable"))
        assertFalse(en.contains("Server Capabilities"))
    }

    @Test fun r553FormatsHolosInt8AndUnknownRecipeWithoutFalseFp32Label() {
        val int8Live = ReaderVoice("holos-uk", "holos-int8-speaker84-r4", "ort-cpu", 24000, true, model = null)
        val int8Offline = ReaderVoice("holos-uk", "holos-int8-speaker84-r4", "ort-cpu", 24000, true, model = "holos-tts")
        val supertonic = ReaderVoice("supertonic-3-m1", "supertonic-3-m1-uk-5step-prepared-r2", "supertonic-3-ort-cpu", 44100, true, "supertonic-3")
        val singleCaps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = int8Live,
            offline = ReaderOfflineVoice(int8Offline, 2, 260, 2 * 1024 * 1024, 256, 1024, 16),
        )
        for (isEn in listOf(true, false)) {
            val out = formatServerModelInventory(singleCaps, isEnglish = isEn)
            assertTrue(out.contains("Holos INT8 · 24000 Hz"))
            assertFalse(out.contains("Holos FP32"))
            assertEquals(2, Regex("Holos INT8 · 24000 Hz").findAll(out).count())
        }

        // Adaptive INT8 + Supertonic + FP16 emotion control (Dynamic Emotions precision stays independent).
        val adaptiveCatalog = ReaderAdaptiveCatalog(
            live = mapOf(int8Live.voice to int8Live, supertonic.voice to supertonic),
            offline = mapOf(int8Offline.voice to int8Offline, supertonic.voice to supertonic),
            offlineRecipe = "adaptive-v1-int8",
        )
        val adaptiveCaps = singleCaps.copy(
            adaptive = adaptiveCatalog,
            emotion = ReaderEmotionProfile("emotion-fp16-v2", mapOf(int8Live.voice to int8Live.recipe)),
        )
        val adaptiveEn = formatServerModelInventory(adaptiveCaps, isEnglish = true)
        assertTrue(adaptiveEn.contains("Holos INT8 · 24000 Hz"))
        assertTrue(adaptiveEn.contains("Supertonic 3 · 44100 Hz"))
        assertTrue(adaptiveEn.contains("Dynamic Emotions: FP16 (block)"))
        assertFalse(adaptiveEn.contains("Holos FP32"))

        // Unknown Holos recipe falls back to neutral "Holos" without claiming FP32 or INT8.
        val unknown = ReaderVoice("holos-uk", "holos-custom-speaker84-r9", "ort-cpu", 24000, true, "holos-tts")
        val unknownCaps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = unknown,
            offline = ReaderOfflineVoice(unknown, 2, 260, 2 * 1024 * 1024, 256, 1024, 16),
        )
        val unknownUk = formatServerModelInventory(unknownCaps, isEnglish = false)
        assertTrue(unknownUk.contains("Holos · 24000 Hz"))
        assertFalse(unknownUk.contains("Holos FP32"))
        assertFalse(unknownUk.contains("Holos INT8"))
    }
}
