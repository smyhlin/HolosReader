# HolosTTS LiteRT evaluation build

The optional LiteRT backend reuses the upstream Android streaming implementation at HolosTTS commit `86c5b32cbb217ca030a15f8331f36ea9b85ff7d5`. It uses the [pinned upstream model](https://huggingface.co/patriotyk/HolosTTS/tree/5d40fbaa99e55ebd3359a161bc86728ffdbd5c5f/litert). Reader verifies the exact size and SHA-256 of all six files before activation or model loading. No model data is bundled with the APK.

```sh
# LiteRT-only evaluation build:
./gradlew -PenableLiteRt=true -Pandroid.useAndroidX=true :app:assembleDiagnostic :app:assembleDiagnosticAndroidTest

# Unified LiteRT + Qualcomm QNN (ARM64) evaluation build:
./gradlew -PenableLiteRt=true -PenableQnn=true -Pandroid.useAndroidX=true :app:assembleDiagnostic :app:assembleDiagnosticAndroidTest
```

The evaluation build uses Android SDK 36 and Google's LiteRT 2.3.2 package, whose AndroidX dependencies are enabled for this build only. The application ID is `com.holos.reader.litertlab.diagnostic` (or `com.holos.reader.accellab.diagnostic` when combined with `-PenableQnn=true`). Regular Reader builds continue without these dependencies. The existing Java/Kotlin ONNX path remains available.

On ARM64, use **Speech → Import LiteRT bundle** and select the directory containing the six original files. Then select a HolosTTS model and **LiteRT** in **Speech acceleration**. LiteRT runs encoding and prosody on CPU and tries the waveform decoder GPU backends in order (`OpenCL → OpenGL → Automatic`), verifying finite non-silent PCM before activating the backend. If activation fails, Reader reports the fallback backend, or reports that no engine is available if the matching ONNX bundle is missing. Saved audio uses a separate runtime revision when LiteRT actually produced it.

## Cloud & Device Verification

- **Local / ADB:** `-e verify_litert true` checks finite, non-silent PCM from the pinned bundle. Pass `-e litert_bundle_dir /sdcard/Download/holos_litert` to stage from a local folder, or `-e litert_download true` to download and SHA-256-verify the six pinned files automatically.
- **Comparative Matrix (Firebase Test Lab):** Use `.github/workflows/accel-lab.yml` or `-e verify_accel_matrix true -e litert_download true` on physical cloud Pixel (Tensor/Mali) and Snapdragon devices.
- For Qualcomm QNN details, see [`docs/QNN.md`](QNN.md).

The upstream model card includes terms for the preset voices. Check the [voice-use note](https://huggingface.co/patriotyk/HolosTTS#license) before commercial use.
