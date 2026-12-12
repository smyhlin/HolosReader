package com.reader.chapterpull

import android.animation.ValueAnimator
import android.app.Instrumentation
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.holos.reader.test.SharedPrefsSnapshot
import com.holos.reader.tts.ReaderPreferences
import com.reader.chapterpull.core.ChapterPullConfig
import com.reader.chapterpull.core.ChapterPullPalette
import com.reader.chapterpull.core.ChapterTarget
import com.reader.chapterpull.core.PullDirection
import com.reader.chapterpull.view.ChapterIndicatorView
import com.reader.chapterpull.view.ChapterPullLayout
import kotlin.math.abs
import kotlin.math.roundToInt

object ChapterPullInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(instrumentation: Instrumentation) = listOf(
        Case("tapInterruptsVerticalAndHorizontalReturns") {
            onMain(instrumentation) { interruptedReturns(it) }
        },
        Case("chapterReleaseUsesCurrentMotionPolicyAndCommitsOnlyOnce") {
            val saved = SharedPrefsSnapshot.capture(instrumentation.targetContext, "holos_reader_prefs")
            try {
                onMain(instrumentation) { reducedMotion(it) }
            } finally {
                saved.restore()
            }
        },
        Case("chapterNumbersFitThroughoutPullAndReversal") {
            onMain(instrumentation) { badgeFrames(it) }
        },
    )

    private fun onMain(instrumentation: Instrumentation, block: (Context) -> Unit) {
        var error: Throwable? = null
        instrumentation.runOnMainSync { error = runCatching { block(instrumentation.targetContext) }.exceptionOrNull() }
        error?.let { throw it }
    }

    // Seek the real Android animators within one main-thread turn, independent of device speed.
    private fun View.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    private fun View.pauseAnimation(name: String) = (field(name) as ValueAnimator).apply { pause() }

    private class Page(context: Context) {
        private val density = context.resources.displayMetrics.density
        private val slop = (ViewConfiguration.get(context).scaledTouchSlop + 1) / density
        private var downTime = 0L
        private var eventTime = 0L
        private var x = 0f
        private var y = 0f
        val content = View(context).apply { isClickable = true }
        val visits = mutableListOf<String>()
        val layout = ChapterPullLayout(context).apply {
            addView(content)
            config = ChapterPullConfig(enableHaptics = false)
            horizontalSwipeEnabled = { true }
            previousChapter = ChapterTarget("999", "Previous")
            nextChapter = ChapterTarget("1001", "Next")
            onPreviousChapter = { visits.add("Previous") }
            onNextChapter = { visits.add("Next") }
            onHorizontalPreviousChapter = { visits.add("Horizontal previous") }
            onHorizontalNextChapter = { visits.add("Horizontal next") }
            val w = (360 * density).roundToInt()
            val h = (720 * density).roundToInt()
            measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            layout(0, 0, w, h)
        }
        private val indicator = (0 until layout.childCount).map { layout.getChildAt(it) }.filterIsInstance<ChapterIndicatorView>().single()

        private fun send(action: Int, dx: Float, dy: Float) {
            if (action == MotionEvent.ACTION_DOWN) {
                downTime = SystemClock.uptimeMillis()
                eventTime = downTime
            } else {
                eventTime += 16L
            }
            x = dx
            y = dy
            val event = MotionEvent.obtain(downTime, eventTime, action, layout.width / 2f + dx * density, layout.height / 2f + dy * density, 0)
            try {
                layout.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }

        fun down() = send(MotionEvent.ACTION_DOWN, 0f, 0f)
        fun release(cancel: Boolean = false) = send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x, y)

        fun drag(horizontal: Boolean = false, distance: Float = if (horizontal) 30f else 110f) {
            down()
            val first = if (distance > 0f) slop else -slop
            if (horizontal) {
                send(MotionEvent.ACTION_MOVE, first, 0f)
                send(MotionEvent.ACTION_MOVE, distance, 0f)
            } else {
                send(MotionEvent.ACTION_MOVE, 0f, first)
                send(MotionEvent.ACTION_MOVE, 0f, first + distance)
            }
        }

        fun labels(): List<String> {
            val labels = mutableListOf<String>()
            indicator.draw(object : Canvas() {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) { labels.add(text) }
            })
            return labels
        }

        fun checkResting() {
            check(content.translationX == 0f && content.translationY == 0f)
            check(layout.field("visualOffsetPx") == 0f)
            check(labels().isEmpty()) { "Chapter chip still visible" }
        }
    }

    private fun interruptedReturns(context: Context) {
        for (horizontal in listOf(false, true)) {
            val page = Page(context)
            fun offset() = if (horizontal) page.content.translationX else page.content.translationY
            page.drag(horizontal)
            val original = offset()
            page.release()
            val animation = page.layout.pauseAnimation(if (horizontal) "horizontalSettleAnimator" else "settleAnimator")
            animation.setCurrentFraction(0.15f) // About halfway back with the decelerating interpolator.
            check(abs(offset()) > 0f && abs(offset()) < abs(original))
            if (!horizontal) check("999" in page.labels())
            page.down()
            page.checkResting()
            page.release()
            page.checkResting()
            check(!animation.isStarted)
            page.drag(horizontal)
            check(abs(offset() - original) < 0.01f) { "Second drag inherited the previous offset" }
            page.layout.reduceMotionProvider = { true }
            page.release(cancel = true)
            page.checkResting()
            check(page.visits.isEmpty())
        }
    }

    private fun reducedMotion(context: Context) {
        val prefs = ReaderPreferences(context)
        prefs.eInkModeEnabled = false
        prefs.reduceMotionEnabled = false
        val page = Page(context)
        page.layout.reduceMotionProvider = { prefs.shouldReduceMotion(context) }

        // Also exercise the system-only policy on devices configured with animator scale zero.
        val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        page.drag()
        page.release()
        if (scale > 0f) {
            check(page.content.translationY > 0f)
            page.down()
            page.release()
        }
        page.checkResting()

        for (eInk in listOf(false, true)) {
            prefs.eInkModeEnabled = false
            prefs.reduceMotionEnabled = false
            page.drag()
            check(page.content.translationY > 0f)
            if (eInk) prefs.eInkModeEnabled = true else prefs.reduceMotionEnabled = true
            page.release()
            page.checkResting()
            page.drag(distance = 280f)
            check("Previous" in page.labels())
            page.release(cancel = true)
            page.checkResting()
            check(page.visits.isEmpty())
            page.drag(distance = -280f)
            check("Next" in page.labels())
            page.release()
            page.checkResting()
            check(page.visits == listOf("Next"))
            page.visits.clear()
        }
    }

    private fun badgeFrames(context: Context) {
        val bitmap = Bitmap.createBitmap(320, 220, Bitmap.Config.ARGB_8888)
        for (scale in listOf(1f, 1.35f, 2f)) {
            val scaled = context.createConfigurationContext(Configuration().apply {
                densityDpi = DisplayMetrics.DENSITY_DEFAULT
                fontScale = scale
            })
            val indicator = ChapterIndicatorView(scaled).apply {
                layout(0, 0, bitmap.width, bitmap.height)
                palette = ChapterPullPalette(
                    accentArgb = 0xFFFF0000L, badgeAccentArgb = 0xFFFF0000L,
                    surfaceContainerArgb = 0xFF000000L, outlineArgb = 0xFF000000L,
                    textPrimaryArgb = 0xFF00FF00L, textSecondaryArgb = 0xFF00FF00L,
                )
            }
            for (direction in PullDirection.entries) for (number in listOf(9, 99, 100, 1000, 6000)) {
                val chapter = ChapterTarget(number.toString(), "Chapter $number")
                fun update(progress: Float, armed: Boolean) =
                    indicator.updatePullState(direction, progress, progress, progress * 96f, armed, chapter)
                fun frame(title: Boolean) = checkBadge(bitmap, indicator, chapter, direction, title)
                try {
                    update(0.45f, false)
                    frame(false)
                    update(1f, true)
                    val spring = indicator.pauseAnimation("armedAnimator")
                    for (fraction in listOf(0.14f, 0.38f, 1f)) {
                        spring.setCurrentFraction(fraction)
                        frame(true)
                    }
                    update(0.65f, false)
                    val reverse = indicator.pauseAnimation("armedAnimator")
                    reverse.setCurrentFraction(0.25f)
                    frame(true)
                    update(0.2f, false)
                    reverse.setCurrentFraction(1f)
                    frame(false)
                } finally {
                    indicator.reset()
                }
            }
        }
    }

    private fun checkBadge(bitmap: Bitmap, indicator: ChapterIndicatorView, chapter: ChapterTarget, direction: PullDirection, expectTitle: Boolean) {
        bitmap.eraseColor(Color.BLACK)
        var badgeAlpha = 0
        var titleDrawn = false
        // Inspect the actual red backing immediately before the glyphs cover it.
        indicator.draw(object : Canvas(bitmap) {
            override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                if (text == chapter.badgeLabel) {
                    badgeAlpha = paint.alpha
                    check(paint.textSize >= 12f * indicator.resources.displayMetrics.scaledDensity)
                    val half = paint.measureText(text) / 2f
                    for (edge in listOf(x - half, x + half)) for (row in listOf(y + paint.ascent(), y + paint.descent())) {
                        val red = Color.red(bitmap.getPixel(edge.toInt(), row.toInt()))
                        check(red >= badgeAlpha - 2) { "Badge $text ($direction, ${paint.textSize}px) overflows its backing at $edge, $row" }
                    }
                } else if (text == chapter.title) {
                    titleDrawn = true
                    val edge = y + if (direction == PullDirection.TOP) paint.ascent() else paint.descent()
                    check(Color.red(bitmap.getPixel(x.toInt(), edge.toInt())) < badgeAlpha - 2) { "Title overlaps badge: $text" }
                }
                super.drawText(text, x, y, paint)
            }
        })
        check(badgeAlpha > 0 && titleDrawn == expectTitle) { "Missing number or wrong title state: $chapter, $direction" }
    }
}
