package com.holos.reader.tts

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

internal object AccelMatrixInstrumentedTests {
    private const val TAG = "HolosAccelMatrix"
    private const val TEST_PHONEMES = "ˈbudʲ ˈɫaskɐ, zɐteɫefoˈnui̯te meˈnʲi ˈzau̯trɐ."

    fun verifyLiteRt(
        context: Context,
        bundleDirOverride: String?,
        allowDownload: Boolean,
    ) {
        check(
            context.packageName.endsWith(".litertlab.diagnostic") ||
                context.packageName.endsWith(".accellab.diagnostic"),
        ) { "Unexpected package for LiteRT verification: ${context.packageName}" }
        check(LiteRtRuntime.available) { "LiteRtRuntime is not compiled into this APK" }

        stageLiteRtBundleIfNeeded(context, bundleDirOverride, allowDownload)

        val t0 = System.nanoTime()
        val opened = LiteRtRuntime.openWithDetails(context)
        val initMs = (System.nanoTime() - t0) / 1_000_000L
        opened.runtime.use { runtime ->
            check(runtime.sampleRate == 24000) { "Unexpected sample rate ${runtime.sampleRate}" }
            val s0 = System.nanoTime()
            var samples = 0
            var nonzero = false
            val utterance = runtime.encode(TEST_PHONEMES, null, null, 1f)
            utterance.stream({ false }) { chunk ->
                check(chunk.all(Float::isFinite)) { "Non-finite PCM sample from ${opened.backendLabel}" }
                samples += chunk.size
                nonzero = nonzero || chunk.any { abs(it) > 0.001f }
            }
            val synthMs = (System.nanoTime() - s0) / 1_000_000L
            check(samples > 2400 && nonzero) { "LiteRT produced insufficient or silent audio ($samples samples)" }
            val audioMs = (samples * 1000L) / runtime.sampleRate
            Log.i(
                TAG,
                "LITERT_VERIFIED backend=${opened.backendLabel} initMs=$initMs synthMs=$synthMs audioMs=$audioMs samples=$samples",
            )
        }
    }

    fun verifyQnn(
        context: Context,
        allowDownloadModel: Boolean,
    ) {
        check(QnnRuntime.available) { "QnnRuntime is not compiled into this APK" }
        val probe = QnnRuntime.probe(context)
        Log.i(
            TAG,
            "QNN_PROBE state=${probe.state} socVendor=${probe.socVendor} soc=${probe.socSummary} htpSupported=${probe.htpSupported} backends=${probe.availableBackends.map { it.label }}",
        )
        if (probe.socVendor != SocVendor.QUALCOMM) {
            // On non-Qualcomm devices (e.g., Google Pixel Tensor, Samsung Exynos, MediaTek, emulators),
            // QNN must truthfully report UNSUPPORTED_DEVICE or UNVERIFIED_SUPPORT and never crash.
            check(
                probe.state == AccelAvailabilityState.UNSUPPORTED_DEVICE ||
                    probe.state == AccelAvailabilityState.UNVERIFIED_SUPPORT,
            ) { "Expected unsupported/unverified state on ${probe.socVendor}, got ${probe.state}" }
            return
        }

        check(probe.canSelect) { "Expected QNN ready on Qualcomm ${probe.socSummary}, got ${probe.state}" }
        val model = ensureOnnxModelIfRequested(context, allowDownloadModel)
        checkNotNull(model) { "No ONNX HolosTTS model available for QNN verification (pass -e qnn_download_model true)" }

        val bundleDir = HolosModelManager.getBundleDir(context, model)
        var verifiedAny = false
        for (backend in probe.availableBackends) {
            val t0 = System.nanoTime()
            val engine = HolosEngineHolder.tryCreateQnnEngine(context, model, bundleDir, threads = 4, backend = backend)
            val initMs = (System.nanoTime() - t0) / 1_000_000L
            if (engine == null) {
                Log.w(TAG, "QNN_${backend.label}_UNAVAILABLE initMs=$initMs")
                continue
            }
            engine.use { eng ->
                check(eng is HolosTtsEngine.Holos)
                val s0 = System.nanoTime()
                var samples = 0
                var nonzero = false
                eng.runtime.encode(TEST_PHONEMES, null, null, 1f).stream({ false }) { chunk ->
                    check(chunk.all(Float::isFinite))
                    samples += chunk.size
                    nonzero = nonzero || chunk.any { abs(it) > 0.001f }
                }
                val synthMs = (System.nanoTime() - s0) / 1_000_000L
                check(samples > 2400 && nonzero) { "QNN(${backend.label}) produced silent/short audio" }
                val audioMs = (samples * 1000L) / eng.runtime.sampleRate
                Log.i(
                    TAG,
                    "QNN_VERIFIED backend=QNN(${backend.label}) model=${model.id} initMs=$initMs synthMs=$synthMs audioMs=$audioMs samples=$samples",
                )
                verifiedAny = true
            }
        }
        check(verifiedAny) { "No QNN backend succeeded on Qualcomm ${probe.socSummary}" }
    }

    fun runComparativeMatrix(
        context: Context,
        bundleDirOverride: String?,
        allowLiteRtDownload: Boolean,
        allowOnnxDownload: Boolean,
    ) {
        if (LiteRtRuntime.available) {
            runCatching { stageLiteRtBundleIfNeeded(context, bundleDirOverride, allowLiteRtDownload) }
                .onFailure { Log.w(TAG, "LiteRT bundle staging failed before probe", it) }
        }
        val onnxModel = ensureOnnxModelIfRequested(context, allowOnnxDownload)

        val qnnProbe = QnnRuntime.probe(context)
        val probeReport = HolosEngineHolder.runAccelerationProbe(
            context = context,
            modelId = onnxModel,
            onProgress = { step, total, label ->
                Log.i(TAG, "ACCEL_PROBE_STEP $step/$total: $label")
            },
        )
        check(probeReport.entries.isNotEmpty()) { "Acceleration probe returned no entries" }
        check(probeReport.entries.any { it.status == AccelBackendStatus.SUPPORTED }) {
            "Acceleration probe found no supported backend: ${probeReport.toJson()}"
        }

        val results = JSONArray()
        probeReport.entries.forEach { results.put(it.toJsonObject()) }

        val report = JSONObject()
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("abi", Build.SUPPORTED_64_BIT_ABIS.firstOrNull() ?: "none")
            .put("socVendor", qnnProbe.socVendor.name)
            .put("socSummary", qnnProbe.socSummary)
            .put("htpSupported", qnnProbe.htpSupported)
            .put("liteRtAvailable", LiteRtRuntime.available)
            .put("qnnAvailable", QnnRuntime.available)
            .put("qnnState", qnnProbe.state.name)
            .put("modelId", onnxModel?.id ?: "none")
            .put("recommendedEp", probeReport.recommendedEp)
            .put("recommendedLabel", probeReport.recommendedLabel)
            .put("results", results)

        Log.i(TAG, "ACCEL_MATRIX_JSON:$report")
    }

    private fun stageLiteRtBundleIfNeeded(
        context: Context,
        bundleDirOverride: String?,
        allowDownload: Boolean,
    ) {
        if (LiteRtBundle.isInstalled(context)) return
        val candidateDirs = listOfNotNull(
            bundleDirOverride?.takeIf { it.isNotBlank() }?.let(::File),
            File("/sdcard/Download/holos_litert"),
            File(context.getExternalFilesDir(null), "holos_litert"),
        )
        for (dir in candidateDirs) {
            if (dir.isDirectory && File(dir, "holos_litert.json").isFile) {
                Log.i(TAG, "Staging LiteRT bundle from local directory: $dir")
                LiteRtBundle.importFromLocalDirectory(context, dir)
                return
            }
        }
        if (allowDownload) {
            Log.i(TAG, "Downloading pinned LiteRT bundle from Hugging Face...")
            LiteRtBundle.downloadPinnedBundle(context) { idx, total, name ->
                Log.i(TAG, "Downloading LiteRT artifact $idx/$total: $name")
            }
        }
    }

    private fun ensureOnnxModelIfRequested(context: Context, allowDownload: Boolean): TtsModelId? {
        val ready = listOf(TtsModelId.HOLOS_INT8, TtsModelId.HOLOS_FP32)
            .firstOrNull { HolosModelManager.isModelReady(context, it) }
        if (ready != null) return ready
        if (!allowDownload) return null
        HolosModelManager.downloadBundle(context, TtsModelId.HOLOS_INT8) { _, _ -> }
        return TtsModelId.HOLOS_INT8.takeIf { HolosModelManager.isModelReady(context, it) }
    }
}
