package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

object PlayerRateInstrumentedTests {
    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun Instrumentation.main(action: () -> Unit) {
        var failure: Throwable? = null
        runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun Instrumentation.awaitLayout(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        do {
            var done = false
            main { done = ready() }
            if (done) return
            SystemClock.sleep(32)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Reader or narration layout did not settle")
    }

    fun verifiesPlayerRateAndLyrics(inst: Instrumentation) {
        val ctx = inst.targetContext
        val db = BookDatabase(ctx)
        val prefs = ReaderPreferences(ctx)
        val font = prefs.fontSizeSp
        val speed = prefs.speechSpeed
        val mode = prefs.readerLayoutMode
        val reduced = prefs.reduceMotionEnabled
        val ink = prefs.eInkModeEnabled
        val granularity = prefs.ttsHighlightGranularity
        val file = File.createTempFile("player-rate", ".txt", ctx.cacheDir)
        var bookId: String? = null
        var activity: ReaderActivity? = null
        try {
            prefs.readerLayoutModeEnum = ReaderLayoutMode.SCROLL
            prefs.fontSizeSp = 26f
            prefs.speechSpeed = 1f
            prefs.eInkModeEnabled = false
            prefs.reduceMotionEnabled = true
            prefs.ttsHighlightGranularity = "WORD"
            file.writeText("The river " + "flows past the quiet village and under the old bridge ".repeat(16) + file.name)
            val book = db.importFromUri(Uri.fromFile(file), file.name)
            bookId = book.id
            val reader = inst.startActivitySync(Intent(ctx, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ReaderActivity
            activity = reader
            var paragraph = -1
            inst.awaitLayout {
                val list = reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                if (list == null || list.childCount == 0) false else {
                    paragraph = (0 until list.count).firstOrNull {
                        (list.getItemAtPosition(it) as? ReaderBlock)?.text?.contains("quiet village") == true
                    } ?: -1
                    paragraph >= 0
                }
            }
            lateinit var sheet: AudioSheetController
            lateinit var lyric: TextView
            fun open() = inst.main {
                sheet = reader.field("audioSheet") as AudioSheetController
                sheet.show(book.title, "River", null, paragraph, false, false)
                lyric = sheet.field("lyricActiveCard") as TextView
            }
            open()
            inst.awaitLayout { lyric.isShown && lyric.height > 0 && !lyric.isLayoutRequested }
            inst.main {
                val plus = sheet.field("fontPlusBtn") as View
                val minus = sheet.field("fontMinusBtn") as View
                fun expectSize(sp: Int) {
                    val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), lyric.resources.displayMetrics)
                    check(prefs.fontSizeSp == sp.toFloat() && abs(lyric.textSize - px) < 0.5f) { "Expected ${sp}sp lyric" }
                    check(plus.isEnabled == (sp < 28) && minus.isEnabled == (sp > 14))
                }
                expectSize(26)
                check(plus.performClick()); expectSize(28)
                check(minus.performClick()); expectSize(26)
                repeat(6) { check(minus.performClick()) }
                expectSize(14)
                repeat(7) { check(plus.performClick()) }
                expectSize(28)
                sheet.hide()
            }
            open()
            inst.awaitLayout { lyric.isShown && lyric.layout != null && !lyric.isLayoutRequested && lyric.height > (lyric.parent as View).height }
            inst.main {
                val scroll = lyric.parent as ScrollView
                check(!(sheet.field("fontPlusBtn") as View).isEnabled && prefs.fontSizeSp == 28f)
                val last = lyric.text.length - 1
                check(scroll.scrollY == 0)
                sheet.updateActiveWord(last, last + 1)
                check(scroll.scrollY == lyric.height - scroll.height) { "Reduced motion did not immediately follow the last word" }
                prefs.reduceMotionEnabled = false
                prefs.eInkModeEnabled = true
                sheet.updateActiveWord(0, 3)
                check(scroll.scrollY == 0) { "E-ink did not immediately return to the first word" }
                prefs.eInkModeEnabled = false
                sheet.updateActiveWord(last, last + 1)
                if (prefs.shouldReduceMotion(reader)) {
                    check(scroll.scrollY == lyric.height - scroll.height) { "System motion setting ignored" }
                } else {
                    check(scroll.scrollY == 0) { "Normal lyric following jumped instead of animating" }
                }
            }
            inst.awaitLayout {
                val scroll = lyric.parent as ScrollView
                scroll.scrollY == lyric.height - scroll.height
            }
            inst.main { check(((sheet.field("speedValTv") as View).parent as View).performClick()) }
            inst.awaitLayout { (sheet.field("speedRuler") as View).let { it.isShown && it.width > 0 } }
            inst.main { sweep(sheet.field("speedRuler") as View, sheet.field("speedBigValTv") as TextView, prefs) }
        } finally {
            activity?.let { inst.main { it.finish() }; inst.waitForIdleSync() }
            prefs.fontSizeSp = font
            prefs.speechSpeed = speed
            prefs.readerLayoutMode = mode
            prefs.reduceMotionEnabled = reduced
            prefs.eInkModeEnabled = ink
            prefs.ttsHighlightGranularity = granularity
            bookId?.let { db.deleteBooks(listOf(it)) }
            file.delete()
        }
    }

    // Observe real draw calls and Android font metrics while still rasterizing into a bitmap.
    private class LabelCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val labels = mutableMapOf<String, RectF>()
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            val half = paint.measureText(text) / 2
            val bounds = RectF(x - half, y + paint.ascent(), x + half, y + paint.descent())
            check(bounds.left >= 0 && bounds.right <= width && bounds.top >= 0 && bounds.bottom <= height) { "Clipped $text: $bounds" }
            for ((other, rect) in labels) check(!RectF.intersects(rect, bounds)) { "$other overlaps $text at width $width" }
            labels[text] = bounds
            super.drawText(text, x, y, paint)
        }
    }

    private fun sweep(ruler: View, readout: TextView, prefs: ReaderPreferences) {
        val dp = ruler.resources.displayMetrics.density
        var down = 0L
        fun touch(action: Int, step: Int) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val x = 18 * dp + (ruler.width - 36 * dp) * step / 40f
            val event = MotionEvent.obtain(down, now, action, x, ruler.height / 2f, 0)
            try { check(ruler.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        fun expect(live: Float, saved: Float) {
            check(readout.text.toString() == String.format(Locale.US, "%.2f×", live) && abs(prefs.speechSpeed - saved) < 0.001f) {
                "Expected live $live / saved $saved, got ${readout.text} / ${prefs.speechSpeed}"
            }
        }
        val originalWidth = ruler.width
        for (screen in listOf(320, 360, 411)) {
            val width = ((screen - 36) * dp).roundToInt()
            ruler.layout(ruler.left, ruler.top, ruler.left + width, ruler.bottom)
            val bitmap = Bitmap.createBitmap(width, ruler.height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = LabelCanvas(bitmap)
                for (step in 0..40) {
                    touch(if (step == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE, step)
                    val rate = (step + 10) / 20f
                    expect(rate, 1f)
                    canvas.labels.clear()
                    ruler.draw(canvas)
                    check(canvas.labels.keys.containsAll(listOf("0.5", "1.0", "1.5", "2.0", "2.5")))
                    check(canvas.labels.keys.single { it.endsWith('×') }.dropLast(1).toFloat() == rate)
                }
                touch(MotionEvent.ACTION_CANCEL, 40)
                expect(1f, 1f)
            } finally { bitmap.recycle() }
        }
        ruler.layout(ruler.left, ruler.top, ruler.left + originalWidth, ruler.bottom)
        touch(MotionEvent.ACTION_DOWN, 13)
        touch(MotionEvent.ACTION_MOVE, 17)
        expect(1.35f, 1f)
        touch(MotionEvent.ACTION_UP, 17)
        expect(1.35f, 1.35f)
        fun key(code: Int) {
            check(ruler.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            ruler.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        expect(1.40f, 1.40f)
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        expect(1.35f, 1.35f)
    }
}
