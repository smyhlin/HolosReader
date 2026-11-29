package com.holos.reader.remote

import android.content.Context
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.OfflineAudioCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.UUID

/** Synthetic, opt-in emulator fixture. Nothing in the experiment changes saved Reader settings. */
internal object ReaderExternalEmotionLab {
    private val profile = ReaderEmotionProfile.research
    private const val A = "holos-uk"
    private const val B = "holos-uk-speaker43"
    private fun segment(text: String, voice: String, sentenceEnd: Boolean = false) =
        ReaderEmotionSegment(text, voice, profile.voices.getValue(voice), sentenceEnd)
    private fun id() = UUID.randomUUID().toString().replace("-", "")
    private fun <T> awaitBusy(f: () -> T): T {
        val end = System.nanoTime() + 5L * 1_000_000_000L
        while (true) {
            try { return f() } catch (ex: ReaderApiException) {
                if (ex.problem != ReaderApiProblem.BUSY || System.nanoTime() >= end) throw ex
                Thread.sleep(100)
            }
        }
    }

    fun verify(context: Context, endpoint: String) {
        val origin = ReaderOrigin.parse(endpoint)
        check(origin.uri.host == "10.0.2.2")
        val token = File(context.filesDir, ".emotion-fixture-token").readText().trim()
        val client = ReaderEmotionClient(origin, token, profile)
        client.discover(ReaderRequestCancellation())
        val ordinary = ReaderApiV1(origin, token, context)
        val caps = ordinary.discover()
        check(caps.live.acceptsPreparedText)
        val golden = listOf(
            ReaderEmotionBlock(0, 7, 1150, "reader-prepared-test-r1", profile,
                listOf(segment("Мені́ було́ ду́же стра́шно.", A, true), segment("Я пові́льно відчини́в две́рі.", B), segment("Там ніхто́ не говори́в.", A))),
            ReaderEmotionBlock(2, 8, 1150, "reader-prepared-test-r1", profile,
                listOf(segment("Я таки́й ра́дий, що ти прийшо́в!", B, true), segment("Наре́шті поба́чили со́нце. У дру́гому ро́ці.", A))),
        )
        val expectedPcm = listOf("e3e1999e3db65219dbe4431102ebc6e28efff3a54925b1fb9b9f0afc837d0988",
            "c22030f80e036c9dd8e9fc85573b304e2fea138986ac02f1cb447f4d3a2fe8d1")
        val job = ReaderEmotionJob(id(), golden)
        check(job.requestHash == "e21649661353cdba6f3a5f79f4da1c97fc69bda91e88eb811d79e6b8af058e5d")
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "emotion-pair-test-").toFile()
        try {
            val play = golden.mapIndexed { index, block ->
                val output = ByteArrayOutputStream()
                val decision = awaitBusy { client.play(block, ReaderRequestCancellation(), { true }) { output.write(it) } }
                val bytes = output.toByteArray()
                check(hashEmotion(bytes) == expectedPcm[index])
                decision to bytes
            }
            val first = runCatching { client.submit(job, ReaderRequestCancellation(), { true }) }.exceptionOrNull()
            check((first as? ReaderApiException)?.problem == ReaderApiProblem.BUSY) { "Expected the synthetic first-503 gate" }
            awaitBusy { client.submit(job, ReaderRequestCancellation(), { true }) }
            val deadline = System.nanoTime() + 50L * 1_000_000_000L
            var finished: ReaderEmotionClient.Status.Finished? = null
            while (finished == null) {
                check(System.nanoTime() < deadline)
                when (val status = client.progress(job, ReaderRequestCancellation(), { true })) {
                    is ReaderEmotionClient.Status.Finished -> finished = status
                    is ReaderEmotionClient.Status.Processing -> {
                        check(directory.listFiles().orEmpty().isEmpty())
                        Thread.sleep(80)
                    }
                    is ReaderEmotionClient.Status.Stopped -> error("Paired job stopped")
                }
            }
            check(finished.receipt.sha256 == "19043c5940e031efea5738a5127d6805b4eac21dff2f0224309dbe1053775305")
            check(finished.receipt.decisions == play.map { it.first })
            val committed = client.download(finished, directory, ReaderRequestCancellation(), { true })
            check(directory.listFiles().orEmpty().single() == committed)
            for ((i, block) in golden.withIndex()) {
                val wav = File(File(committed, block.chapter.toString()), "chapter.wav")
                val inspected = checkNotNull(OfflineAudioCache.validate(wav, listOf(block.block)))
                val payload = wav.readBytes().copyOfRange(44, wav.length().toInt())
                check(inspected.sampleRate == 24000 && payload.copyOfRange(0, play[i].second.size).contentEquals(play[i].second))
                check(payload.size - play[i].second.size == EMOTION_LAB_BLOCK_PAUSE_FRAMES * 2 &&
                    payload.copyOfRange(play[i].second.size, payload.size).all { it == 0.toByte() })
            }
            client.submit(job, ReaderRequestCancellation(), { true })
            val bad = ReaderEmotionJob(id(), listOf(golden[0],
                ReaderEmotionBlock(2, 9, 1150, "reader-prepared-test-r1", profile, listOf(segment("Not Ukrainian.", A)))))
            try {
                client.submit(bad, ReaderRequestCancellation(), { true })
                val stopAt = System.nanoTime() + 35L * 1_000_000_000L
                while (true) {
                    check(System.nanoTime() < stopAt)
                    check(directory.listFiles().orEmpty().single() == committed)
                    when (val status = client.progress(bad, ReaderRequestCancellation(), { true })) {
                        is ReaderEmotionClient.Status.Stopped -> { check(status.state == "failed"); break }
                        is ReaderEmotionClient.Status.Processing -> Thread.sleep(80)
                        is ReaderEmotionClient.Status.Finished -> error("Failed second chapter must never publish")
                    }
                }
            } finally { runCatching { client.release(bad, ReaderRequestCancellation()) } }
            val actual = ReaderEmotionBlock.prepare(3, 0, 1150, profile, listOf(
                ReaderEmotionRawPart("На́ш старий за́мок стояв 12 років.", A, true),
                ReaderEmotionRawPart("Невже це правда?", B, false),
            ), UkrainianStressifier(null))
            check(actual.segments.none { it.text.any(Char::isDigit) })
            check(actual.segments.first().text.contains("за́мок"))
            check(actual.segments.count { it.sentenceEnd } == 1)
            var frames = 0
            awaitBusy { client.play(actual, ReaderRequestCancellation(), { true }) { frames += it.size / 2 } }
            check(frames > 1000)
            var abort = false
            val stop = ReaderRequestCancellation { abort }
            val cancelled = runCatching {
                awaitBusy { client.play(golden[0], stop, { true }) { abort = true; stop.disconnect() } }
            }.exceptionOrNull()
            check(cancelled is InterruptedIOException)
            awaitBusy {
                var ordinaryFrames = 0
                check(ordinary.streamBlock(caps, "Там ніхто́ не говори́в.", 1.1f, ReaderRequestCancellation(),
                    { it }, { true }, { true }) { ordinaryFrames += it.size })
                check(ordinaryFrames > 1000)
            }
            val dryPlan = checkNotNull(caps.adaptive?.choices()?.plan(List(3) { B }))
            val standaloneFlash = checkNotNull(caps.flashSr)
            val combinedFlash = ReaderFlashSrProfile.fromCombined(
                checkNotNull(caps.adaptiveFlashSr?.choices()?.plan(List(3) { B })),
            )
            fun verifyOrdinary(plan: ReaderAdaptivePlan?, flash: ReaderFlashSrProfile?) {
                var pcm = 0
                awaitBusy {
                    check(ordinary.streamBlock(caps, "Там ніхто́ не говори́в.", 1.1f, ReaderRequestCancellation(),
                        { it }, { true }, { true }, adaptivePlan = plan, flashSr = flash) { pcm += it.size })
                }
                check(pcm > 1000)
            }
            verifyOrdinary(dryPlan, null)
            verifyOrdinary(null, standaloneFlash)
            verifyOrdinary(null, combinedFlash)
        } finally {
            runCatching { client.release(job, ReaderRequestCancellation()) }
            directory.deleteRecursively()
        }
    }
}
