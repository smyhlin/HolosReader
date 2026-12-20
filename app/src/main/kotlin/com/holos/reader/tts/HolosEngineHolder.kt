package com.holos.reader.tts

import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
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
    const val EP_QNN = "QNN"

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
    var lastFallbackNotice: String? = null
        private set

    private const val PROBE_PHONEMES = "ˈbudʲ ˈɫaskɐ, zɐteɫefoˈnui̯te meˈnʲi ˈzau̯trɐ."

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
        val probedReport = if (wantAccel == EP_AUTO) loadValidProbeReport(appCtx, wantModel, wantThreads) else null
        val resolvedAccel = resolveAutoAccelerator(wantAccel, probedReport)
        val useLiteRt = wantAccel == EP_LITERT && LiteRtBundle.canSelect(appCtx, prefs, wantModel)
        val effectiveModel = if (useLiteRt || HolosModelManager.isModelReady(appCtx, wantModel)) wantModel
        else if (modelOverride != null) return null
        else HolosModelManager.downloadedModels(appCtx).firstOrNull() ?: return null
        val leaseKey = "${effectiveModel.id}|$wantAccel|$resolvedAccel|$wantThreads"

        val isAlternate = modelOverride != null && modelOverride != prefs.selectedTtsModelId
        val pool = if (isAlternate) alternateEnginePool else enginePool
        return pool.acquire(leaseKey) {
            if (useLiteRt) {
                val opened = runCatching {
                    LiteRtRuntime.openWithDetails(appCtx)
                }.getOrElse { error ->
                    Log.w(TAG, "LiteRT could not initialize its GPU profile", error)
                    null
                }
                if (opened != null) {
                    val lite = HolosTtsEngine.Holos(effectiveModel, opened.runtime)
                    if (!isAlternate) {
                        synchronized(engineLock) {
                            engine = lite
                            loadedThreads = wantThreads
                            loadedAccelPref = wantAccel
                            loadedRequestedModel = wantModel
                        }
                        activeAccelerator = if (wantAccel == EP_AUTO) "${opened.backendLabel} (Auto)" else opened.backendLabel
                        lastFallbackNotice = null
                    }
                    return@acquire lite
                }
                if (!HolosModelManager.isModelReady(appCtx, effectiveModel)) {
                    if (!isAlternate) activeAccelerator = "LiteRT unavailable"
                    return@acquire null
                }
            }
            val bundleDir = HolosModelManager.getBundleDir(appCtx, effectiveModel)
            if (resolvedAccel == EP_QNN && QnnRuntime.available) {
                for (qnnBackend in QnnRuntime.availableBackends(appCtx)) {
                    val created = traceTts(TtsTraceStage.ENGINE_INIT) {
                        tryCreateQnnEngine(appCtx, effectiveModel, bundleDir, wantThreads, qnnBackend)
                    }
                    if (created != null) {
                        if (isAlternate) return@acquire created
                        synchronized(engineLock) {
                            engine = created
                            loadedThreads = wantThreads
                            loadedAccelPref = wantAccel
                            loadedRequestedModel = wantModel
                        }
                        activeAccelerator = if (wantAccel == EP_AUTO) "QNN (${qnnBackend.label}, Auto)" else "QNN (${qnnBackend.label})"
                        lastFallbackNotice = null
                        Log.i(TAG, "Loaded $effectiveModel with EP=$activeAccelerator (threads=$wantThreads)")
                        return@acquire created
                    }
                }
            }
            val candidates: List<String> = candidateOrderFor(resolvedAccel)
            val attemptedPrimary = if (resolvedAccel == EP_QNN) EP_QNN else candidates.firstOrNull()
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
                    val (label, fallbackNotice) = describeEffectiveAccelerator(
                        wantAccel = wantAccel,
                        resolvedAccel = resolvedAccel,
                        effectiveEp = ep,
                        threads = wantThreads,
                        attemptedPrimary = attemptedPrimary,
                    )
                    activeAccelerator = label
                    lastFallbackNotice = fallbackNotice
                    Log.i(TAG, "Loaded HolosOnnx with EP=$activeAccelerator (pref=$wantAccel, resolved=$resolvedAccel, threads=$wantThreads)")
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

    internal fun tryCreateQnnEngine(
        context: Context,
        modelId: TtsModelId,
        bundleDir: File,
        threads: Int,
        backend: QnnBackend,
        enableProfiling: Boolean = false,
    ): HolosTtsEngine? {
        val options = OrtSession.SessionOptions()
        return try {
            options.setIntraOpNumThreads(threads)
            if (modelId == TtsModelId.SUPERTONIC_3) releaseDynamicCpuMemory(options)
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
            QnnRuntime.configureSession(context, options, backend, modelId, enableProfiling)
            val created: HolosTtsEngine = when (modelId) {
                TtsModelId.HOLOS_INT8, TtsModelId.HOLOS_FP32 ->
                    HolosTtsEngine.Holos(modelId, HolosOnnx(bundleDir, streaming = true, options = options, closeOptionsOnClose = true))
                TtsModelId.SUPERTONIC_3 ->
                    HolosTtsEngine.Supertonic(SupertonicOnnx(bundleDir, options = options, closeOptionsOnClose = true))
            }
            if (created is HolosTtsEngine.Holos && !verifyHolosSpeechProducesAudio(created.runtime)) {
                runCatching { created.close() }
                Log.w(TAG, "QNN ${backend.label} produced silent/non-finite PCM; rejecting backend")
                return null
            }
            created
        } catch (t: Throwable) {
            try { options.close() } catch (_: Throwable) {}
            Log.w(TAG, "ONNX $modelId QNN(${backend.label}) failed to initialize; trying fallback", t)
            null
        }
    }

    internal fun probeFingerprint(context: Context, modelId: TtsModelId, threads: Int): String {
        val liteRtInstalled = LiteRtRuntime.available && LiteRtBundle.isInstalled(context)
        return "${modelId.id}|${Build.MODEL}|sdk${Build.VERSION.SDK_INT}|th$threads|lrt$liteRtInstalled|qnn${QnnRuntime.available}"
    }

    internal fun resolveAutoAccelerator(wantAccel: String, probedReport: AccelProbeReport?): String {
        if (wantAccel != EP_AUTO) return wantAccel
        return AccelerationCapability.pickBestAutoOnnxBackend(probedReport)?.epKey ?: wantAccel
    }

    internal fun candidateOrderFor(resolvedAccel: String): List<String> = when (resolvedAccel) {
        EP_NNAPI -> listOf(EP_NNAPI, EP_XNNPACK, EP_CPU)
        EP_XNNPACK -> listOf(EP_XNNPACK, EP_CPU)
        EP_CPU -> listOf(EP_CPU)
        EP_AUTO -> listOf(EP_XNNPACK, EP_CPU)
        else -> listOf(EP_XNNPACK, EP_CPU)
    }

    internal fun describeEffectiveAccelerator(
        wantAccel: String,
        resolvedAccel: String,
        effectiveEp: String,
        threads: Int,
        attemptedPrimary: String? = if (resolvedAccel == EP_QNN) EP_QNN else candidateOrderFor(resolvedAccel).firstOrNull(),
    ): Pair<String, String?> {
        val autoSuffix = if (wantAccel == EP_AUTO) " · Auto" else ""
        val fallbackSource = when {
            wantAccel == EP_LITERT -> EP_LITERT
            resolvedAccel == EP_QNN && effectiveEp != EP_QNN -> EP_QNN
            attemptedPrimary == EP_NNAPI && effectiveEp != EP_NNAPI -> EP_NNAPI
            attemptedPrimary == EP_XNNPACK && effectiveEp != EP_XNNPACK -> EP_XNNPACK
            else -> null
        }
        val label = when {
            fallbackSource == EP_LITERT -> "$effectiveEp (LiteRT fallback)"
            fallbackSource != null -> "${if (effectiveEp == EP_CPU) "CPU" else effectiveEp} ($fallbackSource fallback)$autoSuffix"
            effectiveEp == EP_NNAPI -> "NNAPI$autoSuffix"
            effectiveEp == EP_XNNPACK -> "XNNPACK (SIMD)$autoSuffix"
            else -> "CPU ($threads th)$autoSuffix"
        }
        val notice = fallbackSource?.let { "$it → $effectiveEp" }
        return label to notice
    }

    internal fun filterLoadedProbeReport(report: AccelProbeReport?, expectedFingerprint: String): AccelProbeReport? {
        if (report == null) return null
        if (report.fingerprint != expectedFingerprint) return null
        if (report.isLegacySupertonicPlaceholder()) return null
        return report
    }

    internal fun loadValidProbeReport(context: Context, modelId: TtsModelId, threads: Int): AccelProbeReport? {
        val report = AccelProbeReport.fromJson(ReaderPreferences(context.applicationContext).accelProbeReportJson)
            ?: return null
        return filterLoadedProbeReport(report, probeFingerprint(context, modelId, threads))
    }

    internal fun runAccelerationProbe(
        context: Context,
        modelId: TtsModelId? = null,
        onProgress: ((step: Int, total: Int, label: String) -> Unit)? = null,
    ): AccelProbeReport {
        val appCtx = context.applicationContext
        val prefs = ReaderPreferences(appCtx)
        val threads = prefs.cpuThreads
        val targetModel = modelId ?: prefs.selectedTtsModelId
        val effectiveModel = if (HolosModelManager.isModelReady(appCtx, targetModel)) {
            targetModel
        } else {
            HolosModelManager.downloadedModels(appCtx).firstOrNull() ?: targetModel
        }
        val onnxReady = HolosModelManager.isModelReady(appCtx, effectiveModel)
        val bundleDir = HolosModelManager.getBundleDir(appCtx, effectiveModel)
        val qnnProbe = QnnRuntime.probe(appCtx)
        val entries = ArrayList<AccelBackendBenchmark>()
        val totalSteps = 5
        var cpuRtf: Double? = null

        fun measureHolos(runtime: HolosSpeechRuntime): Pair<Long, Long>? {
            // 1 warmup pass to settle JIT/caches/shaders, then 2 timed passes
            var warmupOk = false
            var allFinite = true
            runtime.encode(PROBE_PHONEMES, null, null, 1f).stream({ !allFinite }) { samples ->
                if (!samples.all(Float::isFinite)) {
                    allFinite = false
                    return@stream
                }
                if (samples.any { kotlin.math.abs(it) > 0.001f }) warmupOk = true
            }
            if (!allFinite || !warmupOk) return null

            var totalSynthMs = 0L
            var lastAudioMs = 0L
            val runs = 2
            repeat(runs) {
                val s0 = System.nanoTime()
                var sampleCount = 0
                var hasAudio = false
                var runFinite = true
                runtime.encode(PROBE_PHONEMES, null, null, 1f).stream({ !runFinite }) { samples ->
                    if (!samples.all(Float::isFinite)) {
                        runFinite = false
                        return@stream
                    }
                    sampleCount += samples.size
                    if (!hasAudio && samples.any { kotlin.math.abs(it) > 0.001f }) hasAudio = true
                }
                val elapsed = (System.nanoTime() - s0) / 1_000_000L
                if (!runFinite || !hasAudio || sampleCount < 2400) return null
                totalSynthMs += elapsed
                lastAudioMs = (sampleCount * 1000L) / runtime.sampleRate
            }
            return (totalSynthMs / runs) to lastAudioMs
        }

        // Step 1: ONNX CPU baseline
        onProgress?.invoke(1, totalSteps, "CPU ($threads th)")
        if (onnxReady && effectiveModel != TtsModelId.SUPERTONIC_3) {
            val t0 = System.nanoTime()
            val eng = tryCreateEngine(effectiveModel, bundleDir, threads, EP_CPU)
            val initMs = (System.nanoTime() - t0) / 1_000_000L
            val measured = (eng as? HolosTtsEngine.Holos)?.use { measureHolos(it.runtime) }
            if (measured != null) {
                val entry = AccelerationCapability.classifyMeasuredBackend(
                    epKey = EP_CPU,
                    detailLabel = "CPU ($threads th)",
                    initMs = initMs,
                    synthMs = measured.first,
                    audioMs = measured.second,
                    cpuRtf = null,
                )
                cpuRtf = entry.rtf
                entries += entry
            } else {
                entries += AccelBackendBenchmark(
                    epKey = EP_CPU,
                    detailLabel = "CPU ($threads th)",
                    status = AccelBackendStatus.UNSUPPORTED,
                    initMs = initMs,
                    reasonUk = "Не вдалося ініціалізувати ONNX CPU.",
                    reasonEn = "Failed to initialize ONNX CPU.",
                )
            }
        } else if (onnxReady && effectiveModel == TtsModelId.SUPERTONIC_3) {
            entries += AccelerationCapability.untestedSupertonicEntry(EP_CPU, "CPU ($threads th)")
        } else {
            entries += AccelBackendBenchmark(
                epKey = EP_CPU,
                detailLabel = "CPU ($threads th)",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Спочатку завантажте локальну ONNX модель.",
                reasonEn = "Download a local ONNX model first.",
            )
        }

        // Step 2: XNNPACK (NEON SIMD)
        onProgress?.invoke(2, totalSteps, "XNNPACK (SIMD)")
        if (onnxReady && effectiveModel != TtsModelId.SUPERTONIC_3) {
            val t0 = System.nanoTime()
            val eng = tryCreateEngine(effectiveModel, bundleDir, threads, EP_XNNPACK)
            val initMs = (System.nanoTime() - t0) / 1_000_000L
            val measured = (eng as? HolosTtsEngine.Holos)?.use { measureHolos(it.runtime) }
            entries += if (measured != null) {
                AccelerationCapability.classifyMeasuredBackend(
                    epKey = EP_XNNPACK,
                    detailLabel = "XNNPACK (NEON SIMD)",
                    initMs = initMs,
                    synthMs = measured.first,
                    audioMs = measured.second,
                    cpuRtf = cpuRtf,
                )
            } else {
                AccelBackendBenchmark(
                    epKey = EP_XNNPACK,
                    detailLabel = "XNNPACK (NEON SIMD)",
                    status = AccelBackendStatus.UNSUPPORTED,
                    initMs = initMs,
                    reasonUk = "XNNPACK не підтримується для цієї моделі — фолбек на CPU.",
                    reasonEn = "XNNPACK is unavailable for this model — falling back to CPU.",
                )
            }
        } else if (onnxReady && effectiveModel == TtsModelId.SUPERTONIC_3) {
            entries += AccelerationCapability.untestedSupertonicEntry(EP_XNNPACK, "XNNPACK (NEON SIMD)")
        } else {
            entries += AccelBackendBenchmark(
                epKey = EP_XNNPACK,
                detailLabel = "XNNPACK (NEON SIMD)",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Потрібна локальна ONNX модель HolosTTS.",
                reasonEn = "Requires a local HolosTTS ONNX model.",
            )
        }

        // Step 3: NNAPI
        onProgress?.invoke(3, totalSteps, "NNAPI")
        if (onnxReady && effectiveModel != TtsModelId.SUPERTONIC_3) {
            val t0 = System.nanoTime()
            val eng = tryCreateEngine(effectiveModel, bundleDir, threads, EP_NNAPI)
            val initMs = (System.nanoTime() - t0) / 1_000_000L
            val measured = (eng as? HolosTtsEngine.Holos)?.use { measureHolos(it.runtime) }
            entries += if (measured != null) {
                AccelerationCapability.classifyMeasuredBackend(
                    epKey = EP_NNAPI,
                    detailLabel = "NNAPI",
                    initMs = initMs,
                    synthMs = measured.first,
                    audioMs = measured.second,
                    cpuRtf = cpuRtf,
                )
            } else {
                AccelBackendBenchmark(
                    epKey = EP_NNAPI,
                    detailLabel = "NNAPI",
                    status = AccelBackendStatus.UNSUPPORTED,
                    initMs = initMs,
                    reasonUk = "NNAPI не підтримує граф моделі на цьому пристрої — фолбек на CPU.",
                    reasonEn = "NNAPI cannot execute this model on this device — falling back to CPU.",
                )
            }
        } else if (onnxReady && effectiveModel == TtsModelId.SUPERTONIC_3) {
            entries += AccelerationCapability.untestedSupertonicEntry(EP_NNAPI, "NNAPI")
        } else {
            entries += AccelBackendBenchmark(
                epKey = EP_NNAPI,
                detailLabel = "NNAPI",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Потрібна локальна ONNX модель HolosTTS.",
                reasonEn = "Requires a local HolosTTS ONNX model.",
            )
        }

        // Step 4: Qualcomm QNN (only hardware-eligible backends, never bogus HTP on pre-888 SoCs)
        onProgress?.invoke(4, totalSteps, "Qualcomm QNN")
        if (!QnnRuntime.available) {
            entries += AccelBackendBenchmark(
                epKey = EP_QNN,
                detailLabel = "Qualcomm QNN",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Адаптер Qualcomm QNN не входить у цю збірку.",
                reasonEn = "Qualcomm QNN runtime is not packaged in this build.",
            )
        } else if (!qnnProbe.canSelect) {
            val uk = when (qnnProbe.state) {
                AccelAvailabilityState.UNSUPPORTED_DEVICE -> "Не підтримується на ${qnnProbe.socSummary} (потрібен ARM64 Qualcomm Snapdragon)."
                AccelAvailabilityState.MISSING_PACKAGE -> "Відсутні бібліотеки QNN для цього SoC."
                else -> "Підтримку QNN на ${qnnProbe.socSummary} не підтверджено."
            }
            val en = when (qnnProbe.state) {
                AccelAvailabilityState.UNSUPPORTED_DEVICE -> "Not supported on ${qnnProbe.socSummary} (requires ARM64 Qualcomm Snapdragon)."
                AccelAvailabilityState.MISSING_PACKAGE -> "QNN runtime libraries are missing for this SoC."
                else -> "QNN support on ${qnnProbe.socSummary} is unverified."
            }
            entries += AccelBackendBenchmark(
                epKey = EP_QNN,
                detailLabel = "Qualcomm QNN",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = uk,
                reasonEn = en,
            )
        } else if (!onnxReady) {
            entries += AccelBackendBenchmark(
                epKey = EP_QNN,
                detailLabel = "Qualcomm QNN",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Потрібна локальна ONNX модель HolosTTS.",
                reasonEn = "Requires a local HolosTTS ONNX model.",
            )
        } else if (effectiveModel == TtsModelId.SUPERTONIC_3) {
            entries += AccelerationCapability.untestedSupertonicEntry(EP_QNN, "Qualcomm QNN")
        } else {
            val qnnCandidates = ArrayList<AccelBackendBenchmark>()
            val failedBackends = ArrayList<String>()
            for (backend in qnnProbe.availableBackends) {
                val t0 = System.nanoTime()
                val eng = tryCreateQnnEngine(appCtx, effectiveModel, bundleDir, threads, backend)
                val initMs = (System.nanoTime() - t0) / 1_000_000L
                val measured = (eng as? HolosTtsEngine.Holos)?.use { measureHolos(it.runtime) }
                if (measured != null) {
                    qnnCandidates += AccelerationCapability.classifyMeasuredBackend(
                        epKey = EP_QNN,
                        detailLabel = "Qualcomm QNN (${backend.label})",
                        initMs = initMs,
                        synthMs = measured.first,
                        audioMs = measured.second,
                        cpuRtf = cpuRtf,
                        qnnBackend = backend,
                    )
                } else {
                    failedBackends += backend.label
                }
            }
            val bestQnn = qnnCandidates
                .filter { it.status == AccelBackendStatus.SUPPORTED }
                .minByOrNull { it.rtf }
                ?: qnnCandidates.minByOrNull { it.rtf }
            entries += bestQnn ?: AccelBackendBenchmark(
                epKey = EP_QNN,
                detailLabel = "Qualcomm QNN",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Жоден бекенд QNN (${failedBackends.joinToString("/")}) не запустився на ${qnnProbe.socSummary} — фолбек на CPU.",
                reasonEn = "No QNN backend (${failedBackends.joinToString("/")}) initialized on ${qnnProbe.socSummary} — falling back to CPU.",
            )
        }

        // Step 5: LiteRT GPU (OpenCL -> OpenGL -> Automatic)
        onProgress?.invoke(5, totalSteps, "LiteRT GPU")
        if (!LiteRtRuntime.available) {
            entries += AccelBackendBenchmark(
                epKey = EP_LITERT,
                detailLabel = "LiteRT GPU",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Адаптер LiteRT не входить у цю збірку.",
                reasonEn = "LiteRT runtime is not packaged in this build.",
            )
        } else if (!LiteRtBundle.hasSupportedAbi()) {
            entries += AccelBackendBenchmark(
                epKey = EP_LITERT,
                detailLabel = "LiteRT GPU",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Не підтримується на цьому пристрої (потрібен 64-бітний ARM64).",
                reasonEn = "Not supported on this device (requires 64-bit ARM64).",
            )
        } else if (!LiteRtBundle.isInstalled(appCtx)) {
            entries += AccelBackendBenchmark(
                epKey = EP_LITERT,
                detailLabel = "LiteRT GPU",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Потрібно імпортувати комплект моделі HolosTTS LiteRT (6 файлів).",
                reasonEn = "Requires importing the 6-file HolosTTS LiteRT model bundle.",
            )
        } else if (effectiveModel == TtsModelId.SUPERTONIC_3) {
            entries += AccelBackendBenchmark(
                epKey = EP_LITERT,
                detailLabel = "LiteRT GPU",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Комплект LiteRT сумісний лише з моделями HolosTTS.",
                reasonEn = "LiteRT bundle is only compatible with HolosTTS models.",
            )
        } else {
            val t0 = System.nanoTime()
            val opened = runCatching { LiteRtRuntime.openWithDetails(appCtx) }.getOrNull()
            val initMs = (System.nanoTime() - t0) / 1_000_000L
            val measured = opened?.runtime?.use { measureHolos(it) }
            entries += if (opened != null && measured != null) {
                AccelerationCapability.classifyMeasuredBackend(
                    epKey = EP_LITERT,
                    detailLabel = opened.backendLabel,
                    initMs = initMs,
                    synthMs = measured.first,
                    audioMs = measured.second,
                    cpuRtf = cpuRtf,
                    isRealHardwareDelegate = true,
                )
            } else {
                AccelBackendBenchmark(
                    epKey = EP_LITERT,
                    detailLabel = "LiteRT GPU",
                    status = AccelBackendStatus.UNSUPPORTED,
                    initMs = initMs,
                    reasonUk = "GPU-делегат LiteRT (OpenCL/OpenGL) не запустився на ${qnnProbe.socSummary} — фолбек на CPU.",
                    reasonEn = "LiteRT GPU delegate (OpenCL/OpenGL) failed on ${qnnProbe.socSummary} — falling back to CPU.",
                )
            }
        }

        val report = AccelerationCapability.buildProbeReport(
            fingerprint = probeFingerprint(appCtx, effectiveModel, threads),
            timestampMs = System.currentTimeMillis(),
            socSummary = qnnProbe.socSummary,
            entries = entries,
        )
        prefs.accelProbeReportJson = report.toJson()
        if (prefs.onnxAccelerator == EP_AUTO && report.entries.any { it.isMeasured }) {
            resetEngine()
        }
        Log.i(TAG, "PROBE_COMPLETE winner=${report.recommendedEp.ifBlank { "none" }} (${report.recommendedLabel.ifBlank { "unmeasured" }}) json=${report.toJson()}")
        return report
    }

    private fun verifyHolosSpeechProducesAudio(runtime: HolosSpeechRuntime): Boolean {
        var hasSpeech = false
        var finite = true
        runtime.encode("ˈbudʲ ˈɫaskɐ.", null, null, 1f).stream({ !finite }) { samples ->
            if (!samples.all(Float::isFinite)) {
                finite = false
            } else if (!hasSpeech && samples.any { kotlin.math.abs(it) > 0.001f }) {
                hasSpeech = true
            }
        }
        return finite && hasSpeech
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
