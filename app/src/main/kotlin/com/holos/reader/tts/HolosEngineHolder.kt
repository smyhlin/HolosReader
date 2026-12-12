package com.holos.reader.tts

import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.holos.reader.g2p.NeuralAccentor
import com.holos.reader.g2p.UkrainianStressDict
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.ui.AppStrings
import com.holos.tts.HolosOnnx
import com.holos.tts.ContextualStressOnnx
import com.holos.tts.FlashSrOnnx
import com.holos.tts.SupertonicOnnx
import com.holos.tts.UkrainianEmotionOnnx
import com.holos.reader.g2p.ContextualHomographResolver
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

/**
 * Shared thread-safe singleton holding:
 * - [HolosOnnx] neural TTS engine (24 kHz streaming) with hardware EP selection (NNAPI / XNNPACK / CPU)
 * - [UkrainianStressDict] v2 (2.88M-word mmap binary dictionary with 36,414 tagged homographs)
 * - [NeuralAccentor] (bundled 1.17 MB accentor-lite.onnx for OOV words & neutral homographs)
 * - [UserStressOverrides] (`stress_user.txt` custom book glossary)
 */
object HolosEngineHolder {

    private const val TAG = "HolosEngineHolder"
    private const val STRESS_ASSET_GZ = "uk_stress.bin.gz"
    private const val STRESS_ASSET_RAW = "uk_stress.bin"
    private const val STRESS_UNPACKED = "uk_stress_v2.bin"
    private const val ACCENTOR_ASSET = "accentor-lite.onnx"
    private const val USER_STRESS_FILE = "stress_user.txt"

    const val EP_AUTO = "AUTO"
    const val EP_NNAPI = "NNAPI"
    const val EP_XNNPACK = "XNNPACK"
    const val EP_CPU = "CPU"
    const val EP_LITERT = "LiteRT"

    private val engineLock = Any()
    private val stressLock = Any()
    private val overridesLock = Any()

    private val enginePool = EngineLeasePool<HolosTtsEngine> { retired ->
        Thread({
            try {
                retired.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing retired TTS engine", e)
            }
        }, "HolosEngineRetire").start()
    }

    private val alternateEnginePool = EngineLeasePool<HolosTtsEngine> { retired ->
        Thread({
            try {
                retired.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing retired alternate TTS engine", e)
            }
        }, "HolosAlternateRetire").start()
    }

    @Volatile
    private var engine: HolosTtsEngine? = null

    internal fun hasLoadedEngineForTest(): Boolean = engine != null
    @Volatile
    private var loadedRequestedModel: TtsModelId? = null
    @Volatile
    private var loadedThreads: Int = -1
    @Volatile
    private var loadedAccelPref: String? = null
    @Volatile
    var activeAccelerator: String = "CPU"
        private set

    @Volatile
    private var stressDict: UkrainianStressDict? = null
    @Volatile
    private var neuralAccentor: NeuralAccentor? = null
    @Volatile
    private var userOverrides: UserStressOverrides? = null
    @Volatile
    private var stressifier: UkrainianStressifier? = null
    @Volatile
    private var stressLoadError: String? = null

    fun getCustomVoicesDir(context: Context): File =
        File(context.applicationContext.filesDir, "custom_voices").apply { mkdirs() }

    fun getUserStressFile(context: Context): File =
        File(context.applicationContext.filesDir, USER_STRESS_FILE)

    fun getUserOverrides(context: Context): UserStressOverrides {
        userOverrides?.let { return it }
        synchronized(overridesLock) {
            userOverrides?.let { return it }
            return UserStressOverrides().apply {
                loadFromFile(getUserStressFile(context))
            }.also { userOverrides = it }
        }
    }

    fun saveUserOverrides(context: Context, rawText: String) {
        synchronized(overridesLock) {
            val file = getUserStressFile(context)
            file.writeText(rawText, Charsets.UTF_8)
            val overrides = getUserOverrides(context)
            overrides.loadFromText(rawText)
        }
    }

    /** Non-blocking voice list peek safe to call on the UI thread. */
    fun peekVoicesOrEmpty(modelId: TtsModelId? = null): List<String> =
        engine?.takeIf { modelId == null || it.modelId == modelId }?.voices.orEmpty()

    /**
     * Closes the active [HolosOnnx] engine so updated CPU threads or hardware accelerator
     * settings take effect immediately on the next synthesis without restarting the app.
     */

    private val addonLock = Any()
    private val flashSrPool = EngineLeasePool<FlashSrOnnx> { old ->
        Thread({ try { old.close() } catch (_: Throwable) {} }, "HolosFlashSrRetire").start()
    }
    private val emotionPool = EngineLeasePool<UkrainianEmotionOnnx> { old ->
        Thread({ try { old.close() } catch (_: Throwable) {} }, "HolosEmotionRetire").start()
    }
    private val contextualStressPool = EngineLeasePool<ContextualStressOnnx> { old ->
        Thread({ try { old.close() } catch (_: Throwable) {} }, "HolosCtxStressRetire").start()
    }

    fun resetAddons() {
        flashSrPool.retireCurrent()
        emotionPool.retireCurrent()
        contextualStressPool.retireCurrent()
        synchronized(addonLock) {
            stressifier?.contextualResolver = null
        }
    }

    private fun releaseDynamicCpuMemory(options: OrtSession.SessionOptions) {
        // Sentence and classifier input lengths vary. Reuse model weights, but avoid retaining
        // the largest temporary buffers across both native sessions on Android.
        options.setCPUArenaAllocator(false)
        options.setMemoryPatternOptimization(false)
    }

    private fun <T> tryCreateAddon(
        prefs: ReaderPreferences,
        label: String,
        threads: Int = prefs.cpuThreads,
        retainCpuBuffers: Boolean = true,
        allowNnapi: Boolean = true,
        factory: (OrtSession.SessionOptions) -> T,
    ): T? {
        val wantAccel = prefs.onnxAccelerator
        val candidates: List<String> = if (!allowNnapi) {
            listOf(EP_CPU)
        } else {
            when (wantAccel) {
                EP_NNAPI -> listOf(EP_NNAPI, EP_XNNPACK, EP_CPU)
                EP_XNNPACK -> listOf(EP_XNNPACK, EP_CPU)
                EP_CPU -> listOf(EP_CPU)
                else -> listOf(EP_NNAPI, EP_XNNPACK, EP_CPU)
            }
        }
        for (ep in candidates) {
            val opts = OrtSession.SessionOptions()
            try {
                opts.setIntraOpNumThreads(threads)
                if (threads <= 1) opts.setInterOpNumThreads(1)
                if (!retainCpuBuffers) releaseDynamicCpuMemory(opts)
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                when (ep) {
                    EP_NNAPI -> opts.addNnapi()
                    EP_XNNPACK -> opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
                return factory(opts)
            } catch (t: Throwable) {
                try { opts.close() } catch (_: Throwable) {}
                Log.w(TAG, "Add-on $label EP=$ep failed; trying fallback", t)
            }
        }
        return null
    }

    fun acquireFlashSrLease(context: Context): EngineLeasePool.Lease<FlashSrOnnx>? {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        if (!prefs.flashSrEnabled || !OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.FLASH_SR)) {
            return null
        }
        val modelFile = File(OnnxAddonManager.getAddonDir(appCtx, OnnxAddonId.FLASH_SR), "model.onnx")
        val key = "fsr|${prefs.onnxAccelerator}|${prefs.cpuThreads}|${modelFile.length()}|${modelFile.lastModified()}"
        return flashSrPool.acquire(key) {
            try {
                traceTts(TtsTraceStage.FLASHSR_INIT) {
                    tryCreateAddon(prefs, "FlashSR") { opts -> FlashSrOnnx(modelFile, options = opts, closeOptionsOnClose = true) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to load FlashSR ONNX", t)
                null
            }
        }
    }

    private fun emotionLeaseKey(appCtx: Context, prefs: ReaderPreferences): String? {
        if (!prefs.emotionPacingEnabled || !OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.UK_EMOTION)) {
            return null
        }
        val dir = OnnxAddonManager.getAddonDir(appCtx, OnnxAddonId.UK_EMOTION)
        val modelFile = File(dir, "model_quantized.onnx")
        return "emo|$EP_CPU|1|${modelFile.length()}|${modelFile.lastModified()}"
    }

    fun isEmotionSessionWarm(context: Context): Boolean {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        val key = emotionLeaseKey(appCtx, prefs) ?: return false
        return emotionPool.isWarm(key)
    }

    fun acquireEmotionLease(context: Context): EngineLeasePool.Lease<UkrainianEmotionOnnx>? {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        val key = emotionLeaseKey(appCtx, prefs) ?: return null
        val dir = OnnxAddonManager.getAddonDir(appCtx, OnnxAddonId.UK_EMOTION)
        return emotionPool.acquire(key) {
            try {
                traceTts(TtsTraceStage.EMOTION_INIT) {
                    tryCreateAddon(
                        prefs,
                        "Emotion",
                        threads = 1,
                        retainCpuBuffers = false,
                        allowNnapi = false,
                    ) { opts -> UkrainianEmotionOnnx(dir, options = opts, closeOptionsOnClose = true) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to load UkrainianEmotionOnnx", t)
                null
            }
        }
    }

    fun acquireContextualStressLease(context: Context): EngineLeasePool.Lease<ContextualStressOnnx>? {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        if (!prefs.contextualStressEnabled || !OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.CONTEXTUAL_STRESS)) {
            return null
        }
        val dir = OnnxAddonManager.getAddonDir(appCtx, OnnxAddonId.CONTEXTUAL_STRESS)
        val modelFile = File(dir, "uk_stress_contextual.onnx")
        val key = "ctx|${prefs.onnxAccelerator}|${prefs.cpuThreads}|${modelFile.length()}|${modelFile.lastModified()}"
        return contextualStressPool.acquire(key) {
            try {
                traceTts(TtsTraceStage.CONTEXTUAL_INIT) {
                    tryCreateAddon(prefs, "ContextualStress") { opts -> ContextualStressOnnx(dir, options = opts, closeOptionsOnClose = true) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to load ContextualStressOnnx", t)
                null
            }
        }
    }

    fun syncContextualStress(context: Context, target: UkrainianStressifier) {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        if (!prefs.contextualStressEnabled || !OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.CONTEXTUAL_STRESS)) {
            target.contextualResolver = null
            return
        }
        target.contextualResolver = ContextualHomographResolver { txt, s, e, cands ->
            val lease = traceTts(TtsTraceStage.CONTEXTUAL_ACQUIRE) { acquireContextualStressLease(appCtx) }
            lease?.use {
                traceTts(TtsTraceStage.CONTEXTUAL) { it.engine.predictVowelOrdinal(txt, s, e, cands) }
            }
        }
    }

    fun resetEngine() {
        synchronized(engineLock) {
            engine = null
            loadedThreads = -1
            loadedAccelPref = null
            loadedRequestedModel = null
        }
        enginePool.retireCurrent()
        alternateEnginePool.retireCurrent()
    }

    fun getStressStatusSummary(context: Context): String {
        getBaseStressifier(context)
        val en = AppStrings.isEnglish(context)
        val dictState = if (stressDict != null) {
            val sizeMb = File(context.applicationContext.filesDir, STRESS_UNPACKED).length() / (1024.0 * 1024.0)
            if (en) String.format("built-in (2.88M forms · %.1f MB)", sizeMb)
            else String.format("вбудований (2,88 млн форм · %.1f МБ)", sizeMb)
        } else {
            val err = stressLoadError ?: if (en) "error" else "помилка"
            if (en) "not loaded ($err)" else "не завантажено ($err)"
        }
        val accState = if (neuralAccentor != null) {
            if (en) "active" else "активний"
        } else {
            if (en) "off" else "вимк."
        }
        val userCount = getUserOverrides(context).size()
        return if (en) {
            "Dict: $dictState · Neural Accentor: $accState · Custom rules: $userCount"
        } else {
            "Словник: $dictState · Нейроакцентор: $accState · Власні правила: $userCount"
        }
    }

    fun getStressifier(context: Context): UkrainianStressifier =
        getBaseStressifier(context).also { syncContextualStress(context, it) }

    internal fun getPreviewStressifier(context: Context, draft: String): UkrainianStressifier =
        getBaseStressifier(context).withDraftOverrides(draft).also { syncContextualStress(context, it) }

    internal fun getRemotePronunciations(context: Context) = getUserOverrides(context).snapshot

    internal fun peekRemotePronunciationRevision(): String? = userOverrides?.snapshot?.revision

    internal fun getRemoteStressifier(context: Context, pronunciations: UserStressOverrides.Snapshot): UkrainianStressifier {
        val base = getBaseStressifier(context)
        check(stressDict != null && neuralAccentor != null)
        return base.withoutContextualResolver(pronunciations)
    }

    private fun getBaseStressifier(context: Context): UkrainianStressifier {
        stressifier?.let { return it }
        synchronized(stressLock) {
            stressifier?.let { return it }
            val appCtx = context.applicationContext

            val assetVer = bundledAssetVersionTag(appCtx)
            val stressVerFile = File(appCtx.filesDir, "$STRESS_UNPACKED.ver")
            val accentorVerFile = File(appCtx.filesDir, "$ACCENTOR_ASSET.ver")

            // 1. Unpack & mmap v2 stress dictionary (refreshes when APK version changes — H25)
            val outFile = File(appCtx.filesDir, STRESS_UNPACKED)
            val dict = try {
                val stressStale = !outFile.exists() || outFile.length() == 0L ||
                    !stressVerFile.exists() || stressVerFile.readText().trim() != assetVer
                if (stressStale) {
                    unpackStressDict(appCtx, outFile)
                    stressVerFile.writeText(assetVer)
                }
                try {
                    UkrainianStressDict(outFile)
                } catch (e: Exception) {
                    Log.w(TAG, "Corrupted stress dict cache, re-unpacking", e)
                    outFile.delete()
                    unpackStressDict(appCtx, outFile)
                    UkrainianStressDict(outFile)
                }
            } catch (e: Throwable) {
                stressLoadError = "${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, "Stress dictionary unavailable, falling back to neural accentor", e)
                null
            }
            stressDict = dict

            // 2. Copy & load bundled 1.17 MB accentor-lite.onnx neural accentor
            val accentorFile = File(appCtx.filesDir, ACCENTOR_ASSET)
            val accentor = try {
                val accStale = !accentorFile.exists() || accentorFile.length() == 0L ||
                    !accentorVerFile.exists() || accentorVerFile.readText().trim() != assetVer
                if (accStale) {
                    copyAsset(appCtx, ACCENTOR_ASSET, accentorFile)
                    accentorVerFile.writeText(assetVer)
                }
                NeuralAccentor(accentorFile).also { neuralAccentor = it }
            } catch (e: Exception) {
                Log.w(TAG, "Neural accentor unavailable, falling back to rule heuristics", e)
                null
            }

            val overrides = getUserOverrides(appCtx)
            return UkrainianStressifier(dict, overrides, accentor).also { stressifier = it }
        }
    }

    /**
     * Acquires a reference-counted [EngineLeasePool.Lease] pinning the active [HolosTtsEngine]
     * generation across the entire synthesis operation (#15). Callers MUST close the lease in
     * `finally` (e.g. `.use { lease -> ... }`).
     */
    fun acquireEngineLease(
        context: Context,
        modelOverride: TtsModelId? = null,
    ): EngineLeasePool.Lease<HolosTtsEngine>? {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        val wantThreads = prefs.cpuThreads
        val wantAccel = prefs.onnxAccelerator
        val wantModel = modelOverride ?: prefs.selectedTtsModelId
        val useLiteRt = LiteRtBundle.canSelect(appCtx, prefs, wantModel)
        val effectiveModel = if (useLiteRt || HolosModelManager.isModelReady(appCtx, wantModel)) wantModel
        else if (modelOverride != null) return null
        else HolosModelManager.downloadedModels(appCtx).firstOrNull() ?: return null
        val leaseKey = "${effectiveModel.id}|$wantAccel|$wantThreads"

        val isAlternate = modelOverride != null && modelOverride != prefs.selectedTtsModelId
        val pool = if (isAlternate) alternateEnginePool else enginePool
        return pool.acquire(leaseKey) {
            if (useLiteRt) {
                val lite = runCatching {
                    HolosTtsEngine.Holos(effectiveModel, LiteRtRuntime.open(appCtx))
                }.getOrElse { error ->
                    Log.w(TAG, "LiteRT could not initialize its GPU profile", error)
                    null
                }
                if (lite != null) {
                    if (!isAlternate) {
                        synchronized(engineLock) {
                            engine = lite
                            loadedThreads = wantThreads
                            loadedAccelPref = wantAccel
                            loadedRequestedModel = wantModel
                        }
                        activeAccelerator = "LiteRT (CPU + GPU decoder)"
                    }
                    return@acquire lite
                }
                if (!HolosModelManager.isModelReady(appCtx, effectiveModel)) {
                    if (!isAlternate) activeAccelerator = "LiteRT unavailable"
                    return@acquire null
                }
            }
            val bundleDir = HolosModelManager.getBundleDir(appCtx, effectiveModel)
            val candidates: List<String> = when (wantAccel) {
                EP_NNAPI -> listOf(EP_NNAPI, EP_XNNPACK, EP_CPU)
                EP_XNNPACK -> listOf(EP_XNNPACK, EP_CPU)
                EP_CPU -> listOf(EP_CPU)
                else -> listOf(EP_NNAPI, EP_XNNPACK, EP_CPU)
            }
            for (ep in candidates) {
                val created = traceTts(TtsTraceStage.ENGINE_INIT) {
                    tryCreateEngine(effectiveModel, bundleDir, wantThreads, ep)
                }
                if (created != null) {
                    if (isAlternate) return@acquire created
                    synchronized(engineLock) {
                        engine = created
                        loadedThreads = wantThreads
                        loadedAccelPref = wantAccel
                        loadedRequestedModel = wantModel
                    }
                    activeAccelerator = when {
                        wantAccel == EP_LITERT -> "$ep (LiteRT fallback)"
                        ep == EP_NNAPI -> "NNAPI"
                        ep == EP_XNNPACK && wantAccel == EP_NNAPI -> "XNNPACK (NNAPI fallback)"
                        ep == EP_XNNPACK -> "XNNPACK (SIMD)"
                        wantAccel == EP_NNAPI -> "CPU (NNAPI fallback)"
                        wantAccel == EP_XNNPACK -> "CPU (XNNPACK fallback)"
                        else -> "CPU ($wantThreads th)"
                    }
                    Log.i(TAG, "Loaded HolosOnnx with EP=$activeAccelerator (pref=$wantAccel, threads=$wantThreads)")
                    return@acquire created
                }
            }
            null
        }
    }

    fun getEngine(context: Context): HolosTtsEngine? {
        val lease = acquireEngineLease(context) ?: return null
        val eng = lease.engine
        lease.close()
        return eng
    }

    private fun tryCreateEngine(modelId: TtsModelId, bundleDir: File, threads: Int, ep: String): HolosTtsEngine? {
        val options = OrtSession.SessionOptions()
        return try {
            options.setIntraOpNumThreads(threads)
            if (modelId == TtsModelId.SUPERTONIC_3) releaseDynamicCpuMemory(options)
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
            when (ep) {
                EP_NNAPI -> {
                    options.addNnapi()
                }
                EP_XNNPACK -> {
                    options.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
            }
            when (modelId) {
                TtsModelId.HOLOS_INT8, TtsModelId.HOLOS_FP32 -> HolosTtsEngine.Holos(modelId, HolosOnnx(bundleDir, streaming = true, options = options, closeOptionsOnClose = true))
                TtsModelId.SUPERTONIC_3 -> HolosTtsEngine.Supertonic(SupertonicOnnx(bundleDir, options = options, closeOptionsOnClose = true))
            }
        } catch (t: Throwable) {
            try { options.close() } catch (_: Throwable) {}
            Log.w(TAG, "ONNX $modelId EP=$ep failed to initialize; trying fallback", t)
            null
        }
    }

    private fun bundledAssetVersionTag(context: Context): String = try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        "${pi.longVersionCode}_${pi.lastUpdateTime}"
    } catch (_: Throwable) {
        "v1"
    }

    private fun openStressAsset(context: Context): InputStream {
        return try {
            context.assets.open(STRESS_ASSET_GZ)
        } catch (_: FileNotFoundException) {
            // Android AAPT automatically strips `.gz` and decompresses gzipped assets at APK build time.
            context.assets.open(STRESS_ASSET_RAW)
        }
    }

    private fun unpackStressDict(context: Context, target: File) {
        val part = File(target.path + ".part")
        try {
            openStressAsset(context).use { raw ->
                val pb = PushbackInputStream(raw, 2)
                val header = ByteArray(2)
                val read = pb.read(header)
                if (read > 0) pb.unread(header, 0, read)
                val isGzip = read == 2 &&
                    (header[0].toInt() and 0xFF) == 0x1F &&
                    (header[1].toInt() and 0xFF) == 0x8B
                val source: InputStream = if (isGzip) GZIPInputStream(pb, 1 shl 16) else pb
                source.use { input ->
                    part.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
                }
            }
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "Failed to unpack $STRESS_UNPACKED" }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    private fun copyAsset(context: Context, assetName: String, target: File) {
        val part = File(target.path + ".part")
        try {
            context.assets.open(assetName).use { input ->
                part.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
            }
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "Failed to copy $assetName" }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }
}
