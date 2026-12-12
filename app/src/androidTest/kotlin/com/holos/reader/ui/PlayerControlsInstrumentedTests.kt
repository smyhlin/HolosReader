package com.holos.reader.ui

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.SleepDeadlineTracker
import com.holos.reader.tts.TtsPlaybackController
import java.io.File
import java.util.concurrent.FutureTask

object PlayerControlsInstrumentedTests {
    fun verifiesPlayerControlActions(inst: Instrumentation) {
        val context = inst.targetContext
        val prefs = ReaderPreferences(context)
        val language = prefs.appLanguage
        val fixtures = ReaderChapterSwipeInstrumentedTests
        if (Build.VERSION.SDK_INT >= 33) {
            inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        fixtures.withIsolatedReaderServerPrefs(context) {
            val db = BookDatabase(context)
            val text = File.createTempFile("player-controls", ".txt", context.cacheDir)
            var bookId: String? = null
            var wav: File? = null
            try {
                text.writeText(buildString {
                    appendLine("Розділ 1. ${text.nameWithoutExtension}\n")
                    repeat(18) { appendLine("Абзац номер ${it + 1}. Дорога веде через ліси та поля.\n") }
                })
                val book = checkNotNull(db.importFromUri(Uri.fromFile(text), text.name))
                bookId = book.id
                wav = fixtures.seedOfflineChapterWav(context, db, book, db.getBookFile(book), 0, prefs)
                for (lang in listOf(AppStrings.LANG_UK, AppStrings.LANG_EN)) {
                    prefs.appLanguage = lang
                    val reader = inst.startActivitySync(Intent(context, ReaderActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)) as ReaderActivity
                    try {
                        exercise(inst, reader, lang == AppStrings.LANG_EN)
                    } finally {
                        inst.main { reader.stopPlaybackForTest(); reader.finish() }
                        inst.waitForIdleSync()
                    }
                }
            } finally {
                wav?.let(fixtures::deleteOfflineCacheFiles)
                bookId?.let { db.deleteBooks(listOf(it)) }
                text.delete()
                prefs.appLanguage = language
                db.close()
            }
        }
    }

    private fun exercise(inst: Instrumentation, reader: ReaderActivity, english: Boolean) {
        inst.await("chapter commit") { reader.isChapterCommittedForTest(0) }
        val labels = if (english) listOf("Previous chapter", "Previous paragraph", "Play", "Next paragraph", "Next chapter")
            else listOf("Попередній розділ", "Попередній абзац", "Відтворити", "Наступний абзац", "Наступний розділ")
        val pause = if (english) "Pause" else "Пауза"
        val opener = inst.main {
            reader.window.decorView.tree().first { it.contentDescription == (if (english) "Narration controls" else "Керування озвученням") }
                .also { check(it.performClick()) }
        }
        val sheet = inst.main { reader.field<AudioSheetController>("audioSheet") }
        val root = sheet.overlayRoot
        inst.await("player layout") { root.isShown && root.width > 0 }
        val play = inst.main {
            val row = root.tree().first { it.contentDescription == labels.first() }.parent as ViewGroup
            val buttons = row.tree().filter { it is android.widget.ImageView && it.isClickable }.toList()
            check(buttons.map { it.createAccessibilityNodeInfo().let { node ->
                check(node.className == Button::class.java.name && node.isClickable && node.isFocusable)
                node.contentDescription.toString()
            } } == labels)
            buttons[2].also { it.key(KeyEvent.KEYCODE_ENTER) }
        }
        inst.await("audible playback and Pause action") {
            reader.captureGestureDiagnosticSnapshot().consumedFrames > 0 && play.contentDescription == pause
        }
        inst.main { play.key(KeyEvent.KEYCODE_ENTER) }
        inst.await("paused Play action") {
            reader.captureGestureDiagnosticSnapshot().isPaused && play.contentDescription == labels[2]
        }
        inst.main {
            reader.onPlaybackStateChanged(true, false, "Playing…")
            check(play.createAccessibilityNodeInfo().contentDescription == labels[2]) {
                "A late block update replaced the paused Play action"
            }
        }
        val media = MediaController(inst.targetContext, checkNotNull(ReaderAudioService.activeSessionToken))
        media.transportControls.play()
        inst.await("media session resumes and exposes Pause") {
            media.playbackState?.state == PlaybackState.STATE_PLAYING &&
                play.createAccessibilityNodeInfo().contentDescription == pause
        }
        media.transportControls.pause()
        inst.await("media session pauses and exposes Play") {
            media.playbackState?.state == PlaybackState.STATE_PAUSED &&
                play.createAccessibilityNodeInfo().contentDescription == labels[2]
        }
        if (!english) return

        val bar = inst.main { root.tree().filterIsInstance<SeekBar>().single { it.contentDescription == "Chapter position" } }
        inst.main {
            check(bar.width > 0 && bar.max >= 10)
            fun snapshot() = reader.captureGestureDiagnosticSnapshot()
            fun commit(change: () -> Unit) {
                val before = snapshot()
                change()
                val after = snapshot()
                check(after.playbackStartCount == before.playbackStartCount + 1 && after.activeBlockIndex == bar.progress) {
                    "Seek to ${bar.progress}: $before -> $after"
                }
            }
            val count = snapshot().playbackStartCount
            bar.progress = 1
            check(snapshot().playbackStartCount == count)
            commit { bar.seek(6) }
            for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                commit { check(bar.performAccessibilityAction(action, null)) }
            }
            commit { bar.key(KeyEvent.KEYCODE_DPAD_RIGHT) }
            commit { bar.key(KeyEvent.KEYCODE_DPAD_LEFT) }
            val before = snapshot()
            val down = SystemClock.uptimeMillis()
            fun scrub(action: Int, fraction: Float) = bar.touch(down, action,
                bar.paddingLeft + fraction * (bar.width - bar.paddingLeft - bar.paddingRight), bar.height / 2f)
            scrub(MotionEvent.ACTION_DOWN, .3f)
            scrub(MotionEvent.ACTION_MOVE, .75f)
            val preview = bar.progress
            check(preview != before.activeBlockIndex && snapshot().playbackStartCount == before.playbackStartCount)
            sheet.updateState(before.activeBlockIndex, true, false)
            check(bar.progress == preview && snapshot().playbackStartCount == before.playbackStartCount)
            commit { scrub(MotionEvent.ACTION_UP, .75f) }
            check(bar.progress == preview)
        }
        inst.await("offline seek playback") { reader.captureGestureDiagnosticSnapshot().consumedFrames > 0 }
        fun picker() {
            val card = root.tree().filterIsInstance<TextView>().first { it.text == "Sleep Timer" && it.isShown }.parent as View
            check(card.performClick())
        }
        fun row(name: String) = root.tree().filterIsInstance<TextView>().single { it.text == name && it.isShown }.parent as ViewGroup
        fun selected(name: String): Boolean {
            val item = row(name)
            return item.isSelected && item.getChildAt(0).visibility == View.VISIBLE &&
                (item.getChildAt(1) as TextView).typeface.isBold
        }
        inst.main {
            picker()
            check(row("1 minute").performClick())
            sheet.hide()
            check(opener.performClick())
            picker()
            check(selected("1 minute"))
            check(row("1 minute").performClick())
            // Shorten only the real deadline. Seeking starts a fresh session and schedules it normally.
            val controller = reader.field<TtsPlaybackController>("controller")
            controller.field<SleepDeadlineTracker>("sleepTracker").setDelayMs(1500L)
            bar.seek(2)
            picker()
            check(selected("1 minute"))
        }
        inst.await("rearmed playback before timeout") {
            val state = reader.captureGestureDiagnosticSnapshot()
            state.isPlaying && state.consumedFrames > 0
        }
        inst.await("timed stop with picker open") {
            selected("No Timeout") && !row("1 minute").isSelected && !reader.captureGestureDiagnosticSnapshot().isPlaying
        }
        inst.main {
            check(row("End of Chapter").performClick())
            bar.seek(bar.max)
            picker()
            check(selected("End of Chapter"))
        }
        inst.await("resumed playback with chapter timer") {
            val state = reader.captureGestureDiagnosticSnapshot()
            check(state.isPlaying || state.consumedFrames > 0) { "Chapter playback did not resume: $state" }
            state.isPlaying && state.consumedFrames > 0
        }
        inst.await("chapter-end stop with picker open") {
            selected("No Timeout") && !row("End of Chapter").isSelected && !reader.captureGestureDiagnosticSnapshot().isPlaying
        }
        inst.main {
            val zone = root.findViewWithTag<View>("handle").parent as View
            val panel = zone.parent as View
            fun drag(dp: Int, end: Int) {
                val down = SystemClock.uptimeMillis()
                val delta = dp * reader.resources.displayMetrics.density
                zone.touch(down, MotionEvent.ACTION_DOWN, 1f, 1f)
                zone.touch(down, MotionEvent.ACTION_MOVE, 1f, 1f + delta)
                zone.touch(down, end, 1f, 1f + delta)
            }
            fun cancel(dp: Int, height: Int) {
                drag(dp, MotionEvent.ACTION_CANCEL)
                check(panel.translationY == 0f && panel.layoutParams.height == height && selected("No Timeout"))
            }
            cancel(100, ViewGroup.LayoutParams.WRAP_CONTENT)
            cancel(-100, ViewGroup.LayoutParams.WRAP_CONTENT)
            drag(-100, MotionEvent.ACTION_UP)
            check(panel.layoutParams.height == ViewGroup.LayoutParams.MATCH_PARENT)
            cancel(100, ViewGroup.LayoutParams.MATCH_PARENT)
            drag(100, MotionEvent.ACTION_UP)
            check(panel.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT)
            cancel(100, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        // A stale dismiss end-action would run after the cancelled drag, not during dispatch.
        SystemClock.sleep(300)
        inst.main {
            check(root.isShown && selected("No Timeout"))
            val zone = root.findViewWithTag<View>("handle").parent as View
            val down = SystemClock.uptimeMillis()
            zone.touch(down, MotionEvent.ACTION_DOWN, 1f, 1f)
            zone.touch(down, MotionEvent.ACTION_UP, 1f, 1f + 100 * reader.resources.displayMetrics.density)
        }
        inst.await("released handle dismissal") { !root.isShown }
    }

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    private fun View.key(code: Int) {
        check(dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun SeekBar.seek(block: Int) {
        check(performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, block.toFloat())
        }))
        check(progress == block)
    }

    private fun View.touch(down: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        try { check(dispatchTouchEvent(event)) } finally { event.recycle() }
    }

    private inline fun <reified T> Any.field(name: String): T =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    private fun <T> Instrumentation.main(action: () -> T): T {
        val task = FutureTask<T> { action() }
        runOnMainSync(task)
        return task.get()
    }

    private fun Instrumentation.await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (!main(condition)) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out: $label" }
            SystemClock.sleep(40)
        }
    }
}
