package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Bundle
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
import com.holos.reader.remote.ReaderLanDiscovery
import com.holos.reader.remote.ReaderLanEmptyReason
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
        val plainLanMode = CheckBox(activity).apply {
            text = tr("Приватна мережа без HTTPS (без шифрування)", "Private LAN without HTTPS (unencrypted)")
            setTextColor(colors.primaryText)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            isChecked = saved?.origin?.isPrivateLanHttp == true
        }
        val discover = Button(activity).apply {
            text = tr("Знайти Holos Reader у локальній мережі", "Discover Holos Reader on LAN")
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
                (if (it.origin.isPrivateLanHttp) tr(
                    "Збережена незашифрована адреса LAN\n${it.origin.address}",
                    "Saved unencrypted LAN address\n${it.origin.address}",
                ) else tr("Збережена HTTPS-адреса\n${it.origin.address}", "Saved HTTPS address\n${it.origin.address}")) + "\n" + tokenStatus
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
            addView(plainLanMode)
            addView(discover)
            addView(token)
            addView(removeSavedToken)
            addView(status)
            addView(narration)
        }
        var cancelTest: (() -> Unit)? = null
        var cancelBrowse: (() -> Unit)? = null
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
            cancelBrowse?.invoke()
            onDismiss?.invoke()
        }
        discover.setOnClickListener {
            cancelBrowse?.invoke()
            cancelBrowse = browse(dialog) { candidate ->
                address.setText(candidate.address)
                plainLanMode.isChecked = candidate.isPrivateLanHttp
                token.text.clear()
                removeSavedToken.isChecked = false
                status.text = tr(
                    "Сервер знайдено, але не перевірено. Перевірте адресу й натисніть «Перевірити й зберегти».",
                    "Discovered, not verified. Review the address and tap Test and save.",
                )
            }
        }

        fun startTest(origin: ReaderOrigin, confirmedPlainLan: Boolean) {
            address.error = null
            val candidate = settings.endpointForTest(
                origin,
                replacementToken = token.text.toString().trim().ifEmpty { null },
                removeSavedToken = removeSavedToken.isChecked,
                confirmedPlainLan = confirmedPlainLan,
            )
            val api = try {
                ReaderApiV1(origin, candidate.token, activity.applicationContext, candidate.confirmedPlainLan)
            } catch (_: IllegalArgumentException) {
                token.error = tr("Перевірте токен доступу", "Check the access token")
                return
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
            plainLanMode.isEnabled = false
            discover.isEnabled = false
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
                    plainLanMode.isEnabled = true
                    discover.isEnabled = true
                }
            }, "ReaderServerDiscovery").apply { start() }
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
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
                return@setOnClickListener
            }
            if (!origin.isPrivateLanHttp) {
                startTest(origin, false)
            } else {
                UiTheme.showThemedDialog(
                    UiTheme.dialogBuilder(activity, theme)
                        .setTitle(tr("Дозволити незашифроване підключення?", "Allow an unencrypted connection?"))
                        .setMessage(tr(
                            "Цей пристрій з’єднається з ${origin.address} без HTTPS. Люди в цій мережі можуть читати або змінювати токен, текст книги й аудіо. Продовжуйте лише у своїй довіреній локальній мережі.",
                            "This device will connect to ${origin.address} without HTTPS. People on this network can read or alter the token, book text and audio. Continue only on a local network you trust.",
                        ))
                        .setNegativeButton(tr("Скасувати", "Cancel"), null)
                        .setPositiveButton(tr("Перевірити без HTTPS", "Test without HTTPS")) { _, _ ->
                            if (dialog.isShowing) startTest(origin, true)
                        },
                    theme,
                )
            }
        }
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
