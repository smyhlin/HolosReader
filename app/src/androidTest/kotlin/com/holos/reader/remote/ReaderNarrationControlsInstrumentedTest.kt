package com.holos.reader.remote

import android.content.Context
import android.util.Log
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import java.io.File
import java.nio.file.Files

/**
 * Device-side verification of C15 negotiated `narrationControls` v1 (Server #32/#19, Reader #142):
 * - Settings persistence, partial/downgraded capability fail-closed guard (no unannounced downgrade)
 * - Real HolosReaderServer live Play + offline Save Audio with explicit `rate` and `breakMs`,
 *   longer Ukrainian paragraphs, both adaptive role assignments (Holos/Supertonic and reversed),
 *   user speed change applied once, PCM & Ogg Opus transport, identical job retry, and distinct cache identity.
 */
internal object ReaderNarrationControlsInstrumentedTest {
    private const val TAG = "HolosC15Controls"

    fun verifiesSettingsPersistenceAndNoUnannouncedDowngrade(context: Context) {
        val lab = ReaderExternalOfflineSeek.isolated(context)
        val settings = ReaderServerSettings(lab)
        settings.remove()
        val origin = ReaderOrigin.parse("https://c15-settings.example.test")
        val endpoint = ReaderServerSettings.Endpoint(origin, "c15-token")

        val fullCap = ReaderNarrationControlsCapability(
            supportsRate = true,
            rateMin = 0.5,
            rateMax = 2.0,
            supportsBreakMs = true,
            breakMinMs = 0,
            breakMaxMs = 2000,
        )
        val rateOnlyCap = ReaderNarrationControlsCapability(
            supportsRate = true,
            rateMin = 0.5,
            rateMax = 2.0,
            supportsBreakMs = false,
        )
        val changedRecipeCap = fullCap.copy(recipe = "narration-controls-v1-r2")

        fun makeVoice(id: String, recipe: String, rate: Int, cap: ReaderNarrationControlsCapability?) = ReaderVoice(
            voice = id,
            recipe = recipe,
            backend = "ort-cpu",
            sampleRate = rate,
            acceptsPreparedText = true,
            model = if (id.startsWith("supertonic")) "supertonic-3" else "holos-tts",
            supportsOggOpus = rate == 24000 || rate == 48000,
            narrationControls = cap,
        )

        fun makeCaps(cap: ReaderNarrationControlsCapability?, superCap: ReaderNarrationControlsCapability? = cap): ReaderCapabilities {
            val live = makeVoice("holos-uk", "holos-r1", 24000, cap)
            val off = ReaderOfflineVoice(live, 2, 260, 2 * 1024 * 1024, 32, 1024, 16)
            val mixedLive = mapOf(
                "holos-uk" to makeVoice("holos-uk", "holos-48-r1", 48000, cap),
                "supertonic-3-f1" to makeVoice("supertonic-3-f1", "super-48-r1", 48000, superCap),
            )
            val mixed = ReaderAdaptiveCatalog(mixedLive, mixedLive, "mixed-r1")
            return ReaderCapabilities(800, live, off, adaptive = mixed, mixedVoices = mixed)
        }

        val fullCaps = makeCaps(fullCap)
        check(settings.saveTested(endpoint, fullCaps, null))
        check(settings.enableNarration(endpoint))
        check(settings.availableNarrationControlsFor(endpoint) == fullCap)
        check(settings.narrationControlFor(endpoint) == null)
        check(!settings.needsNarrationControlsChoice(endpoint))

        val requested = ReaderNarrationControl(rateMilli = 850, breakMs = 300)
        check(settings.setNarrationControl(endpoint, requested))
        check(settings.narrationControlFor(endpoint) == requested)
        check(!settings.needsNarrationControlsChoice(endpoint))

        // Older / disabled server refresh must NOT silently drop requested controls
        check(settings.saveTested(endpoint, makeCaps(null), endpoint))
        check(settings.narrationControlWasRequested(endpoint))
        check(settings.narrationControlFor(endpoint) == null)
        check(settings.needsNarrationControlsChoice(endpoint))

        // Partial advertised set (rate only) must still block when breakMs was requested
        check(settings.saveTested(endpoint, makeCaps(rateOnlyCap), endpoint))
        check(settings.needsNarrationControlsChoice(endpoint))

        // Changed recipe must also block
        check(settings.saveTested(endpoint, makeCaps(changedRecipeCap), endpoint))
        check(settings.needsNarrationControlsChoice(endpoint))

        // Restoring full capability restores valid selection
        check(settings.saveTested(endpoint, fullCaps, endpoint))
        check(!settings.needsNarrationControlsChoice(endpoint))
        check(settings.narrationControlFor(endpoint) == requested)

        // Switching to a mixed plan where one voice lacks breakMs blocks unannounced downgrade
        val mixedChoices = checkNotNull(fullCaps.mixedVoices?.choices())
        val plan = checkNotNull(mixedChoices.plan(listOf("holos-uk", "holos-uk", "supertonic-3-f1")))
        check(settings.chooseRemoteVoicePlan(endpoint, plan))
        check(settings.saveTested(endpoint, makeCaps(fullCap, superCap = rateOnlyCap), endpoint))
        check(settings.needsNarrationControlsChoice(endpoint))

        // Explicitly clearing narration controls resolves the block
        check(settings.setNarrationControl(endpoint, null))
        check(!settings.needsNarrationControlsChoice(endpoint))
        check(settings.narrationControlFor(endpoint) == null)
        settings.remove()
        Log.i(TAG, "PASS verifiesSettingsPersistenceAndNoUnannouncedDowngrade")
    }

    fun verifiesLiveAndSaveWithRealServer(context: Context, endpointUrl: String, explicitToken: String? = null) {
        val origin = ReaderOrigin.parse(endpointUrl)
        val tokenFile = File(context.filesDir, ".c15-fixture-token")
        val token = explicitToken?.trim()?.ifEmpty { null }
            ?: if (tokenFile.isFile) tokenFile.readText().trim().ifEmpty { null } else null
        val api = ReaderApiV1(origin, token, context)
        val caps = api.discover()

        val liveNc = checkNotNull(caps.live.narrationControls) { "Server did not advertise live narrationControls" }
        val offline = checkNotNull(caps.offline) { "Server did not advertise offline Save Audio" }
        val offNc = checkNotNull(offline.voice.narrationControls) { "Server did not advertise offline narrationControls" }
        check(liveNc.version == 1 && liveNc.supportsRate && liveNc.supportsBreakMs)
        check(offNc.version == 1 && offNc.supportsRate && offNc.supportsBreakMs)
        Log.i(TAG, "CAPABILITIES live=${caps.live.voice} rate=${liveNc.rateMin}..${liveNc.rateMax} breakMs=${liveNc.breakMinMs}..${liveNc.breakMaxMs}")

        val lab = ReaderExternalOfflineSeek.isolated(context)
        val settings = ReaderServerSettings(lab)
        settings.remove()
        val ep = ReaderServerSettings.Endpoint(origin, token)
        check(settings.saveTested(ep, caps, null) && settings.enableNarration(ep))

        val control = ReaderNarrationControl(rateMilli = 850, breakMs = 300, recipe = liveNc.recipe)
        check(settings.setNarrationControl(ep, control))
        check(settings.narrationControlFor(ep) == control)

        val blocks = listOf(
            ReaderBlock(
                0,
                BlockType.PARAGRAPH,
                "Оповідач перевірив розклад на 22.08.2025 о 14:30. — Ти чуєш <break time=\"500ms\"/> цей спокійний ритм? — запитала вона.",
            ),
            ReaderBlock(
                2,
                BlockType.PARAGRAPH,
                "Другий абзац підтверджує перехід між абзацами та точну роботу му\u0301дрого диктора без повторної нормалізації.",
            ),
        )

        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "c15-live-save-").toFile()
        try {
            // 1. Default single-voice Live Play (PCM) vs Controlled Live Play (PCM) + User Speed Change (1.0 vs 1.25)
            var defaultFrames = 0
            check(
                api.streamBlock(
                    caps, blocks[0].text, 1.0f, ReaderRequestCancellation(), { it }, { true }, { true },
                    liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                ) { defaultFrames += it.size },
            )
            var controlledSlowFrames = 0
            check(
                api.streamBlock(
                    caps, blocks[0].text, 1.0f, ReaderRequestCancellation(), { it }, { true }, { true },
                    liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                    narrationControl = control,
                ) { controlledSlowFrames += it.size },
            )
            var controlledFasterUserSpeedFrames = 0
            check(
                api.streamBlock(
                    caps, blocks[0].text, 1.25f, ReaderRequestCancellation(), { it }, { true }, { true },
                    liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                    narrationControl = control,
                ) { controlledFasterUserSpeedFrames += it.size },
            )
            check(defaultFrames > 2400 && controlledSlowFrames > 2400 && controlledFasterUserSpeedFrames > 2400)
            // Faster user speed (1.25 * 0.85 = 1.0625) must produce fewer frames than 1.0 * 0.85 = 0.85
            check(controlledFasterUserSpeedFrames < controlledSlowFrames) {
                "Expected user speed 1.25 to be shorter than 1.0: $controlledFasterUserSpeedFrames vs $controlledSlowFrames"
            }
            Log.i(TAG, "LIVE_PCM default=$defaultFrames controlled_1.0=$controlledSlowFrames controlled_1.25=$controlledFasterUserSpeedFrames")

            // 2. Live Play over Ogg Opus (if advertised)
            if (caps.live.supportsOggOpus && OggOpusLiveDecoder.isOpusDecoderAvailable()) {
                var opusFrames = 0
                var observedFormat: LiveAudioFormat? = null
                check(
                    api.streamBlock(
                        caps, blocks[1].text, 1.0f, ReaderRequestCancellation(), { it }, { true }, { true },
                        liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
                        networkCost = { NetworkCost.METERED },
                        onEffectiveTransport = { observedFormat = it.format },
                        narrationControl = control,
                    ) { opusFrames += it.size },
                )
                check(opusFrames > 2400 && observedFormat == LiveAudioFormat.OGG_OPUS) {
                    "Expected Ogg Opus live playback with narrationControls: format=$observedFormat frames=$opusFrames"
                }
                Log.i(TAG, "LIVE_OPUS format=$observedFormat frames=$opusFrames")
            }

            // 3. Offline Save (PCM) with narrationControls + distinct cache identity vs default
            val controlledCache = ReaderChapterCache(dir, "c15_book", 1, origin, 1.0f, blocks, narrationControl = control)
            val defaultCache = ReaderChapterCache(dir, "c15_book", 1, origin, 1.0f, blocks, narrationControl = null)
            val savedControlled = ReaderChapterRender(
                api = api,
                collectDiagnostics = true,
                transportPolicy = { LiveTransportPolicy.HIGH_QUALITY },
            ) { it }.render(controlledCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
            check(controlledCache.find() == savedControlled)
            check(defaultCache.find() == null)
            val validatedControlled = checkNotNull(OfflineAudioCache.validate(savedControlled, listOf(0, 2)))
            check(validatedControlled.sampleRate == offline.voice.sampleRate && validatedControlled.totalSamples > 4800)
            Log.i(TAG, "SAVE_PCM samples=${validatedControlled.totalSamples} rate=${validatedControlled.sampleRate}")

            // 4. Offline Save (Ogg Opus -> local WAV) with narrationControls
            if (offline.voice.supportsOggOpus && OggOpusLiveDecoder.isOpusDecoderAvailable()) {
                val opusControl = ReaderNarrationControl(rateMilli = 1100, breakMs = 200, recipe = offNc.recipe)
                val opusCache = ReaderChapterCache(dir, "c15_book_opus", 1, origin, 1.0f, blocks, narrationControl = opusControl)
                val savedOpus = ReaderChapterRender(
                    api = api,
                    collectDiagnostics = true,
                    transportPolicy = { LiveTransportPolicy.DATA_SAVER },
                    networkCost = { NetworkCost.METERED },
                ) { it }.render(opusCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                check(opusCache.find() == savedOpus)
                val validatedOpus = checkNotNull(OfflineAudioCache.validate(savedOpus, listOf(0, 2)))
                check(validatedOpus.totalSamples > 4800)
                Log.i(TAG, "SAVE_OPUS samples=${validatedOpus.totalSamples} rate=${validatedOpus.sampleRate}")
            }

            // 5. Identical job retry (PUT /v1/jobs/<key> twice with identical payload)
            val retryJob = ReaderChapterJob(
                chapterIndex = 2,
                blocks = blocks,
                speed = 1.0f,
                capabilities = caps,
                offline = offline,
                narrationControl = control,
                stressify = { it },
            )
            try {
                api.submit(retryJob, ReaderRequestCancellation()) { true }
                api.submit(retryJob, ReaderRequestCancellation()) { true }
                Log.i(TAG, "IDEMPOTENT_RETRY job=${retryJob.id} planSha=${retryJob.narrationControlsPlanSha256}")
            } finally {
                runCatching { api.release(retryJob) }
            }

            // 6. Both adaptive role assignments (Holos narrator / Supertonic dialogue AND reversed)
            val mixedCatalog = caps.mixedVoices?.choices()
            val holosVoice = mixedCatalog?.voices?.firstOrNull { it.id.startsWith("holos-uk") }?.id
            val superVoice = mixedCatalog?.voices?.firstOrNull { it.id.startsWith("supertonic-3-") }?.id
            if (mixedCatalog != null && holosVoice != null && superVoice != null) {
                val planForward = checkNotNull(mixedCatalog.plan(listOf(holosVoice, holosVoice, superVoice)))
                val planReversed = checkNotNull(mixedCatalog.plan(listOf(superVoice, superVoice, holosVoice)))
                for ((label, plan) in listOf("holos_narrator_supertonic_dialogue" to planForward, "supertonic_narrator_holos_dialogue" to planReversed)) {
                    var liveRoleFrames = 0
                    check(
                        api.streamBlock(
                            caps, blocks[0].text, 1.0f, ReaderRequestCancellation(), { it }, { true }, { true },
                            adaptivePlan = plan,
                            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                            narrationControl = control,
                        ) { liveRoleFrames += it.size },
                    )
                    check(liveRoleFrames > 4800)
                    val roleCache = ReaderChapterCache(dir, "c15_$label", 1, origin, 1.0f, blocks, adaptivePlan = plan, narrationControl = control)
                    val roleWav = ReaderChapterRender(
                        api = api,
                        collectDiagnostics = true,
                        transportPolicy = { LiveTransportPolicy.HIGH_QUALITY },
                    ) { it }.render(roleCache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                    val roleValidated = checkNotNull(OfflineAudioCache.validate(roleWav, listOf(0, 2)))
                    check(roleValidated.sampleRate == plan.offlineRate && roleValidated.totalSamples > 4800)
                    Log.i(TAG, "ADAPTIVE_$label liveFrames=$liveRoleFrames saveSamples=${roleValidated.totalSamples} rate=${roleValidated.sampleRate}")
                }
            } else {
                Log.i(TAG, "ADAPTIVE_MIXED skipped (single-family server catalog: voices=${mixedCatalog?.voices?.map { it.id }})")
            }

            Log.i(TAG, "PASS verifiesLiveAndSaveWithRealServer")
        } finally {
            dir.deleteRecursively()
            settings.remove()
        }
    }
}
