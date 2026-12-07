package com.holos.reader.remote

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.ListView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsDiagnostics
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderActivity
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation for HolosReader #229 (hardened in Atomic IX H02/H03/H05):
 * - H02: Creates an isolated per-run EPUB fixture with a unique UUID nonce so it never collides
 *   with pre-existing library books and never sweeps `filesDir/offline_chapters`. Cleans only
 *   artifacts owned by this run on success, failure, or cancellation.
 * - H03: Snapshots only the touched preference/endpoint keys before mutation and restores them
 *   scopedly in `finally` (removing keys that did not exist before, preserving untouched keys).
 * - H05: Enforces sample-rate-derived sustained playback-head progression (`>= 1000 ms`, e.g.
 *   `>= 24,000` frames at 24 kHz or `>= 48,000` frames at 48 kHz), preserves the first positive
 *   head timestamp separately, tracks `X-Holos-Trace-Id`, and logs `remote_headers`,
 *   `remote_first_pcm`, `first_write`, and `first_audio_frame` (explicitly marked as a
 *   playback-head event, distinct from human audible onset).
 */
internal object RemoteLatencyTraceInstrumentedTest {
    private const val TAG = "D16LatencyTraceE2E"

    fun runLiveLatencyTrace(
        instrumentation: Instrumentation,
        originUrl: String,
        token: String,
        tag: String,
    ) {
        val target = instrumentation.targetContext
        val appContext = target.applicationContext
        val readerPrefsStore = appContext.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)
        val serverPrefsStore = appContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE)

        // H03: Snapshot ONLY touched keys before ANY mutation so discovery, import, or early
        // Activity failures all restore pre-existing local or unrelated server settings cleanly.
        val readerPrefsSnapshot = RemoteLatencyTraceHarness.ScopedPrefsSnapshot.capture(
            readerPrefsStore,
            RemoteLatencyTraceHarness.HOLOS_READER_PREFS_KEYS,
        )
        val serverPrefsSnapshot = RemoteLatencyTraceHarness.ScopedPrefsSnapshot.capture(
            serverPrefsStore,
            RemoteLatencyTraceHarness.READER_SERVER_PREFS_KEYS,
        )

        val fixture = RemoteLatencyTraceHarness.buildFixtureIdentity(tag)
        val epubFile = File(target.filesDir, fixture.fileName)
        var db: BookDatabase? = null
        var createdBookId: String? = null
        var activity: ReaderActivity? = null
        var controller: TtsPlaybackController? = null
        val previousObserver = TtsDiagnostics.observer
        val stageSummary = RemoteLatencyTraceHarness.LatencyTraceStageSummary()
        var primaryFailure: Throwable? = null

        try {
            val prefs = ReaderPreferences(target)
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.speechSpeed = 1.0f

            val origin = ReaderOrigin.parse(originUrl)
            val settings = ReaderServerSettings(target)
            val api = ReaderApiV1(origin, token, target)
            val caps = api.discover()
            val endpoint = ReaderServerSettings.Endpoint(origin, token, confirmedPlainLan = false)
            check(settings.saveTested(endpoint, caps, settings.configured())) { "saveTested failed" }
            check(settings.enableNarration(endpoint)) { "enableNarration failed" }
            settings.setFlashSr(endpoint, null)

            // H02: Never sweep `filesDir/offline_chapters`. Instead, create an isolated per-run
            // fixture with a unique UUID nonce so it always produces a brand-new book ID and
            // cannot collide with any pre-existing book or offline chapter cache.
            val openedDb = BookDatabase(target)
            db = openedDb
            writePinnedUkrainianEpub(epubFile, fixture)
            val imported = openedDb.importFromUriWithStatus(Uri.fromFile(epubFile), epubFile.name)
            check(imported.status == BookDatabase.ImportStatus.CREATED) {
                "Expected isolated fixture import status=CREATED, got ${imported.status} for ${fixture.fileName}"
            }
            createdBookId = imported.book.id

            TtsDiagnostics.observer = { ev -> stageSummary.record(ev) }

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, imported.book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = instrumentation.startActivitySync(intent) as ReaderActivity
            activity = launched

            waitUntil(12_000L, { "waiting for ReaderActivity blocks" }) {
                var ready = false
                onMain(instrumentation) {
                    val list = launched.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ready = (list?.adapter?.count ?: 0) >= 2 && (list?.childCount ?: 0) >= 2
                }
                ready
            }

            val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
            val activeController = controllerField.get(launched) as TtsPlaybackController
            controller = activeController
            val startMethod = ReaderActivity::class.java.getDeclaredMethod(
                "startPlaybackAt",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            val negotiatedSampleRate = caps.live.sampleRate
            val headTracker = RemoteLatencyTraceHarness.PlaybackHeadTracker(negotiatedSampleRate)

            val startWallMs = SystemClock.elapsedRealtime()
            onMain(instrumentation) {
                startMethod.invoke(launched, 0, false)
            }

            // H05: Wait for AudioTrack playback head to reach sample-rate-derived sustained
            // threshold (>= 1000 ms), preserving first positive head timestamp separately.
            val playedField = TtsPlaybackController::class.java.getDeclaredField("playedSamplesAtomic").apply { isAccessible = true }
            val deadline = SystemClock.uptimeMillis() + 30_000L
            while (SystemClock.uptimeMillis() < deadline) {
                val played = (playedField.get(activeController) as AtomicLong).get()
                val elapsedMs = SystemClock.elapsedRealtime() - startWallMs
                if (headTracker.recordSample(played, elapsedMs)) {
                    break
                }
                Thread.sleep(30)
            }

            headTracker.requireSustained()
            stageSummary.requireObservedStages()

            val effectiveSampleRate = stageSummary.negotiatedSampleRateHz.takeIf { it > 0 } ?: negotiatedSampleRate
            val playedDurationMs = RemoteLatencyTraceHarness.playedDurationMs(headTracker.maxPlayedFrames, effectiveSampleRate)
            Log.i(
                TAG,
                "D16_AVD_LIVE_TRACE tag=${fixture.safeTag} traceId=${stageSummary.traceId} " +
                    "sampleRateHz=$effectiveSampleRate requiredFrames=${headTracker.requiredFrames} " +
                    "firstHeadMs=${headTracker.firstPositiveHeadMs} firstHeadFrames=${headTracker.firstPositiveHeadFrames} " +
                    "sustainedMs=${headTracker.sustainedReachedMs} maxPlayedFrames=${headTracker.maxPlayedFrames} " +
                    "playedDurationMs=$playedDurationMs " +
                    "remoteHeadersUs=${stageSummary.remoteHeadersUs} remoteFirstPcmUs=${stageSummary.remoteFirstPcmUs} " +
                    "firstWriteUs=${stageSummary.firstWriteUs} firstAudioFrameHeadUs=${stageSummary.firstAudioFrameHeadUs} " +
                    "firstAudioFrameSignal=playback_head_gt_zero",
            )
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            TtsDiagnostics.observer = previousObserver
            runCatching {
                controller?.let { ctrl ->
                    onMain(instrumentation) { ctrl.stop() }
                }
            }
            runCatching {
                activity?.let { act ->
                    onMain(instrumentation) {
                        if (!act.isFinishing) act.finish()
                    }
                }
            }
            runCatching {
                epubFile.delete()
            }
            runCatching {
                createdBookId?.let { ownedId ->
                    db?.deleteBooks(listOf(ownedId))
                    TtsPlaybackController.offlineDir(target)
                        .listFiles { f -> f.name.startsWith("${ownedId}_") }
                        ?.forEach { it.delete() }
                }
            }
            runCatching {
                db?.close()
            }
            val serverRestored = runCatching { serverPrefsSnapshot.restore(serverPrefsStore) }.getOrDefault(false)
            val readerRestored = runCatching { readerPrefsSnapshot.restore(readerPrefsStore) }.getOrDefault(false)
            if (primaryFailure == null) {
                check(serverRestored) { "Failed to restore scoped reader_server preferences" }
                check(readerRestored) { "Failed to restore scoped holos_reader_prefs preferences" }
            }
        }
    }

    private fun writePinnedUkrainianEpub(target: File, fixture: RemoteLatencyTraceHarness.FixtureIdentity) {
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="uid">${fixture.identifierUrn}</dc:identifier><dc:title>${fixture.title}</dc:title><dc:creator>Benchmark</dc:creator></metadata><manifest><item id="c0" href="ch0.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c0"/></spine></package>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/ch0.xhtml"))
            zos.write(
                """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><!-- holos-trace-nonce:${fixture.nonce} --><p>Тихий ранок над Дніпром приносить свіже повітря та спокійний ритм читання.</p><p>Другий абзац підтверджує стабільний потік аудіо без пропусків і затримок.</p></body></html>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
        }
    }

    private fun onMain(instrumentation: Instrumentation, block: () -> Unit) {
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>()
        instrumentation.runOnMainSync {
            try {
                block()
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(15, TimeUnit.SECONDS)) { "Timed out waiting for main thread" }
        err.get()?.let { throw it }
    }

    private fun waitUntil(timeoutMs: Long, diag: () -> String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
        error("Timed out after ${timeoutMs}ms: ${diag()}")
    }
}
