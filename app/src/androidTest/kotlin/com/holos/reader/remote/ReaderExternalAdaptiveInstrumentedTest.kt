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
    fun verify(context: Context, endpoint: String, legacyEndpoint: String?, stageOffline: Boolean = false) {
        val origin = ReaderOrigin.parse(endpoint)
        val token = File(context.filesDir, ".adaptive-fixture-token").readText().trim()
        check(token.isNotEmpty())
        val client = ReaderApiV1(origin, token, context)
        val caps = client.discover()
        val catalog = checkNotNull(caps.adaptive).choices() ?: error("External adaptive voice catalog missing")
        val narrator = caps.live.voice
        val other = catalog.voices.first { it.id != narrator }.id
        val single = checkNotNull(catalog.plan(List(3) { other }))
        val adaptive = checkNotNull(catalog.plan(listOf(other, narrator, other)))
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "reader-external-adaptive-").toFile()
        val blocks = listOf(
            ReaderBlock(2, BlockType.PARAGRAPH, "Оповідач підняв руку. [СИСТЕМА] Вдалий тест."),
            ReaderBlock(7, BlockType.PARAGRAPH, "[СИСТЕМА] Нагорода 3."),
        )
        try {
            for ((label, plan) in listOf("alternate" to single, "roles" to adaptive)) {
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
            if (legacyEndpoint != null) {
                val legacyApi = ReaderApiV1(ReaderOrigin.parse(legacyEndpoint), token, context)
                val legacy = legacyApi.discover()
                check(legacy.adaptive == null && legacy.live.acceptsPreparedText)
                val problem = runCatching {
                    legacyApi.streamBlock(legacy, "Тест.", 1f, ReaderRequestCancellation(), { it }, { true }, { true }, single) {}
                }.exceptionOrNull() as? ReaderApiException
                check(problem?.problem == ReaderApiProblem.ADAPTIVE_UNAVAILABLE)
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
                check(settings.chooseRemoteVoicePlan(saved, adaptive))
                ReaderPreferences(lab).speechSpeed = ReaderExternalOfflineSeek.SPEED
                val cache = ReaderChapterCache(
                    TtsPlaybackController.offlineDir(lab), ReaderExternalOfflineSeek.BOOK_ID, ReaderExternalOfflineSeek.CHAPTER,
                    origin, ReaderExternalOfflineSeek.SPEED, ReaderExternalOfflineSeek.blocks, adaptive,
                )
                ReaderChapterRender(client, collectDiagnostics = true) { it }.render(cache, ReaderRequestCancellation(), { true }) { _, _, _ -> }
                check(cache.find() != null)
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
