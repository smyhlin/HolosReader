# DAISY 2.02 and DAISY 3 Accessible Reading Evaluation (#217)

- **Issue:** [HolosReader #217](https://github.com/smyhlin/HolosReader/issues/217)
- **Related Implementation:** [HolosReader #207](https://github.com/smyhlin/HolosReader/issues/207) (EPUB 3 Media Overlays)
- **Inspector & Fixtures:**
  - `app/src/main/kotlin/com/holos/reader/epub/DaisyPackageEvaluator.kt`
  - `app/src/test/kotlin/com/holos/reader/epub/DaisyPackageEvaluationTest.kt` (JVM deterministic fixture suite)
  - `app/src/androidTest/kotlin/com/holos/reader/epub/MediaOverlayAndDaisyInstrumentedTests.kt` (AVD runtime, TalkBack `AccessibilityNodeInfo`, and keyboard verification)

---

## Executive Decision

**Decision: Defer full native DAISY 2.02 / DAISY 3 reading ingestion; ship EPUB 3 Media Overlays (#207) as HolosReader's native synchronized text+audio format, and retain deterministic DAISY package inspection + explicit unsupported-package diagnostics (`DaisyPackageEvaluator`).**

This evaluation satisfies `#217`'s decision and evidence criteria for closure because:

1. **EPUB 3.3 Media Overlays (`#207`) covers the modern accessible reading standard** recommended by the DAISY Consortium (synchronized SMIL 3.0 text+audio, skippable/escapable footnotes and pagebreaks, non-zero clip seeking, playback speed, background `MediaSession` controls, offline resume, and TalkBack/keyboard accessibility) without duplicating a legacy XML/DTBook renderer.
2. **Legacy DAISY 2.02 and DAISY 3 diverge materially from EPUB 3.3:**
   - **DAISY 2.02** uses `ncc.html` as the master spine/navigation control center and **SMIL 1.0** with hyphenated `clip-begin="npt=..."` / `clip-end="npt=..."` and `system-required` skippability instead of OPF `media-overlay` + SMIL 3.0 `epub:type`.
   - **DAISY 3 (ANSI/NISO Z39.86)** uses **DTBook XML** (`<dtbook>`, `<level1>`–`<level6>`, `<pagenum>`, `<prodnote>`, `<note>`) instead of XHTML5, **SMIL 2.0** (`customTest`), and optional **PDTB** DRM encryption.
   - **Audio-only DAISY packages** (both 2.02 `audioOnly` and 3 `audioNCX`) have no prose document at all—navigation is driven purely by NCC/NCX headings and page targets pointing directly into SMIL audio clips, which is architecturally closer to local authored audiobooks (`#214`) than the reflowable XHTML `ReaderActivity` pipeline.
3. **Explicit fail-closed diagnostics are now implemented and verified:** `DaisyPackageEvaluator.inspectZip` deterministically identifies DAISY 2.02 vs DAISY 3, classifies `TEXT_ONLY`, `AUDIO_ONLY`, and `SYNCHRONIZED_TEXT_AUDIO`, extracts headings, page markers, skippable notes, and SMIL clip timestamps, and surfaces explicit error codes (`UNSUPPORTED_PACKAGE`, `UNSUPPORTED_DRM`, `MISSING_AUDIO`) for malformed or protected packages.
4. **Revisit trigger:** Native DAISY 2.02/3 ingestion should only be reopened if user demand requires direct playback of legacy unencrypted DAISY archives without converting them first via [DAISY Pipeline 2](https://daisy.github.io/pipeline/) (DAISY 2.02 / DTBook → EPUB 3 + Media Overlays).

---

## Synthetic Fixture Evaluation Matrix

All fixtures are generated deterministically offline with synthetic 16-bit PCM WAV audio and known clip timestamps.

| Fixture ID | Version | Modality | Package Entry | Headings | Page Markers | Skippable Notes | SMIL Audio Sync | Direct Native Reader Ingestion | Observed Inspector / Runtime Result |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `DAISY-202-TEXT` | DAISY 2.02 | `text-only` | `ncc.html` + `content.html` | `h1`–`h6` parsed (2) | `span.page-normal` parsed (1) | `span.noteref` + `<aside>` parsed | N/A | `unsupported` (not ingested into `BookDatabase`) | `PASS` — classified `DAISY_2_02` / `TEXT_ONLY`, `supportedForDirectReading=false` |
| `DAISY-202-AUDIO` | DAISY 2.02 | `audio-only` | `ncc.html` + `ch1.smil` + `track1.wav` | `h1` → SMIL `#par1` (1) | `span.page-normal` → SMIL `#par2` (1) | `class="pagenum"` skippable clip | SMIL 1.0 `npt=0.000s..1.800s` (2 clips) | `unsupported` (no prose DOM) | `PASS` — classified `DAISY_2_02` / `AUDIO_ONLY`, exact `900ms`/`1800ms` clip bounds |
| `DAISY-202-SYNC` | DAISY 2.02 | `synchronized text+audio` | `ncc.html` + `content.html` + `ch1.smil` + `ch1.wav` | `h1` parsed (1) | `span.page-normal` parsed (1) | `system-required="footnote-on"` skippable | SMIL 1.0 `npt=` → `content.html#t1..t3` (3 clips) | `unsupported` (use EPUB 3 Media Overlays `#207`) | `PASS` — classified `DAISY_2_02` / `SYNCHRONIZED_TEXT_AUDIO`, skippable footnote identified |
| `DAISY-3-TEXT` | DAISY 3 | `text-only` | `package.opf` + `book.ncx` + `book.xml` (DTBook) | NCX `navMap` + DTBook `h1` (1) | NCX `pageList` + `<pagenum>` (1) | DTBook `<note>` parsed | N/A | `unsupported` (DTBook XML renderer absent) | `PASS` — classified `DAISY_3` / `TEXT_ONLY`, `supportedForDirectReading=false` |
| `DAISY-3-AUDIO` | DAISY 3 | `audio-only` | `package.opf` + `book.ncx` + `ch1.smil` + `ch1.wav` | NCX `navMap` → SMIL `#p1` (1) | None | None | SMIL 2.0 `0:00:00.000..0:00:01.500` (1 clip) | `unsupported` (no DTBook text) | `PASS` — classified `DAISY_3` / `AUDIO_ONLY`, exact `1500ms` clip bound |
| `DAISY-3-SYNC` | DAISY 3 | `synchronized text+audio` | `package.opf` + `book.ncx` + `book.xml` + `ch1.smil` + `ch1.wav` | NCX `navMap` (1) | NCX `pageList` + `<pagenum>` (1) | NCX `navList` + DTBook `<note>` + SMIL `customTest="footnote"` | SMIL 2.0 → `book.xml#h1,#s1,#fn1` (3 clips) | `unsupported` (use EPUB 3 Media Overlays `#207`) | `PASS` — classified `DAISY_3` / `SYNCHRONIZED_TEXT_AUDIO`, skippable note clip identified |
| `DAISY-ERR-DRM` | Unsupported | `invalid` | `book.pdtb` + `ncc.html` | N/A | N/A | N/A | N/A | Rejected fail-closed | `PASS` — `isDrmProtected=true`, `UNSUPPORTED_DRM` error |
| `DAISY-ERR-NON-DAISY` | Unsupported | `invalid` | `readme.txt` | N/A | N/A | N/A | N/A | Rejected fail-closed | `PASS` — `UNSUPPORTED_PACKAGE` error |
| `DAISY-ERR-MISSING-AUDIO` | DAISY 2.02 | `audio-only` | `ncc.html` + `ch1.smil` (missing `absent.wav`) | 1 | 0 | 0 | 1 clip (missing file) | Rejected fail-closed | `PASS` — `missingAudioEntries=["absent.wav"]`, `MISSING_AUDIO` error |

---

## Accessible Controls & Platform Capability Verification (TalkBack, Keyboard, Offline)

Evaluated on Android API 30 AVD (`HolosReaderPolish_API30`, `ro.kernel.qemu=1`, `x86_64`, `font_scale=1.0`) against the EPUB 3 Media Overlays control and `DaisyPackageEvaluator`:

| Capability | EPUB 3 Media Overlays (`#207`) | Raw DAISY 2.02 / DAISY 3 Packages (`#217`) | Evidence |
| --- | --- | --- | --- |
| **Heading Navigation** | `supported` — TOC sheet + `AccessibilityNodeInfo.isHeading` verified on `h1` blocks | `parsed-only` — `DaisyPackageEvaluator` extracts `h1`–`h6` / NCX `navMap`, not rendered in `ReaderActivity` | `MediaOverlayAndDaisyInstrumentedTests` (AVD) + `DaisyPackageEvaluationTest` (JVM) |
| **Page Navigation** | `supported` — EPUB 3 `page-list` & EPUB 2 NCX `pageList` (`ReaderNavigationInstrumentedTests`) | `parsed-only` — extracts `span.page-normal` and DTBook `<pagenum>` / NCX `pageTarget` | `DaisyPackageEvaluationTest` (JVM) |
| **Note Skipping & Return** | `supported` — SMIL `<seq epub:type="footnote">` skipped when `skipNotes=true`, explicit `jumpToMediaOverlayNote` + `returnFromMediaOverlayNote` + `escapeCurrentStructure` | `parsed-only` — identifies `system-required="footnote-on"` (2.02) and `customTest="footnote"` (3) | `MediaOverlayAndDaisyInstrumentedTests` (AVD) |
| **Audio Seeking & Transcript Sync** | `supported` — real `MediaPlayer` `SEEK_CLOSEST`, adjacent inline `<span>` highlights on `HighlightTextView`, 1.5x speed, `ReaderAudioService` background seek | `parsed-only` — SMIL 1.0 `npt=` and SMIL 2.0 clock bounds extracted | `MediaOverlayAndDaisyInstrumentedTests` (AVD) |
| **TalkBack & Keyboard Actions** | `supported` — `AccessibilityNodeInfo` heading/text verified on visible blocks; `KEYCODE_DPAD_DOWN` / `KEYCODE_DPAD_UP` handled cleanly; explicit `SMIL`/`TTS` mode card exposes TalkBack `contentDescription` | `unsupported` for direct reading (would require DTBook/NCC UI renderer) | `MediaOverlayAndDaisyInstrumentedTests.verifiesDaisyFixturesTalkBackSemanticsAndKeyboardNavigation` (AVD) |
| **Offline Use & Exact Resume** | `supported` — zero network, `MediaOverlayResumeStore` restores chapter, clip index, and ms offset across cold Activity reopen | `offline-inspection-only` — `DaisyPackageEvaluator` runs 100% offline on local ZIPs | `MediaOverlayAndDaisyInstrumentedTests` (AVD) |
| **Unsupported Package Errors** | `supported` — missing SMIL audio records `MediaOverlayFallbackEvent`, skips or notifies user while keeping synthesized TTS available | `supported` — explicit `UNSUPPORTED_PACKAGE`, `UNSUPPORTED_DRM`, and `MISSING_AUDIO` errors | `DaisyPackageEvaluationTest` (JVM) + `MediaOverlayAndDaisyInstrumentedTests` (AVD) |

---

## Reproducing the Evaluation

```bash
# JVM deterministic DAISY 2.02 / DAISY 3 + Media Overlay suites
./gradlew :app:testDiagnosticUnitTest \
  --tests "com.holos.reader.epub.EpubMediaOverlayTest" \
  --tests "com.holos.reader.epub.DaisyPackageEvaluationTest"

# AVD instrumentation (requires diagnostic + diagnosticAndroidTest APKs installed on emulator)
adb -s "$AVD_SERIAL" shell am instrument -w \
  -e testFilter MediaOverlayAndDaisyInstrumentedTests \
  com.holos.reader.diagnostic.test/com.holos.reader.test.RegressionInstrumentation
```
