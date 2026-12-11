package com.holos.reader.tts

// Primitive IDs let call sites compile away against the release source set.
internal object TtsTraceStage {
    const val ENGINE_ACQUIRE = 0
    const val ENGINE_INIT = 1
    const val STRESS_INIT = 2
    const val ADAPTIVE_ACQUIRE = 3
    const val FLASHSR_ACQUIRE = 4
    const val FLASHSR_INIT = 5
    const val EMOTION_ACQUIRE = 6
    const val EMOTION_INIT = 7
    const val CONTEXTUAL_ACQUIRE = 8
    const val CONTEXTUAL_INIT = 9
    const val TEXT = 10
    const val STRESS = 11
    const val CONTEXTUAL = 12
    const val CORE_ENCODE = 13
    const val CORE_STREAM = 14
    const val FLASHSR = 15
    const val EMOTION_CLASSIFY = 16
    const val EMOTION_ASYNC = 17
    const val QUEUE_PUT = 18
    const val QUEUE_TAKE = 19
    const val TRACK_INIT = 20
    const val TRACK_WRITE = 21
    const val TRACK_SAMPLE = 22
    const val TRACK_UNDERRUN = 23
    const val QUEUE_EMPTY = 24
    const val FIRST_WRITE = 25
    const val FIRST_BUFFER = 26
    const val RUN_CONFIG = 27
    const val BLOCK = 28
    const val ENGINE_CONFIG = 29
    const val SYSTEM_SAMPLE = 30
    const val TRACK_REFILL = 31
    const val EMOTION_PACING = 32
    const val REMOTE_REQUEST = 33
    const val REMOTE_HEADERS = 34
    const val REMOTE_FIRST_PCM = 35
    const val FIRST_AUDIO_FRAME = 36
    const val STAGE_COUNT = 37
}

internal inline fun <T> traceTts(stage: Int, block: () -> T): T {
    if (!TtsDiagnostics.ENABLED) return block()
    val started = TtsDiagnostics.now()
    try {
        return block()
    } finally {
        TtsDiagnostics.finish(stage, started)
    }
}
