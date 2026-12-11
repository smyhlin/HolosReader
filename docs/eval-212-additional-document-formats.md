# Evaluation: Survey of Additional Document Formats (#212)

- **Issue:** [smyhlin/HolosReader#212](https://github.com/smyhlin/HolosReader/issues/212)
- **Baseline Commit:** `58565088ad0bc4fd5b575dd769fff4808a4705b8` (`dev`)
- **Decision Status:** **Decision-Complete (Ready to Close on Merge)** — Every surveyed format family has an explicit disposition, dependency analysis, accessibility/TTS assessment, and user-facing failure/preservation policy.

## 1. Context & Architectural Guardrails

HolosReader already supports local import of **EPUB 2/3**, **FB2 / single-book FB2.ZIP**, **TXT**, **Markdown**, **HTML**, **RTF**, and **local audiobooks** (`.m4b`/`.mp3`/audiobook ZIP) via `BookImportRegistry.kt` (converting non-EPUB formats deterministically to local EPUB 3 while preserving original bytes and `sourceSha256` identity). Dedicated issues track PDF (`#199`/`#201`), MOBI/KF8/Palm (`#205`), DAISY (`#217`), and local audiobooks (`#214`); CBZ and loose image-folder comic import (`#210`) was withdrawn and removed.

Any new format evaluated here must respect HolosReader's hard constraints (`AGENTS.md`):
- `android.useAndroidX=false` (strictly Android Framework APIs; zero AndroidX/AppCompat/Material).
- `minSdk = 29`, minimal APK footprint (only `:holos-onnx` and `org.jsoup:jsoup:1.21.2`).
- High-quality reflowable reading, TalkBack accessibility, and Ukrainian/multilingual TTS (`NarrationPlan`).
- Bounded memory/zip-bomb safety and original-document preservation.

## 2. Per-Format Disposition Matrix

| Format Family | Identification (Magic / Container) | Decision | Recommended Path | Dependency & License Impact | Representation Loss | Accessibility & TTS Fit | Actionable User Flow / Failure Policy |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **DOCX** (`.docx`, OOXML) | ZIP `PK\x03\x04` containing `[Content_Types].xml` + `word/document.xml` | **Conversion-only (Approved Tier 1)** | Pure-Kotlin XML → EPUB 3 converter in `BookImportRegistry` | **Zero new dependencies** (uses JDK `ZipFile` + `XmlPullParser`/Jsoup); ~20 KB bytecode | Page headers/footers, floating text boxes, tracked-change layout, and exact print pagination are normalized to reflowable XHTML; headings (`Heading1`–`Heading6`), lists, tables, footnotes (`word/footnotes.xml`), hyperlinks, and embedded images (`word/media/*`) survive cleanly | **High** — semantic headings, lists, and UTF-8 paragraphs feed TalkBack & TTS natively | Convert locally to EPUB 3, store original `.docx` in `META-INF/holos-source.docx` (`sourceSha256`), and open directly. |
| **ODT** (`.odt`, OpenDocument Text) | ZIP `PK\x03\x04` with `STORED` `mimetype` = `application/vnd.oasis.opendocument.text` + `content.xml` | **Conversion-only (Approved Tier 1)** | Pure-Kotlin XML → EPUB 3 converter in `BookImportRegistry` | **Zero new dependencies** (JDK `ZipFile` + `XmlPullParser`); ~15 KB bytecode | Page-frame positioning, complex draw shapes, and column frames flatten to reading order; `text:h`, `text:p`, `text:list`, `table:table`, `text:note`, and `Pictures/*` map directly to EPUB 3 | **High** — clean XML reading order, language tags, and alt-text (`svg:title`/`svg:desc`) | Convert locally to EPUB 3, store original `.odt` in `META-INF/holos-source.odt` (`sourceSha256`). |
| **Legacy DOC** (`.doc`, OLE2 Binary) | OLE2 Compound File magic `D0 CF 11 E0 A1 B1 1A E1` | **Unsupported** | Do not implement | Apache POI `HWPF` adds >15 MB, requires AWT/XMLBeans shims incompatible with slim Android APKs, and has high CVE churn | Severe (legacy binary FIB/piece-table layout) | **Low** without heavy native/POI extraction | Reject fail-closed without deleting source: *"Legacy .doc files are not supported. Save or export as .docx, .rtf, or .epub."* |
| **DjVu** (`.djvu`, `.djv`) | Magic `AT&TFORM` (`41 54 26 54 46 4F 52 4D`) | **Unsupported** | Do not implement | `DjVuLibre` is **GPL-2.0** C++ (licensing conflict + multi-ABI NDK build + native parser attack surface) | Scanned bitonal/IW44 page images; hidden OCR text layer is often absent or noisy | **Poor** — fixed-page raster format unsuitable for reflowable TTS without OCR | Reject fail-closed: *"DjVu files are not supported. Convert to PDF or EPUB externally."* |
| **XPS / OXPS** (`.xps`, `.oxps`) | ZIP containing `FixedDocumentSequence.fdseq` / `FixedDocSeq.fdseq` | **Unsupported** | Do not implement | No maintained pure-Kotlin/zero-AndroidX renderer; MuPDF (`AGPL-3.0`) introduces copyleft & large native `.so` footprint | Fixed-page vector/glyph coordinates (`<Glyphs>`) lack semantic paragraph flow | **Poor** — glyph-positioned text breaks reflow and natural TTS sentence segmentation | Reject fail-closed: *"XPS/OXPS fixed-page files are not supported. Export to PDF or EPUB."* |
| **CHM** (`.chm`, Compiled HTML Help) | ITSS magic `ITSF` (`49 54 53 46`) | **Unsupported** | Do not implement | Requires LZX decompression + ITSS directory parser (`chmlib` is LGPL-2.1 C, largely unmaintained) | Legacy Windows-125x/CP1251 encodings, framesets, ActiveX/JS help controls | **Low** — fragmented help topics, legacy charsets | Reject fail-closed: *"CHM archives are not supported. Convert to EPUB (e.g., via Calibre)."* |
| **LaTeX Source** (`.tex`) | Plain text containing `\documentclass` / `\begin{document}` | **Unsupported as raw `.tex`** | Do not parse raw `.tex`; rely on compiled EPUB/PDF | Full TeX macro expansion is Turing-complete; partial regex strippers misrender math, custom macros, and `\input` trees | Severe if stripped naively (broken equations, missing citations/macros) | **Poor** for raw source; **Good** when compiled externally to EPUB 3 (`tex4ebook`/`pandoc`) | Reject `.tex` or treat only via explicit `.txt` if user imports as plain text; recommend compiling to EPUB 3 or PDF. |
| **Generic Archives** (`.zip`, `.rar`, `.7z`, `.tar`) | ZIP `PK\x03\x04`; RAR `Rar!`; 7z `37 7A BC AF 27 1C`; TAR `ustar` | **Bounded `.zip` inspection only; `.rar`/`.7z`/`.tar` Unsupported** | Keep existing `BookImportRegistry` bounded ZIP routing (EPUB / audiobook ZIP / single-book `FB2.ZIP`) | Adding `.rar` (proprietary/unrar license issues) or `.7z` (native LZMA/XZ) adds binary bloat and decompression-bomb risk | N/A (container layer) | N/A | `.zip` containing EPUB, audiobook ZIP, or single FB2 imports seamlessly; image-only, multi-book, or unknown `.zip` fails cleanly with actionable message; `.rar`/`.7z`/`.tar` prompt user to extract supported book files first. |

## 3. Fixture & Verification Contract for Approved Conversion-Only Formats (DOCX / ODT)

When a follow-up PR implements Tier 1 conversion for `.docx` or `.odt`, it must satisfy:
1. **Zero New Dependencies:** Pure-Kotlin `ZipFile` + `XmlPullParser` with bounded entry count, compressed/uncompressed size caps (zip-bomb guard), and XXE-disabled XML parsing.
2. **Original File Preservation:** Embed unmodified source bytes (`META-INF/holos-source.docx` or `META-INF/holos-source.odt`) and key book identity to `sourceSha256`.
3. **Synthetic Fixtures in CI (`:app:testDiagnosticUnitTest`):**
   - Minimal synthetic `.docx` & `.odt` containing Ukrainian + English headings, bullet/numbered lists, a table, a footnote, and an embedded PNG image.
   - Verify output EPUB passes `StrictEpubValidator`, preserves reading order, exposes TalkBack headings/alt-text, and produces speakable `NarrationPlan` blocks.
   - Negative fixtures: password-protected/encrypted `.docx` (OLE2 `EncryptedPackage`), corrupted ZIP, and unsupported `.doc`/`.djvu`/`.xps`/`.chm`/`.rar` returning actionable error messages without mutating `BookDatabase`.

## 4. References

- [KOReader User Guide — Supported Formats](https://koreader.rocks/user_guide/)
- HolosReader `BookImportRegistry.kt` & `AGENTS.md` (zero-AndroidX & dependency footprint policy)
