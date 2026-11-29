# HolosTTS LiteRT evaluation build

The optional LiteRT backend reuses the upstream Android streaming implementation at HolosTTS commit `86c5b32cbb217ca030a15f8331f36ea9b85ff7d5`. It uses the [pinned upstream model](https://huggingface.co/patriotyk/HolosTTS/tree/5d40fbaa99e55ebd3359a161bc86728ffdbd5c5f/litert). Reader verifies the exact size and SHA-256 of all six files before activation or model loading. No model data is bundled with the APK.

```sh
./gradlew -PenableLiteRt=true -Pandroid.useAndroidX=true :app:assembleDiagnostic :app:assembleDiagnosticAndroidTest
```

The evaluation build uses Android SDK 36 and Google's LiteRT 2.3.2 package, whose AndroidX dependencies are enabled for this build only. The evaluation application ID is `com.holos.reader.litertlab.diagnostic`. Regular Reader builds continue without these dependencies. The existing Java/Kotlin ONNX path remains available.

On ARM64, use Speech → Import LiteRT bundle and select the directory containing the six original files. Then select a HolosTTS model and LiteRT in Speech acceleration. LiteRT runs encoding and prosody on CPU and requests the OpenCL GPU for the waveform decoder. It verifies non-silent PCM before activating the backend. If activation fails, Reader reports the fallback backend, or reports that no engine is available if the matching ONNX bundle is missing. Saved audio uses a separate runtime revision when LiteRT actually produced it.

The Diagnostic instrumentation option `-e verify_litert true` checks finite, non-silent PCM from the exact bundle on the evaluation package. The APK build alone does not establish GPU delegation or performance. QNN is a separate provider and requires an Android build of ONNX Runtime with the Qualcomm SDK and compatible model graphs.

The upstream model card includes terms for the preset voices. Check the [voice-use note](https://huggingface.co/patriotyk/HolosTTS#license) before commercial use.
