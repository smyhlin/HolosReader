package com.holos.reader.tts

import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build

internal object QnnRuntime {
    const val available = false

    fun probe(@Suppress("UNUSED_PARAMETER") context: Context): QnnProbeResult =
        AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = false,
            supported64BitAbis = Build.SUPPORTED_64_BIT_ABIS,
            socManufacturer = AccelerationCapability.currentSocManufacturer(),
            socModel = AccelerationCapability.currentSocModel(),
            hardware = Build.HARDWARE,
            board = Build.BOARD,
            presentLibs = emptySet(),
        )

    fun availableBackends(@Suppress("UNUSED_PARAMETER") context: Context): List<QnnBackend> = emptyList()

    fun canSelect(
        @Suppress("UNUSED_PARAMETER") context: Context,
        @Suppress("UNUSED_PARAMETER") model: TtsModelId,
    ): Boolean = false

    fun configureSession(
        @Suppress("UNUSED_PARAMETER") context: Context,
        @Suppress("UNUSED_PARAMETER") options: OrtSession.SessionOptions,
        @Suppress("UNUSED_PARAMETER") backend: QnnBackend,
        @Suppress("UNUSED_PARAMETER") modelId: TtsModelId,
        @Suppress("UNUSED_PARAMETER") enableProfiling: Boolean = false,
    ): Unit = error("Qualcomm QNN is not included in this build")
}
