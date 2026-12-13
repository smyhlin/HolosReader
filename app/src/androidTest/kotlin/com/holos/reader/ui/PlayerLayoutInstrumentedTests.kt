package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.test.SharedPrefsSnapshot
import com.holos.reader.tts.CustomVoiceLoader
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.HolosModelManager
import com.holos.reader.tts.HolosVoiceCatalog
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.tts.VoiceRole
import java.io.File
import java.util.concurrent.FutureTask

object PlayerLayoutInstrumentedTests {
    fun verifiesPlayerSheetLayout(inst: Instrumentation) {
        val context = inst.targetContext
        val files = listOf("holos_reader_prefs", "reader_server")
        val snapshots = files.map { SharedPrefsSnapshot.capture(context, it) }
        val source = File.createTempFile("player-layout-", ".txt", context.cacheDir)
        val voices = mutableListOf<File>()
        val db = BookDatabase(context)
        var bookId: String? = null
        try {
            source.writeText("Narration layout\n\nPlayer controls for ${source.name}.")
            val book = db.importFromUri(Uri.fromFile(source), source.name, mimeType = "text/plain")
            bookId = book.id
            // Real local catalog entries keep the list scrollable even on a clean install without a model.
            val dir = HolosEngineHolder.getCustomVoicesDir(context)
            repeat(14) { i ->
                voices += CustomVoiceLoader.saveCustomVoice(dir, "Layout $i", FloatArray(256).apply { this[i] = 1f })
            }
            for (english in listOf(true, false)) {
                files.forEach { check(context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()) }
                val prefs = ReaderPreferences(context).apply {
                    appLanguage = if (english) "EN" else "UK"
                    theme = if (english) ReaderTheme.NORD else ReaderTheme.LIGHT
                    speechSpeed = 1f
                    reduceMotionEnabled = true
                }
                val activity = inst.startActivitySync(Intent(context, ReaderActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id))
                try {
                    exercise(inst, activity.window.decorView, prefs, english)
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                }
            }
        } finally {
            try {
                bookId?.let { db.deleteBooks(listOf(it)) }
            } finally {
                db.close()
                source.delete()
                voices.forEach { it.delete() }
                snapshots.forEach { it.restore() }
            }
        }
    }

    private fun exercise(inst: Instrumentation, decor: View, prefs: ReaderPreferences, english: Boolean) {
        fun <T> ui(action: () -> T): T {
            inst.waitForIdleSync()
            val task = FutureTask { action() }
            inst.runOnMainSync(task)
            return task.get()
        }
        fun label(en: String, uk: String) = if (english) en else uk
        ui {
            val narration = label("Narration controls", "Керування озвученням")
            check(decor.tree().first { it.contentDescription == narration }.performClick())
        }
        val sheet = ui {
            val handle = checkNotNull(decor.findViewWithTag<View>("handle")).parent as View
            if (english) {
                check(handle.contentDescription == "Expand audio sheet")
                handle.activate()
                check(handle.contentDescription == "Collapse audio sheet")
            }
            handle.parent as ViewGroup
        }
        fun text(value: String) = sheet.tree().filterIsInstance<TextView>().first { it.isShown && it.text.toString() == value }
        fun card(value: String) = ui { (text(value).parent as View).activate() }
        fun back(title: String) = ui { (text(title).parent as ViewGroup).getChildAt(0).activate() }
        val accent = UiTheme.readerPalette(prefs).accentBlue
        val speed = label("Speed", "Швидкість")
        card(speed)
        ui {
            if (english) check(sheet.height == (sheet.parent as View).height)
            text("1.0×").assertAccent(accent)
            text("1.5×").activate()
            check(prefs.speechSpeed == 1.5f && !text("1.0×").isSelected)
            check(text("1.0×").typeface?.isBold != true)
            text("1.5×").assertAccent(accent)
        }
        back(speed)

        val sleep = label("Sleep Timer", "Таймер сну")
        val sixHours = label("6 hours", "6 годин")
        card(sleep)
        inst.tap(ui { (text(sixHours).parent as View).atEnd() })
        card(sleep)
        ui { check((text(sixHours).parent as View).isSelected) { "6-hour tap did not arm the timer" } }
        back(label("Set Timeout", "Таймер сну"))

        card(label("Narrator", "Диктор"))
        ui {
            val toggle = text(label("Off", "Вимк."))
            check(!toggle.isSelected)
            (toggle.parent as View).activate()
            check(prefs.adaptiveVoicesEnabled)
            text(label("On", "Увімк.")).assertAccent(accent)
        }
        ui {
            val role = text(VoiceRole.SYSTEM.shortLabel(english)).parent as View
            role.activate()
            check(role.isSelected)
            text(label("On", "Увімк.")).assertAccent(accent)
        }
        // Model tabs only exist when more than one engine is installed. Switching rebuilds the tabs.
        ui {
            val names = setOf("Holos INT8", "Holos FP32", "Supertonic 3")
            val models = sheet.tree().filterIsInstance<TextView>().filter {
                it.isShown && it.isClickable && it.text.toString() in names
            }.toList()
            val installed = HolosModelManager.downloadedModels(inst.targetContext)
            check(models.size == if (installed.size > 1) installed.size else 0)
            if (models.isNotEmpty()) {
                val active = models.single { it.isSelected }
                val other = models.first { !it.isSelected }
                active.assertAccent(accent)
                other.activate()
                text(other.text.toString()).assertAccent(accent)
            }
        }
        val (point, name) = ui {
            val preview = sheet.tree().last { it.isShown && it.contentDescription == label("Preview voice", "Прослухати голос") }
            val row = preview.parent as View
            val scroll = row.viewport()
            scroll.scrollTo(0, 0)
            check(preview.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id, null))
            preview.assertVisible()
            val center = row.atEnd()
            preview.assertVisible()
            preview.activate()
            check(preview.contentDescription == label("Stop preview", "Зупинити прослуховування"))
            preview.activate()
            center to row.tree().filterIsInstance<TextView>().first().text.toString()
        }
        inst.tap(point)
        ui {
            val assigned = checkNotNull(prefs.roleVoice(VoiceRole.SYSTEM)) { "Final voice tap did not assign the system role" }
            check(HolosVoiceCatalog.displayName(assigned) == name) { "Expected $name, got $assigned" }
        }
    }

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    private fun View.activate() {
        requestRectangleOnScreen(Rect(0, 0, width, height), true)
        assertVisible()
        check(performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) { "Cannot activate $this" }
    }

    private fun TextView.assertAccent(accent: Int) {
        val fill = checkNotNull((background as GradientDrawable).color).defaultColor
        val a = Color.luminance(fill)
        val b = Color.luminance(currentTextColor)
        val contrast = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        check(isSelected && typeface?.isBold == true && fill == accent && contrast >= 4.5f) { "$text: contrast $contrast, selected=$isSelected" }
    }

    private fun View.viewport() = generateSequence(parent) { it.parent }.filterIsInstance<ScrollView>().first()

    private fun View.atEnd(): IntArray {
        val scroll = viewport()
        scroll.assertVisible()
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        val overflow = scroll.getChildAt(0).height - (scroll.height - scroll.paddingTop - scroll.paddingBottom)
        check(scroll.scrollY >= overflow && !scroll.canScrollVertically(1)) { "Picker did not reach the end" }
        assertVisible()
        return IntArray(2).also { getLocationOnScreen(it); it[0] += width / 2; it[1] += height / 2 }
    }

    private fun View.assertVisible() {
        val visible = Rect()
        check(isShown && getGlobalVisibleRect(visible) && visible.width() == width && visible.height() == height) {
            "$this clipped to $visible of ${width}x$height"
        }
    }

    private fun Instrumentation.tap(point: IntArray) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0].toFloat(), point[1].toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { sendPointerSync(event) } finally { event.recycle() }
        }
    }
}
