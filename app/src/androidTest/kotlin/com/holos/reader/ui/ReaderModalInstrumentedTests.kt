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
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import com.holos.reader.R
import com.holos.reader.tts.ReaderPreferences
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

    fun rendersFontNamesInTheirOwnTypefacesAndPreservesSelection(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val originalFont = prefs.fontFamily
        val originalOverride = prefs.overrideBookFont
        var activity: ReaderSettingsActivity? = null
        var recreated: ReaderSettingsActivity? = null
        var previewDialog: AlertDialog? = null

        fun descendants(root: View): Sequence<View> = sequence {
            yield(root)
            if (root is ViewGroup) {
                for (i in 0 until root.childCount) {
                    yieldAll(descendants(root.getChildAt(i)))
                }
            }
        }

        fun onMain(action: () -> Unit) {
            var failure: Throwable? = null
            instrumentation.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
            failure?.let { throw it }
        }

        try {
            prefs.fontFamily = "NOTO_SERIF"
            prefs.overrideBookFont = false

            val intent = Intent(target, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 0)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            val settingsActivity = checkNotNull(activity)
            instrumentation.waitForIdleSync()

            // Verify IconMenuItem renders both selected and unselected row titles & subtitles in their own typeface.
            val checkKeys = listOf("NOTO_SERIF", "DEJAVU_SERIF", "NOTO_MONO", "SANS")
            val sample = "Clear reading every day · Ґґ Єє Іі Її"
            onMain {
                previewDialog = UiTheme.showIconMenuDialog(
                    settingsActivity,
                    ReaderTheme.LIGHT,
                    "Font Typeface Check",
                    checkKeys.map { key ->
                        val tf = ReaderSettingsActivity.resolveFontAsset(settingsActivity, key)
                        IconMenuItem(
                            iconRes = R.drawable.ic_font,
                            title = "Font $key",
                            subtitle = sample,
                            checked = key == "NOTO_SERIF",
                            titleTypeface = tf,
                            subtitleTypeface = tf,
                        ) {}
                    },
                    cancelLabel = "Cancel",
                    singleChoice = true,
                )
            }
            instrumentation.waitForIdleSync()
            onMain {
                val decor = checkNotNull(previewDialog?.window).decorView
                val textViews = descendants(decor).filterIsInstance<TextView>().toList()
                for (key in checkKeys) {
                    val expectedTf = ReaderSettingsActivity.resolveFontAsset(settingsActivity, key)
                    val titleView = textViews.first { it.text.toString() == "Font $key" }
                    check(titleView.typeface === expectedTf) { "Title typeface mismatch for $key" }
                    val parentGroup = titleView.parent as ViewGroup
                    val subtitleView = (0 until parentGroup.childCount)
                        .map { parentGroup.getChildAt(it) }
                        .filterIsInstance<TextView>()
                        .first { it !== titleView }
                    check(subtitleView.typeface === expectedTf) { "Subtitle typeface mismatch for $key" }
                    check("Ґґ Єє Іі Її" in subtitleView.text.toString()) { "Ukrainian sample missing for $key" }
                }
                previewDialog?.dismiss()
                previewDialog = null
            }

            // Open the real Preferred Font picker in ReaderSettingsActivity and verify TalkBack + selection.
            val pickerLabel = if (AppStrings.isEnglish(settingsActivity)) "Preferred Font" else "Основний шрифт"
            onMain {
                val pickerRow = descendants(settingsActivity.window.decorView)
                    .first { it.contentDescription?.toString()?.startsWith(pickerLabel) == true }
                pickerRow.performClick()
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300L)

            var root: AccessibilityNodeInfo? = null
            val rootDeadline = SystemClock.uptimeMillis() + 3_000L
            while (root == null && SystemClock.uptimeMillis() < rootDeadline) {
                root = instrumentation.uiAutomation.rootInActiveWindow
                if (root == null) SystemClock.sleep(100L)
            }
            val resolvedRoot = checkNotNull(root) {
                "Font picker dialog accessibility root was null"
            }
            val allNodes = mutableListOf<AccessibilityNodeInfo>()
            fun collect(node: AccessibilityNodeInfo?) {
                if (node == null) return
                allNodes += node
                for (i in 0 until node.childCount) collect(node.getChild(i))
            }
            collect(resolvedRoot)
            val radioNodes = allNodes.filter {
                it.isCheckable && it.className?.toString() == android.widget.RadioButton::class.java.name
            }
            check(radioNodes.size >= 3) { "Expected >= 3 font radio rows, got ${radioNodes.size}" }
            check(radioNodes.count { it.isChecked } == 1) { "Expected exactly one checked font row" }
            check(radioNodes.all { "Ґґ Єє Іі Її" in (it.contentDescription?.toString() ?: "") }) {
                "Expected Ґґ Єє Іі Її in every font row's accessible description"
            }

            val targetNode = radioNodes.first {
                !it.isChecked && (it.contentDescription?.toString()?.contains("Noto Sans Mono") == true ||
                    it.contentDescription?.toString()?.contains("Mono") == true)
            }
            check(targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                "Failed to select unselected font row via accessibility action"
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(250L)

            val pickedKey = prefs.fontFamily
            check(pickedKey == "NOTO_MONO" || pickedKey == "MONO") {
                "Expected persisted monospace font key, got $pickedKey"
            }
            // Verify embedded EPUB font priority is preserved when overrideBookFont is false.
            val fakeBookTf = Typeface.SERIF
            check(ReaderSettingsActivity.resolveTypeface(settingsActivity, prefs, fakeBookTf) === fakeBookTf) {
                "Embedded EPUB font priority was not preserved when overrideBookFont is false"
            }
            prefs.overrideBookFont = true
            check(
                ReaderSettingsActivity.resolveTypeface(settingsActivity, prefs, fakeBookTf) ===
                    ReaderSettingsActivity.resolveFontAsset(settingsActivity, pickedKey, prefs.fontWeight >= 600),
            ) {
                "Preferred font was not applied in Reader when overrideBookFont is true"
            }

            // Recreate ReaderSettingsActivity to verify persistence across restart.
            onMain { settingsActivity.finish() }
            instrumentation.waitForIdleSync()
            recreated = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            instrumentation.waitForIdleSync()
            check(ReaderPreferences(target).fontFamily == pickedKey) {
                "Font choice did not persist after activity restart"
            }
        } finally {
            prefs.fontFamily = originalFont
            prefs.overrideBookFont = originalOverride
            instrumentation.runOnMainSync {
                previewDialog?.dismiss()
                recreated?.finish()
                activity?.finish()
            }
        }
    }
}
