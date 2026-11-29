package com.holos.reader.ui

import android.app.Activity
import com.holos.reader.remote.ReaderEmotionProfile
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.ReaderTheme

internal fun showRemoteEmotionNotice(
    activity: Activity, theme: ReaderTheme, settings: ReaderServerSettings, endpoint: ReaderServerSettings.Endpoint,
    onChoice: () -> Unit = {},
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    val enabled = settings.emotionFor(endpoint) != null
    val builder = UiTheme.dialogBuilder(activity, theme)
        .setTitle(if (enabled) tr("Модуляція темпу на сервері", "Server Emotion Pacing")
            else tr("Модуляція темпу на сервері недоступна", "Server Emotion Pacing unavailable"))
        .setMessage(if (enabled) remoteEmotionLimitations(activity) else tr(
            "Перевірте сервер ще раз і виберіть сумісний голос. Або вимкніть модуляцію темпу для цього сервера, щоб продовжити. Reader не перемкнеться автоматично. Локальні налаштування не зміняться.",
            "Test the server again and select a compatible voice, or explicitly turn off Emotion Pacing for this server to continue. Reader will not switch automatically. Your on-device settings will stay unchanged.",
        ))
        .setNegativeButton(tr("Закрити", "Close"), null)
    if (settings.emotionWasRequested(endpoint)) {
        builder.setPositiveButton(tr("Вимкнути", "Turn off")) { _, _ ->
            if (settings.setEmotion(endpoint, null)) onChoice()
        }
    }
    UiTheme.showThemedDialog(builder, theme)
}

internal fun showRemoteEmotionOptIn(
    activity: Activity, theme: ReaderTheme, settings: ReaderServerSettings, endpoint: ReaderServerSettings.Endpoint,
    profile: ReaderEmotionProfile, onChoice: () -> Unit = {},
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    UiTheme.showThemedDialog(UiTheme.dialogBuilder(activity, theme)
        .setTitle(tr("Увімкнути модуляцію темпу на сервері?", "Turn on server Emotion Pacing?"))
        .setMessage(remoteEmotionLimitations(activity) + "\n\n" + tr(
            "Модель не завантажується на пристрій. Зміна діє з наступного відтворення і не змінить налаштування локальної озвучки.",
            "No model is downloaded to this device. This takes effect on the next playback and leaves on-device narration settings unchanged.",
        ))
        .setNegativeButton(tr("Скасувати", "Cancel"), null)
        .setPositiveButton(tr("Увімкнути", "Turn on")) { _, _ ->
            if (settings.setEmotion(endpoint, profile)) onChoice()
        }, theme)
}

private fun remoteEmotionLimitations(activity: Activity): String = AppStrings.t(activity,
    "Сервер змінює лише темп і паузи для коротких уривків. Класифікатор FP16 гірше розпізнає гнів, огиду та здивування. Не працює разом із FlashSR.",
    "The server adjusts only speed and pauses for short passages. The FP16 classifier is less reliable for anger, disgust, and surprise. It cannot be used with FlashSR.",
)
