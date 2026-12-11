# Contributing to HolosReader

Open changes and pull requests against **`dev`**. **`main`** is the release branch. Builds from development CI and local debug builds are not official APK updates; maintainers publish signed releases separately.

## Build locally

Use **JDK 17** and install **Android SDK Platform 35** and **Platform-Tools**. Point Gradle to the SDK with `ANDROID_HOME` or `sdk.dir` in a local `local.properties`. The checked-in wrapper pins **Gradle 9.4.1**; use it instead of a system Gradle. The main app compiles and targets API 35 and runs on Android 10+ (API 29). The optional [LiteRT diagnostic build](docs/LITERT.md) has separate requirements.

```bash
git clone https://github.com/smyhlin/HolosReader.git
cd HolosReader
./gradlew :app:assembleDebug
```

The debug APK is under `app/build/outputs/apk/debug/`. Install it on a development device or emulator, not over your official installation: the debug signing key differs from the public release key. The debug build does not need a release keystore.

## Before opening a pull request

- Read [AGENTS.md](AGENTS.md) and the [architecture map](docs/ARCHITECTURE.md). Production UI and media code use Android Framework APIs without AndroidX. Keep `gz` and `onnx` uncompressed in the APK.
- Test the affected behavior. For local checks, use `./gradlew :app:testDiagnosticUnitTest --tests 'package.TestClass'` with the relevant test class, `:app:lintDebug` for Android lint, or an emulator on a device-facing change.
- In a bug report, give the app version, Android version, a minimal reproduction and what you expected. Use a synthetic book, recording or server fixture; don't share private publications, voice samples, logins or tokens.
- Update the English and Ukrainian guides together when user flows change. If the UI changed, attach screenshots of the real app using data safe to share.
