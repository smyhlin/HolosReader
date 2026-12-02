# Opt-In Offline OCR Evaluation for Scanned Pages & Illustrations (#201)

- **Evaluation Date:** 2026-12-02
- **Target Branch / Baseline:** `HolosReader` `dev` (`58565088ad0bc4fd5b575dd769fff4808a4705b8`)
- **Tested Local Engine:** **Tesseract 5.5.4** (`--oem 1 --psm 3`, `leptonica-1.87.0`, AVX2/OpenMP, Linux x86_64 host with local `/usr/share/tessdata/`)
- **Untested / Unavailable Engines (No Fabricated Metrics):** See Section 4.

## 1. Decision Summary

1. **Recommended Local Candidate:** **Tesseract 5 LSTM (`tessdata_fast` opt-in download)** via a separate native JNI module (e.g., `tesseract4android` or a minimal CMake/NDK `libtesseract` + `libleptonica` build compatible with `android.useAndroidX = false`).
2. **Strict Opt-In & Provenance Policy:**
   - OCR must **never** run automatically on import or page open; it must be a deliberate **per-page or per-page-range** user action.
   - Store OCR output in a **separate derived text layer** (`ocr_layers` table keyed by `(bookId, pageIndex, engineVersion, langPack)`), never mutating the source EPUB/CBZ/PDF archive, with one-tap **Delete** and **Rebuild** actions.
   - **Narration gate:** TTS narration and TalkBack speech synthesis may read derived OCR text **only after the user explicitly accepts/reviews it** (or explicitly enables accepted-OCR playback), with a visible `OCR (derived)` badge distinguishing it from publisher source text.
   - **Coordinate alignment with `#199`:** Store word/line bounding boxes normalized to `[0.0, 1.0]` page coordinates (`left/pageW`, `top/pageH`, `width/pageW`, `height/pageH`) plus per-word confidence (`0..100`) so highlights, search jumps, and column re-ordering survive zoom, rotation, and DPI changes.

## 2. Measured Offline Benchmark (`tesseract 5.5.4`, 300 DPI Synthetic Scans)

Three deterministic 300 DPI (`1654 × 2339 px`) grayscale scanned-page fixtures with synthetic salt-and-pepper noise and slight Gaussian blur (`r = 0.35`) were evaluated offline with zero network transfer (`tesseract <img.png> stdout -l <lang> --oem 1 --psm 3 tsv`):

| Fixture | Language Pack | Latency (ms) | Words | Mean Conf | CER (%) | WER (%) | Reading Order / Observed Errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| **A: Ukrainian single-column prose** (`ґ`, `є`, `і`, `ї`, `’`) | `ukr` | **309.0** | 40 | **96.39** | **0.65%** | **5.00%** | `Ґрунтовні` → `Грунтовні` (dropped `Ґ` upturn); `Об’єднання` → `Об'єднання` (curly apostrophe → ASCII `'`). |
| **B: Mixed Ukrainian + English technical** | `ukr+eng` | **483.1** | 43 | **93.32** | **1.32%** | **6.98%** | +56% slower than `ukr`-only; Cyrillic `і` → Latin `i`, `ukr та` → `Ukr Ta` (script-switching error on short tokens). |
| **C: Ukrainian two-column layout** (left `x=110`, right `x=880`) | `ukr` | **195.6** | 24 | **96.42** | **62.26%** | **75.00%** | **Column order FAILED under default `--psm 3`**: read across both columns line-by-line despite TSV bounding boxes cleanly separating 12 left boxes (`x < 800`) and 12 right boxes (`x >= 800`). |

### Storage, Cancellation & Network Transfer (Measured)
- **Installed `tessdata` Footprint (`/usr/share/tessdata/`):**
  - `ukr.traineddata`: **11.83 MB**
  - `eng.traineddata`: **22.38 MB**
  - `rus.traineddata`: **19.00 MB**
  - `osd.traineddata`: **10.07 MB**
  - Combined `ukr + eng` (without OSD): **34.21 MB**; with `osd`: **44.28 MB**. (Because this is substantial for an APK, `tessdata` packs must be opt-in verified downloads via `ModelDownloadService` + SHA-256 manifest, never bundled in the base APK.)
- **Cancellation:** Sending `SIGTERM` 40 ms into a `tesseract` page run terminated cleanly in **3.1 ms** (exit code `-15`, no partial state committed). On Android JNI, cancellation should use Tesseract's `ETEXT_DESC::cancel` callback checked per line/region alongside a foreground/worker generation token.
- **Network Transfer:** **0 bytes** during OCR inference (all `traineddata` files are local).

## 3. Key Architectural Takeaway: Coordinate-Driven Column Sorting & Review

Fixture C proves a critical lesson for HolosReader:
- Even when per-word LSTM confidence is **96.42%**, default `--psm 3` can interleave adjacent columns across a narrow gutter (`CER = 62.26%`, `WER = 75.00%`), which would produce garbled TTS narration if piped directly to speech.
- However, Tesseract's TSV output preserved exact pixel bounding boxes (`left`, `top`, `width`, `height`) separating all 12 left-column tokens (`x < 800`) from all 12 right-column tokens (`x >= 800`).
- Therefore, any future HolosReader OCR pipeline MUST:
  1. Parse TSV/hOCR word boxes (never plain-text-only output).
  2. Apply XY-cut / gutter-detection column sorting (or expose a single-column vs. two-column toggle in the review sheet) before constructing reading-order paragraphs.
  3. Require explicit user acceptance of the derived OCR layer before enabling TTS narration or FTS indexing on those pages.

## 4. Unavailable / Untested Engines (Explicitly Recorded — No Fabricated Metrics)

The following engines/models were **not** available in the test environment or incompatible with HolosReader constraints; no accuracy, latency, or offset-alignment numbers are claimed for them:

| Candidate Engine | Status | Reason / Constraint |
| --- | --- | --- |
| **Android on-device `tesseract4android` / NDK `libtesseract`** | **Not bundled / untested on ARM64/AVD** | Not present in `app/build.gradle.kts`. Host Linux x86_64 `tesseract 5.5.4` validates LSTM model accuracy and storage; Android mobile CPU latency (ARM64 vs x86_64) must be measured after integrating a native AAR/CMake target. |
| **PaddleOCR / PP-OCRv4 (ONNX)** | **Unavailable / untested** | Neither Cyrillic PP-OCRv4 ONNX weights nor detection/recognition pre/post-processing pipelines are installed locally. Worth future evaluation only if `holos-onnx` (`onnxruntime-android`) can host lightweight Cyrillic det+rec models under 25 MB. |
| **Google ML Kit Text Recognition v2** | **Incompatible / untested** | Requires Google Play Services / AndroidX (`android.useAndroidX = false` prohibits AndroidX), and its offline scripts do not include a dedicated Ukrainian Cyrillic model. |
| **Apple Vision / Cloud OCR APIs** | **Out of scope** | Non-Android or violates HolosReader's strict offline / zero-network reading privacy policy. |
