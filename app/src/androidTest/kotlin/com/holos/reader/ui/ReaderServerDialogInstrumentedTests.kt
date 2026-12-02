package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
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
        fun ensureReachable(view: View, label: String) {
            view.requestRectangleOnScreen(Rect(0, 0, view.width.coerceAtLeast(1), view.height.coerceAtLeast(1)), true)
            val visible = Rect()
            val shownOnScreen = view.getGlobalVisibleRect(visible)
            check(shownOnScreen && visible.width() > 0 && visible.height() > 0 && view.isEnabled && view.isClickable) {
                "Control '$label' is not reachable via normal UI (shownOnScreen=$shownOnScreen, bounds=$visible, enabled=${view.isEnabled}, clickable=${view.isClickable})"
            }
        }
        fun diagnosticSnapshot(): String {
            var uiSummary = ""
            onMain {
                val d = opened
                val decor = d?.window?.decorView
                val showing = d?.isShowing == true
                val focused = d?.currentFocus
                val focusDesc = focused?.let { v ->
                    val r = Rect()
                    v.getGlobalVisibleRect(r)
                    "${v.javaClass.simpleName}@$r"
                } ?: "none"
                val imeVisible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    decor?.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                } else {
                    null
                }
                val visibleViews = if (showing && decor != null) descendants(decor).filter { it.isShown }.toList() else emptyList()
                val editCount = visibleViews.count { it is EditText }
                val buttons = visibleViews.filterIsInstance<Button>().map { b ->
                    val r = Rect()
                    val vis = b.getGlobalVisibleRect(r)
                    "'${b.text}'(vis=$vis,bounds=$r,en=${b.isEnabled})"
                }
                val texts = visibleViews.filterIsInstance<TextView>()
                    .filterNot { it is Button || it is EditText }
                    .map { it.text.toString().replace('\n', ' ').take(48) }
                    .filter { it.isNotBlank() }
                    .take(6)
                uiSummary = "dialogShowing=$showing, hasWindowFocus=${decor?.hasWindowFocus()}, focus=$focusDesc, imeVisible=$imeVisible, editTexts=$editCount, buttons=$buttons, texts=$texts"
            }
            val root = runCatching { instrumentation.uiAutomation.rootInActiveWindow }.getOrNull()
            val activeWin = if (root != null) {
                val r = Rect()
                root.getBoundsInScreen(r)
                val focusNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val focusNodeDesc = focusNode?.let { "${it.className}(text='${it.text?.toString()?.take(24)}')" } ?: "none"
                "pkg=${root.packageName}, cls=${root.className}, bounds=$r, inputFocus=$focusNodeDesc"
            } else {
                "null"
            }
            val configured = settings.configured()
            val overview = settings.overview()
            return "$uiSummary; activeWindow=[$activeWin]; calls=${calls.get()}; persisted=[host=${configured?.origin?.uri?.host}, active=${overview?.isActive}, hasToken=${configured?.token != null}]"
        }
        fun waitUntil(description: String, timeoutMs: Long = 5_000L, reached: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                var readyNow = false
                onMain { readyNow = reached() }
                if (readyNow) return
                if (SystemClock.elapsedRealtime() >= deadline) break
                SystemClock.sleep(35)
            }
            error("Timed out after ${timeoutMs}ms waiting for $description [${diagnosticSnapshot()}]")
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
            waitUntil("overview card to show tested voice 'fixture-voice' after saving first.invalid") {
                overviewContains("fixture-voice")
            }
            onMain {
                check(settings.overview()?.isActive == false)
                check(nodes().none { it is EditText })
                check(!overviewContains("fixture-secret"))
                check(overviewContains(lang("Токен доступу збережено", "Access token saved")))
                check(nodes().filterIsInstance<TextView>().any { it.isAccessibilityHeading })
                val enableBtn = innerButton(lang("Увімкнути віддалене озвучення", "Enable remote narration"))
                ensureReachable(enableBtn, "Enable remote narration")
                enableBtn.performClick()
            }
            clickSupportDialog(lang("Скасувати", "Cancel"))
            check(settings.overview()?.isActive == false)
            onMain {
                innerButton(lang("Увімкнути віддалене озвучення", "Enable remote narration")).performClick()
            }
            clickSupportDialog(lang("Дозволити", "Allow"))
            waitUntil("remote narration to become active after confirming Allow dialog") {
                settings.overview()?.isActive == true
            }
            onMain {
                positive().performClick()
                setAddress("old.invalid")
                positive().performClick()
            }
            waitUntil("editor to show unsupported-server error for old.invalid") {
                overviewContains(lang("Налаштування не змінено.", "Settings were not changed."))
            }
            check(settings.overview()?.isActive == true)
            check(settings.configured()?.origin?.uri?.host == "first.invalid")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitUntil("Back from editor to return to saved overview card (dialog showing with no EditText)") {
                dialog().isShowing && nodes().none { it is EditText }
            }
            onMain {
                check(settings.overview()?.isActive == true)
                ensureReachable(positive(), "Edit")
                positive().performClick()
            }
            instrumentation.waitForIdleSync()
            onMain {
                val removeBtn = innerButton(lang("Видалити сервер", "Remove server"))
                ensureReachable(removeBtn, "Remove server")
                removeBtn.performClick()
            }
            clickSupportDialog(lang("Скасувати", "Cancel"))
            check(settings.overview()?.isActive == true)
            onMain {
                setAddress("second.invalid")
                ensureReachable(positive(), "Test and save")
                positive().performClick()
            }
            waitUntil("saving second.invalid to persist host and return to overview card") {
                settings.configured()?.origin?.uri?.host == "second.invalid" && nodes().none { it is EditText }
            }
            check(settings.overview()?.isActive == false)
            check(settings.configured()?.token == null)
            check(calls.get() == 4)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitUntil("Back from saved overview card to dismiss the dialog") {
                !dialog().isShowing
            }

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
            waitUntil("Remove server confirmation to clear endpoint and reopen 2-input editor") {
                settings.configured() == null && nodes().filterIsInstance<EditText>().size == 2
            }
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
