package com.holos.reader.remote

import android.content.Context
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsPlaybackController
import java.io.File
import java.nio.file.Files

/** Opt-in test of the same production transports, without using an actual book or saved preferences. */
internal object ReaderExternalAdaptiveInstrumentedTest {
    fun verify(context: Context, endpoint: String, legacyEndpoint: String?, stageOffline: Boolean = false, expectFlash: Boolean = false, expectCombined: Boolean = false) {
        val origin = ReaderOrigin.parse(endpoint)
        val token = File(context.filesDir, ".adaptive-fixture-token").readText().trim()
        check(token.isNotEmpty())
        val client = ReaderApiV1(origin, token, context)
        val caps = client.discover()
        val catalog = caps.adaptive?.choices()
        if (!expectFlash) checkNotNull(catalog) { "External adaptive voice catalog missing" }
        val narrator = caps.live.voice
        val other = catalog?.voices?.first { it.id != narrator }?.id
        val single = other?.let { key -> catalog?.plan(List(3) { key }) }
        val adaptive = other?.let { key -> catalog?.plan(listOf(key, narrator, key)) }
        if (!expectFlash) check(single != null && adaptive != null)
        val flash = caps.flashSr
        if (expectFlash) checkNotNull(flash) { "Verified FlashSR profile missing from the native fixture" }
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "reader-external-adaptive-").toFile()
        val blocks = listOf(
            ReaderBlock(2, BlockType.PARAGRAPH, "Оповідач підняв руку. [СИСТЕМА] Вдалий тест."),
            ReaderBlock(7, BlockType.PARAGRAPH, "[СИСТЕМА] Нагорода 3."),
        )
        try {
            if (flash != null && expectFlash) {
                var frames = 0
                for (block in ReaderExternalOfflineSeek.blocks.filter { it.isSpeakable }) {
                    check(client.streamBlock(caps, block.text, 1.15f, ReaderRequestCancellation(),
                        { it }, { true }, { true }, flashSr = flash) { frames += it.size })
                }
                check(frames > READER_FLASH_SR_RATE / 4)
                val cache = ReaderChapterCache(directory, "flash_fixture", 3, origin, 1.15f,
                    ReaderExternalOfflineSeek.blocks, flashSr = flash)
                val audio = ReaderChapterRender(client, collectDiagnostics = true) { it }.render(
                    cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                check(cache.find() == audio)
                check(OfflineAudioCache.validate(audio, listOf(0, 2))?.sampleRate == READER_FLASH_SR_RATE)
            }
            for ((label, plan) in listOfNotNull(single?.let { "alternate" to it }, adaptive?.let { "roles" to it })) {
                var frames = 0
                for (block in blocks) check(client.streamBlock(caps, block.text, 1.15f, ReaderRequestCancellation(),
                    { it }, { true }, { true }, plan) { frames += it.size })
                check(frames > 2400) { "Unexpectedly short external PCM: $label" }
                val cache = ReaderChapterCache(directory, "adaptive_fixture", 3, origin, 1.15f, blocks, plan)
                check(cache.find() == null)
                val audio = ReaderChapterRender(client, collectDiagnostics = true) { it }.render(
                    cache, ReaderRequestCancellation(), { true },
                ) { _, _, _ -> }
                check(cache.find() == audio)
                val data = checkNotNull(OfflineAudioCache.validate(audio, listOf(2, 7)))
                check(data.sampleRate == plan.offlineRate && data.totalSamples > 2400)
            }
            check(ReaderChapterCache(directory, "adaptive_fixture", 3, origin, 1.15f, blocks).find() == null)
            val jointCatalog = caps.adaptiveFlashSr?.choices()
            val jointRoles = if (expectCombined) {
                val shared = checkNotNull(jointCatalog)
                val alternate = checkNotNull(other)
                val roleIds = listOf(alternate, narrator, alternate)
                val rolePlan = checkNotNull(shared.plan(roleIds))
                val roleFlash = ReaderFlashSrProfile.fromCombined(rolePlan)
                val alternateFlash = ReaderFlashSrProfile.fromCombined(checkNotNull(shared.plan(List(3) { alternate })))
                val lab = ReaderExternalOfflineSeek.isolated(context)
                val settings = ReaderServerSettings(lab)
                val endpoint = ReaderServerSettings.Endpoint(origin, null)
                check(settings.saveTested(endpoint, caps, settings.configured()) && settings.enableNarration(endpoint))
                val local = ReaderPreferences(lab)
                local.adaptiveVoicesEnabled = false
                check(settings.chooseRemoteVoicePlan(endpoint, checkNotNull(single)))
                check(settings.availableFlashSrFor(endpoint) == alternateFlash && settings.setFlashSr(endpoint, alternateFlash))
                check(settings.chooseRemoteVoicePlan(endpoint, checkNotNull(adaptive)) && settings.flashSrFor(endpoint) == roleFlash)
                // A partial capabilities refresh must not silently drop the approved effect or the selected role voices.
                check(settings.saveTested(endpoint, caps.copy(adaptiveFlashSr = null), endpoint))
                check(settings.flashSrWasRequested(endpoint) && settings.flashSrFor(endpoint) == null)
                check(settings.remoteVoicePlan(endpoint)?.voiceIds == roleIds && !local.adaptiveVoicesEnabled)
                check(settings.saveTested(endpoint, caps, endpoint) && settings.flashSrFor(endpoint) == roleFlash)

                var alternateFrames = 0
                var roleFrames = 0
                for (block in blocks) {
                    check(client.streamBlock(caps, block.text, 1.15f, ReaderRequestCancellation(), { it }, { true },
                        { true }, flashSr = alternateFlash) { alternateFrames += it.size })
                    check(client.streamBlock(caps, block.text, 1.15f, ReaderRequestCancellation(), { it }, { true },
                        { true }, flashSr = roleFlash) { roleFrames += it.size })
                }
                check(minOf(alternateFrames, roleFrames) > READER_FLASH_SR_RATE / 4)
                val altCache = ReaderChapterCache(directory, "joint_fixture", 3, origin, 1.15f, blocks, flashSr = alternateFlash)
                val roleCache = ReaderChapterCache(directory, "joint_fixture", 3, origin, 1.15f, blocks, flashSr = roleFlash)
                check(altCache.find() == null && roleCache.find() == null)
                val altAudio = ReaderChapterRender(client, collectDiagnostics = true) { it }.render(
                    altCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                check(altCache.find() == altAudio && roleCache.find() == null)
                val roleAudio = ReaderChapterRender(client, collectDiagnostics = true) { it }.render(
                    roleCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                check(roleCache.find() == roleAudio && altAudio != roleAudio)
                check(OfflineAudioCache.validate(altAudio, listOf(2, 7))?.sampleRate == READER_FLASH_SR_RATE)
                check(OfflineAudioCache.validate(roleAudio, listOf(2, 7))?.sampleRate == READER_FLASH_SR_RATE)
                roleFlash
            } else null
            if (legacyEndpoint != null) {
                val legacyApi = ReaderApiV1(ReaderOrigin.parse(legacyEndpoint), token, context)
                val legacy = legacyApi.discover()
                check(legacy.adaptive == null && legacy.flashSr == null && legacy.adaptiveFlashSr == null && legacy.live.acceptsPreparedText)
                if (single != null || flash != null) {
                    val problem = runCatching {
                        legacyApi.streamBlock(legacy, "Тест.", 1f, ReaderRequestCancellation(), { it }, { true }, { true },
                            adaptivePlan = single.takeIf { flash == null }, flashSr = flash) {}
                    }.exceptionOrNull() as? ReaderApiException
                    check(problem?.problem == if (flash == null) ReaderApiProblem.ADAPTIVE_UNAVAILABLE else ReaderApiProblem.RECIPE_CHANGED)
                }
                var samples = 0
                check(legacyApi.streamBlock(legacy, "Тест старої версії.", 1f, ReaderRequestCancellation(), { it }, { true }, { true }) {
                    samples += it.size
                })
                check(samples > 0)
            }
            if (stageOffline) {
                // This local replay fixture does not persist the bearer credential. The submitted
                // jobs above and below still use the real authenticated lab client.
                ReaderExternalOfflineSeek.clear(context)
                val lab = ReaderExternalOfflineSeek.isolated(context)
                val settings = ReaderServerSettings(lab)
                val saved = ReaderServerSettings.Endpoint(origin, null)
                check(settings.saveTested(saved, caps, null) && settings.enableNarration(saved))
                if (jointRoles != null) {
                    check(settings.chooseRemoteVoicePlan(saved, checkNotNull(adaptive)) && settings.setFlashSr(saved, jointRoles))
                } else if (expectFlash && flash != null) {
                    check(settings.setFlashSr(saved, flash))
                } else {
                    check(settings.chooseRemoteVoicePlan(saved, checkNotNull(adaptive)))
                }
                ReaderPreferences(lab).speechSpeed = ReaderExternalOfflineSeek.SPEED
                val cache = ReaderChapterCache(
                    TtsPlaybackController.offlineDir(lab), ReaderExternalOfflineSeek.BOOK_ID, ReaderExternalOfflineSeek.CHAPTER,
                    origin, ReaderExternalOfflineSeek.SPEED, ReaderExternalOfflineSeek.blocks,
                    adaptive.takeUnless { jointRoles != null || expectFlash && flash != null }, jointRoles ?: flash.takeIf { expectFlash },
                )
                ReaderChapterRender(client, collectDiagnostics = true) { it }.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                check(cache.find() != null)
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
