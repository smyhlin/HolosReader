package com.holos.reader.ui

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.holos.reader.epub.BookDatabase
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.test.SharedPrefsSnapshot
import java.io.File
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference

object PrivateVoiceUploadInstrumentedTests {
    fun teardownCancelsBlockedProviderBeforeRelease(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val app = context.applicationContext as Application
        val savedServer = SharedPrefsSnapshot.capture(context, "reader_server")
        val settings = ReaderServerSettings(context)
        val db = BookDatabase(context)
        val source = File.createTempFile("voice-reader-", ".txt", context.cacheDir)
        val wav = File.createTempFile("voice-reader-", ".wav", context.cacheDir)
        var bookId: String? = null
        var reader: ReaderActivity? = null
        try {
            settings.remove()
            source.writeText("Private voice cancellation\n\nA local reading fixture: ${source.name}")
            val book = db.importFromUri(Uri.fromFile(source), source.name, mimeType = "text/plain")
            bookId = book.id
            val sample = wave()
            wav.writeBytes(sample)
            LoopbackPrivateVoiceEndpoint(instrumentation.context).use { mock ->
                val endpoint = ReaderServerSettings.Endpoint(mock.origin, mock.token)
                val capabilities = ReaderApiV1(endpoint.origin, endpoint.token).discover()
                check(settings.saveTested(endpoint, capabilities, null))
                check(settings.enableNarration(endpoint))
                val selection = checkNotNull(settings.selectVoiceEnrollment(endpoint, checkNotNull(capabilities.voiceEnrollment)))
                val uri = Uri.parse("content://${context.packageName}.test-private-voice/${wav.name}")

                fun startReader(): ReaderActivity = instrumentation.startActivitySync(
                    Intent(context, ReaderActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id),
                ) as ReaderActivity

                fun approve(activity: ReaderActivity): ReaderPrivateVoiceUi {
                    var ui: ReaderPrivateVoiceUi? = null
                    onMain(instrumentation) {
                        val sheet = field(activity, "audioSheet") as AudioSheetController
                        // Supply the picker result while still going through Reader's normal disclosure and Upload button.
                        sheet.restorePendingPrivateVoicePickerState(selection.encode())
                        sheet.onPrivateVoiceSample(uri)
                        ui = (field(sheet, "privateVoiceUi\$delegate") as Lazy<*>).value as ReaderPrivateVoiceUi
                    }
                    clickUpload(instrumentation, AppStrings.t(activity, "Надіслати", "Upload"))
                    return checkNotNull(ui)
                }

                for (stall in listOf(BlockingPrivateVoiceProvider.Stall.OPEN, BlockingPrivateVoiceProvider.Stall.READ)) {
                    val activity = startReader()
                    reader = activity
                    val gate = BlockingPrivateVoiceProvider.Gate(wav, stall)
                    BlockingPrivateVoiceProvider.gate = gate
                    val recreate = stall == BlockingPrivateVoiceProvider.Stall.READ
                    val lifecycle = ReaderTeardown(activity)
                    app.registerActivityLifecycleCallbacks(lifecycle)
                    lateinit var ui: ReaderPrivateVoiceUi
                    var teardownPosted = false
                    try {
                        ui = approve(activity)
                        check(gate.entered.await(8, SECONDS)) { "WAV provider did not reach stalled $stall" }
                        check(gate.worker !== Looper.getMainLooper().thread) { "WAV provider ran on the main thread" }
                        check(mock.putCount.get() == 0) { "WAV was uploaded before preparation completed" }
                        lateinit var request: ReaderRequestCancellation
                        onMain(instrumentation) {
                            val active = checkNotNull(field(ui, "activeTransfer"))
                            request = field(active, "request") as ReaderRequestCancellation
                            request.check()
                            // Post separately so a regression cannot block this instrumentation thread before it releases the provider.
                            Handler(Looper.getMainLooper()).post { if (recreate) activity.recreate() else activity.finish() }
                            teardownPosted = true
                        }
                        check(lifecycle.destroyed.await(6, SECONDS)) { "Reader teardown waited for provider $stall" }
                        if (recreate) {
                            check(lifecycle.resumed.await(6, SECONDS)) { "Replacement Reader waited for provider $stall" }
                            reader = checkNotNull(lifecycle.replacement.get())
                        } else {
                            reader = null
                        }
                        check(settings.isVoiceEnrollmentAllowed(selection)) { "Server consent should still be current" }
                        check(runCatching { request.check() }.exceptionOrNull() is InterruptedIOException) {
                            "Request cancellation was not observable with provider $stall still blocked"
                        }
                        check(gate.worker.isAlive && gate.release.count == 1L)
                    } finally {
                        gate.release.countDown()
                        if (recreate && teardownPosted) lifecycle.resumed.await(6, SECONDS)
                        app.unregisterActivityLifecycleCallbacks(lifecycle)
                        lifecycle.replacement.get()?.let { reader = it }
                    }
                    awaitWorker(gate)
                    instrumentation.waitForIdleSync()
                    check(mock.putCount.get() == 0) { "Cancelled $stall issued a late enrollment PUT" }
                    onMain(instrumentation) {
                        check(field(ui, "activeUpload") == null) { "Late provider work restored the abandoned enrollment" }
                    }
                }

                val current = checkNotNull(reader)
                val normal = BlockingPrivateVoiceProvider.Gate(wav, BlockingPrivateVoiceProvider.Stall.NONE)
                BlockingPrivateVoiceProvider.gate = normal
                val normalUi = approve(current)
                check(normal.entered.await(8, SECONDS)) { "Uninterrupted attempt did not open the WAV" }
                awaitWorker(normal)
                instrumentation.waitForIdleSync()
                check(mock.putCount.get() == 1 && mock.uploads.single().contentEquals(sample)) {
                    "Uninterrupted attempt did not upload the approved WAV exactly once"
                }
                onMain(instrumentation) {
                    check(field(normalUi, "activeUpload") == null) { "Confirmed enrollment remained available for retry" }
                }
            }
        } finally {
            BlockingPrivateVoiceProvider.gate?.release?.countDown()
            BlockingPrivateVoiceProvider.gate = null
            onMain(instrumentation) { reader?.finish() }
            instrumentation.waitForIdleSync()
            try {
                settings.remove()
                bookId?.let { db.deleteBooks(listOf(it)) }
            } finally {
                savedServer.restore()
                db.close()
                source.delete()
                wav.delete()
            }
        }
    }

    private class ReaderTeardown(private val original: ReaderActivity) : Application.ActivityLifecycleCallbacks {
        val destroyed = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val replacement = AtomicReference<ReaderActivity>()

        override fun onActivityDestroyed(activity: Activity) {
            if (activity === original) Handler(Looper.getMainLooper()).post { destroyed.countDown() }
        }
        override fun onActivityResumed(activity: Activity) {
            if (activity !== original && activity is ReaderActivity) {
                replacement.set(activity)
                Handler(Looper.getMainLooper()).post { resumed.countDown() }
            }
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    private fun awaitWorker(gate: BlockingPrivateVoiceProvider.Gate) {
        gate.worker.join(8_000)
        check(!gate.worker.isAlive) { "Voice worker did not exit after the provider was released" }
    }

    private fun clickUpload(instrumentation: Instrumentation, label: String) {
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.elapsedRealtime() + 4_000
        do {
            val button = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.isClickable && it.text.toString().equals(label, ignoreCase = true) }
            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            SystemClock.sleep(30)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Reader's WAV upload confirmation was not accessible")
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun onMain(instrumentation: Instrumentation, block: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { failure = runCatching(block).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun wave(): ByteArray {
        val dataSize = 16_000 // One second of 8 kHz mono PCM.
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(dataSize)
            repeat(dataSize / 2) { putShort((it % 101 * 50).toShort()) }
        }.array()
    }
}
