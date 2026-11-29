package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderOrigin
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.ReaderTheme
import java.util.concurrent.atomic.AtomicBoolean

internal class ReaderServerDialog(private val activity: Activity, private val theme: ReaderTheme) {
    private fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)

    fun show(onDismiss: (() -> Unit)? = null) {
        val settings = ReaderServerSettings(activity)
        val saved = settings.configured()
        val colors = UiTheme.palette(theme)
        val savedDetails = TextView(activity).apply { setTextColor(colors.primaryText) }
        val address = EditText(activity).apply {
            hint = tr("Адреса сервера", "Server address")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(saved?.origin?.address.orEmpty())
        }
        val token = EditText(activity).apply {
            hint = tr("Новий токен доступу (необов’язково)", "New access token (optional)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val removeSavedToken = CheckBox(activity).apply {
            text = tr("Видалити збережений токен", "Remove saved token")
            setTextColor(colors.primaryText)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setOnCheckedChangeListener { _, checked -> token.isEnabled = !checked }
        }
        val status = TextView(activity).apply {
            text = tr(
                "Щоб зберегти адресу, натисніть «Перевірити й зберегти». Перевірка не надсилає текст книги.",
                "Use Test and save to store this address. The test sends no book text.",
            )
            setTextColor(colors.primaryText)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val narration = Button(activity)
        fun updateSavedConfiguration() {
            val current = settings.configured()
            val enabled = settings.forNarration() != null
            val tokenSaved = current?.token != null
            savedDetails.visibility = if (current == null) View.GONE else View.VISIBLE
            savedDetails.text = current?.let {
                val tokenStatus = if (tokenSaved) tr(
                    "Токен збережено. Залиште поле нового токена порожнім, щоб використати його для цієї адреси.",
                    "Access token saved. Leave the new token blank to keep it for this address.",
                ) else tr("Токен доступу не збережено.", "No access token saved.")
                tr("Збережена HTTPS-адреса\n${it.origin.address}", "Saved HTTPS address\n${it.origin.address}") + "\n" + tokenStatus
            }.orEmpty()
            removeSavedToken.visibility = if (tokenSaved) View.VISIBLE else View.GONE
            narration.visibility = if (current == null) View.GONE else View.VISIBLE
            narration.text = if (enabled) tr("Повернути локальне озвучення", "Use local narration")
                else tr("Увімкнути віддалене озвучення", "Enable remote narration")
        }
        narration.setOnClickListener {
            if (settings.forNarration() != null) {
                settings.disableNarration()
                updateSavedConfiguration()
                return@setOnClickListener
            }
            val current = settings.configured() ?: return@setOnClickListener
            UiTheme.showThemedDialog(
                UiTheme.dialogBuilder(activity, theme)
                    .setTitle(tr("Дозволити надсилання тексту?", "Allow sending book text?"))
                    .setMessage(tr(
                        "Під час віддаленого озвучення вибрані уривки надсилатимуться на ${current.origin.address}.",
                        "During remote narration, selected passages will be sent to ${current.origin.address}.",
                    ))
                    .setNegativeButton(tr("Скасувати", "Cancel"), null)
                    .setPositiveButton(tr("Дозволити", "Allow")) { _, _ ->
                        settings.enableNarration(current)
                        updateSavedConfiguration()
                    },
                theme,
            )
        }
        updateSavedConfiguration()
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(savedDetails)
            addView(address)
            addView(token)
            addView(removeSavedToken)
            addView(status)
            addView(narration)
        }
        var cancelTest: (() -> Unit)? = null
        val dialog = UiTheme.showThemedDialog(
            UiTheme.dialogBuilder(activity, theme)
                .setTitle(tr("Сервер озвучення", "Narration server"))
                .setView(ScrollView(activity).apply { addView(form) })
                .setPositiveButton(tr("Перевірити й зберегти", "Test and save"), null)
                .setNeutralButton(tr("Видалити сервер", "Remove server")) { _, _ -> settings.remove() }
                .setNegativeButton(tr("Закрити", "Close"), null),
            theme,
        )
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = saved != null
        dialog.setOnDismissListener {
            cancelTest?.invoke()
            onDismiss?.invoke()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val origin = try {
                ReaderOrigin.parseUserAddress(address.text.toString())
            } catch (_: IllegalArgumentException) {
                address.error = tr(
                    "Введіть ім’я хоста й порт, наприклад reader.example:8443, або HTTPS-адресу без шляху й облікових даних.",
                    "Enter a host and optional port, such as reader.example:8443, or an HTTPS address without a path or credentials.",
                )
                return@setOnClickListener
            }
            address.error = null
            val candidate = settings.endpointForTest(
                origin,
                replacementToken = token.text.toString().trim().ifEmpty { null },
                removeSavedToken = removeSavedToken.isChecked,
            )
            val api = try {
                ReaderApiV1(origin, candidate.token)
            } catch (_: IllegalArgumentException) {
                token.error = tr("Перевірте токен доступу", "Check the access token")
                return@setOnClickListener
            }
            token.error = null
            val test = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val remove = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            narration.isEnabled = false
            test.isEnabled = false
            remove.isEnabled = false
            address.isEnabled = false
            token.isEnabled = false
            removeSavedToken.isEnabled = false
            status.text = tr("Перевіряю підключення…", "Testing connection…")
            val stopped = AtomicBoolean(false)
            val cancellation = ReaderRequestCancellation(stopped::get)
            cancelTest = {
                stopped.set(true)
                cancellation.disconnect()
            }
            Thread({
                val result = runCatching { api.discover(cancellation) }
                activity.runOnUiThread {
                    if (stopped.get() || !dialog.isShowing || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    cancelTest = null
                    result.fold(
                        onSuccess = { caps ->
                            settings.save(candidate)
                            address.setText(origin.address)
                            token.text.clear()
                            removeSavedToken.isChecked = false
                            status.text = if (caps.live.acceptsPreparedText) tr(
                                "Сервер збережено. Голос ${caps.live.voice}, ${caps.live.sampleRate} Гц.",
                                "Server saved. Voice ${caps.live.voice}, ${caps.live.sampleRate} Hz.",
                            ) else tr(
                                "Сервер збережено. Цей голос не підтримує підготовлений текст Reader.",
                                "Server saved. This voice does not support prepared Reader text.",
                            )
                        },
                        onFailure = { status.text = message((it as? ReaderApiException)?.problem) },
                    )
                    updateSavedConfiguration()
                    narration.isEnabled = true
                    test.isEnabled = true
                    remove.isEnabled = settings.configured() != null
                    address.isEnabled = true
                    token.isEnabled = !removeSavedToken.isChecked
                    removeSavedToken.isEnabled = true
                }
            }, "ReaderServerDiscovery").apply { start() }
        }
    }

    private fun message(problem: ReaderApiProblem?): String = when (problem) {
        ReaderApiProblem.AUTHENTICATION -> tr("Сервер відхилив токен доступу.", "The server rejected the access token.")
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
