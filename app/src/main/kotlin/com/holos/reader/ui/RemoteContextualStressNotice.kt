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
            "Лише діагностичний тест із синтетичним текстом. Сервер отримає підготовлені фрагменти з можливими наголосами.",
            "For synthetic diagnostic text only. The server receives prepared fragments containing eligible stress options.",
        )
    }
    val dialog = UiTheme.dialogBuilder(activity, theme)
        .setTitle(tr("Серверні контекстні наголоси", "Server Contextual Stress"))
        .setMessage(message)
        .setNegativeButton(tr("Скасувати", "Cancel"), null)
    if (requested || profile != null) {
        dialog.setPositiveButton(if (requested) tr("Вимкнути", "Turn off") else tr("Увімкнути тест", "Enable test")) { _, _ ->
            if (settings.setContextualStress(endpoint, if (requested) null else profile)) onChanged()
        }
    }
    UiTheme.showThemedDialog(dialog, theme)
}
