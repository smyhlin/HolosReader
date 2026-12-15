# Qualcomm QNN Acceleration Build

The optional Qualcomm QNN backend uses Microsoft's Maven Central `com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0` package (which transitively bundles `com.qualcomm.qti:qnn-runtime:2.42.0` containing ARM64 `libQnnHtp.so`, Hexagon V68–V81 skeletons, `libQnnGpu.so`, `libQnnDsp.so`, and `libQnnSystem.so`).

## Building

```sh
# QNN-only ARM64 diagnostic build:
./gradlew -PenableQnn=true :app:assembleDiagnostic :app:assembleDiagnosticAndroidTest

# Unified LiteRT + QNN ARM64 diagnostic build:
./gradlew -PenableLiteRt=true -PenableQnn=true -Pandroid.useAndroidX=true :app:assembleDiagnostic :app:assembleDiagnosticAndroidTest
```

Regular release APKs are built without `-PenableQnn=true` and continue using standard `onnxruntime-android:1.31.1` across all ABIs. When `-PenableQnn=true` is enabled, `jniLibs.useLegacyPackaging = true` ensures QNN HTP skeleton libraries are extracted to `nativeLibraryDir` for Hexagon DSP loading, and ABI output is scoped to `arm64-v8a`.

## Runtime Behavior & Truthful Capability Reporting

- **Non-Qualcomm devices** (e.g., Google Pixel Tensor, Samsung Exynos, MediaTek, emulators): `QnnRuntime.probe()` classifies the SoC and reports **Not supported on this device / Не підтримується на цьому пристрої** in Settings (disabled, accessible via TalkBack).
- **Qualcomm Snapdragon ARM64 devices:** `HolosEngineHolder` tries QNN backends in order (`HTP → GPU → DSP`) with on-device QNN context caching (`cacheDir/holos_qnn/`), verifies finite non-silent 24 kHz PCM before activation, and reports `QNN (HTP)` / `QNN (GPU)` / `QNN (DSP)` or falls back cleanly to `NNAPI → XNNPACK → CPU` (`<EP> (QNN fallback)`).
- The default `Auto → NNAPI → XNNPACK → CPU` fallback chain is unchanged.

## Cloud Verification

- **Firebase Test Lab / ADB:** Run instrumentation with `-e verify_qnn true -e qnn_download_model true` (or `-e verify_accel_matrix true` via `.github/workflows/accel-lab.yml`).
- **Qualcomm AI Hub:** Profile HolosTTS ONNX graphs on cloud Snapdragon handsets without local hardware using `tools/qualcomm_ai_hub_probe.py`.
