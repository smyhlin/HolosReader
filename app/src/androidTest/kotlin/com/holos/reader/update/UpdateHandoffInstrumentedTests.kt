package com.holos.reader.update

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.Button
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.VerifiedHttpDownloader
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.LibraryActivity
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

object UpdateHandoffInstrumentedTests {
    fun backgroundAndRecreationKeepVerifiedInstall(inst: Instrumentation) {
        val context = inst.targetContext
        val prefs = ReaderPreferences(context)
        val oldOpenLast = prefs.openLastBookOnStart
        val oldOnboarding = prefs.firstLaunchNarrationChoiceHandled
        val intent = Intent(context, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val release = GitHubUpdater.ReleaseInfo("v999", "999", "", "", "apk", 3L, "app.apk", "checksums")
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "handoff").toFile()
        val staged = File(dir, "update.apk")
        val digest = VerifiedHttpDownloader.sha256Hex("apk".byteInputStream(), null)
        val work = LinkedBlockingQueue<Runnable>()
        val launches = mutableListOf<Activity>()
        var downloads = 0
        var failTransfer = false
        var host: Activity? = null
        var session: UpdateHandoff? = null
        val install = AppStrings.t(context, "Встановити", "Install")
        val retry = AppStrings.t(context, "Повторити", "Retry")

        fun <T> main(action: () -> T): T {
            var result: Result<T>? = null
            inst.runOnMainSync { result = runCatching(action) }
            return checkNotNull(result).getOrThrow()
        }
        fun await(description: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (!main(condition)) {
                check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for $description" }
                SystemClock.sleep(30)
            }
        }
        fun positive(): Button? = WindowInspector.getGlobalWindowViews().firstOrNull {
            it.hasWindowFocus() && it.findViewById<Button>(android.R.id.button1) != null
        }?.findViewById(android.R.id.button1)
        fun click(label: String) {
            await(label) { positive()?.let { it.isShown && it.text.toString() == label } == true }
            main { check(checkNotNull(positive()).performClick()) }
        }
        fun runNext() {
            checkNotNull(work.poll(10, TimeUnit.SECONDS)) { "No scheduled transfer or checksum work" }.run()
            inst.waitForIdleSync()
        }
        fun start() {
            val activity = checkNotNull(host)
            await("focused Library") { activity.hasWindowFocus() }
            main {
                session = UpdateHandoff(
                    release, { work.add(it) },
                    prepare = {
                        GitHubUpdater.prepareApk(release, staged, { "$digest  app.apk" }) { file ->
                            downloads++
                            if (failTransfer) throw java.io.IOException("Transfer interrupted")
                            file.writeText("apk")
                        }
                    },
                    launch = { launches.add(it) },
                    onClose = { session = null },
                ).also { it.start(activity) }
            }
            await("progress window") { positive()?.visibility == View.GONE }
        }
        fun recreate() {
            val previous = checkNotNull(host)
            val monitor = inst.addMonitor(LibraryActivity::class.java.name, null, false)
            try {
                main { previous.recreate() }
                host = checkNotNull(inst.waitForMonitorWithTimeout(monitor, 10_000))
                await("replacement progress window") { previous.isDestroyed && positive()?.visibility == View.GONE }
            } finally {
                inst.removeMonitor(monitor)
            }
        }

        try {
            prefs.openLastBookOnStart = false
            prefs.firstLaunchNarrationChoiceHandled = true
            host = inst.startActivitySync(intent)
            start()
            main { check(checkNotNull(host).moveTaskToBack(true)) }
            await("background Library") { checkNotNull(host).window.decorView.windowVisibility != View.VISIBLE }
            runNext() // The download and its manifest verification finish with no foreground window.
            check(launches.isEmpty() && downloads == 1)
            val command = "am start -W -n ${checkNotNull(intent.component).flattenToString()}"
            ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
            runNext() // Recheck the retained receipt on return; never request the APK again.
            check(launches.isEmpty() && downloads == 1)
            click(install)
            recreate() // This window did not authorize the in-flight Install.
            runNext()
            check(launches.isEmpty())
            click(install)
            runNext()
            check(launches.single() === host && downloads == 1 && staged.readText() == "apk")

            check(staged.delete())
            start()
            recreate() // Replace the original window before the download finishes.
            runNext()
            check(launches.size == 1 && downloads == 2)
            staged.writeText("bad") // Same length; recheck after the explicit click, not only on resume.
            click(install)
            runNext()
            check(launches.size == 1)
            failTransfer = true
            click(retry)
            runNext()
            check(launches.size == 1 && downloads == 3)
            failTransfer = false
            click(retry)
            runNext()
            click(install)
            runNext()
            check(launches.size == 2 && launches.last() === host && downloads == 4 && staged.readText() == "apk")
        } finally {
            main { session?.close(); host?.finish() }
            inst.waitForIdleSync()
            prefs.openLastBookOnStart = oldOpenLast
            prefs.firstLaunchNarrationChoiceHandled = oldOnboarding
            dir.deleteRecursively()
        }
    }
}
