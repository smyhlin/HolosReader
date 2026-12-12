package com.holos.reader.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.HorizontalScrollView
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.AnnotationColor
import com.holos.reader.test.SharedPrefsSnapshot
import com.holos.reader.tts.ReaderPreferences
import java.util.concurrent.FutureTask

object SettingsAccessibilityInstrumentedTests {
    private fun <T> Instrumentation.main(action: () -> T): T {
        val task = FutureTask { action() }
        runOnMainSync(task)
        return task.get()
    }

    private fun Instrumentation.isolated(test: (ReaderPreferences) -> Unit) {
        val files = listOf("holos_reader_prefs", "reader_server")
        val snapshots = files.map { SharedPrefsSnapshot.capture(targetContext, it) }
        try {
            files.forEach { check(targetContext.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()) }
            test(ReaderPreferences(targetContext))
        } finally {
            snapshots.forEach { it.restore() }
        }
    }

    private fun Instrumentation.withScreen(
        type: Class<out Activity>, tab: Int = 0, sheet: Boolean = false, test: (Activity) -> Unit,
    ) {
        val activity = startActivitySync(Intent(targetContext, type)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, tab)
            .putExtra(ReaderSettingsActivity.EXTRA_AS_SHEET, sheet))
        try {
            waitForIdleSync()
            test(activity)
        } finally {
            main { if (!activity.isFinishing && !activity.isDestroyed) activity.finish() }
            waitForIdleSync()
        }
    }

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    private fun View.enter() {
        check(isFocusable && isEnabled && requestFocusFromTouch()) { "Cannot focus $this" }
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            check(dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))) { "Key not consumed: $this" }
        }
    }

    private fun Activity.scroll() = window.decorView.tree().filterIsInstance<ScrollView>().first()
    private fun Activity.strip() = checkNotNull(window.decorView.findViewWithTag<HorizontalScrollView>("settings_tabs"))
    private fun Activity.tab(index: Int) = (strip().getChildAt(0) as ViewGroup).getChildAt(index)
    private fun Activity.dialogRoot() = WindowInspector.getGlobalWindowViews().single {
        it !== window.decorView && it.isAttachedToWindow && it.findViewById<View>(android.R.id.button2) != null
    }

    private fun View.assertColors(names: List<String>, index: Int): List<RadioButton> {
        val buttons = tree().filterIsInstance<RadioButton>().toList()
        val nodes = buttons.map { it.createAccessibilityNodeInfo() }
        check(nodes.map { it.contentDescription?.toString() } == names)
        check(nodes.all { it.isCheckable && it.isClickable && it.isFocusable })
        check(nodes.indices.single { nodes[it].isChecked } == index)
        return buttons
    }

    fun verifiesColorChoicesAndAnnotationEditing(inst: Instrumentation) = inst.isolated { prefs ->
        for (english in listOf(true, false)) {
            prefs.appLanguage = if (english) "EN" else "UK"
            prefs.readingRulerEnabled = true
            prefs.highlightDialogues = true
            prefs.dialogueBackgroundEnabled = true
            prefs.dialogueTextColor = 0
            prefs.dialogueBackgroundColor = 0
            prefs.readingRulerColor = 0xFF4F8BFF.toInt()
            prefs.ttsHighlightColor = prefs.readingRulerColor
            val colors = if (english) listOf("Blue", "Yellow", "Cyan", "Pink", "Green")
                else listOf("Синій", "Жовтий", "Блакитний", "Рожевий", "Зелений")
            val theme = if (english) "Theme default" else "За темою"
            val groups = mapOf(
                "settings_reading_ruler_color" to (colors + if (english) "Gray" else "Сірий"),
                "settings_dialogue_bg_color" to (listOf(theme) + colors),
                "settings_dialogue_text_color" to if (english) listOf(theme, "Light blue", "Turquoise", "Amber", "Pink", "Green")
                    else listOf(theme, "Блакитний", "Бірюзовий", "Бурштиновий", "Рожевий", "Зелений"),
            )
            inst.withScreen(ReaderSettingsActivity::class.java, tab = 2) { activity ->
                fun row(tag: String) = checkNotNull(activity.window.decorView.findViewWithTag<View>(tag))
                inst.main {
                    groups.forEach { (tag, names) ->
                        row(tag).assertColors(names, 0)[1].enter()
                        row(tag).assertColors(names, 1)
                    }
                    check(prefs.readingRulerColor == 0xFFFACC15.toInt())
                    check(prefs.dialogueBackgroundColor == 0xFF4F8BFF.toInt())
                    check(prefs.dialogueTextColor == 0xFF60A5FA.toInt())
                    activity.tab(4).enter()
                }
                inst.waitForIdleSync()
                inst.main {
                    val highlight = row("settings_tts_highlight_color")
                    highlight.assertColors(colors, 0)[4].enter()
                    highlight.assertColors(colors, 4)
                    check(prefs.ttsHighlightColor == 0xFF4ADE80.toInt())
                    activity.tab(2).enter()
                }
                inst.waitForIdleSync()
                inst.main {
                    groups.forEach { (tag, names) -> row(tag).assertColors(names, 1) }
                    activity.tab(4).enter()
                }
                inst.waitForIdleSync()
                inst.main { row("settings_tts_highlight_color").assertColors(colors, 4) }

                var saved = AnnotationColor.BLUE.hex
                var writes = 0
                val names = AnnotationColor.entries.map { if (english) it.labelEn else it.labelUk }
                for (save in listOf(false, true)) {
                    inst.main {
                        AnnotationsDialog.showEditor(activity, prefs, "Quote", saved, "note", isEditing = true,
                            onSave = { color, note -> check(note == "note"); saved = color; writes++ })
                    }
                    inst.waitForIdleSync()
                    inst.main {
                        val dialog = activity.dialogRoot()
                        dialog.assertColors(names, 2)[1].enter()
                        dialog.assertColors(names, 1)
                        val id = if (save) android.R.id.button1 else android.R.id.button2
                        checkNotNull(dialog.findViewById<View>(id)).enter()
                    }
                    inst.waitForIdleSync()
                    check(writes == if (save) 1 else 0)
                    check(saved == if (save) AnnotationColor.GREEN.hex else AnnotationColor.BLUE.hex)
                }
            }
        }
    }

    fun verifiesStatisticsKeyboardAndTouch(inst: Instrumentation) = inst.isolated { prefs ->
        for (english in listOf(true, false)) {
            prefs.appLanguage = if (english) "EN" else "UK"
            val periods = if (english) listOf("Week", "Month", "Year") else listOf("Тиждень", "Місяць", "Рік")
            inst.withScreen(StatisticsActivity::class.java) { activity ->
                fun label(text: String) = activity.window.decorView.tree().filterIsInstance<TextView>().single { it.text == text }
                val breakdown = inst.main { label(if (english) "Time by date" else "Час за датами") }
                val average = inst.main { activity.window.decorView.tree().filterIsInstance<TextView>().single {
                    it.text.startsWith(if (english) "Daily avg" else "Середнє за день")
                } }
                val chart = inst.main { (breakdown.parent as ViewGroup).let { it.getChildAt(it.indexOfChild(breakdown) - 1) } }
                fun choices() = activity.dialogRoot().tree().filter {
                    it.isClickable && it.createAccessibilityNodeInfo().isCheckable
                }.toList()
                for ((period, count) in periods.zip(listOf(7, 30, 12))) {
                    inst.main {
                        label(period).enter()
                        check(label(period).createAccessibilityNodeInfo().isSelected)
                        check(average.text.startsWith(if (english) "Daily avg" else "Середнє за день"))
                        breakdown.enter()
                    }
                    inst.waitForIdleSync()
                    val descriptions = inst.main {
                        val rows = choices()
                        check(rows.size == count + 1 && rows.first().createAccessibilityNodeInfo().isChecked)
                        val dates = rows.drop(1).map { it.contentDescription.toString() }
                        check(dates.map { it.substringBefore(" · ") }.distinct().size == count)
                        check(dates.all { it.endsWith(if (english) "m" else "хв") })
                        rows.last().enter()
                        dates
                    }
                    inst.waitForIdleSync()
                    inst.main {
                        check(average.text.toString() == descriptions.last())
                        breakdown.enter()
                    }
                    inst.waitForIdleSync()
                    inst.main {
                        val rows = choices()
                        check(rows.single { it.createAccessibilityNodeInfo().isChecked } === rows.last())
                        rows.first().enter()
                    }
                    inst.waitForIdleSync()
                    inst.main {
                        check(average.text.startsWith(if (english) "Daily avg" else "Середнє за день"))
                        descriptions.forEachIndexed { index, description ->
                            val x = chart.width * (index + 0.5f) / count
                            val time = SystemClock.uptimeMillis()
                            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                                val event = MotionEvent.obtain(time, time, action, x, chart.height / 2f, 0)
                                try { chart.dispatchTouchEvent(event) } finally { event.recycle() }
                            }
                            check(average.text.toString() == description)
                        }
                    }
                }
            }
        }
    }

    private fun Activity.drag(dp: Int, cancel: Boolean, handle: Boolean = true) {
        val parent = scroll()
        val start = if (handle) checkNotNull(parent.findViewWithTag<View>("sheet_handle")) else parent
        fun top(v: View) = IntArray(2).also { v.getLocationOnScreen(it) }[1]
        val density = resources.displayMetrics.density
        val x = if (handle) parent.width / 2f else 6f * density
        val y = top(start) - top(parent) + start.height / 2f
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, step: Int) {
            val event = MotionEvent.obtain(down, down + step * 16L, action, x, y + dp * density * step / 12, 0)
            try { check(parent.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0)
        for (step in 1..12) send(MotionEvent.ACTION_MOVE, step)
        if (handle) check(parent.scrollY == 0)
        send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, 12)
    }

    fun verifiesSheetGesturesAndMotion(inst: Instrumentation) = inst.isolated { prefs ->
        inst.withScreen(ReaderSettingsActivity::class.java, tab = 4, sheet = true) { activity ->
            val collapsed = inst.main {
                check(activity.scroll().canScrollVertically(1))
                val sheet = activity.scroll().parent as View
                for (distance in listOf(100, -80)) {
                    activity.drag(distance, cancel = true)
                    check(sheet.translationY == 0f && sheet.isAttachedToWindow && !activity.isFinishing)
                    check(activity.tab(4).isSelected)
                }
                activity.drag(-80, cancel = false)
                sheet.height
            }
            inst.waitForIdleSync()
            inst.main {
                val sheet = activity.scroll().parent as View
                check(sheet.height > collapsed && activity.tab(4).isSelected)
                activity.drag(100, cancel = true)
                check(sheet.translationY == 0f && sheet.isAttachedToWindow && !activity.isFinishing)
                activity.drag(100, cancel = false)
            }
            inst.waitForIdleSync()
            inst.main {
                check(activity.scroll().height == collapsed && activity.tab(4).isSelected)
                prefs.reduceMotionEnabled = true
                activity.drag(42, cancel = false)
                check((activity.scroll().parent as View).translationY == 0f)
                activity.drag(-100, cancel = true, handle = false)
                check(activity.scroll().scrollY > 0)
            }
        }
        for (type in listOf(ReaderSettingsActivity::class.java, StatisticsActivity::class.java)) {
            inst.withScreen(type) { activity ->
                inst.main {
                    val target = if (type == StatisticsActivity::class.java) activity.scroll().getChildAt(0)
                        else activity.scroll().parent as View
                    prefs.reduceMotionEnabled = false
                    prefs.eInkModeEnabled = true
                    activity.drag(40, cancel = false)
                    check(target.translationY == 0f && !activity.isFinishing)
                    prefs.reduceMotionEnabled = true
                    prefs.eInkModeEnabled = false
                    activity.drag(100, cancel = true)
                    check(target.translationY == 0f && !activity.isFinishing)
                    activity.drag(100, cancel = false)
                    check(activity.isFinishing)
                }
            }
        }
    }

    fun verifiesSettingsTabLayoutsAndRestoration(inst: Instrumentation) = inst.isolated { prefs ->
        val type = ReaderSettingsActivity::class.java
        for (sheet in listOf(false, true)) {
            prefs.appLanguage = if (sheet) "UK" else "EN"
            inst.withScreen(type, tab = 4, sheet = sheet) { activity ->
                inst.main {
                    val strip = activity.strip()
                    val labels = strip.tree().filterIsInstance<TextView>().toList()
                    check(labels.size == 5)
                    val density = strip.resources.displayMetrics.density
                    for (scale in listOf(1f, 1.35f, 2f)) {
                        labels.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, 10 * density * scale) }
                        for (dp in listOf(320, 360, 640)) {
                            val available = ((dp - 32) * density).toInt()
                            // Exercise a fresh measurement, not a cached width from the previous scale in this frame.
                            strip.tree().forEach(View::forceLayout)
                            strip.measure(View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.EXACTLY), 0)
                            strip.layout(0, 0, available, strip.measuredHeight)
                            labels.forEachIndexed { index, label ->
                                check(label.lineCount == 1 && label.layout.getEllipsisCount(0) == 0) {
                                    "${label.text} at $dp/$scale: lines=${label.lineCount} width=${label.width} text=${label.paint.measureText(label.text.toString())}"
                                }
                                check(label.paint.measureText(label.text.toString()) <= label.width + 1f) { "Clipped ${label.text} at $dp/$scale" }
                                val info = activity.tab(index).createAccessibilityNodeInfo()
                                check(info.isSelected == (index == 4) && info.contentDescription == label.text)
                            }
                            check(activity.tab(4).left >= strip.scrollX && activity.tab(4).right <= strip.scrollX + available)
                        }
                    }
                    activity.scroll().scrollTo(0, 63)
                    check(activity.tab(3).performClick())
                }
                inst.waitForIdleSync()
                inst.main { activity.scroll().scrollTo(0, 31) }
                val monitor = inst.addMonitor(type.name, null, false)
                val restored = try {
                    inst.main { activity.recreate() }
                    checkNotNull(inst.waitForMonitorWithTimeout(monitor, 10_000L))
                } finally { inst.removeMonitor(monitor) }
                try {
                    inst.waitForIdleSync()
                    inst.main {
                        check(restored.tab(3).isSelected && restored.scroll().scrollY == 31)
                        check(restored.tab(4).performClick())
                    }
                    inst.waitForIdleSync()
                    inst.main { check(restored.tab(4).isSelected && restored.scroll().scrollY == 63) }
                } finally { inst.main { restored.finish() } }
            }
        }
    }
}
