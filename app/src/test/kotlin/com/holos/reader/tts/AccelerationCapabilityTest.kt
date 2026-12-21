package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccelerationCapabilityTest {

    @Test
    fun classifiesQualcommPixelExynosMediaTekAndEmulatorSocs() {
        assertEquals(
            SocVendor.QUALCOMM,
            AccelerationCapability.classifySocVendor("QTI", "SM8650", "qcom", "pineapple"),
        )
        assertEquals(
            SocVendor.QUALCOMM,
            AccelerationCapability.classifySocVendor(null, null, "qcom", "msmnile"),
        )
        assertEquals(
            SocVendor.GOOGLE_TENSOR,
            AccelerationCapability.classifySocVendor("Google", "Tensor G4", "zuma", "tokay"),
        )
        assertEquals(
            SocVendor.SAMSUNG_EXYNOS,
            AccelerationCapability.classifySocVendor("Samsung", "s5e9945", "exynos2400", "erd9945"),
        )
        assertEquals(
            SocVendor.MEDIATEK,
            AccelerationCapability.classifySocVendor("MediaTek", "MT6989", "mt6989", "k6989v1"),
        )
        assertEquals(
            SocVendor.EMULATOR,
            AccelerationCapability.classifySocVendor(null, null, "ranchu", "goldfish_x86_64"),
        )
    }

    @Test
    fun filtersQnnHtpOnPreSnapdragon888Socs() {
        assertFalse(AccelerationCapability.supportsQnnHtp("SM8150", "qcom", "msmnile"))
        assertFalse(AccelerationCapability.supportsQnnHtp("SM8250", "qcom", "kona"))
        assertFalse(AccelerationCapability.supportsQnnHtp("SDM845", "qcom", "sdm845"))
        assertFalse(AccelerationCapability.supportsQnnHtp(null, "qcom", "msmnile"))

        assertTrue(AccelerationCapability.supportsQnnHtp("SM8350", "qcom", "lahaina"))
        assertTrue(AccelerationCapability.supportsQnnHtp("SM8650", "qcom", "pineapple"))
        assertTrue(AccelerationCapability.supportsQnnHtp("SM7475", "qcom", "ukee"))
        assertTrue(AccelerationCapability.supportsQnnHtp(null, "qcom", "kalama"))

        val sd855 = AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = true,
            supported64BitAbis = arrayOf("arm64-v8a"),
            socManufacturer = "Qualcomm",
            socModel = "SM8150",
            hardware = "qcom",
            board = "msmnile",
            presentLibs = setOf("libQnnHtp.so", "libQnnGpu.so", "libQnnDsp.so"),
        )
        assertEquals(AccelAvailabilityState.READY, sd855.state)
        assertFalse(sd855.htpSupported)
        assertEquals(listOf(QnnBackend.GPU, QnnBackend.DSP), sd855.availableBackends)
    }

    @Test
    fun evaluatesQnnStatesTruthfullyAcrossHardwareAndBuilds() {
        val arm64 = arrayOf("arm64-v8a")
        val fullLibs = setOf("libQnnHtp.so", "libQnnGpu.so", "libQnnDsp.so")

        val noBuild = AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = false,
            supported64BitAbis = arm64,
            socManufacturer = "QTI",
            socModel = "SM8650",
            hardware = "qcom",
            board = "pineapple",
            presentLibs = fullLibs,
        )
        assertEquals(AccelAvailabilityState.UNAVAILABLE_IN_BUILD, noBuild.state)
        assertFalse(noBuild.canSelect)

        val pixel = AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = true,
            supported64BitAbis = arm64,
            socManufacturer = "Google",
            socModel = "Tensor G3",
            hardware = "zuma",
            board = "husky",
            presentLibs = fullLibs,
        )
        assertEquals(AccelAvailabilityState.UNSUPPORTED_DEVICE, pixel.state)
        assertEquals(SocVendor.GOOGLE_TENSOR, pixel.socVendor)
        assertFalse(pixel.canSelect)

        val qualcommReady = AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = true,
            supported64BitAbis = arm64,
            socManufacturer = "Qualcomm",
            socModel = "SM8750",
            hardware = "qcom",
            board = "sun",
            presentLibs = fullLibs,
        )
        assertEquals(AccelAvailabilityState.READY, qualcommReady.state)
        assertTrue(qualcommReady.canSelect)
        assertTrue(qualcommReady.htpSupported)
        assertEquals(listOf(QnnBackend.HTP, QnnBackend.GPU, QnnBackend.DSP), qualcommReady.availableBackends)

        val qualcommMissingLibs = AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = true,
            supported64BitAbis = arm64,
            socManufacturer = "QTI",
            socModel = "SM8550",
            hardware = "qcom",
            board = "kalama",
            presentLibs = emptySet(),
        )
        assertEquals(AccelAvailabilityState.MISSING_PACKAGE, qualcommMissingLibs.state)
        assertFalse(qualcommMissingLibs.canSelect)

        val unknownSoc = AccelerationCapability.evaluateQnnProbe(
            buildHasQnn = true,
            supported64BitAbis = arm64,
            socManufacturer = "AcmeSilicon",
            socModel = "X1",
            hardware = "acme",
            board = "acme_board",
            presentLibs = fullLibs,
        )
        assertEquals(AccelAvailabilityState.UNVERIFIED_SUPPORT, unknownSoc.state)
        assertFalse(unknownSoc.canSelect)
    }

    @Test
    fun classifiesCpuFallbackVsRealHardwareOffload() {
        val cpuRtf = 0.60

        // QNN DSP that fails to beat CPU by >=5% is flagged as ORT CPU fallback
        val qnnDspFallback = AccelerationCapability.classifyMeasuredBackend(
            epKey = HolosEngineHolder.EP_QNN,
            detailLabel = "QNN (DSP)",
            initMs = 1900L,
            synthMs = 1600L,
            audioMs = 2700L, // rtf = 0.592 >= 0.57
            cpuRtf = cpuRtf,
            qnnBackend = QnnBackend.DSP,
        )
        assertEquals(AccelBackendStatus.FALLBACK, qnnDspFallback.status)
        assertTrue(qnnDspFallback.reasonUk.isNotBlank())

        // QNN DSP genuinely faster than CPU stays SUPPORTED
        val qnnDspFast = AccelerationCapability.classifyMeasuredBackend(
            epKey = HolosEngineHolder.EP_QNN,
            detailLabel = "QNN (DSP)",
            initMs = 1800L,
            synthMs = 1200L,
            audioMs = 2700L, // rtf = 0.444
            cpuRtf = cpuRtf,
            qnnBackend = QnnBackend.DSP,
        )
        assertEquals(AccelBackendStatus.SUPPORTED, qnnDspFast.status)

        // NNAPI slower than CPU by >5% is flagged as FALLBACK
        val nnapiSlow = AccelerationCapability.classifyMeasuredBackend(
            epKey = HolosEngineHolder.EP_NNAPI,
            detailLabel = "NNAPI",
            initMs = 1200L,
            synthMs = 2100L,
            audioMs = 2700L, // rtf = 0.777
            cpuRtf = cpuRtf,
        )
        assertEquals(AccelBackendStatus.FALLBACK, nnapiSlow.status)

        // LiteRT with explicit GPU delegate stays SUPPORTED even if RTF is slightly above CPU
        val liteRtGpu = AccelerationCapability.classifyMeasuredBackend(
            epKey = HolosEngineHolder.EP_LITERT,
            detailLabel = "LiteRT (CPU + OpenCL GPU)",
            initMs = 4200L,
            synthMs = 1850L,
            audioMs = 2585L, // rtf = 0.715
            cpuRtf = cpuRtf,
            isRealHardwareDelegate = true,
        )
        assertEquals(AccelBackendStatus.SUPPORTED, liteRtGpu.status)
    }

    @Test
    fun picksFastestSupportedBackendIgnoringFallbacksAndUnsupported() {
        val entries = listOf(
            AccelBackendBenchmark(HolosEngineHolder.EP_CPU, "CPU (4 th)", AccelBackendStatus.SUPPORTED, rtf = 0.62),
            AccelBackendBenchmark(HolosEngineHolder.EP_XNNPACK, "XNNPACK (NEON SIMD)", AccelBackendStatus.SUPPORTED, rtf = 0.48),
            AccelBackendBenchmark(HolosEngineHolder.EP_NNAPI, "NNAPI", AccelBackendStatus.FALLBACK, rtf = 0.40),
            AccelBackendBenchmark(HolosEngineHolder.EP_QNN, "QNN (DSP)", AccelBackendStatus.FALLBACK, rtf = 0.59),
            AccelBackendBenchmark(HolosEngineHolder.EP_LITERT, "LiteRT (CPU + OpenCL GPU)", AccelBackendStatus.SUPPORTED, rtf = 0.71),
        )
        val best = AccelerationCapability.pickBestBackend(entries)
        assertNotNull(best)
        assertEquals(HolosEngineHolder.EP_XNNPACK, best!!.epKey)

        // Near-tie within 3%: hardware offload (LiteRT) wins over CPU
        val tieEntries = listOf(
            AccelBackendBenchmark(HolosEngineHolder.EP_CPU, "CPU (4 th)", AccelBackendStatus.SUPPORTED, rtf = 0.50),
            AccelBackendBenchmark(HolosEngineHolder.EP_LITERT, "LiteRT (CPU + OpenCL GPU)", AccelBackendStatus.SUPPORTED, rtf = 0.51),
        )
        val bestTie = AccelerationCapability.pickBestBackend(tieEntries)
        assertNotNull(bestTie)
        assertEquals(HolosEngineHolder.EP_LITERT, bestTie!!.epKey)
    }

    @Test
    fun probeReportJsonRoundTrip() {
        val original = AccelProbeReport(
            fingerprint = "holos_int8|GM1910|sdk31|th4|lrttrue|qnntrue",
            timestampMs = 1734200000000L,
            socSummary = "Qualcomm / SM8150 / qcom",
            recommendedEp = HolosEngineHolder.EP_XNNPACK,
            recommendedLabel = "XNNPACK (NEON SIMD)",
            entries = listOf(
                AccelBackendBenchmark(
                    epKey = HolosEngineHolder.EP_CPU,
                    detailLabel = "CPU (4 th)",
                    status = AccelBackendStatus.SUPPORTED,
                    initMs = 450L,
                    synthMs = 1580L,
                    audioMs = 2705L,
                    rtf = 0.584,
                ),
                AccelBackendBenchmark(
                    epKey = HolosEngineHolder.EP_QNN,
                    detailLabel = "QNN (DSP)",
                    status = AccelBackendStatus.FALLBACK,
                    initMs = 1935L,
                    synthMs = 1598L,
                    audioMs = 2705L,
                    rtf = 0.591,
                    reasonUk = "Фолбек на CPU",
                    reasonEn = "CPU fallback",
                ),
            ),
        )
        val parsed = AccelProbeReport.fromJson(original.toJson())
        assertNotNull(parsed)
        assertEquals(original.fingerprint, parsed!!.fingerprint)
        assertEquals(original.recommendedEp, parsed.recommendedEp)
        assertEquals(2, parsed.entries.size)
        assertEquals(AccelBackendStatus.FALLBACK, parsed.entryFor(HolosEngineHolder.EP_QNN)?.status)
        assertEquals("Фолбек на CPU", parsed.entryFor(HolosEngineHolder.EP_QNN)?.reasonUk)
    }

    @Test
    fun pinnedLiteRtManifestHasSixVerifiedArtifacts() {
        assertEquals(6, LiteRtBundle.artifacts.size)
        assertTrue(LiteRtBundle.artifacts.all { it.bytes > 0L && it.sha256.length == 64 })
        assertTrue(LiteRtBundle.PINNED_UPSTREAM_BASE_URL.startsWith("https://huggingface.co/patriotyk/HolosTTS/resolve/"))
    }

    @Test
    fun supertonicUntestedProbeDoesNotSelectCpuOrDisableProviders() {
        val fp = "supertonic_3|TestDevice|sdk34|th4|lrtfalse|qnnfalse"
        val entries = listOf(
            AccelerationCapability.untestedSupertonicEntry(HolosEngineHolder.EP_CPU, "CPU (4 th)"),
            AccelerationCapability.untestedSupertonicEntry(HolosEngineHolder.EP_XNNPACK, "XNNPACK (NEON SIMD)"),
            AccelerationCapability.untestedSupertonicEntry(HolosEngineHolder.EP_NNAPI, "NNAPI"),
            AccelerationCapability.untestedSupertonicEntry(HolosEngineHolder.EP_QNN, "Qualcomm QNN"),
            AccelBackendBenchmark(
                epKey = HolosEngineHolder.EP_LITERT,
                detailLabel = "LiteRT GPU",
                status = AccelBackendStatus.UNSUPPORTED,
                reasonUk = "Комплект LiteRT сумісний лише з моделями HolosTTS.",
                reasonEn = "LiteRT bundle is only compatible with HolosTTS models.",
            ),
        )
        val report = AccelerationCapability.buildProbeReport(
            fingerprint = fp,
            timestampMs = 1734300000000L,
            socSummary = "Qualcomm / SM8650 / qcom",
            entries = entries,
        )

        assertEquals("", report.recommendedEp)
        assertEquals("", report.recommendedLabel)
        assertTrue(report.hasUntestedEntries)
        assertFalse(report.entries.any { it.isMeasured })
        assertNull(AccelerationCapability.pickBestBackend(report.entries))
        assertNull(AccelerationCapability.pickBestAutoOnnxBackend(report))
        assertFalse(report.isLegacySupertonicPlaceholder())

        // Untested entries remain selectable; only genuinely incompatible LiteRT is disabled.
        assertFalse(AccelerationCapability.isBackendDisabledByProbe(report.entryFor(HolosEngineHolder.EP_CPU)))
        assertFalse(AccelerationCapability.isBackendDisabledByProbe(report.entryFor(HolosEngineHolder.EP_XNNPACK)))
        assertFalse(AccelerationCapability.isBackendDisabledByProbe(report.entryFor(HolosEngineHolder.EP_NNAPI)))
        assertFalse(AccelerationCapability.isBackendDisabledByProbe(report.entryFor(HolosEngineHolder.EP_QNN)))
        assertTrue(AccelerationCapability.isBackendDisabledByProbe(report.entryFor(HolosEngineHolder.EP_LITERT)))

        // Round-trip simulates relaunch/reload from SharedPreferences.
        val reloaded = AccelProbeReport.fromJson(report.toJson())
        assertNotNull(reloaded)
        val retained = HolosEngineHolder.filterLoadedProbeReport(reloaded, fp)
        assertNotNull(retained)
        assertEquals(AccelBackendStatus.UNTESTED, retained!!.entryFor(HolosEngineHolder.EP_XNNPACK)?.status)
        assertEquals(AccelerationCapability.SUPERTONIC_PROBE_UNTESTED_EN, retained.entryFor(HolosEngineHolder.EP_CPU)?.reasonEn)
        assertEquals(AccelerationCapability.SUPERTONIC_PROBE_UNTESTED_UK, retained.entryFor(HolosEngineHolder.EP_CPU)?.reasonUk)

        // Auto order is identical before and after Probe, and explicit provider choices stay intact.
        val beforeOrder = HolosEngineHolder.candidateOrderFor(HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, null))
        val afterOrder = HolosEngineHolder.candidateOrderFor(HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, retained))
        assertEquals(listOf(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.EP_CPU), beforeOrder)
        assertEquals(beforeOrder, afterOrder)
        assertEquals(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_XNNPACK, retained))
        assertEquals(HolosEngineHolder.EP_NNAPI, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_NNAPI, retained))

        // EN and UK summaries explain the limitation without a fake star, 0.00x, 0 ms, or Auto switch.
        val summaryEn = AccelerationCapability.formatProbeSummary(retained, english = true)
        val summaryUk = AccelerationCapability.formatProbeSummary(retained, english = false)
        for (summary in listOf(summaryEn, summaryUk)) {
            assertFalse("Unexpected star winner in summary: $summary", summary.contains("★"))
            assertFalse("Unexpected zero RTF in summary: $summary", summary.contains("0.00×"))
            assertFalse("Unexpected zero ms in summary: $summary", summary.contains("0 ms"))
            assertFalse("Unexpected Auto arrow in summary: $summary", summary.contains("Auto →") || summary.contains("Авто →"))
            assertTrue(summary.contains("Supertonic 3"))
        }
        assertTrue(summaryEn.contains("not tested"))
        assertTrue(summaryUk.contains("не тестувалося"))
    }

    @Test
    fun legacySupertonicPlaceholderReportIsIgnoredOnReload() {
        val fp = "supertonic_3|Pixel|sdk34|th4|lrtfalse|qnnfalse"
        val legacy = AccelProbeReport(
            fingerprint = fp,
            timestampMs = 1734200000000L,
            socSummary = "Google / Tensor G3 / zuma",
            recommendedEp = HolosEngineHolder.EP_CPU,
            recommendedLabel = "CPU (4 th)",
            entries = listOf(
                AccelBackendBenchmark(HolosEngineHolder.EP_CPU, "CPU (4 th)", AccelBackendStatus.SUPPORTED, 0L, 0L, 0L, 0.0),
                AccelBackendBenchmark(
                    HolosEngineHolder.EP_XNNPACK,
                    "XNNPACK (NEON SIMD)",
                    AccelBackendStatus.UNSUPPORTED,
                    reasonUk = "Потрібна локальна ONNX модель HolosTTS.",
                    reasonEn = "Requires a local HolosTTS ONNX model.",
                ),
                AccelBackendBenchmark(
                    HolosEngineHolder.EP_NNAPI,
                    "NNAPI",
                    AccelBackendStatus.UNSUPPORTED,
                    reasonUk = "Потрібна локальна ONNX модель HolosTTS.",
                    reasonEn = "Requires a local HolosTTS ONNX model.",
                ),
            ),
        )
        val reloaded = AccelProbeReport.fromJson(legacy.toJson())
        assertNotNull(reloaded)
        assertTrue(reloaded!!.isLegacySupertonicPlaceholder())
        assertNull(HolosEngineHolder.filterLoadedProbeReport(reloaded, fp))
        assertNull(AccelerationCapability.pickBestAutoOnnxBackend(reloaded))
        assertEquals(
            listOf(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.EP_CPU),
            HolosEngineHolder.candidateOrderFor(HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, reloaded)),
        )

        // Legacy placeholder where CPU was also UNSUPPORTED (missing pack) is recognized too.
        val missingPackLegacy = legacy.copy(
            entries = legacy.entries.map {
                if (it.epKey == HolosEngineHolder.EP_CPU) it.copy(status = AccelBackendStatus.UNSUPPORTED, reasonEn = "Download a local ONNX model first.")
                else it
            },
        )
        assertTrue(missingPackLegacy.isLegacySupertonicPlaceholder())
        assertNull(HolosEngineHolder.filterLoadedProbeReport(missingPackLegacy, fp))
    }

    @Test
    fun zeroRtfSupportedEntryNeverBeatsMeasuredOrWinsAuto() {
        val fp = "holos_int8|TestDevice|sdk34|th4|lrtfalse|qnnfalse"
        val entries = listOf(
            AccelBackendBenchmark(HolosEngineHolder.EP_CPU, "CPU (4 th)", AccelBackendStatus.SUPPORTED, 0L, 0L, 0L, 0.0),
            AccelBackendBenchmark(HolosEngineHolder.EP_XNNPACK, "XNNPACK (NEON SIMD)", AccelBackendStatus.SUPPORTED, 300L, 1200L, 2500L, 0.48),
        )
        val report = AccelerationCapability.buildProbeReport(fp, 1734300000000L, "TestSoC", entries)
        assertEquals(HolosEngineHolder.EP_XNNPACK, report.recommendedEp)
        assertEquals(HolosEngineHolder.EP_XNNPACK, AccelerationCapability.pickBestAutoOnnxBackend(report)?.epKey)
        assertEquals(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, report))

        val onlyZero = AccelerationCapability.buildProbeReport(fp, 1734300000000L, "TestSoC", entries.take(1))
        assertEquals("", onlyZero.recommendedEp)
        assertNull(AccelerationCapability.pickBestAutoOnnxBackend(onlyZero))
        assertEquals(HolosEngineHolder.EP_AUTO, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, onlyZero))
        assertFalse(AccelerationCapability.formatProbeSummary(onlyZero, english = true).contains("★"))
    }

    @Test
    fun retainsMeasuredHolosResultsAndGenuineInitFailures() {
        val fp = "holos_int8|GM1910|sdk31|th4|lrtfalse|qnnfalse"
        val measuredReport = AccelerationCapability.buildProbeReport(
            fingerprint = fp,
            timestampMs = 1734300000000L,
            socSummary = "Qualcomm / SM8150 / qcom",
            entries = listOf(
                AccelBackendBenchmark(HolosEngineHolder.EP_CPU, "CPU (4 th)", AccelBackendStatus.SUPPORTED, 450L, 1580L, 2548L, 0.62),
                AccelBackendBenchmark(HolosEngineHolder.EP_XNNPACK, "XNNPACK (NEON SIMD)", AccelBackendStatus.SUPPORTED, 420L, 1120L, 2548L, 0.44),
                AccelBackendBenchmark(
                    HolosEngineHolder.EP_NNAPI,
                    "NNAPI",
                    AccelBackendStatus.UNSUPPORTED,
                    initMs = 800L,
                    reasonUk = "NNAPI не підтримує граф моделі на цьому пристрої — фолбек на CPU.",
                    reasonEn = "NNAPI cannot execute this model on this device — falling back to CPU.",
                ),
            ),
        )
        assertFalse(measuredReport.isLegacySupertonicPlaceholder())
        assertEquals(HolosEngineHolder.EP_XNNPACK, measuredReport.recommendedEp)
        val reloaded = HolosEngineHolder.filterLoadedProbeReport(AccelProbeReport.fromJson(measuredReport.toJson()), fp)
        assertNotNull(reloaded)
        assertEquals(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, reloaded))
        assertTrue(AccelerationCapability.isBackendDisabledByProbe(reloaded!!.entryFor(HolosEngineHolder.EP_NNAPI)))
        assertFalse(AccelerationCapability.isBackendDisabledByProbe(reloaded.entryFor(HolosEngineHolder.EP_XNNPACK)))
        val summaryEn = AccelerationCapability.formatProbeSummary(reloaded, english = true)
        assertTrue(summaryEn.contains("★ XNNPACK (NEON SIMD)"))
        assertTrue(summaryEn.contains("1120 ms"))
        assertTrue(summaryEn.contains("✕ NNAPI"))
        assertTrue(summaryEn.contains("Auto → XNNPACK (NEON SIMD)"))

        // Genuine all-failed Holos probe is retained as failures, with no fake CPU star.
        val allFailedFp = "holos_fp32|GM1910|sdk31|th4|lrtfalse|qnnfalse"
        val allFailed = AccelerationCapability.buildProbeReport(
            fingerprint = allFailedFp,
            timestampMs = 1734300000000L,
            socSummary = "Qualcomm / SM8150 / qcom",
            entries = listOf(
                AccelBackendBenchmark(
                    HolosEngineHolder.EP_CPU,
                    "CPU (4 th)",
                    AccelBackendStatus.UNSUPPORTED,
                    initMs = 310L,
                    reasonUk = "Не вдалося ініціалізувати ONNX CPU.",
                    reasonEn = "Failed to initialize ONNX CPU.",
                ),
                AccelBackendBenchmark(
                    HolosEngineHolder.EP_XNNPACK,
                    "XNNPACK (NEON SIMD)",
                    AccelBackendStatus.UNSUPPORTED,
                    initMs = 280L,
                    reasonUk = "XNNPACK не підтримується для цієї моделі — фолбек на CPU.",
                    reasonEn = "XNNPACK is unavailable for this model — falling back to CPU.",
                ),
            ),
        )
        assertFalse(allFailed.isLegacySupertonicPlaceholder())
        assertEquals("", allFailed.recommendedEp)
        val retainedFail = HolosEngineHolder.filterLoadedProbeReport(AccelProbeReport.fromJson(allFailed.toJson()), allFailedFp)
        assertNotNull(retainedFail)
        assertTrue(AccelerationCapability.isBackendDisabledByProbe(retainedFail!!.entryFor(HolosEngineHolder.EP_CPU)))
        val failSummary = AccelerationCapability.formatProbeSummary(retainedFail, english = true)
        assertFalse(failSummary.contains("★"))
        assertFalse(failSummary.contains("Auto →"))
        assertTrue(failSummary.contains("✕ CPU (4 th)"))
        assertTrue(failSummary.contains("No backend could be measured"))
    }

    @Test
    fun fromJsonWithMissingRecommendedEpDefaultsToEmpty() {
        val raw = """{"fingerprint":"holos_int8|X|sdk34|th4|lrtfalse|qnnfalse","timestampMs":1,"socSummary":"Test","entries":[{"epKey":"CPU","detailLabel":"CPU","status":"UNTESTED","initMs":0,"synthMs":0,"audioMs":0,"rtf":0.0,"reasonUk":"","reasonEn":""}]}"""
        val parsed = AccelProbeReport.fromJson(raw)
        assertNotNull(parsed)
        assertEquals("", parsed!!.recommendedEp)
        assertEquals("", parsed.recommendedLabel)
        assertEquals(AccelBackendStatus.UNTESTED, parsed.entryFor(HolosEngineHolder.EP_CPU)?.status)
    }

    @Test
    fun probeResultsAndAutoSelectionAgreeForBothIssue701TablesAndReload() {
        val fp = "holos_int8|TestDevice|sdk34|th4|lrttrue|qnnfalse"

        fun reportFor(cpuRtf: Double, xnnRtf: Double, liteRtRtf: Double): AccelProbeReport =
            AccelerationCapability.buildProbeReport(
                fingerprint = fp,
                timestampMs = 1734300000000L,
                socSummary = "Qualcomm / SM8650 / qcom",
                entries = listOf(
                    AccelBackendBenchmark(HolosEngineHolder.EP_CPU, "CPU (4 th)", AccelBackendStatus.SUPPORTED, 300L, (cpuRtf * 2500).toLong(), 2500L, cpuRtf),
                    AccelBackendBenchmark(HolosEngineHolder.EP_XNNPACK, "XNNPACK (NEON SIMD)", AccelBackendStatus.SUPPORTED, 300L, (xnnRtf * 2500).toLong(), 2500L, xnnRtf),
                    AccelBackendBenchmark(HolosEngineHolder.EP_LITERT, "LiteRT GPU", AccelBackendStatus.SUPPORTED, 900L, (liteRtRtf * 2500).toLong(), 2500L, liteRtRtf),
                ),
            )

        // Table 1: CPU 0.100, XNNPACK 0.103, LiteRT 0.080 -> Overall LiteRT, Auto -> CPU
        val t1Before = reportFor(0.100, 0.103, 0.080)
        val t1After = HolosEngineHolder.filterLoadedProbeReport(AccelProbeReport.fromJson(t1Before.toJson()), fp)!!
        for (r in listOf(t1Before, t1After)) {
            assertEquals(HolosEngineHolder.EP_LITERT, r.recommendedEp)
            assertEquals(HolosEngineHolder.EP_CPU, AccelerationCapability.pickBestAutoOnnxBackend(r)?.epKey)
            val resolved = HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, r)
            assertEquals(HolosEngineHolder.EP_CPU, resolved)
            assertEquals(listOf(HolosEngineHolder.EP_CPU), HolosEngineHolder.candidateOrderFor(resolved))
            // Explicit LiteRT choice stays LiteRT.
            assertEquals(HolosEngineHolder.EP_LITERT, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_LITERT, r))
            val en = AccelerationCapability.formatProbeSummary(r, english = true)
            val uk = AccelerationCapability.formatProbeSummary(r, english = false)
            assertTrue("EN missing overall winner: $en", en.contains("Fastest overall: LiteRT GPU"))
            assertTrue("EN missing Auto -> CPU: $en", en.contains("Auto → CPU (4 th)"))
            assertFalse("EN must not claim Auto -> LiteRT: $en", en.contains("Auto → LiteRT"))
            assertTrue("UK missing overall winner: $uk", uk.contains("Найшвидший загалом: LiteRT GPU"))
            assertTrue("UK missing Авто -> CPU: $uk", uk.contains("Авто → CPU (4 th)"))
            assertFalse("UK must not claim Авто -> LiteRT: $uk", uk.contains("Авто → LiteRT"))
        }

        // Table 2: CPU 0.100, XNNPACK 0.101, LiteRT 0.200 -> Overall XNNPACK (3% rule), Auto -> CPU (strict lowest ONNX RTF)
        val t2Before = reportFor(0.100, 0.101, 0.200)
        val t2After = HolosEngineHolder.filterLoadedProbeReport(AccelProbeReport.fromJson(t2Before.toJson()), fp)!!
        for (r in listOf(t2Before, t2After)) {
            assertEquals(HolosEngineHolder.EP_XNNPACK, r.recommendedEp)
            assertEquals(HolosEngineHolder.EP_CPU, AccelerationCapability.pickBestAutoOnnxBackend(r)?.epKey)
            val resolved = HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, r)
            assertEquals(HolosEngineHolder.EP_CPU, resolved)
            assertEquals(listOf(HolosEngineHolder.EP_CPU), HolosEngineHolder.candidateOrderFor(resolved))
            val en = AccelerationCapability.formatProbeSummary(r, english = true)
            val uk = AccelerationCapability.formatProbeSummary(r, english = false)
            assertTrue("EN missing overall winner: $en", en.contains("Fastest overall: XNNPACK (NEON SIMD)"))
            assertTrue("EN missing Auto -> CPU: $en", en.contains("Auto → CPU (4 th)"))
            assertFalse("EN must not claim Auto -> XNNPACK: $en", en.contains("Auto → XNNPACK"))
            assertTrue("UK missing overall winner: $uk", uk.contains("Найшвидший загалом: XNNPACK (NEON SIMD)"))
            assertTrue("UK missing Авто -> CPU: $uk", uk.contains("Авто → CPU (4 th)"))
            assertFalse("UK must not claim Авто -> XNNPACK: $uk", uk.contains("Авто → XNNPACK"))
        }

        // Exact tie: CPU 0.100, XNNPACK 0.100, LiteRT 0.200 -> deterministic priority picks XNNPACK regardless of order
        val tieBefore = reportFor(0.100, 0.100, 0.200)
        val tieReversed = tieBefore.copy(entries = tieBefore.entries.reversed())
        val tieAfter = HolosEngineHolder.filterLoadedProbeReport(AccelProbeReport.fromJson(tieBefore.toJson()), fp)!!
        for (r in listOf(tieBefore, tieReversed, tieAfter)) {
            assertEquals(HolosEngineHolder.EP_XNNPACK, AccelerationCapability.pickBestAutoOnnxBackend(r)?.epKey)
            assertEquals(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, r))
        }

        // Clear ONNX winner: CPU 0.100, XNNPACK 0.070, LiteRT 0.200 -> both overall & Auto pick XNNPACK
        val clearBefore = reportFor(0.100, 0.070, 0.200)
        val clearAfter = HolosEngineHolder.filterLoadedProbeReport(AccelProbeReport.fromJson(clearBefore.toJson()), fp)!!
        for (r in listOf(clearBefore, clearAfter)) {
            assertEquals(HolosEngineHolder.EP_XNNPACK, r.recommendedEp)
            assertEquals(HolosEngineHolder.EP_XNNPACK, AccelerationCapability.pickBestAutoOnnxBackend(r)?.epKey)
            assertEquals(
                listOf(HolosEngineHolder.EP_XNNPACK, HolosEngineHolder.EP_CPU),
                HolosEngineHolder.candidateOrderFor(HolosEngineHolder.resolveAutoAccelerator(HolosEngineHolder.EP_AUTO, r)),
            )
            val en = AccelerationCapability.formatProbeSummary(r, english = true)
            assertTrue(en.contains("Auto → XNNPACK (NEON SIMD)"))
            assertFalse("No redundant overall line when Auto matches overall: $en", en.contains("Fastest overall:"))
        }
    }

    @Test
    fun describeEffectiveAcceleratorReportsInitializationFallbackSeparatelyForAuto() {
        // Auto picked XNNPACK, XNNPACK failed init, fell back to CPU
        val (autoXnnLabel, autoXnnNotice) = HolosEngineHolder.describeEffectiveAccelerator(
            wantAccel = HolosEngineHolder.EP_AUTO,
            resolvedAccel = HolosEngineHolder.EP_XNNPACK,
            effectiveEp = HolosEngineHolder.EP_CPU,
            threads = 4,
        )
        assertEquals("CPU (XNNPACK fallback) · Auto", autoXnnLabel)
        assertEquals("XNNPACK → CPU", autoXnnNotice)

        // Auto picked QNN, QNN failed init, fell back to XNNPACK
        val (autoQnnLabel, autoQnnNotice) = HolosEngineHolder.describeEffectiveAccelerator(
            wantAccel = HolosEngineHolder.EP_AUTO,
            resolvedAccel = HolosEngineHolder.EP_QNN,
            effectiveEp = HolosEngineHolder.EP_XNNPACK,
            threads = 4,
        )
        assertEquals("XNNPACK (QNN fallback) · Auto", autoQnnLabel)
        assertEquals("QNN → XNNPACK", autoQnnNotice)

        // Auto picked NNAPI, NNAPI failed init, fell back to CPU
        val (autoNnapiLabel, autoNnapiNotice) = HolosEngineHolder.describeEffectiveAccelerator(
            wantAccel = HolosEngineHolder.EP_AUTO,
            resolvedAccel = HolosEngineHolder.EP_NNAPI,
            effectiveEp = HolosEngineHolder.EP_CPU,
            threads = 4,
        )
        assertEquals("CPU (NNAPI fallback) · Auto", autoNnapiLabel)
        assertEquals("NNAPI → CPU", autoNnapiNotice)

        // Unprobed Auto tries [XNNPACK, CPU]; if XNNPACK fails, report fallback honestly
        val (unprobedLabel, unprobedNotice) = HolosEngineHolder.describeEffectiveAccelerator(
            wantAccel = HolosEngineHolder.EP_AUTO,
            resolvedAccel = HolosEngineHolder.EP_AUTO,
            effectiveEp = HolosEngineHolder.EP_CPU,
            threads = 4,
        )
        assertEquals("CPU (XNNPACK fallback) · Auto", unprobedLabel)
        assertEquals("XNNPACK → CPU", unprobedNotice)

        // Auto picked CPU directly (no fallback!)
        val (cpuDirectLabel, cpuDirectNotice) = HolosEngineHolder.describeEffectiveAccelerator(
            wantAccel = HolosEngineHolder.EP_AUTO,
            resolvedAccel = HolosEngineHolder.EP_CPU,
            effectiveEp = HolosEngineHolder.EP_CPU,
            threads = 4,
        )
        assertEquals("CPU (4 th) · Auto", cpuDirectLabel)
        assertNull(cpuDirectNotice)

        // Explicit LiteRT fallback
        val (liteRtLabel, liteRtNotice) = HolosEngineHolder.describeEffectiveAccelerator(
            wantAccel = HolosEngineHolder.EP_LITERT,
            resolvedAccel = HolosEngineHolder.EP_LITERT,
            effectiveEp = HolosEngineHolder.EP_XNNPACK,
            threads = 4,
        )
        assertEquals("XNNPACK (LiteRT fallback)", liteRtLabel)
        assertEquals("LiteRT → XNNPACK", liteRtNotice)
    }
}
