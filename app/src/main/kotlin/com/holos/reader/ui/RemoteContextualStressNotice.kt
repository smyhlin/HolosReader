package com.holos.reader.ui

import android.app.Activity
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.ReaderTheme

internal fun showRemoteContextualStressNotice(
    activity: Activity,
    theme: ReaderTheme,
    settings: ReaderServerSettings,
    endpoint: ReaderServerSettings.Endpoint,
    onChanged: () -> Unit,
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    val profile = settings.availableContextualStressFor(endpoint)
    val requested = settings.contextualStressFor(endpoint) != null || settings.needsContextualStressChoice(endpoint)
    val message = when {
        settings.needsContextualStressChoice(endpoint) -> tr(
            "Збережений профіль недоступний. Перевірте сервер або вимкніть цей режим.",
            "The saved profile is unavailable. Test the connection or turn off this mode.",
        )
        requested -> tr("Вимкнути серверні контекстні наголоси?", "Turn off server Contextual Stress?")
        else -> tr(
            "Сервер отримає лише підготовлені фрагменти з можливими наголосами. Авторські й користувацькі наголоси зберігаються. Модель іноді плутає значення слів, зокрема «за́мок» і «замо́к».",
            "The server receives prepared fragments containing eligible stress options. Author and user accents are preserved. The model can confuse word meanings, including «за́мок» (castle) and «замо́к» (lock).",
        )
    }
    val dialog = UiTheme.dialogBuilder(activity, theme)
        .setTitle(tr("Серверні контекстні наголоси", "Server Contextual Stress"))
        .setMessage(message)
        .setNegativeButton(tr("Скасувати", "Cancel"), null)
    if (requested || profile != null) {
        dialog.setPositiveButton(if (requested) tr("Вимкнути", "Turn off") else tr("Увімкнути", "Enable")) { _, _ ->
            if (settings.setContextualStress(endpoint, if (requested) null else profile)) onChanged()
        }
    }
    UiTheme.showThemedDialog(dialog, theme)
}
