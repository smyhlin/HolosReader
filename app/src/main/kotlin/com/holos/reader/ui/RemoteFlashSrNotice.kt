package com.holos.reader.ui

import android.app.Activity
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.ReaderTheme

internal fun showRemoteFlashSrNotice(
    activity: Activity, theme: ReaderTheme, settings: ReaderServerSettings, endpoint: ReaderServerSettings.Endpoint,
    onChoice: () -> Unit = {},
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, theme)
        .setTitle(tr("FlashSR недоступний на сервері", "Server FlashSR unavailable"))
        .setMessage(tr(
            "Перевірте сервер знову. Або явно вимкніть FlashSR для цього сервера, щоб продовжити. Локальні налаштування не зміняться.",
            "Test the server again, or explicitly turn off FlashSR for this server to continue. Your on-device settings will stay unchanged.",
        ))
        .setNegativeButton(tr("Закрити", "Close"), null)
        .setPositiveButton(tr("Вимкнути FlashSR", "Turn off FlashSR")) { _, _ ->
            if (settings.setFlashSr(endpoint, null)) onChoice()
        }, theme)
}
