package com.holos.reader.tts

import android.os.Build
import org.json.JSONObject
import java.util.Locale

internal enum class AccelAvailabilityState {
    READY,
    UNAVAILABLE_IN_BUILD,
    UNSUPPORTED_DEVICE,
    UNVERIFIED_SUPPORT,
    MISSING_PACKAGE,
}

internal enum class QnnBackend(val libName: String, val label: String) {
    HTP("libQnnHtp.so", "HTP"),
    GPU("libQnnGpu.so", "GPU"),
    DSP("libQnnDsp.so", "DSP"),
}

internal enum class SocVendor {
    QUALCOMM,
    GOOGLE_TENSOR,
    SAMSUNG_EXYNOS,
    MEDIATEK,
    EMULATOR,
    OTHER,
}

internal enum class AccelBackendStatus {
    SUPPORTED,
    FALLBACK,
    UNSUPPORTED,
    UNTESTED,
}

internal data class AccelBackendBenchmark(
    val epKey: String,
    val detailLabel: String,
    val status: AccelBackendStatus,
    val initMs: Long = 0L,
    val synthMs: Long = 0L,
    val audioMs: Long = 0L,
    val rtf: Double = 0.0,
    val reasonUk: String = "",
    val reasonEn: String = "",
) {
    val isMeasured: Boolean
        get() = (status == AccelBackendStatus.SUPPORTED || status == AccelBackendStatus.FALLBACK) && rtf > 0.0

    fun toJsonObject(): JSONObject = JSONObject()
        .put("epKey", epKey)
        .put("detailLabel", detailLabel)
        .put("status", status.name)
        .put("initMs", initMs)
        .put("synthMs", synthMs)
        .put("audioMs", audioMs)
        .put("rtf", rtf)
        .put("reasonUk", reasonUk)
        .put("reasonEn", reasonEn)

    companion object {
        fun fromJsonObject(obj: JSONObject): AccelBackendBenchmark? {
            val epKey = obj.optString("epKey").takeIf { it.isNotBlank() } ?: return null
            val status = runCatching { AccelBackendStatus.valueOf(obj.optString("status")) }.getOrNull()
                ?: return null
            return AccelBackendBenchmark(
                epKey = epKey,
                detailLabel = obj.optString("detailLabel", epKey),
                status = status,
                initMs = obj.optLong("initMs", 0L),
                synthMs = obj.optLong("synthMs", 0L),
                audioMs = obj.optLong("audioMs", 0L),
                rtf = obj.optDouble("rtf", 0.0),
                reasonUk = obj.optString("reasonUk", ""),
                reasonEn = obj.optString("reasonEn", ""),
            )
        }
    }
}

internal data class AccelProbeReport(
    val fingerprint: String,
    val timestampMs: Long,
    val socSummary: String,
    val recommendedEp: String,
    val recommendedLabel: String,
    val entries: List<AccelBackendBenchmark>,
) {
    val hasUntestedEntries: Boolean
        get() = entries.any { it.status == AccelBackendStatus.UNTESTED }

    fun entryFor(epKey: String): AccelBackendBenchmark? =
        entries.firstOrNull { it.epKey == epKey }

    fun isLegacySupertonicPlaceholder(): Boolean {
        if (!fingerprint.startsWith("${TtsModelId.SUPERTONIC_3.id}|")) return false
        if (entries.any { it.isMeasured }) return false
        return entries.any { e ->
            (e.epKey == HolosEngineHolder.EP_CPU &&
                e.status == AccelBackendStatus.SUPPORTED &&
                e.rtf <= 0.0 &&
                e.synthMs == 0L &&
                e.audioMs == 0L) ||
                (e.status == AccelBackendStatus.UNSUPPORTED &&
                    (e.reasonEn == "Requires a local HolosTTS ONNX model." ||
                        e.reasonUk == "Потрібна локальна ONNX модель HolosTTS."))
        }
    }

    fun toJson(): String = buildString {
        append('{')
        append("\"fingerprint\":\"").append(escapeJson(fingerprint)).append("\",")
        append("\"timestampMs\":").append(timestampMs).append(',')
        append("\"socSummary\":\"").append(escapeJson(socSummary)).append("\",")
        append("\"recommendedEp\":\"").append(escapeJson(recommendedEp)).append("\",")
        append("\"recommendedLabel\":\"").append(escapeJson(recommendedLabel)).append("\",")
        append("\"entries\":[")
        entries.forEachIndexed { idx, e ->
            if (idx > 0) append(',')
            append('{')
            append("\"epKey\":\"").append(escapeJson(e.epKey)).append("\",")
            append("\"detailLabel\":\"").append(escapeJson(e.detailLabel)).append("\",")
            append("\"status\":\"").append(e.status.name).append("\",")
            append("\"initMs\":").append(e.initMs).append(',')
            append("\"synthMs\":").append(e.synthMs).append(',')
            append("\"audioMs\":").append(e.audioMs).append(',')
            append("\"rtf\":").append(String.format(Locale.US, "%.6f", e.rtf)).append(',')
            append("\"reasonUk\":\"").append(escapeJson(e.reasonUk)).append("\",")
            append("\"reasonEn\":\"").append(escapeJson(e.reasonEn)).append('"')
            append('}')
        }
        append("]}")
    }

    companion object {
        private fun escapeJson(value: String): String = buildString(value.length + 8) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }

        private fun extractString(json: String, key: String, default: String = ""): String {
            val match = Regex(""""""" + key + """"\s*:\s*"((?:[^\\"]|\\.)*)"""").find(json) ?: return default
            return match.groupValues[1]
                .replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }

        private fun extractLong(json: String, key: String, default: Long = 0L): Long =
            Regex(""""""" + key + """"\s*:\s*(-?\d+)""").find(json)?.groupValues?.get(1)?.toLongOrNull() ?: default

        private fun extractDouble(json: String, key: String, default: Double = 0.0): Double =
            Regex(""""""" + key + """"\s*:\s*(-?\d+(?:\.\d+)?)""").find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: default

        fun fromJson(raw: String?): AccelProbeReport? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val entriesStart = raw.indexOf("\"entries\"")
                if (entriesStart < 0) return null
                val header = raw.substring(0, entriesStart)
                val arrayStart = raw.indexOf('[', entriesStart)
                val arrayEnd = raw.lastIndexOf(']')
                if (arrayStart < 0 || arrayEnd <= arrayStart) return null
                val arrayBody = raw.substring(arrayStart + 1, arrayEnd)
                val entries = Regex("""\{[^{}]*\}""").findAll(arrayBody).mapNotNull { m ->
                    val chunk = m.value
                    val epKey = extractString(chunk, "epKey").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val status = runCatching { AccelBackendStatus.valueOf(extractString(chunk, "status")) }.getOrNull()
                        ?: return@mapNotNull null
                    AccelBackendBenchmark(
                        epKey = epKey,
                        detailLabel = extractString(chunk, "detailLabel", epKey),
                        status = status,
                        initMs = extractLong(chunk, "initMs", 0L),
                        synthMs = extractLong(chunk, "synthMs", 0L),
                        audioMs = extractLong(chunk, "audioMs", 0L),
                        rtf = extractDouble(chunk, "rtf", 0.0),
                        reasonUk = extractString(chunk, "reasonUk", ""),
                        reasonEn = extractString(chunk, "reasonEn", ""),
                    )
                }.toList()
                if (entries.isEmpty()) return null
                AccelProbeReport(
                    fingerprint = extractString(header, "fingerprint", ""),
                    timestampMs = extractLong(header, "timestampMs", 0L),
                    socSummary = extractString(header, "socSummary", "unknown"),
                    recommendedEp = extractString(header, "recommendedEp", ""),
                    recommendedLabel = extractString(header, "recommendedLabel", ""),
                    entries = entries,
                )
            }.getOrNull()
        }
    }
}

internal data class QnnProbeResult(
    val state: AccelAvailabilityState,
    val socVendor: SocVendor,
    val socSummary: String,
    val availableBackends: List<QnnBackend>,
    val htpSupported: Boolean = true,
) {
    val canSelect: Boolean get() = state == AccelAvailabilityState.READY && availableBackends.isNotEmpty()
}

internal object AccelerationCapability {

    internal const val SUPERTONIC_PROBE_UNTESTED_UK =
        "Probe поки не тестує синтез Supertonic 3; цей бекенд залишається доступним."
    internal const val SUPERTONIC_PROBE_UNTESTED_EN =
        "Probe cannot benchmark Supertonic 3 synthesis yet; this backend remains selectable."

    private val BACKEND_PRIORITY = mapOf(
        HolosEngineHolder.EP_LITERT to 0,
        HolosEngineHolder.EP_QNN to 1,
        HolosEngineHolder.EP_NNAPI to 2,
        HolosEngineHolder.EP_XNNPACK to 3,
        HolosEngineHolder.EP_CPU to 4,
    )

    internal fun untestedSupertonicEntry(epKey: String, detailLabel: String): AccelBackendBenchmark =
        AccelBackendBenchmark(
            epKey = epKey,
            detailLabel = detailLabel,
            status = AccelBackendStatus.UNTESTED,
            reasonUk = SUPERTONIC_PROBE_UNTESTED_UK,
            reasonEn = SUPERTONIC_PROBE_UNTESTED_EN,
        )

    internal fun buildProbeReport(
        fingerprint: String,
        timestampMs: Long,
        socSummary: String,
        entries: List<AccelBackendBenchmark>,
    ): AccelProbeReport {
        val winner = pickBestBackend(entries)
        return AccelProbeReport(
            fingerprint = fingerprint,
            timestampMs = timestampMs,
            socSummary = socSummary,
            recommendedEp = winner?.epKey.orEmpty(),
            recommendedLabel = winner?.detailLabel.orEmpty(),
            entries = entries,
        )
    }

    internal fun isBackendDisabledByProbe(entry: AccelBackendBenchmark?): Boolean =
        entry != null && (entry.status == AccelBackendStatus.FALLBACK || entry.status == AccelBackendStatus.UNSUPPORTED)

    /**
     * Picks the ONNX backend that Auto will actually request for local playback:
     * excludes LiteRT (separate model choice), excludes unmeasured/legacy placeholder reports,
     * and chooses the strictly lowest positive RTF (deterministic priority only on exact ties).
     */
    internal fun pickBestAutoOnnxBackend(report: AccelProbeReport?): AccelBackendBenchmark? {
        if (report == null || report.isLegacySupertonicPlaceholder()) return null
        return report.entries
            .filter { it.epKey != HolosEngineHolder.EP_LITERT && it.status == AccelBackendStatus.SUPPORTED && it.rtf > 0.0 }
            .minWithOrNull(compareBy<AccelBackendBenchmark>({ it.rtf }, { BACKEND_PRIORITY[it.epKey] ?: 99 }))
    }

    internal fun formatProbeSummary(report: AccelProbeReport, english: Boolean): String {
        fun tr(uk: String, en: String) = if (english) en else uk
        val sortedEntries = report.entries.sortedWith(
            compareBy<AccelBackendBenchmark>(
                {
                    when (it.status) {
                        AccelBackendStatus.SUPPORTED -> 0
                        AccelBackendStatus.FALLBACK -> 1
                        AccelBackendStatus.UNTESTED -> 2
                        AccelBackendStatus.UNSUPPORTED -> 3
                    }
                },
                { if (it.rtf > 0.0) it.rtf else Double.MAX_VALUE },
            ),
        )
        val lines = sortedEntries.joinToString("\n") { e ->
            when (e.status) {
                AccelBackendStatus.SUPPORTED -> {
                    if (e.rtf > 0.0) {
                        val rtfStr = String.format(Locale.US, "%.2f×", e.rtf)
                        val icon = if (report.recommendedEp.isNotBlank() && e.epKey == report.recommendedEp) "★" else "✓"
                        "$icon ${e.detailLabel} — $rtfStr (${e.synthMs} ms)"
                    } else {
                        "○ ${e.detailLabel} — ${tr("не виміряно", "unmeasured")}"
                    }
                }
                AccelBackendStatus.FALLBACK -> {
                    val rtfStr = String.format(Locale.US, "%.2f×", e.rtf)
                    "⚠ ${e.detailLabel} — ${tr("фолбек на CPU", "CPU fallback")} ($rtfStr)"
                }
                AccelBackendStatus.UNTESTED -> {
                    "○ ${e.detailLabel} — ${tr("не тестувалося", "not tested")}"
                }
                AccelBackendStatus.UNSUPPORTED -> {
                    "✕ ${e.detailLabel} — ${tr("недоступно", "unavailable")}"
                }
            }
        }
        val autoEntry = pickBestAutoOnnxBackend(report)
        return buildString {
            append(report.socSummary).append("\n\n")
            append(lines).append("\n\n")
            when {
                autoEntry != null && report.recommendedEp.isNotBlank() && report.recommendedEp != autoEntry.epKey -> {
                    append(tr("Найшвидший загалом: ${report.recommendedLabel}", "Fastest overall: ${report.recommendedLabel}"))
                    append('\n')
                    append(tr("Авто → ${autoEntry.detailLabel}", "Auto → ${autoEntry.detailLabel}"))
                }
                autoEntry != null -> {
                    append(tr("Авто → ${autoEntry.detailLabel}", "Auto → ${autoEntry.detailLabel}"))
                }
                report.recommendedEp.isNotBlank() -> {
                    append(tr("Найшвидший загалом: ${report.recommendedLabel}", "Fastest overall: ${report.recommendedLabel}"))
                    append('\n')
                    append(tr("Авто: без змін", "Auto: unchanged"))
                }
                report.hasUntestedEntries -> {
                    val note = report.entries
                        .firstOrNull { it.status == AccelBackendStatus.UNTESTED }
                        ?.let { tr(it.reasonUk, it.reasonEn) }
                        ?.takeIf { it.isNotBlank() }
                        ?: tr(SUPERTONIC_PROBE_UNTESTED_UK, SUPERTONIC_PROBE_UNTESTED_EN)
                    append(note)
                }
                else -> {
                    append(
                        tr(
                            "Жоден бекенд не вдалося виміряти; налаштування не змінено.",
                            "No backend could be measured; settings unchanged.",
                        ),
                    )
                }
            }
        }
    }

    internal fun classifySocVendor(
        socManufacturer: String?,
        socModel: String?,
        hardware: String?,
        board: String?,
    ): SocVendor {
        val combined = listOfNotNull(socManufacturer, socModel, hardware, board)
            .joinToString(" ")
            .lowercase(Locale.US)

        if (combined.isBlank()) return SocVendor.OTHER

        if (combined.contains("goldfish") || combined.contains("ranchu") || combined.contains("cutf_cvm")) {
            return SocVendor.EMULATOR
        }
        if (combined.contains("qualcomm") ||
            combined.contains("qti") ||
            combined.contains("qcom") ||
            Regex("\\b(sm[4678]\\d{3}|sdm\\d{3}|msm\\w+|lahaina|taro|kalama|pineapple|sun|kona|waipio|crow|volcano|kodiak|shima|yupik)\\b")
                .containsMatchIn(combined)
        ) {
            return SocVendor.QUALCOMM
        }
        if (combined.contains("google") ||
            combined.contains("tensor") ||
            Regex("\\b(gs101|gs201|zuma|zumapro|laguna|slider|whitechapel|oriole|raven|panther|cheetah|shiba|husky|tokay|caiman|komodo)\\b")
                .containsMatchIn(combined)
        ) {
            return SocVendor.GOOGLE_TENSOR
        }
        if (combined.contains("exynos") ||
            combined.contains("samsung") ||
            Regex("\\b(s5e\\d{4}|universal\\d{4})\\b").containsMatchIn(combined)
        ) {
            return SocVendor.SAMSUNG_EXYNOS
        }
        if (combined.contains("mediatek") ||
            Regex("\\b(mt6\\d{3}|mt8\\d{3}|dimensity)\\b").containsMatchIn(combined)
        ) {
            return SocVendor.MEDIATEK
        }
        return SocVendor.OTHER
    }

    /**
     * Qualcomm Hexagon Tensor Processor (HTP, v68+) was introduced with Snapdragon 888 (SM8350 / lahaina).
     * Earlier Snapdragon SoCs (e.g. SM8150 / Snapdragon 855, SM8250 / Snapdragon 865, SDM845) only have
     * legacy Hexagon DSP (v65/v66) and silently fall back to CPU if HTP is requested in ORT QNN EP.
     */
    internal fun supportsQnnHtp(
        socModel: String?,
        hardware: String?,
        board: String?,
    ): Boolean {
        val combined = listOfNotNull(socModel, hardware, board)
            .joinToString(" ")
            .lowercase(Locale.US)
        if (combined.isBlank()) return false

        // Known HTP-capable codenames (Snapdragon 888 / 8 Gen 1-4 / 7+ Gen 2-3 / etc.)
        if (Regex("\\b(lahaina|taro|kalama|pineapple|sun|waipio|crow|volcano|kodiak|shima|yupik|qcs8550|qcs6490)\\b")
                .containsMatchIn(combined)
        ) {
            return true
        }
        // Known pre-HTP codenames / legacy SDM/MSM families
        if (Regex("\\b(msmnile|kona|sdm\\d{3}|msm\\d{4})\\b").containsMatchIn(combined)) {
            return false
        }
        val smMatch = Regex("\\bsm(\\d{4})\\b").find(combined)
        if (smMatch != null) {
            val code = smMatch.groupValues[1].toIntOrNull() ?: return false
            return when (code / 1000) {
                8 -> code >= 8350 // SM8350 (888) and newer
                7 -> code >= 7325 // SM7325 (778G) and newer
                6 -> code >= 6450 // SM6450 (6 Gen 1) and newer
                4 -> code >= 4450 // SM4450 (4 Gen 2) and newer
                else -> false
            }
        }
        // Unknown Qualcomm model string (e.g. Android 10/11 where SOC_MODEL is unavailable):
        // do not falsely advertise HTP unless confirmed; DSP/GPU will still be probed.
        return false
    }

    internal fun evaluateQnnProbe(
        buildHasQnn: Boolean,
        supported64BitAbis: Array<String>,
        socManufacturer: String?,
        socModel: String?,
        hardware: String?,
        board: String?,
        presentLibs: Set<String>,
    ): QnnProbeResult {
        val socVendor = classifySocVendor(socManufacturer, socModel, hardware, board)
        val socSummary = listOfNotNull(socManufacturer, socModel, hardware)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
            .distinct()
            .joinToString(" / ")
            .ifEmpty { "unknown" }

        if (!buildHasQnn) {
            return QnnProbeResult(AccelAvailabilityState.UNAVAILABLE_IN_BUILD, socVendor, socSummary, emptyList(), htpSupported = false)
        }
        val hasArm64 = supported64BitAbis.any { it == "arm64-v8a" }
        if (!hasArm64) {
            return QnnProbeResult(AccelAvailabilityState.UNSUPPORTED_DEVICE, socVendor, socSummary, emptyList(), htpSupported = false)
        }
        if (socVendor != SocVendor.QUALCOMM) {
            val state = when (socVendor) {
                SocVendor.GOOGLE_TENSOR,
                SocVendor.SAMSUNG_EXYNOS,
                SocVendor.MEDIATEK,
                SocVendor.EMULATOR,
                -> AccelAvailabilityState.UNSUPPORTED_DEVICE
                SocVendor.OTHER -> AccelAvailabilityState.UNVERIFIED_SUPPORT
                SocVendor.QUALCOMM -> AccelAvailabilityState.READY
            }
            return QnnProbeResult(state, socVendor, socSummary, emptyList(), htpSupported = false)
        }
        val htpSupported = supportsQnnHtp(socModel, hardware, board)
        val backends = QnnBackend.entries.filter { backend ->
            backend.libName in presentLibs && (backend != QnnBackend.HTP || htpSupported)
        }
        val state = if (backends.isNotEmpty()) {
            AccelAvailabilityState.READY
        } else {
            AccelAvailabilityState.MISSING_PACKAGE
        }
        return QnnProbeResult(state, socVendor, socSummary, backends, htpSupported = htpSupported)
    }

    /**
     * Classifies a measured backend run against the pure ONNX CPU baseline so silent
     * CPU fallbacks or counterproductive delegates are surfaced honestly instead of
     * misleading the user.
     */
    internal fun classifyMeasuredBackend(
        epKey: String,
        detailLabel: String,
        initMs: Long,
        synthMs: Long,
        audioMs: Long,
        cpuRtf: Double?,
        isRealHardwareDelegate: Boolean = false,
        qnnBackend: QnnBackend? = null,
    ): AccelBackendBenchmark {
        val rtf = if (audioMs > 0L) synthMs.toDouble() / audioMs.toDouble() else 99.0
        val rtfText = String.format(Locale.US, "%.2f×", rtf)
        val cpuText = cpuRtf?.let { String.format(Locale.US, "%.2f×", it) }

        if (epKey == HolosEngineHolder.EP_CPU || cpuRtf == null || cpuRtf <= 0.0) {
            return AccelBackendBenchmark(
                epKey = epKey,
                detailLabel = detailLabel,
                status = AccelBackendStatus.SUPPORTED,
                initMs = initMs,
                synthMs = synthMs,
                audioMs = audioMs,
                rtf = rtf,
            )
        }

        // LiteRT explicitly requires Accelerator.GPU for the waveform decoder (throws if GPU fails),
        // so a successful LiteRT run is genuine GPU offload, never a silent CPU fallback.
        if (epKey == HolosEngineHolder.EP_LITERT && isRealHardwareDelegate) {
            return AccelBackendBenchmark(
                epKey = epKey,
                detailLabel = detailLabel,
                status = AccelBackendStatus.SUPPORTED,
                initMs = initMs,
                synthMs = synthMs,
                audioMs = audioMs,
                rtf = rtf,
            )
        }

        // QNN on non-HTP backends (DSP/GPU): ORT silently falls back to CPU when nodes cannot be
        // delegated. If it fails to beat CPU by at least 5% (rtf >= cpuRtf * 0.95), treat as fallback.
        if (epKey == HolosEngineHolder.EP_QNN) {
            val threshold = if (qnnBackend == QnnBackend.HTP) cpuRtf * 1.05 else cpuRtf * 0.95
            if (rtf > threshold) {
                return AccelBackendBenchmark(
                    epKey = epKey,
                    detailLabel = detailLabel,
                    status = AccelBackendStatus.FALLBACK,
                    initMs = initMs,
                    synthMs = synthMs,
                    audioMs = audioMs,
                    rtf = rtf,
                    reasonUk = "$detailLabel не прискорює синтез відносно CPU ($rtfText проти CPU $cpuText) — ймовірний фолбек ORT на CPU.",
                    reasonEn = "$detailLabel does not outperform CPU ($rtfText vs CPU $cpuText) — likely ORT CPU fallback.",
                )
            }
        }

        // NNAPI: frequently falls back to CPU or runs slower than CPU/XNNPACK on older Android drivers.
        if (epKey == HolosEngineHolder.EP_NNAPI && rtf > cpuRtf * 1.05) {
            return AccelBackendBenchmark(
                epKey = epKey,
                detailLabel = detailLabel,
                status = AccelBackendStatus.FALLBACK,
                initMs = initMs,
                synthMs = synthMs,
                audioMs = audioMs,
                rtf = rtf,
                reasonUk = "NNAPI на цьому пристрої повільніший за CPU ($rtfText проти CPU $cpuText) або делегує на CPU.",
                reasonEn = "NNAPI is slower than CPU on this device ($rtfText vs CPU $cpuText) or falls back to CPU.",
            )
        }

        // XNNPACK: if slower than plain CPU by >10%, flag as fallback.
        if (epKey == HolosEngineHolder.EP_XNNPACK && rtf > cpuRtf * 1.10) {
            return AccelBackendBenchmark(
                epKey = epKey,
                detailLabel = detailLabel,
                status = AccelBackendStatus.FALLBACK,
                initMs = initMs,
                synthMs = synthMs,
                audioMs = audioMs,
                rtf = rtf,
                reasonUk = "XNNPACK повільніший за стандартний CPU ($rtfText проти CPU $cpuText).",
                reasonEn = "XNNPACK is slower than standard CPU ($rtfText vs CPU $cpuText).",
            )
        }

        return AccelBackendBenchmark(
            epKey = epKey,
            detailLabel = detailLabel,
            status = AccelBackendStatus.SUPPORTED,
            initMs = initMs,
            synthMs = synthMs,
            audioMs = audioMs,
            rtf = rtf,
        )
    }

    /**
     * Picks the genuinely fastest [AccelBackendStatus.SUPPORTED] backend from a probe run.
     * Ties within 3% prefer hardware offload (LiteRT/QNN/NNAPI) or XNNPACK over raw CPU.
     */
    internal fun pickBestBackend(entries: List<AccelBackendBenchmark>): AccelBackendBenchmark? {
        val supported = entries.filter { it.status == AccelBackendStatus.SUPPORTED && it.rtf > 0.0 }
        if (supported.isEmpty()) return null
        val fastest = supported.minBy { it.rtf }
        val nearTies = supported.filter { it.rtf <= fastest.rtf * 1.03 }
        return nearTies.minBy { BACKEND_PRIORITY[it.epKey] ?: 99 }
    }

    internal fun hasOpenClLibrary(): Boolean {
        val candidates = arrayOf(
            "/vendor/lib64/libOpenCL.so",
            "/system/vendor/lib64/libOpenCL.so",
            "/vendor/lib64/libOpenCL_pixel.so",
            "/vendor/lib64/egl/libGLES_mali.so",
        )
        return candidates.any { java.io.File(it).exists() }
    }

    internal fun currentSocManufacturer(): String? =
        if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null

    internal fun currentSocModel(): String? =
        if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null
}
