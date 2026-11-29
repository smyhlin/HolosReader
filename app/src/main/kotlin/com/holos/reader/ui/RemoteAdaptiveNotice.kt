package com.holos.reader.ui

import android.app.Activity
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.ReaderTheme

internal fun showRemoteAdaptiveNotice(
    activity: Activity,
    theme: ReaderTheme,
    settings: ReaderServerSettings,
    endpoint: ReaderServerSettings.Endpoint,
    onChoice: () -> Unit = {},
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    UiTheme.showThemedDialog(
        UiTheme.dialogBuilder(activity, theme)
            .setTitle(tr("Адаптивні голоси недоступні віддалено", "Adaptive voices unavailable remotely"))
            .setMessage(tr(
                "Це підключення може використовувати один голос сервера. Щоб зберегти адаптивні голоси, перейдіть на озвучення на пристрої. Локальні налаштування голосів не зміняться.",
                "This connection can use one server voice. To keep adaptive voices, switch to on-device narration. Your on-device voice settings will stay unchanged.",
            ))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setNeutralButton(tr("На пристрої", "Use on-device")) { _, _ ->
                if (settings.disableNarrationIfAllowed(endpoint)) onChoice()
            }
            .setPositiveButton(tr("Один голос сервера", "Use one server voice")) { _, _ ->
                if (settings.chooseSingleVoice(endpoint)) onChoice()
            },
        theme,
    )
}
