package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderCapabilities
import com.holos.reader.remote.ReaderOrigin
import com.holos.reader.remote.ReaderLanDiscovery
import com.holos.reader.remote.ReaderLanEmptyReason
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderSyncController
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncRunResult
import com.holos.reader.remote.readingSyncWriteBlockedMessage
import com.holos.reader.remote.validReaderToken
import com.holos.reader.tts.ReaderTheme
import java.util.concurrent.atomic.AtomicBoolean

internal class ReaderServerDialog(
    private val activity: Activity,
    private val theme: ReaderTheme,
    private val settings: ReaderServerSettings = ReaderServerSettings(activity),
    private val testServer: (ReaderServerSettings.Endpoint, ReaderRequestCancellation) -> ReaderCapabilities = { endpoint, cancel ->
        ReaderApiV1(endpoint.origin, endpoint.token, activity.applicationContext, endpoint.confirmedPlainLan).discover(cancel)
    },
) {
    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

    private sealed interface State {
        data object Overview : State
        data class Editor(val replacing: ReaderServerSettings.Endpoint?, val phase: Phase = Phase.Ready) : State
    }

    private sealed interface Phase {
        data object Ready : Phase
        data object Discovered : Phase
        data class Testing(val cancel: ReaderRequestCancellation, val stopped: AtomicBoolean) : Phase
        data class Error(val text: String) : Phase
    }

    fun show(onDismiss: (() -> Unit)? = null): AlertDialog {
        val colors = UiTheme.palette(theme)
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
        var state: State = if (settings.configured() != null) State.Overview else State.Editor(null)
        var cancelBrowse: (() -> Unit)? = null
        var backCallback: Any? = null
        var onEditorBack: () -> Unit = {}
        var manualSyncRunning = false
        lateinit var dialog: AlertDialog

        fun label(size: Float = 14f, muted: Boolean = false) = TextView(activity).apply {
            textSize = size
            setTextColor(if (muted) colors.secondaryText else colors.primaryText)
        }

        fun action(textValue: String) = Button(activity).apply {
            text = textValue
            minHeight = dp(48)
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(colors.secondaryText, colors.accentBlue),
            ))
        }

        val originSummary = label(16f).apply { setTextIsSelectable(true) }
        val voiceSummary = label(muted = true)
        val modeSummary = label(16f).apply {
            isAccessibilityHeading = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val credentialSummary = label(muted = true)
        val overviewNotice = label(muted = true).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val narration = action("")
        val syncSummary = label(muted = true)
        val syncWriteStatus = label().apply {
            text = readingSyncWriteBlockedMessage(activity)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val syncToggle = action("")
        val syncNow = action("")
        val syncRecovery = action(tr("Відновити синхронізацію читання", "Recover reading sync"))
        val syncReview = action("")
        val overview = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(modeSummary)
            addView(originSummary, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(voiceSummary)
            addView(credentialSummary)
            addView(overviewNotice)
            addView(narration, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(syncSummary, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(syncWriteStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(syncToggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(syncNow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(syncRecovery, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }

        val address = EditText(activity).apply {
            id = View.generateViewId()
            hint = "https://server.example"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            isSaveEnabled = false
            setTextColor(colors.primaryText)
            setHintTextColor(colors.secondaryText)
        }
        val addressLabel = label().apply {
            text = tr("Адреса сервера", "Server address")
            labelFor = address.id
        }
        val token = EditText(activity).apply {
            id = View.generateViewId()
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            setTextColor(colors.primaryText)
            setHintTextColor(colors.secondaryText)
        }
        val tokenLabel = label().apply {
            text = tr("Токен доступу (необов’язково)", "Access token (optional)")
            labelFor = token.id
        }
        val removeSavedToken = CheckBox(activity).apply {
            text = tr("Не використовувати збережений токен", "Do not use the saved token")
            setTextColor(colors.primaryText)
            minHeight = dp(48)
            setOnCheckedChangeListener { _, checked -> token.isEnabled = !checked && (state as? State.Editor)?.phase !is Phase.Testing }
        }
        val plainLanMode = CheckBox(activity).apply {
            text = tr("Приватна мережа без HTTPS (без шифрування)", "Private LAN without HTTPS (unencrypted)")
            setTextColor(colors.primaryText)
            minHeight = dp(48)
        }
        val discover = action(tr("Знайти у локальній мережі", "Discover on LAN"))
        val remove = action(tr("Видалити сервер", "Remove server"))
        val status = label(muted = true).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val editor = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(addressLabel)
            addView(address)
            addView(plainLanMode)
            addView(discover)
            addView(tokenLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(token)
            addView(removeSavedToken)
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(remove)
        }
        val scroll = ScrollView(activity).apply {
            isFocusableInTouchMode = true
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), 0, dp(20), dp(8))
                addView(overview)
                addView(editor)
                addView(syncReview, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            })
        }

        fun cancelActiveTest() {
            val test = (state as? State.Editor)?.phase as? Phase.Testing ?: return
            test.stopped.set(true)
            test.cancel.disconnect()
        }

        fun hideKeyboard() {
            val keyboard = activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            dialog.window?.decorView?.windowToken?.let { keyboard?.hideSoftInputFromWindow(it, 0) }
            address.clearFocus()
            token.clearFocus()
        }

        fun syncBackCallback() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            val shouldIntercept = dialog.isShowing && state is State.Editor && settings.configured() != null
            if (shouldIntercept && backCallback == null) {
                val callback = OnBackInvokedCallback {
                    if (state is State.Editor && settings.configured() != null) {
                        onEditorBack()
                    }
                }
                dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback,
                )
                backCallback = callback
            } else if (!shouldIntercept && backCallback != null) {
                (backCallback as? OnBackInvokedCallback)?.let {
                    dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
                }
                backCallback = null
            }
        }

        fun renderWriteStatus() {
            val blocked = state == State.Overview && ReaderSyncController.isWriteBlocked(activity)
            syncWriteStatus.visibility = if (blocked) View.VISIBLE else View.GONE
        }

        fun render() {
            val editing = state as? State.Editor
            val testing = editing?.phase is Phase.Testing
            val saved = settings.overview()
            overview.visibility = if (editing == null) View.VISIBLE else View.GONE
            editor.visibility = if (editing != null) View.VISIBLE else View.GONE

            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            dialog.setTitle(when {
                editing == null -> tr("Сервер озвучення", "Narration server")
                editing.replacing == null -> tr("Підключити сервер озвучення", "Connect a narration server")
                else -> tr("Змінити сервер озвучення", "Edit narration server")
            })
            positive.text = if (editing == null) tr("Змінити", "Edit") else tr("Перевірити й зберегти", "Test and save")
            positive.isEnabled = !testing
            negative.text = if (editing == null) tr("Закрити", "Close") else tr("Скасувати", "Cancel")

            val reviewable = runCatching {
                BookDatabase(activity.applicationContext).use { AnnotationsDialog.listSyncConflicts(it) }
            }.getOrDefault(emptyList())
            val count = reviewable.size
            syncReview.visibility = if (count == 0) View.GONE else View.VISIBLE
            if (count > 0) {
                syncReview.text = if (reviewable.all { it.entityType == SyncEntityType.ANNOTATION }) {
                    tr("Конфлікти нотаток ($count) — переглянути", "Note sync conflicts ($count) — review")
                } else {
                    tr("Переглянути зміни синхронізації ($count)", "Review reading sync changes ($count)")
                }
            }

            if (editing == null && saved != null) {
                originSummary.text = saved.endpoint.origin.address
                voiceSummary.text = saved.voice?.let { voice ->
                    tr("Голос: ${voice.name} · ${voice.sampleRate} Гц", "Voice: ${voice.name} · ${voice.sampleRate} Hz")
                } ?: tr("Голос з’явиться після повторної перевірки.", "Voice will appear after the next connection test.")
                modeSummary.text = if (saved.isActive) tr("Віддалене озвучення активне", "Remote narration active")
                    else tr("Сервер збережено · озвучення на пристрої", "Server saved · on-device narration")
                credentialSummary.text = listOfNotNull(
                    tr("Токен доступу збережено", "Access token saved").takeIf { saved.endpoint.token != null },
                    tr("Приватна мережа без шифрування", "Unencrypted private LAN").takeIf { saved.endpoint.origin.isPrivateLanHttp },
                ).joinToString(" · ")
                credentialSummary.visibility = if (credentialSummary.text.isBlank()) View.GONE else View.VISIBLE
                narration.text = if (saved.isActive) tr("Озвучувати на пристрої", "Use on-device narration")
                    else tr("Увімкнути віддалене озвучення", "Enable remote narration")
                val syncAvailable = saved.sync != null && !saved.endpoint.token.isNullOrBlank()
                val syncActive = syncAvailable && saved.isSyncActive
                syncSummary.visibility = if (syncAvailable) View.VISIBLE else View.GONE
                syncToggle.visibility = if (syncAvailable) View.VISIBLE else View.GONE
                syncNow.visibility = if (syncActive) View.VISIBLE else View.GONE
                syncNow.isEnabled = !manualSyncRunning
                syncNow.text = if (manualSyncRunning) tr("Синхронізація…", "Syncing…")
                    else tr("Синхронізувати зараз", "Sync now")
                renderWriteStatus()
                syncRecovery.visibility = if (syncActive) View.VISIBLE else View.GONE
                if (syncAvailable) {
                    syncSummary.text = if (saved.isSyncActive) {
                        tr(
                            "Синхронізація активна · лише позиція, закладки й нотатки (без EPUB, аудіо та статистики).",
                            "Reading sync active · position, bookmarks & notes only (excludes EPUBs, audio & stats).",
                        )
                    } else {
                        tr(
                            "Синхронізація вимкнена (0 запитів) · надсилає лише позицію, закладки й нотатки після увімкнення.",
                            "Reading sync off (0 requests) · sends only position, bookmarks & notes if enabled.",
                        )
                    }
                    syncToggle.text = if (saved.isSyncActive) {
                        tr("Вимкнути синхронізацію", "Disable reading sync")
                    } else {
                        tr("Увімкнути синхронізацію", "Enable reading sync")
                    }
                }
                overviewNotice.visibility = if (overviewNotice.text.isBlank()) View.GONE else View.VISIBLE
            } else if (editing != null) {
                address.isEnabled = !testing
                token.isEnabled = !testing && !removeSavedToken.isChecked
                plainLanMode.isEnabled = !testing
                discover.isEnabled = !testing
                removeSavedToken.isEnabled = !testing
                removeSavedToken.visibility = if (editing.replacing?.token != null) View.VISIBLE else View.GONE
                remove.isEnabled = !testing
                remove.visibility = if (editing.replacing != null) View.VISIBLE else View.GONE
                status.text = when (val phase = editing.phase) {
                    Phase.Ready -> tr("Перевірка не надсилає текст книги.", "The connection test sends no book text.")
                    Phase.Discovered -> tr(
                        "Сервер знайдено. Перевірте адресу, перш ніж зберігати.",
                        "Server discovered. Review the address before testing and saving.",
                    )
                    is Phase.Testing -> tr("Перевірка підключення…", "Testing connection…")
                    is Phase.Error -> phase.text
                }
            }
            syncBackCallback()
        }

        fun clearDraft() {
            cancelActiveTest()
            cancelBrowse?.invoke()
            cancelBrowse = null
            hideKeyboard()
            token.text.clear()
            token.error = null
            address.error = null
            removeSavedToken.isChecked = false
        }

        fun enterEditor(saved: ReaderServerSettings.Endpoint?) {
            state = State.Editor(saved)
            overviewNotice.text = ""
            address.setText(saved?.origin?.address.orEmpty())
            plainLanMode.isChecked = saved?.origin?.isPrivateLanHttp == true
            token.hint = if (saved?.token != null) tr("Порожнє поле залишить токен для цієї адреси", "Leave blank to keep the token for this address")
                else tr("За потреби", "If required")
            scroll.fullScroll(View.FOCUS_UP)
            render()
        }

        fun leaveEditor() {
            clearDraft()
            if (settings.configured() == null) {
                dialog.dismiss()
            } else {
                state = State.Overview
                render()
                scroll.fullScroll(View.FOCUS_UP)
            }
        }
        onEditorBack = ::leaveEditor

        val built = UiTheme.dialogBuilder(activity, theme)
            .setTitle(tr("Сервер озвучення", "Narration server"))
            .setView(scroll)
            .setPositiveButton(tr("Змінити", "Edit"), null)
            .setNegativeButton(tr("Закрити", "Close"), null)
            .create()
        built.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        dialog = UiTheme.showThemedDialog(built, theme)
        val stopObservingWriteStatus = ReaderSyncController.observeWriteStatus {
            if (dialog.isShowing) renderWriteStatus()
        }
        dialog.setOnDismissListener {
            stopObservingWriteStatus()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                (backCallback as? OnBackInvokedCallback)?.let {
                    dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
                }
                backCallback = null
            }
            clearDraft()
            onDismiss?.invoke()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            dialog.setOnKeyListener { _, key, event ->
                if (key != android.view.KeyEvent.KEYCODE_BACK || event.action != android.view.KeyEvent.ACTION_UP ||
                    state !is State.Editor || settings.configured() == null) {
                    false
                } else {
                    leaveEditor()
                    true
                }
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            if (state is State.Editor) leaveEditor() else dialog.dismiss()
        }

        fun runManualSync() {
            if (manualSyncRunning) return
            manualSyncRunning = true
            overviewNotice.text = ""
            render()
            ReaderSyncController.syncAsync(activity.applicationContext) { result ->
                activity.runOnUiThread {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    manualSyncRunning = false
                    if (state == State.Overview) {
                        overviewNotice.text = when (result) {
                            is SyncRunResult.Synced -> tr("Синхронізацію завершено.", "Reading sync complete.")
                            is SyncRunResult.RecoveryRequired -> result.reason
                            is SyncRunResult.Offline -> when (result.reason) {
                                ReaderApiProblem.BUSY.name -> message(ReaderApiProblem.BUSY)
                                ReaderApiProblem.NETWORK.name -> message(ReaderApiProblem.NETWORK)
                                ReaderApiProblem.SERVER.name -> message(ReaderApiProblem.SERVER)
                                else -> tr("Не вдалося завершити синхронізацію. Спробуйте знову.", "Could not finish reading sync. Try again.")
                            }
                            is SyncRunResult.WriteBlocked, SyncRunResult.Disabled -> ""
                        }
                    }
                    render()
                }
            }
        }

        syncNow.setOnClickListener { runManualSync() }
        syncToggle.setOnClickListener {
            val saved = settings.overview() ?: return@setOnClickListener
            overviewNotice.text = ""
            if (saved.isSyncActive) {
                settings.disableSync()
                render()
            } else if (settings.enableSync(saved.endpoint) && !manualSyncRunning) {
                runManualSync()
            } else {
                render()
            }
        }

        fun reviewSyncChanges() {
            AnnotationsDialog.showSyncConflictsDialog(activity, theme) {
                if (dialog.isShowing) render()
            }
        }

        syncReview.setOnClickListener { reviewSyncChanges() }
        syncRecovery.setOnClickListener {
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(activity, theme)
                    .setTitle(tr("Відновити синхронізацію читання", "Recover reading sync"))
                    .setMessage(tr(
                        "Reader перевірить журнал цього сервера. Старі ненадіслані зміни залишаться на пристрої. Перед надсиланням їх можна переглянути.",
                        "Reader will verify this server's history. Old unsent changes stay on this device and can be reviewed before sending.",
                    ))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    .setPositiveButton(tr("Перевірити й переглянути", "Verify and review")) { _, _ ->
                        if (!dialog.isShowing || state != State.Overview) return@setPositiveButton
                        syncRecovery.isEnabled = false
                        ReaderSyncController.recoverReadingSync(activity.applicationContext) { result, conflicts ->
                            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@recoverReadingSync
                            syncRecovery.isEnabled = true
                            overviewNotice.text = when (result) {
                                is SyncRunResult.RecoveryRequired -> result.reason
                                is SyncRunResult.Offline -> tr("Не вдалося перевірити журнал. Спробуйте знову.", "History could not be verified. Try again.")
                                is SyncRunResult.Synced -> if (conflicts.isEmpty()) tr("Журнал перевірено; немає змін для перегляду.", "History verified; no changes to review.") else ""
                                is SyncRunResult.WriteBlocked -> readingSyncWriteBlockedMessage(activity)
                                SyncRunResult.Disabled -> ""
                            }
                            render()
                            if (conflicts.isNotEmpty() && state == State.Overview) reviewSyncChanges()
                        }
                    }
                    .create(),
                theme,
            )
        }
        narration.setOnClickListener {
            val current = settings.overview() ?: return@setOnClickListener
            if (current.isActive) {
                settings.disableNarration()
                render()
                return@setOnClickListener
            }
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(activity, theme)
                    .setTitle(tr("Дозволити надсилання тексту?", "Allow sending book text?"))
                    .setMessage(tr(
                        "Під час віддаленого озвучення вибрані уривки надсилатимуться на ${current.endpoint.origin.address}.",
                        "During remote narration, selected passages will be sent to ${current.endpoint.origin.address}.",
                    ))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    .setPositiveButton(tr("Дозволити", "Allow")) { _, _ ->
                        if (dialog.isShowing && state == State.Overview) {
                            if (!settings.enableNarration(current.endpoint)) overviewNotice.text = tr(
                                "Налаштування сервера змінилися. Перевірте адресу знову.",
                                "Server settings changed. Review the address again.",
                            )
                            if (settings.configured() == null) enterEditor(null) else render()
                        }
                    },
                theme,
            )
        }

        remove.setOnClickListener {
            val editing = state as? State.Editor ?: return@setOnClickListener
            val expected = editing.replacing ?: return@setOnClickListener
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(activity, theme)
                    .setTitle(tr("Видалити сервер озвучення?", "Remove narration server?"))
                    .setMessage(tr(
                        "Збережені адресу й токен буде видалено. Озвучення повернеться на пристрій.",
                        "The saved address and token will be removed. Narration will return to this device.",
                    ))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    .setPositiveButton(tr("Видалити", "Remove")) { _, _ ->
                        if (!dialog.isShowing || state !== editing) return@setPositiveButton
                        if (settings.removeExpected(expected)) {
                            clearDraft()
                            enterEditor(null)
                        } else {
                            state = editing.copy(phase = Phase.Error(tr(
                                "Збережені налаштування змінилися. Скасуйте й відкрийте редагування знову.",
                                "The saved settings changed. Cancel and reopen editing.",
                            )))
                            render()
                        }
                    },
                theme,
            )
        }

        discover.setOnClickListener {
            val editing = state as? State.Editor ?: return@setOnClickListener
            hideKeyboard()
            cancelBrowse?.invoke()
            cancelBrowse = browse(dialog) { candidate ->
                if (state !== editing) return@browse
                address.setText(candidate.address)
                plainLanMode.isChecked = candidate.isPrivateLanHttp
                token.text.clear()
                removeSavedToken.isChecked = false
                state = editing.copy(phase = Phase.Discovered)
                render()
            }
        }

        fun startTest(editing: State.Editor, origin: ReaderOrigin, replacement: String?, dropToken: Boolean, confirmed: Boolean) {
            if (!dialog.isShowing || state !== editing) return
            val changed = tr(
                "Збережені налаштування змінилися. Скасуйте й відкрийте редагування знову.",
                "The saved settings changed. Cancel and reopen editing.",
            )
            if (!settings.matchesSavedEndpoint(editing.replacing)) {
                state = editing.copy(phase = Phase.Error(changed))
                render()
                return
            }
            val candidate = settings.endpointForTest(origin, replacement, dropToken, confirmed)
            if (!validReaderToken(candidate.token)) {
                token.error = tr("Перевірте токен доступу", "Check the access token")
                token.requestFocus()
                return
            }
            hideKeyboard()
            token.error = null
            address.error = null
            val stopped = AtomicBoolean(false)
            val phase = Phase.Testing(ReaderRequestCancellation(stopped::get), stopped)
            val inFlight = editing.copy(phase = phase)
            state = inFlight
            render()
            Thread({
                val result = runCatching { testServer(candidate, phase.cancel) }
                activity.runOnUiThread {
                    if (state !== inFlight || stopped.get() || !dialog.isShowing || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    val caps = result.getOrNull()
                    when {
                        caps == null -> state = editing.copy(phase = Phase.Error(message((result.exceptionOrNull() as? ReaderApiException)?.problem)))
                        !caps.live.acceptsPreparedText -> state = editing.copy(phase = Phase.Error(tr(
                            "Сервер не підтримує підготовлений текст Reader. Налаштування не змінено.",
                            "The server does not support prepared Reader text. Settings were not changed.",
                        )))
                        !settings.saveTested(candidate, caps, editing.replacing) -> state = editing.copy(phase = Phase.Error(changed))
                        else -> {
                            token.text.clear()
                            state = State.Overview
                            overviewNotice.text = tr("Сервер перевірено й збережено.", "Connection tested and saved.")
                            scroll.fullScroll(View.FOCUS_UP)
                        }
                    }
                    render()
                }
            }, "ReaderServerDiscovery").start()
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val editing = state as? State.Editor
            if (editing == null) {
                enterEditor(settings.configured())
                return@setOnClickListener
            }
            if (editing.phase is Phase.Testing) return@setOnClickListener
            val origin = try {
                if (plainLanMode.isChecked) ReaderOrigin.parsePrivateLanAddress(address.text.toString())
                else ReaderOrigin.parseUserAddress(address.text.toString())
            } catch (_: IllegalArgumentException) {
                address.error = if (plainLanMode.isChecked) tr(
                    "Введіть приватну IPv4-адресу або ULA IPv6 у дужках, наприклад 192.168.1.20:8443.",
                    "Enter a private IPv4 address or bracketed ULA IPv6, such as 192.168.1.20:8443.",
                ) else tr(
                    "Введіть HTTPS-адресу або ім’я хоста з портом, без шляху й облікових даних.",
                    "Enter an HTTPS address or host and optional port, without a path or credentials.",
                )
                address.requestFocus()
                return@setOnClickListener
            }
            val replacement = token.text.toString().trim().ifEmpty { null }
            val dropToken = removeSavedToken.isChecked
            if (!origin.isPrivateLanHttp) startTest(editing, origin, replacement, dropToken, false) else {
                hideKeyboard()
                UiTheme.showThemedDialog(
                    UiTheme.dialogBuilder(activity, theme)
                        .setTitle(tr("Дозволити незашифроване підключення?", "Allow an unencrypted connection?"))
                        .setMessage(tr(
                            "Цей пристрій з’єднається з ${origin.address} без HTTPS. Люди в цій мережі можуть читати або змінювати токен, текст книги й аудіо. Продовжуйте лише у своїй довіреній локальній мережі.",
                            "This device will connect to ${origin.address} without HTTPS. People on this network can read or alter the token, book text and audio. Continue only on a local network you trust.",
                        ))
                        .setNegativeButton(tr("Скасувати", "Cancel"), null)
                        .setPositiveButton(tr("Перевірити без HTTPS", "Test without HTTPS")) { _, _ ->
                            startTest(editing, origin, replacement, dropToken, true)
                        },
                    theme,
                )
            }
        }
        if (state is State.Editor) enterEditor(null) else render()
        scroll.requestFocus()
        return dialog
    }

    private fun browse(parent: AlertDialog, onSelected: (ReaderOrigin) -> Unit): () -> Unit {
        val search = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, theme)
                .setTitle(tr("Пошук Holos Reader…", "Finding Holos Reader…"))
                .setMessage(tr("Шукаємо лише цей сервіс у локальній мережі.", "Looking for this service on your local network only."))
                .setNegativeButton(tr("Скасувати", "Cancel"), null),
            theme,
        )
        val discovery = ReaderLanDiscovery(activity.applicationContext) { browse ->
            search.dismiss()
            if (!parent.isShowing || activity.isFinishing || activity.isDestroyed) return@ReaderLanDiscovery
            val title = tr("Сервери Holos Reader", "Holos Reader servers")
            val result = UiTheme.dialogBuilder(activity, theme).setTitle(title)
                .setNegativeButton(tr("Закрити", "Close"), null)
            if (browse.candidates.isEmpty()) result.setMessage(when (browse.emptyReason) {
                ReaderLanEmptyReason.START_FAILED -> tr(
                    "Не вдалося запустити пошук. Введіть адресу вручну.", "Discovery could not start. Enter the address manually.",
                )
                ReaderLanEmptyReason.NO_ANNOUNCEMENTS -> tr(
                    "Сервісів не знайдено. Введіть адресу вручну.", "No services found. Enter the address manually.",
                )
                ReaderLanEmptyReason.UNRESOLVED -> tr(
                    "Сервіс виявлено, але не вдалося отримати його адресу. Введіть IP-адресу й порт вручну.",
                    "A service was found, but its address could not be resolved. Enter the IP address and port manually.",
                )
                ReaderLanEmptyReason.INCOMPATIBLE -> tr(
                    "Виявлені сервіси не надали сумісної адреси. Введіть адресу вручну.",
                    "The discovered services did not provide a compatible address. Enter the address manually.",
                )
            }) else {
                val choices = browse.candidates.map { candidate ->
                    val label = if (candidate.origin.isPrivateLanHttp) tr("Без шифрування", "Unencrypted") else tr("HTTPS", "HTTPS")
                    "${candidate.name} · $label\n${candidate.origin.address}"
                }.toTypedArray()
                result.setItems(choices) { _, which -> onSelected(browse.candidates[which].origin) }
            }
            UiTheme.showThemedDialog(result, theme)
        }
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityStopped(a: Activity) { if (a === activity) search.dismiss() }
            override fun onActivityDestroyed(a: Activity) { if (a === activity) search.dismiss() }
        }
        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        search.setOnDismissListener {
            discovery.cancel()
            activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        }
        discovery.start()
        return { if (search.isShowing) search.dismiss() }
    }

    private fun message(problem: ReaderApiProblem?): String = when (problem) {
        ReaderApiProblem.AUTHENTICATION -> tr("Сервер відхилив токен доступу.", "The server rejected the access token.")
        ReaderApiProblem.DIRECT_LAN_REQUIRED -> tr(
            "Не вдалося вибрати прямий маршрут Wi-Fi або Ethernet до сервера. Якщо він доступний іншим маршрутом, введіть його довірену HTTPS-адресу.",
            "No direct Wi-Fi or Ethernet route could be selected. If the server is reachable another way, enter its trusted HTTPS address.",
        )
        ReaderApiProblem.LAN_POLICY_DENIED -> tr(
            "Android не дозволив пряме з’єднання. Залиште VPN увімкненим і спробуйте довірену HTTPS-адресу сервера, якщо вона доступна.",
            "Android did not allow the direct connection. Keep your VPN on and use the server’s trusted HTTPS address if reachable.",
        )
        ReaderApiProblem.TLS -> tr(
            "Не вдалося перевірити сертифікат HTTPS. Введіть ім’я сервера із сертифіката. IP-адреса працює, якщо її вказано в довіреному сертифікаті.",
            "HTTPS certificate verification failed. Use the hostname in the certificate. An IP address works if it is listed in the trusted certificate.",
        )
        ReaderApiProblem.INCOMPATIBLE -> tr("Сервер має підтримувати Reader API v1.", "The server must support Reader API v1.")
        ReaderApiProblem.REDIRECT -> tr("Введіть кінцеву HTTPS-адресу сервера.", "Enter the final HTTPS server address.")
        ReaderApiProblem.BUSY -> tr("Сервер зайнятий. Спробуйте пізніше.", "The server is busy. Try again later.")
        ReaderApiProblem.SERVER -> tr("Сервер повернув помилку.", "The server returned an error.")
        else -> tr("Не вдалося підключитися до сервера.", "Could not connect to the server.")
    }
}
