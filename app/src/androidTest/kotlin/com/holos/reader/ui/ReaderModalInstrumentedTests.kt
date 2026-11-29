package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import com.holos.reader.tts.ReaderTheme

object ReaderModalInstrumentedTests {
    fun dimsBehindLightAndDarkDialogsAndRestoresNestedState(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val intent = Intent(target, ReaderSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent)
        var parent: AlertDialog? = null
        var child: AlertDialog? = null
        fun inspect(dialog: AlertDialog, theme: ReaderTheme) {
            val attributes = checkNotNull(dialog.window).attributes
            check(attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0)
            check(attributes.dimAmount == UiTheme.modalDimAmount(theme))
            check(kotlin.math.abs(Color.alpha(UiTheme.modalScrimColor(theme)) / 255f - attributes.dimAmount) < 0.005f)
        }
        fun corner(): Int {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(400L) // Wait for the WindowManager's dim animation.
            val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            return image.getPixel(image.width / 8, image.height / 8).also { image.recycle() }
        }
        try {
            instrumentation.runOnMainSync {
                activity.setContentView(FrameLayout(activity).apply { setBackgroundColor(Color.WHITE) })
            }
            val base = Color.red(corner())
            check(base >= 245) { "Modal test activity did not render its white reference" }
            instrumentation.runOnMainSync {
                parent = UiTheme.showThemedDialog(
                    UiTheme.dialogBuilder(activity, ReaderTheme.LIGHT)
                        .setTitle("Light fixture").setMessage("Parent modal").setNegativeButton("Close", null),
                    ReaderTheme.LIGHT,
                ).also { it.setCanceledOnTouchOutside(true); inspect(it, ReaderTheme.LIGHT) }
            }
            val first = Color.red(corner())
            check(first < base - 50) { "Light dialog did not dim the underlying activity" }
            instrumentation.runOnMainSync {
                child = UiTheme.showThemedDialog(
                    UiTheme.dialogBuilder(activity, ReaderTheme.DARK)
                        .setTitle("Dark fixture").setMessage("Child modal").setNegativeButton("Close", null),
                    ReaderTheme.DARK,
                ).also { inspect(it, ReaderTheme.DARK) }
            }
            val second = Color.red(corner())
            check(second < first - 10) { "Dark nested dialog did not further recede the background" }
            instrumentation.runOnMainSync {
                check(child?.window?.decorView?.hasWindowFocus() == true)
                check(parent?.window?.decorView?.hasWindowFocus() == false)
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            check(kotlin.math.abs(Color.red(corner()) - first) <= 8) { "Closing the child did not restore the parent's dim" }
            instrumentation.runOnMainSync {
                check(parent?.isShowing == true && child?.isShowing == false)
                check(parent?.window?.decorView?.hasWindowFocus() == true)
            }

            val metrics = activity.resources.displayMetrics
            val x = metrics.widthPixels / 8f
            val y = metrics.heightPixels / 8f
            val whenDown = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(whenDown, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
            check(kotlin.math.abs(Color.red(corner()) - base) <= 8) { "Outside dismissal left a dim layer behind" }
            instrumentation.runOnMainSync { check(parent?.isShowing == false) }
        } finally {
            instrumentation.runOnMainSync {
                child?.dismiss()
                parent?.dismiss()
                activity.finish()
            }
        }
    }
}
