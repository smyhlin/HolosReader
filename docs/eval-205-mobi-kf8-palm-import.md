# Evaluation: DRM-Free MOBI, KF8/AZW3, and Palm/PDB Import (#205)

- **Issue:** [smyhlin/HolosReader#205](https://github.com/smyhlin/HolosReader/issues/205)
- **Baseline Commit:** `58565088ad0bc4fd5b575dd769fff4808a4705b8` (`dev`)
- **Decision Status:** **Decision-Complete (Ready to Close on Merge)** — No new parser is added in this evaluation; exact per-variant scope, architecture, and failure boundaries are decided below.

## 1. Decision Summary

| Variant | Magic / Header Signature | Decision | Target Path |
| --- | --- | --- | --- |
| **KF8 / AZW3** (DRM-free) | PalmDB `BOOKMOBI` at offset `60` + `EXTH` / `FDST` / `BOUNDARY` / `MOBI` version `8`, `encryption_type == 0` | **Conversion-only (Recommended Phase 1)** | Pure-Kotlin converter in `BookImportRegistry` → deterministic EPUB 3 |
| **Combo MOBI + KF8** (DRM-free) | PalmDB `BOOKMOBI` with `EXTH 121` (`KF8 boundary`) + `BOUNDARY` record, `encryption_type == 0` | **Conversion-only (Prefer KF8 stream)** | Extract KF8 section after `BOUNDARY` → EPUB 3; fallback to MOBI7 if KF8 corrupt |
| **MOBI7** (DRM-free) | PalmDB `BOOKMOBI` at offset `60`, `MOBI` version `< 8`, `encryption_type == 0`, compression `1` (none) / `2` (PalmDOC LZ77) / `17480` (HuffCDIC) | **Conversion-only (Phase 1)** | Pure-Kotlin decoder → normalized XHTML + EPUB 3 |
| **PalmDOC (`.pdb` / `.prc`)** | PalmDB `TEXtREAd` at offset `60`, `encryption_type == 0` | **Conversion-only (Optional Phase 2)** | Simple PalmDOC LZ77 text extraction → EPUB (similar to `TxtImporter`) |
| **Other Palm/PDB** (eReader/PeanutPress `PNRdPPrs`, Plucker `DataPlkr`, zTXT `zTXTGPlm`) | Distinct creator/type codes at offset `60` | **Unsupported (Explicit Fail-Closed)** | Actionable error naming detected Palm variant |
| **DRM-Protected MOBI / AZW3 / KFX** | `encryption_type != 0` (`1` = Old Mobipocket, `2` = Mobipocket/Kindle DRM) or KFX `EA DRMION` header | **Unsupported (Fail-Closed)** | Clear user error: *"This file is DRM-protected and cannot be opened in HolosReader."* |

## 2. Parser Options Comparison

HolosReader enforces `android.useAndroidX=false`, `minSdk = 29`, minimal APK footprint (only `:holos-onnx` and `org.jsoup:jsoup:1.21.2`), and Apache/MIT-compatible licensing.

| Option | License & Maintenance | Android / APK Impact | Pros | Cons / Risks | Verdict |
| --- | --- | --- | --- | --- | --- |
| **Native JNI `libmobi`** | LGPL-3.0 (C library) | Adds NDK/CMake build, 3 ABI `.so` builds (`arm64-v8a`, `armeabi-v7a`, `x86_64`), +~1.5–2.5 MB | Mature MOBI7/KF8/HuffCDIC/INDX support | LGPL dynamic-linking obligations on Android APK; C memory-safety attack surface on untrusted files; complicates CI | **Reject** |
| **Bundled `foliate-js` (`mobi.js`) in WebView** | MIT (JavaScript) | Requires hidden/active `WebView` + JS bridge just to import a file | Clean reference implementation of MOBI7/KF8/HuffCDIC | Cannot run in pure-JVM unit tests (`:app:testDiagnosticUnitTest`); heavy RAM/startup cost during batch library import | **Use as spec reference only** |
| **Clean-room pure-Kotlin converter → EPUB (`BookImportRegistry`)** | Project-owned (same license as HolosReader) | **0 external dependencies**, 0 JNI, ~15–25 KB bytecode | Runs in pure-JVM CI; reuses `EpubStreamingParser`, `PublicationLocator`, `BookSearchIndex`, `NarrationPlan`, and offline audio cache automatically | Must implement PalmDB record table, PalmDOC LZ77, HuffCDIC, `EXTH` metadata, and `INDX`/NCX table decoding | **Selected** |

## 3. Native Adapter vs. Explicit Local Conversion

**Decision: Explicit local conversion to EPUB inside `BookImportRegistry` (matching `Fb2Importer`, `RtfImporter`, `MarkdownImporter`, and `HtmlImporter`).**

- **Source-Byte Preservation:** Identical to `Fb2Importer`, the original unmodified `.mobi` / `.azw3` / `.pdb` bytes are stored inside `META-INF/holos-source.<ext>` (or hashed directly before conversion) with `contentSha256 = sourceSha256`, guaranteeing deduplication and lossless backup/export of the user's original file.
- **Zero Regression to Core Reader:** `EpubStreamingParser`, `BookDatabase`, `PublicationLocatorResolver` (`href`, `occ`, UTF-16 offsets), `BookSearchNormalizer`, and `TtsPlaybackController` operate exclusively on the generated EPUB 3 package—requiring zero parallel runtime paths.
- **Documented Representation & Layout Loss:**
  - **MOBI7:** Legacy `<mbp:pagebreak/>`, `filepos=` byte-offset links, and `<font>`/`<blockquote width>` attributes are converted to semantic EPUB 3 XHTML chapters, `<a href="chN.xhtml#id">` links, and `<h1>`–`<h3>`/`<blockquote>` blocks. Proprietary Mobipocket layout quirks (nested negative margins, fixed pixel indents) are intentionally normalized.
  - **KF8 / AZW3:** HTML5/XHTML fragments (`FDST` flows + `SKEL`/`FRAG` tables) map cleanly to EPUB 3 spine chapters. Because HolosReader strips `<style>` CSS (`FIX-12`/`FIX-18`), KF8 visual CSS rules are not applied; semantic structure, headings, links, covers (`EXTH 201`/`202` + `FLIS`/`FCIS`), and inline images (`RECINDEX`) are preserved.
  - **Mixed Scripts & Encodings:** MOBI header text encoding (`1252` = Windows-1252, `65001` = UTF-8) is decoded explicitly to UTF-8 XHTML so Ukrainian/Cyrillic, Latin, RTL, and CJK scripts preserve exact UTF-16 code-unit offsets for search, bookmarks, and TTS.

## 4. Verification Matrix for Future Implementation

Any implementation PR opening `.mobi` / `.azw3` / `.pdb` in `BookImportRegistry.PICKER_MIME_TYPES` must include synthetic DRM-free fixtures covering:

| Test Case | Input Fixture | Expected Detection | Expected TOC / Locations / Read-Aloud |
| --- | --- | --- | --- |
| `MOBI-01` | Synthetic DRM-free MOBI7 (PalmDOC LZ77, UTF-8, Cyrillic + Latin, internal `filepos` link, cover image) | `Format.MOBI` (`encryption_type=0`) | Generates valid EPUB 3 (`StrictEpubValidator` pass); `filepos` resolves to chapter anchor; `NarrationPlan` speaks body paragraphs. |
| `MOBI-02` | Synthetic DRM-free KF8/AZW3 (`SKEL`/`FRAG`/`FDST`, `INDX` NCX TOC, cover) | `Format.AZW3` (`encryption_type=0`) | Nested TOC preserved; `PublicationLocator` round-trips; TTS reads chapters in spine order. |
| `MOBI-03` | Synthetic Combo MOBI7+KF8 (`EXTH 121` boundary) | Selects KF8 stream | Single book identity (`sourceSha256`); no duplicate chapters from MOBI7 fallback. |
| `MOBI-04` | Synthetic PalmDOC `.pdb` (`TEXtREAd`, UTF-8/CP1252) | `Format.PALMDOC` | Plain paragraphs split into bounded chapters; TTS speakable. |
| `MOBI-05` | Synthetic DRM-flagged MOBI (`encryption_type=2`) & KFX (`EA DRMION`) | Rejected fail-closed | Throws explicit unsupported-DRM exception; leaves no partial DB row or orphan file. |
| `MOBI-06` | Unsupported Palm PDB (`PNRdPPrs` eReader) | Rejected fail-closed | Actionable error explaining only DRM-free MOBI/AZW3/PalmDOC are supported. |

## 5. References

- [foliate-js `mobi.js` reference implementation](https://github.com/johnfactotum/foliate-js)
- [KOReader supported formats guide](https://koreader.rocks/user_guide/)
- HolosReader `BookImportRegistry.kt` & `Fb2Importer.kt` (source-preservation pattern)
