package com.holos.reader.tts

import android.content.Context

internal object LiteRtRuntime {
    const val available = false

    fun open(@Suppress("UNUSED_PARAMETER") context: Context): HolosSpeechRuntime =
        error("LiteRT is not included in this build")
}
