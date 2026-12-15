package com.holos.reader.tts

import android.content.Context

internal data class OpenedLiteRt(
    val runtime: HolosSpeechRuntime,
    val backendLabel: String,
)

internal object LiteRtRuntime {
    const val available = false

    fun open(@Suppress("UNUSED_PARAMETER") context: Context): HolosSpeechRuntime =
        error("LiteRT is not included in this build")

    fun openWithDetails(@Suppress("UNUSED_PARAMETER") context: Context): OpenedLiteRt =
        error("LiteRT is not included in this build")
}
