package com.holos.reader.tts

import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import java.io.File

internal object QnnRuntime {
    const val available = true

    fun probe(context: Context): QnnProbeResult {
        val nativeDir = context.applicationInfo.nativeLibraryDir?.let(::File)
        val presentLibs = nativeDir?.list()?.toSet().orEmpty()
        return AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = true,
            supported64BitAbis = Build.SUPPORTED_64_BIT_ABIS,
            socManufacturer = AccelerationCapability.currentSocManufacturer(),
            socModel = AccelerationCapability.currentSocModel(),
            hardware = Build.HARDWARE,
            board = Build.BOARD,
            presentLibs = presentLibs,
        )
    }

    fun availableBackends(context: Context): List<QnnBackend> = probe(context).availableBackends

    fun canSelect(context: Context, model: TtsModelId): Boolean {
        val probe = probe(context)
        return probe.canSelect && HolosModelManager.isModelReady(context, model)
    }

    fun configureSession(
        context: Context,
        options: OrtSession.SessionOptions,
        backend: QnnBackend,
        modelId: TtsModelId,
        enableProfiling: Boolean = false,
    ) {
        val nativeDir = requireNotNull(context.applicationInfo.nativeLibraryDir) {
            "nativeLibraryDir unavailable for QNN"
        }
        val backendFile = File(nativeDir, backend.libName)
        require(backendFile.isFile) { "Missing QNN backend library ${backend.libName}" }

        val cacheDir = File(context.cacheDir, "holos_qnn/${modelId.id}_${backend.name.lowercase()}").apply { mkdirs() }
        val qnnOptions = LinkedHashMap<String, String>()
        qnnOptions["backend_path"] = backendFile.absolutePath
        qnnOptions["qnn_context_cache_enable"] = "1"
        qnnOptions["qnn_context_cache_path"] = File(cacheDir, "context_cache.bin").absolutePath
        qnnOptions["profiling_level"] = if (enableProfiling) "basic" else "off"

        if (backend == QnnBackend.HTP) {
            qnnOptions["htp_performance_mode"] = "sustained_high_performance"
            qnnOptions["htp_graph_finalization_optimization_mode"] = "3"
            if (modelId == TtsModelId.HOLOS_FP32 || modelId == TtsModelId.SUPERTONIC_3) {
                qnnOptions["enable_htp_fp16_precision"] = "1"
            }
        }
        options.addQnn(qnnOptions)
    }
}
