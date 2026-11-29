package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.holos.reader.remote.ReaderOrigin
import com.holos.reader.remote.ReaderCapabilities
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderVoice
import com.holos.reader.tts.ReaderTheme
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object ReaderServerDialogInstrumentedTests {
    fun preservesSavedNarrationAcrossEditorTransitions(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val prefsName = "server-dialog-test-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(prefsName, mode)
        }
        val settings = ReaderServerSettings(isolated)
        val activity = instrumentation.startActivitySync(
            Intent(context, ReaderSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val english = AppStrings.isEnglish(activity)
        fun lang(uk: String, en: String) = if (english) en else uk
        val slowStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val ready = ReaderVoice("fixture-voice", "recipe", "CPU", 24_000, acceptsPreparedText = true)
        val tts = ReaderServerDialog(activity, ReaderTheme.LIGHT, settings) { endpoint, _ ->
            calls.incrementAndGet()
            val voice = when (endpoint.origin.uri.host) {
                "slow.invalid" -> {
                    slowStarted.countDown()
                    check(release.await(6, TimeUnit.SECONDS))
                    ready
                }
                "old.invalid" -> ready.copy(acceptsPreparedText = false)
                else -> ready
            }
            ReaderCapabilities(1000, voice, null)
        }
        var opened: AlertDialog? = null
        fun onMain(action: () -> Unit) {
            var failure: Throwable? = null
            instrumentation.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
            failure?.let { throw it }
        }
        fun dialog() = checkNotNull(opened)
        fun nodes(): List<View> = descendants(checkNotNull(dialog().window).decorView).filter { it.isShown }.toList()
        fun positive() = dialog().getButton(AlertDialog.BUTTON_POSITIVE)
        fun negative() = dialog().getButton(AlertDialog.BUTTON_NEGATIVE)
        fun setAddress(address: String) { nodes().filterIsInstance<EditText>().first().setText(address) }
        fun overviewContains(value: String): Boolean = nodes().filterIsInstance<TextView>().any { value in it.text }
        fun innerButton(name: String) = nodes().filterIsInstance<Button>().single { it.text.toString().equals(name, true) }
        fun waitUntil(reached: () -> Boolean) {
            repeat(65) {
                var readyNow = false
                onMain { readyNow = reached() }
                if (readyNow) return
                SystemClock.sleep(35)
            }
            error("The expected narration-dialog state was not shown")
        }
        fun clickSupportDialog(text: String) {
            instrumentation.waitForIdleSync()
            repeat(30) {
                val window = instrumentation.uiAutomation.rootInActiveWindow
                val node = window?.findAccessibilityNodeInfosByText(text)
                    ?.firstOrNull { it.isClickable && it.text?.toString()?.equals(text, true) == true }
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
                SystemClock.sleep(40)
            }
            error("The confirmation action was not accessible")
        }
        try {
            onMain {
                opened = tts.show()
                val inputs = nodes().filterIsInstance<EditText>()
                check(inputs.size == 2)
                check(inputs[1].transformationMethod is android.text.method.PasswordTransformationMethod)
                check(!inputs[1].isSaveEnabled && inputs[1].importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
                check(nodes().filterIsInstance<TextView>().any { it.labelFor == inputs[0].id })
                check(nodes().filterIsInstance<TextView>().any { it.labelFor == inputs[1].id })
                setAddress("slow.invalid")
                positive().performClick()
                check(!positive().isEnabled)
                check(nodes().any { it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE })
            }
            check(slowStarted.await(2, TimeUnit.SECONDS))
            onMain { negative().performClick() }
            release.countDown()
            instrumentation.waitForIdleSync()
            check(settings.configured() == null) { "A canceled in-flight setup saved its draft" }

            onMain {
                opened = tts.show()
                setAddress("first.invalid")
                nodes().filterIsInstance<EditText>()[1].setText("fixture-secret")
                positive().performClick()
            }
            waitUntil { overviewContains("fixture-voice") }
            onMain {
                check(settings.overview()?.isActive == false)
                check(nodes().none { it is EditText })
                check(!overviewContains("fixture-secret"))
                check(overviewContains(lang("Токен доступу збережено", "Access token saved")))
                check(nodes().filterIsInstance<TextView>().any { it.isAccessibilityHeading })
                innerButton(lang("Увімкнути віддалене озвучення", "Enable remote narration")).performClick()
            }
            clickSupportDialog(lang("Скасувати", "Cancel"))
            check(settings.overview()?.isActive == false)
            onMain {
                innerButton(lang("Увімкнути віддалене озвучення", "Enable remote narration")).performClick()
            }
            clickSupportDialog(lang("Дозволити", "Allow"))
            waitUntil { settings.overview()?.isActive == true }
            onMain {
                positive().performClick()
                setAddress("old.invalid")
                positive().performClick()
            }
            waitUntil { overviewContains(lang("Налаштування не змінено.", "Settings were not changed.")) }
            check(settings.overview()?.isActive == true)
            check(settings.configured()?.origin?.uri?.host == "first.invalid")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitUntil { dialog().isShowing && nodes().none { it is EditText } }
            onMain {
                check(settings.overview()?.isActive == true)
                positive().performClick()
                innerButton(lang("Видалити сервер", "Remove server")).performClick()
            }
            clickSupportDialog(lang("Скасувати", "Cancel"))
            check(settings.overview()?.isActive == true)
            onMain {
                setAddress("second.invalid")
                positive().performClick()
            }
            waitUntil { settings.configured()?.origin?.uri?.host == "second.invalid" && nodes().none { it is EditText } }
            check(settings.overview()?.isActive == false)
            check(settings.configured()?.token == null)
            check(calls.get() == 4)
            onMain { dialog().dismiss() }

            // Reopen the compact saved card in a different palette; fields stay out of TalkBack.
            onMain {
                opened = ReaderServerDialog(activity, ReaderTheme.DARK, settings).show()
                check(overviewContains("fixture-voice") && nodes().none { it is EditText })
                check(dialog().window!!.attributes.dimAmount == UiTheme.modalDimAmount(ReaderTheme.DARK))
                check(dialog().window!!.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0)
                positive().performClick()
                innerButton(lang("Видалити сервер", "Remove server")).performClick()
            }
            clickSupportDialog(lang("Видалити", "Remove"))
            waitUntil { settings.configured() == null && nodes().filterIsInstance<EditText>().size == 2 }
            check(settings.forNarration() == null)
        } finally {
            release.countDown()
            onMain {
                opened?.dismiss()
                activity.finish()
            }
            context.deleteSharedPreferences(prefsName)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
