package com.holos.reader.remote

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.ListView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderActivity
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation for HolosReader #229:
 * Drives real ReaderActivity remote live playback against a real HolosReaderServer endpoint so
 * HolosTtsDiag emits correlated single-trace-ID stage boundaries (`remote_request`, `remote_headers`,
 * `remote_first_pcm`, `first_write`, `first_buffer`, `first_audio_frame` TTFA) while the server
 * records `/v1/diagnostics/timings`.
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

        // Ensure zero offline WAV cache so playback is guaranteed live remote.
        TtsPlaybackController.offlineDir(target).listFiles()?.forEach { it.delete() }

        val db = BookDatabase(target)
        val epubFile = File(target.filesDir, "d16_latency_$tag.epub")
        writePinnedUkrainianEpub(epubFile)
        val book = checkNotNull(db.importFromUri(Uri.fromFile(epubFile), epubFile.name)) {
            "Failed to import pinned Ukrainian EPUB"
        }

        val intent = Intent(target, ReaderActivity::class.java)
            .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as ReaderActivity
        try {
            waitUntil(12_000L, { "waiting for ReaderActivity blocks" }) {
                var ready = false
                onMain(instrumentation) {
                    val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ready = (list?.adapter?.count ?: 0) >= 2 && (list?.childCount ?: 0) >= 2
                }
                ready
            }

            val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
            val controller = controllerField.get(activity) as TtsPlaybackController
            val startMethod = ReaderActivity::class.java.getDeclaredMethod(
                "startPlaybackAt",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            val startWallMs = SystemClock.elapsedRealtime()
            onMain(instrumentation) {
                startMethod.invoke(activity, 0, false)
            }

            // Wait for AudioTrack playback head to advance > 0 (confirms TTFA / first_audio_frame).
            val playedField = TtsPlaybackController::class.java.getDeclaredField("playedSamplesAtomic").apply { isAccessible = true }
            var firstHeadMs = -1L
            var maxPlayed = 0L
            val deadline = SystemClock.uptimeMillis() + 30_000L
            while (SystemClock.uptimeMillis() < deadline) {
                val played = (playedField.get(controller) as java.util.concurrent.atomic.AtomicLong).get()
                if (played > 0L) {
                    if (firstHeadMs < 0L) firstHeadMs = SystemClock.elapsedRealtime() - startWallMs
                    if (played > maxPlayed) maxPlayed = played
                    if (played >= 24_000L) break // >= 1.0s of AudioTrack playback confirmed
                }
                Thread.sleep(30)
            }
            check(maxPlayed > 0L) { "AudioTrack playback head never advanced during live remote play" }
            Log.i(TAG, "D16_AVD_LIVE_TRACE tag=$tag firstHeadMs=$firstHeadMs maxPlayedFrames=$maxPlayed")
            onMain(instrumentation) {
                controller.stop()
            }
        } finally {
            onMain(instrumentation) {
                if (!activity.isFinishing) activity.finish()
            }
            epubFile.delete()
            db.deleteBooks(listOf(book.id))
            db.close()
        }
    }

    private fun writePinnedUkrainianEpub(target: File) {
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
                """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Holos D16 Latency Fixture</dc:title><dc:creator>Benchmark</dc:creator></metadata><manifest><item id="c0" href="ch0.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c0"/></spine></package>"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/ch0.xhtml"))
            zos.write(
                """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Тихий ранок над Дніпром приносить свіже повітря та спокійний ритм читання.</p><p>Другий абзац підтверджує стабільний потік аудіо без пропусків і затримок.</p></body></html>"""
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
